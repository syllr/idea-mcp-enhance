package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.jetbrains.plugins.webDeployment.RemoteHostTask
import com.jetbrains.plugins.webDeployment.TransferTask
import com.jetbrains.plugins.webDeployment.config.Deployable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicInteger

internal data class TransferTaskInfo(
    val projectKey: String,
    val deployment: String,
    val direction: TransferDirection,
)

/**
 * webDeployment 内部字段 / 方法的反射句柄。
 *
 * IDE 的传输任务是 `RemoteHostTask`，没有公开的「属于哪个 deployment、是上传还是下载」查询入口；
 * 这里一次解析好 private 字段/方法，解析失败时返回 null，调用方整体降级为 available = false。
 */
internal class TransferTaskReflection private constructor(
    private val serverConfigField: Field,
    private val serverSideMethod: Method,
    private val totalProcessedField: Field,
    private val failedField: Field,
    private val finishedField: Field,
) {
    fun infoOf(task: Task, projectKeyOf: (Project) -> String): TransferTaskInfo? = runCatching {
        if (task !is RemoteHostTask) return null
        val project = task.project ?: return null
        val deployable = serverConfigField.get(task) as? Deployable ?: return null
        val deployment = deployable.name?.takeIf { it.isNotBlank() } ?: return null
        val serverSide = serverSideMethod.invoke(task) as? Boolean ?: return null
        TransferTaskInfo(
            projectKey = projectKeyOf(project),
            deployment = deployment,
            direction = if (serverSide) TransferDirection.UPLOAD else TransferDirection.DOWNLOAD,
        )
    }.getOrNull()

    /** `TransferTask.myTotalProcessed` / `myFailed` 是 `AtomicInteger`；字段名变了只影响统计数字。 */
    fun readProcessed(task: Task): Int? = readInt(task, totalProcessedField)

    fun readFailed(task: Task): Int? = readInt(task, failedField)

    /** `RemoteHostTask.myFinished`：结束事件漏掉时的兜底判据。 */
    fun readFinished(task: RemoteHostTask): Boolean =
        runCatching { finishedField.get(task) as? Boolean ?: false }.getOrDefault(false)

    private fun readInt(task: Task, field: Field?): Int? =
        runCatching { (field?.get(task) as? AtomicInteger)?.get() }.getOrNull()

    companion object {
        private val log = Logger.getInstance(TransferTaskReflection::class.java)

        fun resolve(): TransferTaskReflection? = runCatching {
            val serverConfigField = RemoteHostTask::class.java
                .getDeclaredField("myServerConfig")
                .apply { isAccessible = true }
            val serverSideMethod = TransferTask::class.java
                .getDeclaredMethod("isServerSideModification")
                .apply { isAccessible = true }
            val totalProcessedField = TransferTask::class.java
                .getDeclaredField("myTotalProcessed")
                .apply { isAccessible = true }
            val failedField = TransferTask::class.java
                .getDeclaredField("myFailed")
                .apply { isAccessible = true }
            val finishedField = RemoteHostTask::class.java
                .getDeclaredField("myFinished")
                .apply { isAccessible = true }
            TransferTaskReflection(serverConfigField, serverSideMethod, totalProcessedField, failedField, finishedField)
        }.getOrElse {
            log.warn("Deployment transfer tracking is disabled: cannot resolve webDeployment fields.", it)
            null
        }
    }
}
