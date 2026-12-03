package com.mustayot.recall.data.backup

import android.app.Application
import com.mustayot.recall.core.backup.BackupPaths
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.CatalogRepository
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.Presentation
import com.mustayot.recall.data.RateResult
import com.mustayot.recall.data.SenseDraft
import com.mustayot.recall.data.SettingsRepository
import com.mustayot.recall.data.StudyRepository
import com.mustayot.recall.data.TestDatabase
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 覆盖契约：§7 P2（备份含逻辑数据、媒体、配置和哈希；先校验临时库、保留原数据备份；异常不破坏原库）、
 * §14 P2-03（完整备份往返、损坏包、缺文件、恢复失败保留旧数据）。
 *
 * 验证方式：真实 Room3 库造数据（含一次正式评分与一个媒体文件）→ `export` 到内存 →
 * `verify` 校验哈希与计数 → `restoreIntoScratch` 重建临时库并与 manifest 逐项比对行数 →
 * 篡改一个媒体字节 / 删掉一个媒体文件后 `verify` 必须返回 Corrupt 且不写库。
 *
 * 已知局限：
 *  - 没有覆盖"磁盘空间不足"与"进程中断"（无法在单测里制造），只覆盖损坏包与缺文件两类失败。
 *  - `swapDatabases` 的文件替换行为只做"临时库行数正确"的间接验证，未在单测里真正替换主库文件。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupRepositoryTest {

    private lateinit var dbt: TestDatabase
    private lateinit var db: RecallDatabase
    private lateinit var time: MutableTimeProvider
    private lateinit var settings: SettingsRepository
    private lateinit var catalog: CatalogRepository
    private lateinit var study: StudyRepository
    private lateinit var mediaStore: MediaStore
    private lateinit var backup: BackupRepository
    private lateinit var mediaDir: File
    private lateinit var scratchDir: File

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val t0: Long = ZonedDateTime.of(2026, 3, 10, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
    private val audioBytes = byteArrayOf(0x49, 0x44, 0x33, 0x04, 0x00, 0x11, 0x22, 0x33)

    @Before
    fun setUp() {
        dbt = TestDatabase.create()
        db = dbt.db
        time = MutableTimeProvider(t0)
        settings = SettingsRepository(db, time, systemZoneProvider = { zone })
        catalog = CatalogRepository(db, time)
        study = StudyRepository(db, settings, time)
        mediaDir = TestDatabase.tempDir("backup-media")
        scratchDir = TestDatabase.tempDir("backup-scratch")
        mediaStore = MediaStore(mediaDir, db, time)
        backup = BackupRepository(
            databaseProvider = { db },
            mediaStore = mediaStore,
            timeProvider = time,
            dbFile = TestDatabase.context().getDatabasePath(dbt.name),
            baseDir = scratchDir,
            appVersionName = "1.0.0",
            appVersionCode = 1,
        )
    }

    @After
    fun tearDown() {
        dbt.closeAndDelete()
        mediaDir.deleteRecursively()
        scratchDir.deleteRecursively()
    }

    // ------------------------------------------------------------------ helpers

    private suspend fun seed() {
        val deck = catalog.createDeck("备份库")
        val apple = catalog.createSense(
            SenseDraft(word = "apple", pos = PartOfSpeech.NOUN, meaningZh = "苹果", ipaUs = "/ˈæp.əl/"),
            setOf(deck.id),
        )
        catalog.createSense(
            SenseDraft(word = "banana", pos = PartOfSpeech.NOUN, meaningZh = "香蕉", ipaUs = "/bəˈnɑː.nə/"),
            setOf(deck.id),
        )
        // 一次真实正式评分：产生 memory_state / review_event / ledger / sibling_exposure。
        val session = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = session.presentation!!
        revealAndRate(session.sessionId, first)

        // 一个媒体文件：备份必须带上音轨字节。
        val pronunciationId = db.pronunciationDao().forSense(apple).first().id
        val asset = mediaStore.save(bytes = audioBytes, mime = "audio/mpeg", extension = "mp3")
        mediaStore.link(pronunciationId, asset.id, isDefault = true)
    }

    private suspend fun revealAndRate(sessionId: String, presentation: Presentation) {
        val revealed = study.reveal(sessionId, presentation.sessionVersion)!!
        val result = study.rate(
            sessionId = sessionId,
            presentationId = revealed.presentationId,
            cardId = revealed.cardId,
            rating = Rating.GOOD,
            expectedVersion = revealed.sessionVersion,
        )
        assertTrue("种子数据评分应成功，实际 $result", result is RateResult.Applied)
    }

    private fun exportToBytes(): Pair<ByteArray, com.mustayot.recall.core.backup.BackupManifest> {
        val out = ByteArrayOutputStream()
        val manifest = runBlocking { backup.export(out, zone.id) }
        return out.toByteArray() to manifest
    }

    private fun entriesOf(zipBytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) map[entry.name] = zip.readBytes()
            }
        }
        return map
    }

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ 往返

    @Test
    fun `备份往返行数与manifest一致`() = runBlocking {
        seed()

        val (bytes, manifest) = exportToBytes()
        assertEquals("recall.backup", manifest.format)
        assertEquals(1, manifest.schemaVersion)
        assertEquals(zone.id, manifest.deviceTimezone)
        assertEquals(2, manifest.counts.senses)
        assertEquals(1, manifest.counts.decks)
        assertEquals(6, manifest.counts.cards)
        assertEquals(1, manifest.counts.memoryStates)
        assertEquals(1, manifest.counts.reviewEvents)
        assertEquals(1, manifest.counts.dailyLedger)
        assertEquals(1, manifest.counts.siblingExposures)
        assertEquals(1, manifest.counts.mediaAssets)
        assertTrue("备份必须包含 data.json 与媒体文件", manifest.files.size >= 2)
        assertTrue(
            "备份必须声明 media/ 条目",
            manifest.files.any { it.path.startsWith(BackupPaths.MEDIA_PREFIX) },
        )

        val verified = backup.verify { ByteArrayInputStream(bytes) }
        assertTrue("合法备份必须校验通过，实际 $verified", verified is RestoreResult.Verified)
        verified as RestoreResult.Verified
        assertEquals(manifest.counts.senses, verified.data.senses.size)
        assertEquals(manifest.counts.reviewEvents, verified.data.reviewEvents.size)
        assertEquals(manifest.counts.memoryStates, verified.data.memoryStates.size)
        assertNotNull("设置必须随备份保存", verified.data.settings)
        assertEquals(zone.id, verified.data.settings!!.zoneId)
        assertEquals(1, verified.media.size)

        val scratchFile = File(scratchDir, "scratch-${System.nanoTime()}.db")
        val report = backup.restoreIntoScratch(
            verified = verified,
            scratchDbProvider = { file -> RecallDatabase.build(TestDatabase.context(), file.name) },
            scratchFile = scratchFile,
        )
        assertEquals(manifest.counts.lexemes, report.lexemes)
        assertEquals(manifest.counts.senses, report.senses)
        assertEquals(manifest.counts.cards, report.cards)
        assertEquals(manifest.counts.reviewEvents, report.reviewEvents)
        assertEquals(verified.media.size, report.mediaFiles)

        // 重新打开临时库，逐表核对（证明数据真的落地，而不是只有计数）。
        val reopened = RecallDatabase.build(TestDatabase.context(), scratchFile.name)
        try {
            assertEquals(manifest.counts.senses, reopened.senseDao().countAll())
            assertEquals(manifest.counts.cards, reopened.cardDao().count())
            assertEquals(manifest.counts.reviewEvents, reopened.reviewEventDao().count())
            assertEquals(manifest.counts.memoryStates, reopened.memoryStateDao().count())
            assertEquals(manifest.counts.dailyLedger, reopened.ledgerDao().count())
            assertEquals(manifest.counts.siblingExposures, reopened.siblingDao().count())
            assertEquals(manifest.counts.decks, reopened.deckDao().active().size)
            assertEquals(
                "恢复后的复习事件评分必须与备份一致",
                verified.data.reviewEvents.map { it.eventId to it.rating }.sortedBy { it.first },
                reopened.reviewEventDao().all().map { it.eventId to it.rating }.sortedBy { it.first },
            )
        } finally {
            reopened.close()
            TestDatabase.context().getDatabasePath(scratchFile.name).delete()
        }
    }

    @Test
    fun `恢复媒体文件写出到媒体目录`() = runBlocking {
        seed()
        val (bytes, _) = exportToBytes()
        val verified = backup.verify { ByteArrayInputStream(bytes) } as RestoreResult.Verified
        backup.writeMedia(verified)

        val asset = verified.data.mediaAssets.single()
        assertTrue("媒体文件必须被写出", mediaStore.fileFor(asset.relativePath).isFile)
        assertTrue(
            "写出的字节必须与备份一致",
            mediaStore.fileFor(asset.relativePath).readBytes().contentEquals(audioBytes),
        )
    }

    // ------------------------------------------------------------------ 损坏包

    @Test
    fun `篡改媒体一个字节后校验失败且不写库`() = runBlocking {
        seed()
        val (bytes, _) = exportToBytes()
        val entries = entriesOf(bytes)
        val mediaPath = entries.keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        val tampered = entries[mediaPath]!!.copyOf()
        tampered[0] = (tampered[0].toInt() xor 0xFF).toByte()
        val badZip = zipOf(entries.mapValues { (name, value) -> if (name == mediaPath) tampered else value })

        val before = db.reviewEventDao().count()
        val result = backup.verify { ByteArrayInputStream(badZip) }
        assertTrue("篡改后必须判为 Corrupt，实际 $result", result is RestoreResult.Corrupt)
        assertEquals("校验失败不得写库", before, db.reviewEventDao().count())
    }

    @Test
    fun `缺少媒体文件时判为Corrupt`() = runBlocking {
        seed()
        val (bytes, _) = exportToBytes()
        val entries = entriesOf(bytes)
        val mediaPath = entries.keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        val withoutMedia = entries.filterKeys { it != mediaPath }

        val result = backup.verify { ByteArrayInputStream(zipOf(withoutMedia)) }
        assertTrue("缺文件必须判为 Corrupt，实际 $result", result is RestoreResult.Corrupt)
        val reason = (result as RestoreResult.Corrupt).reason
        assertTrue("错误信息应指出缺文件，实际 $reason", reason.contains(mediaPath) || reason.contains("缺少文件"))
    }

    @Test
    fun `缺少data_json或manifest时判为Corrupt`() = runBlocking {
        seed()
        val (bytes, _) = exportToBytes()
        val entries = entriesOf(bytes)

        val noData = backup.verify { ByteArrayInputStream(zipOf(entries.filterKeys { it != BackupPaths.DATA })) }
        assertTrue("缺 data.json 必须 Corrupt，实际 $noData", noData is RestoreResult.Corrupt)

        val noManifest = backup.verify { ByteArrayInputStream(zipOf(entries.filterKeys { it != BackupPaths.MANIFEST })) }
        assertTrue("缺 manifest.json 必须 Corrupt，实际 $noManifest", noManifest is RestoreResult.Corrupt)
    }

    @Test
    fun `未知文件与错误format都被拒绝`() = runBlocking {
        seed()
        val (bytes, _) = exportToBytes()
        val entries = entriesOf(bytes)

        val withExtra = entries.toMutableMap()
        withExtra["evil.bin"] = byteArrayOf(1, 2, 3)
        val extraResult = backup.verify { ByteArrayInputStream(zipOf(withExtra)) }
        assertTrue("未知文件必须 Corrupt，实际 $extraResult", extraResult is RestoreResult.Corrupt)

        val manifestText = entries[BackupPaths.MANIFEST]!!.toString(Charsets.UTF_8)
            .replace("\"recall.backup\"", "\"anki.apkg\"")
        val wrongFormat = entries.toMutableMap()
        wrongFormat[BackupPaths.MANIFEST] = manifestText.toByteArray(Charsets.UTF_8)
        val formatResult = backup.verify { ByteArrayInputStream(zipOf(wrongFormat)) }
        assertTrue("错误 format 必须 Corrupt，实际 $formatResult", formatResult is RestoreResult.Corrupt)
    }
}
