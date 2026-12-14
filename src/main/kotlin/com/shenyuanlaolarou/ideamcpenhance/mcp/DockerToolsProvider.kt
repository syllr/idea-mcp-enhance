package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.docker.DockerDeploymentConfiguration
import com.intellij.docker.DockerServerRuntimesManager
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.openapi.project.Project
import com.intellij.remoteServer.configuration.deployment.DeploymentSource
import com.intellij.remoteServer.runtime.deployment.DeploymentTask
import com.intellij.util.xmlb.XmlSerializer
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * Docker 专属工具。
 *
 * 为什么单独一个 provider：这些类引用 `com.intellij.docker.*`，只有在 Docker 插件存在时才应加载。
 * 注册在 `META-INF/docker.xml`，由 `mcpserver.xml` 的 optional 依赖链控制。
 *
 * 为什么不用 `ServerConnection`：split 模式下 remoteServers 的部署模型在 frontend，
 * MCP 工具在 backend，读不到部署记录。Docker 自己的后端模型（`DockerServerRuntimesManager`
 * → `DockerRuntimesManager.deploy(...).await()`）在 backend，同步返回结果。
 *
 * 状态表 / 锁 / 模型读取 / 反射 / 输出捕获分别位于 `DockerRuntime`、`DockerComposeModel`、
 * `DockerReflection`、`DockerOutput`、`ComposeServicesParser`。
 */
class DockerToolsProvider : McpToolsProvider {
    override fun getTools(): List<McpTool> = listOf(
        DockerRunTool(),
        ListComposeProjectsTool(),
        DockerStatusTool(),
        ListDockerDeploymentsTool(),
    )
}

/** 接口层退避固定 500ms → 1s → 2s，最长 2s。 */
private val DOCKER_RETRY_DELAYS = longArrayOf(500, 1_000, 2_000)

/** 输出（去掉 spinner / 秒数后）多久没变化算停滞。冷构建里单个 RUN 也可能安静很久，给足 10 分钟。 */
private const val DOCKER_STALL_MS = 600_000L

/**
 * 等「另一个调用正在触发部署」这把锁的上限。
 *
 * 触发本身很快，等的是锁不是部署，所以不跟 `RUN_WAIT_MS` 走：真撞上卡死的触发要尽快如实报错。
 */
private const val TRIGGER_LOCK_WAIT_MS = 15_000L

private val PROGRESS_TIME = Regex("\\d+(?:\\.\\d+)?s")
private val PROGRESS_SPINNER = Regex("[⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏]")
private val WHITESPACE = Regex("\\s+")

/** compose 以 `--no-build` 跑、但镜像确实不存在时的典型输出。 */
private val MISSING_IMAGE = Regex(
    "No such image|pull access denied|manifest unknown|not found: manifest",
    RegexOption.IGNORE_CASE,
)

/** 把进度里的易变部分去掉，只留“做什么”；用于判断是否真的有新进展。 */
private fun progressSignature(text: String): String =
    text.replace(PROGRESS_TIME, "")
        .replace(PROGRESS_SPINNER, "")
        .replace(WHITESPACE, " ")
        .trim()

/**
 * 这些失败是 IDE 内部 runtime 生命周期冲突（启动恢复 / 后台刷新 / 复用旧 runtime 被 dispose），
 * 不是 compose 本身失败；退避后重试一次部署通常就正常。
 */
private fun isRetryableDockerFailure(error: Throwable, attempt: Int): Boolean {
    val messages = generateSequence(error) { it.cause }
        .mapNotNull { it.message }
        .joinToString(" | ")
    return messages.contains("already been disposed", ignoreCase = true) ||
        messages.contains("will never be disposed", ignoreCase = true) ||
        messages.contains("LazyDeferredCoroutine was cancelled", ignoreCase = true) ||
        // Docker-over-SSH 通道被并发 channel 打断：换一条新连接重试通常就能过。
        messages.contains("PROTOCOL_ERROR", ignoreCase = true) ||
        messages.contains("unknown channel", ignoreCase = true) ||
        messages.contains("dial-stdio", ignoreCase = true) ||
        messages.contains("only one connection allowed", ignoreCase = true) ||
        messages.contains("deployment stalled", ignoreCase = true) ||
        // 第一次普通的 compose exit 1 也允许重试一次；真实配置错误会再次失败。
        (attempt == 0 && messages.contains("process finished with exit code 1", ignoreCase = true))
}

