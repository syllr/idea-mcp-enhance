package com.shenyuanlaolarou.ideamcpenhance.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * MCP 工具的**纯数据层**：不含任何平台类型，也不在这里做 IO。
 *
 * 平台接线（`RunConfigAccess`）负责把 `RunContentDescriptor` / `ProcessHandler` 拍平成这里的
 * [RunInstanceState]；本文件只负责"数据 → JSON"。
 *
 * 这样切分的理由与 prompt 那边一致：agent 真正依赖的是**返回 JSON 的形状**，把它做成纯函数就能在
 * 纯 JUnit 里逐字段断言，不需要启动 IDE，也就不必启动一个 Run Configuration 去验证。
 */

/** 实例状态：`running`（进程在跑）。 */
internal const val INSTANCE_STATE_RUNNING = "running"

/** 实例状态：`terminating`（已请求停止，还没退出）。 */
internal const val INSTANCE_STATE_TERMINATING = "terminating"

/** 实例状态：`starting`（进程还没挂上，还在 before-launch / 启动中）。 */
internal const val INSTANCE_STATE_STARTING = "starting"

/**
 * 一个运行实例（一次 Run 执行）的实时状态。
 *
 * 注意一个配置可以对应**多个**实例：内置 MCP 的 `execute_run_configuration` 每调一次就 spawn 一个新进程，
 * 所以"这个配置在跑几个"本身就是个需要回答的问题。
 *
 * @param executionId IDE 分配的执行 id（[com.intellij.execution.ui.RunContentDescriptor.getExecutionId]）
 * @param displayName Run 工具窗口标签上的名字，通常等于配置名加序号
 * @param running 进程尚未退出（`!isProcessTerminated`）
 * @param terminating 已请求终止但尚未退出
 * @param startNotified IDE 已经收到"进程启动"通知；false 表示还卡在启动阶段（跑的是构建脚本，不是被测进程）
 * @param pid 操作系统进程号；拿不到时为 null（进程尚未真正创建）
 * @param exitCode 退出码；仍在运行时为 null
 * @param logFile 这次运行的日志文件路径；没采到时为 null（见 [RunLogAccess]）
 * @param startedAtMillis 这次运行的开始时刻；从日志戳里读（没采到日志时为 null）
 */
data class RunInstanceState(
    val executionId: Long,
    val displayName: String,
    val running: Boolean,
    val terminating: Boolean,
    val startNotified: Boolean,
    val pid: Long?,
    val exitCode: Int?,
    val logFile: String? = null,
    val startedAtMillis: Long? = null,
) {
    /** 是否处于"已经要求停、但还没停下来"的中间态——`stop` 超时后需要 force 的就是这些。 */
    val stuckTerminating: Boolean get() = terminating && !running

    /**
     * 三态。
     *
     * 列表工具用它替代 `running` / `terminating` / `startNotified` 三个布尔 ——
     * 三个布尔要靠组合判断，一个字段一眼就能看出实例当前状态。
     */
    val state: String
        get() = when {
            terminating -> INSTANCE_STATE_TERMINATING
            running && !startNotified -> INSTANCE_STATE_STARTING
            else -> INSTANCE_STATE_RUNNING
        }
}

/**
 * 一个 Run Configuration 及其当前所有运行实例。
 *
 * @param instances 该配置当前存在的所有 Run 内容（可能为空 = 没跑过或已停）
 */
data class RunConfigurationState(
    val name: String,
    val typeId: String,
    val isTemplate: Boolean,
    val instances: List<RunInstanceState>,
) {
    /** 是否至少有一个活着的实例。 */
    val running: Boolean get() = instances.any { it.running }

    /** 活着的实例个数。>1 就说明重复启动了（端口漂移的根因）。 */
    val runningInstanceCount: Int get() = instances.count { it.running }
}

/**
 * "平台正在等用户交互（模态对话框占着 EDT）"时的说明文案（纯函数，便于单测）。
 *
 * 这是**用户的卡点**，不是瞬时故障：工具自己重试多少次都没用，必须由 AI 转告用户去 IDE 里处理。
 * 所以文案 MUST 明确点名这一点，并给出"处理完再调一次"的下一步；同时提醒重试前先查状态
 * （排队中的提交可能稍后才真的发生）。
 *
 * 刻意**不带毫秒数**：主动判断（`modalDialogBlockingUser`）时根本没有等，带上时间只会误导。
 */
internal fun userMustActReason(runConfig: String): String =
    "This requires the user to act in the IDE: the IDE's UI thread is busy, most likely waiting for the user " +
        "(a modal dialog such as \"Edit Configuration\", or a settings window they opened), so it cannot start " +
        "\"$runConfig\" for you right now. " +
        "Tell the user to finish that dialog in the IDE (fix the configuration, then press Run — or press Cancel), " +
        "and call this tool again afterwards. Before retrying, check `list_running_services` / " +
        "`list_running_jobs` (or the matching status tool): " +
        "a request that was already queued may still be delivered late."

