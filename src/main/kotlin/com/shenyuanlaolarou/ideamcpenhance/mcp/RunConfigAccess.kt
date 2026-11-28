package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.ExecutionManager
import com.intellij.execution.ExecutionException
import com.intellij.execution.KillableProcess
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configurations.RuntimeConfigurationException
import com.intellij.execution.Executor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.BaseProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.Dialog
import java.awt.Window
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 平台接线层：把 `RunManager` / `RunContentManager` / `ProcessHandler` 拍平成 [RunConfigurationState] 等纯数据，
 * 并执行实际的停止 / 重启动作。
 *
 * **这一层不使用任何 `com.intellij.execution.impl.*` 的内部类。** 内置 MCP Server 缺的"停止"能力，
 * 平台自己的 Stop 按钮是走 `ExecutionManagerImpl.stopProcess` 实现的；这里改为用等价的公开 API
 * 组合实现（`ProcessHandler.TERMINATION_REQUESTED` + `killProcess` / `detachProcess` / `destroyProcess`），
 * 避免把插件绑死在一个 `impl` 包上。语义与 `ExecutionManagerImpl.stopProcess` 逐条对齐，见 [stopHandler]。
 */

/**
 * 按**配置名**把项目当前所有 Run 内容分组。
 *
 * 归属靠 [stampedConfigurationName]（`ExecutionListener` 事件盖在 `ProcessHandler` 上的配置名），
 * 而**不能**用下面两条：
 *
 * - `RunContentDescriptor.getRunConfigurationName()` —— `@ApiStatus.Internal`（本仓库禁止内部 API）
 * - `displayName` —— UI 文本，多实例时会被加 "(2)" 之类后缀，比对必然失配；
 *   而"同一配置有几个实例"恰恰是本插件要回答的核心问题
 *
 * 见 `RunConfigurationStamping.kt` 的 KDoc（含为什么事件一定覆盖三条发起来源）。
 *
 * @return 配置名 → 该配置下的所有 Run 内容（含已结束、只剩标签页的）
 */
internal fun descriptorsByConfigurationName(project: Project): Map<String, List<RunContentDescriptor>> {
    val result = mutableMapOf<String, MutableList<RunContentDescriptor>>()
    for (descriptor in RunContentManager.getInstance(project).allDescriptors) {
        val name = descriptor.stampedConfigurationName() ?: continue
        result.getOrPut(name) { mutableListOf() } += descriptor
    }
    return result
}

/** 全部（非模板的）Run Configuration 名，按名称排序。用于"找不到配置"时给 agent 列候选。 */
internal fun availableConfigurationNames(project: Project): List<String> =
    RunManager.getInstance(project).allSettings
        .filterNot { it.isTemplate }
        .map { it.name }
        .sorted()

/** 按名字找配置：先精确匹配，再忽略大小写。 */
internal fun findSettingsByName(project: Project, runConfig: String): RunnerAndConfigurationSettings? {
    val all = RunManager.getInstance(project).allSettings
    all.firstOrNull { it.name == runConfig }?.let { return it }
    return all.firstOrNull { it.name.equals(runConfig, ignoreCase = true) }
}

/** 该配置配了几个 before-launch 步骤（构建 / 另一个 run configuration 等）。用于超时文案。 */
internal fun beforeLaunchStepCount(settings: RunnerAndConfigurationSettings): Int =
    settings.configuration.beforeRunTasks.size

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
 * - `rerunNow` 在**停旧实例之前**先问一次：否则用户会先被停掉在跑的应用，然后才被告知"需要你去 IDE 处理"，
 *   等于白白让服务下线一次
 * - `startRunAndAwait` 在**真正提交之前**再问一次：状态可能在"停止 + 构建执行环境"期间变化
 *   （例如停止过程中用户打开了对话框、或者别人抢先启动了这个配置）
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
 * 为什么需要它：`rerun` 在等待窗口内没等到进程创建时会按"结果未知"返回，此时 Run 内容可能还没建、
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

/**
 * 解析"新配置落到哪个文件"。
 *
 * 约定与现状一致：**配置叫什么，文件就叫什么**（`.run/node-server.run.xml` ↔ 配置 `node-server`），
 * 固定落 `<project>/.run/<配置名>.run.xml`。落点不做成入参：配置一定是项目级的、一定在 `.run/` 里，
 * 由配置名唯一决定，没有第二种选择暴露给调用方。
 */
internal fun runConfigurationFilePath(project: Project, name: String): String? =
    project.basePath?.let { FileUtil.toSystemIndependentName(Path.of(it, ".run", "$name.run.xml").toString()) }

/** Shell Script 配置类型的 id（`ShConfigurationType`，显示名 "Shell Script"）。定义态工具用它做 Shell 专属的默认值归一化。 */
internal const val SHELL_CONFIGURATION_TYPE_ID = "ShConfigurationType"

/** 写完 `.run.xml` 后等 IDE 文件监听注册它的上限。 */
internal const val CONFIG_REGISTER_TIMEOUT_MS = 3_000L

/** 上面的轮询间隔。 */

/**
 * 等 IDE 的文件监听把刚写的 `.run.xml` 注册成可用配置（`RunManager.findConfigurationByName` 能查到）。
 *
 * 返回 null = 超时还没注册：文件已经在磁盘上，IDE 会随后加载；调用方 MUST 如实报告
 * （"文件已写、尚未加载"），MUST NOT 谎报"创建失败"（文件在）或"能跑"（还没问过 checkSettings）。
 */
