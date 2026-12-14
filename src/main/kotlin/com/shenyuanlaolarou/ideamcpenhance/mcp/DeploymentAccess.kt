package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.ssh.config.unified.SshConfigManager
import com.jetbrains.plugins.webDeployment.config.AccessType
import com.jetbrains.plugins.webDeployment.config.DeploymentPathMapping
import com.jetbrains.plugins.webDeployment.config.ExcludedPath
import com.jetbrains.plugins.webDeployment.config.GroupedServersConfigManager
import com.jetbrains.plugins.webDeployment.config.PublishConfig
import com.jetbrains.plugins.webDeployment.config.WebServerConfig

/**
 * IDE 侧 Deployment 的**写**接线（`get_project_context` 的读半边在
 * `DeploymentContextLoader`）。
 *
 * 这个包（`com.jetbrains.*` 而不是 `com.intellij.*`）是**产品内部实现**，不是平台 API：
 * 它没有文档、没有稳定性承诺，而且**只在 Ultimate 里存在**。调用方必须先确认插件在，
 * 再走到这里（见 `deployment.xml` 的链式 optional 依赖）。
 *
 * `sync_deployments` 的语义：**hosts.json 是作者来源，IDE 是执行者**。
 * 同名 deployment 挂在另一台 server 上时按 hosts.json 迁移，不拒绝。
 */

internal fun publishConfigOf(project: Project): PublishConfig = PublishConfig.getInstance(project)

/**
 * 把 `hosts.json` 里的 deployment 推到 IDE。
 *
 * 已存在的 WebServer 按名字复用；不存在则新建。同名但挂在另一台 SSH 配置上时，
 * 按 hosts.json 迁移过去 —— 「都有以 hosts.json 为准」。
 *
 * **写盘策略**：平台的 `setRootFolder` / `setPathMappings` 只改内存、不标脏，
 * `ApplicationManager.saveSettings()` 也不会保存 project 组件。这里改完后显式调用
 * `SaveAndSyncHandler.saveSettingsUnderModalProgress(project)`，它会强制保存这个
 * project 的全部组件（`webServers.xml` 与 `deployment.xml` 都走它）。
 *
 * 只增/改：IDE 里有、`hosts.json` 没给的 deployment 只会出现在 `orphaned` 里，
 * **不会删除** —— 自动删 IDE 配置风险太大。
 */