/**
 * 只留活实例的投影。
 *
 * 给"只报现在什么在跑"的 `list_running_services` / `list_running_jobs` 用。切完之后返回里就不含任何"不在跑"的东西：
 * 已结束的 Run 内容（Run 工具窗口留下的标签页）不再出现，于是 `running` 恒为 true、`exitCode` 恒为 null，
 * 而 `runningInstanceCount` 也就等价于 `instances` 的长度。
 *
 * 与 `stop_*` 等动作工具的区别是刻意的：那些工具要报告"它实际动过哪些实例"，所以保留已结束的记录
 * （退出码正是"停干净了没有"的证据）；而 list 回答的是"现在什么在跑"。
 */
fun RunConfigurationState.onlyRunningInstances(): RunConfigurationState =
    copy(instances = instances.filter { it.running })

/** `stop_service` / `stop_job` 的结果。 */
internal data class StopReport(
    val runConfig: String,
    val kind: RunTargetKind,
    /** 匹配到的实例总数（含已结束的残留标签页）。 */
    val matchedInstances: Int,
    /** 真正发起过停止请求的实例数。 */
    val requestedStops: Int,
    /** 等待超时后被强制 kill 的实例数。 */
    val forcedKills: Int,
    /** 超时等待后是否仍有实例没停下来。 */
    val timedOut: Boolean,
    val instances: List<RunInstanceState>,
    val warnings: List<String>,
)

/**
 * 一次启动过程中的状态节点。
 *
 * 单独给出来是因为"启动"可能跨多个步骤，只给一个最终结果，调用方无法判断卡在了哪一步、每步花了多久。
 *
 * @param elapsedMs 从发出启动请求到走到这个节点所经过的毫秒数
 */
data class RunTransitionStep(
    val phase: TransitionPhase,
    val detail: String,
    val elapsedMs: Long,
)

/** 状态流转的节点类型。 */
enum class TransitionPhase(val jsonValue: String) {
    /** 新进程已创建并注册。 */
    STARTED("STARTED"),

    /**
     * 启动请求已被平台接受，但**没有等进程起来**（server 语义）。
     *
     * 与 [STARTED] 的区别：这里只保证「触发成功」，部署同步 / 上传 / 拉起都还在后台跑。
     * 与 [START_SUBMITTED] 的区别：那个连 Run 会话都没拿到。
     */
    TRIGGERED("TRIGGERED"),

    /**
     * 启动请求已提交，但等窗口内**没有确认它起来**。
     *
     * 与 [STARTED] / [START_FAILED] 的区别是"**不知道**"：提交后立刻返回，
     * 进程可能还在 before-launch（构建 / 另一个配置）阶段，也可能刚起来。
     * 真实状态要用 `list_running_services` / `list_running_jobs` 查。
     */
    START_SUBMITTED("START_SUBMITTED"),

    /** 启动请求发出但没起来（IDE 拒绝 / 超时）。 */
    START_FAILED("START_FAILED"),
}

/** 找不到配置时的结果。`available` 只给名字，方便 agent 自己纠正下一次调用。 */
data class UnknownConfigurationReport(
    val requestedName: String,
    val availableNames: List<String>,
) {
    /**
     * 错误文案里带上候选名。
     *
     * agent 拿到"没找到"若不知道有哪些候选，就只能反复瞎猜配置名；给出候选能把重试收敛到一次。
     */
    val message: String
        get() = buildString {
            append("Run configuration \"")
            append(requestedName)
            append("\" not found in this project.")
            if (availableNames.isEmpty()) {
                append(" The project has no run configurations at all.")
            } else {
                append(" Available names: ")
                append(availableNames.joinToString(", "))
            }
        }
}

// ---------------------------------------------------------------------------
// 数据 → JSON
// ---------------------------------------------------------------------------

/**
 * 统一约定：
 *
 * - `put(key, null)` 在 kotlinx.serialization 里会写出 JSON `null`，而不是省略该键。
 *   这里**故意保留** null 键：agent 判断"有没有 pid"时要能区分"键不存在"和"值为 null"，
 *   前者通常意味着工具出错了。
 * - 数组一律输出 `[]` 而非省略，理由同上。
 */

internal fun RunInstanceState.toJson(): JsonObject = buildJsonObject {
    put("executionId", executionId)
    put("displayName", displayName)
    put("running", running)
    put("terminating", terminating)
    put("startNotified", startNotified)
    put("pid", pid)
    put("exitCode", exitCode)
}