internal suspend fun awaitConfigurationRegistered(
    project: Project,
    name: String,
    timeoutMs: Long = CONFIG_REGISTER_TIMEOUT_MS,
): RunnerAndConfigurationSettings? {
    val deadline = deadlineNanos(timeoutMs)
    var attempt = 0
    do {
        RunManager.getInstance(project).findConfigurationByName(name)?.let { return it }
        delay(retryBackoffMs(attempt++))
    } while (System.nanoTime() < deadline)
    return RunManager.getInstance(project).findConfigurationByName(name)
}

/**
 * 等一个配置从 RunManager 里消失（删除 / 改名之后）。
 *
 * 返回 true = 已经不在列表里。超时返回 false —— 调用方 MUST 如实报告，不能谎报删干净了。
 */
internal suspend fun awaitConfigurationGone(
    project: Project,
    name: String,
    timeoutMs: Long = CONFIG_REGISTER_TIMEOUT_MS,
): Boolean {
    val deadline = deadlineNanos(timeoutMs)
    var attempt = 0
    do {
        if (RunManager.getInstance(project).findConfigurationByName(name) == null) return true
        delay(retryBackoffMs(attempt++))
    } while (System.nanoTime() < deadline)
    return RunManager.getInstance(project).findConfigurationByName(name) == null
}

/**
 * 检查脚本文件是否存在（相对路径按项目根解）。
 *
 * 只是给调用方一个**即时**的提示；真正"能不能跑"仍以注册后的 `checkSettings` 为准。
 */
internal fun scriptFileExists(project: Project, scriptPath: String): Boolean = runCatching {
    val path = Path.of(scriptPath.trim())
    val resolved = if (path.isAbsolute) path else project.basePath?.let { Path.of(it, scriptPath) } ?: return false
    Files.isRegularFile(resolved)
}.getOrDefault(false)

/** 该配置名下**仍在跑**（或正在终止）的 Run 内容。 */
internal fun activeDescriptorsFor(project: Project, runConfig: String): List<RunContentDescriptor> =
    descriptorsByConfigurationName(project)[runConfig]
        .orEmpty()
        .filter { it.processHandler?.isProcessTerminated == false }

/** 按 execution id 找回同一次 Run 内容（job 的 runID 续查靠它）。 */
internal fun descriptorByExecutionId(project: Project, executionId: Long): RunContentDescriptor? =
    RunContentManager.getInstance(project).allDescriptors.firstOrNull { it.executionId == executionId }

/**
 * 该配置名下是否有**已经创建、但进程还没挂上的 Run 内容**。
 *
 * 这是中间态判定的一个盲点：`snapshotOf` 会丢掉 `processHandler == null` 的 Run 内容
 * （见 [toInstanceState] 的注释），于是一个"刚被点起来的 run"在快照里什么都不像——
 * 而人手从按下 Run 到进程真正建好之间的那一档，恰好落在这里。
 */
internal fun hasPendingRunContent(project: Project, runConfig: String): Boolean =
    descriptorsByConfigurationName(project)[runConfig].orEmpty().any { it.processHandler == null }

/** Docker Compose / Dockerfile / Docker Image 部署配置的类型 id（与 `.run` XML 的 `type` 一致）。 */
internal const val DEPLOYMENT_CONFIGURATION_TYPE_ID = "docker-deploy"

/** 配置 + 其实例状态 → 纯数据快照。 */
internal fun snapshotOf(project: Project, settings: RunnerAndConfigurationSettings): RunConfigurationState {
    val descriptors = descriptorsByConfigurationName(project)[settings.name].orEmpty()
    return RunConfigurationState(
        name = settings.name,
        typeId = settings.type.id,
        isTemplate = settings.isTemplate,
        uniqueId = settings.uniqueID,
        instances = descriptors.mapNotNull { it.toInstanceState() },
    )
}

/** 列出项目里所有 Run Configuration 及其实例状态（含模板——模板永远不在跑，由调用方按 `running` 过滤掉）。 */
internal fun allConfigurationStates(project: Project): List<RunConfigurationState> =
    RunManager.getInstance(project).allSettings.map { snapshotOf(project, it) }

/**
 * 反向索引：**被挂配置名 → 把它挂成 Before launch 的父配置名**。
 *
 * Before launch 跑的是独立的 Run 会话，会话上只有它自己的名字。没有这张表，
 * `list_running_services` / `list_running_jobs` 只能给出一串互不相干的配置名，agent 无从知道
 * `aidata-build@mbp` 正在为 `aidata@mbp` 构建。
 *
 * 只读 `.run.xml` 的定义（不经平台 API）：`RunnerAndConfigurationSettings` 不暴露
 * "谁引用了我"，而遍历 `RunConfigurationBeforeRunProvider` 的内部类是本仓库禁止的。
 */
internal fun beforeLaunchParents(project: Project): Map<String, List<String>> {
    val result = mutableMapOf<String, MutableList<String>>()
    for (settings in RunManager.getInstance(project).allSettings) {
        if (settings.isTemplate) continue
        for (task in readRunConfigurationDefinition(project, settings)?.beforeRunTasks.orEmpty()) {
            val child = task.runConfig?.takeIf { it.isNotBlank() } ?: continue
            result.getOrPut(child) { mutableListOf() } += settings.name
        }
    }
    return result
}

