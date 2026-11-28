package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.ssh.ForceDisconnectListener
import com.intellij.util.EventDispatcher
import com.jetbrains.plugins.webDeployment.ConnectionOwnerFactory
import com.jetbrains.plugins.webDeployment.connections.RemoteConnectionManager
import com.jetbrains.plugins.webDeployment.config.FileTransferConfig
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.jetbrains.plugins.webDeployment.AlwaysOverwrite
import com.jetbrains.plugins.webDeployment.actions.DownloadAction
import com.jetbrains.plugins.webDeployment.actions.UploadFilesAction
import com.jetbrains.plugins.webDeployment.config.Deployable
import com.jetbrains.plugins.webDeployment.config.GroupedServersConfigManager
import com.jetbrains.plugins.webDeployment.config.PublishConfig
import com.jetbrains.plugins.webDeployment.config.WebServerConfig
import org.apache.commons.vfs2.FileObject
import org.apache.commons.vfs2.FileType
import java.io.File

/**
 * 上传 / 下载的**触发**层：复用 IDE 自己的 Deployment 传输链路。
 *
 * 这里刻意不自己走 SFTP，也不自己算差量与统计：
 *
 * - IDE 的 `UploadFilesAction` / `DownloadAction` 会走它自己的 `DeploymentCache` 差量、
 *   自己的 `Excluded Paths` 过滤、自己的 SSH 连接；
 * - 传输是后台任务（`ProgressManager.run`），IDE 的 **File Transfer 工具窗口**会显示
 *   进度、文件数和结果 —— 用户看到的就是 IDE 原生的同步面板；
 * - 所以我们只负责「触发」，立即返回，不等它跑完。
 *
 * 两个入口的可见性不一样：`DownloadAction.download` 是 public static；
 * `UploadFilesAction.execute` 是 protected，需要一个小包装类把它暴露出来。
 */
internal object DeploymentTransfer {

    /**
     * 触发一次上传。
     *
     * 同一 deployment 已有上传在跑时：默认先等它传完，再传本次的（保证本次调用前的改动已同步）；
     * `force = true` 则先取消那一条、等它停下，再起新的（后来者替换前面的）。
     */
    @JvmStatic
    suspend fun upload(project: Project, deployment: String, force: Boolean = false): TransferStart =
        start(project, deployment, TransferDirection.UPLOAD, force)

    @JvmStatic
    suspend fun download(project: Project, deployment: String, force: Boolean = false): TransferStart =
        start(project, deployment, TransferDirection.DOWNLOAD, force)

    private suspend fun start(
        project: Project,
        deployment: String,
        direction: TransferDirection,
        force: Boolean,
    ): TransferStart {
        DeploymentTransferTracker.ensureStarted()
        if (force && !DeploymentTransferTracker.available) {
            throw IllegalStateException(
                "force=true is not supported in this IDE build: the transfer lifecycle cannot be observed, " +
                    "so an in-flight transfer cannot be cancelled safely.",
            )
        }

        var replaced: String? = null
        while (true) {
            if (force) {
                val stopped = DeploymentTransferTracker.cancel(
                    project,
                    deployment,
                    direction,
                    TRANSFER_CANCEL_MS,
                )
                if (stopped != null) {
                    if (stopped.state == TransferState.RUNNING) {
                        throw TransferStillRunningException(stopped, TRANSFER_CANCEL_MS)
                    }
                    replaced = stopped.id
                }
            } else {
                // 同步语义：先让在跑的那条传完，再传本次的。不能直接返回旧结果 ——
                // 那样调用方拿到的可能是不含本次改动的“完成”。
                val running = DeploymentTransferTracker.running(project, deployment, direction)
                if (running != null) {
                    DeploymentTransferTracker.awaitCompletion(running)
                    continue
                }
            }

            val begun = if (DeploymentTransferTracker.available) {
                DeploymentTransferTracker.begin(project, deployment, direction)
            } else {
                null
            }
            if (begun != null && !begun.second) {
                // 对方在“等旧传输结束”和“登记自己”之间抢先生效：等它结束再重来，保证本次也会传。
                DeploymentTransferTracker.awaitCompletion(begun.first)
                continue
            }
            val session = begun?.first

            val report = try {
                trigger(project, deployment, upload = direction == TransferDirection.UPLOAD)
            } catch (t: Throwable) {
                // 占位已经登记：必须让它失败，否则后续调用会一直看到 RUNNING。
                session?.let { DeploymentTransferTracker.fail(it, t.message ?: t.javaClass.simpleName) }
                throw t
            }
            if (session != null) {
                DeploymentTransferTracker.attachReport(session, report)
                // 上传必须同步：等 IDE 任务真正结束再返回，调用方之后看到的就是最终结果。
                DeploymentTransferTracker.awaitCompletion(session)
            }
            return TransferStart(session, triggered = true, report = report, replaced = replaced)
        }
    }

