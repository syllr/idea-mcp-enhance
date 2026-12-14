package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.openapi.project.Project
import java.io.File

/**
 * 从 compose 文件读“应该有哪些服务”（无状态，每次现读）。
 * 支持 `include:` 递归，路径相对当前文件；解析失败返回 null，只做空/UNKNOWN 判定。
 */
private val SERVICE_LINE = Regex("^ {2}([A-Za-z0-9._-]+):")

internal data class ComposeServicesInfo(
    val names: Set<String>,
    val withBuild: Set<String>,
)

internal fun composeServicesInfo(project: Project, sourceFilePath: String?): ComposeServicesInfo? {
    val base = project.basePath ?: return null
    if (sourceFilePath.isNullOrBlank()) return null
    val file = File(sourceFilePath).let { if (it.isAbsolute) it else File(base, sourceFilePath) }
    val names = linkedSetOf<String>()
    val withBuild = linkedSetOf<String>()
    readComposeServices(file, names, withBuild, 0)
    return if (names.isEmpty()) null else ComposeServicesInfo(names, withBuild)
}

internal fun readComposeServices(
    file: File,
    names: MutableSet<String>,
    withBuild: MutableSet<String>,
    depth: Int,
) {
    if (depth > 3 || !file.isFile) return
    var inServices = false
    var inInclude = false
    var currentService: String? = null
    val includes = mutableListOf<String>()
    for (raw in file.readLines()) {
        val line = raw.substringBefore('#').trimEnd()
        if (line.isBlank()) continue
        val indent = line.length - line.trimStart().length
        if (indent == 0) {
            val key = line.trim()
            inServices = key == "services:"
            inInclude = key == "include:"
            currentService = null
            continue
        }
        if (inServices) {
            if (indent == 2) {
                val name = SERVICE_LINE.find(line)?.groupValues?.get(1)
                currentService = name
                if (name != null) names += name
                continue
            }
            if (indent == 4 && currentService != null && line.trimStart().startsWith("build:")) {
                withBuild += currentService
                continue
            }
        }
        if (inInclude) {
            val entry = line.trim().removePrefix("-").trim()
            if (entry.isEmpty()) continue
            val path = if (entry.startsWith("path:")) entry.removePrefix("path:").trim() else entry
            includes += path.trim('"', '\'')
        }
    }
    for (rel in includes) {
        readComposeServices(File(file.parentFile, rel), names, withBuild, depth + 1)
    }
}