/**
 * 一条配置挂的 Before launch 步骤，每步带上它**最近一次**运行。
 *
 * 父配置在跑就说明前置步骤必然已经跑完，所以这里给最近一条就够了；
 * 要给完整历史的是 `inspect_run_configuration`。
 */
internal fun beforeRunStepsWithLastRun(
    project: Project,
    runConfig: String,
    /** true = 顺带把最近一次运行的日志尾部读出来（`rerun` 要这个，`list` 不要）。 */
    includeLogOutput: Boolean = false,
): List<RunningBeforeLaunchStep> {
    val settings = findSettingsByName(project, runConfig) ?: return emptyList()
    val tasks = readRunConfigurationDefinition(project, settings)?.beforeRunTasks.orEmpty()
    return tasks.mapNotNull { task ->
        val name = task.runConfig?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val lastRun = listRunLogs(project, name).firstOrNull()
        RunningBeforeLaunchStep(
            name = name,
            enabled = task.enabled,
            lastRun = lastRun,
            output = if (includeLogOutput) lastRun?.logFile?.let(::readRunLogTail) else null,
        )
    }
}

/**
 * `RunContentDescriptor` → [RunInstanceState]。
 *
 * `processHandler` 为 null 时返回 null：没有 handler 就没有"进程"可言，
 * 硬造一条 `running = true` 的记录只会误导 agent。
 */
internal fun RunContentDescriptor.toInstanceState(): RunInstanceState? {
    val handler = processHandler ?: return null
    return RunInstanceState(
        executionId = executionId,
        displayName = displayName,
        running = !handler.isProcessTerminated,
        terminating = handler.isProcessTerminating,
        startNotified = handler.isStartNotified,
        pid = processPidOrNull(handler),
        exitCode = handler.exitCode,
        // 日志路径是盖在同一个 handler 上的（见 RunLogAccess），所以活着的实例都能对上它自己的日志。
        logFile = handler.runLogStamp()?.logFile,
        startedAtMillis = handler.runLogStamp()?.startedAtMillis,
    )
}

/**
 * 拿操作系统进程号。
 *
 * **刻意不用 `ProcessHandler.getNativePid()`**：它带 `@ApiStatus.Experimental`（262 的
 * `ProcessHandler` 与 `BaseProcessHandler` 上都标着），Plugin Verifier 会把它算成
 * "usage of experimental API"——这种标记随时可能在下一个大版本里换签名。
 *
 * 这里做的事和平台自己的实现**完全一致**：`BaseProcessHandler.getNativePid()` 的字节码就是
 * "反射调 `Process.pid()` → `CompletableFuture.completedFuture(pid)`，失败返回 null"。
 * 我们跑在 JDK 21 上，`Process.pid()` 可以直接调、不必反射（平台那段反射只是为了兼容 Java 8）。
 *
 * 拿不到就返回 null（handler 不是 `BaseProcessHandler`、或该 `Process` 实现不支持 `pid()`）：
 * pid 只是辅助信息，不影响工具正确性，也不值得为它阻塞或抛错。
 *
 * 包内可见：日志侧（[RunLogAccess] 写 sidecar）也要用它。
 */
internal fun processPidOrNull(handler: ProcessHandler): Long? =
    (handler as? BaseProcessHandler<*>)?.process?.let { process -> runCatching { process.pid() }.getOrNull() }

/**
 * 请求停止一个进程，等价于 `ExecutionManagerImpl.stopProcess`，但只用公开 API。
 *
 * 逐条对齐平台实现：
 * 1. 打上 `TERMINATION_REQUESTED`，让平台知道"用户主动停的"（影响后续是否弹确认等行为）；
 * 2. 已经在终止中且可 kill → 直接 kill（否则会出现"点了停但进程赖着不走"）；
 * 3. 否则按 `detachIsDefault()` 决定走 detach 还是 destroy。
 *
 * 平台实现在 `Dispatchers.Default` 上做第 2/3 步；这里同步执行——`killProcess` / `destroyProcess`
 * 本身都只是非阻塞的信号投递，同步调用不会卡住调用线程。
 */
internal fun stopHandler(handler: ProcessHandler) {
    handler.putUserData(ProcessHandler.TERMINATION_REQUESTED, true)

    if (handler is KillableProcess && handler.isProcessTerminating) {
        handler.killProcess()
        return
    }
    if (handler.isProcessTerminated) return

    if (handler.detachIsDefault()) {
        handler.detachProcess()
    } else {
        handler.destroyProcess()
    }
}

/**
 * 停止一批实例，并在超时前等待它们退出。
 *
 * @param force 超时后是否强杀
 * @return 三元组：实际发起停止的实例数 / 被强杀的实例数 / 等待结束时各实例的最新状态
 */
