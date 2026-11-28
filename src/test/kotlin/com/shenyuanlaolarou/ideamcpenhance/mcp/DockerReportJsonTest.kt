package com.shenyuanlaolarou.ideamcpenhance.mcp

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `run_docker` 返回形状的契约：只给这一刻真实已知的信息，空字段不出现。
 */
class DockerReportJsonTest {

    private fun report(
        result: RunTargetResult,
        composeServices: List<ComposeServiceState> = emptyList(),
        output: String = "",
        build: Boolean? = null,
    ) = RunTargetReport(
        runConfig = "ubuntu",
        kind = RunTargetKind.DOCKER,
        result = result,
        composeServices = composeServices,
        output = output,
        build = build,
    )

    @Test
    fun `部署中的返回只含已知字段`() {
        val json = report(RunTargetResult.DEPLOYING).toDockerJson()
        assertEquals(setOf("runConfig", "kind", "result", "services"), json.keys)
    }

    @Test
    fun `终态带服务快照与输出`() {
        val json = report(
            RunTargetResult.DEPLOYED,
            composeServices = listOf(
                ComposeServiceState("provision", "STOPPED", 1, listOf("workaide-provision Exited (0)")),
            ),
            output = "Deployment output (tail)",
            build = false,
        ).toDockerJson()

        val service = json["composeServices"]!!.jsonArray.single().jsonObject
        assertEquals("provision", service["name"]!!.jsonPrimitive.content)
        assertEquals("STOPPED", service["status"]!!.jsonPrimitive.content)
        assertEquals(
            "workaide-provision Exited (0)",
            service["containerStates"]!!.jsonArray.single().jsonPrimitive.content,
        )
        assertTrue(json.containsKey("output"))
        assertFalse(json.containsKey("instances"))
        assertEquals(false, json["build"]!!.jsonPrimitive.boolean)
    }
}
