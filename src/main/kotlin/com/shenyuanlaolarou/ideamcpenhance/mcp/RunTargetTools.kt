package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.concurrent.ConcurrentHashMap

/**
 * 按"跑起来是什么"把 Run Configuration 分成三类，每类只暴露语义正确的工具。
 *
 * - **service**：常驻进程（`IDEA_MCP_ENHANCE_SERVER_RUN_CONFIG` 标记为 server）；
 * - **job**：跑完即退（默认）；
 * - **docker**：`docker-deploy` 部署配置（compose / dockerfile / docker-image），异步执行、不产生 Run 内容。
 *
 * 为什么必须分开：三者的"成功"定义不同（进程在跑 / 退出码 / 部署已提交），
 * 用一套「停旧 + 起新」的 rerun 同时承载三者只会把语义搅在一起（例如把正在跑的 job 杀掉）。
 */
internal enum class RunTargetKind(val id: String) {
    SERVICE("service"),
    JOB("job"),
    DOCKER("docker"),
}

internal fun targetKindOf(project: Project, settings: RunnerAndConfigurationSettings): RunTargetKind = when {
    settings.type.id == DEPLOYMENT_CONFIGURATION_TYPE_ID -> RunTargetKind.DOCKER
    runKindOfConfiguration(project, settings) == RunKind.SERVER -> RunTargetKind.SERVICE
    else -> RunTargetKind.JOB
}

private fun toolsFor(kind: RunTargetKind): String = when (kind) {
    RunTargetKind.SERVICE -> "run_service / restart_service / stop_service / service_status"
    RunTargetKind.JOB -> "run_job / stop_job / job_status"
    RunTargetKind.DOCKER -> "run_docker / docker_status"
}

/** 一次 run 的结果类别。 */
internal enum class RunTargetResult(val id: String) {
    STARTED("STARTED"),
    ALREADY_RUNNING("ALREADY_RUNNING"),
    /** job 还在跑：结果未知，用返回的 `runID` 续查。 */
    RUNNING("RUNNING"),
    TRIGGERED("TRIGGERED"),
    DEPLOYED("DEPLOYED"),
    /** docker 部署还在跑：结果未知，用返回的 `runID` 续查。 */
    DEPLOYING("DEPLOYING"),
    ALREADY_DEPLOYING("ALREADY_DEPLOYING"),
    SUBMITTED("SUBMITTED"),
    FAILED("FAILED"),
}

/** `run_service` / `run_job` / `run_docker` / `restart_service` 的统一报告。 */
internal data class RunTargetReport(
    val runConfig: String,
    val kind: RunTargetKind,
    val result: RunTargetResult,
    val stoppedInstances: Int = 0,
    val runningAfter: Int? = null,
    val instances: List<RunInstanceState> = emptyList(),
    val triggered: Boolean = false,
    val started: Boolean? = null,
    val runContent: Boolean = true,
    val startFailure: String? = null,
    val sessionId: String? = null,
    /** Run 内容的执行 id；job 续查时靠它找回同一个实例。 */
    val executionId: Long? = null,
    /** 长任务句柄：job / docker 部署没在第一次等待窗口内结束时返回，续查时带上它。 */
    val runId: String? = null,
    /** 本次调用为续查实际等待的毫秒数；第一次调用为 null。 */
    val waitedMs: Long? = null,
    val output: String = "",
    val fullOutputPath: String? = null,
    val exitCode: Int? = null,
    val exited: Boolean? = null,
    /** Docker 部署名（IDE 的 Deployment 名）；非 docker 为 null。 */
    val composeProject: String? = null,
    /** Docker 源的粒度：`compose` / `dockerfile` / `image`。 */
    val source: String? = null,
    /** compose 配置选中的服务；空表示“整个项目的所有服务”。非 compose 为 null。 */
    val services: List<String>? = null,
    /** compose 部署结束时的服务快照（状态 + 容器）；拿不到时为空。 */
    val composeServices: List<ComposeServiceState> = emptyList(),
    /** 本次是否允许构建（compose）；非 compose 为 null。 */
    val build: Boolean? = null,
    /** Docker 部署结束时的状态文本；非 docker 为 null。 */
    val transition: List<RunTransitionStep> = emptyList(),
    val warnings: List<String> = emptyList(),
    val beforeRunTasks: List<RunningBeforeLaunchStep> = emptyList(),
)

