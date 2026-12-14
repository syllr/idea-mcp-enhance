package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.docker.DockerCloudConfiguration
import com.intellij.docker.DockerDeploymentConfiguration
import com.intellij.docker.DockerServerRuntimesManager
import com.intellij.docker.runtimes.ComposeApplicationRuntime
import com.intellij.docker.runtimes.DockerDeferredRuntime
import com.intellij.execution.RunManager
import com.intellij.mcpserver.McpTool
import com.intellij.openapi.diagnostic.Logger
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.remoteServer.configuration.RemoteServer
import com.intellij.remoteServer.configuration.RemoteServersManager
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.remoteServer.configuration.deployment.DeploymentSource
import com.intellij.remoteServer.runtime.deployment.DeploymentTask
import com.intellij.util.xmlb.XmlSerializer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.concurrent.CompletableFuture
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Docker 专属工具。
 *
 * 为什么单独一个 provider：这些类引用 `com.intellij.docker.*`，只有在 Docker 插件存在时才应加载。
 * 注册在 `META-INF/docker.xml`，由 `mcpserver.xml` 的 optional 依赖链控制。
 *
 * 为什么不用 `ServerConnection`：Air 的 split 模式下 remoteServers 的部署模型在 frontend，
 * MCP 工具在 backend，读不到部署记录。Docker 自己的后端模型（`DockerServerRuntimesManager`
 * → `DockerRuntimesManager.deploy(...).await()`）在 backend，同步返回结果。
 */
class DockerToolsProvider : McpToolsProvider {
    override fun getTools(): List<McpTool> = listOf(
        DockerRunTool(),
        ListComposeProjectsTool(),
        DockerStatusTool(),
        ListDockerDeploymentsTool(),
    )
}

/**
 * 同一配置的部署单飞：只在「检查 + 触发 + 登记」期间持有，不再跨整个部署。
 *
 * 部署可以在第一次调用返回后继续跑（`DockerDeferredRuntime` 有自己的 scope），
 * 单飞由 [dockerInFlight] 这张 `配置 → runID` 表保证，而不是靠长期持锁。
 */
private val dockerLogger = Logger.getInstance("idea-mcp-enhance.docker")

private val dockerDeploymentLocks = ConcurrentHashMap<String, Mutex>()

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

/** 把进度里的易变部分去掉，只留“做什么”；用于判断是否真的有新进展。 */
private fun progressSignature(text: String): String =
    text.replace(Regex("\\d+(?:\\.\\d+)?s"), "")
        .replace(Regex("[⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏]"), "")
        .replace(Regex("\\s+"), " ")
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

/**
 * Docker 模型查询 / 部署触发共用一把锁：它们都会新开 Docker CLI → SSH channel，
 * 并发开 channel 会撞上 sshj 的 PROTOCOL_ERROR（unknown channel），把部署挂死。
 * 只锁「建连接 + 发起查询/触发」这一段，不覆盖整个部署过程。
 */
private val dockerModelLock = Mutex()

/** 一次还没被取走结果的部署。 */
private class DockerRun(
    val runID: String,
    val key: String,
    val runConfig: String,
    /** 触发时能算出的项目名（compose 的 `name:` 或目录名），用于在 runtime 落地前给出可读名字。 */
    val expectedName: String?,
    /** 这条 run 实际部署的粒度（可能来自本次调用的 `services` 覆盖，而不是配置本身）。 */
    val target: DockerTargetInfo?,
    val deferred: DockerDeferredRuntime<*>,
    /** 本次调用的 services 覆盖；重试时要原样带上。 */
    val servicesOverride: List<String>? = null,
    /** 第几次尝试（0 = 首次），接口层退避重试用。 */
    val attempt: Int = 0,
    /** build=true 允许构建；false/缺省 = --no-build。重试时原样带上。 */
    val build: Boolean? = null,
) {
    val startedAt: Long = System.currentTimeMillis()

    /** 结果已经交给模型：再传同一个 runID 必须拒绝，不能把终态反复回放。 */
    @Volatile var reported: Boolean = false
    @Volatile var doneAt: Long? = null
    @Volatile var status: String? = null
    @Volatile var failure: String? = null
    @Volatile var resolvedName: String? = null
    /** 部署输出旁路捕获；UI 没打开 Docker 终端时，它是唯一能拿到 compose 报错的地方。 */
    @Volatile var capture: DockerOutputCapture? = null
    /** 最近一次“有实际进展”的时间与输出签名，用来识别卡死。 */
    @Volatile var lastProgressAt: Long = startedAt
    @Volatile var lastProgressSignature: String? = null
}

private val dockerRuns = ConcurrentHashMap<String, DockerRun>()

/** 还没到终态的部署；查询 Docker 模型前先看它，避免部署期间再开 CLI/SSH channel。 */
private fun activeDockerRuns(): List<DockerRun> =
    dockerRuns.values.filter { it.doneAt == null }

/** 配置 key → runID。既做单飞，也给 `docker_status.deploying` 用。 */
private val dockerInFlight = ConcurrentHashMap<String, String>()

/**
 * `(项目, server 名) → RemoteServer 实例`。
 *
 * `getOrCreateConnection` 按实例缓存连接；每次都重新 `firstOrNull` 一遍虽然通常能拿到同一个对象，
 * 但显式缓存能保证“同一条 Docker 连接”这件事不依赖 RemoteServersManager 的实现细节。
 */
private val dockerServers = ConcurrentHashMap<String, RemoteServer<DockerCloudConfiguration>>()

private fun dockerServer(project: Project, serverName: String): RemoteServer<DockerCloudConfiguration>? {
    val key = "${project.basePath ?: project.name}::$serverName"
    dockerServers[key]?.let { return it }
    @Suppress("UNCHECKED_CAST")
    val resolved = RemoteServersManager.getInstance().servers
        .firstOrNull { it.name == serverName } as? RemoteServer<DockerCloudConfiguration>
        ?: return null
    dockerServers[key] = resolved
    return resolved
}

private fun deploymentKey(project: Project, settings: com.intellij.execution.RunnerAndConfigurationSettings): String =
    "${project.basePath ?: project.name}::${settings.name}"

/**
 * 清理已结束的部署：释放单飞占位、保留结果一小段时间给迟到的续查。
 *
 * `DockerDeferredRuntime` 自带 job，完成后 `isActive` 变 false —— 不依赖我们的等待协程，
 * 因为第一次调用可能早就返回了。
 */
/** jobState 显示已完成/取消才算结束；刚创建还没启动不算。 */
private fun DockerRun.hasEnded(): Boolean {
    val jobState = InternalApi.call(deferred, "getJobState")
    val state = InternalApi.call(jobState, "getValue")
    if (state != null && (InternalApi.boolCall(state, "isCompleted") || InternalApi.boolCall(state, "isCancelled"))) {
        return true
    }
    // 兜底：jobState 不可用时，给刚创建的 run 5s 宽限，避免“尚未启动”被当成结束。
    return !deferred.isActive && System.currentTimeMillis() - startedAt > 5_000
}

