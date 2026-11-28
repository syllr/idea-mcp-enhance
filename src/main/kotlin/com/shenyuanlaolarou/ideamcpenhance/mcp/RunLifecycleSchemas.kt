package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpToolCategory
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolSchema
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 三个 MCP 工具的**描述符**（名字、说明、输入 JSON Schema、输出 JSON Schema、行为注解）。
 *
 * 全部集中在这里而不是散落在各个工具类里，原因是描述文案本身就是对外契约：
 * agent 靠它决定"该调哪个工具、参数怎么填"，也靠 `outputSchema` 校验返回结构。
 * 改文案 / 改结构 = 改契约，必须集中且可读。
 *
 * 与内置 MCP Server 的对齐是硬要求，因此这里有两处是**逐字照抄**官方约定的：
 * [PROJECT_PATH_DESCRIPTION] 与"根级 `type: object` + `required` 数组"的 schema 形状。
 */

/** 工具分组。`alwaysIncluded=false` 表示不勾选也会被用户主动选用，不会污染默认工具列表。 */
internal val RUN_LIFECYCLE_CATEGORY = McpToolCategory(
    "Run Lifecycle",
    "com.shenyuanlaolarou.ideamcpenhance.mcp.RunLifecycle",
    false,
    false,
    null,
    "Start, stop and inspect run configurations.",
)

// ---------------------------------------------------------------------------
// 输入解析：所有可选参数都必须"没传"和"传了空串"能区分开
// ---------------------------------------------------------------------------

/**
 * 从 JSON 里取一个可选字符串。
 *
 * **不能**用 `?: default` 的写法直接把 null 折叠掉：agent 传 `""`（空串）和不传是两件事，
 * 前者通常表示"显式清空"，后者表示"保持不变"。这里把 null / JsonNull / 非字符串统一当作"没传"。
 */
