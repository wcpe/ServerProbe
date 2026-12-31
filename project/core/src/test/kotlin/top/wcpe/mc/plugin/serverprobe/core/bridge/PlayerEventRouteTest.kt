package top.wcpe.mc.plugin.serverprobe.core.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PlayerEventRouteTest {
    @Test
    fun `独立模式不注册监听且重载按实际出口切换`() {
        val route = PlayerEventRoute()
        val state = mutableListOf<Boolean>()
        val delivered = mutableListOf<String>()
        val handle = route.bind { state.add(it) }
        route.publish(null)
        route.emit("offline", emptyMap())
        assertEquals(emptyList<Boolean>(), state)
        route.publish { name, _ -> delivered.add("first:$name") }
        route.emit("join", emptyMap())
        route.publish { name, _ -> delivered.add("second:$name") }
        route.emit("switch", emptyMap())
        route.publish(null)
        route.emit("ignored", emptyMap())
        route.publish { name, _ -> delivered.add("third:$name") }
        handle.close()
        handle.close()
        assertEquals(listOf(true, false, true, false), state)
        assertEquals(listOf("first:join", "second:switch"), delivered)
    }

    @Test
    fun `桥先启动时订阅者立即看见当前状态`() {
        val route = PlayerEventRoute()
        route.publish { _, _ -> }
        val state = mutableListOf<Boolean>()
        route.bind { state.add(it) }.close()
        route.publish(null)
        assertEquals(listOf(true, false), state)
    }
}
