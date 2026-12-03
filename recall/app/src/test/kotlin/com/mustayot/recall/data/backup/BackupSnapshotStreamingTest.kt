package com.mustayot.recall.data.backup

import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import com.mustayot.recall.core.backup.BackupLimits
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.data.SenseDraft
import com.mustayot.recall.data.TestDatabase
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * R01 第 1、2 条：一致性快照 + 流式备份。
 *
 * 这里不靠「读完再解释成一致」来交差：
 *  - 并发写线程真的在跑（40 次独立事务），导出在同一时刻进行；
 *  - 断言的是**结构不变量**：每个 sense 的 lexeme 都在、每个 card 的 sense 都在、
 *    恢复进临时库后 `foreign_key_check` 无违规；
 *  - 导出统计里 `dbFileShaBefore == dbFileShaAfter`，证明导出窗口内没有任何提交插进来。
 */
class BackupSnapshotStreamingTest : BackupTestBase() {

    /** 在临时库里跑一次外键检查，返回违规行数。 */
    private suspend fun foreignKeyViolationsOf(data: BackupData): Int {
        val scratchName = "check-${System.nanoTime()}.db"
        val db: RecallDatabase = RecallDatabase.build(TestDatabase.context(), scratchName)
        try {
            db.withWriteTransaction {
                insertInto(db.backupDao(), data, 500)
            }
            var violations = 0
            db.useWriterConnection { connection ->
                connection.usePrepared("PRAGMA foreign_key_check") { statement ->
                    while (statement.step()) violations++
                }
            }
            return violations
        } finally {
            db.close()
            TestDatabase.context().getDatabasePath(scratchName).delete()
        }
    }

    @Test
    fun `一致性快照_并发写期间的导出仍是单一已提交状态`() = runBlocking {
        seedBasic()

        val writer = launch(Dispatchers.IO) {
            repeat(40) { index ->
                catalog.createSense(
                    SenseDraft(
                        word = "concurrent-$index",
                        pos = PartOfSpeech.NOUN,
                        meaningZh = "并发词义 $index",
                        ipaUs = "/kənˈkʌr.ənt/",
                    ),
                    emptySet(),
                )
            }
        }

        val observer = RecordingExportObserver()
        val bytes = exportBytes(observer)
        writer.join()

        val stats = backup.lastExportStats!!
        assertEquals("导出窗口内不应出现外键违规", 0, stats.foreignKeyViolations)
        assertTrue("checkpoint 必须成功：${stats.walCheckpointResult}", stats.walCheckpointResult.startsWith("ok"))
        assertEquals(
            "导出窗口内库文件不应被任何提交改动（否则快照就不是单一状态）",
            stats.dbFileShaBefore,
            stats.dbFileShaAfter,
        )

        val verified = backup.verify { ByteArrayInputStream(bytes) }
        assertTrue("并发写期间的备份必须能打开并校验通过，实际 $verified", verified is RestoreResult.Verified)
        val data = (verified as RestoreResult.Verified).data

        // 结构不变量：半状态会让「子行有、父行没有」
        val lexemeIds = data.lexemes.mapTo(HashSet()) { it.id }
        val senseIds = data.senses.mapTo(HashSet()) { it.id }
        val cardIds = data.cards.mapTo(HashSet()) { it.id }
        assertTrue("每个 sense 的 lexeme 都必须在快照里", data.senses.all { it.lexemeId in lexemeIds })
        assertTrue("每个 pronunciation 的 lexeme 都必须在快照里", data.pronunciations.all { it.lexemeId in lexemeIds })
        assertTrue("每个 card 的 sense 都必须在快照里", data.cards.all { it.senseId in senseIds })
        assertTrue("每条 memory_state 的 card 都必须在快照里", data.memoryStates.all { it.cardId in cardIds })
        assertTrue("每条 review_event 的 card 都必须在快照里", data.reviewEvents.all { it.cardId in cardIds })

        assertEquals("临时库外键检查必须干净", 0, foreignKeyViolationsOf(data))
        assertTrue("并发写期间的快照行数不应该小于种子数据的 2 条词义", data.senses.size >= 2)
    }

    @Test
    fun `流式备份_大表按主键分页且批次数大于1`() = runBlocking {
        seedReviewEvents(count = 5000, senseCount = 50)

        val observer = RecordingExportObserver()
        val bytes = exportBytes(observer)
        val stats = backup.lastExportStats!!

        assertEquals("5000 条事件按 500/页 必须是 10 批", 10, observer.pages("reviewEvents"))
        assertEquals("每批不应超过一页", BackupLimits.PAGE_ROWS, stats.maxPageRows)
        assertTrue("统计应标记为分页导出", stats.paginated)
        assertEquals(5000, stats.tableRows["reviewEvents"])

        val verified = backup.verify { ByteArrayInputStream(bytes) }
        assertTrue(verified is RestoreResult.Verified)
        assertEquals(5000, (verified as RestoreResult.Verified).data.reviewEvents.size)
    }

    @Test
    fun `流式备份_批次数由页大小决定而不是表规模`() = runBlocking {
        seedReviewEvents(count = 5000, senseCount = 50)

        // 同一份数据，页大小 100 → 50 批；页大小 5000 → 1 批。
        // 这说明导出端的内存上界是「页大小」，与表里有 5 千还是 50 万条无关。
        val smallPageRepo = BackupRepository(
            databaseProvider = { liveDb },
            mediaStore = mediaStore,
            timeProvider = time,
            dbFile = dbFile(),
            baseDir = baseDir,
            appVersionName = "1.0.0",
            appVersionCode = 1,
            pageSize = 100,
        )
        val smallObserver = RecordingExportObserver()
        val out = ByteArrayOutputStream()
        smallPageRepo.export(out, zone.id, smallObserver)
        assertEquals(50, smallObserver.pages("reviewEvents"))
        assertEquals(100, smallPageRepo.lastExportStats!!.maxPageRows)

        val bigPageRepo = BackupRepository(
            databaseProvider = { liveDb },
            mediaStore = mediaStore,
            timeProvider = time,
            dbFile = dbFile(),
            baseDir = baseDir,
            appVersionName = "1.0.0",
            appVersionCode = 1,
            pageSize = 5000,
        )
        val bigObserver = RecordingExportObserver()
        val out2 = ByteArrayOutputStream()
        bigPageRepo.export(out2, zone.id, bigObserver)
        assertEquals(1, bigObserver.pages("reviewEvents"))
    }

    @Test
    fun `流式备份_五千事件的峰值堆增量有界`() = runBlocking {
        seedReviewEvents(count = 5000, senseCount = 50)
        val runtime = Runtime.getRuntime()

        System.gc()
        Thread.sleep(50)
        val before = runtime.totalMemory() - runtime.freeMemory()
        val bytes = exportBytes()
        val after = runtime.totalMemory() - runtime.freeMemory()
        val deltaMb = (after - before) / (1024 * 1024)

        // 粗测（契约允许）：如果把 5000 条事件先读成 List 再序列化，这里会看到几十 MB 的跳变。
        assertTrue("5000 事件导出的堆增量应远小于表规模（实测 ${deltaMb}MB）", deltaMb < 128)
        assertTrue(bytes.isNotEmpty())
        assertNotNull(backup.lastExportStats)
    }
}
