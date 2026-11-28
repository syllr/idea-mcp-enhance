package com.shenyuanlaolarou.ideamcpenhance.mcp

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 反射访问的平台内部 API 的“名字契约”。
 *
 * Verifier 只能证明这些名字在目标 IDE 里存在；单元测试在升级平台 / 改类名时先红一次，
 * 比等用户跑到 `run_docker` 才发现“不是 deploy-to-server 配置”更早。
 */
class InternalApiReflectionTest {

    @Test
    fun `internal api names used by reflection still resolve`() {
        val deployToServer = InternalApi.classOrNull(
            "com.intellij.remoteServer.impl.configuration.deployment.DeployToServerRunConfiguration",
        )
        assertNotNull("DeployToServerRunConfiguration", deployToServer)
        for (name in listOf("getDeploymentSource", "getDeploymentConfiguration", "getServerName")) {
            assertNotNull(
                name,
                deployToServer!!.methods.firstOrNull { it.name == name && it.parameterCount == 0 },
            )
        }

        val taskImpl = InternalApi.classOrNull(
            "com.intellij.remoteServer.impl.runtime.deployment.DeploymentTaskImpl",
        )
        assertNotNull("DeploymentTaskImpl", taskImpl)
        assertTrue(
            "DeploymentTaskImpl should keep a 5-argument constructor",
            taskImpl!!.constructors.any { it.parameterCount == 5 },
        )

        val save = InternalApi.classOrNull("com.intellij.ide.SaveAndSyncHandler")
        assertNotNull("SaveAndSyncHandler", save)
        assertNotNull(
            "saveSettingsUnderModalProgress",
            save!!.methods.firstOrNull {
                it.name == "saveSettingsUnderModalProgress" && it.parameterCount == 1
            },
        )

        val listener = InternalApi.classOrNull("com.intellij.openapi.progress.ProgressManagerListener")
        assertNotNull("ProgressManagerListener", listener)
        assertNotNull("ProgressManagerListener.TOPIC", listener!!.getField("TOPIC"))
        for (name in listOf("beforeTaskStart", "afterTaskStart", "afterTaskFinished")) {
            assertNotNull(name, listener.methods.firstOrNull { it.name == name })
        }

        val deferred = InternalApi.classOrNull("com.intellij.docker.runtimes.DockerDeferredRuntime")
        assertNotNull("DockerDeferredRuntime", deferred)
        assertNotNull(
            "getJobState",
            deferred!!.methods.firstOrNull { it.name == "getJobState" && it.parameterCount == 0 },
        )

        val status = InternalApi.classOrNull("com.intellij.docker.splitApi.DockerJobStatusDto")
        assertNotNull("DockerJobStatusDto", status)
        for (name in listOf("isCompleted", "isCancelled")) {
            assertNotNull(name, status!!.methods.firstOrNull { it.name == name && it.parameterCount == 0 })
        }
    }
}