internal fun RunTargetReport.toJson(): JsonObject = buildJsonObject {
    put("runConfig", runConfig)
    put("kind", kind.id)
    put("result", result.id)
    build?.let { put("build", it) }
    put("stoppedInstances", stoppedInstances)
    put("runningAfter", runningAfter)
    putJsonArray("instances") { instances.forEach { add(it.toJson()) } }
    put("triggered", triggered)
    put("started", started)
    put("runContent", runContent)
    put("startFailure", startFailure)
    put("sessionId", sessionId)
    put("executionId", executionId)
    put("runID", runId)
    put("waitedMs", waitedMs)
    put("output", output)
    put("fullOutputPath", fullOutputPath)
    put("exitCode", exitCode)
    put("exited", exited)
    put("composeProject", composeProject)
    put("source", source)
    putJsonArray("services") { services.orEmpty().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
    putJsonArray("composeServices") {
        for (service in composeServices) {
            add(buildJsonObject {
                put("name", service.name)
                put("status", service.status)
                put("containers", service.containers)
                putJsonArray("containerStates") {
                    service.containerStates.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                }
            })
        }
    }
    putJsonArray("transition") { transition.forEach { add(it.toJson()) } }
    putJsonArray("beforeRunTasks") { beforeRunTasks.forEach { add(it.toJson()) } }
    putJsonArray("warnings") { warnings.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
}

/** `service_status` / `job_status` 的返回。 */
internal data class TargetStatusReport(
    val runConfig: String,
    val kind: RunTargetKind,
    val running: Boolean,
    val instances: List<RunInstanceState>,
    val latestRun: RunLogEntry?,
    val beforeRunTasks: List<RunningBeforeLaunchStep>,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("runConfig", runConfig)
        put("kind", kind.id)
        put("running", running)
        putJsonArray("instances") { instances.forEach { add(it.toJson()) } }
        put("latestRun", latestRun?.toJson() ?: kotlinx.serialization.json.JsonNull)
        putJsonArray("beforeRunTasks") { beforeRunTasks.forEach { add(it.toJson()) } }
    }
}

/**
 * compose 部署结束时一个服务的快照。
 *
 * 为什么要带容器状态：服务级 `STOPPED` 分不清「一次性任务正常退出」和「服务挂了」，
 * 而 `Exited (0)` 这类容器原文能直接回答这个问题，避免再走一趟 SSH 查 `docker ps`。
 */
internal data class ComposeServiceState(
    val name: String,
    val status: String,
    val containers: Int,
    val containerStates: List<String> = emptyList(),
)

/**
 * `run_docker` 的返回形状。
 *
 * 为什么单独一份：service / job 报告里的 `instances`、`pid`、`exitCode` 等字段对 Docker 恒空，
 * 混在一起会让模型把「没有这个字段」误读成「没有信息」。这里只保留 Docker 这一刻真实已知的东西，
 * 空值直接省略。
 */
internal fun RunTargetReport.toDockerJson(): JsonObject = buildJsonObject {
    put("runConfig", runConfig)
    put("kind", kind.id)
    put("result", result.id)
    build?.let { put("build", it) }
    runId?.let { put("runID", it) }
    composeProject?.let { put("composeProject", it) }
    source?.let { put("source", it) }
    putJsonArray("services") {
        services.orEmpty().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
    }
    if (composeServices.isNotEmpty()) {
        putJsonArray("composeServices") {
            for (service in composeServices) {
                add(buildJsonObject {
                    put("name", service.name)
                    put("status", service.status)
                    put("containers", service.containers)
                    if (service.containerStates.isNotEmpty()) {
                        putJsonArray("containerStates") {
                            service.containerStates.forEach {
                                add(kotlinx.serialization.json.JsonPrimitive(it))
                            }
                        }
                    }
                })
            }
        }
    }
    output.takeIf { it.isNotBlank() }?.let { put("output", it) }
    startFailure?.let { put("startFailure", it) }
    if (beforeRunTasks.isNotEmpty()) {
        putJsonArray("beforeRunTasks") { beforeRunTasks.forEach { add(it.toJson()) } }
    }
    if (warnings.isNotEmpty()) {
        putJsonArray("warnings") { warnings.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
    }
}

/** 一条 IDE 部署记录。 */
internal data class DeploymentEntry(
    val name: String,
    val status: String,
    val statusText: String,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("status", status)
        put("statusText", statusText)
    }
}

/** `docker_status` 的返回。 */
internal data class DockerStatusReport(
    val runConfig: String,
    val kind: RunTargetKind,
    val deploying: Boolean,
    val deployments: List<DeploymentEntry>,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("runConfig", runConfig)
        put("kind", kind.id)
        put("deploying", deploying)
        putJsonArray("deployments") { deployments.forEach { add(it.toJson()) } }
    }
}

