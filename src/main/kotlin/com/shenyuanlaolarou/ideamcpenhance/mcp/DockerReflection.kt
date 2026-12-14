package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.docker.DockerRuntimesManager
import com.intellij.docker.runtimes.ComposeApplicationRuntime
import com.intellij.docker.runtimes.DockerDeferredRuntime
import com.intellij.openapi.application.ReadAction

/** 找部署详情面板里的日志标签页；不创建、不刷新任何东西，找不到返回 null。 */
private fun findLogTab(deferred: DockerDeferredRuntime<*>): Any? = runCatching {
    val manager = deferred.javaClass.methods
        .firstOrNull { it.name == "getTabManager" && it.parameterCount == 0 }
        ?.invoke(deferred) ?: return@runCatching null
    val tabs = manager.javaClass.getMethod("getTabs").invoke(manager) as? List<*> ?: return@runCatching null
    tabs.firstOrNull { tab -> tab != null && tab.javaClass.simpleName.contains("Log", ignoreCase = true) }
}.getOrNull()

/** 只读地看一眼详情面板里有没有日志标签页；有就说明它已经占用了单消费者输出流。 */
internal fun uiOwnsDeploymentLog(deferred: DockerDeferredRuntime<*>): Boolean =
    findLogTab(deferred) != null

/**
 * 部署日志页存在时，从它的终端缓冲里读文本。
 *
 * 部署输出是单消费者终端流：日志页在，它就是那个消费者，我们不能再读管道，否则两边都只剩一半。
 * 日志页的实现是 `TerminalHandlerImpl` → `TerminalWidget`，内容在 `TerminalWidget.getText()`。
 */
private fun deploymentLogText(deferred: DockerDeferredRuntime<*>): String? =
    runCatching {
        val logTab = findLogTab(deferred) ?: return@runCatching null
        val panel = declaredMethod(logTab.javaClass, "getMyLogsPanel")?.invoke(logTab) ?: return@runCatching null
        val handler = fieldOf(panel.javaClass, "myHandler")?.get(panel) ?: return@runCatching null
        val terminal = fieldOf(handler.javaClass, "myTerminalWidget")?.get(handler) ?: return@runCatching null
        terminal.javaClass.methods
            .firstOrNull { it.name == "getText" && it.parameterCount == 0 }
            ?.apply { isAccessible = true }
            ?.invoke(terminal)
            ?.let { it as? CharSequence }
            ?.toString()
    }.getOrNull()

/** 沿继承链找字段；实际实现类在子类里声明，字段也可能在父类。 */
private fun fieldOf(type: Class<*>, name: String): java.lang.reflect.Field? =
    generateSequence(type) { it.superclass }
        .flatMap { it.declaredFields.asSequence() }
        .firstOrNull { it.name == name }
        ?.apply { isAccessible = true }

/** 沿继承链找方法：实际 tab 是 `DockerBuildLogTab`，属性 getter 声明在它的父类上。 */
private fun declaredMethod(type: Class<*>, name: String): java.lang.reflect.Method? =
    generateSequence(type) { it.superclass }
        .flatMap { it.declaredMethods.asSequence() }
        .firstOrNull { it.name == name }
        ?.apply { isAccessible = true }

/** 读终端组件要在读动作里做；在部署协程里直接调用会被平台拒绝。 */
internal fun deploymentLogTextSafely(deferred: DockerDeferredRuntime<*>): String? =
    runCatching {
        ReadAction.computeBlocking<String?, Throwable> {
            deploymentLogText(deferred)
        }
    }.getOrNull()

/**
 * Docker 插件把 compose 项目运行时放在 `myComposeProjects`（private 反射访问）。
 *
 * [detachComposeProject]：部署前把同一 compose 项目的旧 runtime 摘掉（不 dispose）。
 * 不摘会命中 `deploy()` 的复用分支，正在跑的部署 coroutine 会被取消。
 * [dropDisposedComposeProjects]：把已经被外部处置掉的 runtime 摘掉，否则 `deploy()` 复用它直接抛
 * "parent has already been disposed"。
 */
private class ComposeProjectMap(private val map: MutableMap<*, *>) {
    private val remove = map.javaClass.getMethod("removeWithoutDisposing", Any::class.java).apply {
        isAccessible = true
    }

    fun contains(projectName: String): Boolean = map.containsKey(projectName)
    fun remove(key: Any?) = remove.invoke(map, key)
    fun entries(): List<Map.Entry<*, *>> = map.entries.toList()
}

private fun composeProjectMapOf(manager: DockerRuntimesManager): ComposeProjectMap? {
    val field = manager.javaClass.getDeclaredField("myComposeProjects")
    field.isAccessible = true
    val map = field.get(manager) as? MutableMap<*, *> ?: return null
    return ComposeProjectMap(map)
}

internal fun detachComposeProject(manager: DockerRuntimesManager, projectName: String?) {
    if (projectName.isNullOrBlank()) return
    runCatching {
        val map = composeProjectMapOf(manager) ?: return
        if (map.contains(projectName)) map.remove(projectName)
    }.getOrElse { dockerLogger.warn("could not detach compose project \"$projectName\"", it) }
}

internal fun dropDisposedComposeProjects(manager: DockerRuntimesManager) {
    try {
        val map = composeProjectMapOf(manager) ?: return
        for ((key, value) in map.entries()) {
            if (value !is ComposeApplicationRuntime || !value.isDisposed) continue
            dockerLogger.info("dropping disposed compose runtime \"$key\"")
            map.remove(key)
        }
    } catch (t: Throwable) {
        dockerLogger.warn("could not drop disposed compose runtimes", t)
    }
}
