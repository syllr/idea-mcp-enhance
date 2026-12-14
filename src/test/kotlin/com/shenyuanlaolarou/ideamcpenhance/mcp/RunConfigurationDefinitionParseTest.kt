package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.openapi.util.JDOMUtil
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `.run.xml` 的解析契约。
 *
 * 这里断言的是**字段本身**（agent 按名字取用的东西），不是文案。
 */
class RunConfigurationDefinitionParseTest {

    @Test
    fun `前置任务读出类型 名称与启用状态`() {
        val definition = parseConfiguration(
            """
            <configuration name="aidata@mbp" type="ShConfigurationType">
              <method v="2">
                <option name="RunConfigurationTask" enabled="true"
                        run_configuration_name="aidata-build@mbp"
                        run_configuration_type="NodeJSConfigurationType" />
              </method>
            </configuration>
            """.trimIndent(),
        )

        assertEquals(1, definition.beforeRunTasks.size)
        val task = definition.beforeRunTasks.single()
        assertEquals("RunConfigurationTask", task.taskKind)
        assertEquals("aidata-build@mbp", task.runConfig)
        assertEquals("NodeJSConfigurationType", task.configurationType)
        assertTrue(task.enabled)
    }

    @Test
    fun `没写 enabled 时按启用处理`() {
        val definition = parseConfiguration(
            """
            <configuration name="x" type="ShConfigurationType">
              <method v="2">
                <option name="RunConfigurationTask"
                        run_configuration_name="build" />
              </method>
            </configuration>
            """.trimIndent(),
        )

        assertTrue(definition.beforeRunTasks.single().enabled)
    }

    @Test
    fun `多个前置任务按文件里的顺序排列`() {
        val definition = parseConfiguration(
            """
            <configuration name="x" type="ShConfigurationType">
              <method v="2">
                <option name="RunConfigurationTask" run_configuration_name="first" />
                <option name="RunConfigurationTask" run_configuration_name="second" />
              </method>
            </configuration>
            """.trimIndent(),
        )

        assertEquals(
            listOf("first", "second"),
            definition.beforeRunTasks.map { it.runConfig },
        )
    }

    @Test
    fun `环境变量读出键值`() {
        val definition = parseConfiguration(
            """
            <configuration name="x" type="NodeJSConfigurationType">
              <envs>
                <env name="IDEA_MCP_ENHANCE_SERVER_RUN_CONFIG" value="true" />
                <env name="APP_ENV" value="testenv" />
              </envs>
            </configuration>
            """.trimIndent(),
        )

        assertEquals("true", definition.envs[SERVER_RUN_ENV])
        assertEquals("testenv", definition.envs["APP_ENV"])
    }

    @Test
    fun `没有 method 就没有前置任务`() {
        val definition = parseConfiguration(
            """<configuration name="x" type="ShConfigurationType" />""",
        )

        assertTrue(definition.beforeRunTasks.isEmpty())
    }

    @Test
    fun `前置任务的 JSON 带类型 名称 类型 id 与启用状态`() {
        val definition = parseConfiguration(
            """
            <configuration name="x" type="ShConfigurationType">
              <method v="2">
                <option name="RunConfigurationTask" enabled="false"
                        run_configuration_name="build"
                        run_configuration_type="NodeJSConfigurationType" />
              </method>
            </configuration>
            """.trimIndent(),
        )
        val json = RunBeforeLaunchTask(
            step = definition.beforeRunTasks.single(),
            recentRuns = emptyList(),
        ).toJson().jsonObject

        assertEquals("RunConfigurationTask", json["taskKind"]!!.jsonPrimitive.content)
        assertEquals("build", json["name"]!!.jsonPrimitive.content)
        assertEquals("NodeJSConfigurationType", json["typeId"]!!.jsonPrimitive.content)
        assertFalse(json["enabled"]!!.jsonPrimitive.content.toBoolean())
    }

    private fun parseConfiguration(xml: String): RunConfigurationDefinition =
        parseRunConfigurationDefinition(JDOMUtil.load(xml))
}
