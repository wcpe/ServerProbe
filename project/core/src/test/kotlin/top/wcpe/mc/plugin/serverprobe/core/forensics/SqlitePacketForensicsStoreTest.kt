package top.wcpe.mc.plugin.serverprobe.core.forensics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import top.wcpe.mc.plugin.serverprobe.api.forensics.NetworkPacketQuery
import top.wcpe.mc.plugin.serverprobe.api.forensics.PacketDirection
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.TimeUnit

/** SQLite 取证队列、分页、保留、容量淘汰与启动准备状态测试。 */
class SqlitePacketForensicsStoreTest {

    @Test
    @DisplayName("异步单写后可按游标分页查询")
    fun asyncSingleWriterReturnsCursorPages(@TempDir directory: Path) {
        SqlitePacketForensicsStore(
            directory.resolve("packets.db"),
            batchSize = 2,
            hooks = SqlitePacketForensicsStore.Hooks(nowMs = { 4_000 }),
        ).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            store.enqueue(observation(1_000))
            store.enqueue(observation(2_000))
            store.enqueue(observation(3_000))
            assertTrue(store.awaitIdle(), store.status().unavailableReason)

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

    @Test
    @DisplayName("查询强制时间范围并限制每页最多100条")
    fun queryRejectsInvalidWindows(@TempDir directory: Path) {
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

    @Test
    @DisplayName("超过保留天数时按最早记录清理")
    fun expiredRecordsArePrunedFirst(@TempDir directory: Path) {
        val now = 10_000_000_000L
        SqlitePacketForensicsStore(
            databasePath = directory.resolve("packets.db"),
            retentionDays = 60,
            hooks = SqlitePacketForensicsStore.Hooks(nowMs = { now }),
        ).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            store.enqueue(observation(now - 61L * DAY_MILLIS))
            store.enqueue(observation(now))
            assertTrue(store.awaitIdle(), store.status().unavailableReason)

            val page = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(now).limit(100).build())
            assertEquals(listOf(now), page.records.map { it.capturedAtMs })
        }
    }