    /**
     * `force` 取消旧传输时，最多等这么久让它停下来。
     *
     * IDE 的取消检查发生在**每个文件**之间（`TransferOperation.copyFile` 的循环里），
     * 单个大文件正在复制时要等它复制完才会停，所以不能只给几秒。
     */
    private const val TRANSFER_CANCEL_MS = 60_000L

    private fun trigger(project: Project, deployment: String, upload: Boolean): TransferReport {
        // 配置读取必须在 EDT 上（UploadFilesAction 会 saveDocumentsSilently / 读项目模型）；
        // 但远端目录检查是网络 I/O，绝不能占 EDT —— 之前它把界面卡住几十秒。
        var prepared: PreparedTransfer? = null
        ApplicationManager.getApplication().invokeAndWait({
            prepared = prepareTransfer(project, deployment)
        }, ModalityState.any())
        val plan = prepared ?: throw IllegalStateException("transfer preparation produced no plan")

        ensureRemoteTarget(project, plan.deployable, plan.deployPath, upload)

        var report: TransferReport? = null
        ApplicationManager.getApplication().invokeAndWait({
            report = executeTransfer(plan, upload)
        }, ModalityState.any())
        return report ?: throw IllegalStateException("transfer trigger produced no report")
    }

    private class PreparedTransfer(
        val project: Project,
        val deployment: String,
        val publish: PublishConfig,
        val deployable: Deployable,
        val virtualFile: VirtualFile,
        val deployPath: String,
        val serverName: String,
        val localPath: String,
        val reportDeployPath: String,
    )

    /** EDT：只读配置、准备对象；不碰网络。 */
    private fun prepareTransfer(project: Project, deployment: String): PreparedTransfer {
        val server = GroupedServersConfigManager.getInstance(project).flattenedServers
            .firstOrNull { it.getName() == deployment }
            ?: throw DeploymentConfigException(
                "IDE 的 Deployment 面板里没有 \"$deployment\"。先跑一次同步，或检查 hosts.json 的 deployment 名。",
            )

        val publish = PublishConfig.getInstance(project)
        val mapping = publish.getPathMappings(server.id).orEmpty().firstOrNull()
            ?: throw DeploymentConfigException("deployment \"$deployment\" 没有配置路径映射。")

        val localRoot = expandPathMacros(mapping.localPath.orEmpty(), project.basePath)
            .let { File(it).path }
        val localFile = File(localRoot)
        if (!localFile.exists()) {
            throw DeploymentConfigException("deployment \"$deployment\" 的本地目录不存在：$localRoot")
        }
        if (!localFile.isDirectory) {
            throw DeploymentConfigException("deployment \"$deployment\" 的 localPath 不是目录（是一个文件）：$localRoot")
        }
        val virtualFile = LocalFileSystem.getInstance().refreshAndFindFileByPath(localRoot)
            ?: throw DeploymentConfigException("本地目录无法在 IDE 中打开：$localRoot")
        val deployable = Deployable.create(server, project)
        val rootFolder = server.fileTransferConfig.rootFolder.orEmpty()

        return PreparedTransfer(
            project = project,
            deployment = deployment,
            publish = publish,
            deployable = deployable,
            virtualFile = virtualFile,
            deployPath = normalizeRemotePath(joinRemote(rootFolder, mapping.deployPath.orEmpty())),
            serverName = server.findSshConfig(project)?.name.orEmpty(),
            localPath = mapping.localPath.orEmpty(),
            reportDeployPath = joinRemote(rootFolder, mapping.deployPath.orEmpty()),
        )
    }

