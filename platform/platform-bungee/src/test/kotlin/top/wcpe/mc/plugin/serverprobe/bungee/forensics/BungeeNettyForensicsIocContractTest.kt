package top.wcpe.mc.plugin.serverprobe.bungee.forensics

import net.md_5.bungee.api.connection.ProxiedPlayer
import net.md_5.bungee.api.event.PlayerDisconnectEvent
import net.md_5.bungee.api.event.PostLoginEvent
import net.md_5.bungee.api.event.ServerConnectedEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.ClassNode
import java.lang.reflect.Proxy

/**
 * BungeeNettyForensicsListener 的行为测试。
 *
 * <h2>为什么不靠反射</h2>
 * <p>以前这里 `getDeclaredField("forensics")` 断言注入字段的类型、再用 `declaredMethods` 扫方法参数类型。
 * 前者只证明「字段声明了这个类型」——把 `forensics.attach(...)` 删掉照样通过；
 * 后者扫的是「有没有某个方法收这个事件」，同样碰不到任何实际行为。</p>
 *
 * <h2>现在测什么</h2>
 * <p>直接构造 BungeeCord 的真实事件对象交给监听器，再看录制型生命周期替身收到了什么：
 * 后端连接完成 → 那个玩家被 attach；断开 → 那个玩家被 detach。
 * 两处都断言「收到的就是事件里那个玩家、且只一次」，把「处理了别的对象」也挡在门外。</p>
 *
 * <h2>“不得在 PostLogin 阶段附着”怎么守</h2>
 * <p>ASM 检查监听器的实际类型引用，覆盖事件参数和方法体中的用法。</p>
 *
 * <p>它真正的后果是：初始管线在桥接阶段被替换，导致后端连接完成后无法附着、桥接重连拿不到载荷。
 * 这层由 `network-bungee` E2E 场景在真机守（机器人必须完成一次真实重连并采到第二条载荷）。</p>
 */
class BungeeNettyForensicsIocContractTest {

    private lateinit var lifecycle: RecordingLifecycle

    @BeforeEach
    fun installLifecycle() {
        lifecycle = RecordingLifecycle()
        // 监听器是 object 且该字段是 IOC 注入位；测试直接放入替身，观察它的真实调用。
        BungeeNettyForensicsListener.forensics = lifecycle
    }

    @Test
    @DisplayName("后端连接完成后 attach 事件里的那个玩家")
    fun `后端连接完成后附着玩家`() {
        val player = fakePlayer("玩家甲")

        BungeeNettyForensicsListener.onServerConnected(ServerConnectedEvent(player, null))

        assertEquals(1, lifecycle.attached.size, "一次后端连接事件必须只附着一次，实际=${lifecycle.attached}")
        assertSame(player, lifecycle.attached.single(), "附着的必须是事件里那个玩家，不能是别的对象")
    }

    @Test
    @DisplayName("玩家断开时 detach 事件里的那个玩家")
    fun `断开时拆除玩家`() {
        val player = fakePlayer("玩家乙")

        BungeeNettyForensicsListener.onDisconnect(PlayerDisconnectEvent(player))

        assertEquals(1, lifecycle.detached.size, "一次断开事件必须只拆除一次，实际=${lifecycle.detached}")
        assertSame(player, lifecycle.detached.single(), "拆除的必须是事件里那个玩家")
    }

    @Test
    @DisplayName("attach 与 detach 各走各的，互不串台")
    fun `附着与拆除互不串台`() {
        val joined = fakePlayer("玩家丙")
        val quitted = fakePlayer("玩家丁")

        BungeeNettyForensicsListener.onServerConnected(ServerConnectedEvent(joined, null))
        BungeeNettyForensicsListener.onDisconnect(PlayerDisconnectEvent(quitted))

        assertSame(joined, lifecycle.attached.single(), "附着只应发生一次，且是连接的那个玩家")
        assertSame(quitted, lifecycle.detached.single(), "拆除只应发生一次，且是断开的那个玩家")
    }

    // 服务侧的 attach/detach 行为：未启动（channels 未建立）时必须静默跳过。
    // 这是本模块里唯一能真测的服务行为——start() 需要 ProbeConfig 与真实 ProxyServer，
    // 那条由 `network-bungee` E2E 场景在真实 BungeeCord 上跑。

    @Test
    @DisplayName("取证服务实现本平台的生命周期契约，且未启动时接入/拆除都安全跳过")
    fun `服务实现生命周期契约`() {
        // 赋给契约类型即证明实现关系：类型不匹配时这段代码编译不过。
        val service: BungeeNettyForensicsLifecycle = BungeeNettyForensicsService()
        val player = fakePlayer("玩家巳")

        // 真实行为：未执行 start() 时 channels 为 null，接入/拆除必须静默返回，不得抛 NPE。
        val result = runCatching {
            service.attach(player)
            service.detach(player)
        }

        assertTrue(result.isSuccess, "未启动时接入/拆除必须静默跳过，实际=${result.exceptionOrNull()}")
    }

    @Test
    @DisplayName("编译产物不引用 PostLoginEvent（否则初始管线会在桥接阶段被替换）")
    fun `不得在PostLogin阶段附着`() {
        val listener = BungeeNettyForensicsListener::class.java
        val reader = requireNotNull(listener.getResourceAsStream("${listener.simpleName}.class")).use { ClassReader(it) }
        val types = mutableSetOf<String>()
        val references = object : Remapper(Opcodes.ASM9) {
            override fun map(internalName: String): String {
                types += internalName
                return internalName
            }
        }
        reader.accept(ClassRemapper(ClassNode(), references), 0)

        assertTrue(Type.getInternalName(ServerConnectedEvent::class.java) in types, "必须在后端连接完成时附着")
        assertFalse(Type.getInternalName(PostLoginEvent::class.java) in types, "登录时管线仍会被桥接替换")
    }

    /** 录制型生命周期替身：只记下收到的对象，不做任何平台动作。 */
    private class RecordingLifecycle : BungeeNettyForensicsLifecycle {

        val attached = mutableListOf<Any>()
        val detached = mutableListOf<Any>()

        override fun attach(player: Any) {
            attached += player
        }

        override fun detach(player: Any) {
            detached += player
        }
    }

    /** BungeeCord 玩家接口替身：接口方法众多，用 JDK 动态代理生成，只实现本用例会用到的几个。 */
    private fun fakePlayer(name: String): ProxiedPlayer = Proxy.newProxyInstance(
        ProxiedPlayer::class.java.classLoader,
        arrayOf(ProxiedPlayer::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getName" -> name
            "toString" -> name
            "equals" -> false
            "hashCode" -> System.identityHashCode(name)
            else -> null
        }
    } as ProxiedPlayer
}
