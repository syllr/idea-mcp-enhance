package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.openapi.project.Project
import com.jetbrains.plugins.webDeployment.config.AccessType
import com.jetbrains.plugins.webDeployment.config.GroupedServersConfigManager
import com.jetbrains.plugins.webDeployment.config.PublishConfig

/**
 * 把 IDE Deployment 面板里的配置读成 `get_project_context` 的形状。
 *
 * 这个文件属于 `deployment.xml` 那一层（只在 webDeployment 存在时加载），由 core 通过反射调用。
 *
 * 读出来的路径统一成**作者写法**：
 *
 * - `localPath` 相对项目根（`/` 分隔）；落在项目外时保留绝对路径并置 `outsideProject`；
 * - `deployPath` = `rootFolder` + mapping 的相对部分，远端绝对；
 * - `exclude` 相对 `localPath`。
 *
 * 平台会给每条 SSH 配置补一个默认 WebServer（名字是 `sftp://host:port`），它不是用户配的
 * deployment，跳过。
 */
internal object DeploymentContextLoader {

    @JvmStatic
    fun collect(project: Project): DeploymentSnapshot {
        val manager = GroupedServersConfigManager.getInstance(project)
        val publish = PublishConfig.getInstance(project)
        val basePath = project.basePath.orEmpty()
        val deployments = mutableListOf<ContextDeployment>()
        val problems = mutableListOf<ContextProblem>()

        for (server in manager.flattenedServers) {
            if (server.accessType != AccessType.SFTP) continue
            val name = server.getName().orEmpty()
            if (name.isEmpty() || name.startsWith("sftp://")) continue

            val sshName = server.findSshConfig(project)?.name
            if (sshName.isNullOrBlank()) {
                problems += ContextProblem(
                    "deployment_server_missing",
                    name,
                    "这条 deployment 没有关联可用的 SSH 配置。",
                )
                continue
            }

            val mappings = runCatching { publish.getPathMappings(server.id).orEmpty() }.getOrNull().orEmpty()
            if (mappings.isEmpty()) {
                problems += ContextProblem(
                    "deployment_no_mapping",
                    name,
                    "这条 deployment 没有配置路径映射。",
                )
                continue
            }
            if (mappings.size > 1) {
                problems += ContextProblem(
                    "deployment_multiple_mappings",
                    name,
                    "这条 deployment 有 ${mappings.size} 条映射；只返回第一条。",
                )
            }

            val mapping = mappings.first()
            val localAbs = expandPathMacros(mapping.localPath.orEmpty(), basePath)
                .replace('\\', '/')
                .trimEnd('/')
            val deployPath = joinRemotePath(
                server.fileTransferConfig.rootFolder.orEmpty(),
                mapping.deployPath.orEmpty(),
            )
            val relative = projectRelativePath(basePath, localAbs)
            if (relative == null) {
                problems += ContextProblem(
                    "deployment_local_outside_project",
                    name,
                    "localPath 不在项目目录内：$localAbs",
                )
            } else if (relative.isEmpty()) {
                problems += ContextProblem(
                    "deployment_local_root",
                    name,
                    "localPath 是项目根目录；写回 hosts.json 时必须是项目内的一个子目录。",
                )
            }

            val exclude = mutableListOf<String>()
            for (excluded in runCatching { publish.getExcludedPaths(server.id).orEmpty() }.getOrNull().orEmpty()) {
                if (!excluded.isLocal) continue
                val raw = excluded.path.orEmpty().trim()
                if (raw.isEmpty()) continue
                val normalized = raw.replace('\\', '/')
                when {
                    // 旧版同步写进去的是相对名，直接沿用。
                    !normalized.startsWith("/") && !WINDOWS_ABSOLUTE.containsMatchIn(normalized) ->
                        exclude += normalized.trimStart('/')

                    normalized == localAbs -> Unit

                    normalized.startsWith("$localAbs/") ->
                        exclude += normalized.removePrefix("$localAbs/")

                    else -> problems += ContextProblem(
                        "exclude_outside_deployment",
                        name,
                        "排除项不在 deployment 的本地目录内：$raw",
                    )
                }
            }

            deployments += ContextDeployment(
                name = name,
                server = sshName,
                localPath = relative?.takeIf { it.isNotEmpty() } ?: localAbs,
                deployPath = deployPath,
                exclude = exclude.distinct(),
                outsideProject = relative == null,
            )
        }

        return DeploymentSnapshot(deployments, problems)
    }

    private val WINDOWS_ABSOLUTE = Regex("^[A-Za-z]:/")

    /** 远端路径归一：反斜杠转 `/`，Windows 盘符补前导 `/`。 */
    private fun normalizeRemote(value: String): String {
        val slash = value.trim().replace('\\', '/')
        return when {
            slash.isEmpty() -> ""
            WINDOWS_ABSOLUTE.containsMatchIn(slash) -> "/$slash"
            else -> slash
        }
    }

    /** `rootFolder` + mapping 的相对路径 → 远端绝对路径。 */
    private fun joinRemotePath(rootFolder: String, relative: String): String {
        val root = normalizeRemote(rootFolder).trimEnd('/')
        val path = normalizeRemote(relative)
        return when {
            path.isEmpty() || path == "/" -> root.ifEmpty { "/" }
            root.isEmpty() || root == "/" -> path
            else -> "$root/${path.trimStart('/')}"
        }
    }

    /**
     * 绝对本地路径 → 相对项目根。
     *
     * @return 相对路径（项目根本身返回 `""`）；不在项目目录下时返回 null。
     */
    private fun projectRelativePath(basePath: String, localPath: String): String? {
        val base = basePath.replace('\\', '/').trimEnd('/')
        if (base.isEmpty()) return null
        val local = localPath.replace('\\', '/').trimEnd('/')
        return when {
            local == base -> ""
            local.startsWith("$base/") -> local.removePrefix("$base/")
            else -> null
        }
    }
}