/** 部署运行中的输出末尾；同时更新停滞检测的进度签名。 */
private suspend fun runningOutput(run: DockerRun): String? {
    val text = dockerOutputTail(run.capture?.text(0))
        ?: dockerOutputTail(deploymentLogTextSafely(run.deferred))
    val signature = text?.let(::progressSignature)
    if (signature != null && signature != run.lastProgressSignature) {
        run.lastProgressSignature = signature
        run.lastProgressAt = System.currentTimeMillis()
    }
    return text
}

/** 结束已经卡死的 compose 进程树（只匹配本项目的 compose 命令）。 */
private fun killStalledCompose(run: DockerRun) {
    val target = run.target ?: return
    val project = target.composeProjectName ?: return
    val file = target.sourceFilePath?.substringAfterLast('/') ?: return
    fun String.hasArg(token: String): Boolean =
        split(' ').any { arg -> arg == token || arg.endsWith("/$token") || arg.endsWith("\\$token") }

    runCatching {
        val currentPid = ProcessHandle.current().pid()
        val matched = ProcessHandle.allProcesses()
            .filter { handle ->
                handle.pid() != currentPid &&
                    handle.info().commandLine().orElse("").let { cmd ->
                        cmd.contains("compose", ignoreCase = true) &&
                            cmd.hasArg(project) &&
                            cmd.hasArg(file)
                    }
            }
            .toList()
        matched.forEach { handle ->
            handle.descendants().forEach { it.destroyForcibly() }
            handle.destroyForcibly()
        }
    }.onFailure { dockerLogger.warn("could not kill stalled compose process", it) }
}

private fun DockerRun.stalled(): Boolean =
    System.currentTimeMillis() - lastProgressAt > DOCKER_STALL_MS

/**
 * 一条 `docker-deploy` 配置到底部署什么。
 *
 * Docker 插件的粒度不是一个“compose 项目”，而是**一条配置 = (server, 源, 可选的服务子集)**：
 * - 源有三种：Dockerfile、Docker Image、Compose 文件；
 * - compose 源上还有 `services`：空 = 整个项目的所有服务，非空 = 只部署这些服务
 *   （编辑器里 compose 文件行号旁的 ▶ 就是这么产生的：文件头一个“整体”，每个服务一个“单服务”）。
 */
internal data class DockerTargetInfo(
    val source: String,
    val sourceFilePath: String?,
    val services: List<String>,
    val composeProjectName: String?,
) {
    internal fun describe(): String = when (source) {
        "compose" -> buildString {
            append("compose ").append(composeProjectName ?: sourceFilePath ?: "project")
            append(if (services.isEmpty()) ", all services" else ", services: ${services.joinToString(", ")}")
        }
        "dockerfile" -> "Dockerfile" + (sourceFilePath?.let { " $it" } ?: "")
        "image" -> "Docker image"
        else -> "unknown source"
    }
}

/**
 * 复制一份部署配置并替换 `services`。
 *
 * `DeploymentConfiguration` 没有 `clone()`，而 `RunConfigurationBase.clone()` 是浅拷贝
 * （会共享同一个 `myUpOptions`）—— 直接改会把改动写回原配置，下次保存就持久化了。
 * 所以用平台自己的 XML 序列化做深拷贝，再只改副本的 `services`。
 */
private fun DockerDeploymentConfiguration.copyForDeployment(
    services: List<String>?,
    noBuild: Boolean,
): DockerDeploymentConfiguration? =
    runCatching {
        val element = XmlSerializer.serialize(this)
        XmlSerializer.deserialize(element, DockerDeploymentConfiguration::class.java).also {
            if (services != null) it.services = ArrayList<String?>(services)
            if (noBuild) {
                it.isUpNoBuild = true
                it.runCliOptions = ""
            } else {
                it.isUpNoBuild = false
                // IDEA 的 DockerComposeDeploymentSourceType.isForceBuild 以 runCliOptions == "--build" 为准；
                // 只关掉 noBuild 不够，compose 有镜像时会跳过构建。
                it.runCliOptions = "--build"
            }
        }
    }.getOrNull()

private const val DEPLOY_TO_SERVER_CLASS =
    "com.intellij.remoteServer.impl.configuration.deployment.DeployToServerRunConfiguration"
