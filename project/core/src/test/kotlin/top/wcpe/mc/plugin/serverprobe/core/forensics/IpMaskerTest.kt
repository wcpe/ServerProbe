package top.wcpe.mc.plugin.serverprobe.core.forensics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Test

/** Prometheus IP 标签脱敏的纯逻辑测试。 */
class IpMaskerTest {

    @Test
    fun `掩码结果不跨连接按地址常驻复用`() {
        val address = "203.0.113.17"
        val first = IpMasker.mask(address)
        val second = IpMasker.mask(address)
        assertEquals(first, second)
        assertNotSame(first, second)
    }

    /** IPv4 标签必须精确掩到 /24。 */
    @Test
    fun `IPv4 掩码为24位前缀`() {
        assertEquals("203.0.113.0/24", IpMasker.mask("203.0.113.77"))
    }

    /** IPv6 标签必须精确掩到 /64。 */
    @Test
    fun `IPv6 掩码为64位前缀`() {
        assertEquals("2001:db8:1:2:0:0:0:0/64", IpMasker.mask("2001:db8:1:2:3:4:5:6"))
    }
}
