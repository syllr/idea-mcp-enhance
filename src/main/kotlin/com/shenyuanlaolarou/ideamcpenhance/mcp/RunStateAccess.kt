package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.process.BaseProcessHandler
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.project.Project

/**
 * 按**配置名**把项目当前所有 Run 内容分组。
 *
 * 归属靠 [stampedConfigurationName]（`ExecutionListener` 事件盖在 `ProcessHandler` 上的配置名），
 * 而**不能**用下面两条：
 *
 * - `RunContentDescriptor.getRunConfigurationName()` —— `@ApiStatus.Internal`（本仓库禁止内部 API）
 * - `displayName` —— UI 文本，多实例时会被加 "(2)" 之类后缀，比对必然失配；
 *   而"同一配置有几个实例"恰恰是本插件要回答的核心问题
 *
 * 见 `RunConfigurationStamping.kt` 的 KDoc（含为什么事件一定覆盖三条发起来源）。
 *
 * @return 配置名 → 该配置下的所有 Run 内容（含已结束、只剩标签页的）
 */
internal fun descriptorsByConfigurationName(project: Project): Map<String, List<RunContentDescriptor>> {
    val result = mutableMapOf<String, MutableList<RunContentDescriptor>>()
    for (descriptor in RunContentManager.getInstance(project).allDescriptors) {
        val name = descriptor.stampedConfigurationName() ?: continue
        result.getOrPut(name) { mutableListOf() } += descriptor
    }
    return result
}

/** 全部（非模板的）Run Configuration 名，按名称排序。用于"找不到配置"时给 agent 列候选。 */
internal fun availableConfigurationNames(project: Project): List<String> =
    RunManager.getInstance(project).allSettings
        .filterNot { it.isTemplate }
        .map { it.name }
        .sorted()

/** 按名字找配置：先精确匹配，再忽略大小写。 */
internal fun findSettingsByName(project: Project, runConfig: String): RunnerAndConfigurationSettings? {
    val all = RunManager.getInstance(project).allSettings
    all.firstOrNull { it.name == runConfig }?.let { return it }
    return all.firstOrNull { it.name.equals(runConfig, ignoreCase = true) }
}

/** 该配置名下**仍在跑**（或正在终止）的 Run 内容。 */
internal fun activeDescriptorsFor(project: Project, runConfig: String): List<RunContentDescriptor> =
    descriptorsByConfigurationName(project)[runConfig]
        .orEmpty()
        .filter { it.processHandler?.isProcessTerminated == false }

/** 按 execution id 找回同一次 Run 内容（job 的 runID 续查靠它）。 */
internal fun descriptorByExecutionId(project: Project, executionId: Long): RunContentDescriptor? =
    RunContentManager.getInstance(project).allDescriptors.firstOrNull { it.executionId == executionId }

/**
 * 该配置名下是否有**已经创建、但进程还没挂上的 Run 内容**。
 *
 * 这是中间态判定的一个盲点：`snapshotOf` 会丢掉 `processHandler == null` 的 Run 内容
 * （见 [toInstanceState] 的注释），于是一个"刚被点起来的 run"在快照里什么都不像——
 * 而人手从按下 Run 到进程真正建好之间的那一档，恰好落在这里。
 */
internal fun hasPendingRunContent(project: Project, runConfig: String): Boolean =
    descriptorsByConfigurationName(project)[runConfig].orEmpty().any { it.processHandler == null }

/** Docker Compose / Dockerfile / Docker Image 部署配置的类型 id（与 `.run` XML 的 `type` 一致）。 */
internal const val DEPLOYMENT_CONFIGURATION_TYPE_ID = "docker-deploy"

/** 配置 + 其实例状态 → 纯数据快照。 */
internal fun snapshotOf(project: Project, settings: RunnerAndConfigurationSettings): RunConfigurationState {
    val descriptors = descriptorsByConfigurationName(project)[settings.name].orEmpty()
    return RunConfigurationState(
        name = settings.name,
        typeId = settings.type.id,
        isTemplate = settings.isTemplate,
        instances = descriptors.mapNotNull { it.toInstanceState() },
    )
}

/**
 * 反向索引：**被挂配置名 → 把它挂成 Before launch 的父配置名**。
 *
 * Before launch 跑的是独立的 Run 会话，会话上只有它自己的名字。没有这张表，
 * `list_running_services` / `list_running_jobs` 只能给出一串互不相干的配置名，agent 无从知道
 * `aidata-build@mbp` 正在为 `aidata@mbp` 构建。
 *
 * 只读 `.run.xml` 的定义（不经平台 API）：`RunnerAndConfigurationSettings` 不暴露
 * "谁引用了我"，而遍历 `RunConfigurationBeforeRunProvider` 的内部类是本仓库禁止的。
 */