    @Test
    @DisplayName("运行期刚超限时只淘汰必要旧记录并保留大多数记录")
    fun slightlyOversizedRuntimePruneKeepsMostRecords(@TempDir directory: Path) {
        val maxBytes = 384L * 1_024L
        SqlitePacketForensicsStore(
            databasePath = directory.resolve("packets.db"),
            maxDatabaseBytes = maxBytes,
            batchSize = 10,
            hooks = SqlitePacketForensicsStore.Hooks(nowMs = { 10 }),
        ).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            repeat(10) { index -> store.enqueue(observation(index.toLong(), payloadSize = 48 * 1_024)) }
            val drained = store.awaitIdle(timeoutMillis = 60_000)
            val status = store.status()
            assertTrue(
                drained,
                "写入队列未在 60s 内排空：available=${status.available} dropped=${status.droppedRecords} 原因=${status.unavailableReason}",
            )

            val page = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(10).limit(100).build())
            assertTrue(page.records.size >= 4, "刚超限不应删到只剩一两条，实际=${page.records.size}")
            assertEquals(9L, page.records.first().capturedAtMs)
            val liveBytes = liveDatabaseBytes(directory.resolve("packets.db"))
            assertTrue(liveBytes <= maxBytes, "有效数据水位=$liveBytes 物理大小=${store.databaseBytes()}")
        }
    }

    @Test
    @DisplayName("启动整理刚超限时保留大多数既有记录")
    fun slightlyOversizedStartupCompactKeepsMostRecords(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        val seededBytes: Long
        SqlitePacketForensicsStore(
            databasePath = db,
            maxDatabaseBytes = 64L * 1_024L * 1_024L,
            batchSize = 10,
            hooks = SqlitePacketForensicsStore.Hooks(nowMs = { 10 }),
        ).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            repeat(10) { index -> store.enqueue(observation(index.toLong(), payloadSize = 48 * 1_024)) }
            assertTrue(store.awaitIdle(timeoutMillis = 60_000), store.status().unavailableReason)
            seededBytes = liveDatabaseBytes(db)
            assertTrue(seededBytes > 384L * 1_024L, "种子库过小，无法构成超限场景：$seededBytes")
        }

        SqlitePacketForensicsStore(
            databasePath = db,
            maxDatabaseBytes = seededBytes - 1_024L,
            batchSize = 10,
            hooks = SqlitePacketForensicsStore.Hooks(nowMs = { 10 }),
        ).use { store ->
            assertTrue(store.awaitReady(timeoutMillis = 60_000), store.status().unavailableReason)
            val page = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(10).limit(100).build())
            assertTrue(page.records.size >= 8, "启动整理刚超限不应删到只剩一两条，实际=${page.records.size}")
            assertEquals(9L, page.records.first().capturedAtMs)
        }
    }

    @Test
    @DisplayName("启动整理期间不报告就绪也不接收写入")
    fun startupPreparingDoesNotReportReadyOrAcceptWrites(@TempDir directory: Path) {
        val compactEntered = CountDownLatch(1)
        val releaseCompact = CountDownLatch(1)
        val store = SqlitePacketForensicsStore(
            databasePath = directory.resolve("packets.db"),
            hooks = SqlitePacketForensicsStore.Hooks(
                startupCompactor = {
                    compactEntered.countDown()
                    // 与上方 await 同口径：慢盘上等待窗口要够宽
                    if (!releaseCompact.await(30, TimeUnit.SECONDS)) {
                        error("测试未及时释放启动整理")
                    }
                },
            ),
        )
        try {
            val now = System.currentTimeMillis()
            // 预算给足 30 秒：启动整理要等库初始化（建 schema/索引）完成，机械盘高负载或
            // CI 慢 runner 上 5 秒会假红（本机实测全量并发跑时偶发失败、隔离执行必过）。
            assertTrue(compactEntered.await(30, TimeUnit.SECONDS), "启动整理未开始")
            assertTrue(store.isPreparing())
            assertFalse(store.status().available)
            repeat(100) { assertFalse(store.enqueue(observation(now - 1)), "整理期不得假装接收写入") }
            assertEquals(0L, store.status().droppedRecords, "整理期拒绝写入不应计入队列溢出丢弃")

            releaseCompact.countDown()
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            assertTrue(store.enqueue(observation(now)))
            assertTrue(store.awaitIdle(), store.status().unavailableReason)
            val page = store.query(NetworkPacketQuery.builder().sinceMs(now - 10).untilMs(now + 10).limit(100).build())
            assertEquals(listOf(now), page.records.map { it.capturedAtMs })
        } finally {
            releaseCompact.countDown()
            store.close()
        }
    }

    @Test
    @DisplayName("驱动与库初始化在写线程内执行")
    fun databaseInitializationRunsInsideWriterThread(@TempDir directory: Path) {
        val driverThreadName = AtomicReference<String>()
        SqlitePacketForensicsStore(
            directory.resolve("packets.db"),
            hooks = SqlitePacketForensicsStore.Hooks(
                driverLoader = {
                    driverThreadName.set(Thread.currentThread().name)
                    Class.forName("org.sqlite.JDBC")
                },
            ),
        ).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            assertEquals("ServerProbe-Forensics-SQLite", driverThreadName.get(), "SQLite 冷启动磁盘初始化不得占用调用方线程")
        }
    }

    @Test
    @DisplayName("驱动缺失时明确降级")
    fun missingDriverDegradesClearly(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        val attempts = AtomicInteger()
        val warnings = AtomicInteger()
        val warned = CountDownLatch(1)
        SqlitePacketForensicsStore(
            databasePath = db,
            hooks = SqlitePacketForensicsStore.Hooks(
                driverLoader = {
                    attempts.incrementAndGet()
                    throw ClassNotFoundException("org.sqlite.JDBC")
                },
                onWarning = {
                    warnings.incrementAndGet()
                    warned.countDown()
                },
            ),
        ).use { store ->
            assertTrue(warned.await(5, TimeUnit.SECONDS), "驱动加载失败后应通知调用方")
            assertFalse(store.isPreparing())
            assertFalse(store.status().available)
            assertFalse(store.status().unavailableReason.isNullOrBlank())
            assertFalse(store.enqueue(observation(1_000)))
        }
        assertEquals(1, attempts.get())
        assertEquals(1, warnings.get())
        assertFalse(Files.exists(db), "驱动缺失时不应继续建库")
    }

    @Test
    @DisplayName("新建库启用incremental自动页回收")
    fun newDatabaseUsesIncrementalAutoVacuum(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        SqlitePacketForensicsStore(db).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            assertEquals(2, queryPragma(db, "auto_vacuum"), "auto_vacuum 应为 INCREMENTAL(2)")
        }
    }

    @Test
    @DisplayName("存量库启动时迁移为incremental模式")
    fun existingDatabaseMigratesToIncrementalMode(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE seed(value TEXT)")
                statement.execute("INSERT INTO seed VALUES ('x')")
            }
        }
        SqlitePacketForensicsStore(db).use { store ->
            assertTrue(store.awaitReady(timeoutMillis = 30_000), store.status().unavailableReason)
            assertEquals(2, queryPragma(db, "auto_vacuum"), "启动整理应把旧库迁移为 INCREMENTAL(2)")
        }
    }

    @Test
    @DisplayName("活动状态随开启与关闭切换")
    fun activeStateChangesAcrossReadyAndClose(@TempDir directory: Path) {
        val store = SqlitePacketForensicsStore(directory.resolve("packets.db"))
        assertTrue(store.awaitReady(), store.status().unavailableReason)
        assertTrue(store.isActive(), "整理完成后的库应是活动状态")
        store.close()
        assertFalse(store.isActive(), "关闭后不应再是活动状态")
    }

    @Test
    @DisplayName("关闭后拒绝入队")
    fun closedStoreRejectsEnqueue(@TempDir directory: Path) {
        val store = SqlitePacketForensicsStore(directory.resolve("packets.db"))
        assertTrue(store.awaitReady(), store.status().unavailableReason)
        assertTrue(store.enqueue(observation(1_000)))
        store.close()
        assertFalse(store.enqueue(observation(2_000)), "关闭后入队必须失败")
    }

    @Test
    @DisplayName("运行期保留期配置变更后按最新期限清理")
    fun retentionProviderUsesLatestConfiguredDays(@TempDir directory: Path) {
        val now = AtomicLong(30L * 24L * 60L * 60L * 1000L)
        var configuredRetentionDays = 30
        SqlitePacketForensicsStore(
            directory.resolve("packets.db"),
            retentionDays = 30,
            hooks = SqlitePacketForensicsStore.Hooks(
                nowMs = now::get,
                retentionDaysProvider = { configuredRetentionDays },
            ),
        ).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            assertTrue(store.enqueue(observation(now.get() - 8L * 24L * 60L * 60L * 1000L)))
            assertTrue(store.awaitIdle(), "首条记录应落库")

            configuredRetentionDays = 7
            now.addAndGet(61_000L)
            assertTrue(store.enqueue(observation(now.get())))
            assertTrue(store.awaitIdle(), "登记缩限的第二批应落库")
            now.addAndGet(61_000L)
            assertTrue(store.enqueue(observation(now.get())))
            assertTrue(store.awaitIdle(), "缩限稳定后的第三批应落库")

            val page = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(now.get()).limit(10).build())
            assertEquals(
                listOf(now.get(), now.get() - 61_000L),
                page.records.map { it.capturedAtMs },
                "缩短保留期后旧证据应按最新配置删除，新证据仍保留",
            )
        }
    }

    @Test
    @DisplayName("保留期缩短后回退不会误删历史记录")
    fun retentionDecreaseRollbackDoesNotDeleteHistory(@TempDir directory: Path) {
        val now = AtomicLong(30L * 24L * 60L * 60L * 1000L)
        var configuredRetentionDays = 30
        val oldCapturedAt = now.get() - 8L * 24L * 60L * 60L * 1000L
        SqlitePacketForensicsStore(
            directory.resolve("packets.db"),
            retentionDays = 30,
            hooks = SqlitePacketForensicsStore.Hooks(
                nowMs = now::get,
                retentionDaysProvider = { configuredRetentionDays },
            ),
        ).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            assertTrue(store.enqueue(observation(oldCapturedAt)))
            assertTrue(store.awaitIdle(), "首条记录应落库")

            configuredRetentionDays = 7
            now.addAndGet(61_000L)
            assertTrue(store.enqueue(observation(now.get())))
            assertTrue(store.awaitIdle(), "缩限观察窗口内的写入应落库")
            configuredRetentionDays = 30
            now.addAndGet(61_000L)
            assertTrue(store.enqueue(observation(now.get())))
            assertTrue(store.awaitIdle(), "配置回退后的写入应落库")

            val page = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(now.get()).limit(10).build())
            assertTrue(page.records.any { it.capturedAtMs == oldCapturedAt }, "下发缩限后若配置回退，历史证据不得被删除")
        }
    }

    @Test
    @DisplayName("启动整理会回收空闲页占用的磁盘空间")
    fun startupCompactReclaimsFreelistDiskSpace(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        val now = System.currentTimeMillis()
        SqlitePacketForensicsStore(db, maxDatabaseBytes = 16L * 1_024L * 1_024L * 1_024L).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            repeat(60) { index -> assertTrue(store.enqueue(observation(now + index, payloadSize = 2_048))) }
            assertTrue(store.awaitIdle(), "初始批量写入应落库")
        }
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout=5000")
                statement.executeUpdate("DELETE FROM network_packet_records WHERE id > 5")
                statement.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            }
        }
        val beforeBytes = Files.size(db)
        val maxBytes = beforeBytes - 1_024L
        assertTrue(liveDatabaseBytes(db) < maxBytes, "测试前置要求有效数据低于上限而物理文件受空闲页影响仍超限")

        SqlitePacketForensicsStore(db, maxDatabaseBytes = maxBytes).use { store ->
            assertTrue(store.awaitReady(timeoutMillis = 30_000), store.status().unavailableReason)
            assertTrue(Files.size(db) < beforeBytes, "启动整理应回收空闲页，整理前=$beforeBytes 整理后=${Files.size(db)}")
            val page = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(now + 1_000).limit(100).build())
            assertEquals(5, page.records.size, "回收空闲页不得误删仍有效的证据")
        }
    }

    @Test
    @DisplayName("增量回收会完整消费空闲页清单")
    fun incrementalVacuumReclaimsFreelistBeyondFirstPage(@TempDir directory: Path) {
        val db = directory.resolve("packets.db")
        val clock = AtomicLong(System.currentTimeMillis())
        val store = SqlitePacketForensicsStore(
            db,
            retentionDays = 1,
            maxDatabaseBytes = 16L * 1_024L * 1_024L * 1_024L,
            hooks = SqlitePacketForensicsStore.Hooks(nowMs = clock::get),
        )
        try {
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            val now = clock.get()
            repeat(80) { index ->
                assertTrue(store.enqueue(observation(now + index, payloadSize = 2_048)))
            }
            assertTrue(store.awaitIdle(), "批量写入应落库")
            val before = store.query(NetworkPacketQuery.builder().sinceMs(now).untilMs(now + 100).limit(100).build())
            assertEquals(80, before.records.size)

            // 同时越过保留窗口和清理间隔，确保确实删除了旧页。
            val fresh = clock.addAndGet(TimeUnit.DAYS.toMillis(2))
            assertTrue(store.enqueue(observation(fresh)))
            assertTrue(store.awaitIdle(), "触发过期清理的写入应落库")
            val after = store.query(NetworkPacketQuery.builder().sinceMs(now).untilMs(fresh + 1).limit(100).build())
            assertEquals(listOf(fresh), after.records.map { it.capturedAtMs })
            val freelist = queryPragma(db, "freelist_count")
            assertTrue(freelist <= 2, "增量回收不应只释放第一页，剩余空闲页=$freelist")
        } finally {
            store.close()
        }
    }

    /** 用独立连接读取主库有效页水位（已用页 × 页大小）。 */
    private fun liveDatabaseBytes(db: Path): Long =
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { connection ->
            val pageSize = queryPragma(connection, "page_size").toLong()
            val pageCount = queryPragma(connection, "page_count").toLong()
            val freelistCount = queryPragma(connection, "freelist_count").toLong()
            (pageCount - freelistCount).coerceAtLeast(0) * pageSize
        }

    /** 用独立只读连接直接读取库的 pragma 值。 */
    private fun queryPragma(db: Path, pragma: String): Int =
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { connection ->
            queryPragma(connection, pragma)
        }

    private fun queryPragma(connection: java.sql.Connection, pragma: String): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA $pragma").use { result ->
                result.next()
                result.getInt(1)
            }
        }


    @Test
    @DisplayName("channel 过滤精确匹配且参数化查询免疫注入")
    fun channelFilterAndInjectionResistance(@TempDir directory: Path) {
        SqlitePacketForensicsStore(
            directory.resolve("packets.db"),
            hooks = SqlitePacketForensicsStore.Hooks(nowMs = { 4_000 }),
        ).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            store.enqueue(observation(1_000).copy(channel = "minecraft:brand"))
            store.enqueue(observation(2_000))
            assertTrue(store.awaitIdle())

            val filtered = store.query(
                NetworkPacketQuery.builder().sinceMs(0).untilMs(4_000).limit(50).channel("minecraft:brand").build()
            )
            assertEquals(listOf(1_000L), filtered.records.map { it.capturedAtMs })

            // 注入风格过滤值必须被当普通字符串处理：不报错、不泄露任何记录
            val injection = store.query(
                NetworkPacketQuery.builder().sinceMs(0).untilMs(4_000).limit(50)
                    .channel("' OR 1=1 --")
                    .playerName("'; DROP TABLE packets; --")
                    .build()
            )
            assertEquals(0, injection.records.size)
            assertFalse(injection.hasNextPage)

            // 注入尝试后表仍完好：原有记录照常可查
            val after = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(4_000).limit(50).build())
            assertEquals(2, after.records.size)
        }
    }

    @Test
    @DisplayName("游标越界返回空页且不再有下一页")
    fun cursorBeyondLastReturnsEmptyPage(@TempDir directory: Path) {
        SqlitePacketForensicsStore(
            directory.resolve("packets.db"),
            hooks = SqlitePacketForensicsStore.Hooks(nowMs = { 4_000 }),
        ).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            store.enqueue(observation(1_000))
            assertTrue(store.awaitIdle())

            val page = store.query(
                NetworkPacketQuery.builder().sinceMs(0).untilMs(4_000).limit(50)
                    .cursorCapturedAtMs(500)
                    .cursorId(Long.MAX_VALUE)
                    .build()
            )
            assertEquals(0, page.records.size)
            assertFalse(page.hasNextPage)
        }
    }

    @Test
    @DisplayName("空库查询返回空页")
    fun emptyStoreReturnsEmptyPage(@TempDir directory: Path) {
        SqlitePacketForensicsStore(
            directory.resolve("packets.db"),
            hooks = SqlitePacketForensicsStore.Hooks(nowMs = { 4_000 }),
        ).use { store ->
            assertTrue(store.awaitReady(), store.status().unavailableReason)
            val page = store.query(NetworkPacketQuery.builder().sinceMs(0).untilMs(4_000).limit(50).build())
            assertEquals(0, page.records.size)
            assertFalse(page.hasNextPage)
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
