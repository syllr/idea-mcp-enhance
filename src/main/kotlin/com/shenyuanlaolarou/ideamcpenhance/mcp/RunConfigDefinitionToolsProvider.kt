package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResult
import com.intellij.mcpserver.McpToolDescriptor
import com.intellij.mcpserver.McpToolsProvider
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add

/**
 * 定义态工具：看 Run Configuration 的定义、命名解析、历史运行日志。
 *
 * 与运行态（`list_running_*` / `run_*` / `stop_*`）分开的理由：那一半回答"现在什么在跑"，
 * 这一半回答"这个配置是什么、上次为什么挂了"。工具分开，agent 少一次选择。
 *
 * 只读：配置的新建 / 修改 / 删除回到 IDE 界面做 —— 可重复的流程走 job skill，
 * 不再由 agent 代写 `.run/` 下的 xml 文件。
 */
class RunConfigDefinitionToolsProvider : McpToolsProvider {

    override fun getTools(): List<McpTool> = listOf(
        InspectRunConfigurationTool(),
    )
}

/** 平台在"类型插件没装"时给出的类型 id。 */
private const val UNKNOWN_CONFIGURATION_TYPE_ID = "Unknown"

/** `history[]` 默认返回多少条。 */
internal const val DEFAULT_HISTORY_LIMIT = 20

/** 每条前置任务默认挂多少条自己的历史运行。 */
internal const val BEFORE_RUN_TASK_HISTORY_LIMIT = 3

// ---------------------------------------------------------------------------
// inspect_run_configuration
// ---------------------------------------------------------------------------

private class InspectRunConfigurationTool : BaseRunTool() {

    override val descriptor: McpToolDescriptor = inspectRunConfigurationDescriptor

    override suspend fun body(arguments: JsonObject): McpToolCallResult {
        val project = currentProject() ?: return noProjectResult(INSPECT_TOOL_NAME)
        val name = arguments.requiredString("runConfig") ?: return missingNameError()
        val settings = findSettingsByName(project, name) ?: return unknownConfiguration(project, name)
        val historyLimit = arguments.optionalInt("historyLimit", DEFAULT_HISTORY_LIMIT)
            .let { if (it <= 0) DEFAULT_HISTORY_LIMIT else it }

        // 一次读盘 + 解析，供 definition / declaredType / configurationXml 复用。
        val element = readRunConfigurationElement(project, settings)
        val definition = element?.let(::parseRunConfigurationDefinition)
        val storage = runConfigurationStorageOf(settings)
        val liveInstances = snapshotOf(project, settings).instances.filter { it.running }
        // 同一个 run 不能既算"活实例"又算"历史"：历史是"已经结束的那些"，
        // 用日志路径做去重键（一次运行一个文件）。
        val liveLogs = liveInstances.mapNotNull { it.logFile }.toSet()
        // 插件没装时平台会把类型解析成 `Unknown`，但文件里的 `type` 属性还在 —— 那个才是这个配置
        // 真正声明的类型（别的机器上装了插件就能跑）。所以这里优先用文件里的值。
        val declaredType = element?.getAttributeValue("type")
        val typeKnown = settings.type.id != UNKNOWN_CONFIGURATION_TYPE_ID
        val logCache = mutableMapOf<String, List<RunLogEntry>>()
        fun logsOf(runConfig: String): List<RunLogEntry> =
            logCache.getOrPut(runConfig) { listRunLogs(project, runConfig) }
        val ownLogs = logsOf(settings.name)
        val blockedReason = cannotRunReason(settings, null)
        val inspection = RunConfigurationInspection(
            runConfig = settings.name,
            typeId = if (typeKnown) settings.type.id else declaredType ?: settings.type.id,
            typeDisplayName = if (typeKnown) settings.type.displayName else "Unknown (plugin not installed)",
            typeKnown = typeKnown,
            storage = storage,
            storagePath = runConfigurationFileOf(project, settings)?.toString(),
            shared = settings.isShared,
            isTemplate = settings.isTemplate,
            canRun = blockedReason == null,
            canRunBlockedReason = blockedReason,
            naming = parseRunConfigurationName(settings.name),
            attributes = definition?.attributes.orEmpty(),
            options = definition?.options.orEmpty(),
            envs = definition?.envs.orEmpty(),
            beforeRunTasks = beforeRunTasksWithHistory(
                steps = definition?.beforeRunTasks.orEmpty(),
                logsOf = ::logsOf,
            ),
            configurationXml = element?.let(::writeConfigurationXml),
            instances = liveInstances,
            history = ownLogs
                .filterNot { it.logFile in liveLogs }
                .take(historyLimit),
            warnings = warningsFor(settings, storage, definition),
        )
        return McpToolCallResult.text(summaryOf(inspection), inspection.toJson())
    }