internal suspend fun stopDescriptors(
    descriptors: List<RunContentDescriptor>,
    waitTimeoutMs: Int,
    force: Boolean,
): StopOutcome {
    val handlers = descriptors.mapNotNull { it.processHandler }
    val requested = handlers.count { !it.isProcessTerminated }
    handlers.forEach(::stopHandler)

    // 轮询而不是 `waitFor`：后者会把线程占满整个等待窗口（现在固定 300 秒），
    // 轮询用统一的退避序列，既省次数也能响应取消。
    val deadline = deadlineNanos(waitTimeoutMs.toLong().coerceAtLeast(1L))
    var attempt = 0
    while (handlers.any { !it.isProcessTerminated } && System.nanoTime() < deadline) {
        delay(retryBackoffMs(attempt++))
    }

    val stuck = handlers.filter { !it.isProcessTerminated }
    val forced = if (force && stuck.isNotEmpty()) {
        var killed = 0
        for (handler in stuck) {
            if (handler is KillableProcess && handler.canKillProcess()) {
                handler.killProcess()
                killed++
            }
        }
        // killProcess 只是投递信号，真正退出还要一会儿 —— 同样退避等，别空转
        if (killed > 0) {
            val killDeadline = deadlineNanos(FORCE_KILL_WAIT_MS)
            var killAttempt = 0
            while (stuck.any { !it.isProcessTerminated } && System.nanoTime() < killDeadline) {
                delay(retryBackoffMs(killAttempt++))
            }
        }
        killed
    } else {
        0
    }

    return StopOutcome(
        requestedStops = requested,
        forcedKills = forced,
        instances = descriptors.mapNotNull { it.toInstanceState() },
    )
}

/** [stopDescriptors] 的返回值。 */
internal data class StopOutcome(
    val requestedStops: Int,
    val forcedKills: Int,
    val instances: List<RunInstanceState>,
) {
    /** 等待窗口结束后仍在跑的实例数。 */
    val stillRunning: Int get() = instances.count { it.running }
}

/** 强杀之后的收尾等待。 */
private const val FORCE_KILL_WAIT_MS = 1_000L

/**
 * 构造一次"Run/Restart"执行环境。
 *
 * 走 `ExecutionEnvironmentBuilder.activeTarget()`，与 IDE 界面上按 Run 时选中的 target 保持一致，
 * 而不是硬编码 `ExecutionTargetManager` 的某个具体实现。
 *
 * 返回 null 表示"IDE 找不到能启动这个配置类型的 runner"，调用方据此报 NO_OP 而不是硬启。
 */
internal fun buildRunEnvironment(project: Project, settings: RunnerAndConfigurationSettings): ExecutionEnvironment? =
    ExecutionEnvironmentBuilder
        .createOrNull(DefaultRunExecutor.getRunExecutorInstance(), settings)
        ?.activeTarget()
        ?.build()

/**
 * 发起一次启动，并**等到进程真的起来**为止。
 *
 * 与内置 MCP Server 的 `execute_run_configuration` 对齐：它的文档写的是
 * "When `waitForExit=false`, waits only for the process to start, then returns immediately"。
 * 之前这里直接调 `ExecutionManager.restartRunProfile(environment)`（fire-and-forget）后立刻快照，
 * 必然读到"0 个在跑"，调用方会误以为启动失败——这是必须避免的。
 *
 * 实现上照搬内置 MCP 的做法（`com.intellij.mcpserver.util.Execution_utilKt`）：
 * 用一个 [ProgramRunner.Callback] 接住 `processStarted` / `processNotStarted`，
 * 在 `processStarted` 里给 `ProcessHandler` 挂输出监听并 `startNotify()`，
 * 然后把 stdout/stderr 同时留在内存（内联预览）和落到日志文件（[StartOutcome.fullOutputPath]）。
 *
 * 注意 `ProgramRunnerUtil` 位于 `intellij.platform.execution.impl.jar`，但它的包是
 * `com.intellij.execution`（公开 API），不是被本项目禁止的 `com.intellij.execution.impl.*` 包。
 *
 * @param settings 目标配置。既用来取名字（日志文件名 / sessionId），也用来在启动后取"收敛快照"
 * @param startTimeoutMs 从"发出启动请求"到"等到进程被创建"的上限。超时不是失败：返回
 *   [StartOutcome.submittedOnly]（`started = null`，结果未知），由调用方轮询 `list_running_services` / `list_running_jobs`
 * @param outputGraceMs 进程起来后再采集这么久的输出才返回。server 类配置永不退出，只能给它一个固定窗口；
 *   这段时间就是"启动日志"（`output` 内联预览）能拿到多少的代价。日志文件 [StartOutcome.fullOutputPath]
 *   不受这个窗口限制，会在进程整个生命周期里持续增长
 * @param exitTimeoutMs job 语义下等进程退出的预算；null = server 语义，不等退出
 * @param awaitUp server 语义下是否等进程真的起来。false = **只确认触发**（平台已接受启动请求），
 *   同步 / 上传 / 拉起都还在后台跑，调用方自己退避查询。job 必须为 true。
 */
