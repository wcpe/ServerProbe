package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import top.wcpe.mc.testkit.dsl.McTestkitExtension

/** 只加载一次真实编排插件。场景的任务注册由根工程 verifyBuildTopology 检查。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class E2eTopologyTest {
    private val project = ProjectBuilder.builder().build().also {
        it.pluginManager.apply("serverprobe.e2e-verification")
    }
    private val topology = project.extensions.getByType(McTestkitExtension::class.java)
    private val scenarios = topology.declaredScenarios.associateBy { it.name }

    @Test
    fun `五个平台的网络取证场景绑定正确的后端和代理`() {
        val routes = mapOf(
            "bukkit" to ("spigot-network" to null),
            "paper" to ("paper-network" to null),
            "folia" to ("folia-network" to null),
            "bungee" to ("spigot-network" to "bungee-network"),
            "velocity" to ("paper-network-velocity" to "velocity-network"),
        )
        for ((platform, expected) in routes) {
            val scenario = scenarios.getValue("network-forensics-$platform")
            assertEquals(expected, scenario.backend to scenario.via, platform)
        }
    }

    @Test
    fun `配置写入与区域观测要求两个真实机器人`() {
        for (name in listOf("serverops-realtime", "folia-observed-regions")) {
            val bot = scenarios.getValue(name).botSpecs.single()
            assertEquals(name, bot.action, name)
            assertEquals(2, bot.count, name)
        }
    }

    @Test
    fun `每个版本场景运行于对应版本的后端`() {
        val backends = topology.declaredBackends.associateBy { it.name }
        val matrix = mapOf(
            "paper" to listOf("1.8.8", "1.12.2", "1.16.5", "1.17.1", "1.18.2", "1.19.4", "1.20.4", "1.21.1", "26.2"),
            "spigot" to listOf("1.8.8", "1.16.5"),
        )
        for ((platform, versions) in matrix) {
            for (version in versions) {
                val id = "matrix-$platform-${version.replace('.', '-')}"
                assertEquals(id, scenarios.getValue(id).backend, id)
                assertEquals(version, backends.getValue(id).version, id)
            }
        }
    }

    @Test
    fun `桥专项场景使用独立的 Paper 后端`() {
        val expected = listOf("read-api", "storage-spi", "bridge-fixture", "chunk-fixture", "topic-fixture", "health-fixture", "reload-fixture")
        for (id in expected) assertEquals("paper", scenarios.getValue(id).backend, id)
    }
}