internal fun JsonObject.optionalString(key: String): String? {
    val element = this[key] ?: return null
    if (element is kotlinx.serialization.json.JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    if (!primitive.isString) return null
    return primitive.content.takeIf { it.isNotEmpty() }
}

/** 取一个可选整数；非整数 / 缺省 / ≤0 一律回落到 [default]。 */
internal fun JsonObject.optionalInt(key: String, default: Int): Int {
    val element = this[key] ?: return default
    if (element is kotlinx.serialization.json.JsonNull) return default
    val primitive = element as? JsonPrimitive ?: return default
    return primitive.content.toIntOrNull()?.takeIf { it > 0 } ?: default
}

/** 取一个可选布尔；只认显式的 `true` / `false`，其余一律回落到 [default]。 */
internal fun JsonObject.optionalBoolean(key: String, default: Boolean): Boolean {
    val element = this[key] ?: return default
    val primitive = element as? JsonPrimitive ?: return default
    return primitive.content.toBooleanStrictOrNull() ?: default
}

/** 取必填字符串；缺失或空白时返回 null，由调用方转成错误结果而不是抛异常。 */
internal fun JsonObject.requiredString(key: String): String? =
    optionalString(key)?.trim()?.takeIf { it.isNotEmpty() }

/**
 * 取一个可选的字符串数组。
 *
 * 与 [optionalString] 一样区分「没传」和「传了空数组」：前者返回 null（沿用配置自己的值），
 * 后者返回空列表（显式表示"所有服务"）。
 */
internal fun JsonObject.optionalStringList(key: String): List<String>? {
    val element = this[key] ?: return null
    if (element is kotlinx.serialization.json.JsonNull) return null
    val array = element as? kotlinx.serialization.json.JsonArray ?: return null
    return array.mapNotNull { item ->
        (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    }
}

// ---------------------------------------------------------------------------
// schema 构造小工具
// ---------------------------------------------------------------------------

// 下面这些构 schema 的小工具是**两套工具共用**的（Run Lifecycle 与 Deployment），
// 所以是 internal 而不是 private：DeploymentSchemas 与 RunLifecycleSchemas 同包，
// 共用一份可以避免两边各写一套、日后悄悄漂移。

internal fun property(type: String, description: String): JsonObject = buildJsonObject {
    put("type", JsonPrimitive(type))
    put("description", JsonPrimitive(description))
}

/**
 * 可空属性，写成官方那种 `"type": ["integer", "null"]`。
 *
 * 输出 schema 里凡是有可能出现 null 的字段都用它——直接写 `"integer"` 会让严格客户端
 * 在一个正常返回（例如进程还在跑、`exitCode` 为 null）上校验失败。
 */
internal fun nullableProperty(type: String, description: String): JsonObject = buildJsonObject {
    put("type", buildJsonArray {
        add(JsonPrimitive(type))
        add(JsonPrimitive("null"))
    })
    put("description", JsonPrimitive(description))
}

internal fun arrayOf(item: JsonObject, description: String? = null): JsonObject = buildJsonObject {
    put("type", JsonPrimitive("array"))
    if (description != null) put("description", JsonPrimitive(description))
    put("items", item)
}

internal fun properties(vararg entries: Pair<String, JsonObject>): JsonObject =
    JsonObject(entries.toMap())

internal fun schema(
    properties: JsonObject,
    required: Set<String> = emptySet(),
): McpToolSchema = McpToolSchema(
    propertiesSchema = properties,
    requiredProperties = required,
    definitions = emptyMap(),
)

internal fun annotations(
    readOnly: Boolean,
    destructive: Boolean,
    idempotent: Boolean,
    openWorld: Boolean = false,
) = ToolAnnotations(readOnlyHint = readOnly, destructiveHint = destructive, idempotentHint = idempotent, openWorldHint = openWorld)

/**
 * `projectPath` 参数，**逐字照抄**内置 MCP Server 的描述。
 *
 * 为什么要跟它一模一样：MCP Server 在派发任何工具之前会先解析"这次调用针对哪个项目"，
 * 解析依据是 **header `IJ_MCP_SERVER_PROJECT_PATH` 或调用参数里的 `projectPath`**。
 * 客户端配了 header 时它自己就解决了；没配 header 的客户端只能靠这个参数，
 * 而 agent 只能从 schema 里知道有这个参数——所以必须声明，且必须和它认知的写法一致。
 *
 * schema 层面它是**可选**的（官方 58 个工具里有 54 个声明了它，但都不放进 `required`）。
 */
internal const val PROJECT_PATH_DESCRIPTION =
    " The project path. Pass this value ALWAYS if you are aware of it. It reduces numbers of ambiguous calls. \n" +
        " In the case you know only the current working directory you can use it as the project path.\n" +
        " If you're not aware about the project path you can ask user about it."

internal fun projectPathProperty(): JsonObject = property("string", PROJECT_PATH_DESCRIPTION)

// ---------------------------------------------------------------------------
// 输出 schema 的公共片段（多处复用，避免三份 instances[] 定义漂移）
// ---------------------------------------------------------------------------

/** 一个运行实例的状态，对应 `RunInstanceState.toJson()`。 */
internal val RUN_INSTANCE_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("description", JsonPrimitive("One Run content (one execution) of this configuration."))
    put("properties", properties(
        "executionId" to property("integer", "IDE-assigned execution id of this Run content."),
        "displayName" to property("string", "Label of the Run tool window tab; usually the configuration name plus an index."),
        "running" to property("boolean", "The process has not terminated yet."),
        "terminating" to property("boolean", "Termination was requested but the process has not exited yet."),
        "startNotified" to property("boolean", "The IDE already observed the process start. false while still running build steps."),
        "pid" to nullableProperty("integer", "Operating system process id; null when the process does not exist (yet)."),
        "exitCode" to nullableProperty("integer", "Process exit code; null while it is still running."),
    ))
    put("required", buildJsonArray {
        add(JsonPrimitive("executionId"))
        add(JsonPrimitive("displayName"))
        add(JsonPrimitive("running"))
        add(JsonPrimitive("terminating"))
        add(JsonPrimitive("startNotified"))
        add(JsonPrimitive("pid"))
        add(JsonPrimitive("exitCode"))
    })
}

/**
 * 列表工具用的**精简**实例形状。
 *
 * 刻意比 [RUN_INSTANCE_SCHEMA] 少几个字段：`isTemplate` / `running` / `exitCode` 在"只列活实例"
 * 的前提下全是常量，`displayName` 是不可信的 UI 文本；`terminating` + `startNotified` 两个布尔
 * 合并成一个 [INSTANCE_STATE_RUNNING] 之类的三态。
 */
internal val LIST_INSTANCE_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("description", JsonPrimitive("One live instance (one execution) of this configuration."))
    put("properties", properties(
        "executionId" to property("integer", "IDE-assigned execution id of this Run content."),
        "state" to property(
            "string",
            "`running` (the process is alive), `terminating` (a stop was requested but the process has not exited yet) " +
                "or `starting` (the process is not up yet — still running before-launch steps).",
        ),
        "pid" to nullableProperty("integer", "Operating system process id; null when the process does not exist (yet)."),
        "logFile" to nullableProperty(
            "string",
            "Path of the log file this instance writes to; null when no log could be captured for it.",
        ),
    ))
    put("required", buildJsonArray {
        add(JsonPrimitive("executionId"))
        add(JsonPrimitive("state"))
        add(JsonPrimitive("pid"))
        add(JsonPrimitive("logFile"))
    })
}

