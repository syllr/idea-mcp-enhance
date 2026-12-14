package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionManager
import com.intellij.execution.Executor
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configurations.RuntimeConfigurationException
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.progress.ProcessCanceledException
import kotlinx.coroutines.delay
import java.awt.Dialog
import java.awt.Window
import java.util.concurrent.TimeUnit

/**
 * 复刻平台自己的"这个配置现在能不能跑"判断（`RunManagerImpl.canRunConfiguration` → `checkSettings`）。
 *
 * 返回值非空 = **不能跑**，且平台会因此**弹模态对话框**（`RunDialog.editConfiguration`）。
 * 两种命中情况的处置**不同**，文案必须分开说清：
 * - `RuntimeConfigurationError`：配置本身有致命问题（例如脚本文件不存在）⇒ **这是用户的卡点**，
 *   必须让 AI 转告用户去 IDE 里改配置，工具自己重试多少次都没用
 * - `IndexNotReadyException`：IDE 还在建索引（dumb mode）⇒ **不需要用户做任何事**，等索引跑完再调即可
 *
 * 第三种 `RuntimeConfigurationException`（只是警告）平台自己也当"可以跑"，这里同样放过。
 *
 * 最后兜一层**裸 `ExecutionException`**：有些类型不按契约抛 `ConfigurationException` 的子类
 * （Remote Process 早先就是这样），漏掉它会让 `inspect` 整个失败、连 `canRun` 都拿不到。
 */
internal fun cannotRunReason(settings: RunnerAndConfigurationSettings, executor: Executor?): String? =
    try {
        settings.checkSettings(executor)
        null
    } catch (_: IndexNotReadyException) {
        "The IDE is still indexing this project, so starting \"${settings.name}\" would make it ask to edit the " +
            "configuration instead of running it. Nothing needs the user here — wait for indexing to finish and call again."
    } catch (error: RuntimeConfigurationError) {
        "This requires the user to act in the IDE: the IDE refuses to run \"${settings.name}\" " +
            "(${error.localizedMessage ?: "invalid settings"}), and starting it by hand would open the same " +
            "\"Edit Configuration\" dialog. Nothing was started. Tell the user to fix it in the IDE, then call this tool again."
    } catch (_: RuntimeConfigurationException) {
        // 平台自己也是"吞掉当通过"：警告不阻止启动
        null
    } catch (error: ExecutionException) {
        "This requires the user to act in the IDE: the IDE refuses to run \"${settings.name}\" " +
            "(${error.localizedMessage ?: "invalid settings"}). Nothing was started. Fix it in the IDE, then " +
            "call this tool again."
    }

/**
 * 平台侧"现在是不是有模态对话框在等用户"的**直接判断**。
 *
 * 为什么需要它：`checkSettings` 只能拦"平台因为**这个配置**而不能跑"那两种情况，
 * 拦不住"**别的**模态对话框正占着 EDT"（例如用户自己打开了设置、或者上一次调用留下的
 * `RunDialog.editConfiguration`）。那时我们的提交会被永远排不上队，工具就再也回不来。
 * 有了这个判断就能**立刻**返回"这需要用户去 IDE 处理"，而不是先干等到超时。
 *
 * 实现上**不能依赖焦点**：`DialogWrapper.findInstanceFromFocus()` 读的是
 * `KeyboardFocusManager.getFocusOwner()`，而 IDE 窗口没被聚焦时（agent 在跑、窗口在后台）
 * 那个值可能是 null —— 实测就是这样，判断落空、白等满 `startTimeoutMs`。
 * 所以这里直接扫本 JVM 的窗口列表（AWT 静态方法，任意线程可调），
 * 找**可见且带模态语义**的 `Dialog`：`isModal` 或 `modalityType != MODELESS`
 * （IDEA 有些对话框只设 `modalityType` 而不设 `isModal`）。
 *
 * 判断不出来（AWT 异常 / 无头环境）就当"没有"：后面的超时兜底会接住。
 */