private fun failedStartReport(
    project: Project,
    settings: RunnerAndConfigurationSettings,
    kind: RunTargetKind,
    reason: String,
): RunTargetReport = RunTargetReport(
    runConfig = settings.name,
    kind = kind,
    result = RunTargetResult.FAILED,
    startFailure = reason,
    warnings = listOf(reason),
    beforeRunTasks = beforeRunStepsWithLastRun(project, settings.name, includeLogOutput = false),
)

/**
 * 启动一次配置。三类共用，但等待语义由 [kind] 决定：
 * service 只等触发；job 等到退出；docker 走部署（无 Run 内容）。
 */
private suspend fun startTarget(
    project: Project,
    settings: RunnerAndConfigurationSettings,
    kind: RunTargetKind,
    /** job 语义下等退出的预算；默认沿用 [defaultWaitTimeoutMs]，`run_job` 用第一段短窗口换成 runID。 */
    jobWaitMs: Long = defaultWaitTimeoutMs().toLong(),
): RunTargetReport {
    val transition = mutableListOf<RunTransitionStep>()
    val warnings = mutableListOf<String>()
    val startedAtNanos = System.nanoTime()

    val environment = buildRunEnvironment(project, settings)
        ?: return failedStartReport(
            project,
            settings,
            kind,
            "The IDE could not build an execution environment for this configuration; nothing was started.",
        )
    startBlockedByPlatformReason(project, environment, settings)?.let { reason ->
        return failedStartReport(project, settings, kind, reason)
    }

    val exitTimeoutMs = if (kind == RunTargetKind.JOB) jobWaitMs else null
    val start = startRunAndAwait(
        project = project,
        environment = environment,
        settings = settings,
        startTimeoutMs = defaultStartTimeoutMs(),
        exitTimeoutMs = exitTimeoutMs,
        awaitUp = kind == RunTargetKind.JOB,
    )

    transition += RunTransitionStep(
        phase = when {
            !start.awaited -> TransitionPhase.START_SUBMITTED
            !start.runContent || start.triggeredOnly -> TransitionPhase.TRIGGERED
            start.started -> TransitionPhase.STARTED
            else -> TransitionPhase.START_FAILED
        },
        detail = when {
            !start.awaited -> "start request submitted but the process did not appear within the wait window"
            !start.runContent -> "deployment started asynchronously; no Run content for this configuration type"
            start.triggeredOnly -> "start triggered" + (start.executionId?.let { ": execution $it" } ?: "")
            start.started -> "execution ${start.executionId}" + (start.pid?.let { ", pid $it" }.orEmpty())
            else -> start.failure ?: "unknown failure"
        },
        elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000,
    )
    if (!start.awaited) warnings += NOT_AWAITED_WARNING
    start.failure?.let { warnings += it }

    val result = when {
        start.failure != null -> RunTargetResult.FAILED
        !start.runContent -> RunTargetResult.TRIGGERED
        !start.awaited -> RunTargetResult.SUBMITTED
        start.triggeredOnly -> RunTargetResult.TRIGGERED
        else -> RunTargetResult.STARTED
    }
    return RunTargetReport(
        runConfig = settings.name,
        kind = kind,
        result = result,
        runningAfter = if (start.awaited && !start.triggeredOnly) start.state.runningInstanceCount else null,
        instances = start.state.instances,
        triggered = start.triggered,
        started = if (!start.awaited || start.triggeredOnly) null else start.started,
        runContent = start.runContent,
        startFailure = start.failure,
        sessionId = start.sessionId,
        executionId = start.executionId,
        output = start.output,
        fullOutputPath = start.fullOutputPath,
        exitCode = start.exitCode,
        exited = start.exited,
        transition = transition,
        warnings = warnings,
        beforeRunTasks = beforeRunStepsWithLastRun(project, settings.name, includeLogOutput = true),
    )
}