private fun pruneDockerRuns() {
    val now = System.currentTimeMillis()
    for ((id, run) in dockerRuns) {
        if (run.doneAt == null && run.hasEnded()) {
            run.doneAt = now
            dockerInFlight.remove(run.key, id)
        }
        val doneAt = run.doneAt
        if (doneAt != null && now - doneAt > RUN_KEEP_MS) {
            dockerRuns.remove(id, run)
            dockerInFlight.remove(run.key, id)
            run.capture?.stop()
        }
    }
    while (dockerRuns.size > RUN_MAX) {
        val oldest = dockerRuns.entries.firstOrNull { it.value.doneAt != null } ?: break
        dockerRuns.remove(oldest.key, oldest.value)
        dockerInFlight.remove(oldest.value.key, oldest.key)
        oldest.value.capture?.stop()
    }
}

private suspend fun <T> CompletableFuture<T>.awaitCompat(): T =
    suspendCancellableCoroutine { continuation ->
        whenComplete { value, error ->
            if (error != null) continuation.resumeWithException(error) else continuation.resume(value)
        }
        continuation.invokeOnCancellation { cancel(true) }
    }

private sealed interface DockerWait {
    data class Done(val runtime: Any?) : DockerWait
    data class Failed(val error: Throwable) : DockerWait
    data object Running : DockerWait

    fun reason(): String? = (this as? Failed)?.let { it.error.message ?: it.error::class.java.simpleName }
}

private class DockerResolved(val runtime: Any?)

/** 部署输出旁路捕获的字节上限；只保留尾部，够定位报错。 */
private const val DOCKER_CAPTURE_LIMIT = 128 * 1024

/** compose 以 `--no-build` 跑、但镜像确实不存在时的典型输出。 */
private val MISSING_IMAGE = Regex(
    "No such image|pull access denied|manifest unknown|not found: manifest",
    RegexOption.IGNORE_CASE,
)

private val dockerCaptureScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * 旁路读取部署终端，只保留末尾固定字节。
 *
 * 为什么必须读：Docker 插件把 `docker compose` 的 stdout/stderr 写进一个**单消费者**管道，
 * 异常只带 exit code；部署结束管道就被 cancel，缓冲随之丢弃。不在这里接一份，模型永远只能
 * 看到“exit code 1”，真实报错要靠人上机器翻 journalctl。
 */
private class DockerOutputCapture(private val input: java.io.InputStream) {
    private val bytes = java.io.ByteArrayOutputStream()
    @Volatile private var finished = false

    private val job = dockerCaptureScope.launch {
        val buffer = ByteArray(8192)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                synchronized(bytes) {
                    bytes.write(buffer, 0, read)
                    val overflow = bytes.size() - DOCKER_CAPTURE_LIMIT
                    if (overflow > 0) {
                        val kept = bytes.toByteArray().copyOfRange(overflow, bytes.size())
                        bytes.reset()
                        bytes.write(kept)
                    }
                }
            }
        } catch (_: Throwable) {
            // 管道关闭 / UI 抢先消费，都按“没有更多输出”处理。
        } finally {
            finished = true
        }
    }

    /** 等读协程收尾最多 [timeoutMs]，返回原始文本（可能含终端控制序列）。 */
    suspend fun text(timeoutMs: Long = 500): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!finished && System.currentTimeMillis() < deadline) delay(20)
        return synchronized(bytes) { String(bytes.toByteArray(), Charsets.UTF_8) }
    }

    fun stop() {
        job.cancel()
    }
}

/** 部署一开始就接管终端管道；拿不到管道时返回 null（工具退化为只有 exit code）。 */
private fun startDockerCapture(deferred: DockerDeferredRuntime<*>): DockerOutputCapture? {
    // 如果 Services 里的部署日志标签页已经打开，它才是这份流的正常消费者；
    // 两个消费者会各拿到一部分输出，所以此时不抢，宁可只有 exit code。
    if (uiOwnsDeploymentLog(deferred)) return null
    return runCatching { DockerOutputCapture(deferred.pipe.terminalOutput) }.getOrNull()
}