    /** EDT：真正触发 IDE 的传输任务，并返回给调用方的静态信息。 */
    private fun executeTransfer(plan: PreparedTransfer, upload: Boolean): TransferReport {
        if (upload) {
            TriggerUploadAction().trigger(plan.project, plan.publish, plan.deployable, listOf(plan.virtualFile))
        } else {
            DownloadAction.download(
                plan.project,
                plan.deployable,
                null,
                null,
                arrayOf(plan.virtualFile),
                Runnable { },
                AlwaysOverwrite,
            )
        }

        return TransferReport(
            triggered = true,
            state = TransferState.TRIGGERED,
            deployment = plan.deployment,
            server = plan.serverName,
            localPath = plan.localPath,
            deployPath = plan.reportDeployPath,
        )
    }

    /**
     * 检查远端目标，并在上传时补齐 rootFolder 下面缺失的子目录。
     *
     * 规则（与 IDE 自己的传输链路一致）：
     * - `rootFolder` **必须已存在且是目录**；IDE 不会自动创建根目录，
     *   `openConnection` 在根不存在时会直接失败；
     * - 目标必须落在 rootFolder 下面（否则 vfs2 会把绝对路径当相对路径拼，
     *   造出 `<root>/tmp/...` 这种错误目录）；
     * - 上传时只补 root 下面的子目录；下载只校验，不创建。
     *
     * 任何一项不满足都抛 `DeploymentConfigException`，绝不「静默不传」。
     */
    private fun ensureRemoteTarget(project: Project, deployable: Deployable, deployPath: String, upload: Boolean) {
        val owner = ConnectionOwnerFactory.createConnectionOwner(project)
        val dispatcher = EventDispatcher.create(ForceDisconnectListener::class.java)
        val connection = try {
            RemoteConnectionManager.getInstance().openConnection(
                owner,
                deployable.name ?: "deployment",
                deployable,
                FileTransferConfig.Origin.Default,
                dispatcher,
                EmptyProgressIndicator(),
            )
        } catch (error: Exception) {
            throw DeploymentConfigException(
                "远端根目录不存在或无法连接（${deployable.name}）：" +
                    "${error.message ?: error.javaClass.simpleName}。" +
                    "IDE 不会自动创建根目录，请先在远端建好再重试。",
            )
        }
        try {
            val root = connection.resolveRoot()
            val rootPath = root.name.path.trimEnd('/')
            // rootFolder == deployPath（mapping 为 `/`）时，部分实现返回的 root 路径是空的。
            // 这时绝不能把 deployPath 当相对路径去补，否则会在目标目录里造出 `<root>/tmp/...`。
            if (rootPath.isEmpty()) return
            when (runCatching { root.type }.getOrNull()) {
                FileType.FOLDER -> Unit
                FileType.FILE -> throw DeploymentConfigException(
                    "远端根目录是一个文件，不是目录：$rootPath",
                )
                else -> throw DeploymentConfigException(
                    "远端根目录不存在：$rootPath（IDE 不会自动创建根目录，请先建好再重试）",
                )
            }

            if (deployPath != rootPath && !deployPath.startsWith("$rootPath/")) {
                throw DeploymentConfigException(
                    "deployment 的目标不在 rootFolder 下：target=$deployPath, root=$rootPath。" +
                        "请重新同步这条 deployment，或检查 hosts.json 的 deployPath。",
                )
            }

            if (!upload) return
            val extra = deployPath.removePrefix(rootPath).trim('/')
            if (extra.isEmpty()) return
            val segments = extra.split('/').filter { it.isNotEmpty() }
            // vfs2 在 Windows 上会把 root 解析成 `/`，于是这里会试图创建盘符 `C:` 并失败。
            // 盘符不是可创建的目录段：跳过创建，目标已存在时上传照常进行；不存在由 IDE 报错。
            if (segments.firstOrNull()?.matches(Regex("^[A-Za-z]:$")) == true) return
            var current = root
            for (segment in segments) {
                current = current.resolveFile(segment)
                ensureFolder(current)
            }
        } finally {
            runCatching { connection.release() }
        }
    }

