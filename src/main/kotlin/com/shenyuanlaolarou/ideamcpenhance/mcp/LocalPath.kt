package com.shenyuanlaolarou.ideamcpenhance.mcp

import java.nio.file.Path

/**
 * 项目内路径（`localPath`）：必须是相对项目根目录的路径。
 *
 * 判定**不能用 `Path.isAbsolute`** —— 它按本机文件系统的语义算：Windows 上 `/srv/app`
 * 不算绝对路径，macOS 上 `C:\app` 也不算。而 `hosts.json` 跟着仓库走，会被 Windows /
 * macOS / Linux 三种机器读到，所以这里按「三种平台的绝对写法」逐个排除：
 * POSIX 根 `/x`、Windows 盘符 `C:x`、UNC 共享 `\\server\share`、家目录 `~`。
 * 分隔符只认 `/`：`src\app` 直接报错，不做兼容 —— 仓库里只存一种写法。
 */
internal fun requireRelativeLocalPath(name: String, localPath: String) {
    val path = localPath.trim()
    if (path.contains('\\')) {
        throw DeploymentConfigException(
            "deployment \"$name\" 的 localPath 必须使用 \"/\"，不能用 \"\\\"：$localPath",
        )
    }
    if (path.startsWith("/") || WINDOWS_DRIVE.containsMatchIn(path)) {
        throw DeploymentConfigException(
            "deployment \"$name\" 的 localPath 必须是相对项目根目录的路径，不能是绝对路径：$localPath",
        )
    }
    if (path == "~" || path.startsWith("~/")) {
        throw DeploymentConfigException(
            "deployment \"$name\" 的 localPath 必须是相对项目根目录的路径，不能用 ~ 表示家目录：$localPath",
        )
    }
    if (path.split('/').contains("..")) {
        throw DeploymentConfigException(
            "deployment \"$name\" 的 localPath 不能包含 \"..\"，必须落在项目根目录内：$localPath",
        )
    }
}

/**
 * 远端 `deployPath` 必须是绝对路径（`/` 开头）。
 *
 * 部署机可以是 Linux、macOS 或 Windows，和本机是什么系统无关，所以不能用 `Path.isAbsolute`：
 * Windows 上 `/srv/app` 会被判成「相对于当前盘符」，合法配置会被误杀。
 *
 * Windows 部署机写 `/C:/app`，不是 `C:/app`：IDEA 的 Deployment（commons-vfs2）只把 `/` 开头
 * 当绝对路径，`C:/app` 会被当成相对路径拼到家目录后面；而 OpenSSH for Windows 的 sftp-server
 * 对 `/C:/app` 与 `C:/app` 等价。相对路径则会被 SFTP 当成 SSH 用户的家目录。
 */
internal fun requireAbsoluteDeployPath(name: String, deployPath: String) {
    requireAbsoluteRemotePath("deployment \"$name\" 的 deployPath", deployPath)
}

/**
 * 远端路径（deployPath / workingDirectory）的统一规则：`/` 开头、`/` 分隔、不含 `..`。
 */
internal fun requireAbsoluteRemotePath(label: String, value: String) {
    val path = value.trim()
    if (!path.startsWith("/")) {
        throw DeploymentConfigException("$label 必须是远端绝对路径（以 / 开头；Windows 部署机写 /C:/app）：$value")
    }
    if (path.contains('\\')) {
        throw DeploymentConfigException("$label 只能用 / 分隔（Windows 部署机写 /C:/app）：$value")
    }
    // 盘符根（`/C:/`、`/C:`）和 `/` 一样是根目录，不能作为部署目标。
    if (path == "/" || WINDOWS_DRIVE_ROOT.matches(path) || path.split('/').contains("..")) {
        throw DeploymentConfigException("$label 不能是根目录，也不能包含 \"..\"：$value")
    }
}

/**
 * 相对路径按项目根解析成绝对路径；已经是绝对路径的原样返回。
 *
 * 只给内部写 IDE Deployment / 读本地文件用，不改变 hosts.json 里存的值。
 */
internal fun resolveLocalPath(basePath: String?, localPath: String): String {
    val path = Path.of(localPath.trim())
    if (path.isAbsolute) return path.normalize().toString()
    if (basePath.isNullOrBlank()) {
        throw DeploymentConfigException("项目没有 basePath，无法解析相对路径：$localPath")
    }
    return Path.of(basePath).resolve(path).normalize().toString()
}

/** Windows 盘符（`C:` / `C:/...`）——三种平台里只有 Windows 认，但它一定不是项目内相对路径。 */
private val WINDOWS_DRIVE = Regex("^[A-Za-z]:")

