package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.RunManager
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal class ListRunConfigurationsTool : BaseRunTool() {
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
    putJsonArray("beforeLaunchOf") { beforeLaunchOf.forEach { add(JsonPrimitive(it)) } }
}

private fun beforeLaunchLines(entries: List<RunningConfiguration>): String {
    val lines = entries.mapNotNull { item ->
        val detail = item.describeBeforeLaunch() ?: return@mapNotNull null
        "- ${item.state.name}: $detail"
    }
    return if (lines.isEmpty()) "" else "\n" + lines.joinToString("\n")
}

/** list_running_services / list_running_jobs 共用的 body 逻辑。 */
private suspend fun BaseRunTool.runningListBody(
    arguments: JsonObject,
    kind: RunTargetKind,
    payloadKey: String,
    noRunningText: String,
    noun: String,
): McpToolCallResult {
    val project = currentProject() ?: return noProjectResult(descriptor.name)
    val entries = runningEntries(project, kind)
    val instanceCount = entries.sumOf { it.state.instances.size }
    val text = if (entries.isEmpty()) {
        noRunningText
    } else {
        "Found ${entries.size} running $noun(s), $instanceCount live instance(s)." + beforeLaunchLines(entries)
    }
    return McpToolCallResult.text(
        text,
        buildJsonObject {
            putJsonArray(payloadKey) { entries.forEach { add(it.toTargetJson(kind)) } }
        },
    )
}

internal class ListRunningServicesTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = listRunningServicesDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult =
        runningListBody(arguments, RunTargetKind.SERVICE, "services", "No service is running in this project.", "service")
}

internal class ListRunningJobsTool : BaseRunTool() {
    override val descriptor: McpToolDescriptor = listRunningJobsDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult =
        runningListBody(arguments, RunTargetKind.JOB, "jobs", "No job is running in this project.", "job")
}