/**
 * 部署进行中的输出末尾。
 *
 * 只读内存里的捕获缓冲，不查询 Docker 模型：部署期间再开一轮 CLI / SSH 查询，
 * 正好会加一条到远端 daemon 的连接（Docker-over-SSH 只允许一条），可能把部署自己挤断。
 */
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
    val project = run.target?.composeProjectName ?: return
    val file = run.target?.sourceFilePath?.substringAfterLast('/') ?: return
    runCatching {
        val matched = ProcessHandle.allProcesses()
            .filter { handle ->
                val cmd = handle.info().commandLine().orElse("")
                cmd.contains("compose", ignoreCase = true) && cmd.contains(project) && cmd.contains(file)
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

/** 只读地看一眼详情面板里有没有日志标签页；不创建、不刷新任何东西。 */
private fun uiOwnsDeploymentLog(deferred: DockerDeferredRuntime<*>): Boolean =
    runCatching {
        val manager = deferred.javaClass.methods
            .firstOrNull { it.name == "getTabManager" && it.parameterCount == 0 }
            ?.invoke(deferred)
        val tabs = manager?.javaClass?.getMethod("getTabs")?.invoke(manager) as? List<*> ?: emptyList<Any>()
        tabs.any { tab -> tab != null && tab.javaClass.simpleName.contains("Log", ignoreCase = true) }
    }.getOrDefault(false)

/**
 * 部署日志页存在时，从它的终端缓冲里读文本。
 *
 * 部署输出是单消费者终端流：日志页在，它就是那个消费者，我们不能再读管道，否则两边都只剩一半。
 * 日志页的实现是 `TerminalHandlerImpl` → `TerminalWidget`，内容在 `TerminalWidget.getText()`。
 */
private fun deploymentLogText(deferred: DockerDeferredRuntime<*>): String? =
    runCatching {
        val manager = deferred.javaClass.methods
            .firstOrNull { it.name == "getTabManager" && it.parameterCount == 0 }
            ?.invoke(deferred) ?: return@runCatching null
        val tabs = manager.javaClass.getMethod("getTabs").invoke(manager) as? List<*> ?: return@runCatching null
        val logTab = tabs.firstOrNull { it != null && it.javaClass.simpleName.contains("Log", ignoreCase = true) }
            ?: return@runCatching null
        val panel = declaredMethod(logTab.javaClass, "getMyLogsPanel")?.invoke(logTab) ?: return@runCatching null
        val handler = fieldOf(panel.javaClass, "myHandler")?.get(panel) ?: return@runCatching null
        val terminal = fieldOf(handler.javaClass, "myTerminalWidget")?.get(handler) ?: return@runCatching null
        terminal.javaClass.methods
            .firstOrNull { it.name == "getText" && it.parameterCount == 0 }
            ?.apply { isAccessible = true }
            ?.invoke(terminal)
            ?.let { it as? CharSequence }
            ?.toString()
    }.getOrNull()

/** 沿继承链找字段；实际实现类在子类里声明，字段也可能在父类。 */
private fun fieldOf(type: Class<*>, name: String): java.lang.reflect.Field? =
    generateSequence(type) { it.superclass }
        .flatMap { it.declaredFields.asSequence() }
        .firstOrNull { it.name == name }
        ?.apply { isAccessible = true }

/** 沿继承链找方法：实际 tab 是 `DockerBuildLogTab`，属性 getter 声明在它的父类上。 */
private fun declaredMethod(type: Class<*>, name: String): java.lang.reflect.Method? =
    generateSequence(type) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .firstOrNull { it.name == name }
        ?.apply { isAccessible = true }

/** 读终端组件要在读动作里做；在部署协程里直接调用会被平台拒绝。 */
private fun deploymentLogTextSafely(deferred: DockerDeferredRuntime<*>): String? =
    runCatching {
        com.intellij.openapi.application.ReadAction.compute<String?, Throwable> {
            deploymentLogText(deferred)
        }
    }.getOrNull()

/**
 * 等部署结果，最多等 [timeoutMs]。
 *
 * 只取消**等待**，不取消部署本身：`withTimeoutOrNull` 超时后 deferred 仍在自己的 scope 里跑，
 * 下一次带 runID 的调用可以继续 `await` 它。
 */
private suspend fun waitDockerRun(deferred: DockerDeferredRuntime<*>, timeoutMs: Long): DockerWait {
    val result: Any? = withTimeoutOrNull(timeoutMs) {
        try {
            DockerResolved(deferred.await())
        } catch (c: CancellationException) {
            // 调用方自己被取消（超时 / 请求取消）→ 原样抛出；
            // deferred 自己被取消（IDE runtime 冲突）→ 当成失败，交给退避重试。
            if (!currentCoroutineContext().isActive) throw c
            dockerLogger.info("deployment job cancelled while the call was active; retrying")
            c
        } catch (t: Throwable) {
            t
        }
    }
    val wait = when (result) {
        null -> DockerWait.Running
        is Throwable -> {
            dockerLogger.warn("Docker deployment failed", result)
            DockerWait.Failed(result)
        }
        is DockerResolved -> DockerWait.Done(result.runtime)
        else -> DockerWait.Running
    }
    return wait
}

/**
 * Docker 插件在部署过程中把 compose 项目运行时挂进 `myComposeProjects`，`deploy()` 会复用同名运行时。
 * 一旦那个运行时被外部（面板里的 Remove / Disconnect、上一次失败的部署）处置掉，复用就会抛
 * "parent has already been disposed"，之后这条配置再也部署不了。
 *
 * 这里在触发前把**已经 disposed** 的条目摘掉：`removeWithoutDisposing` 不会再次 dispose 它，
 * 所以不会触发 dispose 级联；活着的运行时一律不动。
 *
 * 只能反射：字段是 private，`DisposeOnRemoveMap` 也是包内可见的。
 */
/**
 * 部署前把同一 compose 项目的旧 runtime 摘掉（不 dispose）。
 *
 * 不摘会命中 Docker 插件 `deploy()` 的复用分支：`appendDeploymentTask` 之后把旧
 * `ComposeApplicationRuntime` 从 `myComposeProjects` 里 remove（等于 dispose），
 * 正在跑的部署 coroutine 跟着被取消 —— 表现就是 `LazyDeferredCoroutine was cancelled`
 * 或永远不完成、一直 DEPLOYING。
 */
private fun detachComposeProject(manager: com.intellij.docker.DockerRuntimesManager, projectName: String?) {
    if (projectName.isNullOrBlank()) return
    runCatching {
        val field = manager.javaClass.getDeclaredField("myComposeProjects")
        field.isAccessible = true
        val map = field.get(manager) as? MutableMap<*, *> ?: return
        if (!map.containsKey(projectName)) return
        val remove = map.javaClass.getMethod("removeWithoutDisposing", Any::class.java)
        remove.isAccessible = true
        remove.invoke(map, projectName)
    }.getOrElse { dockerLogger.warn("could not detach compose project \"$projectName\"", it) }
}

private fun dropDisposedComposeProjects(manager: com.intellij.docker.DockerRuntimesManager) {
    try {
        val field = manager.javaClass.getDeclaredField("myComposeProjects")
        field.isAccessible = true
        val map = field.get(manager) as? MutableMap<*, *> ?: return
        val remove = map.javaClass.getMethod("removeWithoutDisposing", Any::class.java)
        remove.isAccessible = true
        for ((key, value) in map.entries.toList()) {
            if (value !is ComposeApplicationRuntime || !Disposer.isDisposed(value)) continue
            dockerLogger.info("dropping disposed compose runtime \"$key\"")
            remove.invoke(map, key)
        }
    } catch (t: Throwable) {
        dockerLogger.warn("could not drop disposed compose runtimes", t)
    }
}

/** 记下终态：从单飞表里摘掉，结果留给续查（标记已上报由调用方决定）。 */
/** 最近一次部署结果：Compose 成功后 IDE 有项目记录，Dockerfile/Image 与失败只能靠这里。 */
private data class DockerLastResult(val status: String, val statusText: String, val at: Long)

private val dockerLastResults = ConcurrentHashMap<String, DockerLastResult>()

private fun finishDockerRun(run: DockerRun, status: String, failure: String?, runtime: Any?) {
    run.status = status
    run.failure = failure
    run.doneAt = run.doneAt ?: System.currentTimeMillis()
    dockerInFlight.remove(run.key, run.runID)
    (runtime as? ComposeApplicationRuntime)?.composeProjectName?.let { run.resolvedName = it }
    val text = when {
        failure != null -> failure
        else -> run.target?.describe() ?: run.target?.source ?: "docker"
    }
    dockerLastResults[run.key] = DockerLastResult(status, text, System.currentTimeMillis())
}

private fun DockerRun.composeProject(): String? = resolvedName ?: expectedName

/**
 * 一条 `docker-deploy` 配置到底部署什么。
 *
 * Docker 插件的粒度不是一个“compose 项目”，而是**一条配置 = (server, 源, 可选的服务子集)**：
 * - 源有三种：Dockerfile、Docker Image、Compose 文件；
 * - compose 源上还有 `services`：空 = 整个项目的所有服务，非空 = 只部署这些服务
 *   （编辑器里 compose 文件行号旁的 ▶ 就是这么产生的：文件头一个“整体”，每个服务一个“单服务”）。
 */
private data class DockerTargetInfo(
    val source: String,
    val sourceFilePath: String?,
    val services: List<String>,
    val composeProjectName: String?,
) {
    fun describe(): String = when (source) {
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

private fun deploymentConfigurationOf(configuration: RunConfiguration): DockerDeploymentConfiguration? =
    InternalApi.call(deployToServerOf(configuration), "getDeploymentConfiguration") as? DockerDeploymentConfiguration

private fun serverNameOf(configuration: RunConfiguration): String? =
    (InternalApi.call(deployToServerOf(configuration), "getServerName") as? String)
        ?.takeIf { it.isNotBlank() }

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

private fun dockerTargetInfo(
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
): RunTargetReport {
    val target = run?.target ?: dockerTargetInfo(project, settings)
    return RunTargetReport(
        runConfig = settings.name,
        kind = RunTargetKind.DOCKER,
        result = result,
        triggered = run != null && result != RunTargetResult.ALREADY_DEPLOYING,
        runContent = false,
        startFailure = failure,
        runId = run?.runID,
        output = output,
        composeProject = run?.composeProject() ?: target?.composeProjectName,
        source = target?.source,
        services = target?.services,
        build = if (target?.source == "compose") (run?.build ?: false) else null,
        composeServices = composeServices?.services?.map {
            ComposeServiceState(it.name, it.status, it.containers, it.containerStates)
        }.orEmpty(),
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

        val lock = dockerDeploymentLocks.computeIfAbsent(key) { Mutex() }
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
                dockerReport(project, settings, RunTargetResult.ALREADY_DEPLOYING).toDockerJson(),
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
            dockerReport(project, settings, RunTargetResult.ALREADY_DEPLOYING, run).toDockerJson(),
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
        if (compose && effectiveServices.isNotEmpty()) {
            val info = composeServicesInfo(project, target?.sourceFilePath)
                ?: return errorResult(
                    "Deployment of \"${settings.name}\" failed: could not read compose file " +
                        "\"${target?.sourceFilePath}\" to validate services/build.",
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
                            "no build section in \"${target?.sourceFilePath}\" (or its includes). " +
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
        )
        dockerRuns[run.runID] = run
        dockerInFlight[key] = run.runID
        // 必须在部署开始后立刻接管：终端管道结束后会被 cancel，晚一步就只能拿到 exit code。
        run.capture = startDockerCapture(deferred)

        return when (val wait = waitDockerRun(deferred, RUN_WAIT_MS)) {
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
                    "\"${settings.name}\" (" +
                        (run.target?.describe() ?: "docker") +
                        ") is deploying (runID: ${run.runID}). Call `run_docker` again with this " +
                        "`runID` to wait for the result; each call waits up to " +
                        "${RUN_WAIT_MS / 1000}s and returns as soon as the deployment ends. " +
                        "Do not sleep and do not start a second deployment." +
                        (output?.let { "\n\nDeployment output so far (tail):\n$it" } ?: ""),
                    dockerReport(project, settings, RunTargetResult.DEPLOYING, run, output = output.orEmpty()).toDockerJson(),
                )
            }

            is DockerWait.Done -> {
                finishDockerRun(run, "DEPLOYED", null, wait.runtime)
                run.reported = true
                deployedResult(project, settings, run, wait.runtime)
            }

            is DockerWait.Failed -> handleDeploymentFailure(project, settings, key, run, wait.error)
        }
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
                ).toDockerJson(),
            )
        }

        return when (val wait = waitDockerRun(run.deferred, RUN_WAIT_MS)) {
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
                        deploymentKey(project, settings),
                        run,
                        IllegalStateException("deployment stalled for ${DOCKER_STALL_MS / 1000}s without progress"),
                    )
                }
                McpToolCallResult.text(
                    "Deployment of \"${settings.name}\" (" +
                        (run.target?.describe() ?: "docker") +
                        ") is still in progress after waiting ${RUN_WAIT_MS / 1000}s " +
                        "(runID: $runID). Call `run_docker` again with the same `runID`; do not sleep, " +
                        "do not start another deployment." +
                        (output?.let { "\n\nDeployment output so far (tail):\n$it" } ?: ""),
                    dockerReport(
                        project,
                        settings,
                        RunTargetResult.DEPLOYING,
                        run,
                        output = output.orEmpty(),
                    ).toDockerJson(),
                )
            }

            is DockerWait.Done -> {
                finishDockerRun(run, "DEPLOYED", null, wait.runtime)
                run.reported = true
                deployedResult(project, settings, run, wait.runtime)
            }

            is DockerWait.Failed ->
                handleDeploymentFailure(project, settings, deploymentKey(project, settings), run, wait.error)
        }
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
        return McpToolCallResult.text(text, report.toDockerJson())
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
            ).toDockerJson(),
        )
    }
}

