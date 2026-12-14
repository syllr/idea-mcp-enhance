package com.shenyuanlaolarou.ideamcpenhance.mcp

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 按"跑起来是什么"把 Run Configuration 分成三类，每类只暴露语义正确的工具。
 *
 * - **service**：常驻进程（`IDEA_MCP_ENHANCE_SERVER_RUN_CONFIG` 标记为 server）；
 * - **job**：跑完即退（默认）；
 * - **docker**：`docker-deploy` 部署配置（compose / dockerfile / docker-image），异步执行、不产生 Run 内容。
 *
 * 为什么必须分开：三者的"成功"定义不同（进程在跑 / 退出码 / 部署已提交），
 * 用一套通用启动工具同时承载三者只会把语义搅在一起（例如把正在跑的 job 杀掉）。
 */
internal enum class RunTargetKind(val id: String) {
    SERVICE("service"),
    JOB("job"),
    DOCKER("docker"),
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

/** `run_service` / `run_job` / `restart_service` 的统一报告（进程型 run）。 */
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
    /** 长任务句柄：job 没在第一次等待窗口内结束时返回，续查时带上它。 */
    val runId: String? = null,
    /** 本次调用为续查实际等待的毫秒数；第一次调用为 null。 */
    val waitedMs: Long? = null,
    val output: String = "",
    val fullOutputPath: String? = null,
    val exitCode: Int? = null,
    val exited: Boolean? = null,
    val transition: List<RunTransitionStep> = emptyList(),
    val warnings: List<String> = emptyList(),
    val beforeRunTasks: List<RunningBeforeLaunchStep> = emptyList(),
)

internal fun RunTargetReport.toJson(): JsonObject = buildJsonObject {
    put("runConfig", runConfig)
    put("kind", kind.id)
    put("result", result.id)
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
    putJsonArray("transition") { transition.forEach { add(it.toJson()) } }
    putJsonArray("beforeRunTasks") { beforeRunTasks.forEach { add(it.toJson()) } }
    putJsonArray("warnings") { warnings.forEach { add(JsonPrimitive(it)) } }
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
        put("latestRun", latestRun?.toJson() ?: JsonNull)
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
internal data class DockerRunReport(
    val runConfig: String,
    val kind: RunTargetKind = RunTargetKind.DOCKER,
    val result: RunTargetResult,
    val runId: String? = null,
    val composeProject: String? = null,
    val source: String? = null,
    val services: List<String>? = null,
    val build: Boolean? = null,
    val composeServices: List<ComposeServiceState> = emptyList(),
    val output: String = "",
    val startFailure: String? = null,
    val beforeRunTasks: List<RunningBeforeLaunchStep> = emptyList(),
    val warnings: List<String> = emptyList(),
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("runConfig", runConfig)
        put("kind", kind.id)
        put("result", result.id)
        build?.let { put("build", it) }
        runId?.let { put("runID", it) }
        composeProject?.let { put("composeProject", it) }
        source?.let { put("source", it) }
        putJsonArray("services") { services.orEmpty().forEach { add(JsonPrimitive(it)) } }
        if (composeServices.isNotEmpty()) {
            putJsonArray("composeServices") {
                for (service in composeServices) {
                    add(buildJsonObject {
                        put("name", service.name)
                        put("status", service.status)
                        put("containers", service.containers)
                        if (service.containerStates.isNotEmpty()) {
                            putJsonArray("containerStates") {
                                service.containerStates.forEach { add(JsonPrimitive(it)) }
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
            putJsonArray("warnings") { warnings.forEach { add(JsonPrimitive(it)) } }
        }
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
