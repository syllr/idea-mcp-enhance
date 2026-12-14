package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.docker.runtimes.DockerDeferredRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.InputStream

/** 部署输出旁路捕获的字节上限；只保留尾部，够定位报错。 */
private const val DOCKER_CAPTURE_LIMIT = 128 * 1024

private val DOCKER_CAPTURE_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * 旁路读取部署终端，只保留末尾固定字节。
 *
 * 为什么必须读：Docker 插件把 `docker compose` 的 stdout/stderr 写进一个**单消费者**管道，
 * 异常只带 exit code；部署结束管道就被 cancel，缓冲随之丢弃。不在这里接一份，模型永远只能
 * 看到“exit code 1”，真实报错要靠人上机器翻 journalctl。
 *
 * 用分块队列实现固定上限，溢出时丢弃头部块，避免大输出下的反复整块复制。
 */
internal class DockerOutputCapture(private val input: InputStream) {
    private val lock = Any()
    private val chunks = ArrayDeque<ByteArray>()
    private var totalBytes = 0
    @Volatile private var finished = false

    private val job = DOCKER_CAPTURE_SCOPE.launch {
        val buffer = ByteArray(8192)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                val chunk = buffer.copyOf(read)
                synchronized(lock) {
                    chunks.addLast(chunk)
                    totalBytes += chunk.size
                    while (totalBytes > DOCKER_CAPTURE_LIMIT && chunks.isNotEmpty()) {
                        val overflow = totalBytes - DOCKER_CAPTURE_LIMIT
                        val first = chunks.first()
                        if (first.size <= overflow) {
                            chunks.removeFirst()
                            totalBytes -= first.size
                        } else {
                            chunks.removeFirst()
                            chunks.addFirst(first.copyOfRange(overflow, first.size))
                            totalBytes -= overflow
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // 管道关闭 / UI 抢先消费，都按“没有更多输出”处理。
        } finally {
            finished = true
        }
    }

    /** 等读协程收尾最多 [timeoutMs]，返回原始文本（可能含终端控制序列）。 */
    suspend fun text(timeoutMs: Long = 500): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!finished && System.currentTimeMillis() < deadline) delay(20)
        return synchronized(lock) {
            val out = ByteArray(totalBytes)
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(out, offset)
                offset += chunk.size
            }
            String(out, Charsets.UTF_8)
        }
    }

    fun stop() {
        job.cancel()
    }
}

/** 部署一开始就接管终端管道；拿不到管道时返回 null（工具退化为只有 exit code）。 */
internal fun startDockerCapture(deferred: DockerDeferredRuntime<*>): DockerOutputCapture? {
    // 如果 Services 里的部署日志标签页已经打开，它才是这份流的正常消费者；
    // 两个消费者会各拿到一部分输出，所以此时不抢，宁可只有 exit code。
    if (uiOwnsDeploymentLog(deferred)) return null
    return runCatching { DockerOutputCapture(deferred.pipe.terminalOutput) }.getOrNull()
}

private val OSC8_ESCAPE = Regex("\\u001B\\]8;;[^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\)")
private val CSI_ESCAPE = Regex("\\u001B\\[[0-9;?]*[ -/]*[@-~]")
private val STRAY_OSC8 = Regex("]8;;\\S*")

/** 去掉部署输出里的终端控制序列（含 ANSI 颜色 / OSC 8 超链接）。 */
private fun stripTerminalControls(raw: String?): String {
    val withoutOsc = (raw ?: "")
        .replace(OSC8_ESCAPE, "")
        .replace(CSI_ESCAPE, "")
        .replace(STRAY_OSC8, "")
    return withoutOsc
        // 只按换行切行；`\r` 是同一行内的进度刷新，取最后一个 `\r` 之后的内容。
        .split('\n')
        .joinToString("\n") { it.substringAfterLast('\r') }
        .trim()
}

/** 失败时返回的部署输出末尾；空输出视为“没拿到”。 */
internal fun dockerOutputTail(raw: String?, maxChars: Int = 4_000, maxLines: Int = 40): String? {
    val text = stripTerminalControls(raw)
    if (text.isBlank()) return null
    val lines = text.lines().filter { it.isNotBlank() }.takeLast(maxLines)
    val joined = lines.joinToString("\n")
    return if (joined.length <= maxChars) joined else "…\n" + joined.takeLast(maxChars)
}

internal fun dockerFailureText(raw: String?, name: String): String {
    val withoutOsc = stripTerminalControls(raw).ifBlank { "unknown error" }
    val registryIssue = withoutOsc.contains("registry", ignoreCase = true) &&
        (withoutOsc.contains("denied", ignoreCase = true) || withoutOsc.contains("Status 500", ignoreCase = true))
    val nameConflict = withoutOsc.contains("allocating new name", ignoreCase = true) ||
        withoutOsc.contains("Conflict. The container name", ignoreCase = true)
    val hint = buildString {
        if (registryIssue) append(" (check that the image tag exists and the registry is logged in)")
        if (nameConflict) {
            append(
                " (a previous recreate left temporary containers named `<12-hex>_<container>`; " +
                    "remove them before retrying, e.g. `docker ps -a | grep '<hash>_'` then `docker rm -f`.)",
            )
        }
    }
    return withoutOsc + hint
}
