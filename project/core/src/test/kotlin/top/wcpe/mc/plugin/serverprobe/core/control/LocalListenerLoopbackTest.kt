package top.wcpe.mc.plugin.serverprobe.core.control

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [LocalListenerGate] 托管模式 MCP 回环豁免的单测。
 *
 * 覆盖两件事：
 * 1. [LocalListenerGate.isLoopbackHost] 的回环判定口径（127.0.0.0/8、::1、localhost、非回环、非法主机名）；
 * 2. 默认配置（`mcp.managed-loopback-enabled=false`）下，托管模式的 MCP 豁免**不**生效——
 *    即默认行为与引入豁免前完全一致（零监听承诺不变）。
 */
class LocalListenerLoopbackTest {

    @Test
    fun `IPv4 回环全段判定为回环`() {
        assertTrue(LocalListenerGate.isLoopbackHost("127.0.0.1"))
        assertTrue(LocalListenerGate.isLoopbackHost("127.0.0.2"))
        assertTrue(LocalListenerGate.isLoopbackHost("127.255.255.254"))
    }

    @Test
    fun `IPv6 回环与 localhost 判定为回环`() {
        assertTrue(LocalListenerGate.isLoopbackHost("::1"))
        assertTrue(LocalListenerGate.isLoopbackHost("[::1]"), "带方括号的 IPv6 写法也应识别")
        assertTrue(LocalListenerGate.isLoopbackHost("localhost"))
        assertTrue(LocalListenerGate.isLoopbackHost("LOCALHOST"), "localhost 大小写不敏感")
    }

    @Test
    fun `公网与任意地址判定为非回环`() {
        assertFalse(LocalListenerGate.isLoopbackHost("0.0.0.0"))
        assertFalse(LocalListenerGate.isLoopbackHost("192.168.1.1"))
        assertFalse(LocalListenerGate.isLoopbackHost("8.8.8.8"))
        assertFalse(LocalListenerGate.isLoopbackHost("10.0.0.1"))
    }

    @Test
    fun `空白与非法主机名按非回环处理(fail-close)`() {
        assertFalse(LocalListenerGate.isLoopbackHost(""))
        assertFalse(LocalListenerGate.isLoopbackHost("   "))
    }

    @Test
    fun `默认配置下托管模式 MCP 豁免不生效`() {
        // 纯 JVM 单测无 config.yml，ProbeConfig 读取异常被 fail-close 兜底为 false；
        // 即使能读到，模板默认值也是 false。两种情形豁免都不应成立。
        ControlPlaneRuntime.reset()
        ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
        try {
            assertFalse(
                LocalListenerGate.allows(LocalListenerGate.Surface.MCP),
                "默认(豁免关闭)时托管模式 MCP 不得放行",
            )
        } finally {
            ControlPlaneRuntime.reset()
        }
    }

    @Test
    fun `豁免只针对 MCP 面 metrics 与 web 不受影响`() {
        // 即便 MCP 豁免成立，metrics/web 在托管模式下仍一律关断(豁免逻辑不写进它们的判定)。
        ControlPlaneRuntime.reset()
        ControlPlaneRuntime.publish(ProbeMode.MANAGED, null)
        try {
            assertFalse(LocalListenerGate.allows(LocalListenerGate.Surface.METRICS))
            assertFalse(LocalListenerGate.allows(LocalListenerGate.Surface.WEB))
        } finally {
            ControlPlaneRuntime.reset()
        }
    }
}
