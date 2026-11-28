package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpToolDescriptor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 上传 / 下载工具的对外契约。
 *
 * 传输本身仍由 IDE 的 File Transfer 任务执行；这里负责「同一 deployment 单飞」、等它结束
 * （同步返回），以及结束时给出文件数与失败数。
 */

internal const val UPLOAD_DEPLOYMENT_TOOL_NAME = "upload_deployment"
internal const val DOWNLOAD_DEPLOYMENT_TOOL_NAME = "download_deployment"

internal fun TransferReport.toJson(): JsonObject = buildJsonObject {
    put("triggered", triggered)
    put("state", state.id)
    put("deployment", deployment)
    server?.let { put("server", it) }
    localPath?.let { put("localPath", it) }
    deployPath?.let { put("deployPath", it) }
    files?.let { put("files", it) }
    failed?.let { put("failed", it) }
    durationMs?.let { put("durationMs", it) }
    error?.let { put("error", it) }
    replacedTransferId?.let { put("replacedTransferID", it) }
}

private val TRANSFER_INPUT = properties(
    "projectPath" to projectPathProperty(),
    "deployment" to property("string", "Deployment name from the IDE's Deployment panel / `get_project_context`."),
    "force" to property(
        "boolean",
        "When a transfer for this deployment is already running: `true` cancels it and starts a new one " +
            "(later call replaces the earlier). Default `false` waits for the running transfer to finish, " +
            "then uploads again.",
    ),
)

private val TRANSFER_OUTPUT = properties(
    "triggered" to property("boolean", "True when this call started an IDE transfer."),
    "state" to property(
        "string",
        "Final state of the transfer: `DONE`, `FAILED`, `CANCELLED`, or `TRIGGERED` when this IDE build " +
            "cannot observe the task.",
    ),
    "deployment" to property("string", "Deployment name of this transfer."),
    "server" to property("string", "SSH configuration the deployment uses."),
    "localPath" to property("string", "Local directory of the deployment, as configured in the IDE."),
    "deployPath" to property("string", "Remote root directory of the deployment, as configured in the IDE."),
    "files" to property("integer", "Files processed by the finished IDE task."),
    "failed" to property("integer", "Files that failed in the finished IDE task; non-zero means a partial upload."),
    "durationMs" to property("integer", "Wall-clock duration of the finished transfer."),
    "error" to property("string", "Why the transfer could not be started or finished, when known."),
    "replacedTransferID" to property(
        "string",
        "Only with `force: true`: the transfer that was stopped first (cancelled, or it finished during the call).",
    ),
)

internal val uploadDeploymentDescriptor = McpToolDescriptor(
    UPLOAD_DEPLOYMENT_TOOL_NAME,
    "Upload Deployment",
    """
    Upload one deployment through the IDE's own "Upload to..." and wait until the transfer finishes.

    This call is synchronous. It returns only after the IDE task ends (`state` is `DONE`, `FAILED` or
    `CANCELLED`) with the processed / failed file counts. Check `state` before using the uploaded
    files; `FAILED` means the tree is only partially uploaded.

    This tool **only transfers files** — it does not build images or restart containers. If the
    project ships code through a docker-deploy compose configuration (services with a `build:`
    section), do not upload and build on the host yourself: use
    `run_docker({ runConfig, services, build: true })`, which syncs the compose build context and
    builds it.

    Only one upload per deployment can run at a time. If one is already running (started by this
    tool, by the IDE menu or by auto-upload), this call waits for it to finish and then uploads
    again, so the changes made before this call are included. Pass `force: true` to cancel the
    running transfer instead and start immediately — the later call replaces the earlier one.
    Cancelling waits for the old task to actually stop, so two transfers never write the same tree
    at the same time.

    The IDE decides which files to transfer from its deployment cache (unchanged files are normally
    skipped; the speculative upload mode may re-send them), and the deployment's Excluded Paths are
    applied by the IDE. Target-side extra files are never deleted.

    The remote root folder must already exist; this tool creates missing subdirectories below it,
    but never the root itself. The deployment must already exist in the IDE's Deployment panel —
    `get_project_context` lists the current ones, and `sync_deployments` creates or updates them.
    """.trimIndent(),
    "Upload one deployment and wait for the transfer to finish (single-flight per deployment).",
    SESSION_CONTEXT_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.upload_deployment",
    schema(properties = TRANSFER_INPUT, required = setOf("deployment")),
    schema(
        properties = TRANSFER_OUTPUT,
        required = setOf("triggered", "state", "deployment"),
    ),
    annotations(readOnly = false, destructive = false, idempotent = false, openWorld = false),
)

internal val downloadDeploymentDescriptor = McpToolDescriptor(
    DOWNLOAD_DEPLOYMENT_TOOL_NAME,
    "Download Deployment",
    """
    Download one deployment through the IDE's own "Download from..." and wait until the transfer finishes.

    This call is synchronous: it returns only after the IDE task ends (`DONE` / `FAILED` / `CANCELLED`)
    with the processed / failed file counts. Only one download per deployment can run at a time; if
    one is running, this call waits for it to finish and then downloads again. `force: true` cancels
    the running download instead and starts this one.

    The IDE decides which files to transfer from its deployment cache (unchanged files are normally
    skipped; the speculative upload mode may re-send them). Local extra files are never deleted. The
    local target directory must already exist.

    The deployment must already exist in the IDE's Deployment panel — `get_project_context`
    lists the current ones, and `sync_deployments` creates or updates them.
    """.trimIndent(),
    "Download one deployment and wait for the transfer to finish (single-flight per deployment).",
    SESSION_CONTEXT_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.download_deployment",
    schema(properties = TRANSFER_INPUT, required = setOf("deployment")),
    schema(
        properties = TRANSFER_OUTPUT,
        required = setOf("triggered", "state", "deployment"),
    ),
    annotations(readOnly = false, destructive = false, idempotent = false, openWorld = false),
)
