package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpToolCategory
import com.intellij.mcpserver.McpToolDescriptor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `get_project_context` 的对外契约。
 *
 * 一次返回「这个 IDE 项目现在是什么」：项目路径、SDK 环境、SSH 配置与凭据、
 * Deployment 映射、配置问题。调用方（`opencode-idea`）只监听这一个数据通道。
 *
 * **无状态**：没有 `since` / `unchanged` / `revision`，每次都是全量。调用方靠
 * 「内容没变就不写盘」保持幂等，不靠版本号。
 *
 * 输出 schema 必须和 `SessionContextModels` 的 `toJson()` 逐字段对齐。
 */

/** 工具分组。`alwaysIncluded=false`：不进模型可见的默认工具表。 */
internal val SESSION_CONTEXT_CATEGORY = McpToolCategory(
    "Session Context",
    "com.shenyuanlaolarou.ideamcpenhance.mcp.SessionContext",
    false,
    false,
    null,
    "Project environment, SSH configurations and deployment mappings.",
)

internal const val GET_PROJECT_CONTEXT_TOOL_NAME = "get_project_context"

/** 一条 SSH 配置 + 凭据。凭据字段只在 `structuredContent` 里，摘要文本绝不打印。 */
private val SSH_CREDENTIALS_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("description", JsonPrimitive("One SSH configuration with the credentials needed to open a session."))
    put(
        "properties",
        properties(
            "name" to property("string", "SSH configuration name; the OpenCode plugin keys servers by this."),
            "host" to property("string", "Host name or IP."),
            "port" to property("integer", "SSH port."),
            "username" to property("string", "SSH user name."),
            "authType" to property(
                "string",
                "PASSWORD, KEY_PAIR or OPEN_SSH. PASSWORD uses `password`, KEY_PAIR uses " +
                    "`privateKeyPath` (+ `passphrase`), OPEN_SSH relies on ~/.ssh/config.",
            ),
            "password" to nullableProperty("string", "Password; present only for authType=PASSWORD."),
            "passphrase" to nullableProperty("string", "Private-key passphrase; present only when the key needs one."),
            "privateKeyPath" to nullableProperty(
                "string",
                "Absolute private-key path; present only for authType=KEY_PAIR.",
            ),
        ),
    )
    put(
        "required",
        buildJsonArray {
            listOf(
                "name", "host", "port", "username", "authType",
                "password", "passphrase", "privateKeyPath",
            ).forEach { add(JsonPrimitive(it)) }
        },
    )
}

/** 一条 IDE Deployment 映射，路径是作者写法（相对 localPath / 远端绝对）。 */
private val DEPLOYMENT_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put("description", JsonPrimitive("One deployment mapping from the IDE's Deployment panel."))
    put(
        "properties",
        properties(
            "name" to property("string", "Deployment name; globally unique across servers."),
            "server" to property("string", "SSH configuration name this deployment uses."),
            "localPath" to property(
                "string",
                "Local directory relative to the project root, `/` separated. Absolute and flagged " +
                    "with `outsideProject` when it is not inside the project.",
            ),
            "deployPath" to property("string", "Absolute remote directory, `/` prefixed."),
            "exclude" to arrayOf(
                property("string", "Path prefix or exact file relative to `localPath`; no wildcards."),
                "Paths that must not be transferred.",
            ),
            "outsideProject" to property("boolean", "True when `localPath` is outside the project root."),
        ),
    )
    put(
        "required",
        buildJsonArray {
            listOf("name", "server", "localPath", "deployPath", "exclude").forEach { add(JsonPrimitive(it)) }
        },
    )
}

/** 一条配置问题：`code` 分类，`message` 给人看。 */
private val PROBLEM_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put(
        "properties",
        properties(
            "code" to property("string", "Machine-readable problem code, e.g. ssh_config_incomplete."),
            "subject" to nullableProperty("string", "Server or deployment name the problem belongs to."),
            "message" to property("string", "Human-readable explanation."),
        ),
    )
    put("required", buildJsonArray { listOf("code", "subject", "message").forEach { add(JsonPrimitive(it)) } })
}

/** `env` 的嵌套 schema：和 `ProjectEnv.toJson()` 一一对应。 */
private val PROJECT_ENV_SCHEMA: JsonObject = buildJsonObject {
    put("type", JsonPrimitive("object"))
    put(
        "properties",
        properties(
            "PATH" to property(
                "string",
                "Directories contributed by the project SDKs, joined with the platform path separator. " +
                    "Contains no system PATH entries.",
            ),
            "variables" to buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "description",
                    JsonPrimitive("Scalar variables contributed by the providers, e.g. GOROOT, GOPATH, VIRTUAL_ENV."),
                )
                put("additionalProperties", buildJsonObject { put("type", JsonPrimitive("string")) })
            },
        ),
    )
    put("required", buildJsonArray { listOf("PATH", "variables").forEach { add(JsonPrimitive(it)) } })
}

private val PROJECT_CONTEXT_OUTPUT_PROPERTIES: JsonObject = properties(
    "projectPath" to property("string", "Absolute path of the IDE project this snapshot belongs to."),
    "env" to PROJECT_ENV_SCHEMA,
    "servers" to arrayOf(SSH_CREDENTIALS_SCHEMA, "Every SSH configuration usable from this project."),
    "deployments" to arrayOf(DEPLOYMENT_SCHEMA, "Every deployment mapping configured in the IDE."),
    "problems" to arrayOf(PROBLEM_SCHEMA, "Configuration problems the user has to fix in the IDE."),
)

internal val getProjectContextDescriptor = McpToolDescriptor(
    GET_PROJECT_CONTEXT_TOOL_NAME,
    "Get Project Context",
    """
    Return everything this IDE session knows about the project, in one call.

    This is a data channel for the OpenCode plugin, not a task tool: the plugin probes it when an
    IDE session connects, then polls it on a timer. It never runs a command, never edits a file.

    The reply contains:

    - `projectPath` — which project the IDE has open, so the caller can tell a same-directory match
      apart from "a parent directory happens to be open";
    - `env` — the PATH entries and scalar variables contributed by the project's configured SDKs.
      `PATH` deliberately excludes the IDE process's own PATH;
    - `servers` — SSH configurations with credentials, for running commands over SSH;
    - `deployments` — the path mappings and excluded paths configured in the IDE's Deployment panel;
    - `problems` — incomplete SSH configurations, invalid deployment paths, and a missing
      Deployment plugin. A problem never fails the call: the rest of the snapshot is still returned,
      so "the project is not open" and "one server is misconfigured" stay distinguishable.

    Every call returns the full snapshot; there is no `since` / `revision` state on either side.
    The caller keeps the merge idempotent by skipping writes when the serialized content is
    unchanged.

    Never print the credential fields anywhere they could reach a model or a log.
    """.trimIndent(),
    "Return the project environment, SSH configurations and deployment mappings.",
    SESSION_CONTEXT_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.get_project_context",
    schema(
        properties = properties("projectPath" to projectPathProperty()),
    ),
    schema(
        properties = PROJECT_CONTEXT_OUTPUT_PROPERTIES,
        required = setOf("projectPath", "env", "servers", "deployments", "problems"),
    ),
    annotations(readOnly = true, destructive = false, idempotent = true, openWorld = false),
)