    /** 目录不存在才建；已是目录直接跳过；同名文件明确报错。 */
    private fun ensureFolder(folder: FileObject) {
        when (runCatching { folder.type }.getOrNull()) {
            FileType.FOLDER -> Unit
            FileType.FILE -> throw DeploymentConfigException(
                "远端路径已存在但不是目录：${folder.name.path}",
            )
            else -> {
                try {
                    folder.createFolder()
                } catch (error: Exception) {
                    // 并发/缓存导致的「其实已存在」：再查一次类型，仍是目录就当成功。
                    if (runCatching { folder.type }.getOrNull() != FileType.FOLDER) {
                        throw DeploymentConfigException(
                            "无法创建远端目录 ${folder.name.path}：${error.message ?: error.javaClass.simpleName}",
                        )
                    }
                }
            }
        }
    }

    /** `rootFolder` + mapping 的相对路径 → 远端绝对路径（报告里给完整目标，别只给 rootFolder）。 */
    private fun joinRemote(rootFolder: String, relative: String): String {
        val root = rootFolder.trim().replace('\\', '/').trimEnd('/')
        val path = relative.trim().replace('\\', '/')
        return when {
            path.isEmpty() || path == "/" -> root.ifEmpty { "/" }
            root.isEmpty() || root == "/" -> path
            else -> "$root/${path.trimStart('/')}"
        }
    }
}

/**
 * `UploadFilesAction.execute` 是 protected；平台没有 public 的「上传整条 deployment」入口，
 * 这个小包装类负责把它暴露出来。
 *
 * `fileObjects` / `connection` 传 null 表示「整个 mapping，连接自己建」——这正是从项目树
 * 触发上传时的入参形状。`changes` / `changeLists` 传空数组：这里不按 VCS 变更挑文件。
 */
private class TriggerUploadAction : UploadFilesAction() {

    fun trigger(
        project: Project,
        publish: PublishConfig,
        deployable: Deployable,
        localRoots: Collection<VirtualFile>,
    ) {
        execute(
            project,
            publish,
            deployable,
            // `changes = null` 才是「按本地文件/目录上传」这条分支（项目树里的 Upload）。
            // 传空数组会走「按 VCS 变更」的分支，0 个文件，任务空跑。
            null,
            null,
            null,
            null,
            localRoots,
        )
    }
}

/** 触发结果：`replaced` 是 `force` 取消掉的那一条。 */
internal data class TransferStart(
    val session: TransferSession?,
    val triggered: Boolean,
    val report: TransferReport?,
    val replaced: String? = null,
) {
    /** 同步等待结束后统一从 session 取值；跟踪不可用时退回触发时的静态信息。 */
    fun toReport(): TransferReport {
        session?.let { s ->
            return TransferReport(
                triggered = triggered,
                state = s.state,
                deployment = s.deployment,
                server = s.server,
                localPath = s.localPath,
                deployPath = s.deployPath,
                files = s.files,
                failed = s.failed,
                durationMs = s.durationMs,
                error = s.error,
                replacedTransferId = replaced.takeIf { triggered },
            )
        }
        val r = report ?: error("transfer start has neither session nor report")
        return TransferReport(
            triggered = triggered,
            state = TransferState.TRIGGERED,
            deployment = r.deployment,
            server = r.server,
            localPath = r.localPath,
            deployPath = r.deployPath,
            replacedTransferId = replaced.takeIf { triggered },
        )
    }
}

/** `force: true` 时旧传输没能在预算内停下来：不启动新的，避免两条并发写同一批文件。 */
internal class TransferStillRunningException(
    val session: TransferSession,
    waitedMs: Long,
) : RuntimeException(
    "previous ${session.direction.id} ${session.id} for \"${session.deployment}\" did not stop within " +
        "${waitedMs / 1000}s; no new transfer was started. Check the File Transfer panel, then retry.",
)

/**
 * 一次传输的报告。
 *
 * - `state = TRIGGERED`：跟踪不可用，只知道 IDE 接受了任务，传输结果要看 File Transfer；
 * - `DONE` / `FAILED` / `CANCELLED`：IDE 任务已结束，`files` / `failed` 是它的统计。
 */
internal data class TransferReport(
    val triggered: Boolean,
    val state: TransferState,
    val deployment: String,
    val server: String?,
    val localPath: String?,
    val deployPath: String?,
    val files: Int? = null,
    val failed: Int? = null,
    val durationMs: Long? = null,
    val error: String? = null,
    /** `force: true` 取消掉的那一条传输。 */
    val replacedTransferId: String? = null,
)
