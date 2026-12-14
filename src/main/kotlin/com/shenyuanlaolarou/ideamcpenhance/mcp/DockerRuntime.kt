package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.docker.DockerCloudConfiguration
import com.intellij.docker.runtimes.ComposeApplicationRuntime
import com.intellij.docker.runtimes.DockerDeferredRuntime
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.remoteServer.configuration.RemoteServer
import com.intellij.remoteServer.configuration.RemoteServersManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal val dockerLogger: Logger = Logger.getInstance("idea-mcp-enhance.docker")

/** Docker 模型查询 / 部署触发共用一把锁：避免并发新开 CLI → SSH channel 打爆连接。 */
internal val dockerModelLock = Mutex()

/** 每个配置触发部署时用的锁；固定条带避免按配置无限增长 Mutex。 */
private val dockerDeploymentLocks = List(16) { Mutex() }
internal fun dockerDeploymentLock(key: String): Mutex =
    dockerDeploymentLocks[(key.hashCode() and Int.MAX_VALUE) % dockerDeploymentLocks.size]

/** 一次还没被取走结果的部署。 */
internal class DockerRun(
    val runID: String,
    val key: String,
    val runConfig: String,
    /** 触发时能算出的项目名（compose 的 `name:` 或目录名），用于在 runtime 落地前给出可读名字。 */
    val expectedName: String?,
    /** 这条 run 实际部署的粒度（可能来自本次调用的 `services` 覆盖，而不是配置本身）。 */
    val target: DockerTargetInfo?,
    val deferred: DockerDeferredRuntime<*>,
    /** 本次调用的 services 覆盖；重试时要原样带上。 */
    val servicesOverride: List<String>? = null,
    /** 第几次尝试（0 = 首次），接口层退避重试用。 */
    val attempt: Int = 0,
    /** build=true 允许构建；false/缺省 = --no-build。重试时原样带上。 */
    val build: Boolean? = null,
    /** 触发时解析出的 compose 服务名集合，供结束后的快照判定复用，避免重复读文件。 */
    val composeServiceNames: Set<String>? = null,
) {
    val startedAt: Long = System.currentTimeMillis()

    /** 结果已经交给模型：再传同一个 runID 必须拒绝，不能把终态反复回放。 */
    @Volatile var reported: Boolean = false
    @Volatile var doneAt: Long? = null
    @Volatile var status: String? = null
    @Volatile var failure: String? = null
    @Volatile var resolvedName: String? = null
    /** 部署输出旁路捕获；UI 没打开 Docker 终端时，它是唯一能拿到 compose 报错的地方。 */
    @Volatile var capture: DockerOutputCapture? = null
    /** 最近一次“有实际进展”的时间与输出签名，用来识别卡死。 */
    @Volatile var lastProgressAt: Long = startedAt
    @Volatile var lastProgressSignature: String? = null
}

internal val dockerRuns = ConcurrentHashMap<String, DockerRun>()

/** 还没到终态的部署；查询 Docker 模型前先看它，避免部署期间再开 CLI/SSH channel。 */
internal fun activeDockerRuns(): List<DockerRun> =
    dockerRuns.values.filter { it.doneAt == null }

/** 配置 key → runID。既做单飞，也给 `docker_status.deploying` 用。 */
internal val dockerInFlight = ConcurrentHashMap<String, String>()
internal fun registerDockerRun(run: DockerRun) {
    dockerRuns[run.runID] = run
    dockerInFlight[run.key] = run.runID
}

/**
 * `(项目, server 名) → RemoteServer 实例`。
 *
 * 每次校验当前 RemoteServersManager 里的实例是否还是同一个；服务器被删除 / 重建时自动刷新缓存。
 */
private val dockerServers = ConcurrentHashMap<String, RemoteServer<DockerCloudConfiguration>>()

internal fun dockerServer(project: Project, serverName: String): RemoteServer<DockerCloudConfiguration>? {
    val key = "${project.basePath ?: project.name}::$serverName"
    @Suppress("UNCHECKED_CAST")
    val current = RemoteServersManager.getInstance().servers
        .firstOrNull { it.name == serverName } as? RemoteServer<DockerCloudConfiguration>
    if (current == null) {
        dockerServers.remove(key)
        return null
    }
    val cached = dockerServers[key]
    if (cached === current) return cached
    dockerServers[key] = current
    return current
}

internal fun deploymentKey(project: Project, settings: RunnerAndConfigurationSettings): String =
    "${project.basePath ?: project.name}::${settings.name}"