/** 一条 compose 服务的数据。 */
private data class ComposeServiceInfo(
    val name: String,
    val status: String,
    val containers: Int,
    val containerStates: List<String> = emptyList(),
)

/** 一个 compose 项目的数据。 */
private data class ComposeProjectInfo(
    val server: String,
    val name: String,
    val composeFiles: List<String>,
    val services: List<ComposeServiceInfo>,
) {
    val deploying: Boolean get() = services.any { it.status == "WITHOUT_CONTAINERS" }
    val failed: Boolean get() = services.any { it.status == "ERROR" }
    val deployed: Boolean get() = services.isNotEmpty() &&
        services.all { it.status == "UP" || it.status == "HEALTHY" }
}

/**
 * 读 Docker 模型前确保至少有一条连接。
 *
 * IDE 重启后 Docker server 处于「未连接」，`getConnectedManagers` 返回空 —— 直接报
 * "没有 compose 项目" 会误导。这里按项目里的 docker-deploy 配置找出 server，按需连一次
 * （与打开 Services 面板时 IDE 自己的行为一致）。
 */
private suspend fun ensureDockerConnection(project: Project) {
    if (DockerServerRuntimesManager.getConnectedManagers(project).isNotEmpty()) return
    val serverNames = RunManager.getInstance(project).allSettings
        .mapNotNull { settings -> serverNameOf(settings.configuration) }
        .distinct()
    if (serverNames.isEmpty()) return
    val manager = DockerServerRuntimesManager.getInstance(project)
    for (name in serverNames) {
        val server = dockerServer(project, name) ?: continue
        runCatching { manager.getOrCreateConnection(server).awaitCompat() }
    }
}

private suspend fun composeProjects(project: Project): List<ComposeProjectInfo> = dockerModelLock.withLock {
    ensureDockerConnection(project)
    val managers: List<com.intellij.docker.DockerRuntimesManager> =
        DockerServerRuntimesManager.getConnectedManagers(project)
    managers.flatMap { manager ->
        // 对账：和 Services 面板读的时候一样，先让 manager 把已消失 / 已 dispose 的项目清掉。
        manager.getRuntimes()
        manager.composeApplicationRuntimes.forEach { runtime ->
            refreshComposeRuntime(runtime)
        }
        // updateStatus 是异步触发，给它一点时间把缓存换掉。
        delay(120)
        val server = manager.context.server.name
        val byProject = containerStatesByProject(manager)
        val runtimeInfos = manager.composeApplicationRuntimes.map { runtime ->
            ComposeProjectInfo(
                server = server,
                name = runtime.composeProjectName,
                composeFiles = reflectComposeFiles(runtime),
                services = mergedServices(runtime, byProject[runtime.composeProjectName]),
            )
        }
        // 运行时里没有的项目（例如无变更部署），用容器模型补出来。
        val known = runtimeInfos.map { it.name }.toSet()
        val extraInfos = byProject.entries
            .filter { it.key !in known && it.value.isNotEmpty() }
            .map { (project, services) ->
                ComposeProjectInfo(
                    server = server,
                    name = project,
                    composeFiles = emptyList(),
                    services = services.map { (service, states) ->
                        ComposeServiceInfo(
                            service,
                            derivedServiceStatus(states.size, states),
                            states.size,
                            states,
                        )
                    },
                )
            }
        runtimeInfos + extraInfos
    }
}

/**
 * `getComposeFiles` / `getServiceStatus` 在 Kotlin 元数据里不可见（编译期 unresolved），
 * 运行时方法存在；这两个只读字段用反射读，避免把整个工具绑死在某个 API 版本上。
 */
