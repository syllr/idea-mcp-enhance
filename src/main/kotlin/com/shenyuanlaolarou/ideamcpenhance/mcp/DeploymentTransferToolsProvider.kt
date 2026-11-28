package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolsProvider
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 上传 / 下载工具：触发 IDE 自己的 Deployment 传输，并**等它结束**再返回。
 *
 * 同一 deployment 同一方向单飞：已有传输在跑时，默认等它传完再传本次的；`force: true`
 * 则先取消旧的、等它停下，再起新的。
 *
 * 注册在 `deployment.xml`（webDeployment 存在时才加载）。
 */
class DeploymentTransferToolsProvider : McpToolsProvider {

    override fun getTools(): List<McpTool> {
        // 提前订阅 IDE 的任务生命周期：这样用户手动上传 / 自动上传也会被算作「在跑」。
        DeploymentTransferTracker.ensureStarted()
        return listOf(UploadDeploymentTool(), DownloadDeploymentTool())
    }
}

private class UploadDeploymentTool : BaseDeploymentTool() {

    override val descriptor: McpToolDescriptor = uploadDeploymentDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult =
        trigger(arguments, UPLOAD_DEPLOYMENT_TOOL_NAME, upload = true)
}

private class DownloadDeploymentTool : BaseDeploymentTool() {

    override val descriptor: McpToolDescriptor = downloadDeploymentDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult =
        trigger(arguments, DOWNLOAD_DEPLOYMENT_TOOL_NAME, upload = false)
}

/** 两个工具只差一个方向，参数解析和返回体完全一样。 */
private suspend fun BaseDeploymentTool.trigger(
    arguments: JsonObject,
    toolName: String,
    upload: Boolean,
): McpToolCallResult {
    val project = currentProject() ?: return McpToolCallResult.error(
        "$toolName: no project is bound to this MCP session.",
        null,
    )
    val deployment = arguments["deployment"]?.jsonPrimitive?.content?.trim().orEmpty()
    if (deployment.isEmpty()) return invalidArgument("deployment 不能为空。")
    val force = arguments["force"]?.jsonPrimitive?.booleanOrNull ?: false

    DeploymentTransferTracker.ensureStarted()
    if (force && !DeploymentTransferTracker.available) {
        return invalidArgument(
            "force is not supported in this IDE build (the transfer lifecycle is not observable). " +
                "Call $toolName without force; check the File Transfer panel before retriggering.",
        )
    }

    val start = if (upload) {
        DeploymentTransfer.upload(project, deployment, force)
    } else {
        DeploymentTransfer.download(project, deployment, force)
    }
    return result(start.toReport(), upload)
}

private fun result(report: TransferReport, upload: Boolean): McpToolCallResult {
    val verb = if (upload) "upload" else "download"
    val state = when (report.state) {
        TransferState.TRIGGERED ->
            "TRIGGERED (this IDE build cannot observe the task; its result is only in the File Transfer panel)"
        TransferState.RUNNING ->
            "STILL RUNNING — the IDE task has not finished yet; check the File Transfer panel."
        TransferState.DONE -> "DONE" + summary(report)
        TransferState.FAILED -> "FAILED" + summary(report)
        TransferState.CANCELLED -> "CANCELLED" + summary(report)
    }
    val lines = buildList {
        add("[$verb] ${report.deployment}" + (report.server?.let { " @ $it" } ?: ""))
        if (report.localPath != null && report.deployPath != null) {
            add("  ${report.localPath} -> ${report.deployPath}")
        }
        report.replacedTransferId?.let { add("  replaced $it (the previous transfer was stopped first)") }
        add("  $state")
        if (upload) {
            // 最常见的误用：以为部署缺文件，先 upload 再自己 build。结果里直接给出正确入口。
            add(
                "  files only; for a docker-deploy code release use " +
                    "run_docker({ runConfig, services?, build: true }) — it syncs the compose context and builds.",
            )
        }
        report.error?.let { add("  error: $it") }
    }
    return McpToolCallResult.text(lines.joinToString("\n"), report.toJson())
}

private fun summary(report: TransferReport): String = buildList {
    report.files?.let { add("$it file(s)") }
    report.failed?.takeIf { it > 0 }?.let { add("$it failed") }
    report.durationMs?.let { add(formatDuration(it)) }
}.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = " (", postfix = ")").orEmpty()

private fun formatDuration(ms: Long): String {
    val seconds = ms / 1000
    return when {
        seconds < 60 -> "${seconds}s"
        else -> "${seconds / 60}m ${seconds % 60}s"
    }
}