/** 停掉一条配置的所有实例。三类共用。 */
private suspend fun stopTarget(
    project: Project,
    settings: RunnerAndConfigurationSettings,
): StopReport {
    var descriptors = activeDescriptorsFor(project, settings.name)
    var pendingStartWarning: String? = null
    if (descriptors.isEmpty() && startInFlight(project, settings)) {
        if (awaitPendingStart(project, settings, PENDING_START_ATTACH_TIMEOUT_MS)) {
            descriptors = activeDescriptorsFor(project, settings.name)
        } else {
            pendingStartWarning =
                "A start of \"${settings.name}\" is already in flight but has not produced a process yet " +
                    "(nothing was stopped). It may come up shortly — call this tool again to confirm."
        }
    }
    if (descriptors.isEmpty()) {
        return StopReport(
            runConfig = settings.name,
            matchedInstances = 0,
            requestedStops = 0,
            forcedKills = 0,
            timedOut = false,
            instances = emptyList(),
            warnings = listOfNotNull(pendingStartWarning),
        )
    }

    val waitTimeoutMs = defaultWaitTimeoutMs()
    val result = stopDescriptors(descriptors, waitTimeoutMs, force = true)
    val warnings = buildList {
        if (pendingStartWarning != null) add(pendingStartWarning)
        if (result.stillRunning > 0) add("${result.stillRunning} instance(s) still running after ${waitTimeoutMs}ms.")
        if (result.instances.any { it.stuckTerminating }) {
            add("Some instances are stuck in TERMINATING; the IDE may still show them as running.")
        }
    }
    return StopReport(
        runConfig = settings.name,
        matchedInstances = descriptors.size,
        requestedStops = result.requestedStops,
        forcedKills = result.forcedKills,
        timedOut = result.stillRunning > 0,
        instances = result.instances,
        warnings = warnings,
    )
}

/** 某一类配置的"正在跑"条目。 */
private fun runningEntries(project: Project, kind: RunTargetKind): List<RunningConfiguration> {
    val parentsByChild = beforeLaunchParents(project)
    return RunManager.getInstance(project).allSettings
        .filterNot { it.isTemplate }
        .filter { targetKindOf(project, it) == kind }
        .map { settings -> snapshotOf(project, settings) }
        .filter { it.running }
        .map { it.onlyRunningInstances() }
        .map { state ->
            RunningConfiguration(
                state = state,
                beforeRunTasks = beforeRunStepsWithLastRun(project, state.name),
                beforeLaunchOf = parentsByChild[state.name].orEmpty(),
            )
        }
}

private fun RunningConfiguration.toTargetJson(kind: RunTargetKind): JsonObject = buildJsonObject {
    put("name", state.name)
    put("type", state.typeId)
    put("kind", kind.id)
    putJsonArray("instances") { state.instances.forEach { add(it.toListJson()) } }
    putJsonArray("beforeRunTasks") { beforeRunTasks.forEach { add(it.toJson()) } }
    putJsonArray("beforeLaunchOf") { beforeLaunchOf.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
}

private fun beforeLaunchLines(entries: List<RunningConfiguration>): String {
    val lines = entries.mapNotNull { item ->
        val detail = item.describeBeforeLaunch() ?: return@mapNotNull null
        "- ${item.state.name}: $detail"
    }
    return if (lines.isEmpty()) "" else "\n" + lines.joinToString("\n")
}

// ---------------------------------------------------------------------------
// 工具
// ---------------------------------------------------------------------------

class RunTargetToolsProvider : McpToolsProvider {
    override fun getTools(): List<McpTool> = listOf(
        ListRunConfigurationsTool(),
        RunServiceTool(),
        RunJobTool(),
        RestartServiceTool(),
        StopServiceTool(),
        StopJobTool(),
        ServiceStatusTool(),
        JobStatusTool(),
        ListRunningServicesTool(),
        ListRunningJobsTool(),
    )
}

private class ListRunConfigurationsTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = listRunConfigurationsDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val filter = arguments.optionalString("kind")?.lowercase()
        if (filter != null && RunTargetKind.entries.none { it.id == filter }) {
            return errorResult("`kind` must be one of: service, job, docker.")
        }
        val entries = RunManager.getInstance(project).allSettings
            .filterNot { it.isTemplate }
            .map { settings ->
                val kind = targetKindOf(project, settings)
                Triple(settings.name, settings.type.id, kind)
            }
            .filter { filter == null || it.third.id == filter }
            .sortedBy { it.first }

        val text = if (entries.isEmpty()) {
            if (filter == null) "This project has no run configurations." else "No $filter run configurations."
        } else {
            "Found ${entries.size} run configuration(s): " +
                entries.joinToString(", ") { "${it.first} (${it.third.id})" }
        }
        return McpToolCallResult.text(
            text,
            buildJsonObject {
                putJsonArray("runConfigs") {
                    for ((name, type, kind) in entries) {
                        add(buildJsonObject {
                            put("name", name)
                            put("type", type)
                            put("kind", kind.id)
                        })
                    }
                }
            },
        )
    }
}

private fun kindMismatch(settings: RunnerAndConfigurationSettings, actual: RunTargetKind, expected: RunTargetKind) =
    if (actual == expected) null
    else "\"${settings.name}\" is a ${actual.id} configuration; use ${toolsFor(actual)} instead."