internal suspend fun startRunAndAwait(
    project: Project,
    environment: ExecutionEnvironment,
    settings: RunnerAndConfigurationSettings,
    startTimeoutMs: Int,
    outputGraceMs: Long = DEFAULT_OUTPUT_GRACE_MS,
    exitTimeoutMs: Long? = null,
    awaitUp: Boolean = true,
): StartOutcome {
    val sessionName = settings.name
    val startedAtNanos = System.nanoTime()

    // 输出采集分两种：
    // - **全局采集器**已经在写（`processStarting` 时就挂上了，见 RunLogAccess）→ 复用那份文件，只留内存预览
    // - 没采到（比如平台没给我们 handler）→ 这里自己建一份，行为与以前一致
    // 变量在回调里被赋值；`settled.await()` 提供了 happens-before 关系，读到的一定是回调里写的那份。
    var outputPath: Path? = null
    var collector = RunOutputCollector(null)

    // 部署型配置（DeployToServer：docker-compose / dockerfile / docker-image）是异步部署：
    // `DeployToServerState.execute` 发起 `ServerConnection.deploy(...)` 后直接返回 null，
    // 平台随地把 null 交给回调。descriptor 因此**必须可空**，否则这里会抛
    // "Parameter specified as non-null is null ... processStarted"，
    // 把一个已经触发成功的部署误报成启动失败。
    val settled = CompletableDeferred<Result<RunContentDescriptor?>>()
    val callback = object : ProgramRunner.Callback {
        override fun processStarted(descriptor: RunContentDescriptor?) {
            // 官方也是在这里挂监听 + startNotify：descriptor 到手时进程可能已创建但输出还没被订阅
            descriptor?.processHandler?.let { handler ->
                // **必须先接采集、再 startNotify**：我们自己的这个回调一旦先 startNotify，
                // 平台的 `processStarting` 就会因为 `isStartNotified == true` 被整个跳过
                // （ExecutionManagerImpl 里 offset 270 的分支），日志就只能落到 `processStarted` 之后 ——
                // 那时短命令已经跑完、长命令也丢了启动横幅。实测踩到过：collector 拿到了输出，
                // 全局日志文件却是 0 字节。
                if (handler.runLogStamp() == null) {
                    startRunLogCapture(project, settings.name, settings.type.id, handler)?.let { stampRunLog(handler, it) }
                }
                val stamp = handler.runLogStamp()
                if (stamp != null) {
                    outputPath = Path.of(stamp.logFile)
                    collector = RunOutputCollector(null)
                } else {
                    val path = createRunOutputFile(sessionName)
                    outputPath = path
                    collector = RunOutputCollector(path)
                }
                handler.addProcessListener(collector.listener)
                handler.startNotify()
            }
            settled.complete(Result.success(descriptor))
        }

        override fun processNotStarted(error: Throwable?) {
            settled.complete(Result.failure(error ?: IllegalStateException("The run was not started.")))
        }
    }

    // 三道判断（模态对话框 / 这个配置能不能跑 / 平台是否已经在启动它）——见 [startBlockedByPlatformReason]。
    // 这里 MUST 再问一次：调用方（`rerunNow`）在停旧实例之前已经问过一次，但状态可能在
    // "停止 + 构建执行环境"期间变化（停止过程中用户打开了对话框、或者别人抢先启动了这个配置）。
    startBlockedByPlatformReason(project, environment, settings)?.let { reason ->
        return failedStart(
            project = project,
            settings = settings,
            outputPath = outputPath,
            startedAtNanos = startedAtNanos,
            reason = reason,
        )
    }

    // 预算**不新增**：提交（EDT 那一步）+ 等进程创建 共用调用方的 startTimeoutMs。
    // 提交正常只要几毫秒；它会被卡住通常是因为**平台在等用户交互**（模态对话框，例如
    // `RunDialog.editConfiguration`），也可能是索引竞态。完全不留上限的话工具就永远返回不了任何东西，
    // AI 拿到空 404、也就没法把"请用户去 IDE 处理"转告出去——而那正是这类卡点唯一的出路。
    val budgetMs = startTimeoutMs.toLong().coerceAtLeast(1L)

    var submitted = false
    val settledResult = withTimeoutOrNull(budgetMs) {
        withContext(Dispatchers.EDT) {
            ProgramRunnerUtil.executeConfigurationAsync(environment, false, true, callback)
        }
        submitted = true
        settled.await()
    } ?: run {
        // 卡在"提交"这一步 ⇒ 平台多半在等用户（模态对话框），必须明确报出去；
        // 已经提交、只是进程还没起来 ⇒ 大概率 before-launch 还在跑，结果未知 —— 交给调用方轮询。
        if (!submitted) {
            return failedStart(
                project = project,
                settings = settings,
                outputPath = outputPath,
                startedAtNanos = startedAtNanos,
                reason = userMustActReason(settings.name),
            )
        }
        return StartOutcome(
            executionId = null,
            pid = null,
            sessionId = null,
            output = "",
            fullOutputPath = outputPath?.toString(),
            startElapsedMs = elapsedMsSince(startedAtNanos),
            failure = null,
            state = snapshotOf(project, settings),
            submittedOnly = true,
        )
    }

    val descriptor = settledResult.getOrElse { error ->
        return failedStart(
            project,
            settings,
            outputPath,
            startedAtNanos,
            error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName,
        )
    }

    if (descriptor == null) {
        // 部署型配置的正常形态：平台接受了启动请求，但仍然没有 Run 内容。
        // 此时没有 ProcessHandler，也就没有 executionId / pid / 日志文件 / 退出码，
        // 任何"等进程起来"的动作都只会空等。按「已触发、后台执行」返回。
        return StartOutcome(
            executionId = null,
            pid = null,
            sessionId = null,
            output = "",
            fullOutputPath = outputPath?.toString(),
            startElapsedMs = elapsedMsSince(startedAtNanos),
            failure = null,
            state = snapshotOf(project, settings),
            triggeredOnly = true,
            runContent = false,
        )
    }

    val handler = descriptor.processHandler
    var state = snapshotOf(project, settings)
    var upElapsedMs = elapsedMsSince(startedAtNanos)
    var exited: Boolean? = null
    var exitCode: Int? = null
    if (handler != null && !awaitUp) {
        // 只确认「触发」：平台已经接受启动请求并建了 Run 会话，但
        // 这里只拍一张快照，不轮询、不等输出窗口 —— 调用方自己退避查。
        state = snapshotOf(project, settings)
    } else if (handler != null) {
        // 1) 等进程真的被创建出来（pid 可读）或提前退出
        awaitProcessUp(handler, startTimeoutMs)
        // 记下"进程真的起来"的时刻：后面采集日志的固定窗口不该算进这个时间，
        // 否则摘要会写成"启动用了 2 秒"，其实是等日志等了 2 秒
        upElapsedMs = elapsedMsSince(startedAtNanos)
        // 2) 再采一整个窗口的输出。这里**不**在"拿到第一段输出"时就返回：
        //    第一段往往只是 IDE 回显的启动命令行，真正的启动横幅（"listening on ..."）还在后面
        awaitOutputWindow(handler, outputGraceMs)
        // 3) job 语义：等到进程真的退出，把退出码带回去。server 语义（exitTimeoutMs == null）跳过。
        if (exitTimeoutMs != null) {
            exited = awaitProcessExit(handler, exitTimeoutMs)
            if (exited) exitCode = handler.exitCode
        }
        // 4) 最后等一个"新实例确实在跑"的快照。这一步不能省，也不能用"executionId 出现"代替——
        //    IDEA 会复用 tab 的 RunContentDescriptor，executionId 先出现时它带的 ProcessHandler
        //    可能还是上一次那个（实测读到过 running=false + 上一次的 pid，而端口已被新进程占着）
        //    已经退出的 job 等不到 running=true，直接跳过，省掉整个等待窗口。
        state = if (exited == true) {
            snapshotOf(project, settings)
        } else {
            awaitLiveState(project, settings, descriptor.executionId, LIVE_STATE_TIMEOUT_MS)
        }
    }

    val live = state.instances.firstOrNull { it.executionId == descriptor.executionId }
    return StartOutcome(
        executionId = descriptor.executionId,
        pid = live?.pid ?: handler?.let(::processPidOrNull),
        sessionId = buildSessionId(project, sessionName, descriptor),
        output = collector.preview(),
        fullOutputPath = outputPath?.toString(),
        startElapsedMs = upElapsedMs,
        failure = null,
        state = state,
        exitCode = exitCode,
        exited = exited,
        triggeredOnly = !awaitUp,
    )
}