    /**
     * 给每条前置任务挂上「被挂配置最近的运行」。
     *
     * Before launch 跑的是一条**独立的** Run Configuration，它有自己的日志键与历史；
     * 父配置的 `history[]` 里永远看不到它。不把这条链显式连起来，agent 就只能去翻临时目录猜。
     *
     * **不做时间过滤**：Before launch 天然发生在父配置**开始之前**，所以「只取父配置开始之后的运行」
     * 这条判断方向是反的 —— 它会把唯一相关的那次构建整个剔掉（实测 `recentRuns` 恒为空的原因）。
     * 每次父配置运行都会触发一次构建，"最近一次"就是这次的那次；更早的条目自带 `startedAt`，
     * 读的人自己就能分辨。
     */
    private fun beforeRunTasksWithHistory(
        steps: List<RunBeforeLaunchStep>,
        logsOf: (String) -> List<RunLogEntry>,
    ): List<RunBeforeLaunchTask> = steps.map { step ->
        val name = step.runConfig
        val runs = if (name.isNullOrBlank()) {
            emptyList()
        } else {
            logsOf(name).take(BEFORE_RUN_TASK_HISTORY_LIMIT)
        }
        RunBeforeLaunchTask(step = step, recentRuns = runs)
    }

    /**
     * 只在**需要 agent 动手**时才给 warning。
     *
     * "元数据缺失"、"日志已被清理"这类正常降级一律不说 —— 安静降级，不占注意力。
     */
    private fun warningsFor(
        settings: RunnerAndConfigurationSettings,
        storage: RunConfigurationStorage,
        definition: RunConfigurationDefinition?,
    ): List<String> = buildList {
        if (storage != RunConfigurationStorage.RUN_FILE) {
            add(
                "This configuration is not stored in `.run/`, so the definition tools do not manage it: " +
                    "edit it in the IDE instead. Its live state and logs are still reported here.",
            )
        }
        if (definition?.options?.get("EXECUTE_IN_TERMINAL") == "true") {
            add(
                "This shell configuration runs inside the IDE terminal. The platform gives it no process " +
                    "handle, so there is no log to capture and `stop_service` / `stop_job` / " +
                    "`run_service` / `run_job` cannot reach it. Use \"Execute in terminal\" = false to make " +
                    "it manageable.",
            )
        }
        if (settings.isTemplate) {
            add("This is a run configuration template, not a configuration: it cannot be run or changed.")
        }
    }

    /** 一行摘要：类型 + 存储位置 + 能不能跑 + 当前实例数 + 历史条数。 */
    private fun summaryOf(inspection: RunConfigurationInspection): String {
        val storage = when (inspection.storage) {
            RunConfigurationStorage.RUN_FILE -> "stored in .run/"
            RunConfigurationStorage.DOT_IDEA -> "stored in .idea/runConfigurations/"
            RunConfigurationStorage.WORKSPACE -> "stored in the workspace (not shared)"
            RunConfigurationStorage.TEMPORARY -> "temporary (not saved)"
            RunConfigurationStorage.UNKNOWN -> "storage unknown"
        }
        val runnable = if (inspection.canRun) "can run" else "cannot run yet"
        val beforeRun = inspection.beforeRunTasks
        val beforeRunText = if (beforeRun.isEmpty()) {
            ""
        } else {
            // 摘要里直接带每步最近一次的退出码与日志路径：这是"上次构建成没成"的第一手答案，
            // 只给步骤名等于让 agent 再去读一遍 JSON。
            val parts = beforeRun.joinToString(", ") { task ->
                val name = task.step.runConfig ?: task.step.taskKind ?: "?"
                val last = task.recentRuns.firstOrNull()
                when {
                    last == null -> "$name (never ran)"
                    last.exitCode == null -> "$name (exit unknown)"
                    else -> "$name (exit ${last.exitCode}) → ${last.logFile}"
                }
            }
            ", ${beforeRun.size} before-launch step(s) [$parts]"
        }
        return "${inspection.runConfig} (${inspection.typeDisplayName}): $storage, $runnable, " +
            "${inspection.instances.size} live instance(s), ${inspection.history.size} earlier run(s)$beforeRunText."
    }
}
