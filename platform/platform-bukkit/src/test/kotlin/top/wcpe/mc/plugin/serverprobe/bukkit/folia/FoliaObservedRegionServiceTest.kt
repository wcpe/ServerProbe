package top.wcpe.mc.plugin.serverprobe.bukkit.folia

import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.World
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.lang.reflect.Array
import java.lang.reflect.Proxy
import java.util.logging.Logger

/**
 * Folia 已观测 region 服务的熔断状态测试。
 */
class FoliaObservedRegionServiceTest {

    /** 仅用于构造不会触发 Bukkit 默认实现的测试世界。 */
    private interface TestWorld : World

    @Test
    fun `region 链路熔断后世界汇总不再返回旧值`() {
        try {
            var worlds: List<World> = emptyList()
            val server = Proxy.newProxyInstance(
                Server::class.java.classLoader,
                arrayOf(Server::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getLogger" -> Logger.getAnonymousLogger()
                    "getName" -> "测试服务器"
                    "getVersion" -> "测试版本"
                    "getBukkitVersion" -> "测试 API"
                    "getWorlds" -> worlds
                    else -> defaultValue(method.returnType)
                }
            } as Server
            Bukkit.setServer(server)
            val world = Proxy.newProxyInstance(
                TestWorld::class.java.classLoader,
                arrayOf(TestWorld::class.java),
            ) { _, method, _ -> defaultValue(method.returnType) } as World
            worlds = listOf(world)

            val service = FoliaObservedRegionService()
            val reader = object : FoliaRegionReader {
                override fun forEachRegion(world: World, consumer: (FoliaRegionReader.RegionSnapshot) -> Unit) {
                    throw LinkageError("测试用 region 链路断裂")
                }

                override fun tickReport1m(handle: Any, nowNanos: Long): FoliaRegionReader.TickReport? = null
            }
            setPrivateField(service, "reader", reader)
            setPrivateField(
                service,
                "worldStats",
                mapOf("world" to WorldRegionStats(entityCount = 9, chunkCount = 8, playerCount = 7)),
            )

            invokePrivateMethod(service, "sampleLoop")

            assertNull(service.worldRegionStats("world"), "熔断后不得继续暴露上一次成功采样的世界汇总")
        } finally {
            Bukkit::class.java.getDeclaredField("server").apply {
                isAccessible = true
                set(null, null)
            }
        }
    }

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

    private fun setPrivateField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply {
            isAccessible = true
            set(target, value)
        }
    }

    private fun invokePrivateMethod(target: Any, name: String) {
        target.javaClass.getDeclaredMethod(name).apply {
            isAccessible = true
            invoke(target)
        }
    }
}
