package com.shenyuanlaolarou.ideamcpenhance.mcp

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「这条配置是 job 还是 server」的判定契约。
 *
 * 判错的后果不对称，所以这里把每一种输入都钉死：
 * job 误判成 server → 少等一次（agent 还能查 `history[].exitCode`）；
 * server 误判成 job → 白等满一个 60s 等待窗口。
 */
class RunKindTest {

    @Test
    fun `没标记就是 job`() {
        assertEquals(RunKind.JOB, runKindOf(emptyMap()))
    }

    @Test
    fun `写了 true 是 server`() {
        assertEquals(RunKind.SERVER, runKindOf(mapOf(SERVER_RUN_ENV to "true")))
    }

    @Test
    fun `写了假值是 job`() {
        // 允许显式关掉：把标记留在配置里、临时按 job 跑。
        for (value in listOf("false", "0", "no", "off")) {
            assertEquals(value, RunKind.JOB, runKindOf(mapOf(SERVER_RUN_ENV to value)))
        }
    }

    @Test
    fun `值的大小写与空格不影响判定`() {
        assertEquals(RunKind.SERVER, runKindOf(mapOf(SERVER_RUN_ENV to " TRUE ")))
        assertEquals(RunKind.SERVER, runKindOf(mapOf(SERVER_RUN_ENV to "True")))
        assertEquals(RunKind.JOB, runKindOf(mapOf(SERVER_RUN_ENV to " FALSE ")))
    }

    @Test
    fun `变量名大小写不敏感`() {
        assertEquals(RunKind.SERVER, runKindOf(mapOf("idea_mcp_enhance_server_run_config" to "true")))
    }

    @Test
    fun `写了标记但值是空的时候按 job`() {
        // 空值等于没写：`IDEA_MCP_ENHANCE_SERVER_RUN_CONFIG=` 不该被读成 server。
        assertEquals(RunKind.JOB, runKindOf(mapOf(SERVER_RUN_ENV to "")))
    }

    @Test
    fun `写了标记但值认不出来时按 server`() {
        // server 是"提前返回"的一边，判错方向不会白等；job 才是需要保守的那一边。
        assertEquals(RunKind.SERVER, runKindOf(mapOf(SERVER_RUN_ENV to "maybe")))
    }

    @Test
    fun `别的环境变量不影响判定`() {
        assertEquals(RunKind.JOB, runKindOf(mapOf("APP_ENV" to "testenv", "PATH" to "/usr/bin")))
    }
}
