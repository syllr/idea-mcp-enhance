package com.shenyuanlaolarou.ideamcpenhance.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 部署失败输出裁剪的契约：模型看到的是“人眼最后看到的那一帧”，不是整段进度刷新。
 */
class DockerOutputTailTest {

    @Test
    fun `去掉 ansi 并只保留每次回车刷新的最后一帧`() {
        val raw = "\u001B[31mStep 1/3\u001B[0m\rStep 2/3\rBuild failed\n"
        assertEquals("Build failed", dockerOutputTail(raw))
    }

    @Test
    fun `只返回尾部行`() {
        val raw = (1..100).joinToString("\n") { "line $it" }
        val tail = dockerOutputTail(raw)!!
        assertFalse(tail.contains("line 60"))
        assertTrue(tail.trimEnd().endsWith("line 100"))
    }

    @Test
    fun `空输出视为没有拿到`() {
        assertNull(dockerOutputTail("\u001B[0m\r\n  \n"))
        assertNull(dockerOutputTail(null))
    }
}