/**
 * [startRunAndAwait] 的返回值。`failure` 非空即表示"这次没起来"。
 *
 * @param startElapsedMs 从发出启动请求到**进程真的被创建**的毫秒数。
 *   注意这里刻意**不含**后续采集启动日志的固定窗口——否则摘要会写成
 *   "启动用了 2 秒"，而实际是等日志等了 2 秒
 * @param state 启动收敛之后该配置的真实状态。调用方应直接用它，不要再自己拍一次快照（会读到中间态）
 * @param submittedOnly `true` = 启动请求已提交，但在等待窗口内没等到进程创建（大概率是 before-launch
 *   还在跑）。此时 [executionId] / [pid] / [sessionId] 全为 null，[state] 只是超时那一刻的快照
 */
internal data class StartOutcome(
    val executionId: Long?,
    val pid: Long?,
    val sessionId: String?,
    val output: String,
    val fullOutputPath: String?,
    val startElapsedMs: Long,
    val failure: String?,
    val state: RunConfigurationState,
    val submittedOnly: Boolean = false,
    /** job 语义下等到进程退出后的退出码；server 语义或没等到时为 null。 */
    val exitCode: Int? = null,
    /** job 语义下进程是否真的退出了。false = 等满了预算还在跑（结果未知）。 */
    val exited: Boolean? = null,
    /**
     * `true` = 只确认了**触发**（平台已接受启动请求），没有等进程真的起来。
     *
     * 与 [submittedOnly] 的区别：那个连回调都没等到；这个拿到了 Run 会话，
     * 只是后面的同步 / 上传 / 拉起还在后台跑。
     */
    val triggeredOnly: Boolean = false,
    /**
     * 这次启动是否产出了 Run 内容（Run 标签页 / ProcessHandler）。
     *
     * `false` = 部署型配置（`DeployToServer`：docker-compose / dockerfile / docker-image）。
     * 平台接受了启动请求，但 `DeployToServerState.execute` 异步发起部署后返回 null，
     * 没有 Run 会话、没有进程、没有退出码，也没有本地日志文件。
     */
    val runContent: Boolean = true,
) {
    /** 新进程是否真的起来了（[triggeredOnly] 时永远为 false —— "不知道"由调用方表达）。 */
    val started: Boolean get() = failure == null && executionId != null && !triggeredOnly

    /**
     * 启动请求是否已被平台接受。
     *
     * 部署型配置没有 executionId，但回调已被调用，说明平台确实接受了这次启动，
     * 因此也算 triggered —— 否则第一次调用会被误报成失败。
     */
    val triggered: Boolean get() = failure == null && (executionId != null || !runContent)

    /** 启动了但**没等**：结果未知（与 [started] = false 是两回事）。 */
    val awaited: Boolean get() = !submittedOnly
}