/**
 * 从 `myContainers` 聚合“项目 → 服务 → 容器状态”。
 *
 * 为什么不只用 `ComposeApplicationRuntime.serviceRuntimes`：实测一个 12 服务的项目，
 * 运行时里只建了 6 个 service，另外 6 个的容器在跑但不在列表里。
 * 容器模型带 `com.docker.compose.project` / `com.docker.compose.service` label，是完整来源。
 */
private fun containerStatesByProject(
    manager: com.intellij.docker.DockerRuntimesManager,
): Map<String, Map<String, List<String>>> = runCatching {
    val field = manager.javaClass.getDeclaredField("myContainers")
    field.isAccessible = true
    val map = field.get(manager) as? Map<*, *> ?: return emptyMap()
    val out = linkedMapOf<String, MutableMap<String, MutableList<String>>>()
    for (runtime in map.values) {
        if (runtime == null) continue
        val agent = runCatching {
            runtime.javaClass.getMethod("getAgentApplication").invoke(runtime)
        }.getOrNull() ?: continue
        val labels = runCatching {
            agent.javaClass.getMethod("getContainerLabels").invoke(agent) as? Map<*, *>
        }.getOrNull() ?: continue
        val project = labels["com.docker.compose.project"] as? String ?: continue
        val service = labels["com.docker.compose.service"] as? String ?: continue
        val container = runCatching {
            agent.javaClass.getMethod("getContainer").invoke(agent)
        }.getOrNull()
        val status = runCatching {
            container?.javaClass?.getMethod("getStatus")?.invoke(container) as? String
        }.getOrNull() ?: runCatching {
            runtime.javaClass.getMethod("getContainerName").invoke(runtime) as? String
        }.getOrNull() ?: "unknown"
        out.getOrPut(project) { linkedMapOf() }
            .getOrPut(service) { mutableListOf() }
            .add(status)
    }
    out
}.getOrElse {
    dockerLogger.warn("could not read container model", it)
    emptyMap()
}

/** 用容器模型补全/覆盖 serviceRuntimes 的状态。 */
private fun mergedServices(
    runtime: ComposeApplicationRuntime,
    byService: Map<String, List<String>>?,
): List<ComposeServiceInfo> {
    val fromRuntime = runtime.serviceRuntimes.associateBy { it.serviceName }
    val names = LinkedHashSet<String>()
    names += fromRuntime.keys
    names += byService?.keys.orEmpty()
    return names.map { name ->
        val service = fromRuntime[name]
        val states = byService?.get(name)?.takeIf { it.isNotEmpty() }
            ?: service?.let { serviceContainerStates(it) }
            ?: emptyList()
        val containers = states.size.takeIf { it > 0 } ?: service?.countOfContainers ?: 0
        val raw = service?.let { reflectServiceStatus(it) } ?: "UNKNOWN"
        val status = derivedServiceStatus(containers, states, raw)
        ComposeServiceInfo(name, status, containers, states)
    }
}

/** 强制刷新 compose 项目/服务状态；否则会读到上一次部署的缓存。 */
private fun refreshComposeRuntime(runtime: ComposeApplicationRuntime) {
    runCatching {
        runtime.javaClass.getMethod("updateStatus\$intellij_clouds_docker").invoke(runtime)
    }
    runtime.serviceRuntimes.forEach { service ->
        runCatching {
            service.javaClass.getMethod("updateParentAndSelfStatus\$intellij_clouds_docker").invoke(service)
        }
    }
}

private fun reflectComposeFiles(runtime: ComposeApplicationRuntime): List<String> =
    runCatching {
        val value = runtime.javaClass.getMethod("getComposeFiles").invoke(runtime)
        (value as? List<*>)?.map { it.toString() }.orEmpty()
    }.getOrDefault(emptyList())

/**
 * 服务状态从容器原文推导：`getServiceStatus()` 会落后于容器状态
 * （实测 STOPPED 的同时容器写着 `Up 45 seconds`）。
 */
private fun derivedServiceStatus(
    containers: Int,
    states: List<String>,
    raw: String = "UNKNOWN",
): String {
    if (containers == 0) return "WITHOUT_CONTAINERS"
    if (states.isEmpty()) return raw.ifBlank { "UNKNOWN" }
    if (states.any { it.contains("(unhealthy)", ignoreCase = true) }) return "UNHEALTHY"
    if (states.any { it.contains("(healthy)", ignoreCase = true) }) return "HEALTHY"
    if (states.any { state -> Regex("\\bUp\\b").containsMatchIn(state) }) return "UP"
    val allStopped = states.all { state ->
        state.contains("Exited", true) || state.contains("Dead", true) || state.contains("Created", true)
    }
    return if (allStopped) "STOPPED" else raw.ifBlank { "UNKNOWN" }
}

private fun reflectServiceStatus(service: com.intellij.docker.runtimes.ComposeServiceRuntime): String =
    runCatching {
        val value = service.javaClass.getMethod("getServiceStatus").invoke(service)
        (value as? Enum<*>)?.name ?: value?.toString() ?: "UNKNOWN"
    }.getOrDefault("UNKNOWN")

/**
 * 容器级状态原文（`Exited (0) 24 seconds ago`）。
 *
 * `docker ps` 能给的信息这里基本都有，模型不需要再上机器跑一遍。整条链路走反射，
 * 因为 `getContainers()` / `getContainer()` 在部分 Docker 插件的 Kotlin 元数据里不可见。
 */
private fun serviceContainerStates(service: com.intellij.docker.runtimes.ComposeServiceRuntime): List<String> =
    runCatching {
        val containers = service.javaClass.getMethod("getContainers").invoke(service) as? List<*> ?: return emptyList()
        containers.mapNotNull { container ->
            val name = runCatching {
                container?.javaClass?.getMethod("getContainerName")?.invoke(container) as? String
            }.getOrNull()
            val raw = runCatching {
                val agent = container?.javaClass?.getMethod("getAgentApplication")?.invoke(container)
                val dockerContainer = agent?.javaClass?.getMethod("getContainer")?.invoke(agent)
                dockerContainer?.javaClass?.getMethod("getStatus")?.invoke(dockerContainer) as? String
            }.getOrNull()
            listOfNotNull(name, raw).joinToString(" ").takeIf { it.isNotBlank() }
        }
    }.getOrDefault(emptyList())