/** `C:/...` 形式的 Windows 绝对路径（未补前导 `/`）。 */
private val WINDOWS_ABSOLUTE_SLASH = Regex("^[A-Za-z]:/")
private val WINDOWS_DRIVE_ROOT = Regex("^/?[A-Za-z]:/?$")
private val WINDOWS_DRIVE_ROOT_SEGMENT = Regex("^/?[A-Za-z]:$")
private val WINDOWS_DRIVE_SEGMENT = Regex("^[A-Za-z]:$")
private val MULTI_SLASH = Regex("/{2,}")

/** 远端路径归一：反斜杠转 `/`，Windows 盘符补前导 `/`。 */
private fun normalizeRemoteValue(value: String): String {
    val slash = value.trim().replace('\\', '/')
    return when {
        slash.isEmpty() -> ""
        WINDOWS_ABSOLUTE_SLASH.containsMatchIn(slash) -> "/$slash"
        else -> slash
    }
}

/** `rootFolder` + mapping 的相对路径 → 远端绝对路径（报告与 Deployment 读取共用）。 */
internal fun joinRemotePath(rootFolder: String, relative: String): String {
    val root = normalizeRemoteValue(rootFolder).trimEnd('/')
    val path = normalizeRemoteValue(relative)
    return when {
        path.isEmpty() || path == "/" -> root.ifEmpty { "/" }
        root.isEmpty() || root == "/" -> path
        else -> "$root/${path.trimStart('/')}"
    }
}

/**
 * 远端路径归一化：去掉首尾空白、折叠重复的 `/`、去掉尾部 `/`（根 `/` 已在校验里拒绝）。
 *
 * hosts.json 里 `/srv/app//` 与 `/srv/app/` 是同一个目标，不应因为写法不同被判成 `updated`。
 */
internal fun normalizeRemotePath(value: String): String {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return trimmed
    // UNC 原样返回，交给 requireAbsoluteRemotePath 拒绝。
    if (trimmed.startsWith("//")) return trimmed
    val collapsed = MULTI_SLASH.replace(trimmed, "/")
    val absolute = collapsed.startsWith("/")
    // `.` 段等价于不存在：`/srv/./app` 与 `/srv/app` 必须被当成同一个目标。
    val parts = collapsed.split('/').filter { it.isNotEmpty() && it != "." }
    var normalized = (if (absolute) "/" else "") + parts.joinToString("/")
    if (normalized.isEmpty()) normalized = if (absolute) "/" else ""
    // 盘符根本身（`/C:`）补成 `/C:/`，交给 requireAbsoluteRemotePath 按根目录拒绝。
    if (WINDOWS_DRIVE_ROOT_SEGMENT.matches(normalized)) normalized = "/${normalized.trim('/')}/"
    return normalized
}

/**
 * `exclude` 的合法条目：相对 `localPath` 的路径前缀或精确文件；不递归，嵌套目录单独写。
 *
 * 与 deployment 的 `deployPath` 同口径：只认 `/` 分隔、不允许 `..`、不认通配符；
 * 也不允许绝对路径 —— IDE 的 Excluded Paths 虽然是本地绝对路径，但那是内部展开后的值，
 * 作者写进 hosts.json 的必须是相对条目，否则同一条配置换台电脑就会指到别的目录。
 */
internal fun requireValidExcludes(name: String, excludes: List<String>) {
    for (entry in excludes) {
        val path = entry.trim()
        val label = "deployment \"$name\" 的 exclude \"$entry\""
        if (path.isEmpty()) {
            throw DeploymentConfigException("$label 不能是空字符串。")
        }
        if (path.contains('\\')) {
            throw DeploymentConfigException("$label 只能用 / 分隔。")
        }
        if (path.startsWith("/") || WINDOWS_DRIVE.containsMatchIn(path)) {
            throw DeploymentConfigException("$label 不能是绝对路径，必须相对 localPath。")
        }
        if (path.split('/').contains("..")) {
            throw DeploymentConfigException("$label 不能包含 \"..\"。")
        }
        if (path.contains('*') || path.contains('?')) {
            throw DeploymentConfigException("$label 不支持通配符（* / ?），请写路径前缀或精确文件。")
        }
        val normalized = path.removePrefix("./").trimEnd('/')
        if (normalized.isEmpty() || normalized == ".") {
            throw DeploymentConfigException("$label 不能是 \".\" 或空字符串；要排除整个目录请写目录名。")
        }
    }
}

