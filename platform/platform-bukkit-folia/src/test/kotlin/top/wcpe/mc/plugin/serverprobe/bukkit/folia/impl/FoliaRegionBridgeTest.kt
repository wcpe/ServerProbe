package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [FoliaChunkPositions] 的映射无关坐标解析测试。
 *
 * 用形状与真实服务端一致的测试类模拟三种已知映射形态，钉死解析顺序与兜底逻辑：
 * - Mojang 1.20.1 `ChunkPos`：公开 int 字段 `x/z`；
 * - Spigot 1.20.1 `ChunkCoordIntPair`：公开 int 字段 `e/f`（另有 long/int 字段干扰）；
 * - Mojang 1.20.5+ `ChunkPos`（record）：私有组件字段 + `x()/z()` 访问器。
 */
class FoliaRegionBridgeTest {

    /** 模拟 Spigot 1.20.1 的 ChunkCoordIntPair：混淆字段名 + 若干非坐标字段。 */
    class SpigotLike {
        @JvmField var a: Long = 0
        @JvmField var e: Int = 12
        @JvmField var f: Int = -34
        @JvmField var l: Int = 0
    }

    /** 模拟 Mojang 1.20.1 的 ChunkPos：字段名为 x/z。 */
    class MojangLegacyLike {
        @JvmField var x: Int = 5
        @JvmField var z: Int = 6
        @JvmField var longKey: Long = 0
    }

    /** 模拟 Mojang 1.20.5+ 的 record ChunkPos：私有组件 + 同名访问器。 */
    class MojangRecordLike(private val px: Int, private val pz: Int) {
        fun x(): Int = px
        fun z(): Int = pz
    }

    /** 完全未知的映射形态：字段名任意，但恰好两个 int 实例字段。 */
    class UnknownLike {
        @JvmField var q: Int = 7
        @JvmField var r: Int = 8
        @JvmField var notInt: Long = 0
    }

    /** 无法解析的形态：int 字段数量不为 2 且无已知命名。 */
    class UnresolvableLike {
        @JvmField var q: Int = 7
    }

    @Test
    fun `Spigot 映射按 e-f 字段读取坐标`() {
        assertEquals(12 to -34, FoliaChunkPositions.coordinatesOf(SpigotLike()))
    }

    @Test
    fun `Mojang 旧映射按 x-z 字段读取坐标`() {
        assertEquals(5 to 6, FoliaChunkPositions.coordinatesOf(MojangLegacyLike()))
    }

    @Test
    fun `Mojang 新映射按 record 访问器读取坐标`() {
        assertEquals(11 to -22, FoliaChunkPositions.coordinatesOf(MojangRecordLike(11, -22)))
    }

    @Test
    fun `未知映射按两个 int 字段兜底`() {
        assertEquals(7 to 8, FoliaChunkPositions.coordinatesOf(UnknownLike()))
    }

    @Test
    fun `无法解析时抛可熔断的访问错误`() {
        val error = assertThrows(FoliaRegionAccessError::class.java) {
            FoliaChunkPositions.coordinatesOf(UnresolvableLike())
        }
        // 继承 LinkageError，采样循环据此一次性熔断而不是逐拍重试
        assertTrue(error is LinkageError)
    }

    @Test
    fun `解析器按类缓存且重复调用结果一致`() {
        val first = FoliaChunkPositions.readerFor(SpigotLike::class.java)
        val second = FoliaChunkPositions.readerFor(SpigotLike::class.java)
        assertTrue(first === second, "同一区块类应复用缓存的读取器")
    }

    @Test
    fun `桥接层字节码不含任何 net-minecraft 引用`() {
        // 本层存在的意义就是不绑定任何映射：一旦有人在其中写回 net.minecraft 类型名，
        // 就会重新变成「只兼容一种映射」的实现，这里直接从自身字节码守护。
        // 直接读 class 资源字节，不加载类本身（测试运行期没有 compileOnly 的服务端类型）
        val classNames = listOf(
            "top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl.FoliaRegionBridge",
            "top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl.FoliaChunkPositions",
            "top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl.FoliaRegionAccessError",
            "top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl.FoliaRegionReaderImpl",
            "top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl.FoliaGlobalTickSampler",
            "top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl.FoliaTaskScheduler",
        )
        val classLoader = FoliaRegionBridgeTest::class.java.classLoader
        for (className in classNames) {
            val bytes = classLoader.getResourceAsStream(className.replace('.', '/') + ".class")
                ?.use { it.readBytes() }
                ?: error("读取 $className 字节码失败")
            val text = String(bytes, Charsets.ISO_8859_1)
            assertFalse(text.contains("net/minecraft"), "$className 字节码不应引用 net/minecraft")
            assertFalse(text.contains("net.minecraft"), "$className 字节码不应引用 net.minecraft")
        }
    }
}