private fun ComposeProjectInfo.toJson(): JsonObject = buildJsonObject {
    put("server", server)
    put("name", name)
    put("deploying", deploying)
    put("deployed", deployed)
    put("failed", failed)
    putJsonArray("composeFiles") { composeFiles.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
    putJsonArray("services") {
        for (service in services) {
            add(buildJsonObject {
                put("name", service.name)
                put("status", service.status)
                put("containers", service.containers)
            })
        }
    }
}

private fun ComposeProjectInfo.toDeploymentEntry(): DeploymentEntry = DeploymentEntry(
    name = name,
    status = when {
        failed -> "FAILED"
        deploying -> "DEPLOYING"
        deployed -> "DEPLOYED"
        // 部分服务是故意停的（例如 provision / 一次性迁移）：整项目既不是 DEPLOYED 也不是未部署。
        services.any { it.status == "UP" || it.status == "HEALTHY" } -> "PARTIAL"
        else -> "NOT_DEPLOYED"
    },
    statusText = services.joinToString(", ") { "${it.name}=${it.status}" },
)

/** 按 compose 文件路径或 compose 文件里的 `name:` 匹配项目。 */
private fun List<ComposeProjectInfo>.matching(
    sourceFilePath: String?,
    projectName: String?,
): List<ComposeProjectInfo> = filter { project ->
    (!projectName.isNullOrBlank() && project.name == projectName) ||
        (!sourceFilePath.isNullOrBlank() && project.composeFiles.any {
            it.endsWith(sourceFilePath) || it.endsWith(sourceFilePath.replace('\\', '/'))
        })
}

/**
 * 部署刚结束时读一次服务快照。
 *
 * 先问 Docker 模型（最完整，含容器状态）；模型还没落地就退回部署 runtime 自己持有的服务。
 * 整体有超时：定位失败原因不该因为一次状态查询把工具卡住。
 */
private suspend fun composeSnapshot(project: Project, run: DockerRun, runtime: Any?): ComposeProjectInfo? {
    val fromModel = withTimeoutOrNull(3_000) {
        runCatching {
            composeProjects(project).matching(run.target?.sourceFilePath, run.composeProject()).firstOrNull()
        }.getOrNull()
    }
    if (fromModel != null && fromModel.services.isNotEmpty()) return fromModel

    val composeRuntime = runtime as? ComposeApplicationRuntime ?: return fromModel
    return ComposeProjectInfo(
        server = composeRuntime.context.server.name,
        name = composeRuntime.composeProjectName,
        composeFiles = reflectComposeFiles(composeRuntime),
        services = composeRuntime.serviceRuntimes.map { service ->
            val states = serviceContainerStates(service)
            val raw = reflectServiceStatus(service)
            val derived = derivedServiceStatus(service.countOfContainers, states, raw)
            ComposeServiceInfo(
                name = service.serviceName,
                status = derived,
                containers = service.countOfContainers,
                containerStates = states,
            )
        },
    )
}

/**
 * 部署刚结束时 compose 可能还在做容器改名/启动，或者 IDE 模型还没刷新。
 * 采样直到「签名稳定且不是过渡态」；过渡态退避 500ms → 1s → 2s ×6（单次上限 2s）。
 * 如果服务还在 health: starting，再等 healthcheck（单次 2s，最长 90s）。
 */
private suspend fun settledComposeSnapshot(project: Project, run: DockerRun, runtime: Any?): ComposeProjectInfo? {
    val expected = composeServicesInfo(project, run.target?.sourceFilePath)?.names
    var snapshot: ComposeProjectInfo = composeSnapshot(project, run, runtime) ?: return null
    var signature = snapshot.signature()
    val healthDeadline = System.currentTimeMillis() + 90_000

    for (waitMs in longArrayOf(500, 1_000, 2_000, 2_000, 2_000, 2_000, 2_000, 2_000)) {
        val stable = !snapshot.isTransient(expected)
        delay(waitMs)
        val next = composeSnapshot(project, run, runtime) ?: return snapshot
        val nextSignature = next.signature()
        if (stable && nextSignature == signature) return next
        snapshot = next
        signature = nextSignature
    }

    // 收尾：刚重启的服务可能还在 health: starting（例如局部发布 office-engine）。
    while (System.currentTimeMillis() < healthDeadline &&
        snapshot.services.any { service ->
            service.containerStates.any { it.contains("health: starting", true) }
        }
    ) {
        delay(2_000)
        val next = composeSnapshot(project, run, runtime) ?: break
        snapshot = next
        if (snapshot.services.none { service ->
                service.containerStates.any { it.contains("health: starting", true) }
            }
        ) break
    }
    return snapshot
}

/**
 * 从 compose 文件读“应该有哪些服务”（无状态，每次现读）。
 * 支持 `include:` 递归，路径相对当前文件；解析失败返回 null，只做空/UNKNOWN 判定。
 */
internal data class ComposeServicesInfo(
    val names: Set<String>,
    val withBuild: Set<String>,
)

private fun composeServicesInfo(project: Project, sourceFilePath: String?): ComposeServicesInfo? {
    val base = project.basePath ?: return null
    if (sourceFilePath.isNullOrBlank()) return null
    val file = File(sourceFilePath).let { if (it.isAbsolute) it else File(base, sourceFilePath) }
    val names = linkedSetOf<String>()
    val withBuild = linkedSetOf<String>()
    readComposeServices(file, names, withBuild, 0)
    return if (names.isEmpty()) null else ComposeServicesInfo(names, withBuild)
}

internal fun readComposeServices(
    file: File,
    names: MutableSet<String>,
    withBuild: MutableSet<String>,
    depth: Int,
) {
    if (depth > 3 || !file.isFile) return
    var inServices = false
    var inInclude = false
    var currentService: String? = null
    val includes = mutableListOf<String>()
    for (raw in file.readLines()) {
        val line = raw.substringBefore('#').trimEnd()
        if (line.isBlank()) continue
        val indent = line.length - line.trimStart().length
        if (indent == 0) {
            val key = line.trim()
            inServices = key == "services:"
            inInclude = key == "include:"
            currentService = null
            continue
        }
        if (inServices) {
            if (indent == 2) {
                val name = Regex("^ {2}([A-Za-z0-9._-]+):").find(line)?.groupValues?.get(1)
                currentService = name
                if (name != null) names += name
                continue
            }
            if (indent == 4 && currentService != null && line.trimStart().startsWith("build:")) {
                withBuild += currentService
                continue
            }
        }
        if (inInclude) {
            val entry = line.trim().removePrefix("-").trim()
            if (entry.isEmpty()) continue
            val path = if (entry.startsWith("path:")) entry.removePrefix("path:").trim() else entry
            includes += path.trim('"', '\'')
        }
    }
    for (rel in includes) {
        readComposeServices(File(file.parentFile, rel), names, withBuild, depth + 1)
    }
}

/** 服务集合 + 状态 + 容器快照的签名；用于判断两次采样是否一致。 */
private fun ComposeProjectInfo.signature(): String =
    services.sortedBy { it.name }.joinToString("|") { service ->
        "${service.name}:${service.status}:${service.containers}:" +
            service.containerStates.joinToString(",")
    }

/** compose 重建过程中的临时容器（`<12位hash>_<name>` 或 Created）不算终态。 */
private fun ComposeProjectInfo.isTransient(expected: Set<String>?): Boolean {
    if (services.isEmpty()) return true
    if (services.any { it.status == "UNKNOWN" }) return true
    if (services.any { service -> service.containerStates.any { it.contains("health: starting", true) } }) return true
    if (expected != null && services.map { it.name }.toSet() != expected) return true
    if (services.any { service ->
            service.containerStates.any { state ->
                state.contains(" Created", ignoreCase = true) || Regex("/[0-9a-f]{12}_").containsMatchIn(state)
            }
        }
    ) return true
    // 整个项目都 STOPPED：刚 `up -d` 不可能如此，说明 IDE 模型还没刷新。
    if (services.isNotEmpty() && services.all { it.status == "STOPPED" }) return true
    // 局部 STOPPED：只有“很久以前 Exited (0)”的一次性任务才算正常（例如 provision），
    // 其余更可能是 recreate 过程中的旧状态。
    return services.any { service ->
        service.status == "STOPPED" && !service.exitedLongAgo()
    }
}

/** `Exited (0) 3 hours ago` / `Exited (0) 2 days ago` 这类才算稳定的一次性任务。 */
private fun ComposeServiceInfo.exitedLongAgo(): Boolean =
    containerStates.any { state ->
        state.contains("Exited (0)") && Regex("(hour|day)s? ago", RegexOption.IGNORE_CASE).containsMatchIn(state)
    }

/** 成功返回里的服务清单；一次性任务（STOPPED + Exited (0)）要能一眼看出来。 */
private fun composeServiceSummary(snapshot: ComposeProjectInfo?): String {
    if (snapshot == null || snapshot.services.isEmpty()) return ""
    return buildString {
        append("\n\ncompose project ").append(snapshot.name).append(":")
        for (service in snapshot.services) {
            append("\n- ").append(service.name).append(": ").append(service.status)
            if (service.containers > 0) {
                append(" (").append(service.containers)
                append(if (service.containers == 1) " container" else " containers").append(")")
            }
            if (service.containerStates.isNotEmpty()) {
                append("  ").append(service.containerStates.joinToString("; "))
            }
        }
        if (snapshot.services.any { it.status == "STOPPED" }) {
            append("\nSTOPPED means no running container. One-shot tasks (provision, migrations) exit")
            append(" normally and still show STOPPED — read the container state above (`Exited (0)` = success).")
        }
        if (snapshot.services.any { it.status == "WITHOUT_CONTAINERS" }) {
            append("\nWITHOUT_CONTAINERS = the service is still being created; the deployment command returned")
            append(" before every container appeared. Call `docker_status` to refresh.")
        }
    }
}

/**
 * 从本地 compose 文件里读 `name:`，拿不到就用文件所在目录名（compose 的默认 project 名）。
 * 部署器可能会把 compose 文件复制到临时位置，单靠路径匹配不到，所以用这个兜底。
 */
private fun composeProjectNameFor(project: Project, settings: com.intellij.execution.RunnerAndConfigurationSettings): String? {
    val sourceFilePath = dockerSourceFilePath(settings) ?: return null
    val file = runCatching {
        if (File(sourceFilePath).isAbsolute) File(sourceFilePath) else File(project.basePath, sourceFilePath)
    }.getOrNull() ?: return null
    val declared = runCatching {
        Regex("(?m)^\\s*name:\\s*(\\S+)").find(file.readText())?.groupValues?.get(1)
    }.getOrNull()
    return declared ?: file.parentFile?.name
}

private fun dockerSourceFilePath(settings: com.intellij.execution.RunnerAndConfigurationSettings): String? =
    deploymentConfigurationOf(settings.configuration)?.sourceFilePath

private val COMPOSE_SERVICE_SCHEMA: JsonObject = buildJsonObject {
    put("type", kotlinx.serialization.json.JsonPrimitive("object"))
    put("properties", properties(
        "name" to property("string", "Service name."),
        "status" to property("string", "UP, STOPPED, ERROR, HEALTHY, UNHEALTHY or WITHOUT_CONTAINERS."),
        "containers" to property("integer", "Number of containers of this service."),
    ))
    put("required", kotlinx.serialization.json.buildJsonArray {
        add(kotlinx.serialization.json.JsonPrimitive("name"))
        add(kotlinx.serialization.json.JsonPrimitive("status"))
        add(kotlinx.serialization.json.JsonPrimitive("containers"))
    })
}

private val COMPOSE_PROJECT_SCHEMA: JsonObject = buildJsonObject {
    put("type", kotlinx.serialization.json.JsonPrimitive("object"))
    put("properties", properties(
        "server" to property("string", "Docker server name."),
        "name" to property("string", "Compose project name."),
        "deploying" to property("boolean", "At least one service has no containers yet."),
        "deployed" to property("boolean", "Every service is UP or HEALTHY."),
        "failed" to property("boolean", "At least one service is in ERROR."),
        "composeFiles" to arrayOf(property("string", "Compose file path."), "Compose files of this project."),
        "services" to arrayOf(COMPOSE_SERVICE_SCHEMA, "Services of this project."),
    ))
    put("required", kotlinx.serialization.json.buildJsonArray {
        add(kotlinx.serialization.json.JsonPrimitive("server"))
        add(kotlinx.serialization.json.JsonPrimitive("name"))
        add(kotlinx.serialization.json.JsonPrimitive("deploying"))
        add(kotlinx.serialization.json.JsonPrimitive("deployed"))
        add(kotlinx.serialization.json.JsonPrimitive("failed"))
        add(kotlinx.serialization.json.JsonPrimitive("composeFiles"))
        add(kotlinx.serialization.json.JsonPrimitive("services"))
    })
}

private val listComposeProjectsDescriptor = McpToolDescriptor(
    "list_compose_projects",
    "List Docker Compose Projects",
    """
    List the Docker Compose projects known to the IDE's Docker backend, with their services and
    statuses. This reads the Docker model (not the run-configuration deployment records), so it also
    works in split (Air) sessions where the deployment UI lives in the frontend.

    While a deployment is in progress the Docker model is not queried (it would open another Docker
    CLI/SSH channel); the call reports the in-flight deployment instead.
    """.trimIndent(),
    "List Docker Compose projects and service states.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.list_compose_projects",
    schema(properties = properties("projectPath" to projectPathProperty())),
    schema(
        properties = properties(
            "projects" to arrayOf(COMPOSE_PROJECT_SCHEMA, "Compose projects known to the Docker backend."),
        ),
        required = setOf("projects"),
    ),
    annotations(readOnly = true, destructive = false, idempotent = true),
)

private class ListComposeProjectsTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = listComposeProjectsDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val active = activeDockerRuns()
        if (active.isNotEmpty()) {
            return McpToolCallResult.text(
                "Docker model query skipped: ${active.size} deployment(s) in progress " +
                    "(${active.joinToString { "${it.runID} (${it.runConfig})" }}). " +
                    "Continue with `run_docker` and the runID instead.",
                buildJsonObject { putJsonArray("projects") {} },
            )
        }
        val projects = composeProjects(project)
        val text = if (projects.isEmpty())
            "No Docker Compose projects are known to the IDE (the Docker server may not be connected)."
        else "Docker Compose projects:\n" + projects.joinToString("\n") { item ->
            "- ${item.server}/${item.name}: " +
                item.services.joinToString(", ") { "${it.name}=${it.status}" }
        }
        return McpToolCallResult.text(
            text,
            buildJsonObject {
                putJsonArray("projects") { projects.forEach { add(it.toJson()) } }
            },
        )
    }
}