internal fun modalDialogBlockingUser(): Boolean =
    try {
        Window.getWindows().any { window ->
            window is Dialog &&
                window.isVisible &&
                (window.isModal || window.modalityType != Dialog.ModalityType.MODELESS)
        }
    } catch (e: ProcessCanceledException) {
        throw e
    } catch (_: Exception) {
        false
    }

/**
 * 启动前的三道判断，按"越便宜、越能立刻下结论"排序，返回 `null` = 可以启动：
 *
 * 1. **现在是否有模态对话框在等用户**（`modalDialogBlockingUser`）—— 有就立刻返回"这需要用户去 IDE 处理"
 * 2. **这个配置现在能不能跑**（`cannotRunReason` = 平台自己的 `checkSettings`）—— 平台会为此弹编辑对话框
 * 3. **平台是否已经在启动它**（`isStarting`）—— 命中时 `executeConfigurationAsync` 会静默丢弃这次提交
 *
 * 调用点有两处，**缺一不可**：
 * - `startTarget` 在**停旧实例并构建执行环境之后、真正提交之前**先问一次
 * - `startRunAndAwait` 在**真正提交之前**再问一次：状态可能在两次检查之间变化
 *   （例如用户打开了对话框、或者别人抢先启动了这个配置）
 */
internal fun startBlockedByPlatformReason(
    project: Project,
    environment: ExecutionEnvironment,
    settings: RunnerAndConfigurationSettings,
): String? {
    if (modalDialogBlockingUser()) {
        return userMustActReason(settings.name)
    }
    cannotRunReason(settings, environment.executor)?.let { return it }
    if (ExecutionManager.getInstance(project).isStarting(environment)) {
        return "Another start of \"${settings.name}\" is already in progress, so the IDE would ignore this one. " +
            "Wait for it to settle and call again."
    }
    return null
}

/** 该配置是否有"**已提交但还没产出进程**"的启动（异步提交、或别的工具/人手刚发起）。 */
internal fun startInFlight(project: Project, settings: RunnerAndConfigurationSettings): Boolean {
    if (hasPendingRunContent(project, settings.name)) return true
    val environment = buildRunEnvironment(project, settings) ?: return false
    return ExecutionManager.getInstance(project).isStarting(environment)
}

/**
 * 等"在飞的启动"产出可停的进程。返回 `true` = 等到了（可以照常停），`false` = 超时（仍没进程）。
 *
 * 为什么需要它：启动在等待窗口内没等到进程创建时会按"结果未知"返回，此时 Run 内容可能还没建、
 * 进程还没挂上。这时 `stop` 直接报 "not running; nothing to stop" 是**假话**——进程随后就会起来，
 * 调用方却以为已经停掉了（实测过：stop 返回成功 3 秒后进程在跑）。等一小段再停才是正确语义。
 */
internal suspend fun awaitPendingStart(
    project: Project,
    settings: RunnerAndConfigurationSettings,
    timeoutMs: Long,
): Boolean {
    val deadline = deadlineNanos(timeoutMs)
    var attempt = 0
    while (System.nanoTime() < deadline) {
        if (activeDescriptorsFor(project, settings.name).isNotEmpty()) return true
        delay(retryBackoffMs(attempt++))
    }
    return activeDescriptorsFor(project, settings.name).isNotEmpty()
}

internal fun deadlineNanos(timeoutMs: Long): Long =
    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))

/**
 * `stop` 遇到"启动在飞"时，最多等多久让它挂上进程。
 *
 * 有界是必须的：等不到就如实说"启动仍在飞"，而不是把调用悬着。
 * 加上 `stop` 自己的固定等待预算（300 秒），最坏总时长仍在 300 秒量级。
 */
internal const val PENDING_START_ATTACH_TIMEOUT_MS = 2_000L