private const val DEPLOYMENT_TASK_IMPL_CLASS =
    "com.intellij.remoteServer.impl.runtime.deployment.DeploymentTaskImpl"

private fun deployToServerOf(configuration: RunConfiguration): Any? =
    configuration.takeIf { InternalApi.isInstance(it, DEPLOY_TO_SERVER_CLASS) }

private fun deploymentSourceOf(configuration: RunConfiguration): DeploymentSource? =
    InternalApi.call(deployToServerOf(configuration), "getDeploymentSource") as? DeploymentSource

internal fun deploymentConfigurationOf(configuration: RunConfiguration): DockerDeploymentConfiguration? =
    InternalApi.call(deployToServerOf(configuration), "getDeploymentConfiguration") as? DockerDeploymentConfiguration

internal fun serverNameOf(configuration: RunConfiguration): String? =
    (InternalApi.call(deployToServerOf(configuration), "getServerName") as? String)
        ?.takeIf { it.isNotBlank() }

@Suppress("UNCHECKED_CAST")
private fun newDeploymentTask(
    source: DeploymentSource,
    configuration: DockerDeploymentConfiguration,
    project: Project,
    environment: com.intellij.execution.runners.ExecutionEnvironment?,
): DeploymentTask<DockerDeploymentConfiguration>? {
    val clazz = InternalApi.classOrNull(DEPLOYMENT_TASK_IMPL_CLASS) ?: return null
    val ctor = clazz.constructors.firstOrNull { it.parameterCount == 5 } ?: return null
    return runCatching {
        ctor.newInstance(source, configuration, project, null, environment)
    }.getOrNull() as? DeploymentTask<DockerDeploymentConfiguration>
}

internal fun dockerTargetInfo(
    project: Project,
    settings: com.intellij.execution.RunnerAndConfigurationSettings,
): DockerTargetInfo? {
    val configuration = settings.configuration
    val deployment = deploymentConfigurationOf(configuration) ?: return null
    val sourceType = deploymentSourceOf(configuration)?.type?.javaClass?.simpleName.orEmpty()
    val source = when {
        sourceType.contains("Compose", ignoreCase = true) -> "compose"
        sourceType.contains("Image", ignoreCase = true) -> "image"
        sourceType.contains("File", ignoreCase = true) -> "dockerfile"
        else -> "unknown"
    }
    val services = runCatching { deployment.services.orEmpty().filterNotNull() }.getOrDefault(emptyList())
    return DockerTargetInfo(
        source = source,
        sourceFilePath = runCatching { deployment.sourceFilePath }.getOrNull(),
        services = services,
        composeProjectName = runCatching { deployment.composeProjectName }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: composeProjectNameFor(project, settings),
    )
}

private fun dockerReport(
    project: Project,
    settings: com.intellij.execution.RunnerAndConfigurationSettings,
    result: RunTargetResult,
    run: DockerRun? = null,
    failure: String? = null,
    output: String = "",
    composeServices: ComposeProjectInfo? = null,
    warnings: List<String> = emptyList(),
): DockerRunReport {
    val target = run?.target ?: dockerTargetInfo(project, settings)
    return DockerRunReport(
        runConfig = settings.name,
        result = result,
        runId = run?.runID,
        output = output,
        composeProject = run?.composeProject() ?: target?.composeProjectName,
        source = target?.source,
        services = target?.services,
        build = if (target?.source == "compose") (run?.build ?: false) else null,
        composeServices = composeServices?.services.orEmpty(),
        startFailure = failure,
        warnings = warnings,
    )
}

