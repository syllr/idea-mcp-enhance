package com.shenyuanlaolarou.ideamcpenhance.mcp

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ComposeServicesParserTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun parse(root: File): Pair<Set<String>, Set<String>> {
        val names = linkedSetOf<String>()
        val withBuild = linkedSetOf<String>()
        readComposeServices(root, names, withBuild, 0)
        return names to withBuild
    }

    @Test
    fun `解析服务名与 build 段`() {
        val file = tmp.newFile("compose.yml").apply {
            writeText(
                """
                services:
                  web:
                    build:
                      context: .
                  db:
                    image: postgres:17
                  gateway:
                    build: ./gateway
                """.trimIndent(),
            )
        }

        val (names, withBuild) = parse(file)
        assertEquals(setOf("web", "db", "gateway"), names)
        assertEquals(setOf("web", "gateway"), withBuild)
    }

    @Test
    fun `include 里的服务与 build 也合并进来`() {
        val infra = tmp.newFile("infra.yml").apply {
            writeText(
                """
                services:
                  postgres:
                    image: postgres:17
                  provision:
                    build:
                      context: ..
                """.trimIndent(),
            )
        }
        val root = tmp.newFile("compose.yml").apply {
            writeText(
                """
                services:
                  web:
                    image: nginx
                include:
                  - ${infra.name}
                """.trimIndent(),
            )
        }

        val (names, withBuild) = parse(root)
        assertEquals(setOf("web", "postgres", "provision"), names)
        assertEquals(setOf("provision"), withBuild)
    }
}