/** jobState 显示已完成/取消才算结束；刚创建还没启动不算。 */
private fun DockerRun.hasEnded(): Boolean {
    val jobState = InternalApi.call(deferred, "getJobState")
    val state = InternalApi.call(jobState, "getValue")
    if (state != null && (InternalApi.boolCall(state, "isCompleted") || InternalApi.boolCall(state, "isCancelled"))) {
        return true
    }
    // 兜底：jobState 不可用时，给刚创建的 run 5s 宽限，避免“尚未启动”被当成结束。
    return !deferred.isActive && System.currentTimeMillis() - startedAt > 5_000
}

/**
 * 清理已结束的部署：释放单飞占位、保留结果一小段时间给迟到的续查。
 * `docker_last_results` 是最近结果缓存，同样限制条数，避免跨项目无限增长。
 */
internal fun pruneDockerRuns() {
    val now = System.currentTimeMillis()
    for ((id, run) in dockerRuns) {
        if (run.doneAt == null && run.hasEnded()) {
            run.doneAt = now
            dockerInFlight.remove(run.key, id)
        }
        val doneAt = run.doneAt
        if (doneAt != null && now - doneAt > RUN_KEEP_MS) {
            dockerRuns.remove(id, run)
            dockerInFlight.remove(run.key, id)
            run.capture?.stop()
        }
    }
    while (dockerRuns.size > RUN_MAX) {
        val oldest = dockerRuns.entries.firstOrNull { it.value.doneAt != null } ?: break
        dockerRuns.remove(oldest.key, oldest.value)
        dockerInFlight.remove(oldest.value.key, oldest.key)
        oldest.value.capture?.stop()
    }
    while (dockerLastResults.size > RUN_MAX * 4) {
        val oldest = dockerLastResults.minByOrNull { it.value.at } ?: break
        dockerLastResults.remove(oldest.key, oldest.value)
    }
}

/** 最近一次部署结果：Compose 成功后 IDE 有项目记录，Dockerfile/Image 与失败只能靠这里。 */
internal data class DockerLastResult(val status: String, val statusText: String, val at: Long = System.currentTimeMillis())

internal val dockerLastResults = ConcurrentHashMap<String, DockerLastResult>()

/** 记下终态：从单飞表里摘掉，结果留给续查（标记已上报由调用方决定）。 */
internal fun finishDockerRun(run: DockerRun, status: String, failure: String?, runtime: Any?) {
    run.status = status
    run.failure = failure
    run.doneAt = run.doneAt ?: System.currentTimeMillis()
    dockerInFlight.remove(run.key, run.runID)
    (runtime as? ComposeApplicationRuntime)?.composeProjectName?.let { run.resolvedName = it }
    val target = run.target
    val text = failure ?: target?.describe() ?: target?.source ?: "docker"
    dockerLastResults[run.key] = DockerLastResult(status, text)
}

internal fun DockerRun.composeProject(): String? = resolvedName ?: expectedName

/** 部署输出捕获 / 等待辅助。 */
internal suspend fun <T> CompletableFuture<T>.awaitCompat(): T =
    suspendCancellableCoroutine { continuation ->
        whenComplete { value, error ->
            if (error != null) continuation.resumeWithException(error) else continuation.resume(value)
        }
        continuation.invokeOnCancellation { cancel(true) }
    }

internal sealed interface DockerWait {
    data class Done(val runtime: Any?) : DockerWait
    data class Failed(val error: Throwable) : DockerWait
    data object Running : DockerWait
}

private class DockerResolved(val runtime: Any?)

/**
 * 等部署结果，最多等 [timeoutMs]。只取消等待，不取消部署本身。
 */
internal suspend fun waitDockerRun(deferred: DockerDeferredRuntime<*>, timeoutMs: Long): DockerWait {
    val result: Any? = withTimeoutOrNull(timeoutMs) {
        try {
            DockerResolved(deferred.await())
        } catch (c: CancellationException) {
            // 调用方自己被取消 → 原样抛出；deferred 自己被取消（IDE runtime 冲突）→ 当成失败。
            if (!currentCoroutineContext().isActive) throw c
            dockerLogger.info("deployment job cancelled while the call was active; retrying")
            c
        } catch (t: Throwable) {
            t
        }
    }
    return when (result) {
        null -> DockerWait.Running
        is Throwable -> {
            dockerLogger.warn("Docker deployment failed", result)
            DockerWait.Failed(result)
        }
        is DockerResolved -> DockerWait.Done(result.runtime)
        else -> DockerWait.Running
    }
}
