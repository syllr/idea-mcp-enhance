package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolsProvider
import com.intellij.mcpserver.projectOrNull
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.coroutineContext

/**
 * Deployment 的**写**通道：`hosts.json` → IDE 的 Deployment 面板。
 *
 * 读通道（SSH 配置 / 映射）已经合并进 `get_project_context`；传输在上传 / 下载工具里。
 *
 * ## 前提条件由链式 optional 依赖把守（不是运行时检查）
 *
 * ```
 * plugin.xml     → mcpserver.xml    （com.intellij.mcpServer）
 * mcpserver.xml  → deployment.xml   （com.jetbrains.plugins.webDeployment）
 * ```
 *
 * 只有两个插件都在时 `deployment.xml` 才会被读取、本 provider 才会注册。
 */
class DeploymentToolsProvider : McpToolsProvider {

    override fun getTools(): List<McpTool> = listOf(SyncDeploymentsTool())
}

/**
 * Deployment 工具的共用骨架：兜住异常 → 跑具体逻辑。
 *
 * 与 `BaseRunTool` 同样的理由：MCP 工具把异常抛出去，agent 拿到的是不可读的失败；
 * 统一转成 [McpToolCallResult.error]，让失败至少是可读的结构化结果。
 */
internal abstract class BaseDeploymentTool : McpTool {

    // 参数名与父接口保持一致（`McpTool.call(args)`），避免具名实参调用时对不上。
    final override suspend fun call(args: JsonObject): McpToolCallResult = try {
        body(args)
    } catch (e: DeploymentConfigException) {
        // 配置问题得让调用方转给用户去改，不能包成 internal_error。
        McpToolCallResult.error("[deployment_config_incomplete] ${e.message}", null)
    } catch (e: TransferStillRunningException) {
        // force 没能把旧传输停下来：旧传输仍在写远端，不能再起一条。
        McpToolCallResult.error("[transfer_busy] ${e.message}", null)
    } catch (e: Throwable) {
        val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
        McpToolCallResult.error("Tool ${descriptor.name} failed: $detail", null)
    }

    protected abstract suspend fun body(arguments: JsonObject): McpToolCallResult

    /** 取当前 MCP 调用所属的项目。项目被关掉 / 会话没有绑定项目时返回 null。 */
    internal suspend fun currentProject(): Project? = coroutineContext.projectOrNull

    internal fun invalidArgument(message: String): McpToolCallResult =
        McpToolCallResult.error("[invalid_argument] $message", null)
}

// ---------------------------------------------------------------------------
// sync_deployments（hosts.json → IDE 的 Deployment 面板）
// ---------------------------------------------------------------------------

private class SyncDeploymentsTool : BaseDeploymentTool() {

    override val descriptor: McpToolDescriptor = syncDeploymentsDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return McpToolCallResult.error(
            "$SYNC_DEPLOYMENTS_TOOL_NAME: no project is bound to this MCP session.",
            null,
        )

        val server = arguments["server"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (server.isEmpty()) return invalidArgument("server 不能为空。")

        val rawDeployments = arguments["deployments"]?.let { element ->
            runCatching { element.jsonArray }.getOrNull()
        } ?: return invalidArgument("deployments 必须是数组。")

        val requests = mutableListOf<DeploymentSyncRequest>()
        for (element in rawDeployments) {
            val record = runCatching { element.jsonObject }.getOrNull()
                ?: return invalidArgument("deployments 里有不是对象的条目。")
            val request = parseDeployment(record) ?: return invalidArgument(
                "deployment 缺少 name / localPath / deployPath，或有非法的 exclude。",
            )
            requests += request
        }

        val report = syncDeployments(project, server, requests)
        val summary = buildString {
            append("Synced ").append(requests.size).append(" deployment(s) to server ").append(server)
            append(": created=").append(report.created.size)
            append(", updated=").append(report.updated.size)
            append(", unchanged=").append(report.unchanged.size)
            if (report.orphaned.isNotEmpty()) {
                append(", orphaned=").append(report.orphaned.joinToString(", "))
            }
        }
        return McpToolCallResult.text(summary, report.toJson())
    }

    private fun parseDeployment(record: JsonObject): DeploymentSyncRequest? {
        val name = record["name"]?.jsonPrimitive?.content?.trim().orEmpty()
        val localPath = record["localPath"]?.jsonPrimitive?.content?.trim().orEmpty()
        val deployPath = record["deployPath"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (name.isEmpty() || localPath.isEmpty() || deployPath.isEmpty()) return null

        // 没传 = 空列表；传了但不是字符串数组 → 拒绝。
        // 之前非数组会被静默当成空列表，从而**清空**已有排除项（数据损失）。
        val excludeElement = record["exclude"]
        val exclude = if (excludeElement == null) {
            JsonArray(emptyList())
        } else {
            runCatching { excludeElement.jsonArray }.getOrNull() ?: return null
        }
        // 保留空串与非法条目，交给 syncDeployments 里的 requireValidExcludes 逐条报错
        // （这里过滤掉会让 "exclude: [\"\"]" 静默变成「没有 exclude」）。
        val paths = exclude.map { element ->
            val primitive = element as? JsonPrimitive ?: return null
            if (!primitive.isString) return null
            primitive.content.trim()
        }

        return DeploymentSyncRequest(name, localPath, deployPath, paths)
    }
}
