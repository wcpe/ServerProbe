package top.wcpe.mc.plugin.serverprobe.bukkit.folia.impl

import io.papermc.paper.threadedregions.ThreadedRegionizer
import org.bukkit.Bukkit
import org.bukkit.Registry
import org.bukkit.Server
import org.bukkit.World
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.ClassNode
import top.wcpe.mc.plugin.serverprobe.bukkit.folia.FoliaRegionReader.RegionSnapshot
import java.io.File
import java.lang.reflect.Array
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.locks.StampedLock
import java.util.logging.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

/**
 * [FoliaChunkPositions] 的映射无关坐标解析测试。
 *
 * 用形状与真实服务端一致的测试类模拟三种已知映射形态，钉死解析顺序与兜底逻辑：
 * - Mojang 1.20.1 `ChunkPos`：公开 int 字段 `x/z`；
 * - Spigot 1.20.1 `ChunkCoordIntPair`：公开 int 字段 `e/f`（另有 long/int 字段干扰）；
 * - Mojang 1.20.5+ `ChunkPos`（record）：私有组件字段 + `x()/z()` 访问器。
 */
class FoliaRegionBridgeTest {

    private companion object {
        const val IMPLEMENTATION_PACKAGE_PATH =
            "top/wcpe/mc/plugin/serverprobe/bukkit/folia/impl"
        const val MAIN_CLASSES_DIRS_PROPERTY = "serverprobe.folia.mainClassesDirs"
    }

    @Test
    fun `无人跳过中心排序，活跃区域每轮读取原生中心且不沿用旧值`() {
        assertNull(readActiveCenter(0) { error("无人区域不应排序") })
        val centers = listOf(5 to 8, 6 to 8, 5 to 8, null, 7 to 8)
        val sampled = centers.map { center -> readActiveCenter(1) { center } }
        assertEquals(centers, sampled)
    }

    @Test
    fun `枚举锁内固定计数和句柄，锁外读中心并回调，区域销毁时保留计数`() {
        val lock = StampedLock()
        val active = RegionSnapshot(1, "world", null, null, 2, 8, 11, Any())
        val inactive = RegionSnapshot(2, "world", null, null, 0, 3, 12, Any())
        val removed = RegionSnapshot(3, "world", null, null, 1, 5, 13, Any())
        val regions = listOf(active, inactive, removed)
        val centerReads = mutableListOf<Long>()
        val snapshots = mutableListOf<RegionSnapshot>()

        forEachRegionSnapshot<RegionSnapshot>(
            enumerate = { visit ->
                val stamp = lock.readLock()
                try {
                    regions.forEach { visit.accept(it) }
                } finally {
                    lock.unlockRead(stamp)
                }
            },
            capture = {
                assertTrue(lock.isReadLocked)
                it
            },
            centerOf = {
                assertFalse(lock.isReadLocked, "读取中心会再次申请枚举用的读锁")
                centerReads.add(it.internalId)
                if (it === removed) null else 5 to 8
            },
            consumer = {
                assertFalse(lock.isReadLocked, "外部回调不得占用枚举锁")
                snapshots.add(it)
            },
        )

        assertEquals(listOf(1L, 3L), centerReads)
        assertEquals(listOf(active.copy(centerChunkX = 5, centerChunkZ = 8), inactive, removed), snapshots)
    }

    /** 仅声明 getHandle() 形状，其他 Bukkit 方法由代理按需忽略。 */
    private interface WorldWithHandle : World {
        fun getHandle(): Any
    }

    /** 通过父类字段模拟 regioniser 改名后的内部世界形状。 */
    private open class HandleBase(@JvmField val fallbackRegioniser: ThreadedRegionizer<*, *>?)

    private class ShapeHandle(regioniser: ThreadedRegionizer<*, *>?) : HandleBase(regioniser)

    /** 纯 JVM 形状夹具，避免为方法查找测试构造真实 Folia region。 */
    private class CenterChunkShape {
        private val centerChunk: Any? = null

