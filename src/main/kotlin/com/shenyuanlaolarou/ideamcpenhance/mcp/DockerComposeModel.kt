package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.docker.DockerServerRuntimesManager
import com.intellij.docker.runtimes.ComposeApplicationRuntime
import com.intellij.execution.RunManager
import com.intellij.openapi.project.Project
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** 一个 compose 项目的数据。 */
internal data class ComposeProjectInfo(
    val server: String,
    val name: String,
    val composeFiles: List<String>,
    val services: List<ComposeServiceState>,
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

internal suspend fun composeProjects(project: Project): List<ComposeProjectInfo> = dockerModelLock.withLock {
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
                        ComposeServiceState(
                            name = service,
                            status = derivedServiceStatus(states.size, states),
                            containers = states.size,
                            containerStates = states,
                        )
                    },
                )
            }
        runtimeInfos + extraInfos
    }
}

/**
 * 从 `myContainers` 聚合“项目 → 服务 → 容器状态”。
 *
 * 为什么不只用 `ComposeApplicationRuntime.serviceRuntimes`：实测一个 12 服务的项目，
 * 运行时里只建了 6 个 service，另外 6 个的容器在跑但不在列表里。
 * 容器模型带 `com.docker.compose.project` / `com.docker.compose.service` label，是完整来源。
 */
internal fun containerStatesByProject(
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
internal fun mergedServices(
    runtime: ComposeApplicationRuntime,
    byService: Map<String, List<String>>?,
): List<ComposeServiceState> {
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
        ComposeServiceState(name, status, containers, states)
    }
}

/** 强制刷新 compose 项目/服务状态；否则会读到上一次部署的缓存。 */
internal fun refreshComposeRuntime(runtime: ComposeApplicationRuntime) {
    runCatching {
        runtime.javaClass.getMethod("updateStatus\$intellij_clouds_docker").invoke(runtime)
    }
    runtime.serviceRuntimes.forEach { service ->
        runCatching {
            service.javaClass.getMethod("updateParentAndSelfStatus\$intellij_clouds_docker").invoke(service)
        }
    }
}

internal fun reflectComposeFiles(runtime: ComposeApplicationRuntime): List<String> =
    runCatching {
        val value = runtime.javaClass.getMethod("getComposeFiles").invoke(runtime)
        (value as? List<*>)?.map { it.toString() }.orEmpty()
    }.getOrDefault(emptyList())

/**
 * 服务状态从容器原文推导：`getServiceStatus()` 会落后于容器状态
 * （实测 STOPPED 的同时容器写着 `Up 45 seconds`）。
 */
private val UP_STATE = Regex("\\bUp\\b")
private val TEMP_CONTAINER = Regex("/[0-9a-f]{12}_")
private val EXITED_LONG_AGO = Regex("(hour|day)s? ago", RegexOption.IGNORE_CASE)

internal fun derivedServiceStatus(
    containers: Int,
    states: List<String>,
    raw: String = "UNKNOWN",
): String {
    if (containers == 0) return "WITHOUT_CONTAINERS"
    if (states.isEmpty()) return raw.ifBlank { "UNKNOWN" }
    if (states.any { it.contains("(unhealthy)", ignoreCase = true) }) return "UNHEALTHY"
    if (states.any { it.contains("(healthy)", ignoreCase = true) }) return "HEALTHY"
    if (states.any { state -> UP_STATE.containsMatchIn(state) }) return "UP"
    val allStopped = states.all { state ->
        state.contains("Exited", true) || state.contains("Dead", true) || state.contains("Created", true)
    }
    return if (allStopped) "STOPPED" else raw.ifBlank { "UNKNOWN" }
}

internal fun reflectServiceStatus(service: com.intellij.docker.runtimes.ComposeServiceRuntime): String =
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
internal fun serviceContainerStates(service: com.intellij.docker.runtimes.ComposeServiceRuntime): List<String> =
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

internal fun ComposeProjectInfo.toJson(): JsonObject = buildJsonObject {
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

internal fun ComposeProjectInfo.toDeploymentEntry(): DeploymentEntry = DeploymentEntry(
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
internal fun List<ComposeProjectInfo>.matching(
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
internal suspend fun composeSnapshot(project: Project, run: DockerRun, runtime: Any?): ComposeProjectInfo? {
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
            ComposeServiceState(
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
internal suspend fun settledComposeSnapshot(project: Project, run: DockerRun, runtime: Any?): ComposeProjectInfo? {
    val expected = run.composeServiceNames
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

/** 服务集合 + 状态 + 容器快照的签名；用于判断两次采样是否一致。 */
internal fun ComposeProjectInfo.signature(): String =
    services.sortedBy { it.name }.joinToString("|") { service ->
        "${service.name}:${service.status}:${service.containers}:" +
            service.containerStates.joinToString(",")
    }

/** compose 重建过程中的临时容器（`<12位hash>_<name>` 或 Created）不算终态。 */
internal fun ComposeProjectInfo.isTransient(expected: Set<String>?): Boolean {
    if (services.isEmpty()) return true
    if (services.any { it.status == "UNKNOWN" }) return true
    if (services.any { service -> service.containerStates.any { it.contains("health: starting", true) } }) return true
    if (expected != null && services.map { it.name }.toSet() != expected) return true
    if (services.any { service ->
            service.containerStates.any { state ->
                state.contains(" Created", ignoreCase = true) || TEMP_CONTAINER.containsMatchIn(state)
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
internal fun ComposeServiceState.exitedLongAgo(): Boolean =
    containerStates.any { state ->
        state.contains("Exited (0)") && EXITED_LONG_AGO.containsMatchIn(state)
    }

/** 成功返回里的服务清单；一次性任务（STOPPED + Exited (0)）要能一眼看出来。 */
internal fun composeServiceSummary(snapshot: ComposeProjectInfo?): String {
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