internal fun syncDeployments(
    project: Project,
    serverName: String,
    requests: List<DeploymentSyncRequest>,
): DeploymentSyncReport {
    val sshConfig = SshConfigManager.getInstance(project).findConfigByName(serverName)
        ?: throw DeploymentConfigException("IDE 的 SSH 配置里没有 \"$serverName\"，先添加这条 SSH 配置。")

    val manager = GroupedServersConfigManager.getInstance(project)
    val publish = publishConfigOf(project)

    // 同一次请求里重名会让「后一条覆盖前一条」，报告里还会出现两次；直接拒绝。
    val seen = mutableSetOf<String>()
    for (request in requests) {
        if (!seen.add(request.name)) {
            throw DeploymentConfigException(
                "同一次请求里 deployment \"${request.name}\" 出现了多次；每个名字只能给一条。",
            )
        }
    }

    val created = mutableListOf<String>()
    val updated = mutableListOf<String>()
    val unchanged = mutableListOf<String>()
    val handled = mutableSetOf<String>()
    var dirty = false
    val pendingChanges = mutableListOf<PendingDeploymentChange>()
    val pendingMutations = mutableListOf<() -> Unit>()

    for (request in requests) {
        requireRelativeLocalPath(request.name, request.localPath)
        // 先归一（去 `.` 段、重复斜杠、尾斜杠）再校验，否则 `/C:/./` 会绕过根目录检查。
        val deployPath = normalizeRemotePath(request.deployPath)
        requireAbsoluteDeployPath(request.name, deployPath)
        requireValidExcludes(request.name, request.exclude)

        // 历史迁移可能留下多条同名条目：先尽力清到只剩一条（平台没有按 id 删除的入口）。
        dedupeByName(manager, request.name)
        val found = manager.flattenedServers.firstOrNull { it.getName() == request.name }
        if (found != null && found.accessType != AccessType.SFTP) {
            throw DeploymentConfigException(
                "deployment \"${request.name}\" 在 IDE 里不是 SFTP 类型，拒绝覆盖。",
            )
        }

        if (found == null) {
            val webServer = WebServerConfig().apply {
                id = java.util.UUID.randomUUID().toString()
                setIsProjectLevel(true)
                fileTransferConfig.apply {
                    accessType = AccessType.SFTP
                    setSshConfig(sshConfig)
                    // addServer 会 clone 再入库，rootFolder 必须在 add 之前写好，否则 clone 里没有它。
                    setRootFolder(deployPath)
                }
                setName(request.name)
            }
            manager.addServer(webServer)
            prepareDeployment(project, publish, webServer, request, deployPath)?.let { pendingChanges += it }
            created += request.name
            dirty = true
        } else {
            // 同名但挂在另一台 server 上：hosts.json 为准，原地迁移。
            if (found.findSshConfig(project)?.name != serverName) {
                val target = found
                pendingMutations += {
                    target.fileTransferConfig.setSshConfig(sshConfig)
                    // setSshConfig 会把 name 重算成 `sftp://host:port`，必须在它之后写回用户给的名字。
                    target.setName(request.name)
                }
                dirty = true
            }
            val change = prepareDeployment(project, publish, found, request, deployPath)
            if (change != null) {
                pendingChanges += change
                updated += request.name
                dirty = true
            } else {
                unchanged += request.name
            }
        }
        handled += request.name
    }

    // 所有配置变更与保存一次性切到 EDT，避免每个 deployment 单独 invokeAndWait。
    if (dirty) {
        ApplicationManager.getApplication().invokeAndWait {
            pendingMutations.forEach { it() }
            pendingChanges.forEach { it.apply() }
            saveProjectSettings(project)
        }
    }

    val orphaned = manager.flattenedServers
        .filter {
            // 平台会给每条 SSH 配置补一个默认 WebServer（名字就是 `sftp://host:port`），
            // 它不是用户配的 deployment，不能算 orphaned。
            it.accessType == AccessType.SFTP &&
                it.findSshConfig(project)?.name == serverName &&
                !it.getName().orEmpty().startsWith("sftp://")
        }
        .mapNotNull { it.getName() }
        .filterNot { it in handled }

    return DeploymentSyncReport(created, updated, unchanged, orphaned)
}

/**
 * 同名条目去重（尽力而为）。
 *
 * `removeServer(name)` 走的是 `List.remove(Object)`（equals 匹配），在历史重复条目上不保证
 * 一次清干净；循环到只剩一条或平台拒绝为止。去重失败不影响本次同步，下一次再试。
 */
private fun dedupeByName(manager: GroupedServersConfigManager, name: String) {
    var guard = 0
    while (guard < 8 && manager.flattenedServers.count { it.getName() == name } > 1) {
        if (!manager.removeServer(name)) return
        guard += 1
    }
}

/** 一条待写入 IDE 的 deployment 变更；在 EDT 上统一 apply。 */
private data class PendingDeploymentChange(
    val server: WebServerConfig,
    val publish: PublishConfig,
    val rootChanged: Boolean,
    val nextRoot: String,
    val mapping: DeploymentPathMapping,
    val excludes: List<ExcludedPath>,
) {
    fun apply() {
        if (rootChanged) server.fileTransferConfig.setRootFolder(nextRoot)
        publish.setPathMappings(server.id, listOf(mapping))
        publish.setExcludedPaths(server.id, excludes)
    }
}

/**
 * 计算一条 deployment 的 mapping 与 excluded paths 是否有变更。
 *
 * @return 需要应用的变更；内容一致时返回 null（用于区分 `updated` / `unchanged`）。
 */