/**
 * 「最近一次运行」的 schema。
 *
 * 四个工具共用：`list` / `rerun` / `deploy` 的 `beforeRunTasks[].lastRun`，以及 `inspect` 的
 * `beforeRunTasks[].lastRun`。七个键即使从没跑过也保留、值为 null。
 */
internal val BEFORE_RUN_LAST_RUN_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("description", JsonPrimitive(
        "The step's most recent run; every field is null when it has never run.",
    ))
    put("properties", properties(
        "startedAt" to nullableProperty("integer", "When that run started, in epoch milliseconds."),
        "startedAtIso" to nullableProperty("string", "When that run started, in ISO-8601."),
        "endedAt" to nullableProperty("integer", "When it exited, in epoch milliseconds."),
        "durationMs" to nullableProperty("integer", "How long it ran, in milliseconds."),
        "pid" to nullableProperty("integer", "Operating system process id."),
        "exitCode" to nullableProperty("integer", "Exit code; null while it is still running."),
        "logFile" to nullableProperty("string", "The log file that run produced."),
    ))
    put("required", buildJsonArray {
        add(JsonPrimitive("startedAt"))
        add(JsonPrimitive("startedAtIso"))
        add(JsonPrimitive("endedAt"))
        add(JsonPrimitive("durationMs"))
        add(JsonPrimitive("pid"))
        add(JsonPrimitive("exitCode"))
        add(JsonPrimitive("logFile"))
    })
}

/**
 * 一条 Before launch 步骤 + 它最近一次运行。
 *
 * `list_running_services` / `list_running_jobs` 与 `run_service` / `run_job` 共用：两处都在回答
 * 「构建到底跑了没」，形状必须一致。
 */
internal val BEFORE_RUN_STEP_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("description", JsonPrimitive(
        "A before-launch step, with its most recent run.",
    ))
    put("properties", properties(
        "name" to property("string", "The configuration this step launches."),
        "enabled" to property("boolean", "false when the step is switched off in the IDE."),
        "output" to nullableProperty(
            "string",
            "Tail preview of the step's most recent log (at most 10000 characters), prefixed with " +
                "`<truncated at the start>` when cut. null when there is no log to read, or when the " +
                "tool does not read log content (the list tool leaves it null and gives `logFile`).",
        ),
        "lastRun" to BEFORE_RUN_LAST_RUN_SCHEMA,
    ))
    put("required", buildJsonArray {
        add(JsonPrimitive("name"))
        add(JsonPrimitive("enabled"))
        add(JsonPrimitive("output"))
        add(JsonPrimitive("lastRun"))
    })
}

/** 列表工具用的配置级形状：名字、类型、活着的实例。 */
internal val LIST_CONFIGURATION_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("description", JsonPrimitive("One run configuration together with its live instances and its before-launch links."))
    put("properties", properties(
        "name" to property("string", "Run configuration name."),
        "type" to property("string", "Run configuration type id, e.g. ShConfigurationType or MavenRunConfiguration."),
        "instances" to arrayOf(LIST_INSTANCE_SCHEMA, "Live instances of this configuration."),
        "beforeRunTasks" to arrayOf(
            BEFORE_RUN_STEP_SCHEMA,
            "Before-launch steps of this configuration; entry 0 runs first. Empty when it has none.",
        ),
        "beforeLaunchOf" to arrayOf(
            property("string", "Name of a run configuration."),
            "Configurations that launch this one as a before-launch step. Non-empty means this " +
                "configuration is currently running **on behalf of** those; empty means it is a " +
                "top-level run.",
        ),
    ))
    put("required", buildJsonArray {
        add(JsonPrimitive("name"))
        add(JsonPrimitive("type"))
        add(JsonPrimitive("instances"))
        add(JsonPrimitive("beforeRunTasks"))
        add(JsonPrimitive("beforeLaunchOf"))
    })
}

/** rerun 状态流转的一个节点，对应 `RunTransitionStep.toJson()`。 */
internal val RUN_TRANSITION_STEP_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("description", JsonPrimitive("One observed step of the restart, in chronological order."))
    put("properties", properties(
        "phase" to property("string", "STOPPED, STARTED, TRIGGERED, START_SUBMITTED or START_FAILED."),
        "detail" to property("string", "Human-readable detail for this step, e.g. instance count and exit codes."),
        "elapsedMs" to property("integer", "Milliseconds from issuing the rerun request to reaching this step."),
    ))
    put("required", buildJsonArray {
        add(JsonPrimitive("phase"))
        add(JsonPrimitive("detail"))
        add(JsonPrimitive("elapsedMs"))
    })
}

internal val WARNINGS_SCHEMA: JsonObject =
    arrayOf(property("string", "Warning message."), "Non-fatal problems encountered during the call.")