private class DockerStatusTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = dockerStatusDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val name = arguments.requiredString("runConfig") ?: return missingNameError()
        // 未声明的参数直接拒绝：之前 `force:true` / 拼错的 `servcies` 会被静默忽略。
        val allowed = setOf("runConfig", "projectPath")
        val unknown = arguments.keys - allowed
        if (unknown.isNotEmpty()) {
            return errorResult(
                "Unknown argument(s) for docker_status: ${unknown.joinToString(", ")}. " +
                    "Allowed: runConfig, projectPath.",
            )
        }
        val settings = findSettingsByName(project, name) ?: return unknownConfiguration(project, name)
        if (settings.type.id != DEPLOYMENT_CONFIGURATION_TYPE_ID) {
            return errorResult("\"${settings.name}\" is not a docker-deploy configuration.")
        }

        pruneDockerRuns()
        val active = activeDockerRuns().firstOrNull()
        if (active != null) {
            val elapsed = (System.currentTimeMillis() - active.startedAt) / 1000
            return McpToolCallResult.text(
                "Deployment of \"${settings.name}\" is in progress (runID: ${active.runID}, " +
                    "${active.target?.describe() ?: "docker"}, ${elapsed}s). The Docker model is not queried " +
                    "while a deployment runs (that would open another Docker CLI/SSH channel); " +
                    "continue with `run_docker` and this runID.",
                DockerStatusReport(
                    runConfig = settings.name,
                    kind = RunTargetKind.DOCKER,
                    deploying = true,
                    deployments = emptyList(),
                ).toJson(),
            )
        }
        val matched = composeProjects(project).matching(
            dockerSourceFilePath(settings),
            composeProjectNameFor(project, settings),
        )
        val last = dockerLastResults[deploymentKey(project, settings)]
        val entries = if (matched.isNotEmpty()) {
            matched.map { it.toDeploymentEntry() }
        } else {
            last?.let { listOf(DeploymentEntry(settings.name, it.status, it.statusText)) }.orEmpty()
        }
        val report = DockerStatusReport(
            runConfig = settings.name,
            kind = RunTargetKind.DOCKER,
            deploying = dockerInFlight.containsKey(deploymentKey(project, settings)) || matched.any { it.deploying },
            deployments = entries,
        )
        val activeRunID = dockerInFlight[deploymentKey(project, settings)]
        val activeRun = activeRunID?.let { dockerRuns[it] }
        val wedged = activeRun != null &&
            matched.isEmpty() &&
            System.currentTimeMillis() - activeRun.startedAt > 5 * 60_000
        val source = dockerTargetInfo(project, settings)?.source
        val text = when {
            matched.isEmpty() && source != null && source != "compose" ->
                "\"${settings.name}\" is a $source deployment; `docker_status` only tracks Compose projects, " +
                    "so there is no entry here. Check the IDE's Docker log / Services view for its result."
            matched.isEmpty() && entries.isNotEmpty() ->
                "Docker deployments for \"${settings.name}\" (last known result): " +
                    entries.joinToString(", ") { "${it.name}=${it.status} (${it.statusText})" }
            matched.isEmpty() ->
                "\"${settings.name}\" has no matching compose project in the Docker model. " +
                    "The project name or compose file may differ; see `list_compose_projects`."
            else -> "Docker deployments for \"${settings.name}\" (" +
                (dockerTargetInfo(project, settings)?.describe() ?: "docker") + "): " +
                entries.joinToString(", ") { "${it.name}=${it.status}" }
        } + if (wedged) {
            " The deployment (runID: $activeRunID) has produced no compose project for over 5 minutes; " +
                "the Docker connection may have dropped. Restart the IDE to clear it " +
                "(or reconnect the Docker server in the Services view first)."
        } else ""
        return McpToolCallResult.text(text, report.toJson())
    }
}

