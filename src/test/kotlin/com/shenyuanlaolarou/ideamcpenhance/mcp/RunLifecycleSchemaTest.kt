package com.shenyuanlaolarou.ideamcpenhance.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP 契约测试：工具目录、输入/输出 schema、以及部署型 run 的返回形状。
 *
 * 这里只测 agent 真正依赖的东西：工具名、必填参数、可空字段的写法、以及
 * "docker 部署不产生 Run 内容" 这个语义。平台调用（ProcessHandler / DEPLOYING）只能靠真机验证。
 */
class RunLifecycleSchemaTest {

    private fun tools() = RunTargetToolsProvider().getTools() + DockerToolsProvider().getTools()

    private fun allTools() = tools() +
        RunConfigDefinitionToolsProvider().getTools() +
        SessionContextToolsProvider().getTools()

    private fun toolByName(name: String) = tools().first { it.descriptor.name == name }

    private val configTools = listOf(
        "run_service",
        "run_job",
        "run_docker",
        "restart_service",
        "stop_service",
        "stop_job",
        "service_status",
        "job_status",
        "docker_status",
    )

    private val listTools = listOf(
        "list_run_configurations",
        "list_running_services",
        "list_running_jobs",
        "list_docker_configs",
        "list_compose_projects",
    )

    @Test
    fun `全部 provider 的工具名互不相同且都声明 projectPath 与输出 schema`() {
        val all = allTools()
        val names = all.map { it.descriptor.name }
        assertEquals("全部工具名重复: $names", names.size, names.toSet().size)
        for (tool in all) {
            assertTrue(
                "${tool.descriptor.name} 未声明 projectPath",
                tool.descriptor.inputSchema.propertiesSchema.containsKey("projectPath"),
            )
            assertTrue(
                "${tool.descriptor.name} 不应把 projectPath 放进 required",
                !tool.descriptor.inputSchema.requiredProperties.contains("projectPath"),
            )
            val output = tool.descriptor.outputSchema
            assertTrue("${tool.descriptor.name} 缺少 outputSchema", output != null)
            assertTrue("${tool.descriptor.name} 的 outputSchema 没有属性", output!!.propertiesSchema.isNotEmpty())
        }
    }

    @Test
    fun `provider 按运行形态暴露单一职责的工具`() {
        assertEquals((configTools + listTools).sorted(), tools().map { it.descriptor.name }.sorted())
    }

    @Test
    fun `工具名互不相同且是合法 snake_case 标识符`() {
        val names = tools().map { it.descriptor.name }
        assertEquals("工具名重复: $names", names.size, names.toSet().size)
        names.forEach { name ->
            assertTrue("工具名必须是 snake_case: $name", Regex("^[a-z][a-z0-9_]*$").matches(name))
        }
    }

    @Test
    fun `每个工具都有非空输入 schema 且属性带类型与说明`() {
        for (tool in tools()) {
            val schema = tool.descriptor.inputSchema
            assertTrue("${tool.descriptor.name} 的 propertiesSchema 是空的", schema.propertiesSchema.isNotEmpty())
            for ((key, value) in schema.propertiesSchema) {
                val property = value.jsonObject
                assertTrue("${tool.descriptor.name}.$key 缺少 type", property["type"] != null)
                assertTrue("${tool.descriptor.name}.$key 缺少 description", property["description"] != null)
            }
        }
    }

    @Test
    fun `每个工具都声明 projectPath 且不进 required`() {
        for (tool in tools()) {
            val property = tool.descriptor.inputSchema.propertiesSchema["projectPath"]?.jsonObject
            assertTrue("${tool.descriptor.name} 未声明 projectPath", property != null)
            assertEquals("string", property!!["type"]!!.jsonPrimitive.content)
            assertFalse(
                "${tool.descriptor.name} 不应把 projectPath 放进 required",
                tool.descriptor.inputSchema.requiredProperties.contains("projectPath"),
            )
        }
    }

    @Test
    fun `每个工具都声明了输出 schema`() {
        for (tool in tools()) {
            val output = tool.descriptor.outputSchema
            assertTrue("${tool.descriptor.name} 缺少 outputSchema", output != null)
            assertTrue("${tool.descriptor.name} 的 outputSchema 没有属性", output!!.propertiesSchema.isNotEmpty())
            assertTrue("${tool.descriptor.name} 的 outputSchema 没有 required", output.requiredProperties.isNotEmpty())
            for (key in output.requiredProperties) {
                assertTrue(
                    "${tool.descriptor.name}.outputSchema 的 required 里有不存在的键 $key",
                    output.propertiesSchema.containsKey(key),
                )
            }
        }
    }

