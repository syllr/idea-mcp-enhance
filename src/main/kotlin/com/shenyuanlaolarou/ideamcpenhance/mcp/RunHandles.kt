package com.shenyuanlaolarou.ideamcpenhance.mcp

import java.util.UUID

/**
 * 长任务的「句柄」约定，与 `remote_shell` 的 runID 完全一致。
 *
 * 为什么不在工具里一直等到结束：一次 IDE 工具调用最多只能占用 MCP 请求那么久，
 * 而 job / docker 部署可能跑几分钟甚至更久。把等待切成「第一次等一小段 → 交出 runID →
 * 模型拿到就立刻再调」，既不会撞上请求上限，也不要求模型自己 sleep 或轮询。
 *
 * 退避是**服务端**的事：续查时插件自己等 500ms → 1s → 2s → 4s → 8s（上限 8s），模型只需要马上再调一次。
 */

/** 第一次等待的上限：超过就转成 runID。与 `remote_shell` 的 FIRST_WAIT_MS 对齐。 */
internal const val FIRST_WAIT_MS = 15_000L

/** 续查时的服务端退避：500ms → 1s → 2s → 4s → 8s，之后固定 8s。 */
internal val RUN_BACKOFF_MS = longArrayOf(500, 1_000, 2_000, 4_000, 8_000)

internal fun runBackoffMs(polls: Int): Long =
    RUN_BACKOFF_MS[polls.coerceIn(0, RUN_BACKOFF_MS.size - 1)]

/** 已结束的 run 保留多久：够一次迟到的续查取结果，又不至于无限堆积。 */
internal const val RUN_KEEP_MS = 5 * 60 * 1000L

/** 最多同时保留多少个 run（内存表）。 */
internal const val RUN_MAX = 16

/** 生成 runID；前缀区分 job（`j`）与 docker 部署（`d`），两套表互不干扰。 */
internal fun newRunId(prefix: Char): String =
    "$prefix-${System.currentTimeMillis().toString(36)}-${UUID.randomUUID().toString().take(6)}"

/** runID 对应的 run 已经不在了（从未存在 / 超过保留期 / 没被记录）。 */
internal fun unknownRunMessage(runID: String, what: String): String =
    "Unknown $what runID \"$runID\": it was never recorded, already finished more than " +
        "${RUN_KEEP_MS / 60_000} minutes ago, or the run was stopped. " +
        "Call the tool again without `runID` to start a new one."
