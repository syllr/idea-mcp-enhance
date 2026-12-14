package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import kotlinx.serialization.json.JsonObject

internal class RunServiceTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = runServiceDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val target = when (val lookup = lookupTarget(arguments, RunTargetKind.SERVICE)) {
            is TargetLookup.Failed -> return lookup.result
            is TargetLookup.Found -> lookup.target
        }
        val (project, settings, kind) = target

        val force = arguments.optionalBoolean("force", false)
        var stoppedInstances = 0
        val running = activeDescriptorsFor(project, settings.name)
        if (running.isNotEmpty()) {
            if (!force) return alreadyRunningResult(project, settings, kind, running.size)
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

internal class RestartServiceTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = restartServiceDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val target = when (val lookup = lookupTarget(arguments, RunTargetKind.SERVICE)) {
            is TargetLookup.Failed -> return lookup.result
            is TargetLookup.Found -> lookup.target
        }
        val (project, settings, kind) = target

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

internal class StopServiceTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = stopServiceDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult =
        stopToolBody(arguments, RunTargetKind.SERVICE) { report ->
            if (report.timedOut) "${report.instances.count { it.running }} still running."
            else "all instances terminated."
        }
}

internal class ServiceStatusTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = serviceStatusDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult =
        statusToolBody(arguments, RunTargetKind.SERVICE) { report ->
            if (report.running) {
                "\"${report.runConfig}\" is running (${report.instances.count { it.running }} instance(s))."
            } else {
                "\"${report.runConfig}\" is not running."
            }
        }
}
