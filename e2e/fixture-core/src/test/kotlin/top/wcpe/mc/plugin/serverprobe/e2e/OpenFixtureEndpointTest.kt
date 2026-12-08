package top.wcpe.mc.plugin.serverprobe.e2e

import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * `openFixtureEndpoint` 读取探针配置的契约测试。
 *
 * 专门锁住一类回归：桥的 `enabled` / `url` / `instance` / `token` 都存在 `bridge` 段之下，
 * 而共享解析器把「不传段名」定义为只读顶层键。v0.8.0 就是把段名漏掉，
 * 导致所有经本函数的场景在 `onLoad` 阶段直接失败（真机表现为「协议 fixture 未启动」）。
 */
class OpenFixtureEndpointTest {

    private val workDir: File = Files.createTempDirectory("open-fixture-endpoint").toFile()

    @AfterTest
    fun cleanUp() {
        workDir.deleteRecursively()
    }

    /** 取一个当前空闲的回环端口；fixture 随后会在这个端口上监听。 */
    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    /** 按真实模板形状写配置：桥配置一律在 `bridge:` 段之下（缩进两格）。 */
    private fun writeProbeConfig(port: Int, token: String = "fixture-token") {
        val dataDir = File(workDir, "ServerProbe")
        check(dataDir.mkdirs() || dataDir.isDirectory)
        File(dataDir, "config.yml").writeText(
            """
            # 桥 fixture 场景：ServerProbe 配置
            collect-period-ticks: 20
            bridge:
              enabled: true
              url: "ws://127.0.0.1:$port/ws/plugin-bridge"
              instance: "${WsFixtureProtocol.INSTANCE_ID}"
              token: "$token"
            """.trimIndent(),
        )
    }

    @Test
    fun `桥配置在 bridge 段下时能读出端点与凭据`() {
        val port = freePort()
        writeProbeConfig(port, token = "round-trip-token")

        val endpoint = openFixtureEndpoint(workDir, "bridge-fixture")
        try {
            assertTruePort(endpoint, port)
            assertEquals("round-trip-token", endpoint.token)
        } finally {
            endpoint.serverSocket.close()
        }
    }

    @Test
    fun `桥段未启用时立即失败而不是静默降级`() {
        val dataDir = File(workDir, "ServerProbe")
        check(dataDir.mkdirs() || dataDir.isDirectory)
        File(dataDir, "config.yml").writeText(
            """
            collect-period-ticks: 20
            bridge:
              enabled: false
              url: "ws://127.0.0.1:${freePort()}/ws/plugin-bridge"
              instance: "${WsFixtureProtocol.INSTANCE_ID}"
              token: "fixture-token"
            """.trimIndent(),
        )

        val failure = assertFailsWith<IllegalStateException> { openFixtureEndpoint(workDir, "bridge-fixture") }
        check(failure.message!!.contains("测试桥未启用")) { "实际失败原因：" + failure.message }
    }

    @Test
    fun `桥段缺失时失败原因指明缺的是哪个键`() {
        val dataDir = File(workDir, "ServerProbe")
        check(dataDir.mkdirs() || dataDir.isDirectory)
        File(dataDir, "config.yml").writeText("collect-period-ticks: 20")

        val failure = assertFailsWith<IllegalStateException> { openFixtureEndpoint(workDir, "bridge-fixture") }
        check(failure.message!!.contains("bridge.enabled")) { "实际失败原因：" + failure.message }
    }

    private fun assertTruePort(endpoint: FixtureEndpoint, port: Int) {
        assertEquals(port, endpoint.serverSocket.localPort)
    }
}
