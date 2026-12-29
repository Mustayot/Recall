package com.mustayot.recall.data

import android.app.Application
import com.mustayot.recall.core.backup.BackupLimits
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.backup.RestoreResult
import com.mustayot.recall.data.db.CardEntity
import com.mustayot.recall.data.db.DeckEntity
import com.mustayot.recall.data.db.DeckMembershipEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.MemoryStateEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.ReviewEventEntity
import com.mustayot.recall.data.db.SenseEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import kotlin.random.Random

/**
 * P4-01 压力与稳定性测量。
 *
 * **重要：本测试运行在 JVM/Robolectric 上，不是真机。** 结果只能说明"代码路径在给定数据规模下不崩、
 * 不 ANR、不丢数据"，不能替代真机性能结论。数值原样记录，不修改契约目标。
 *
 * 规模：普通 5k 词义 / 15k 卡 / 100k 事件；压力 30k 词形 / 50k 词义 / 150k 卡 / 1M 事件。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PerfScaleTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val t0: Long = ZonedDateTime.of(2026, 3, 10, 9, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun percentile(values: List<Long>, p: Double): Long {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        val index = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
        return sorted[index]
    }

    @Test
    fun measureNormalAndPressureScale() = runBlocking {
        val lines = mutableListOf<String>()
        lines += "# P4-01 性能实测（JVM/Robolectric，非真机）"
        lines += ""
        lines += "- 时间：" + java.time.ZonedDateTime.now()
        lines += "- 环境：Android Robolectric SDK 34 / Room3 3.0.0 / SQLite（framework 驱动）"
        lines += "- 注意：这些数字**不能**作为真机性能结论（契约 §14 明确模拟器测量不能替代真机）。"
        lines += ""

        runScenario(
            name = "普通规模 5k 词义 / 15k 卡 / 100k 事件",
            lexemes = 5_000,
            senses = 5_000,
            reviews = 100_000,
            lines = lines,
        )
        writeReport(lines)

        // The million-event scenario is opt-in because of its CPU and disk costs.
        val pressureEnabled = System.getProperty("recall.perf.pressure") == "true"
        if (pressureEnabled) {
            runScenario(
                name = "压力规模 30k 词形 / 50k 词义 / 150k 卡 / 1M 事件",
                lexemes = 30_000,
                senses = 50_000,
                reviews = 1_000_000,
                lines = lines,
            )
            writeReport(lines)
        } else {
            lines += "## 压力规模 30k 词形 / 50k 词义 / 150k 卡 / 1M 事件"
            lines += ""
            lines += "- **NOT RUN**（本轮未开启）。开启方式：`-Drecall.perf.pressure=true`。"
            lines += ""
            writeReport(lines)
        }
        println(lines.joinToString("\n"))
    }

    private fun writeReport(lines: List<String>) {
        val out = File("../../.temp/perf")
        out.mkdirs()
        File(out, "perf-report.md").writeText(lines.joinToString("\n"), Charsets.UTF_8)
    }

    private fun elapsedMillis(start: Long): Long = (System.nanoTime() - start) / 1_000_000

    private suspend fun runScenario(
        name: String,
        lexemes: Int,
        senses: Int,
        reviews: Int,
        lines: MutableList<String>,
    ) {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "perf-${UUID.randomUUID()}.db"
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        val random = Random(20261124)
        val time = MutableTimeProvider(t0)

        // ---- 1. 建库 + 灌数据（不计入冷启动指标，单独计时）
        val seedStart = System.nanoTime()
        val db = RecallDatabase.build(context, dbName)
        seed(db, lexemes, senses, reviews, random)
        val seedMillis = elapsedMillis(seedStart)
        db.close()

        // ---- 2. 冷启动：新实例打开并读到首页指标
        val coldStart = System.nanoTime()
        val opened = RecallDatabase.build(context, dbName)
        val settingsRepo = SettingsRepository(opened, time, systemZoneProvider = { zone })
        val catalog = CatalogRepository(opened, time)
        val study = StudyRepository(opened, settingsRepo, time)
        val metrics = study.homeMetrics()
        val coldStartMillis = elapsedMillis(coldStart)
        assertEquals(senses, metrics.totalSenses)

        // ---- 3. 队列首卡（含队列规划）
        val queueStart = System.nanoTime()
        val session = study.startSession(StudyMode.FORMAL, emptySet())
        val queueMillis = elapsedMillis(queueStart)
        val sessionId = session.sessionId
        var current = session.presentation

        // ---- 4. 评分 p95（至少 30 次）
        val rateTimes = mutableListOf<Long>()
        var guard = 0
        while (current != null && guard < 30) {
            val revealed = study.reveal(sessionId, current.sessionVersion) ?: break
            val start = System.nanoTime()
            study.rate(sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion)
            rateTimes += elapsedMillis(start)
            current = study.currentPresentation(sessionId)
            guard++
        }

        assertEquals(30, rateTimes.size)
        // ---- 5. 搜索 p95（30 次）
        val searchTimes = mutableListOf<Long>()
        repeat(30) { i ->
            val start = System.nanoTime()
            catalog.sensesMatching("word-${(i * 173) % 5000}", limit = 50)
            searchTimes += elapsedMillis(start)
        }

        // ---- 6. 单批 10k 导入
        val importRepo = ImportRepository(opened, catalog, MediaStore(File(context.filesDir, "perf"), opened, time), time)
        val json = buildImportJson(10_000)
        val importStart = System.nanoTime()
        val preview = importRepo.previewJson(json) as ImportResult.NeedsPreview
        val imported = importRepo.commit(preview.document, preview.preview, preview.fingerprint) as ImportResult.Committed
        val importMillis = elapsedMillis(importStart)
        assertEquals(10_000, imported.report.createdSenses)

        // ---- 7. 备份导出
        val backupFile = File(context.cacheDir, "perf-backup-${UUID.randomUUID()}.zip")
        val backup = com.mustayot.recall.data.backup.BackupRepository(
            databaseProvider = { opened },
            mediaStore = MediaStore(File(context.filesDir, "perf"), opened, time),
            timeProvider = time,
            dbFile = dbFile,
            baseDir = context.filesDir,
            appVersionName = "1.0.0",
            appVersionCode = 1,
        )
        val backupStart = System.nanoTime()
        val export = runCatching { backupFile.outputStream().use { backup.export(it, zone.id) } }
        val backupMillis = elapsedMillis(backupStart)
        val verification = if (export.isSuccess) {
            val verifyStart = System.nanoTime()
            val verified = backup.verify { backupFile.inputStream() }
            val verifyMillis = elapsedMillis(verifyStart)
            assertTrue(verified is RestoreResult.Verified)
            "verified in $verifyMillis ms"
        } else {
            // One million full review records exceed the existing data.json size cap.
            // Only the explicit size rejection is expected for the pressure fixture.
            val error = export.exceptionOrNull()!!
            if (reviews != 1_000_000 || error !is IllegalStateException ||
                error.message?.startsWith("data.json ") != true ||
                !error.message.orEmpty().contains(BackupLimits.MAX_DATA_ENTRY_BYTES.toString())
            ) throw error
            "export refused at the data.json limit, verification skipped"
        }

        val usedHeapMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024)

        lines += "## $name"
        lines += ""
        lines += "- 灌数据耗时：$seedMillis ms"
        lines += "- 冷启动（打开库 + 首页指标）：**$coldStartMillis ms**"
        lines += "- 队列首卡（startSession 到首张卡）：$queueMillis ms（含规划；样本 1 次，未取分位）"
        lines += "- 评分：样本 ${rateTimes.size} 次，p50=${percentile(rateTimes, 0.5)} ms，p95=**${percentile(rateTimes, 0.95)} ms**"
        lines += "- 搜索：样本 ${searchTimes.size} 次，p50=${percentile(searchTimes, 0.5)} ms，p95=**${percentile(searchTimes, 0.95)} ms**"
        lines += "- 单批 10k 导入：$importMillis ms（含校验预览 + 提交）"
        lines += "- Backup export took $backupMillis ms ($verification)"
        lines += "- JVM heap in use after the run was approximately $usedHeapMb MB"
        lines += "- 首页指标：待复习 ${metrics.dueReviews} / 学习中 ${metrics.dueLearning} / 待学新词义 ${metrics.newSensesAvailable} / 总词义 ${metrics.totalSenses}"
        lines += ""

        opened.close()
        backupFile.delete()
        context.deleteDatabase(dbName)
    }

    private suspend fun seed(db: RecallDatabase, lexemes: Int, senses: Int, reviews: Int, random: Random) {
        val dao = db.backupDao()
        val deckId = UUID.randomUUID().toString()
        dao.insertDecks(listOf(DeckEntity(deckId, "perf", t0, t0)))

        val lexemeRows = ArrayList<LexemeEntity>(lexemes)
        for (i in 0 until lexemes) {
            lexemeRows += LexemeEntity(
                id = "L%06d".format(i),
                displayText = "word-$i",
                normalizedKey = "word-$i",
                kind = "word",
                createdAtUtcMillis = t0,
                updatedAtUtcMillis = t0,
            )
        }
        lexemeRows.chunked(2000).forEach { dao.insertLexemes(it) }

        val senseRows = ArrayList<SenseEntity>(senses)
        for (i in 0 until senses) {
            senseRows += SenseEntity(
                id = "S%06d".format(i),
                lexemeId = "L%06d".format(i % lexemes),
                pos = PartOfSpeech.NOUN.code,
                meaningZh = "释义 $i",
                createdAtUtcMillis = t0,
                updatedAtUtcMillis = t0,
            )
        }
        senseRows.chunked(2000).forEach { dao.insertSenses(it) }

        val cardRows = ArrayList<CardEntity>(senses * 3)
        val memRows = ArrayList<MemoryStateEntity>(senses * 3)
        for (i in 0 until senses) {
            for (direction in CardDirection.entries) {
                val cardId = "C%06d-${direction.code}".format(i)
                cardRows += CardEntity(
                    id = cardId,
                    senseId = "S%06d".format(i),
                    direction = direction.code,
                    createdAtUtcMillis = t0,
                )
                // 2/3 的卡有记忆状态（到期时间散落在过去与未来），1/3 保持新卡
                if (i % 3 != 2) {
                    memRows += MemoryStateEntity(
                        cardId = cardId,
                        schedulerVersion = "fsrs-6",
                        state = if (direction == CardDirection.AUDIO_TO_MEANING) 1 else 2,
                        step = if (direction == CardDirection.AUDIO_TO_MEANING) 0 else null,
                        dueUtcMillis = t0 + random.nextLong(-30L * 86_400_000L, 30L * 86_400_000L),
                        lastReviewUtcMillis = t0 - random.nextLong(86_400_000L, 30L * 86_400_000L),
                        difficulty = 5.0,
                        stability = 10.0,
                        revision = 1,
                    )
                }
            }
        }
        cardRows.chunked(2000).forEach { dao.insertCards(it) }
        memRows.chunked(2000).forEach { dao.insertMemoryStates(it) }

        val membershipRows = (0 until senses).map {
            DeckMembershipEntity(deckId = deckId, senseId = "S%06d".format(it), addedAtUtcMillis = t0)
        }
        membershipRows.chunked(2000).forEach { dao.insertDeckMemberships(it) }

        val eventRows = ArrayList<ReviewEventEntity>(500)
        var written = 0
        var index = 0
        while (written < reviews) {
            eventRows.clear()
            val batch = minOf(500, reviews - written)
            for (j in 0 until batch) {
                val senseIndex = index % senses
                val cardId = "C%06d-en_to_zh".format(senseIndex)
                eventRows += ReviewEventEntity(
                    eventId = "E%09d".format(index),
                    presentationId = "E%09d".format(index),
                    cardId = cardId,
                    senseId = "S%06d".format(senseIndex),
                    sessionId = "perf-session",
                    direction = CardDirection.EN_TO_ZH.code,
                    rating = (index % 4) + 1,
                    reviewedAtUtcMillis = t0 - (index.toLong() * 60_000L),
                    learningDay = "2026-03-09",
                    schedulerVersion = "fsrs-6",
                    stateBefore = 2,
                    dueBeforeUtcMillis = t0,
                    stateAfter = 2,
                    dueAfterUtcMillis = t0 + 86_400_000L,
                    lastReviewAfterUtcMillis = t0,
                    intervalMillis = 86_400_000L,
                )
                index++
            }
            dao.insertReviewEvents(eventRows.toList())
            written += batch
        }
    }

    private fun buildImportJson(count: Int): String {
        val sb = StringBuilder()
        sb.append("""{"format":"recall.deck","schemaVersion":1,"deck":{"name":"perf-import"},"entries":[""")
        for (i in 0 until count) {
            if (i > 0) sb.append(',')
            sb.append(
                """{"word":"import-$i","kind":"word","pos":"noun","meaningZh":"导入释义 $i",""" +
                    """"pronunciations":[{"ipaUs":"/ɪmˈpɔːrt/","dialect":"en-US"}]}""",
            )
        }
        sb.append("]}")
        return sb.toString()
    }

}