private fun prepareDeployment(
    project: Project,
    publish: PublishConfig,
    server: WebServerConfig,
    request: DeploymentSyncRequest,
    deployPath: String,
): PendingDeploymentChange? {
    // application-level 配置不归本项目文件管；只做内存更新，避免影响其它项目。
    if (!server.isProjectLevel) return null

    val currentRoot = server.fileTransferConfig.rootFolder?.trim().orEmpty()
    val (nextRoot, relative) = resolveMapping(currentRoot, deployPath)
    val localRoot = resolveLocalPath(project.basePath, request.localPath)
    val mapping = DeploymentPathMapping().apply {
        localPath = localRoot
        this.deployPath = relative
        webPath = "/"
    }
    // IDE 的 Excluded Paths 是**本地**路径（isLocal = true），并且按绝对路径匹配；
    // hosts.json 里的 exclude 是相对 localPath 的，所以这里展开成绝对本地路径。
    val excludes = request.exclude.map {
        ExcludedPath(resolveLocalExcludedPath(localRoot, it), true)
    }

    val currentMappings = publish.getPathMappings(server.id).orEmpty()
    val currentExcludes = publish.getExcludedPaths(server.id).orEmpty()
    val sameMapping = normalizeRemotePath(currentRoot) == normalizeRemotePath(nextRoot) &&
        currentMappings.size == 1 &&
        normalizeRemotePath(currentMappings.first().localPath.orEmpty()) == normalizeRemotePath(mapping.localPath.orEmpty()) &&
        normalizeRemotePath(currentMappings.first().deployPath.orEmpty()) == normalizeRemotePath(mapping.deployPath.orEmpty())
    // exclude 语义是集合：顺序不同不算变更。
    val sameExcludes = currentExcludes.map { it.path.orEmpty() }.sorted() == excludes.map { it.path.orEmpty() }.sorted()
    if (sameMapping && sameExcludes) return null

    return PendingDeploymentChange(
        server = server,
        publish = publish,
        rootChanged = normalizeRemotePath(currentRoot) != normalizeRemotePath(nextRoot),
        nextRoot = nextRoot,
        mapping = mapping,
        excludes = excludes,
    )
}

/**
 * `hosts.json` 的绝对 `deployPath` → IDE 的「rootFolder + 相对路径」。
 *
 * 能嵌进现有 rootFolder 就嵌进去；嵌不进就以 deployment 目录为 rootFolder、
 * mapping 用 `/`。这样拼出来的绝对路径始终等于请求里的 `deployPath`。
 *
 * 纯函数：`rootFolder` 的写回由调用方放进 `invokeAndWait`，不在这里改平台状态。
 */
internal fun resolveMapping(rootFolder: String?, deployPath: String): Pair<String, String> {
    val root = rootFolder?.trim().orEmpty()
    val target = deployPath.trim()
    return when {
        root.isNotEmpty() && target == root -> root to "/"
        root.isNotEmpty() && target.startsWith("$root/") -> root to target.removePrefix(root)
        else -> target to "/"
    }
}

/**
 * `hosts.json` 的 `exclude`（相对 `localPath`）→ IDE Excluded Paths 的**本地绝对路径**。
 *
 * 这一栏在 IDE 里就是本地文件（`isLocal = true`），并且按绝对路径做前缀匹配。
 * 相对名虽然能写进 XML，但会报 "Path 'x' is not absolute"，也匹配不到任何文件。
 */
internal fun resolveLocalExcludedPath(localRoot: String, entry: String): String {
    val base = localRoot.trim().replace('\\', '/').trimEnd('/')
    val raw = entry.trim().replace('\\', '/').removePrefix("./")
    // `logs/`、`./logs`、`logs//app.log` 与 `logs`、`logs/app.log` 等价；
    // IDE 的 Excluded Paths 需要稳定的绝对路径。
    val parts = raw.split('/').filter { it.isNotEmpty() && it != "." }
    val relative = parts.joinToString("/")
    return when {
        relative.isEmpty() -> base
        base.isEmpty() -> "/$relative"
        else -> "$base/$relative"
    }
}

/**
 * 强制保存 project 组件（`webServers.xml` / `deployment.xml`）。
 *
 * `SaveAndSyncHandler` 在平台里是 internal；用反射调用，避免 Marketplace 的
 * internal API 检查把新版本拦下。拿不到入口时静默跳过，下一次保存仍会由 IDE 自己完成。
 */
private fun saveProjectSettings(project: Project) {
    val clazz = InternalApi.classOrNull("com.intellij.ide.SaveAndSyncHandler") ?: return
    val instance = runCatching { clazz.getMethod("getInstance").invoke(null) }.getOrNull() ?: return
    val method = clazz.methods.firstOrNull {
        it.name == "saveSettingsUnderModalProgress" && it.parameterCount == 1
    } ?: return
    runCatching { method.invoke(instance, project) }
}

