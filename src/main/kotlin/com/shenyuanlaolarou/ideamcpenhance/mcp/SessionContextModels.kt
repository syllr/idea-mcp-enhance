package com.shenyuanlaolarou.ideamcpenhance.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * `get_project_context` 的纯数据层。
 *
 * 这个工具是 **OpenCode 的数据通道**，不进模型可见的工具表。它**每次都返回全量**，
 * 不保留任何服务端状态，调用方也不需要维护上次的结果：
 *
 * - `projectPath`：这个 IDE 项目是哪个（调用方据此判断"是不是同一个目录"）；
 * - `env`：项目 SDK 贡献的 PATH / variables（`shell.hook("create.before")` 注入用）；
 * - `servers`：SSH 配置 + 凭据（`remote_shell` 用）；
 * - `deployments`：IDE Deployment 面板里的映射（上传 / 下载 / 对账用）；
 * - `problems`：配置问题（探活不能因为某条配置不全就失败）。
 *
 * 重复调用得到的字节完全一样时，调用方靠「内容没变就不写盘」保持幂等 —— 不靠版本号。
 */

/** 一条配置问题：`code` 给调用方分类，`message` 给人看。 */
internal data class ContextProblem(
    val code: String,
    /** server 名 / deployment 名；与具体条目无关时为 null。 */
    val subject: String?,
    val message: String,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("code", code)
        put("subject", subject)
        put("message", message)
    }
}

/**
 * IDE Deployment 面板里的一条 mapping，路径已经归一成**作者写法**：
 *
 * - `localPath` 相对项目根、`/` 分隔；不在项目根下时保留绝对路径并置 `outsideProject`；
 * - `deployPath` 远端绝对路径；
 * - `exclude` 相对 `localPath` 的路径前缀；不递归，嵌套目录单独写。
 *
 * 这个形状和 `hosts.json`、`sync_deployments` 的入参一致，对账就是一次集合比较。
 */
internal data class ContextDeployment(
    val name: String,
    val server: String,
    val localPath: String,
    val deployPath: String,
    val exclude: List<String>,
    val outsideProject: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("server", server)
        put("localPath", localPath)
        put("deployPath", deployPath)
        putJsonArray("exclude") { exclude.forEach { add(JsonPrimitive(it)) } }
        if (outsideProject) put("outsideProject", true)
    }
}

/**
 * IDE 侧贡献的 deployment 快照。
 *
 * 单独一个类型是为了让 core 不 import webDeployment：`DeploymentContextLoader` 在
 * deployment.xml 那一层通过反射产出它，webDeployment 缺失时 core 拿到空快照 + 一条 problem。
 */
internal data class DeploymentSnapshot(
    val deployments: List<ContextDeployment> = emptyList(),
    val problems: List<ContextProblem> = emptyList(),
)

/** `get_project_context` 的完整返回。 */
internal data class ProjectContextReport(
    val projectPath: String,
    val env: ProjectEnv,
    val servers: List<DeploymentServerCredentials>,
    val deployments: List<ContextDeployment>,
    val problems: List<ContextProblem>,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("projectPath", projectPath)
        put("env", env.toJson())
        putJsonArray("servers") { servers.forEach { add(it.toJson()) } }
        putJsonArray("deployments") { deployments.forEach { add(it.toJson()) } }
        putJsonArray("problems") { problems.forEach { add(it.toJson()) } }
    }

}
