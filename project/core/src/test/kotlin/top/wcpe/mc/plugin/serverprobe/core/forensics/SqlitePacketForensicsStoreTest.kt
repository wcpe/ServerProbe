package top.wcpe.mc.plugin.serverprobe.core.forensics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketQuery
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.nio.file.Path

/** SQLite 取证队列、分页、保留与驱动降级测试。 */
class SqlitePacketForensicsStoreTest {

    /** 单写线程应按批次落库，并按游标返回不重复的降序页面。 */
    @Test
    fun `异步单写后可按游标分页查询`(@TempDir directory: Path) {
        val warnings = mutableListOf<String>()
        SqlitePacketForensicsStore(
            directory.resolve("packets.db"),
            batchSize = 2,
            nowMs = { 4_000 },
            onWarning = warnings::add,
        ).use { store ->
            store.enqueue(observation(1_000))
            store.enqueue(observation(2_000))
            store.enqueue(observation(3_000))
            assertTrue(store.awaitIdle(), "$warnings ${store.status().unavailableReason}")

            val first = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(4_000).limit(2).build())
            assertEquals(listOf(3_000L, 2_000L), first.records.map { it.capturedAtMs })
            assertTrue(first.hasNextPage)

            val second = store.query(
                NetworkPacketQuery.builder()
                    .sinceMs(0)
                    .untilMs(4_000)
                    .limit(2)
                    .cursorCapturedAtMs(first.nextCursorCapturedAtMs)
                    .cursorId(first.nextCursorId)
                    .build()
            )
            assertEquals(listOf(1_000L), second.records.map { it.capturedAtMs })
            assertFalse(second.hasNextPage)
        }
    }

    /** 时间范围缺失、倒置或超过单页上限必须拒绝，避免事故查询扩大为全表扫描。 */
    @Test
    fun `查询强制时间范围并限制每页最多100条`(@TempDir directory: Path) {
        SqlitePacketForensicsStore(directory.resolve("packets.db")).use { store ->
            assertThrows(IllegalArgumentException::class.java) {
                store.query(NetworkPacketQuery.builder().untilMs(1_000).limit(1).build())
            }
            assertThrows(IllegalArgumentException::class.java) {
                store.query(NetworkPacketQuery.builder().sinceMs(2_000).untilMs(1_000).limit(1).build())
            }
            assertThrows(IllegalArgumentException::class.java) {
                store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(1_000).limit(101).build())
            }
        }
    }

    /** 超过保留天数的证据必须先于新记录清理。 */
    @Test
    fun `超过保留天数时按最早记录清理`(@TempDir directory: Path) {
        val now = 10_000_000_000L
        SqlitePacketForensicsStore(
            databasePath = directory.resolve("packets.db"),
            retentionDays = 60,
            nowMs = { now },
        ).use { store ->
            store.enqueue(observation(now - 61L * DAY_MILLIS))
            store.enqueue(observation(now))
            assertTrue(store.awaitIdle(), store.status().unavailableReason)

            val page = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(now).limit(100).build())
            assertEquals(listOf(now), page.records.map { it.capturedAtMs })
        }
    }

    /** 数据库物理文件超过上限时必须持续删除最早记录，保留最新证据。 */
    @Test
    fun `数据库超过体积上限时删除最早记录`(@TempDir directory: Path) {
        SqlitePacketForensicsStore(
            databasePath = directory.resolve("packets.db"),
            maxDatabaseBytes = 512L * 1_024L,
            batchSize = 1,
            nowMs = { 10 },
        ).use { store ->
            repeat(10) { index -> store.enqueue(observation(index.toLong(), payloadSize = 64 * 1_024)) }
            // 本用例 batchSize=1,10 条记录逐批提交且溢出批会连续执行 VACUUM + WAL checkpoint(TRUNCATE);
            // 慢 runner(Windows CI,首次触盘 + 杀毒扫描)上实测可能超出 awaitIdle 默认 5 秒预算,
            // 该默认值面向运行期,测试不适用——显式给足预算,并让失败信息可诊断(issue #39)。
            val drained = store.awaitIdle(timeoutMillis = 60_000)
            val status = store.status()
            assertTrue(
                drained,
                "写入队列未在 60s 内排空：available=${status.available} dropped=${status.droppedRecords} 原因=${status.unavailableReason}",
            )

            val page = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(10).limit(100).build())
            assertTrue(page.records.isNotEmpty())
            assertEquals(9L, page.records.first().capturedAtMs)
            assertTrue(store.databaseBytes() <= 512L * 1_024L, "实际大小=${store.databaseBytes()}")
        }
    }

    /** 驱动不可用时不得阻断进程，取证状态必须明确降级且记录不可入队。 */
    @Test
    fun `驱动缺失时明确降级`(@TempDir directory: Path) {
        val warnings = mutableListOf<String>()
        SqlitePacketForensicsStore(
            databasePath = directory.resolve("packets.db"),
            driverLoader = { throw ClassNotFoundException("org.sqlite.JDBC") },
            onWarning = warnings::add,
        ).use { store ->
            assertFalse(store.status().available)
            assertFalse(store.enqueue(observation(1_000)))
            assertTrue(warnings.single().contains("SQLite JDBC 驱动"))
        }
    }

    /** 新建库必须在建表前生效 incremental auto-vacuum，删除页才进 freelist 供增量回收。 */
    @Test
    fun `新建库启用incremental自动页回收`(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        SqlitePacketForensicsStore(db).use {
            assertEquals(2, queryPragma(db, "auto_vacuum"), "auto_vacuum 应为 INCREMENTAL(2)")
        }
    }

    /** 存量 NONE(0) 模式旧库在启动整理后必须迁移为 INCREMENTAL(2)，否则增量回收永远无页可收。 */
    @Test
    fun `存量库启动时迁移为incremental模式`(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        // 先以 NONE 模式建一个带数据的旧库（模拟生产存量：auto_vacuum 从未生效）
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE seed(value TEXT)")
                statement.execute("INSERT INTO seed VALUES ('x')")
            }
        }
        SqlitePacketForensicsStore(db).use {
            // 启动整理（迁移）在写线程异步执行、不阻塞启用——轮询等待其落地，而非假定同步完成。
            // 轮询间隔放宽到 1s：过密的只读连接会与 VACUUM 争锁、反而拖慢迁移本身。
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
            var mode = queryPragma(db, "auto_vacuum")
            while (mode != 2 && System.nanoTime() < deadline) {
                Thread.sleep(1_000)
                mode = queryPragma(db, "auto_vacuum")
            }
            assertEquals(2, mode, "启动整理应把旧库迁移为 INCREMENTAL(2)")
        }
    }

    /** 运行期开关：新建的库处于活动状态，close 后不再活动，用于支撑 /probe forensics on|off 判重。 */
    @Test
    fun `活动状态随开启与关闭切换`(@TempDir directory: Path) {
        val store = SqlitePacketForensicsStore(directory.resolve("packets.db"))
        assertTrue(store.isActive(), "新建库应是活动状态")
        store.close()
        assertFalse(store.isActive(), "关闭后不应再是活动状态")
    }

    /** 关闭后不得再入队，避免 /probe forensics off 之后仍把记录送进已释放的库。 */
    @Test
    fun `关闭后拒绝入队`(@TempDir directory: Path) {
        val store = SqlitePacketForensicsStore(directory.resolve("packets.db"))
        assertTrue(store.enqueue(observation(1_000)))
        store.close()
        assertFalse(store.enqueue(observation(2_000)), "关闭后入队必须失败")
    }

    /** 用独立只读连接直接读取库的 pragma 值。 */
    private fun queryPragma(db: Path, pragma: String): Int =
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA $pragma").use { result ->
                    result.next()
                    result.getInt(1)
                }
            }
        }

    private fun observation(capturedAtMs: Long, payloadSize: Int = 3): PacketForensicsObservation {
        val bytes = ByteArray(payloadSize) { 'a'.code.toByte() }
        val captured = PacketCapturePolicy(setOf("LoginPayload"), emptySet(), payloadSize)
            .capture("LoginPayload", null, bytes)
        return PacketForensicsObservation(
            capturedAtMs = capturedAtMs,
            direction = PacketDirection.INGRESS,
            playerUuid = "00000000-0000-0000-0000-000000000001",
            playerName = "Probe",
            ip = "203.0.113.7",
            packetType = "LoginPayload",
            channel = null,
            payload = captured,
        )
    }

    private companion object {
        private const val DAY_MILLIS = 24L * 60L * 60L * 1_000L
    }
}
