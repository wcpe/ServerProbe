package top.wcpe.mc.plugin.serverprobe.core.forensics

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.security.MessageDigest

/** 直连 ByteBuf 读取模板：摘要 / 截断 / VarInt 包 ID / 异常后的状态恢复。 */
class DirectNettyByteBufReaderTest {

    /** 用真实 ByteBuf 驱动模板的测试实现（平台子类同构，仅透传四个访问点）。 */
    private object TestReader : DirectNettyByteBufReader() {
        override fun byteBufOf(message: Any): Any? = message as? ByteBuf

        override fun readableBytesOf(buffer: Any): Int = (buffer as ByteBuf).readableBytes()

        override fun readerIndexOf(buffer: Any): Int = (buffer as ByteBuf).readerIndex()

        override fun getBytesOf(buffer: Any, index: Int, dst: ByteArray, dstIndex: Int, length: Int) {
            (buffer as ByteBuf).getBytes(index, dst, dstIndex, length)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 正常包：长度、摘要、候选载荷与按 VarInt 解析的回退包类型都要对。 */
    @Test
    fun `读取字节生成长度摘要候选载荷与回退包类型`() {
        val payload = byteArrayOf(0x05, 0x01, 0x02, 0x03)

        val capture = TestReader.read(Unpooled.wrappedBuffer(payload), "bungee", PacketDirection.INGRESS, 64)

        assertEquals(4, capture?.originalLength)
        assertEquals(sha256Hex(payload), capture?.sha256)
        assertArrayEquals(payload, capture?.candidatePayload)
        assertEquals("bungee.raw.ingress.5", capture?.fallbackPacketType)
    }

    /** 超过候选上限：候选载荷只留前缀，但长度与摘要必须覆盖全量。 */
    @Test
    fun `超过候选上限时只保留前缀但摘要覆盖全量`() {
        val payload = ByteArray(100) { it.toByte() }

        val capture = TestReader.read(Unpooled.wrappedBuffer(payload), "velocity", PacketDirection.EGRESS, 10)

        assertEquals(100, capture?.originalLength)
        assertEquals(sha256Hex(payload), capture?.sha256)
        assertArrayEquals(payload.copyOf(10), capture?.candidatePayload)
    }

    /** 跨多个分块缓冲的长包：分块路径的摘要必须与整包一致。 */
    @Test
    fun `跨分块的长包摘要完整`() {
        val payload = ByteArray(20_000) { (it * 31 % 256).toByte() }

        val capture = TestReader.read(Unpooled.wrappedBuffer(payload), "velocity", PacketDirection.INGRESS, 100)

        assertEquals(20_000, capture?.originalLength)
        assertEquals(sha256Hex(payload), capture?.sha256)
        assertArrayEquals(payload.copyOf(100), capture?.candidatePayload)
    }

    /** VarInt 不完整（只有续位、没有终止字节）时回退到 unknown，而非乱猜包 ID。 */
    @Test
    fun `无法解析 VarInt 包 ID 时回退 unknown`() {
        val capture = TestReader.read(Unpooled.wrappedBuffer(byteArrayOf(0x80.toByte())), "bungee", PacketDirection.INGRESS, 64)

        assertEquals("bungee.raw.ingress.unknown", capture?.fallbackPacketType)
    }

    /** 非 ByteBuf 消息直接返回 null。 */
    @Test
    fun `非 ByteBuf 消息返回 null`() {
        assertNull(TestReader.read("not-a-buf", "bungee", PacketDirection.INGRESS, 64))
    }

    /** 以 readerIndex 为起点读取，未读过的前缀不应进入摘要。 */
    @Test
    fun `readerIndex 偏移从当前位置起读`() {
        val buffer = Unpooled.wrappedBuffer(byteArrayOf(9, 9, 0x05, 1, 2, 3))
        buffer.readerIndex(2)

        val capture = TestReader.read(buffer, "bungee", PacketDirection.INGRESS, 64)

        assertEquals(4, capture?.originalLength)
        assertArrayEquals(byteArrayOf(0x05, 1, 2, 3), capture?.candidatePayload)
        assertEquals(sha256Hex(byteArrayOf(0x05, 1, 2, 3)), capture?.sha256)
    }

    /**
     * 读取中途抛异常后，下一包摘要不得被上一次残留在 digest 里的部分 update 状态污染。
     *
     * 触发点放在第二块的分块读取上（第一块已 update 过 digest），若取用 digest 时没有 reset，
     * 第二包的摘要就会把上一包的半截状态算进去。
     */
    @Test
    fun `读取中途异常后下一包摘要不被残留状态污染`() {
        val payload = ByteArray(20_000) { (it * 7 % 256).toByte() }
        var getBytesCalls = 0
        val reader = object : DirectNettyByteBufReader() {
            override fun byteBufOf(message: Any): Any? = message as? ByteBuf

            override fun readableBytesOf(buffer: Any): Int = (buffer as ByteBuf).readableBytes()

            override fun readerIndexOf(buffer: Any): Int = (buffer as ByteBuf).readerIndex()

            override fun getBytesOf(buffer: Any, index: Int, dst: ByteArray, dstIndex: Int, length: Int) {
                getBytesCalls++
                if (getBytesCalls == 2) error("模拟第二块读取失败")
                (buffer as ByteBuf).getBytes(index, dst, dstIndex, length)
            }
        }

        assertThrows(IllegalStateException::class.java) {
            reader.read(Unpooled.wrappedBuffer(payload), "bungee", PacketDirection.INGRESS, 4)
        }
        val capture = reader.read(Unpooled.wrappedBuffer(payload), "bungee", PacketDirection.INGRESS, 4)

        assertEquals(sha256Hex(payload), capture?.sha256)
    }

    /** 轻量读取只取长度与 VarInt 头部：不计算摘要也不复制候选载荷，回退类型与完整读取一致。 */
    @Test
    fun `轻量读取跳过摘要且回退类型与完整读取一致`() {
        val payload = byteArrayOf(0x05, 1, 2, 3)

        val full = TestReader.read(Unpooled.wrappedBuffer(payload), "bungee", PacketDirection.INGRESS, 64)
        val light = TestReader.readLightweight(Unpooled.wrappedBuffer(payload), "bungee", PacketDirection.INGRESS)

        assertEquals(4, light?.originalLength)
        assertEquals("", light?.sha256)
        assertEquals(0, light?.candidatePayload?.size)
        assertEquals(full?.fallbackPacketType, light?.fallbackPacketType)
        assertEquals("bungee.raw.ingress.5", light?.fallbackPacketType)
    }

    @Test
    fun `候选只保留一字节时仍按首块有效字节解析多字节包号`() {
        val bytes = ByteArray(9000)
        bytes[0] = 0x88.toByte()
        bytes[1] = 0x27
        val buffer = Unpooled.wrappedBuffer(bytes)
        try {
            val full = checkNotNull(TestReader.read(buffer, "bungee", PacketDirection.INGRESS, 1))
            val light = checkNotNull(TestReader.readLightweight(buffer, "bungee", PacketDirection.INGRESS))
            assertEquals("bungee.raw.ingress.5000", full.fallbackPacketType)
            assertEquals(light.fallbackPacketType, full.fallbackPacketType)
            assertArrayEquals(bytes.copyOf(1), full.candidatePayload)
            assertEquals(sha256Hex(bytes), full.sha256)
            // 缩短下一包，防止把线程缓冲上次遗留的终止字节当成有效数据。
            buffer.clear().writeByte(0x88)
            val short = checkNotNull(TestReader.read(buffer, "bungee", PacketDirection.INGRESS, 0))
            assertEquals("bungee.raw.ingress.unknown", short.fallbackPacketType)
        } finally {
            buffer.release()
        }
    }

    /** 超过 VarInt 前缀的长包：轻量读取只取前 5 字节，长度仍按完整可读字节统计。 */
    @Test
    fun `轻量读取长包只读取前缀五个字节`() {
        val payload = ByteArray(20_000) { (it * 31 % 256).toByte() }
        payload[0] = 0x05

        val capture = TestReader.readLightweight(Unpooled.wrappedBuffer(payload), "velocity", PacketDirection.EGRESS)

        assertEquals(20_000, capture?.originalLength)
        assertEquals("velocity.raw.egress.5", capture?.fallbackPacketType)
        assertEquals(0, capture?.candidatePayload?.size)
    }

    /** 读取起点尊重 readerIndex：偏移之前的字节不参与长度与 VarInt 判别。 */
    @Test
    fun `轻量读取从 readerIndex 当前位置起读`() {
        val buffer = Unpooled.wrappedBuffer(byteArrayOf(9, 9, 0x05, 1, 2, 3))
        buffer.readerIndex(2)

        val capture = TestReader.readLightweight(buffer, "bungee", PacketDirection.INGRESS)

        assertEquals(4, capture?.originalLength)
        assertEquals("bungee.raw.ingress.5", capture?.fallbackPacketType)
    }

    /** 空包与无法解析的 VarInt 都回退 unknown；非 ByteBuf 消息返回 null。 */
    @Test
    fun `轻量读取空包与不完整 VarInt 回退 unknown`() {
        assertEquals(
            "bungee.raw.ingress.unknown",
            TestReader.readLightweight(Unpooled.buffer(0), "bungee", PacketDirection.INGRESS)?.fallbackPacketType,
        )
        assertEquals(
            "bungee.raw.egress.unknown",
            TestReader.readLightweight(
                Unpooled.wrappedBuffer(byteArrayOf(0x80.toByte())),
                "bungee",
                PacketDirection.EGRESS,
            )?.fallbackPacketType,
        )
        assertNull(TestReader.readLightweight("not-a-buf", "bungee", PacketDirection.INGRESS))
    }

    @Test
    fun `连续不同范围外编号替换旧槽且类型名始终对应原始编号`() {
        fun type(id: Int) = NettyFallbackPacketTypes.of("velocity", PacketDirection.EGRESS, id)
        val first = type(5000)
        assertSame(first, type(5000))
        repeat(4096) { index ->
            val id = index + 5001
            assertEquals("velocity.raw.egress.$id", type(id))
        }
        assertNotSame(first, type(5000))
        assertEquals(first, type(5000))
    }

    /** 回退类型字符串按（平台, 方向, 包 ID）复用，小 ID 与未知编号有独立槽，不同平台不串。 */
    @Test
    fun `回退包类型在相同平台方向与包 ID 下复用缓存`() {
        val small = Unpooled.wrappedBuffer(byteArrayOf(0x05, 1))
        val large = Unpooled.wrappedBuffer(byteArrayOf(0x88.toByte(), 0x27))
        val unknown = Unpooled.wrappedBuffer(byteArrayOf(0x80.toByte()))

        val firstSmall = TestReader.readLightweight(small, "bungee", PacketDirection.INGRESS)?.fallbackPacketType
        val secondSmall = TestReader.readLightweight(small, "bungee", PacketDirection.INGRESS)?.fallbackPacketType
        val firstLarge = TestReader.readLightweight(large, "bungee", PacketDirection.INGRESS)?.fallbackPacketType
        val secondLarge = TestReader.readLightweight(large, "bungee", PacketDirection.INGRESS)?.fallbackPacketType
        val firstUnknown = TestReader.readLightweight(unknown, "bungee", PacketDirection.INGRESS)?.fallbackPacketType
        val secondUnknown = TestReader.readLightweight(unknown, "bungee", PacketDirection.INGRESS)?.fallbackPacketType
        val otherPlatform = TestReader.readLightweight(small, "velocity", PacketDirection.INGRESS)?.fallbackPacketType

        assertEquals("bungee.raw.ingress.5", firstSmall)
        assertEquals("bungee.raw.ingress.5000", firstLarge)
        assertEquals("bungee.raw.ingress.unknown", firstUnknown)
        assertSame(firstSmall, secondSmall)
        assertSame(firstLarge, secondLarge)
        assertSame(firstUnknown, secondUnknown)
        assertEquals("velocity.raw.ingress.5", otherPlatform)
    }
}