private class RunServiceTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = runServiceDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val name = arguments.requiredString("runConfig") ?: return missingNameError()
        val settings = findSettingsByName(project, name) ?: return unknownConfiguration(project, name)
        val kind = targetKindOf(project, settings)
        kindMismatch(settings, kind, RunTargetKind.SERVICE)?.let { return errorResult(it) }

        val force = arguments.optionalBoolean("force", false)
        var stoppedInstances = 0
        val running = activeDescriptorsFor(project, settings.name)
        if (running.isNotEmpty()) {
            if (!force) {
                val report = RunTargetReport(
                    runConfig = settings.name,
                    kind = kind,
                    result = RunTargetResult.ALREADY_RUNNING,
                    runningAfter = running.size,
                    instances = snapshotOf(project, settings).instances,
                    triggered = true,
                    started = true,
                    beforeRunTasks = beforeRunStepsWithLastRun(project, settings.name),
                )
                return McpToolCallResult.text(
                    "\"${settings.name}\" is already running (${running.size} instance(s)); nothing was started. " +
                        "Use `force: true` to stop it and start a new one.",
                    report.toJson(),
                )
            }
            val stopped = stopTarget(project, settings)
            if (stopped.timedOut) {
                return errorResult(
                    "Could not stop the old instances of \"${settings.name}\"; nothing new was started.",
                    stopped.toJson(),
                )
            }
            stoppedInstances = stopped.requestedStops
        }

        val startedReport = startTarget(project, settings, kind).copy(stoppedInstances = stoppedInstances)
        // 刚触发的 service 还没出现在 IDE 的 instance 列表里；这里不要把上一次已结束的
        // 实例（exitCode 130）带回去，否则模型会误判「启动失败」。
        val report = if (startedReport.result == RunTargetResult.TRIGGERED) {
            startedReport.copy(instances = startedReport.instances.filter { it.running })
        } else {
            startedReport
        }
        if (report.result == RunTargetResult.FAILED) {
            val detail = beforeLaunchFailure(project, settings.name)
            return McpToolCallResult.error(
                "Could not start \"${settings.name}\": ${report.startFailure}" + (detail?.let { " $it" } ?: ""),
                report.toJson(),
            )
        }
        val message = when (report.result) {
            RunTargetResult.TRIGGERED ->
                "Started \"${settings.name}\": start triggered; the service is not confirmed up yet. " +
                    "Check `service_status` for the real state."
            RunTargetResult.SUBMITTED ->
                "Started \"${settings.name}\": the start was submitted but not confirmed; check `service_status`."
            else -> "Started \"${settings.name}\"."
        }
        return McpToolCallResult.text(message, report.toJson())
    }
}

/**
 * 一次「还在跑」的 job。进程结束后记录仍然保留一小段时间，
 * 让迟到的续查能拿到退出码（而不是只能回答 runID 不存在）。
 */
private class JobRun(
    val runID: String,
    val runConfig: String,
    val executionId: Long,
    val fullOutputPath: String?,
    val sessionId: String?,
) {
    @Volatile var polls: Int = 0

    /** 结果已经交给模型：再传同一个 runID 必须拒绝，不能把退出码反复回放。 */
    @Volatile var reported: Boolean = false
    @Volatile var doneAt: Long? = null
    @Volatile var exitCode: Int? = null
    @Volatile var finished: Boolean = false
}

private val jobRuns = ConcurrentHashMap<String, JobRun>()

/** 把已经被外部收尾（进程退出 / Run 标签页关掉）的 job 标成终态，并淘汰过期记录。 */
private fun pruneJobRuns(project: Project) {
    val now = System.currentTimeMillis()
    for ((id, run) in jobRuns) {
        if (!run.finished) {
            val handler = descriptorByExecutionId(project, run.executionId)?.processHandler
            if (handler == null || handler.isProcessTerminated) {
                run.finished = true
                run.exitCode = handler?.exitCode
                run.doneAt = now
            }
        }
        val doneAt = run.doneAt
        if (doneAt != null && now - doneAt > RUN_KEEP_MS) jobRuns.remove(id, run)
    }
    while (jobRuns.size > RUN_MAX) {
        val oldest = jobRuns.entries.firstOrNull { it.value.finished } ?: break
        jobRuns.remove(oldest.key, oldest.value)
    }
}

/**
 * before-launch 失败时，把「哪个任务 + exitCode」带进错误文本。
 *
 * 平台只说 `The run was not started.`，用户/模型还得再查 `job_status` 才知道原因。
 */