    @Test
    fun `按名工具要求 runConfig`() {
        for (name in configTools) {
            val schema = toolByName(name).descriptor.inputSchema
            assertEquals("$name 必须只要求 runConfig", setOf("runConfig"), schema.requiredProperties)
            assertTrue("$name 的 schema 里应有 runConfig", schema.propertiesSchema.containsKey("runConfig"))
        }
    }

    @Test
    fun `列表工具没有必填参数且 list_run_configurations 支持 kind 过滤`() {
        for (name in listTools) {
            assertTrue("$name 不应有必填参数", toolByName(name).descriptor.inputSchema.requiredProperties.isEmpty())
        }
        val schema = toolByName("list_run_configurations").descriptor.inputSchema
        assertEquals(setOf("kind", "projectPath"), schema.propertiesSchema.keys)
    }

    @Test
    fun `只读工具标 readOnly 破坏性工具标 destructive`() {
        fun annotationsOf(name: String) = toolByName(name).descriptor.annotations!!

        for (name in listOf(
            "list_run_configurations",
            "list_running_services",
            "list_running_jobs",
            "list_docker_configs",
            "list_compose_projects",
            "service_status",
            "job_status",
            "docker_status",
        )) {
            assertEquals("$name 应标为只读", true, annotationsOf(name).readOnlyHint)
        }
        for (name in listOf("run_docker", "restart_service", "stop_service", "stop_job")) {
            assertEquals("$name 应标为破坏性", true, annotationsOf(name).destructiveHint)
            assertEquals("$name 不应标为只读", false, annotationsOf(name).readOnlyHint)
        }
        // 幂等 run：已在跑就不动，不是破坏性操作。
        assertEquals(false, annotationsOf("run_service").destructiveHint)
    }

    @Test
    fun `docker 输出声明 compose 字段且不带 Run 内容字段`() {
        // docker 部署没有 Run 内容：只声明它真正可能有的字段，避免恒空字段被读成“没有信息”。
        val output = toolByName("run_docker").descriptor.outputSchema!!.propertiesSchema
        assertTrue("必须声明 result", output.containsKey("result"))
        assertTrue("必须声明 composeProject", output.containsKey("composeProject"))
        assertTrue("必须声明 composeServices", output.containsKey("composeServices"))
        assertFalse("docker 没有 Run 内容，不应声明 instances", output.containsKey("instances"))
        assertFalse("docker 没有进程退出码", output.containsKey("exitCode"))
        assertTrue("DEPLOYED 是部署成功的终态", RunTargetResult.entries.any { it.id == "DEPLOYED" })
    }

    @Test
    fun `运行形态只有 service job docker 三种`() {
        assertEquals(listOf("service", "job", "docker"), RunTargetKind.entries.map { it.id })
    }

    private fun typesOf(properties: JsonObject, key: String): List<String> =
        properties[key]!!.jsonObject["type"]!!.let { element ->
            if (element is kotlinx.serialization.json.JsonArray) element.map { it.jsonPrimitive.content }
            else listOf((element as JsonPrimitive).content)
        }

    @Test
    fun `可空字段在输出 schema 里写成类型数组`() {
        val output = toolByName("run_job").descriptor.outputSchema!!.propertiesSchema
        assertEquals(listOf("integer", "null"), typesOf(output, "exitCode"))
        assertEquals(listOf("boolean", "null"), typesOf(output, "started"))
    }

    @Test
    fun `stop 输出 schema 与实际 JSON 的键一致`() {
        val output = toolByName("stop_service").descriptor.outputSchema!!
        val json = StopReport(
            runConfig = "console-web",
            kind = RunTargetKind.SERVICE,
            matchedInstances = 1,
            requestedStops = 1,
            forcedKills = 0,
            timedOut = false,
            instances = emptyList(),
            warnings = emptyList(),
        ).toJson()
        assertEquals(output.propertiesSchema.keys, json.keys)
        assertTrue(output.requiredProperties.all { json.containsKey(it) })
    }

    @Test
    fun `list_running_services 与 list_running_jobs 的输出 schema 用各自的顶层键`() {
        val services = toolByName("list_running_services").descriptor.outputSchema!!
        val jobs = toolByName("list_running_jobs").descriptor.outputSchema!!
        assertEquals(setOf("services"), services.propertiesSchema.keys)
        assertEquals(setOf("services"), services.requiredProperties)
        assertEquals(setOf("jobs"), jobs.propertiesSchema.keys)
        assertEquals(setOf("jobs"), jobs.requiredProperties)
    }
}