/**
 * 与官方 `buildSessionId` 同语义的会话标识。
 *
 * 同名只有一个活实例时直接用配置名；有重复活实例时用 `名字#executionId` 消歧，
 * 这样 agent 在"同名多开"的场景下也有个稳定句柄可用。
 */
internal fun buildSessionId(project: Project, sessionName: String, descriptor: RunContentDescriptor): String {
    val liveCount = descriptorsByConfigurationName(project)[sessionName]
        .orEmpty()
        .count { it.processHandler?.isProcessTerminated == false }
    return if (liveCount <= 1) sessionName else "$sessionName#${descriptor.executionId}"
}

private fun failedStart(
    project: Project,
    settings: RunnerAndConfigurationSettings,
    outputPath: Path?,
    startedAtNanos: Long,
    reason: String,
): StartOutcome =
    StartOutcome(
        executionId = null,
        pid = null,
        sessionId = null,
        output = "",
        fullOutputPath = outputPath?.toString(),
        startElapsedMs = elapsedMsSince(startedAtNanos),
        failure = reason,
        state = snapshotOf(project, settings),
    )

private fun elapsedMsSince(fromNanos: Long): Long = (System.nanoTime() - fromNanos) / 1_000_000

private fun deadlineNanos(timeoutMs: Long): Long =
    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))

/** 等进程被真正创建（pid 可读）或提前终止。 */
private suspend fun awaitProcessUp(handler: ProcessHandler, timeoutMs: Int) {
    val deadline = deadlineNanos(timeoutMs.toLong())
    var attempt = 0
    while (System.nanoTime() < deadline) {
        if (handler.isProcessTerminated || processPidOrNull(handler) != null) {
            return
        }
        delay(retryBackoffMs(attempt++))
    }
}

/**
 * 采集输出直到窗口结束（或进程提前退出）。
 *
 * 刻意不做"拿到第一段输出就返回"的优化：第一段输出往往是 runner 回显的启动命令行，
 * 真正有信息量的启动横幅要晚一点；提前返回会让 `output` 看起来"没抓到日志"。
 */
private suspend fun awaitOutputWindow(handler: ProcessHandler, graceMs: Long) {
    if (graceMs <= 0) return
    val deadline = deadlineNanos(graceMs)
    var attempt = 0
    while (System.nanoTime() < deadline) {
        if (handler.isProcessTerminated) return
        delay(retryBackoffMs(attempt++))
    }
}

/**
 * 等一个"新实例确实在跑"的快照。
 *
 * **不能**用"`executionId` 出现在列表里"来代替这个判断。IDEA 会复用同一 tab 的
 * `RunContentDescriptor`：新实例的 `executionId` 可能先出现，而那时它携带的 `ProcessHandler`
 * 还是上一次那个。实测撞到过——rerun 返回时 `instances` 是 `executionId=4` 配上一次的 pid、
 * `running=false`，可端口其实已经被新进程占着；3 秒后再查才变成正确的 `(4, <新 pid>, true)`。
 *
 * 所以这里等到 **executionId 命中且 `running=true`** 才收工；超时则返回最后一次快照（宁可给
 * 一个可能偏旧的快照，也不要为了等它把工具调用拖死）。
 */
private suspend fun awaitLiveState(
    project: Project,
    settings: RunnerAndConfigurationSettings,
    executionId: Long,
    timeoutMs: Long,
): RunConfigurationState {
    val deadline = deadlineNanos(timeoutMs)
    var state = snapshotOf(project, settings)
    var attempt = 0
    while (System.nanoTime() < deadline) {
        if (state.instances.any { it.executionId == executionId && it.running }) return state
        delay(retryBackoffMs(attempt++))
        state = snapshotOf(project, settings)
    }
    return state
}

/**
 * 收集一次 Run 的 stdout/stderr。
 *
 * 内存里留一份用于内联预览（封顶 [OUTPUT_PREVIEW_LIMIT]，与官方一致），
 * 同时**逐段追加**到日志文件——这样进程还在跑的时候，调用方就能去读完整日志，
 * 语义与官方的 `fullOutputPath` 相同（文件会持续增长，IDE 关闭前一直可用）。
 *
 * 逐段 `APPEND` 写文件很简单但每次都有一次 open/write，对一个长跑服务的日志会略重；
 * 换来的是不需要在任何地方持有并关闭文件句柄（工具返回后进程可能还活着，句柄会泄漏）。
 */
internal class RunOutputCollector(private val outputPath: Path?) {

    private val buffer = StringBuilder()
    private val lock = Any()

    /**
     * 挂到 `ProcessHandler` 上的监听器；只关心文本输出。
     *
     * 直接实现 `ProcessListener` 而不是继承 `ProcessAdapter`：后者在 2026.2 已废弃，
     * 而 `ProcessListener` 的方法现在全都有默认实现，只覆写需要的一个即可。
     */
    val listener: ProcessListener = object : ProcessListener {
        override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
            append(event.text)
        }
    }

    private fun append(chunk: String) {
        if (chunk.isEmpty()) return
        synchronized(lock) {
            if (buffer.length < OUTPUT_BUFFER_LIMIT) buffer.append(chunk)
        }
        val path = outputPath ?: return
        runCatching {
            Files.writeString(path, chunk, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }
    }

    /** 内联预览：超出上限时截断并补 `<truncated>`，与官方 `execute_run_configuration` 的 output 一致。 */
    fun preview(): String {
        val text = synchronized(lock) { buffer.toString() }
        return if (text.length <= OUTPUT_PREVIEW_LIMIT) text else text.take(OUTPUT_PREVIEW_LIMIT) + "<truncated>"
    }
}