/**
 * 列表工具用的**精简**形状。
 *
 * 列表是**索引**，不是详情：它只回答"谁在跑、几个实例、各自的 pid / 状态 / 日志在哪"。
 * 定义详情（options / envs / XML）、历史实例、日志内容都走 `inspect_run_configuration`。
 *
 * 相比完整形状，这里刻意去掉：
 *
 * - `isTemplate` / `running` —— 列表已经过滤到"有活实例"，这两个恒为 false / true
 * - `exitCode` —— 活着的进程没有退出码，恒为 null
 * - `displayName` —— Run 标签页的 UI 文本，多实例会带后缀，不能当标识
 * - 各种**派生计数** —— 数组长度就是计数，不重复给
 */
internal fun RunInstanceState.toListJson(): JsonObject = buildJsonObject {
    put("executionId", executionId)
    put("state", state)
    put("pid", pid)
    put("logFile", logFile)
}

/**
 * 列表里的一条 Before launch 步骤。
 *
 * `lastRun` 让「构建到底跑了没」在不查任何其他工具的情况下就能回答 ——
 * 父配置在跑，就说明它的前置步骤必然已经跑完了。
 */
data class RunningBeforeLaunchStep(
    /** 被挂配置名。 */
    val name: String,
    val enabled: Boolean,
    /** 最近一次运行（含 `exitCode` / `logFile`）；从没跑过时为 null。 */
    val lastRun: RunLogEntry?,
    /** 最近一次运行的日志尾部预览；读不到或没要求时为 null。 */
    val output: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("enabled", enabled)
        put("output", output)
        put("lastRun", runLogEntryJsonOrNull(lastRun))
    }
}

/**
 * 列表工具的一条：配置本身 + 它与 Before launch 的关系（两个方向）。
 *
 * 为什么列表要带这些：Before launch 跑的是**独立 Run 会话**，构建通常几秒就结束，
 * 之后 `list_running_services` / `list_running_jobs` 里只剩父配置。agent 只能看到「什么都没在跑」，
 * 很容易得出「构建没执行」的错误结论。这里把关系直接摆出来，不要求 agent 先去读别处。
 */
internal data class RunningConfiguration(
    val state: RunConfigurationState,
    /** 这条配置挂的 Before launch 步骤（父 → 子）。 */
    val beforeRunTasks: List<RunningBeforeLaunchStep>,
    /** 这条配置本身是谁的 Before launch 步骤（子 → 父）；不是别人的步骤时为空。 */
    val beforeLaunchOf: List<String>,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", state.name)
        put("type", state.typeId)
        putJsonArray("instances") {
            for (instance in state.instances) {
                add(instance.toListJson())
            }
        }
        putJsonArray("beforeRunTasks") {
            for (step in beforeRunTasks) {
                add(step.toJson())
            }
        }
        putJsonArray("beforeLaunchOf") {
            for (parent in beforeLaunchOf) {
                add(JsonPrimitive(parent))
            }
        }
    }

    /** 一句话讲清这条配置与 Before launch 的关系；没有关系时返回 null。 */
    fun describeBeforeLaunch(): String? {
        val parents = beforeLaunchOf.joinToString(", ")
        val own = beforeRunTasks.joinToString(", ") { step ->
            val last = step.lastRun
            val status = when {
                last == null -> "never ran"
                last.exitCode == null -> "exit unknown"
                else -> "exit ${last.exitCode}"
            }
            "${step.name} ($status)"
        }
        return when {
            beforeLaunchOf.isNotEmpty() -> "this is a before-launch step of $parents"
            beforeRunTasks.isNotEmpty() -> "before-launch: $own"
            else -> null
        }
    }
}

internal fun StopReport.toJson(): JsonObject = buildJsonObject {
    put("runConfig", runConfig)
    put("kind", kind.id)
    put("matchedInstances", matchedInstances)
    put("requestedStops", requestedStops)
    put("forcedKills", forcedKills)
    put("timedOut", timedOut)
    put("allTerminated", instances.none { it.running })
    putJsonArray("instances") {
        for (instance in instances) {
            add(instance.toJson())
        }
    }
    putJsonArray("warnings") {
        for (warning in warnings) {
            add(JsonPrimitive(warning))
        }
    }
}

internal fun RunTransitionStep.toJson(): JsonObject = buildJsonObject {
    put("phase", phase.jsonValue)
    put("detail", detail)
    put("elapsedMs", elapsedMs)
}

internal fun UnknownConfigurationReport.toJson(): JsonObject = buildJsonObject {
    put("runConfig", requestedName)
    putJsonArray("availableNames") {
        for (name in availableNames) {
            add(JsonPrimitive(name))
        }
    }
}

/**
 * 通用退避序列：250ms、500ms，之后每次 1000ms。
 *
 * 用途是等进程退出 / 启动这类轮询。固定 50ms 轮询在长等待窗口里会白跑几千次，
 * 退避既快过首轮也不浪费。
 */
internal fun retryBackoffMs(attempt: Int): Long = when (attempt) {
    0 -> 250L
    1 -> 500L
    else -> 1_000L
}