internal fun beforeLaunchParents(project: Project): Map<String, List<String>> {
    val result = mutableMapOf<String, MutableList<String>>()
    for (settings in RunManager.getInstance(project).allSettings) {
        if (settings.isTemplate) continue
        for (task in readRunConfigurationDefinition(project, settings)?.beforeRunTasks.orEmpty()) {
            val child = task.runConfig?.takeIf { it.isNotBlank() } ?: continue
            result.getOrPut(child) { mutableListOf() } += settings.name
        }
    }
    return result
}

/**
 * 一条配置挂的 Before launch 步骤，每步带上它**最近一次**运行。
 *
 * 父配置在跑就说明前置步骤必然已经跑完，所以这里给最近一条就够了；
 * 要给完整历史的是 `inspect_run_configuration`。
 */
internal fun beforeRunStepsWithLastRun(
    project: Project,
    runConfig: String,
    /** true = 顺带把最近一次运行的日志尾部读出来（`run_*` 要这个，`list_running_*` 不要）。 */
    includeLogOutput: Boolean = false,
): List<RunningBeforeLaunchStep> {
    val settings = findSettingsByName(project, runConfig) ?: return emptyList()
    val tasks = readRunConfigurationDefinition(project, settings)?.beforeRunTasks.orEmpty()
    return tasks.mapNotNull { task ->
        val name = task.runConfig?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val lastRun = listRunLogs(project, name).firstOrNull()
        RunningBeforeLaunchStep(
            name = name,
            enabled = task.enabled,
            lastRun = lastRun,
            output = if (includeLogOutput) lastRun?.logFile?.let(::readRunLogTail) else null,
        )
    }
}

/**
 * `RunContentDescriptor` → [RunInstanceState]。
 *
 * `processHandler` 为 null 时返回 null：没有 handler 就没有"进程"可言，
 * 硬造一条 `running = true` 的记录只会误导 agent。
 */
internal fun RunContentDescriptor.toInstanceState(): RunInstanceState? {
    val handler = processHandler ?: return null
    return RunInstanceState(
        executionId = executionId,
        displayName = displayName,
        running = !handler.isProcessTerminated,
        terminating = handler.isProcessTerminating,
        startNotified = handler.isStartNotified,
        pid = processPidOrNull(handler),
        exitCode = handler.exitCode,
        // 日志路径是盖在同一个 handler 上的（见 RunLogAccess），所以活着的实例都能对上它自己的日志。
        logFile = handler.runLogStamp()?.logFile,
        startedAtMillis = handler.runLogStamp()?.startedAtMillis,
    )
}

/**
 * 拿操作系统进程号。
 *
 * **刻意不用 `ProcessHandler.getNativePid()`**：它带 `@ApiStatus.Experimental`（262 的
 * `ProcessHandler` 与 `BaseProcessHandler` 上都标着），Plugin Verifier 会把它算成
 * "usage of experimental API"——这种标记随时可能在下一个大版本里换签名。
 *
 * 这里做的事和平台自己的实现**完全一致**：`BaseProcessHandler.getNativePid()` 的字节码就是
 * "反射调 `Process.pid()` → `CompletableFuture.completedFuture(pid)`，失败返回 null"。
 * 我们跑在 JDK 21 上，`Process.pid()` 可以直接调、不必反射（平台那段反射只是为了兼容 Java 8）。
 *
 * 拿不到就返回 null（handler 不是 `BaseProcessHandler`、或该 `Process` 实现不支持 `pid()`）：
 * pid 只是辅助信息，不影响工具正确性，也不值得为它阻塞或抛错。
 *
 * 包内可见：日志侧（[RunLogAccess] 写 sidecar）也要用它。
 */
internal fun processPidOrNull(handler: ProcessHandler): Long? =
    (handler as? BaseProcessHandler<*>)?.process?.let { process -> runCatching { process.pid() }.getOrNull() }

/**
 * 与官方 `buildSessionId` 同语义的会话标识。
 *
 * 同名只有一个活实例时直接用配置名；有重复活实例时用 `名字#executionId` 消歧，
 * 这样 agent 在"同名多开"的场景下也有个稳定句柄可用。
 */
internal fun buildSessionId(project: Project, sessionName: String, descriptor: RunContentDescriptor): String {
    val liveCount = descriptorsByConfigurationName(project)[sessionName]
        .orEmpty()
        .count { it.processHandler?.isProcessTerminated == false }
    return if (liveCount <= 1) sessionName else "$sessionName#${descriptor.executionId}"
}
