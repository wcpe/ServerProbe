package top.wcpe.mc.plugin.serverprobe.buildlogic

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class VelocityDescriptorTest {
    @Test
    fun `兼容无依赖描述符与合法依赖并忽略无关元数据`() {
        assertDoesNotThrow<Unit> { VelocityDescriptor.verify("""{"id":"serverprobe"}""".reader()) }
        val valid = """{"id":"serverprobe","dependencies":[{"id":"luckperms"}],"metadata":{"id":"Other"}}"""
        assertDoesNotThrow<Unit> { VelocityDescriptor.verify(valid.reader()) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["multicurrencyeconomy", "allininventorysync", "OtherPlugin", ""])
    fun `拒绝平台专属或非法的依赖 ID`(id: String) {
        val descriptor = """{"id":"serverprobe","dependencies":[{"id":"$id"}]}"""
        assertThrows(IllegalStateException::class.java) { VelocityDescriptor.verify(descriptor.reader()) }
    }

    @Test
    fun `拒绝无效的描述符结构`() {
        for (value in listOf("{}", """{"id":"ServerProbe"}""", """{"id":"serverprobe","dependencies":[{}]}""")) {
            assertThrows(IllegalStateException::class.java) { VelocityDescriptor.verify(value.reader()) }
        }
    }
}
