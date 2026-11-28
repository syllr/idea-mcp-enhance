package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.openapi.project.Project
import com.intellij.ssh.config.unified.SshConfigManager

/**
 * SSH 配置的读取：只碰平台 API（`SshConfigManager` / `RemoteCredentials`），不依赖
 * webDeployment。`get_project_context` 和 `sync_deployments` 都从这里拿 SSH 事实。
 *
 * 读取**不抛错**：配置不完整是用户要在 IDE 里修的东西，不是插件崩了。缺 host / 缺凭据的
 * 条目进 `problems`，其余条目照常返回 —— 调用方（探活 + 数据通道）才能区分「项目没开」
 * 和「某台机器配置不全」。
 */

/** 一次 SSH 配置读取的结果：能用的 + 要用户去修的。 */
internal data class SshServersResult(
    val servers: List<DeploymentServerCredentials>,
    val problems: List<ContextProblem>,
)

/**
 * 本项目视角下的全部 SSH 配置 + 连接凭据。
 *
 * 凭据来自平台，不碰 PasswordSafe 的具体实现：`SshConfig.copyToCredentials(AuthData)`
 * 会把 PasswordSafe 里的密码 / 私钥口令填进 `RemoteCredentials`。
 *
 * SSH 配置本身就是服务器：没被任何 deployment 引用也照样返回。
 */
internal fun sshServersWithCredentials(project: Project): SshServersResult {
    val configs = runCatching { SshConfigManager.getInstance(project).configs }.getOrNull().orEmpty()
    val problems = mutableListOf<ContextProblem>()
    val servers = configs.mapNotNull { config ->
        val name = config.name.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val credentials = runCatching {
            config.copyToCredentials(config.authDataFromForPasswordSafe)
        }.getOrNull()
        if (credentials == null) {
            problems += ContextProblem(
                "ssh_credentials_unreadable",
                name,
                "无法读取凭据；在 IDE 的 SSH Configurations 里重新填一次密码 / 私钥。",
            )
            return@mapNotNull null
        }

        val host = credentials.host.takeIf { it.isNotBlank() }
        if (host == null) {
            problems += ContextProblem(
                "ssh_host_missing",
                name,
                "没有配置 host；这条 SSH 配置不可用。",
            )
            return@mapNotNull null
        }

        val authType = runCatching { config.authType.name }.getOrNull() ?: "UNKNOWN"
        val password = credentials.password?.takeIf { it.isNotBlank() }
        val privateKeyPath = credentials.privateKeyFile
            .takeIf { it.isNotBlank() }
            ?.let { expandPathMacros(it, project.basePath) }
        credentialIssueOf(authType, password, privateKeyPath)?.let { issue ->
            problems += ContextProblem("ssh_config_incomplete", name, issue)
        }

        DeploymentServerCredentials(
            name = name,
            host = host,
            port = credentials.port,
            username = credentials.userName.orEmpty(),
            authType = authType,
            password = password,
            passphrase = credentials.passphrase?.takeIf { it.isNotBlank() },
            privateKeyPath = privateKeyPath,
        )
    }
    return SshServersResult(servers, problems)
}

/**
 * 认证方式要求的字段是空的 → 这条 SSH 配置连不上。
 *
 * 最常见的原因是 IDE 里引用的密码没有保存到 PasswordSafe，或者私钥路径被删。
 */
internal fun credentialIssueOf(authType: String, password: String?, privateKeyPath: String?): String? =
    when (authType) {
        "PASSWORD" -> if (password == null) {
            "authType=PASSWORD 但没有读到密码 —— IDE 里这条 SSH 配置可能没有保存密码"
        } else {
            null
        }

        "KEY_PAIR" -> if (privateKeyPath == null) "authType=KEY_PAIR 但没有私钥路径" else null
        "OPEN_SSH" -> null
        else -> "无法识别的 authType=$authType"
    }

/**
 * IDE 里的 SSH 配置不完整（缺 host / 缺凭据）。
 *
 * 单独一个类型是为了让工具把它转成**可读的配置错误**，而不是 `internal_error`：
 * 这是用户要去 IDE 里修的东西，不是插件崩了。
 */
internal class DeploymentConfigException(message: String) : RuntimeException(message)

/** JetBrains 的路径宏：`$USER_HOME$` / `$PROJECT_DIR$`（含 `${...}` 写法）换成真实目录。 */
internal fun expandPathMacros(path: String, projectBasePath: String?): String {
    val home = System.getProperty("user.home").orEmpty()
    var result = path
        .replace("\$USER_HOME\$", home)
        .replace("\${USER_HOME}", home)
    if (!projectBasePath.isNullOrBlank()) {
        val normalized = projectBasePath.replace('\\', '/')
        result = result
            .replace("\$PROJECT_DIR\$", normalized)
            .replace("\${PROJECT_DIR}", normalized)
    }
    return result
}
