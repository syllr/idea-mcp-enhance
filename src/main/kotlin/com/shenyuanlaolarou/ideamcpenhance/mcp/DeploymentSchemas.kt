package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpToolCategory
import com.intellij.mcpserver.McpToolDescriptor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `sync_deployments` 的对外契约（hosts.json → IDE）。
 *
 * 读半边（SSH 配置、Deployment 映射）在 `SessionContextSchemas` 里，由
 * `get_project_context` 一次返回。
 *
 * 输出 schema 必须和 `DeploymentModels` 里 `toJson()` 逐字段对齐 —— 两边漂移会让严格客户端
 * 在一个完全正常的返回上校验失败。
 */

/** 工具分组。`alwaysIncluded=false`：不勾选也能被主动选用，不污染默认工具列表。 */
internal val DEPLOYMENT_CATEGORY = McpToolCategory(
    "Deployment",
    "com.shenyuanlaolarou.ideamcpenhance.mcp.Deployment",
    false,
    false,
    null,
    "Deployment mappings and transfer.",
)

internal const val SYNC_DEPLOYMENTS_TOOL_NAME = "sync_deployments"

private val DEPLOYMENT_SYNC_ITEM_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("description", JsonPrimitive("One deployment from hosts.json to create or update in the IDE."))
    put(
        "properties",
        properties(
            "name" to property("string", "Deployment name; the WebServer entry in the IDE's Deployment list."),
            "localPath" to property("string", "Local directory relative to the project root, using `/` only."),
            "deployPath" to property("string", "Absolute remote directory, must start with `/`: `/srv/app` on Linux/macOS, `/C:/app` on Windows."),
            "exclude" to arrayOf(
                property(
                    "string",
                    "Path relative to localPath, or an exact file; no `*` / `?` wildcards. " +
                        "Not recursive: list every nested directory separately (e.g. `node_modules` " +
                        "and `apps/web/node_modules`).",
                ),
                "Paths that must not be transferred.",
            ),
        ),
    )
    put(
        "required",
        buildJsonArray {
            listOf("name", "localPath", "deployPath", "exclude").forEach { add(JsonPrimitive(it)) }
        },
    )
}

internal val syncDeploymentsDescriptor = McpToolDescriptor(
    SYNC_DEPLOYMENTS_TOOL_NAME,
    "Sync Deployments To IDE",
    """
    Create or update the IDE's Deployment entries from the plugin's `hosts.json`.

    For every item this writes: the WebServer (named after the deployment), its single path mapping
    (`localPath` → `deployPath`) and its excluded paths. The WebServer must use the SSH
    configuration named by `server`.

    A deployment with the same name that is currently bound to another SSH configuration is moved
    to `server` — hosts.json is the authoring source, the IDE is the executor.

    Only create/update. A deployment that exists in the IDE but is absent from the request is
    reported as `orphaned` and is never deleted.

    `exclude` accepts paths relative to `localPath` and exact file paths only; patterns with `*` or
    `?` are rejected. Matching is literal and **not recursive**: list every nested directory
    separately (`node_modules`, `apps/web/node_modules`, ...).
    """.trimIndent(),
    "Apply the client's deployment settings to the IDE.",
    DEPLOYMENT_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.sync_deployments",
    schema(
        properties = properties(
            "projectPath" to projectPathProperty(),
            "server" to property("string", "SSH configuration name the deployments must use."),
            "deployments" to arrayOf(DEPLOYMENT_SYNC_ITEM_SCHEMA, "Deployments to create or update."),
        ),
        required = setOf("server", "deployments"),
    ),
    schema(
        properties = properties(
            "created" to arrayOf(property("string", "Deployment names created in the IDE.")),
            "updated" to arrayOf(property("string", "Deployment names whose mapping or excludes changed.")),
            "unchanged" to arrayOf(property("string", "Deployment names already up to date.")),
            "orphaned" to arrayOf(
                property("string", "Deployments present in the IDE but absent from the request; not deleted."),
            ),
        ),
        required = setOf("created", "updated", "unchanged", "orphaned"),
    ),
    annotations(readOnly = false, destructive = false, idempotent = true, openWorld = false),
)