/**
 * 造一个 Run 输出日志文件，放在 IDE 的 system/tmp 下（与官方 `outputPath` 同目录）。
 *
 * 前缀故意用 `ij_rerun__` 而不是官方的 `ij_run__`：两者的内容与生命周期语义一样，
 * 但放在同一个目录里时能一眼看出哪个是本插件的 rerun 产生的。
 *
 * 任何一步失败都返回 null——拿不到日志文件不该让启动本身失败。
 */
private fun createRunOutputFile(sessionName: String): Path? = runCatching {
    val directory = Path.of(PathManager.getTempPath())
    Files.createDirectories(directory)
    val safeName = sessionName.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")
    Files.createFile(directory.resolve("$RUN_OUTPUT_FILE_PREFIX${safeName}_${UUID.randomUUID()}.log"))
}.getOrNull()

/**
 * 读一份**历史运行日志**的尾部预览。
 *
 * 为什么取尾部而不是头部：一次构建的结论（报错、`done`、退出前的最后几行）在最末尾，
 * 头部通常只是命令行回显。超长时截断并显式标注，让 agent 知道"这不是全文"。
 *
 * 读不到（文件被清理 / 权限问题）返回 null：日志缺失不该让工具失败。
 */
internal fun readRunLogTail(logFile: String, limit: Int = BEFORE_LAUNCH_LOG_PREVIEW_LIMIT): String? {
    val path = runCatching { Path.of(logFile) }.getOrNull() ?: return null
    val size = runCatching { Files.size(path) }.getOrNull() ?: return null
    if (size == 0L) return ""
    val start = (size - limit).coerceAtLeast(0)
    val bytes = runCatching {
        Files.newByteChannel(path).use { channel ->
            channel.position(start)
            val buffer = java.nio.ByteBuffer.allocate((size - start).toInt())
            while (buffer.hasRemaining() && channel.read(buffer) > 0) Unit
            buffer.flip()
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        }
    }.getOrNull() ?: return null
    val text = String(bytes, Charsets.UTF_8)
    return if (start > 0) "<truncated at the start>\n$text" else text
}

/** Before launch 日志预览的字符上限。 */
internal const val BEFORE_LAUNCH_LOG_PREVIEW_LIMIT = 10_000

/**
 * 等到进程终止（job 语义），最多等 [timeoutMs]。
 *
 * 返回 `true` = 已经退出（[ProcessHandler.exitCode] 可读）；`false` = 等满了还在跑。
 *
 * 用轮询而不是 `waitFor`：后者会把线程占满整个等待窗口，且不响应取消。
 */
internal suspend fun awaitProcessExit(handler: ProcessHandler, timeoutMs: Long): Boolean {
    if (handler.isProcessTerminated) return true
    val deadline = deadlineNanos(timeoutMs)
    var attempt = 0
    while (System.nanoTime() < deadline) {
        if (handler.isProcessTerminated) return true
        delay(retryBackoffMs(attempt++))
    }
    return handler.isProcessTerminated
}

/** 轮询间隔：等进程起来、等输出、等 Run 内容注册都用它。 */

/** 等"在飞的启动"挂上进程时的轮询间隔。 */

/**
 * `stop` 遇到"启动在飞"时，最多等多久让它挂上进程。
 *
 * 有界是必须的：等不到就如实说"启动仍在飞"，而不是把调用悬着。
 * 加上 `stop` 自己的固定等待预算（300 秒），最坏总时长仍在 300 秒量级。
 */
internal const val PENDING_START_ATTACH_TIMEOUT_MS = 2_000L

/** 等"新实例确实在跑"的快照的上限。实测收敛需要 1~3 秒。 */
private const val LIVE_STATE_TIMEOUT_MS = 5_000L

/** 本插件自己产出的 Run 日志文件名前缀。 */
private const val RUN_OUTPUT_FILE_PREFIX = "ij_rerun__"

/** 内存里最多留多少字符的输出（只影响内联预览，日志文件不受这个上限约束）。 */
internal const val OUTPUT_BUFFER_LIMIT = 64 * 1024

/** 内联预览的字符上限，与官方 `execute_run_configuration` 的 10000 对齐。 */
internal const val OUTPUT_PREVIEW_LIMIT = 10_000

/**
 * 进程起来后、返回前，采集输出用的固定窗口。
 *
 * 为什么固定成窗口而不是"等到有输出为止"：第一段输出通常是 runner 回显的启动命令行，
 * 真正的启动横幅（`listening on ...`）要晚一点。实测 1000ms 时 node 只抓到命令行回显，
 * 2000ms 已能覆盖 node / python / java 的启动横幅；更慢的（如 `go run` 首次编译）靠
 * `fullOutputPath` 里那份持续增长的完整日志。
 */
internal const val DEFAULT_OUTPUT_GRACE_MS = 2_000L