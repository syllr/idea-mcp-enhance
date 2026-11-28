package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.util.messages.Topic
import com.jetbrains.plugins.webDeployment.RemoteHostTask
import com.jetbrains.plugins.webDeployment.TransferTask
import com.jetbrains.plugins.webDeployment.config.Deployable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 传输方向。上传与下载分开计数：同一个 deployment 允许一上一读，但不允许两个上传。 */
internal enum class TransferDirection(val id: String) {
    UPLOAD("upload"),
    DOWNLOAD("download"),
}

/** 一次传输的生命周期状态。 */
internal enum class TransferState(val id: String) {
    /** 已交给 IDE，但本插件拿不到它的进度/结束事件（反射不可用时的降级）。 */
    TRIGGERED("TRIGGERED"),
    RUNNING("RUNNING"),
    DONE("DONE"),
    FAILED("FAILED"),
    CANCELLED("CANCELLED"),
}

/**
 * 一次传输的在途记录。
 *
 * 传输本体由 IDE 的 File Transfer 任务执行；这里只记住「哪个 deployment 正在传、
 * 什么时候开始的、结束没有、处理了多少文件」。
 */
internal class TransferSession(
    val id: String,
    val projectKey: String,
    val deployment: String,
    val direction: TransferDirection,
    val startedAt: Long = System.currentTimeMillis(),
) {
    @Volatile var state: TransferState = TransferState.RUNNING
    @Volatile var finishedAt: Long? = null
    /** IDE 任务对象；外部触发（自动上传 / 菜单）也靠它认领。 */
    @Volatile var task: RemoteHostTask? = null
    @Volatile var indicator: ProgressIndicator? = null
    @Volatile var files: Int? = null
    @Volatile var failed: Int? = null
    /** 触发阶段失败的原因（配置 / 建目录 / 启动任务）。 */
    @Volatile var error: String? = null
    /** 触发时解析出的 deployment 信息，给同步结束后的报告复用。 */
    @Volatile var server: String? = null
    @Volatile var localPath: String? = null
    @Volatile var deployPath: String? = null

    val durationMs: Long? get() = finishedAt?.minus(startedAt)
}

/**
 * 跟踪 IDE 自己的上传 / 下载任务，给工具侧提供「同一 deployment 同时只有一个上传」。
 *
 * 为什么需要：`upload_deployment` 只是调用 `UploadFilesAction`，真正干活的是 IDE 的
 * 后台任务，而且没有返回句柄。agent 在传输没结束时再调一次，就会**再起一个全量差量
 * 传输**（node_modules 这种目录一叠就是几分钟），File Transfer 面板里于是出现多条并行
 * 上传。单飞和 `force` 取消都必须知道「上一条还在不在跑」，而 IDE 没有公开的查询入口，
 * 所以这里用两个内部钩子：
 *
 * - `ProgressManagerListener`（应用级消息总线）：任何 `RemoteHostTask` 开始/结束都能收到；
 * - `RemoteHostTask.myServerConfig` / `TransferTask.isServerSideModification()` 等私有字段：
 *   判断这次任务属于哪个 deployment、是上传还是下载、处理了多少文件。
 *
 * 反射解析失败时整体降级为 `available = false`：工具退回「只触发、立即返回」，绝不因为
 * 认不出任务而把某个 deployment 永久锁死。
 */
internal object DeploymentTransferTracker {

    private val LOG = Logger.getInstance(DeploymentTransferTracker::class.java)

    /** 占位登记后多久还没认领到 IDE 任务，就认为触发没起来。 */
    private const val START_LATCH_MS = 2 * 60 * 1000L

    private val started = AtomicBoolean(false)

    /** 反射句柄是否齐全；不齐全时不启动跟踪，也不做单飞。 */
    @Volatile
    var available: Boolean = false
        private set

    private val active = ConcurrentHashMap<String, TransferSession>()
    private val byId = ConcurrentHashMap<String, TransferSession>()