private class ListDockerDeploymentsTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = listDockerDeploymentsDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val active = activeDockerRuns()
        if (active.isNotEmpty()) {
            return McpToolCallResult.text(
                "Docker model query skipped: ${active.size} deployment(s) in progress " +
                    "(${active.joinToString { "${it.runID} (${it.runConfig})" }}). " +
                    "Continue with `run_docker` and the runID instead.",
                buildJsonObject { putJsonArray("runConfigs") {} },
            )
        }
        val projects = composeProjects(project)
        val text = if (projects.isEmpty())
            "No Docker Compose projects are known to the IDE (the Docker server may not be connected)."
        else "Docker deployments:\n" + projects.joinToString("\n") { item ->
            "- ${item.server}/${item.name}: ${item.toDeploymentEntry().status}"
        }
        return McpToolCallResult.text(
            text,
            buildJsonObject {
                putJsonArray("runConfigs") {
                    for (item in projects) {
                        add(buildJsonObject {
                            put("runConfig", item.name)
                            put("deploying", item.deploying)
                            putJsonArray("deployments") { add(item.toDeploymentEntry().toJson()) }
                        })
                    }
                }
            },
        )
    }
}

/**
 * Docker 失败文本清洗：
 * - 去掉 ANSI 转义（含 OSC 8 超链接 `]8;;...`），模型看到的是纯文本；
 * - registry 的 `denied` / `Status 500` 补一句可操作的提示。
 */
/**
 * 去掉部署输出里的终端控制序列。
 *
 * compose 的进度条用 `\r` 原地刷新，逐行保留“最后一个 `\r` 之后的内容”才是人真正看到的那一帧；
 * 否则同一个镜像层的几十次进度刷新会挤满上下文。
 */
private fun stripTerminalControls(raw: String?): String {
    val withoutOsc = (raw ?: "")
        // OSC 8: ESC ] 8 ; ; <url> BEL/ESC\
        .replace(Regex("\\u001B\\]8;;[^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\)"), "")
        // 其它 CSI 颜色/光标控制
        .replace(Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]"), "")
        // 有些后端会把 `]8;;url` 原样写出来（没有 ESC），也一并清掉
        .replace(Regex("]8;;\\S*"), "")
    return withoutOsc
        // 只按换行切行；`\r` 是同一行内的进度刷新，取最后一个 `\r` 之后的内容。
        .split('\n')
        .joinToString("\n") { it.substringAfterLast('\r') }
        .trim()
}

/** 失败时返回的部署输出末尾；空输出视为“没拿到”。 */
internal fun dockerOutputTail(raw: String?, maxChars: Int = 4_000, maxLines: Int = 40): String? {
    val text = stripTerminalControls(raw)
    if (text.isBlank()) return null
    val lines = text.lines().filter { it.isNotBlank() }.takeLast(maxLines)
    val joined = lines.joinToString("\n")
    return if (joined.length <= maxChars) joined else "…\n" + joined.takeLast(maxChars)
}

internal fun dockerFailureText(raw: String?, name: String): String {
    val withoutOsc = stripTerminalControls(raw).ifBlank { "unknown error" }
    val registryIssue = withoutOsc.contains("registry", ignoreCase = true) &&
        (withoutOsc.contains("denied", ignoreCase = true) || withoutOsc.contains("Status 500", ignoreCase = true))
    val nameConflict = withoutOsc.contains("allocating new name", ignoreCase = true) ||
        withoutOsc.contains("Conflict. The container name", ignoreCase = true)
    val hint = buildString {
        if (registryIssue) append(" (check that the image tag exists and the registry is logged in)")
        if (nameConflict) {
            append(
                " (a previous recreate left temporary containers named `<12-hex>_<container>`; " +
                    "remove them before retrying, e.g. `docker ps -a | grep '<hash>_'` then `docker rm -f`.)",
            )
        }
    }
    return withoutOsc + hint
}
