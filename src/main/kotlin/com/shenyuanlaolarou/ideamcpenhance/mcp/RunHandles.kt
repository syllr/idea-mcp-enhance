package com.shenyuanlaolarou.ideamcpenhance.mcp

import java.util.UUID

/**
 * 长任务的「句柄」约定，与 `remote_shell` 的 runID 完全一致。
 *
 * 为什么不在工具里一直等到结束：job / docker 部署可能跑几分钟甚至更久，
 * 把等待切成「等一个窗口 → 交出 runID → 模型拿到就立刻再调」，
 * 既不要求模型自己 sleep 或轮询，也不会让一次调用悬到天荒地老。
 *
 * 每个窗口都是 `RUN_WAIT_MS`，而且窗口内是**早醒**的（`deferred.await()` /
 * 轮询 `isProcessTerminated`）：命令跑完就立刻返回，不会傻等满窗口。
 * 所以续查**不做退避**——窗口大小不影响短任务的返回时间，阶梯式加长只会多几次调用。
 */

/**
 * 一次工具调用的等待窗口。首次调用和续查用同一个值。
 *
 * 300s 贴着上限取：客户端挂了 SSE 流时实测 300 秒的调用都能正常返回（见 AGENTS.md），
 * 而 `opencode-idea` 给单次 IDE 工具调用挂的硬上限是 600s，正好留出一倍余量。
 * 窗口是早醒的，拉大只影响「真的还在跑」那几轮，短任务不会变慢。
 */
internal const val RUN_WAIT_MS = 300_000L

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
