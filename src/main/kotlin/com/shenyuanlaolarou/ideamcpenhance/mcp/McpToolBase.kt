package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.projectOrNull
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.coroutineContext

/**
 * 不依赖任何产品插件的 MCP 工具骨架：异常兜底、参数错误、项目解析。
 *
 * 放在 `mcpserver.xml` 这一层的 config-file 里用（例如 `get_project_context`）——
 * 它不能引用 webDeployment 等可选插件的任何类型。
 */
internal abstract class BaseMcpTool : McpTool {

    final override suspend fun call(args: JsonObject): McpToolCallResult = try {
        body(args)
    } catch (t: Throwable) {
        exceptionResult(t)
    }

    /** 把工具抛出的异常转成可读的 MCP 错误；子类可覆写以区分自己的错误码。 */
    protected open fun exceptionResult(error: Throwable): McpToolCallResult {
        val detail = error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName
        return McpToolCallResult.error("[internal_error] Tool ${descriptor.name} failed: $detail", null)
    }

    protected abstract suspend fun body(arguments: JsonObject): McpToolCallResult

    internal suspend fun currentProject(): Project? = coroutineContext.projectOrNull

    internal fun invalidArgument(message: String): McpToolCallResult =
        McpToolCallResult.error("[invalid_argument] $message", null)
}
