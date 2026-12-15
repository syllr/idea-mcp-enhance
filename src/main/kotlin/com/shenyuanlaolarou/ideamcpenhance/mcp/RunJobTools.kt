package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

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

internal class RunJobTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = runJobDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val target = when (val lookup = lookupTarget(arguments, RunTargetKind.JOB)) {
            is TargetLookup.Failed -> return lookup.result
            is TargetLookup.Found -> lookup.target
        }
        val (project, settings, kind) = target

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
            if (!force) return alreadyRunningResult(project, settings, kind, running.size)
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
            jobWaitMs = RUN_WAIT_MS,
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
                "Ran \"${settings.name}\": still running after ${RUN_WAIT_MS / 1000}s. " +
                    "runID: ${run.runID}. Call `run_job` again with this `runID` to wait for the exit code; " +
                    "each call waits up to ${RUN_WAIT_MS / 1000}s and returns as soon as the process exits. " +
                    "Do not sleep and do not start it again.",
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
     * 续查一个还在跑的 job。等待是**服务端**的事：等一个 300s 窗口，进程一退出就立刻返回。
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

        val exited = awaitProcessExit(handler, RUN_WAIT_MS)
        if (!exited) {
            return McpToolCallResult.text(
                "\"${settings.name}\" is still running after waiting ${RUN_WAIT_MS / 1000}s. " +
                    "runID: $runID. Call `run_job` again with the same `runID`; " +
                    "do not sleep, do not start it again.",
                RunTargetReport(
                    runConfig = settings.name,
                    kind = RunTargetKind.JOB,
                    result = RunTargetResult.RUNNING,
                    executionId = run.executionId,
                    runId = runID,
                    waitedMs = RUN_WAIT_MS,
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
            waitedMs = RUN_WAIT_MS,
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

internal class StopJobTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = stopJobDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult =
        stopToolBody(arguments, RunTargetKind.JOB) { report ->
            if (report.timedOut) "${report.instances.count { it.running }} still running."
            else "the job was stopped."
        }
}

internal class JobStatusTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = jobStatusDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult =
        statusToolBody(arguments, RunTargetKind.JOB) { report ->
            when {
                report.running -> "\"${report.runConfig}\" is running right now."
                report.latestRun != null ->
                    "The last run of \"${report.runConfig}\" exited with ${report.latestRun.exitCode}; " +
                        "log: ${report.latestRun.logFile}"
                else -> "\"${report.runConfig}\" has not run yet."
            }
        }
}