private fun beforeLaunchFailure(project: Project, runConfig: String): String? {
    val failed = beforeRunStepsWithLastRun(project, runConfig)
        .filter { it.enabled }
        .mapNotNull { step ->
            val exit = step.lastRun?.exitCode ?: return@mapNotNull null
            if (exit == 0) null else "\"${step.name}\" exited with code $exit"
        }
    return if (failed.isEmpty()) null
    else "Before launch failed: ${failed.joinToString(", ")}; the main run was not started."
}

private class RunJobTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = runJobDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val name = arguments.requiredString("runConfig") ?: return missingNameError()
        val settings = findSettingsByName(project, name) ?: return unknownConfiguration(project, name)
        val kind = targetKindOf(project, settings)
        kindMismatch(settings, kind, RunTargetKind.JOB)?.let { return errorResult(it) }

        pruneJobRuns(project)

        arguments.optionalString("runID")?.let { runID ->
            if (arguments.optionalBoolean("force", false)) {
                return errorResult(
                    "`force` is not meaningful together with `runID`: pass `force` only when starting a new run.",
                )
            }
            return continueJob(project, settings, runID)
        }

        val force = arguments.optionalBoolean("force", false)
        var stoppedInstances = 0
        val running = activeDescriptorsFor(project, settings.name)
        if (running.isNotEmpty()) {
            if (!force) {
                val report = RunTargetReport(
                    runConfig = settings.name,
                    kind = kind,
                    result = RunTargetResult.ALREADY_RUNNING,
                    runningAfter = running.size,
                    instances = snapshotOf(project, settings).instances,
                    triggered = true,
                    started = true,
                    beforeRunTasks = beforeRunStepsWithLastRun(project, settings.name),
                )
                return McpToolCallResult.text(
                    "\"${settings.name}\" is already running (${running.size} instance(s)); nothing was started. " +
                        "Use `force: true` to stop it and start a new one.",
                    report.toJson(),
                )
            }
            val stopped = stopTarget(project, settings)
            if (stopped.timedOut) {
                return errorResult(
                    "Could not stop the running execution of \"${settings.name}\"; nothing new was started.",
                    stopped.toJson(),
                )
            }
            stoppedInstances = stopped.requestedStops
            // 旧 runID 立即作废：进程是被杀掉的，退出码不是一次正常运行的结果。
            jobRuns.values.filter { it.runConfig == settings.name }.forEach {
                it.finished = true
                it.reported = true
                it.doneAt = System.currentTimeMillis()
            }
        }

        val report = startTarget(
            project,
            settings,
            kind,
            jobWaitMs = FIRST_WAIT_MS,
        ).copy(stoppedInstances = stoppedInstances)
        if (report.result == RunTargetResult.FAILED) {
            val detail = beforeLaunchFailure(project, settings.name)
            return McpToolCallResult.error(
                "Could not run \"${settings.name}\": ${report.startFailure}" + (detail?.let { " $it" } ?: ""),
                report.toJson(),
            )
        }

        if (report.exited == true) {
            return McpToolCallResult.text(
                "Ran \"${settings.name}\": exit code ${report.exitCode}. Read `fullOutputPath` for the output.",
                report.toJson(),
            )
        }

        val executionId = report.executionId
        if (report.exited == false && executionId != null) {
            val run = JobRun(
                runID = newRunId('j'),
                runConfig = settings.name,
                executionId = executionId,
                fullOutputPath = report.fullOutputPath,
                sessionId = report.sessionId,
            )
            jobRuns[run.runID] = run
            return McpToolCallResult.text(
                "Ran \"${settings.name}\": still running after ${FIRST_WAIT_MS / 1000}s. " +
                    "runID: ${run.runID}. Call `run_job` again with this `runID` to wait for the exit code; " +
                    "the plugin backs off on the server. Do not sleep and do not start it again.",
                report.copy(result = RunTargetResult.RUNNING, runId = run.runID).toJson(),
            )
        }

        val message = when {
            report.exited == false ->
                "Ran \"${settings.name}\": still running when the wait window ended; exit code is not known yet. " +
                    "Read `fullOutputPath`, or call `job_status` later."
            else -> "Ran \"${settings.name}\"; the result is not confirmed yet. Check `job_status`."
        }
        return McpToolCallResult.text(message, report.toJson())
    }

    /**
     * 续查一个还在跑的 job。等待是**服务端**的事：500ms → 1s → 2s → 4s → 8s，一到终态就返回。
     * 模型只需要拿到 runID 后马上再调一次，不要自己 sleep。
     */
    private suspend fun continueJob(
        project: Project,
        settings: RunnerAndConfigurationSettings,
        runID: String,
    ): McpToolCallResult {
        val run = jobRuns[runID]
            ?: return McpToolCallResult.error(
                unknownRunMessage(runID, "job"),
                buildJsonObject { put("runID", runID) },
            )
        if (run.runConfig != settings.name) {
            return errorResult(
                "runID \"$runID\" belongs to \"${run.runConfig}\", not \"${settings.name}\".",
            )
        }
        if (run.reported) {
            val why = run.exitCode?.let { " (exit code $it)" }
                ?: " (no exit code: it was stopped or replaced)"
            return McpToolCallResult.text(
                "Job run $runID already finished$why; the result was already returned. " +
                    "Do not call again with this runID.",
                RunTargetReport(
                    runConfig = settings.name,
                    kind = RunTargetKind.JOB,
                    // 已结束的 job 要按退出码给结果：130/1 是失败，不能报 STARTED。
                    result = if (run.exitCode == 0) RunTargetResult.STARTED else RunTargetResult.FAILED,
                    runId = runID,
                    exitCode = run.exitCode,
                    exited = true,
                ).toJson(),
            )
        }

        val handler = descriptorByExecutionId(project, run.executionId)?.processHandler
        if (handler == null) {
            run.finished = true
            run.doneAt = run.doneAt ?: System.currentTimeMillis()
            return McpToolCallResult.error(
                "Run $runID is no longer visible in the IDE (its Run tab may have been closed), " +
                    "so its exit code cannot be read. Read `fullOutputPath` or call `job_status`.",
                buildJsonObject { put("runID", runID) },
            )
        }

        val backoffMs = runBackoffMs(run.polls)
        run.polls += 1
        val exited = awaitProcessExit(handler, backoffMs)
        if (!exited) {
            return McpToolCallResult.text(
                "\"${settings.name}\" is still running after waiting ${backoffMs / 1000}s. " +
                    "runID: $runID. Call `run_job` again with the same `runID`; " +
                    "do not sleep, do not start it again.",
                RunTargetReport(
                    runConfig = settings.name,
                    kind = RunTargetKind.JOB,
                    result = RunTargetResult.RUNNING,
                    executionId = run.executionId,
                    runId = runID,
                    waitedMs = backoffMs,
                ).toJson(),
            )
        }

        run.exitCode = handler.exitCode
        run.finished = true
        run.reported = true
        run.doneAt = System.currentTimeMillis()
        val succeeded = run.exitCode == 0
        val report = RunTargetReport(
            runConfig = settings.name,
            kind = RunTargetKind.JOB,
            result = if (succeeded) RunTargetResult.STARTED else RunTargetResult.FAILED,
            executionId = run.executionId,
            runId = runID,
            waitedMs = backoffMs,
            sessionId = run.sessionId,
            fullOutputPath = run.fullOutputPath,
            exitCode = run.exitCode,
            exited = true,
            beforeRunTasks = beforeRunStepsWithLastRun(project, settings.name),
        )
        val text = if (succeeded) {
            "Ran \"${settings.name}\": exit code 0. Read `fullOutputPath` for the output."
        } else {
            "Job \"${settings.name}\" finished with exit code ${run.exitCode} (failed). " +
                "Read `fullOutputPath` for the output."
        }
        return McpToolCallResult.text(text, report.toJson())
    }
}

