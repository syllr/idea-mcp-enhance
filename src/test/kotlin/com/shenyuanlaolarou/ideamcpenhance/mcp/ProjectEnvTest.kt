package com.shenyuanlaolarou.ideamcpenhance.mcp

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `get_project_context` 的契约测试：输出 schema、env 的嵌套形状、provider 顺序。
 *
 * 纯 JUnit —— 不碰平台，provider 各自读 IDE 模型的行为只能 `runIde` 手工验证。
 */
class ProjectEnvTest {

    @Test
    fun `get_project_context 的输出把 env 作为嵌套对象`() {
        val descriptor = getProjectContextDescriptor
        assertEquals("get_project_context", descriptor.name)
        assertEquals("Session Context", descriptor.category.shortName)
        // 无状态全量：每次都是同一形状，所有字段都为 required。
        assertEquals(
            setOf("projectPath", "env", "servers", "deployments", "problems"),
            descriptor.outputSchema!!.requiredProperties,
        )
        assertEquals(
            setOf("projectPath", "env", "servers", "deployments", "problems"),
            descriptor.outputSchema!!.propertiesSchema.keys,
        )
        val env = descriptor.outputSchema!!.propertiesSchema["env"]!!.jsonObject
        assertEquals(
            setOf("PATH", "variables"),
            env["required"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet(),
        )
    }

    @Test
    fun `ProjectEnv 的两层形状与固定顺序`() {
        val json = ProjectEnv(
            path = "/jdk/bin:/node/bin",
            variables = mapOf("GOROOT" to "/go", "VIRTUAL_ENV" to "/venv"),
        ).toJson()

        assertEquals("/jdk/bin:/node/bin", json["PATH"]!!.jsonPrimitive.content)
        val variables = json["variables"]!!.jsonObject
        assertEquals("/go", variables["GOROOT"]!!.jsonPrimitive.content)
        assertEquals("/venv", variables["VIRTUAL_ENV"]!!.jsonPrimitive.content)

        // PATH 的顺序必须稳定：provider 的注册顺序不可控，结算按枚举声明顺序。
        assertEquals(
            listOf(
                ProjectEnvProvider.Java,
                ProjectEnvProvider.Node,
                ProjectEnvProvider.Go,
                ProjectEnvProvider.Maven,
                ProjectEnvProvider.Python,
            ),
            ProjectEnvProvider.entries.toList(),
        )
    }
}
