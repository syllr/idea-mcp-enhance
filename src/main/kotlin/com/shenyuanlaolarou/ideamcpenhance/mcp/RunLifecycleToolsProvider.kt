package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.projectOrNull
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.coroutineContext

/**
 * 工具共用的骨架：兜住异常 → 跑具体逻辑。
 *
 * 统一在这里捕获是刻意的：MCP 工具把异常抛出去，agent 拿到的是不可读的失败，而不是结构化错误。
 * 一律转成 `McpToolCallResult.error(...)`，`structuredContent` 里保留同样的信息。
 *
 * 包内可见：`inspect_run_configuration` 与新的 run/stop/status 工具都复用它。
 */
internal abstract class BaseRunTool : McpTool {

    // 参数名与父接口保持一致（`McpTool.call(args)`），避免具名实参调用时对不上。
    final override suspend fun call(args: JsonObject): McpToolCallResult = try {
        body(args)
    } catch (e: Throwable) {
        val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
        errorResult("Tool ${descriptor.name} failed: $detail")
    }

    protected abstract suspend fun body(arguments: JsonObject): McpToolCallResult

    protected fun errorResult(message: String, structured: JsonObject? = null): McpToolCallResult =
        McpToolCallResult.error(message, structured)

    /** 取当前 MCP 调用所属的项目。项目被关掉 / 会话没有绑定项目时返回 null。 */
    protected suspend fun currentProject(): Project? = coroutineContext.projectOrNull

    /** `runConfig` 缺失时统一的错误返回。 */
    protected fun missingNameError(): McpToolCallResult =
        errorResult(
            "Missing required argument `runConfig`.",
            buildJsonObject { put("argument", "runConfig") },
        )

    /**
     * 找不到配置时的错误结果，附带候选名。
     *
     * 把候选名一并返回是刻意的：agent 拿到"没找到"却不知道有哪些候选，就只能反复瞎猜配置名；
     * 给出候选能把重试收敛到一次。
     */
    protected fun unknownConfiguration(project: Project, requestedName: String): McpToolCallResult {
        val report = UnknownConfigurationReport(requestedName, availableConfigurationNames(project))
        return McpToolCallResult.error(report.message, report.toJson())
    }

    protected fun noProjectResult(toolName: String): McpToolCallResult =
        McpToolCallResult.error("$toolName: no project is bound to this MCP session.", null)
}

/**
 * 这条配置该当 job 还是 server 跑：看配置自己声明的 [SERVER_RUN_ENV]，缺省当 job。
 */
internal fun runKindOfConfiguration(project: Project, settings: RunnerAndConfigurationSettings): RunKind {
    val envs = readRunConfigurationDefinition(project, settings)?.envs.orEmpty()
    return runKindOf(envs)
}

/**
 * 等窗口用完、结果未知时的固定警告：把"不知道"说清楚。
 *
 * 必须出现在 `warnings[]` 里，因为 `started = null` 是个新状态，调用方（尤其是 agent）
 * 很容易把它当成失败去重试——那会撞上平台的启动门，或者干脆起出第二个实例。
 */
internal const val NOT_AWAITED_WARNING =
    "The start was submitted but the process did not appear within the wait window: the result is " +
        "unknown until before-launch steps finish. Check the matching status tool to see when it is up."

/** 等新进程被创建的上限；也是 job 等待退出的预算。 */
internal const val DEFAULT_START_TIMEOUT_MS = 300_000

/** 等旧实例停下的上限。 */
internal const val DEFAULT_WAIT_TIMEOUT_MS = 300_000

internal fun defaultStartTimeoutMs(): Int = DEFAULT_START_TIMEOUT_MS

internal fun defaultWaitTimeoutMs(): Int = DEFAULT_WAIT_TIMEOUT_MS
