package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject

internal fun targetKindOf(project: Project, settings: RunnerAndConfigurationSettings): RunTargetKind = when {
    settings.type.id == DEPLOYMENT_CONFIGURATION_TYPE_ID -> RunTargetKind.DOCKER
    runKindOfConfiguration(project, settings) == RunKind.SERVER -> RunTargetKind.SERVICE
    else -> RunTargetKind.JOB
}

internal fun toolsFor(kind: RunTargetKind): String = when (kind) {
    RunTargetKind.SERVICE -> "run_service / restart_service / stop_service / service_status"
    RunTargetKind.JOB -> "run_job / stop_job / job_status"
    RunTargetKind.DOCKER -> "run_docker / docker_status"
}

internal fun kindMismatch(
    settings: RunnerAndConfigurationSettings,
    actual: RunTargetKind,
    expected: RunTargetKind,
): String? =
    if (actual == expected) null
    else "\"${settings.name}\" is a ${actual.id} configuration; use ${toolsFor(actual)} instead."

internal fun failedStartReport(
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
 * 启动一次配置。service / job 共用，等待语义由 [kind] 决定：
 * service 只等触发；job 等到退出或第一段等待窗口结束。
 */
internal suspend fun startTarget(
    project: Project,
    settings: RunnerAndConfigurationSettings,
    kind: RunTargetKind,
    /** job 语义下等退出的预算；`run_job` 用第一段 300s 窗口。 */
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

/** 停掉一条配置的所有实例（service / job 共用）。 */
internal suspend fun stopTarget(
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
            kind = targetKindOf(project, settings),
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
        kind = targetKindOf(project, settings),
        matchedInstances = descriptors.size,
        requestedStops = result.requestedStops,
        forcedKills = result.forcedKills,
        timedOut = result.stillRunning > 0,
        instances = result.instances,
        warnings = warnings,
    )
}

/**
 * before-launch 失败时，把「哪个任务 + exitCode」带进错误文本。
 *
 * 平台只说 `The run was not started.`，用户/模型还得再查 `job_status` 才知道原因。
 */
internal fun beforeLaunchFailure(project: Project, runConfig: String): String? {
    val failed = beforeRunStepsWithLastRun(project, runConfig)
        .filter { it.enabled }
        .mapNotNull { step ->
            val exit = step.lastRun?.exitCode ?: return@mapNotNull null
            if (exit == 0) null else "\"${step.name}\" exited with code $exit"
        }
    return if (failed.isEmpty()) null
    else "Before launch failed: ${failed.joinToString(", ")}; the main run was not started."
}

/** 已在跑时的统一返回（service / job 共用）。 */
internal fun alreadyRunningResult(
    project: Project,
    settings: RunnerAndConfigurationSettings,
    kind: RunTargetKind,
    runningCount: Int,
): McpToolCallResult {
    val report = RunTargetReport(
        runConfig = settings.name,
        kind = kind,
        result = RunTargetResult.ALREADY_RUNNING,
        runningAfter = runningCount,
        instances = snapshotOf(project, settings).instances,
        triggered = false,
        started = null,
        beforeRunTasks = beforeRunStepsWithLastRun(project, settings.name),
    )
    return McpToolCallResult.text(
        "\"${settings.name}\" is already running ($runningCount instance(s)); nothing was started. " +
            "Use `force: true` to stop it and start a new one.",
        report.toJson(),
    )
}

/** service_status / job_status 共用的报告构造。 */
internal fun targetStatusReport(
    project: Project,
    settings: RunnerAndConfigurationSettings,
    kind: RunTargetKind,
): TargetStatusReport {
    val state = snapshotOf(project, settings)
    return TargetStatusReport(
        runConfig = settings.name,
        kind = kind,
        running = state.running,
        instances = state.instances,
        latestRun = listRunLogs(project, settings.name).maxByOrNull { it.startedAtMillis },
        beforeRunTasks = beforeRunStepsWithLastRun(project, settings.name),
    )
}

/** stop_service / stop_job 共用的 body：解析目标 → 停止 → 生成摘要。 */
internal suspend fun BaseRunTool.stopToolBody(
    arguments: JsonObject,
    expectedKind: RunTargetKind,
    describeStopped: (StopReport) -> String,
): McpToolCallResult {
    val target = when (val lookup = lookupTarget(arguments, expectedKind)) {
        is TargetLookup.Failed -> return lookup.result
        is TargetLookup.Found -> lookup.target
    }
    val report = stopTarget(target.project, target.settings)
    val text = if (report.matchedInstances == 0) {
        "\"${target.settings.name}\" is not running; nothing to stop."
    } else {
        "Requested ${report.requestedStops} stop(s) on \"${target.settings.name}\"; " + describeStopped(report)
    }
    return McpToolCallResult.text(text, report.toJson())
}

/** service_status / job_status 共用的 body：解析目标 → 构造状态报告 → 生成摘要。 */
internal suspend fun BaseRunTool.statusToolBody(
    arguments: JsonObject,
    expectedKind: RunTargetKind,
    textFor: (TargetStatusReport) -> String,
): McpToolCallResult {
    val target = when (val lookup = lookupTarget(arguments, expectedKind)) {
        is TargetLookup.Failed -> return lookup.result
        is TargetLookup.Found -> lookup.target
    }
    val report = targetStatusReport(target.project, target.settings, target.kind)
    return McpToolCallResult.text(textFor(report), report.toJson())
}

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