private class RestartServiceTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = restartServiceDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val name = arguments.requiredString("runConfig") ?: return missingNameError()
        val settings = findSettingsByName(project, name) ?: return unknownConfiguration(project, name)
        val kind = targetKindOf(project, settings)
        kindMismatch(settings, kind, RunTargetKind.SERVICE)?.let { return errorResult(it) }

        val stopped = stopTarget(project, settings)
        if (stopped.timedOut) {
            return errorResult(
                "Could not stop the old instances of \"${settings.name}\"; nothing new was started.",
                stopped.toJson(),
            )
        }
        val report = startTarget(project, settings, kind).copy(stoppedInstances = stopped.requestedStops)
        if (report.result == RunTargetResult.FAILED) {
            return McpToolCallResult.error(
                "Stopped ${stopped.requestedStops} instance(s), but could not restart \"${settings.name}\": " +
                    report.startFailure,
                report.toJson(),
            )
        }
        return McpToolCallResult.text(
            "Restarted \"${settings.name}\": stopped ${stopped.requestedStops} old instance(s), start triggered.",
            report.toJson(),
        )
    }
}

private class StopServiceTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = stopServiceDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val name = arguments.requiredString("runConfig") ?: return missingNameError()
        val settings = findSettingsByName(project, name) ?: return unknownConfiguration(project, name)
        val kind = targetKindOf(project, settings)
        kindMismatch(settings, kind, RunTargetKind.SERVICE)?.let { return errorResult(it) }

        val report = stopTarget(project, settings)
        val text = if (report.matchedInstances == 0) {
            "\"${settings.name}\" is not running; nothing to stop."
        } else {
            "Requested ${report.requestedStops} stop(s) on \"${settings.name}\"; " +
                if (report.timedOut) "${report.instances.count { it.running }} still running."
                else "all instances terminated."
        }
        return McpToolCallResult.text(text, report.toJson())
    }
}

