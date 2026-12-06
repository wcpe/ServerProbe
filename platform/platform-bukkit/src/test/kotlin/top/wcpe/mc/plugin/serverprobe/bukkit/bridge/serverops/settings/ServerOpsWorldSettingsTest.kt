package top.wcpe.mc.plugin.serverprobe.bukkit.bridge.serverops.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** [ServerOpsWorldSettings] 的世界名键编码。 */
class ServerOpsWorldSettingsTest {

    @Test
    @DisplayName("带点世界名编码后不再破坏点分键路径")
    fun dottedWorldNameDoesNotBreakKeyPath() {
        val encoded = ServerOpsWorldSettings.encodeWorld("nether.1")
        assertFalse(encoded.contains('.'))
        assertEquals("nether.1", ServerOpsWorldSettings.decodeWorld(encoded))
    }

    @Test
    @DisplayName("百分号与百分之二E字面量都能可逆编码")
    fun percentSequencesRoundTrip() {
        listOf("100%", "%2E", "a.%2E.b").forEach { name ->
            assertEquals(name, ServerOpsWorldSettings.decodeWorld(ServerOpsWorldSettings.encodeWorld(name)))
        }
    }
}
