package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject

/**
 * `get_project_context`：OpenCode 唯一的「读」数据通道。
 *
 * 探活、环境注入、SSH 凭据、Deployment 映射都收敛到这一次调用。**无状态全量**：
 * 每次返回相同的快照，调用方不需要维护上次结果。
 *
 * 这个工具注册在 `mcpserver.xml`（只依赖 MCP Server），所以 **Community 版也有环境通道**。
 * Deployment 部分通过反射找 `DeploymentContextLoader`：webDeployment 不在时类加载失败，
 * 降级成空列表 + 一条 `deployment_plugin_missing`，不影响其余字段。
 *
 * 注册在 `mcpserver.xml`，由 `SessionContextToolsProvider` 暴露。
 */
class SessionContextToolsProvider : McpToolsProvider {

    override fun getTools(): List<McpTool> = listOf(GetProjectContextTool())
}

/**
 * 环境采集的 60s 缓存。
 *
 * `env` 要碰项目模型（SDK / 解释器），索引期就是慢。调用方 10s 轮询一次，但这里不跟着
 * 重算：servers / deployments 每次重读（纯内存配置），env 只在缓存过期时重新聚合。
 */
internal class SessionContextEnvironmentCache {

    private val lock = Any()
    private var cachedAt = 0L
    private var cached: ProjectEnv? = null

    fun environment(project: Project): ProjectEnv = synchronized(lock) {
        val now = System.currentTimeMillis()
        val current = cached
        if (current != null && now - cachedAt < ENV_TTL_MS) return current
        val fresh = project.service<ProjectTerminalEnvRegistry>().aggregate(project)
        cached = fresh
        cachedAt = now
        fresh
    }

    private companion object {
        const val ENV_TTL_MS = 60_000L
    }
}

private class GetProjectContextTool : BaseMcpTool() {

    override val descriptor: McpToolDescriptor = getProjectContextDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return McpToolCallResult.error(
            "$GET_PROJECT_CONTEXT_TOOL_NAME: no project is bound to this MCP session.",
            null,
        )

        val projectPath = project.basePath.orEmpty()
        val env = project.service<SessionContextEnvironmentCache>().environment(project)
        val ssh = sshServersWithCredentials(project)
        val deployment = deploymentSnapshot(project)
        val problems = ssh.problems + deployment.problems
        val report = ProjectContextReport(
            projectPath = projectPath,
            env = env,
            servers = ssh.servers,
            deployments = deployment.deployments,
            problems = problems,
        )
        return McpToolCallResult.text(summaryOf(report), report.toJson())
    }

    /**
     * 给调用方日志 / 模型看的摘要。
     *
     * **绝不能出现凭据字段**：密码、口令、私钥路径只在 `structuredContent` 里。
     */
    private fun summaryOf(report: ProjectContextReport): String = buildString {
        append("[PROJECT] ").append(report.projectPath.ifEmpty { "(no base path)" })
        append('\n').append("[PATH] ").append(report.env.path.ifEmpty { "(none)" })
        if (report.servers.isNotEmpty()) {
            append('\n').append("[SERVERS] ").append(report.servers.size)
            report.servers.forEach { server ->
                append('\n').append("  - ").append(server.name)
                append(' ').append(server.host).append(':').append(server.port)
                append(' ').append(server.username)
                append(" [").append(server.authType).append(']')
            }
        }
        if (report.deployments.isNotEmpty()) {
            append('\n').append("[DEPLOYMENTS] ").append(report.deployments.size)
            report.deployments.forEach { deployment ->
                append('\n').append("  - ").append(deployment.name)
                append(" @ ").append(deployment.server)
                append("  ").append(deployment.localPath).append(" -> ").append(deployment.deployPath)
                if (deployment.exclude.isNotEmpty()) {
                    append("  exclude=").append(deployment.exclude.joinToString(","))
                }
            }
        }
        if (report.problems.isNotEmpty()) {
            append('\n').append("[PROBLEMS] ").append(report.problems.size)
            report.problems.forEach { problem ->
                append('\n').append("  - [").append(problem.code).append("] ")
                problem.subject?.let { append(it).append(": ") }
                append(problem.message)
            }
        }
    }
}

/**
 * IDE Deployment 面板的快照。webDeployment 存在时由 `deployment.xml` 那一层的
 * `DeploymentContextLoader` 提供；缺失时降级为空 + 一条 problem。
 *
 * 用反射而不是编译期引用，是为了让这个文件留在 `mcpserver.xml` 层：
 * 直接 import `com.jetbrains.plugins.webDeployment.*` 会让 Community 版在类加载时就失败。
 */
private fun deploymentSnapshot(project: Project): DeploymentSnapshot = try {
    val loader = Class.forName("com.shenyuanlaolarou.ideamcpenhance.mcp.DeploymentContextLoader")
    val method = loader.getMethod("collect", Project::class.java)
    when (val result = method.invoke(null, project)) {
        is DeploymentSnapshot -> result
        else -> DeploymentSnapshot(
            problems = listOf(
                ContextProblem(
                    "deployment_context_invalid",
                    null,
                    "DeploymentContextLoader.collect 返回了意外的类型：${result?.javaClass?.name}",
                ),
            ),
        )
    }
} catch (_: ClassNotFoundException) {
    DeploymentSnapshot(
        problems = listOf(
            ContextProblem(
                "deployment_plugin_missing",
                null,
                "IDE 没有 Deployment 插件（FTP/SFTP，仅 Ultimate），deployments 为空。",
            ),
        ),
    )
} catch (error: LinkageError) {
    DeploymentSnapshot(
        problems = listOf(
            ContextProblem(
                "deployment_plugin_missing",
                null,
                "Deployment 插件不可用：${error.message ?: error.javaClass.simpleName}",
            ),
        ),
    )
} catch (error: Throwable) {
    val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
    DeploymentSnapshot(
        problems = listOf(
            ContextProblem(
                "deployment_context_failed",
                null,
                "读取 IDE Deployment 配置失败：${cause.message ?: cause.javaClass.simpleName}",
            ),
        ),
    )
}