private class StopJobTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = stopJobDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val name = arguments.requiredString("runConfig") ?: return missingNameError()
        val settings = findSettingsByName(project, name) ?: return unknownConfiguration(project, name)
        val kind = targetKindOf(project, settings)
        kindMismatch(settings, kind, RunTargetKind.JOB)?.let { return errorResult(it) }

        val report = stopTarget(project, settings)
        val text = if (report.matchedInstances == 0) {
            "\"${settings.name}\" is not running; nothing to stop."
        } else {
            "Requested ${report.requestedStops} stop(s) on \"${settings.name}\"; " +
                if (report.timedOut) "${report.instances.count { it.running }} still running."
                else "the job was stopped."
        }
        return McpToolCallResult.text(text, report.toJson())
    }
}

private class ServiceStatusTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = serviceStatusDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val name = arguments.requiredString("runConfig") ?: return missingNameError()
        val settings = findSettingsByName(project, name) ?: return unknownConfiguration(project, name)
        val kind = targetKindOf(project, settings)
        kindMismatch(settings, kind, RunTargetKind.SERVICE)?.let { return errorResult(it) }

        val state = snapshotOf(project, settings)
        val report = TargetStatusReport(
            runConfig = settings.name,
            kind = kind,
            running = state.running,
            instances = state.instances,
            latestRun = listRunLogs(project, settings.name).maxByOrNull { it.startedAtMillis },
            beforeRunTasks = beforeRunStepsWithLastRun(project, settings.name),
        )
        val text = if (report.running) {
            "\"${settings.name}\" is running (${report.instances.count { it.running }} instance(s))."
        } else {
            "\"${settings.name}\" is not running."
        }
        return McpToolCallResult.text(text, report.toJson())
    }
}

private class JobStatusTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = jobStatusDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val name = arguments.requiredString("runConfig") ?: return missingNameError()
        val settings = findSettingsByName(project, name) ?: return unknownConfiguration(project, name)
        val kind = targetKindOf(project, settings)
        kindMismatch(settings, kind, RunTargetKind.JOB)?.let { return errorResult(it) }

        val state = snapshotOf(project, settings)
        val report = TargetStatusReport(
            runConfig = settings.name,
            kind = kind,
            running = state.running,
            instances = state.instances,
            latestRun = listRunLogs(project, settings.name).maxByOrNull { it.startedAtMillis },
            beforeRunTasks = beforeRunStepsWithLastRun(project, settings.name),
        )
        val text = when {
            report.running -> "\"${settings.name}\" is running right now."
            report.latestRun != null ->
                "The last run of \"${settings.name}\" exited with ${report.latestRun.exitCode}; " +
                    "log: ${report.latestRun.logFile}"
            else -> "\"${settings.name}\" has not run yet."
        }
        return McpToolCallResult.text(text, report.toJson())
    }
}

private class ListRunningServicesTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = listRunningServicesDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val entries = runningEntries(project, RunTargetKind.SERVICE)
        val instanceCount = entries.sumOf { it.state.instances.size }
        val text = if (entries.isEmpty()) "No service is running in this project."
        else "Found ${entries.size} running service(s), $instanceCount live instance(s)." + beforeLaunchLines(entries)
        return McpToolCallResult.text(
            text,
            buildJsonObject {
                putJsonArray("services") { entries.forEach { add(it.toTargetJson(RunTargetKind.SERVICE)) } }
            },
        )
    }
}

private class ListRunningJobsTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = listRunningJobsDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(descriptor.name)
        val entries = runningEntries(project, RunTargetKind.JOB)
        val instanceCount = entries.sumOf { it.state.instances.size }
        val text = if (entries.isEmpty()) "No job is running in this project."
        else "Found ${entries.size} running job(s), $instanceCount live instance(s)." + beforeLaunchLines(entries)
        return McpToolCallResult.text(
            text,
            buildJsonObject {
                putJsonArray("jobs") { entries.forEach { add(it.toTargetJson(RunTargetKind.JOB)) } }
            },
        )
    }
}

