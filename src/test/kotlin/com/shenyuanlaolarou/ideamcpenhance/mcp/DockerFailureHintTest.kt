package com.shenyuanlaolarou.ideamcpenhance.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockerFailureHintTest {

    @Test
    fun `容器名冲突带临时容器清理提示`() {
        val text = dockerFailureText(
            "Error when allocating new name: Conflict. The container name \"/x\" is already in use",
            "x",
        )
        assertTrue(text.contains("<12-hex>_<container>"))
        assertTrue(text.contains("docker rm -f"))
    }

    @Test
    fun `普通失败不加清理提示`() {
        val text = dockerFailureText("`docker-compose` process finished with exit code 1", "x")
        assertFalse(text.contains("<12-hex>_<container>"))
    }
}
