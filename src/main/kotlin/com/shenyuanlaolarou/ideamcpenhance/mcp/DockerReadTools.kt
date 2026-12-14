package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File

internal fun composeProjectNameFor(project: Project, settings: com.intellij.execution.RunnerAndConfigurationSettings): String? {
    val sourceFilePath = dockerSourceFilePath(settings) ?: return null
    val file = runCatching {
        if (File(sourceFilePath).isAbsolute) File(sourceFilePath) else File(project.basePath, sourceFilePath)
    }.getOrNull() ?: return null
    val declared = runCatching {
        COMPOSE_NAME_LINE.find(file.readText())?.groupValues?.get(1)
    }.getOrNull()
    return declared ?: file.parentFile?.name
}

internal fun dockerSourceFilePath(settings: com.intellij.execution.RunnerAndConfigurationSettings): String? =
    deploymentConfigurationOf(settings.configuration)?.sourceFilePath

private val COMPOSE_SERVICE_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("properties", properties(
        "name" to property("string", "Service name."),
        "status" to property("string", "UP, STOPPED, ERROR, HEALTHY, UNHEALTHY or WITHOUT_CONTAINERS."),
        "containers" to property("integer", "Number of containers of this service."),
    ))
    put("required", buildJsonArray {
        add(JsonPrimitive("name"))
        add(JsonPrimitive("status"))
        add(JsonPrimitive("containers"))
    })
}

private val COMPOSE_PROJECT_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("properties", properties(
        "server" to property("string", "Docker server name."),
        "name" to property("string", "Compose project name."),
        "deploying" to property("boolean", "At least one service has no containers yet."),
        "deployed" to property("boolean", "Every service is UP or HEALTHY."),
        "failed" to property("boolean", "At least one service is in ERROR."),
        "composeFiles" to arrayOf(property("string", "Compose file path."), "Compose files of this project."),
        "services" to arrayOf(COMPOSE_SERVICE_SCHEMA, "Services of this project."),
    ))
    put("required", buildJsonArray {
        add(JsonPrimitive("server"))
        add(JsonPrimitive("name"))
        add(JsonPrimitive("deploying"))
        add(JsonPrimitive("deployed"))
        add(JsonPrimitive("failed"))
        add(JsonPrimitive("composeFiles"))
        add(JsonPrimitive("services"))
    })
}

private val listComposeProjectsDescriptor = McpToolDescriptor(
    "list_compose_projects",
    "List Docker Compose Projects",
    """
    List the Docker Compose projects known to the IDE's Docker backend, with their services and
    statuses. This reads the Docker model (not the run-configuration deployment records), so it also
    works in split sessions where the deployment UI lives in the frontend.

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

internal class ListComposeProjectsTool : BaseRunTool() {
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

internal class DockerStatusTool : BaseRunTool() {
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

internal class ListDockerDeploymentsTool : BaseRunTool() {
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
