package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.KillableProcess
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.execution.runners.ProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Path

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
    // 这里 MUST 再问一次：调用方（`startTarget`）在停旧实例之前已经问过一次，但状态可能在
    // "停止 + 构建执行环境"期间变化（停止过程中用户打开了对话框、或者别人抢先启动了这个配置）。
    startBlockedByPlatformReason(project, environment, settings)?.let { reason ->
        return failedStart(
            project = project,
            settings = settings,
            outputPath = outputPath,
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
                reason = userMustActReason(settings.name),
            )
        }
        return StartOutcome(
            executionId = null,
            pid = null,
            sessionId = null,
            output = "",
            fullOutputPath = outputPath?.toString(),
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
            failure = null,
            state = snapshotOf(project, settings),
            triggeredOnly = true,
            runContent = false,
        )
    }

    val handler = descriptor.processHandler
    var state = snapshotOf(project, settings)
    var exited: Boolean? = null
    var exitCode: Int? = null
    if (handler != null && !awaitUp) {
        // 只确认「触发」：平台已经接受启动请求并建了 Run 会话，但
        // 这里只拍一张快照，不轮询、不等输出窗口 —— 调用方自己退避查。
        state = snapshotOf(project, settings)
    } else if (handler != null) {
        // 1) 等进程真的被创建出来（pid 可读）或提前退出
        awaitProcessUp(handler, startTimeoutMs)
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

private fun failedStart(
    project: Project,
    settings: RunnerAndConfigurationSettings,
    outputPath: Path?,
    reason: String,
): StartOutcome =
    StartOutcome(
        executionId = null,
        pid = null,
        sessionId = null,
        output = "",
        fullOutputPath = outputPath?.toString(),
        failure = reason,
        state = snapshotOf(project, settings),
    )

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
 * 还是上一次那个。实测撞到过——启动返回时 `instances` 是 `executionId=4` 配上一次的 pid、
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

/** 等"新实例确实在跑"的快照的上限。实测收敛需要 1~3 秒。 */
private const val LIVE_STATE_TIMEOUT_MS = 5_000L