    private var serverConfigField: java.lang.reflect.Field? = null
    private var serverSideMethod: java.lang.reflect.Method? = null
    private var totalProcessedField: java.lang.reflect.Field? = null
    private var failedField: java.lang.reflect.Field? = null
    private var finishedField: java.lang.reflect.Field? = null

    /** 幂等；第一次调用时解析反射并订阅任务生命周期。 */
    fun ensureStarted() {
        if (!started.compareAndSet(false, true)) return
        if (!resolveReflection()) {
            LOG.warn("Deployment transfer tracking is disabled: webDeployment internals are not accessible.")
            return
        }
        if (!subscribeTaskLifecycle()) {
            LOG.warn("Deployment transfer tracking is disabled: ProgressManagerListener is not accessible.")
            return
        }
        available = true
    }

    /**
     * 反射订阅 `ProgressManagerListener`。
     *
     * 平台没有公开的任务生命周期监听；直接静态引用会让 Marketplace 把新版本判成
     * internal API。这里用动态代理实现同一个接口，只按方法名回调。
     * `beforeTaskStart` 才是能拿到 indicator 的时机：IDE 的传输任务在 `startTask`
     * 里同步执行（真正传完才返回），force 必须在任务开始前拿到 indicator。
     */
    @Suppress("UNCHECKED_CAST")
    private fun subscribeTaskLifecycle(): Boolean {
        val listenerClass = InternalApi.classOrNull(
            "com.intellij.openapi.progress.ProgressManagerListener",
        ) ?: return false
        val topic = runCatching {
            val field = runCatching { listenerClass.getField("TOPIC") }
                .getOrElse { listenerClass.getDeclaredField("TOPIC").apply { isAccessible = true } }
            field.isAccessible = true
            field.get(null) as? Topic<*>
        }.getOrNull() ?: return false
        val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
            when (method.name) {
                "beforeTaskStart", "afterTaskStart" -> {
                    val task = args?.getOrNull(0) as? Task
                    val indicator = args?.getOrNull(1) as? ProgressIndicator
                    if (task != null && indicator != null) onTaskStarting(task, indicator)
                    null
                }
                "afterTaskFinished" -> {
                    (args?.getOrNull(0) as? Task)?.let(::onTaskFinished)
                    null
                }
                "toString" -> "DeploymentTransferTrackerListener"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }
        }
        val proxy = runCatching {
            java.lang.reflect.Proxy.newProxyInstance(
                listenerClass.classLoader,
                arrayOf(listenerClass),
                handler,
            )
        }.getOrNull() ?: return false
        ApplicationManager.getApplication().messageBus.connect().subscribe(topic as Topic<Any>, proxy)
        return true
    }

    private fun resolveReflection(): Boolean = runCatching {
        serverConfigField = RemoteHostTask::class.java
            .getDeclaredField("myServerConfig")
            .apply { isAccessible = true }
        serverSideMethod = TransferTask::class.java
            .getDeclaredMethod("isServerSideModification")
            .apply { isAccessible = true }
        totalProcessedField = TransferTask::class.java
            .getDeclaredField("myTotalProcessed")
            .apply { isAccessible = true }
        failedField = TransferTask::class.java
            .getDeclaredField("myFailed")
            .apply { isAccessible = true }
        finishedField = RemoteHostTask::class.java
            .getDeclaredField("myFinished")
            .apply { isAccessible = true }
        true
    }.getOrElse {
        LOG.warn("Deployment transfer tracking is disabled: cannot resolve webDeployment fields.", it)
        false
    }

    /** 某个 deployment + 方向当前正在跑的传输；没有则 null。 */
    fun running(project: Project, deployment: String, direction: TransferDirection): TransferSession? {
        val session = active[key(project, deployment, direction)] ?: return null
        refresh(session)
        return session.takeIf { it.state == TransferState.RUNNING }
    }

    /**
     * 登记一次由工具发起的传输。
     *
     * @return `created = false` 表示已有一条在跑，本次**没有**触发新传输。
     */
    fun begin(project: Project, deployment: String, direction: TransferDirection): Pair<TransferSession, Boolean> =
        synchronized(active) {
            val existing = running(project, deployment, direction)
            if (existing != null) return@synchronized existing to false
            val session = TransferSession(
                id = "t-${System.currentTimeMillis().toString(36)}-${Integer.toHexString(System.nanoTime().toInt())}",
                projectKey = projectKey(project),
                deployment = deployment,
                direction = direction,
            )
            active[key(project, deployment, direction)] = session
            byId[session.id] = session
            session to true
        }

    /** 触发失败：让等待这个 session 的调用方立刻看到失败，而不是永远 RUNNING。 */
    fun fail(session: TransferSession, error: String) {
        session.error = error
        finish(session, TransferState.FAILED)
    }

    /** 触发成功：把 deployment 的展示信息挂到 session 上，报告里复用。 */
    fun attachReport(session: TransferSession, report: TransferReport) {
        session.server = report.server
        session.localPath = report.localPath
        session.deployPath = report.deployPath
    }

    /**
     * 兜底刷新：IDE 的结束事件如果漏掉（订阅中断等），用任务上的 `myFinished` 判；
     * 占位太久没认领到任务则视为触发失败。避免某个 deployment 被永久锁在 RUNNING。
     */
    private fun refresh(session: TransferSession) {
        if (session.state != TransferState.RUNNING) return
        val task = session.task
        if (task != null && readFinished(task)) {
            session.files = readInt(task, totalProcessedField)
            session.failed = readInt(task, failedField)
            finish(session, outcome(session, task))
            return
        }
        if (task == null && System.currentTimeMillis() - session.startedAt > START_LATCH_MS) {
            session.error = "the IDE task never started"
            finish(session, TransferState.FAILED)
        }
    }

    /** 结束状态：用户取消优先，其次看失败文件数。 */
    private fun outcome(session: TransferSession, task: Task): TransferState = when {
        session.indicator?.isCanceled == true -> TransferState.CANCELLED
        (session.failed ?: 0) > 0 -> TransferState.FAILED
        else -> TransferState.DONE
    }

    private fun finish(session: TransferSession, state: TransferState) {
        session.state = state
        session.finishedAt = System.currentTimeMillis()
        active.remove(key(session.projectKey, session.deployment, session.direction), session)
        byId.remove(session.id, session)
    }

    private fun onTaskStarting(task: Task, indicator: ProgressIndicator) {
        val info = infoOf(task) ?: return
        val hostTask = task as RemoteHostTask
        val key = key(info.projectKey, info.deployment, info.direction)
        val session = synchronized(active) {
            val current = active[key]
            if (current != null && current.state == TransferState.RUNNING && current.task == null) {
                // 本插件刚触发的那一条：把 IDE 任务和 indicator 认领回来。
                current.task = hostTask
                current.indicator = indicator
                current
            } else if (current != null && current.state == TransferState.RUNNING) {
                // 同一 deployment 已经有一条在跑：IDE 自己的入口（自动上传 / 菜单）也会走到这里。
                // 不再建新记录，避免把已经在跑的那条挤掉。
                null
            } else {
                // IDE 自己发起的传输：也纳入单飞，工具调用会看到它正在跑。
                val external = TransferSession(
                    id = "t-${System.currentTimeMillis().toString(36)}-${Integer.toHexString(System.nanoTime().toInt())}",
                    projectKey = info.projectKey,
                    deployment = info.deployment,
                    direction = info.direction,
                )
                external.task = hostTask
                external.indicator = indicator
                active[key] = external
                byId[external.id] = external
                external
            }
        }
        if (session != null) LOG.info("Deployment transfer ${session.id} started: ${info.deployment} ${info.direction.id}")
    }

    private fun onTaskFinished(task: Task) {
        val info = infoOf(task) ?: return
        val key = key(info.projectKey, info.deployment, info.direction)
        val session = synchronized(active) {
            val current = active[key]
            if (current != null && current.task === task) {
                current
            } else {
                // 只认任务对象本身：同一 deployment 的旧任务收尾晚到时，绝不能把新的占位
                // session 当成自己结束（那会让正在跑的新传输瞬间显示 DONE）。
                byId.values.firstOrNull { it.task === task }
            }
        } ?: return

        session.files = readInt(task, totalProcessedField)
        session.failed = readInt(task, failedField)
        val state = outcome(session, task)
        finish(session, state)
        LOG.info(
            "Deployment transfer ${session.id} finished: ${info.deployment} ${info.direction.id} " +
                "state=${state.id} files=${session.files} failed=${session.failed}",
        )
    }

    private data class TaskInfo(
        val projectKey: String,
        val deployment: String,
        val direction: TransferDirection,
    )

    private fun infoOf(task: Task): TaskInfo? = runCatching {
        if (task !is RemoteHostTask) return null
        val project = task.project ?: return null
        val deployable = serverConfigField?.get(task) as? Deployable ?: return null
        val deployment = deployable.name?.takeIf { it.isNotBlank() } ?: return null
        val serverSide = serverSideMethod?.invoke(task) as? Boolean ?: return null
        TaskInfo(
            projectKey = projectKey(project),
            deployment = deployment,
            direction = if (serverSide) TransferDirection.UPLOAD else TransferDirection.DOWNLOAD,
        )
    }.getOrNull()

    private fun key(project: Project, deployment: String, direction: TransferDirection): String =
        key(projectKey(project), deployment, direction)

    private fun key(projectKey: String, deployment: String, direction: TransferDirection): String =
        "$projectKey|${direction.name}|$deployment"

    private fun projectKey(project: Project): String = project.basePath ?: project.name

    /**
     * `TransferTask.myTotalProcessed` / `myFailed` 是 `AtomicInteger`；字段名变了就返回 null，
     * 只影响统计数字，不影响状态判断。
     */
    private fun readInt(task: Task, field: java.lang.reflect.Field?): Int? =
        runCatching { (field?.get(task) as? AtomicInteger)?.get() }.getOrNull()

    /** `RemoteHostTask.myFinished`：结束事件漏掉时的兜底判据。 */
    private fun readFinished(task: RemoteHostTask): Boolean =
        runCatching { finishedField?.get(task) as? Boolean ?: false }.getOrDefault(false)

    /**
     * 等某个 session 结束。同步语义：一直等到 IDE 任务结束（用户可在 File Transfer 面板取消）。
     */
    suspend fun awaitCompletion(session: TransferSession) {
        while (session.state == TransferState.RUNNING) {
            kotlinx.coroutines.delay(1_000L)
            refresh(session)
        }
    }

    /**
     * `force` 的实现：取消正在跑的传输，并等它**真正结束**再返回。
     *
     * 必须等：IDE 的取消是协作式的（复制循环里 `checkCanceled`），取消信号发出后任务还要
     * 收尾；不等就起新传输会变成两条同时写同一批文件。
     *
     * @return 被取消的那一条；没有在跑的返回 null；没能在 [budgetMs] 内停下则原样返回（仍是 RUNNING）。
     */
    suspend fun cancel(
        project: Project,
        deployment: String,
        direction: TransferDirection,
        budgetMs: Long,
    ): TransferSession? {
        val session = running(project, deployment, direction) ?: return null
        val deadline = System.currentTimeMillis() + budgetMs
        var cancelled = false
        var delayMs = 500L
        while (System.currentTimeMillis() < deadline) {
            val indicator = session.indicator
            if (!cancelled && indicator != null) {
                indicator.cancel()
                cancelled = true
                LOG.info("Deployment transfer ${session.id} cancel requested: $deployment ${direction.id}")
            }
            refresh(session)
            if (session.state != TransferState.RUNNING) return session
            kotlinx.coroutines.delay(delayMs)
            delayMs = (delayMs * 2).coerceAtMost(2_000L)
        }
        refresh(session)
        return session
    }
}