        fun getCenterChunk(): Any? = centerChunk
    }

    private fun worldWithHandle(handle: Any, failure: Throwable? = null): World = withBukkitServer {
        Proxy.newProxyInstance(
            WorldWithHandle::class.java.classLoader,
            arrayOf(WorldWithHandle::class.java),
        ) { _, method, _ ->
            check(method.name == "getHandle") { "测试代理收到未预期的方法：${method.name}" }
            failure?.let { throw it }
            handle
        } as World
    }

    private fun <T> withBukkitServer(action: () -> T): T {
        val server = Proxy.newProxyInstance(
            Server::class.java.classLoader,
            arrayOf(Server::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getLogger" -> Logger.getAnonymousLogger()
                "getName" -> "测试服务器"
                "getVersion" -> "测试版本"
                "getBukkitVersion" -> "测试 API"
                "getRegistry" -> registryProxy()
                else -> defaultValue(method.returnType)
            }
        } as Server
        Bukkit.setServer(server)
        return try {
            action()
        } finally {
            Bukkit::class.java.getDeclaredField("server").apply {
                isAccessible = true
                set(null, null)
            }
        }
    }

    private fun registryProxy(): Registry<*> = Proxy.newProxyInstance(
        Registry::class.java.classLoader,
        arrayOf(Registry::class.java),
    ) { _, method, _ -> defaultValue(method.returnType) } as Registry<*>

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0.0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Character.TYPE -> '\u0000'
        java.lang.Void.TYPE -> null
        else -> if (type.isArray) Array.newInstance(type.componentType, 0) else null
    }

    /** 从 Gradle 传入的全部 main 输出根递归枚举 impl 包，避免只取当前类来源而漏扫。 */
    private fun implementationClasses(
        roots: List<Path> = configuredMainClassesDirs(),
    ): List<Pair<String, ByteArray>> = roots.flatMap { root ->
        when {
            Files.isDirectory(root) -> scanDirectory(root)
            Files.isRegularFile(root) -> scanJar(root)
            else -> emptyList()
        }
    }

    private fun configuredMainClassesDirs(): List<Path> =
        requireNotNull(System.getProperty(MAIN_CLASSES_DIRS_PROPERTY)) {
            "未配置 Folia main class 输出根"
        }
            .split(File.pathSeparator)
            .filter { it.isNotBlank() }
            .map(Path::of)

    private fun scanDirectory(root: Path): List<Pair<String, ByteArray>> {
        val packageRoot = root.resolve(IMPLEMENTATION_PACKAGE_PATH)
        if (!Files.isDirectory(packageRoot)) {
            return emptyList()
        }
        val result = mutableListOf<Pair<String, ByteArray>>()
        Files.walk(packageRoot).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }
                .forEach { path ->
                    val name = packageRoot.relativize(path).toString().replace(File.separatorChar, '/')
                    result += name to Files.readAllBytes(path)
                }
        }
        return result
    }

    private fun scanJar(jarPath: Path): List<Pair<String, ByteArray>> = JarFile(jarPath.toFile()).use { jar ->
        jar.entries().asSequence()
            .filter {
                !it.isDirectory && it.name.startsWith("$IMPLEMENTATION_PACKAGE_PATH/") &&
                    it.name.endsWith(".class")
            }
            .map { entry ->
                entry.name.removePrefix("$IMPLEMENTATION_PACKAGE_PATH/") to
                    jar.getInputStream(entry).use { it.readBytes() }
            }
            .toList()
    }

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
    fun `worldHandleOf 按 getHandle 形状读取内部世界`() {
        val handle = Any()
        assertSame(handle, FoliaRegionBridge.worldHandleOf(worldWithHandle(handle)))
    }

    @Test
    fun `worldHandleOf 传播 InvocationTargetException 中的 LinkageError`() {
        val expected = LinkageError("测试映射链路断裂")
        val actual = assertThrows(LinkageError::class.java) {
            FoliaRegionBridge.worldHandleOf(worldWithHandle(Any(), expected))
        }
        assertSame(expected, actual)
    }

    @Test
    fun `regioniserOf 按 ThreadedRegionizer 类型字段兜底`() {
        val error = assertThrows(FoliaRegionAccessError::class.java) {
            FoliaRegionBridge.regioniserOf(worldWithHandle(ShapeHandle(null)))
        }
        assertTrue(error.message.orEmpty().contains("fallbackRegioniser"))
    }

    @Test
    fun `centerChunkOf 解析 getCenterChunk 方法形状`() {
        val resolver = FoliaRegionBridge::class.java.getDeclaredMethod(
            "findNoArgMethod",
            Class::class.java,
            String::class.java,
        ).apply { isAccessible = true }
        val method = resolver.invoke(
            FoliaRegionBridge,
            CenterChunkShape::class.java,
            "getCenterChunk",
        ) as Method
        assertEquals("getCenterChunk", method.name)
        assertFalse(Modifier.isStatic(method.modifiers))
    }

    @Test
    fun `centerChunkOf 传播 LinkageError 与其他 Error`() {
        val failure = FoliaRegionBridge::class.java.getDeclaredMethod(
            "centerChunkInvocationFailure",
            InvocationTargetException::class.java,
        ).apply { isAccessible = true }
        val linkage = LinkageError("测试映射链路断裂")
        val linkageInvocation = assertThrows(InvocationTargetException::class.java) {
            failure.invoke(FoliaRegionBridge, InvocationTargetException(linkage))
        }
        assertSame(linkage, linkageInvocation.targetException)

        val otherError = AssertionError("测试 region 销毁错误不可吞")
        val errorInvocation = assertThrows(InvocationTargetException::class.java) {
            failure.invoke(FoliaRegionBridge, InvocationTargetException(otherError))
        }
        assertSame(otherError, errorInvocation.targetException)
        assertNull(failure.invoke(FoliaRegionBridge, InvocationTargetException(IllegalStateException())))
    }

    @Test
    fun `字节码守护扫描全部 main 输出根`(@TempDir temp: Path) {
        val kotlinRoot = temp.resolve("kotlin")
        val javaRoot = temp.resolve("java")
        val kotlinPackage = kotlinRoot.resolve(IMPLEMENTATION_PACKAGE_PATH)
        val javaPackage = javaRoot.resolve(IMPLEMENTATION_PACKAGE_PATH)
        Files.createDirectories(kotlinPackage)
        Files.createDirectories(javaPackage)
        Files.write(kotlinPackage.resolve("KotlinOnly.class"), byteArrayOf(1))
        Files.write(javaPackage.resolve("JavaOnly.class"), byteArrayOf(2))

        val names = implementationClasses(listOf(kotlinRoot, javaRoot)).map { it.first }.toSet()
        assertEquals(setOf("KotlinOnly.class", "JavaOnly.class"), names)
    }

    @Test
    fun `桥接层字节码不含任何 net-minecraft 引用`() {
        // 本层存在的意义就是不绑定任何映射：一旦有人在其中写回 net.minecraft 类型名，
        // 就会重新变成「只兼容一种映射」的实现，这里直接从生产 impl 包全量守护。
        val classes = implementationClasses()
        assertTrue(classes.isNotEmpty(), "生产 impl 包至少应产出一个 class")
        classes.forEach { (name, bytes) ->
            val references = object : Remapper(Opcodes.ASM9) {
                override fun map(internalName: String): String {
                    assertFalse(internalName.startsWith("net/minecraft/"), "$name 绑定了 $internalName")
                    return internalName
                }

                // 反射使用的类名是字符串常量，不经过类型映射。
                override fun mapValue(value: Any?): Any? {
                    if (value is String) {
                        assertFalse(value.replace('.', '/').startsWith("net/minecraft/"), "$name 写死了映射名 $value")
                    }
                    return super.mapValue(value)
                }
            }
            ClassReader(bytes).accept(ClassRemapper(ClassNode(), references), 0)
        }
    }
}
