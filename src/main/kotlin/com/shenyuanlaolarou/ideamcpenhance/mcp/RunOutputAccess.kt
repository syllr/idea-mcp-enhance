package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.util.Key
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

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
            val remaining = OUTPUT_BUFFER_LIMIT - buffer.length
            if (remaining > 0) buffer.append(chunk, 0, minOf(chunk.length, remaining))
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
 * 但放在同一个目录里时能一眼看出哪个是本插件产生的（前缀沿用历史命名，日志解析不依赖它）。
 *
 * 任何一步失败都返回 null——拿不到日志文件不该让启动本身失败。
 */
internal fun createRunOutputFile(sessionName: String): Path? = runCatching {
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