private class DockerRunTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = runDockerDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val name = arguments.requiredString("runConfig") ?: return missingNameError()
        // 未声明的参数直接拒绝：之前 `force:true` / 拼错的 `servcies` 会被静默忽略。
        val allowed = setOf("runConfig", "projectPath", "runID", "services", "build")
        val unknown = arguments.keys - allowed
        if (unknown.isNotEmpty()) {
            return errorResult(
                "Unknown argument(s) for run_docker: ${unknown.joinToString(", ")}. " +
                    "Allowed: runConfig, runID, services, build.",
            )
        }
        val settings = findSettingsByName(project, name) ?: return unknownConfiguration(project, name)
        if (settings.type.id != DEPLOYMENT_CONFIGURATION_TYPE_ID) {
            return errorResult("\"${settings.name}\" is not a docker-deploy configuration.")
        }
        pruneDockerRuns()

        val runID = arguments.optionalString("runID")
        val servicesOverride = arguments.optionalStringList("services")
        val build = if (arguments.containsKey("build")) arguments.optionalBoolean("build", false) else null
        if (runID != null) {
            if (servicesOverride != null) {
                return errorResult("`services` only applies when starting a deployment; drop it when continuing with `runID`.")
            }
            if (build != null) {
                return errorResult("`build` only applies when starting a deployment; drop it when continuing with `runID`.")
            }
            return continueDeployment(project, settings, runID)
        }

        // 平台自己的「现在能不能跑」检查：Dockerfile 不存在、compose 文件缺失等
        // 会在这里给出明确原因，而不是等到启动后报「工作目录不存在」。
        cannotRunReason(settings, null)?.let { return errorResult(it) }

        val key = deploymentKey(project, settings)
        dockerInFlight[key]?.let { return alreadyDeploying(project, settings, it) }

        val lock = dockerDeploymentLock(key)

        // 只等「另一个调用正在触发」这一段；触发本身很快，等不到就如实说还没开始。
        // 这里等的是**触发**，不是部署，所以窗口跟 RUN_WAIT_MS 无关。
        val acquired = withTimeoutOrNull(TRIGGER_LOCK_WAIT_MS) {
            lock.lock()
            true
        } ?: false
        if (!acquired) {
            dockerInFlight[key]?.let { return alreadyDeploying(project, settings, it) }
            return McpToolCallResult.text(
                "Another call is still triggering a deployment of \"${settings.name}\". " +
                    "Nothing new was started; call again in a moment.",
                dockerReport(project, settings, RunTargetResult.ALREADY_DEPLOYING).toJson(),
            )
        }
        try {
            dockerInFlight[key]?.let { return alreadyDeploying(project, settings, it) }
            return startDeployment(project, settings, key, servicesOverride, build = build)
        } finally {
            lock.unlock()
        }
    }

    private fun alreadyDeploying(
        project: Project,
        settings: com.intellij.execution.RunnerAndConfigurationSettings,
        runID: String,
    ): McpToolCallResult {
        val run = dockerRuns[runID]
        val target = (run?.target ?: dockerTargetInfo(project, settings))?.describe()
        return McpToolCallResult.text(
            "Another deployment of \"${settings.name}\"${target?.let { " ($it)" } ?: ""} " +
                "is still in progress (runID: $runID). " +
                "Call `run_docker` again with this `runID` to wait for its result. " +
                "Docker deployments cannot be cancelled, so do not start a second one.",
            dockerReport(project, settings, RunTargetResult.ALREADY_DEPLOYING, run).toJson(),
        )
    }

    private suspend fun startDeployment(
        project: Project,
        settings: com.intellij.execution.RunnerAndConfigurationSettings,
        key: String,
        /** `null` = 用配置自己的选择；空列表 = 显式“所有服务”；非空 = 只部署这些服务。 */
        servicesOverride: List<String>?,
        /** 第几次尝试（0 = 首次），接口层退避重试用。 */
        attempt: Int = 0,
        /** null = 调用方没传，按 compose 默认 false；true/false = 显式指定。 */
        build: Boolean? = null,
    ): McpToolCallResult {
        val configuration = settings.configuration
        if (!InternalApi.isInstance(configuration, DEPLOY_TO_SERVER_CLASS)) {
            return errorResult("Deployment of \"${settings.name}\" failed: this is not a deploy-to-server run configuration.")
        }
        val serverName = serverNameOf(configuration)
            ?: return errorResult("Deployment of \"${settings.name}\" failed: no Docker server is selected.")
        val source = deploymentSourceOf(configuration)
            ?: return errorResult("Deployment of \"${settings.name}\" failed: the configuration has no deployment source.")
        val deploymentConfiguration = deploymentConfigurationOf(configuration)
            ?: return errorResult("Deployment of \"${settings.name}\" failed: the deployment is not a Docker configuration.")
        val environment = buildRunEnvironment(project, settings)
            ?: return errorResult("Deployment of \"${settings.name}\" failed: the IDE could not build an execution environment.")
        val server = dockerServer(project, serverName)
            ?: return errorResult("Deployment of \"${settings.name}\" failed: Docker server \"$serverName\" is not registered in the IDE.")

        val target = dockerTargetInfo(project, settings)?.let { info ->
            if (servicesOverride == null) info else info.copy(services = servicesOverride)
        }
        val compose = target?.source == "compose"
        if (servicesOverride != null && !compose) {
            return errorResult(
                "`services` only applies to compose deployments; \"${settings.name}\" is " +
                    (target?.source ?: "an unknown source") + ".",
            )
        }
        if (build != null && !compose) {
            return errorResult(
                "`build` only applies to compose deployments; \"${settings.name}\" is " +
                    (target?.source ?: "an unknown source") + ".",
            )
        }
        val allowBuild = build ?: false
        val effectiveServices = servicesOverride ?: target?.services.orEmpty()
        val composeInfo = if (compose) composeServicesInfo(project, target.sourceFilePath) else null
        if (compose && effectiveServices.isNotEmpty()) {
            val info = composeInfo
                ?: return errorResult(
                    "Deployment of \"${settings.name}\" failed: could not read compose file " +
                        "\"${target.sourceFilePath}\" to validate services/build.",
                )
            val unknown = effectiveServices.filterNot { it in info.names }
            if (unknown.isNotEmpty()) {
                return errorResult(
                    "Unknown compose service(s) for \"${settings.name}\": ${unknown.joinToString(", ")}. " +
                        "Available: ${info.names.sorted().joinToString(", ")}.",
                )
            }
            if (allowBuild) {
                val noBuild = effectiveServices.filterNot { it in info.withBuild }
                if (noBuild.isNotEmpty()) {
                    return errorResult(
                        "Cannot set build=true for ${noBuild.joinToString(", ") { "\"$it\"" }}: " +
                            "no build section in \"${target.sourceFilePath}\" (or its includes). " +
                            "Use build=false, or remove ${if (noBuild.size == 1) "it" else "them"} from services.",
                    )
                }
            }
        }
        val effectiveConfiguration = if (compose || servicesOverride != null) {
            deploymentConfiguration.copyForDeployment(servicesOverride, noBuild = compose && !allowBuild)
                ?: return errorResult(
                    "Deployment of \"${settings.name}\" failed: could not apply services/build overrides to " +
                        "this Docker configuration.",
                )
        } else {
            deploymentConfiguration
        }
        val task = newDeploymentTask(source, effectiveConfiguration, project, environment)
            ?: return errorResult(
                "Deployment of \"${settings.name}\" failed: the IDE deployment task API is unavailable.",
            )
        val dockerManager = DockerServerRuntimesManager.getInstance(project)
        // 复用：`RemoteServer` 实例已按 (项目, server 名) 缓存，`getOrCreateConnection` 按实例复用已有连接；
        // 这里直接建立 / 复用连接，避免拿到 "not connected" 的旧 runtime。
        val serverRuntime = try {
            dockerModelLock.withLock { dockerManager.getOrCreateConnection(server).awaitCompat() }
        } catch (t: Throwable) {
            return errorResult(
                "Deployment of \"${settings.name}\" failed: could not connect to Docker server \"$serverName\": " +
                    (t.message ?: t::class.java.simpleName),
            )
        }
        // 容器可能被外部（CLI / 另一个工具）删掉，manager 里留着已 dispose 的 ComposeApplicationRuntime；
        // 触发前把这种死条目摘掉，避免 deploy 复用它。
        //
        // 这里**不再**先调 `getRuntimes()`：它会在 deploy 之前额外跑一轮 docker CLI（多开 SSH channel），
        // 实测 Docker-over-SSH 的 sshj 在并发开 channel 时容易把连接搞断（PROTOCOL_ERROR）。
        val deferred = try {
            dockerModelLock.withLock {
                dropDisposedComposeProjects(serverRuntime.runtimesManager)
                detachComposeProject(serverRuntime.runtimesManager, target?.composeProjectName)
                serverRuntime.runtimesManager.deploy<com.intellij.docker.runtimes.DockerRuntimeBase>(task)
            }
        } catch (t: Throwable) {
            dockerLogger.warn("docker deploy() threw: ${t::class.java.name}: ${t.message}", t)
            throw t
        }

        val run = DockerRun(
            runID = newRunId('d'),
            key = key,
            runConfig = settings.name,
            expectedName = target?.composeProjectName ?: source.presentableName,
            target = target,
            deferred = deferred,
            servicesOverride = servicesOverride,
            attempt = attempt,
            build = build,
            composeServiceNames = composeInfo?.names,
        )
        registerDockerRun(run)
        // 必须在部署开始后立刻接管：终端管道结束后会被 cancel，晚一步就只能拿到 exit code。
        run.capture = startDockerCapture(deferred)

        val wait = waitDockerRun(deferred, RUN_WAIT_MS)
        val runningText =
            "\"${settings.name}\" (" +
                (run.target?.describe() ?: "docker") +
                ") is deploying (runID: ${run.runID}). Call `run_docker` again with this " +
                "`runID` to wait for the result; each call waits up to " +
                "${RUN_WAIT_MS / 1000}s and returns as soon as the deployment ends. " +
                "Do not sleep and do not start a second deployment."
        return handleWaitResult(project, settings, key, run, wait, runningText)
    }

    /** 启动与续查共用的等待结果处理：运行中（含停滞检测）/ 成功 / 失败。 */
    private suspend fun handleWaitResult(
        project: Project,
        settings: com.intellij.execution.RunnerAndConfigurationSettings,
        key: String,
        run: DockerRun,
        wait: DockerWait,
        runningText: String,
    ): McpToolCallResult = when (wait) {
        DockerWait.Running -> {
            val output = runningOutput(run)
            if (run.stalled()) {
                dockerLogger.warn(
                    "docker stall ${run.runID}: no progress for ${(System.currentTimeMillis() - run.lastProgressAt) / 1000}s; " +
                        "killing compose process and retrying",
                )
                killStalledCompose(run)
                return handleDeploymentFailure(
                    project,
                    settings,
                    key,
                    run,
                    IllegalStateException("deployment stalled for ${DOCKER_STALL_MS / 1000}s without progress"),
                )
            }
            McpToolCallResult.text(
                runningText + (output?.let { "\n\nDeployment output so far (tail):\n$it" } ?: ""),
                dockerReport(project, settings, RunTargetResult.DEPLOYING, run, output = output.orEmpty()).toJson(),
            )
        }

        is DockerWait.Done -> {
            finishDockerRun(run, "DEPLOYED", null, wait.runtime)
            run.reported = true
            deployedResult(project, settings, run, wait.runtime)
        }

        is DockerWait.Failed -> handleDeploymentFailure(project, settings, key, run, wait.error)
    }

    private suspend fun continueDeployment(
        project: Project,
        settings: com.intellij.execution.RunnerAndConfigurationSettings,
        runID: String,
    ): McpToolCallResult {
        val run = dockerRuns[runID]
            ?: return McpToolCallResult.error(
                unknownRunMessage(runID, "deployment"),
                buildJsonObject { put("runID", runID) },
            )
        if (run.runConfig != settings.name) {
            return errorResult(
                "runID \"$runID\" belongs to \"${run.runConfig}\", not \"${settings.name}\".",
            )
        }
        if (run.reported) {
            return McpToolCallResult.text(
                "Deployment run $runID already finished (${run.status ?: "unknown"}); the result was already " +
                    "returned. Do not call again with this runID.",
                dockerReport(
                    project,
                    settings,
                    if (run.status == "DEPLOYED") RunTargetResult.DEPLOYED else RunTargetResult.FAILED,
                    run,
                    failure = run.failure,
                ).toJson(),
            )
        }

        val wait = waitDockerRun(run.deferred, RUN_WAIT_MS)
        val runningText =
            "Deployment of \"${settings.name}\" (" +
                (run.target?.describe() ?: "docker") +
                ") is still in progress after waiting ${RUN_WAIT_MS / 1000}s " +
                "(runID: $runID). Call `run_docker` again with the same `runID`; do not sleep, " +
                "do not start another deployment."
        return handleWaitResult(project, settings, deploymentKey(project, settings), run, wait, runningText)
    }

    /**
     * 成功返回要把「起了什么、现在是什么状态」一起给出去。
     *
     * 只回一句 DEPLOYED 时，模型只能再 SSH 上去 `docker ps` 才知道谁退出了、谁 healthy——
     * 这正是工具该替它做完的一步。
     */
    private suspend fun deployedResult(
        project: Project,
        settings: com.intellij.execution.RunnerAndConfigurationSettings,
        run: DockerRun,
        runtime: Any?,
    ): McpToolCallResult {
        val snapshot = settledComposeSnapshot(project, run, runtime)
        val warnings = if (snapshot == null || snapshot.services.isEmpty()) {
            listOf("IDE Docker model did not expose the compose project yet; service states are unavailable. Call docker_status to refresh.")
        } else emptyList()
        val report = dockerReport(
            project,
            settings,
            RunTargetResult.DEPLOYED,
            run,
            composeServices = snapshot,
            warnings = warnings,
        )
        val text = buildString {
            append("Deployed \"${settings.name}\" (")
            append(run.target?.describe() ?: "docker")
            append(") to DEPLOYED")
            run.composeProject()?.let { append(" (deployment $it)") }
            if (run.target?.source == "compose") {
                if (run.build == true) {
                    append(", build=true (compose context synced and built)")
                } else {
                    append(
                        ", build=false (existing images only; source was not rebuilt — " +
                            "pass build:true to build from the compose context)",
                    )
                }
            }
            append(".")
            append(composeServiceSummary(snapshot))
        }
        return McpToolCallResult.text(text, report.toJson())
    }

    /**
     * 部署失败统一入口：IDE runtime 生命周期冲突按 500ms → 1s → 2s 退避重试，
     * 其余失败直接返回（带输出末尾）。
     */
    private suspend fun handleDeploymentFailure(
        project: Project,
        settings: com.intellij.execution.RunnerAndConfigurationSettings,
        key: String,
        run: DockerRun,
        error: Throwable,
    ): McpToolCallResult {
        if (isRetryableDockerFailure(error, run.attempt) && run.attempt < DOCKER_RETRY_DELAYS.size) {
            val waitMs = DOCKER_RETRY_DELAYS[run.attempt]
            dockerLogger.info(
                "docker retry ${run.attempt + 1}/${DOCKER_RETRY_DELAYS.size} of \"${settings.name}\" " +
                    "in ${waitMs}ms after ${error::class.java.simpleName}",
            )
            finishDockerRun(run, "FAILED", "retrying after runtime conflict", null)
            run.reported = true
            delay(waitMs)
            return startDeployment(project, settings, key, run.servicesOverride, run.attempt + 1, run.build)
        }
        return failureResult(project, settings, run, error)
    }

    /** 失败返回带上部署输出末尾；拿不到时才只剩 exit code。 */
    private suspend fun failureResult(
        project: Project,
        settings: com.intellij.execution.RunnerAndConfigurationSettings,
        run: DockerRun,
        error: Throwable,
    ): McpToolCallResult {
        val base = dockerFailureText(error.message ?: error::class.java.simpleName, settings.name)
        // 部署结束这一刻各读一次：日志页的终端缓冲是完整的那一份；
        // 没有日志页时，管道缓冲还在我们手里。两者都空才退回 exit code。
        val output = dockerOutputTail(deploymentLogTextSafely(run.deferred))
            ?: dockerOutputTail(run.capture?.text(0))
        // 最常见的一种误判：日志里是 `up --no-build`，agent 以为「docker-deploy 不会构建」，
        // 于是绕成 upload + 远端 build。镜像不存在时直接把 build:true 说出来。
        val buildHint = if (
            run.target?.source == "compose" &&
            run.build != true &&
            output != null &&
            MISSING_IMAGE.containsMatchIn(output)
        ) {
            "This run used build=false (--no-build). If the image is built from this project's " +
                "compose `build:` section, retry with `build: true` — the IDE syncs the compose " +
                "build context and Compose builds it; no separate upload is needed."
        } else {
            null
        }
        val reason = buildString {
            append(base)
            buildHint?.let { append("\n\nHint: ").append(it) }
            if (output != null) append("\n\nDeployment output (tail):\n").append(output)
        }
        finishDockerRun(run, "FAILED", reason, null)
        run.reported = true
        return McpToolCallResult.error(
            "Deployment of \"${settings.name}\" failed: $reason",
            dockerReport(
                project,
                settings,
                RunTargetResult.FAILED,
                run,
                failure = reason,
                output = output.orEmpty(),
            ).toJson(),
        )
    }
}

/**
 * 从本地 compose 文件里读 `name:`，拿不到就用文件所在目录名（compose 的默认 project 名）。
 * 部署器可能会把 compose 文件复制到临时位置，单靠路径匹配不到，所以用这个兜底。
 */
internal val COMPOSE_NAME_LINE = Regex("(?m)^\\s*name:\\s*(\\S+)")
