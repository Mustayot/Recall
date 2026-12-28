package com.mustayot.recall.data.backup

import android.app.Application
import androidx.room3.useWriterConnection
import com.mustayot.recall.core.backup.BackupCounts
import com.mustayot.recall.core.backup.BackupFileEntry
import com.mustayot.recall.core.backup.BackupLimits
import com.mustayot.recall.core.backup.BackupManifest
import com.mustayot.recall.core.backup.BackupPaths
import com.mustayot.recall.core.backup.RestoreJournalHistory
import com.mustayot.recall.core.backup.RestoreJournalRecord
import com.mustayot.recall.core.backup.RestoreJournalStore
import com.mustayot.recall.core.backup.ZipCentralDirectory
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.CatalogRepository
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.SenseDraft
import com.mustayot.recall.data.SettingsRepository
import com.mustayot.recall.data.StudyRepository
import com.mustayot.recall.data.TestDatabase
import com.mustayot.recall.data.db.CardEntity
import com.mustayot.recall.data.db.DeckEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.ReviewEventEntity
import com.mustayot.recall.data.db.SenseEntity
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.time.ZoneId
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 一份种子数据的句柄。 */
data class SeedHandles(
    val deckId: String,
    val senseIds: List<String>,
    val pronunciationId: String?,
    val mediaAssetId: String?,
)

/** 分页观察者：记录每张表每页的行数，用来证明「大表真的是分页写的」。 */
class RecordingExportObserver : BackupExportObserver {
    val pagesByTable = LinkedHashMap<String, MutableList<Int>>()
    val phases = mutableListOf<String>()
    val mediaEntries = mutableListOf<String>()

    override fun onPhase(phase: String) {
        phases += phase
    }

    override fun onPage(table: String, pageIndex: Int, rows: Int) {
        pagesByTable.getOrPut(table) { mutableListOf() }.add(rows)
    }

    override fun onMedia(archivePath: String, bytes: Long) {
        mediaEntries += archivePath
    }

    fun pages(table: String): Int = pagesByTable[table]?.size ?: 0
}

/**
 * R01 / R02 备份测试的公共脚手架。
 *
 * 关键约定：`mediaStore` 的根目录与 `baseDir` 相同 → 媒体真正落在 `baseDir/media`，
 * 和 `AppContainer`（`filesDir` + `filesDir/media`）一致，恢复协议的「整目录改名」才测得准。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
abstract class BackupTestBase {

    protected lateinit var dbt: TestDatabase
    protected lateinit var liveDb: RecallDatabase
    protected lateinit var time: MutableTimeProvider
    protected lateinit var settings: SettingsRepository
    protected lateinit var catalog: CatalogRepository
    protected lateinit var study: StudyRepository
    protected lateinit var mediaStore: MediaStore
    protected lateinit var backup: BackupRepository
    protected lateinit var baseDir: File
    protected lateinit var dbFileName: String

    protected val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
    protected val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    /** 2026-03-10T09:00+08:00 */
    protected val t0: Long = 1773104400000L
    protected val audioBytes: ByteArray = byteArrayOf(0x49, 0x44, 0x33, 0x04, 0x00, 0x11, 0x22, 0x33, 0x44)

    @Before
    fun setUpBackupHarness() {
        dbt = TestDatabase.create()
        liveDb = dbt.db
        dbFileName = dbt.name
        time = MutableTimeProvider(t0)
        baseDir = TestDatabase.tempDir("backup-base")
        mediaStore = MediaStore(baseDir, liveDb, time)
        settings = SettingsRepository(liveDb, time, systemZoneProvider = { zone })
        catalog = CatalogRepository(liveDb, time)
        study = StudyRepository(liveDb, settings, time)
        backup = BackupRepository(
            databaseProvider = { liveDb },
            mediaStore = mediaStore,
            timeProvider = time,
            dbFile = dbFile(),
            baseDir = baseDir,
            appVersionName = "1.0.0",
            appVersionCode = 1,
        )
    }

    @After
    fun tearDownBackupHarness() {
        runCatching { liveDb.close() }
        runCatching { dbt.closeAndDelete() }
        baseDir.deleteRecursively()
    }

    // ---------------------------------------------------------------- 路径与实例

    protected fun dbFile(): File = TestDatabase.context().getDatabasePath(dbFileName)

    protected fun mediaDir(): File = File(baseDir, "media")

    /**
     * 重新打开活库，并**重建所有仓储（含 MediaStore 与 BackupRepository 本身）**
     * —— 等价于 `AppContainer.rebuildAfterRestore()`。
     *
     * 恢复会替换库文件，旧实例指向的是已经被移走的 inode，继续用会抛
     * `Connection pool is closed`（`MediaStore.save()` 内部就要查库）。
     * 生产里这一步由容器负责，测试里必须自己模拟，否则「恢复后再写数据」的用例根本没测到真实路径。
     */
    protected fun reopenLive(): RecallDatabase {
        liveDb = RecallDatabase.build(TestDatabase.context(), dbFileName)
        settings = SettingsRepository(liveDb, time, systemZoneProvider = { zone })
        catalog = CatalogRepository(liveDb, time)
        study = StudyRepository(liveDb, settings, time)
        mediaStore = MediaStore(baseDir, liveDb, time)
        backup = BackupRepository(
            databaseProvider = { liveDb },
            mediaStore = mediaStore,
            timeProvider = time,
            dbFile = dbFile(),
            baseDir = baseDir,
            appVersionName = "1.0.0",
            appVersionCode = 1,
        )
        return liveDb
    }

    /**
     * 把当前活库做成一个**自包含**副本（先 checkpoint 把 WAL 合并回主文件，再复制主文件）。
     * 测试里用它手工模拟「pre-restore 备份已存在」的崩溃现场。
     */
    protected suspend fun snapshotLiveDbTo(target: File) {
        liveDb.useWriterConnection { connection ->
            connection.usePrepared("PRAGMA wal_checkpoint(TRUNCATE)") { statement -> statement.step() }
        }
        liveDb.close()
        dbFile().copyTo(target, overwrite = true)
        liveDb = reopenLive()
    }

    // ---------------------------------------------------------------- 种子数据

    /** 两条词义 + 一次真实正式评分 +（可选）一个媒体文件。 */
    protected suspend fun seedBasic(withMedia: Boolean = true): SeedHandles {
        val deck = catalog.createDeck("备份库")
        val apple = catalog.createSense(
            SenseDraft(word = "apple", pos = PartOfSpeech.NOUN, meaningZh = "苹果", ipaUs = "/ˈæp.əl/"),
            setOf(deck.id),
        )
        val banana = catalog.createSense(
            SenseDraft(word = "banana", pos = PartOfSpeech.NOUN, meaningZh = "香蕉", ipaUs = "/bəˈnɑː.nə/"),
            setOf(deck.id),
        )
        val session = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = session.presentation!!
        val revealed = study.reveal(session.sessionId, first.sessionVersion)!!
        val rated = study.rate(
            sessionId = session.sessionId,
            presentationId = revealed.presentationId,
            cardId = revealed.cardId,
            rating = Rating.GOOD,
            expectedVersion = revealed.sessionVersion,
        )
        check(rated is com.mustayot.recall.data.RateResult.Applied) { "种子数据评分应成功，实际 $rated" }

        var pronunciationId: String? = null
        var mediaAssetId: String? = null
        if (withMedia) {
            pronunciationId = liveDb.pronunciationDao().forSense(apple).first().id
            val asset = mediaStore.save(bytes = audioBytes, mime = "audio/mpeg", extension = "mp3")
            mediaStore.link(pronunciationId, asset.id, isDefault = true)
            mediaAssetId = asset.id
        }
        return SeedHandles(deck.id, listOf(apple, banana), pronunciationId, mediaAssetId)
    }

    /**
     * 直接灌 [count] 条复习事件（用于流式/分页测试）。
     *
     * 走 `backupDao` 批量插入，避免为了造 1 万条事件跑 1 万次评分事务。
     */
    protected suspend fun seedReviewEvents(count: Int, senseCount: Int = 100) {
        val dao = liveDb.backupDao()
        val now = t0
        dao.insertDecks(listOf(DeckEntity("deck-events", "事件库", now, now)))
        val lexemes = (0 until senseCount).map {
            LexemeEntity(
                id = "L%05d".format(it),
                displayText = "word-$it",
                normalizedKey = "word-$it",
                kind = "word",
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now,
            )
        }
        lexemes.chunked(500).forEach { dao.insertLexemes(it) }
        val senses = (0 until senseCount).map {
            SenseEntity(
                id = "S%05d".format(it),
                lexemeId = "L%05d".format(it),
                pos = PartOfSpeech.NOUN.code,
                meaningZh = "释义 $it",
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now,
            )
        }
        senses.chunked(500).forEach { dao.insertSenses(it) }
        val cards = senses.map {
            CardEntity(
                id = "C-${it.id}",
                senseId = it.id,
                direction = "en_to_zh",
                createdAtUtcMillis = now,
            )
        }
        cards.chunked(500).forEach { dao.insertCards(it) }
        val events = (0 until count).map { index ->
            val card = cards[index % cards.size]
            ReviewEventEntity(
                eventId = "E%07d".format(index),
                presentationId = "P%07d".format(index),
                cardId = card.id,
                senseId = card.senseId,
                sessionId = "sess-events",
                direction = card.direction,
                rating = 3,
                reviewedAtUtcMillis = now + index,
                learningDay = "2026-03-10",
                schedulerVersion = "fsrs6",
                stateBefore = 1,
                stepBefore = null,
                dueBeforeUtcMillis = now,
                lastReviewBeforeUtcMillis = null,
                stabilityBefore = null,
                difficultyBefore = null,
                revisionBefore = 0,
                stateAfter = 2,
                stepAfter = null,
                dueAfterUtcMillis = now + 86_400_000L,
                lastReviewAfterUtcMillis = now + index,
                stabilityAfter = null,
                difficultyAfter = null,
                revisionAfter = 1,
                intervalMillis = 86_400_000L,
            )
        }
        events.chunked(500).forEach { dao.insertReviewEvents(it) }
    }

    // ---------------------------------------------------------------- 导出 / 打包

    protected fun exportBytes(observer: BackupExportObserver = BackupExportObserver.NONE): ByteArray {
        val out = ByteArrayOutputStream()
        runBlocking { backup.export(out, zone.id, observer) }
        return out.toByteArray()
    }

    protected fun entriesOf(zipBytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) map[entry.name] = zip.readBytes()
                zip.closeEntry()
            }
        }
        return map
    }

    protected fun zipOf(entries: Map<String, ByteArray>): ByteArray {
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

    protected fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    protected fun sha256Of(file: File): String = sha256Hex(file.readBytes())

    // ---------------------------------------------------------------- 归档改动

    /** 改 manifest.json（其余条目不动）。 */
    protected fun mutateManifest(zipBytes: ByteArray, transform: (JsonObject) -> JsonObject): ByteArray {
        val entries = entriesOf(zipBytes)
        val manifest = json.parseToJsonElement(entries[BackupPaths.MANIFEST]!!.toString(Charsets.UTF_8)).jsonObject
        entries[BackupPaths.MANIFEST] = json.encodeToString(JsonObject.serializer(), transform(manifest)).toByteArray()
        return zipOf(entries)
    }

    protected fun countsOf(data: BackupData): BackupCounts = BackupCounts(
        lexemes = data.lexemes.size,
        senses = data.senses.size,
        pronunciations = data.pronunciations.size,
        mediaAssets = data.mediaAssets.size,
        decks = data.decks.size,
        cards = data.cards.size,
        memoryStates = data.memoryStates.size,
        reviewEvents = data.reviewEvents.size,
        undoEvents = data.undoEvents.size,
        practiceEvents = data.practiceEvents.size,
        dailyLedger = data.dailyLedger.size,
        siblingExposures = data.siblingExposure.size,
        importBatches = data.importBatches.size,
        sessions = data.sessions.size,
    )

    /**
     * 改 `data.json` 并同步修正 manifest 里 data.json 的哈希/字节数/总数/计数。
     *
     * 这样剩下的验证失败必然来自「实体一致性」而不是先被哈希检查拦下。
     */
    protected fun rewriteData(zipBytes: ByteArray, transform: (BackupData) -> BackupData): ByteArray {
        val entries = entriesOf(zipBytes)
        val data = json.decodeFromString(BackupData.serializer(), entries[BackupPaths.DATA]!!.toString(Charsets.UTF_8))
        val mutated = transform(data)
        val dataBytes = json.encodeToString(BackupData.serializer(), mutated).toByteArray(Charsets.UTF_8)
        entries[BackupPaths.DATA] = dataBytes
        val manifest = json.decodeFromString(BackupManifest.serializer(), entries[BackupPaths.MANIFEST]!!.toString(Charsets.UTF_8))
        val newFiles = manifest.files.map { file ->
            if (file.path == BackupPaths.DATA) {
                BackupFileEntry(BackupPaths.DATA, sha256Hex(dataBytes), dataBytes.size.toLong())
            } else {
                file
            }
        }
        val newManifest = manifest.copy(
            files = newFiles,
            totalBytes = newFiles.sumOf { it.bytes },
            counts = countsOf(mutated),
        )
        entries[BackupPaths.MANIFEST] = json.encodeToString(BackupManifest.serializer(), newManifest).toByteArray()
        return zipOf(entries)
    }

    /** 定点改某个条目的通用标志位（本地头 + 中央目录都改，保证两者自洽）。 */
    protected fun patchFlags(zipBytes: ByteArray, entryName: String, transform: (Int) -> Int): ByteArray {
        val file = File(baseDir, "patch-${UUID.randomUUID()}.zip")
        file.writeBytes(zipBytes)
        val meta = ZipCentralDirectory.read(file).first { it.name == entryName }
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(meta.localHeaderOffset + 6)
            val localFlags = readLe16(raf)
            raf.seek(meta.localHeaderOffset + 6)
            writeLe16(raf, transform(localFlags))

            raf.seek(meta.centralHeaderOffset + 8)
            val centralFlags = readLe16(raf)
            raf.seek(meta.centralHeaderOffset + 8)
            writeLe16(raf, transform(centralFlags))
        }
        val patched = file.readBytes()
        file.delete()
        return patched
    }

    /** 定点改某个条目的 Unix 权限位（符号链接伪装成普通文件的反面）。 */
    protected fun patchUnixMode(zipBytes: ByteArray, entryName: String, unixMode: Int): ByteArray {
        val file = File(baseDir, "patch-${UUID.randomUUID()}.zip")
        file.writeBytes(zipBytes)
        val meta = ZipCentralDirectory.read(file).first { it.name == entryName }
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(meta.centralHeaderOffset + 38)
            val external = readLe32(raf)
            val newExternal = (external and 0x0000FFFFL) or ((unixMode.toLong() and 0xFFFF) shl 16)
            raf.seek(meta.centralHeaderOffset + 38)
            writeLe32(raf, newExternal)
        }
        val patched = file.readBytes()
        file.delete()
        return patched
    }

    private fun readLe16(raf: RandomAccessFile): Int {
        val b = ByteArray(2)
        raf.readFully(b)
        return (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
    }

    private fun writeLe16(raf: RandomAccessFile, value: Int) {
        raf.write(byteArrayOf((value and 0xFF).toByte(), ((value ushr 8) and 0xFF).toByte()))
    }

    private fun readLe32(raf: RandomAccessFile): Long {
        val b = ByteArray(4)
        raf.readFully(b)
        return (b[0].toLong() and 0xFF) or
            ((b[1].toLong() and 0xFF) shl 8) or
            ((b[2].toLong() and 0xFF) shl 16) or
            ((b[3].toLong() and 0xFF) shl 24)
    }

    private fun writeLe32(raf: RandomAccessFile, value: Long) {
        raf.write(
            byteArrayOf(
                (value and 0xFF).toByte(),
                ((value ushr 8) and 0xFF).toByte(),
                ((value ushr 16) and 0xFF).toByte(),
                ((value ushr 24) and 0xFF).toByte(),
            ),
        )
    }

    // ---------------------------------------------------------------- 恢复

    protected fun restoreRequest(
        availableBytes: Long = Long.MAX_VALUE,
        faultAt: String? = null,
        onFault: (String) -> Unit = {},
        keepPreRestore: Boolean = false,
        stagingDir: File? = null,
        freeSpaceMarginRatio: Double = 0.10,
        fileOps: RestoreFileOps = DefaultRestoreFileOps,
    ): RestoreRequest = RestoreRequest(
        openScratchDatabase = { name -> RecallDatabase.build(TestDatabase.context(), name) },
        openLiveDatabase = { reopenLive() },
        faultInjector = { point ->
            onFault(point)
            if (point == faultAt) throw IllegalStateException("注入故障：$point")
        },
        availableBytes = { availableBytes },
        freeSpaceMarginRatio = freeSpaceMarginRatio,
        keepPreRestore = keepPreRestore,
        stagingDirOverride = stagingDir,
        fileOps = fileOps,
    )

    protected suspend fun restoreBytes(bytes: ByteArray, request: RestoreRequest): RestoreOutcome =
        backup.restore(ByteArrayInputStream(bytes), request)

    /** 逐表行数（恢复前后对比用）。 */
    protected suspend fun rowCounts(): Map<String, Int> {
        val dao = liveDb.backupDao()
        return linkedMapOf(
            "lexemes" to dao.countLexemes(),
            "senses" to dao.countSenses(),
            "pronunciations" to dao.countPronunciations(),
            "mediaAssets" to dao.countMediaAssets(),
            "decks" to dao.countDecks(),
            "cards" to dao.countCards(),
            "memoryStates" to dao.countMemoryStates(),
            "reviewEvents" to dao.countReviewEvents(),
            "dailyLedger" to dao.countDailyLedger(),
            "sessions" to dao.countSessions(),
        )
    }

    protected fun stagingDirs(): List<File> =
        baseDir.listFiles().orEmpty().filter { it.name.startsWith("restore-staging-") }

    /**
     * 临时库残留（Robolectric 的 SQLite 会在库文件旁边留一个 `.lck` 锁文件，它不是数据，
     * 真实 Android 上不存在；这里只关心真正的库文件有没有清掉）。
     */
    protected fun scratchDbs(): List<File> =
        (dbFile().parentFile?.listFiles().orEmpty())
            .filter { it.name.startsWith("recall-staging-") && !it.name.endsWith(".lck") }

    protected fun preRestoreDbFiles(): List<File> =
        (dbFile().parentFile?.listFiles().orEmpty())
            .filter { it.name.contains(".pre-restore-") }

    protected fun preRestoreMediaDirs(): List<File> =
        baseDir.listFiles().orEmpty().filter { it.name.contains(".pre-restore-") }

    /** 媒体目录里除世代标记以外的文件数。 */
    protected fun mediaFileCount(): Int {
        val dir = mediaDir()
        if (!dir.isDirectory) return 0
        return dir.walkTopDown().count { it.isFile && it.name != "generation.txt" }
    }

    protected fun generationMarker(): Long? =
        runCatching { File(mediaDir(), "generation.txt").readText().trim().toLong() }.getOrNull()

    protected suspend fun dbGeneration(): Long? = liveDb.restoreJournalDao().generation()?.generation

    // ---------------------------------------------------------------- 文件 journal（R2-01）

    /** journal 目录：`files/restore-journal/`（既不在 databases/，也不在 files/media/）。 */
    protected fun journalDir(): File = File(baseDir, RestoreJournalStore.DIRECTORY_NAME)

    protected fun activeJournalFile(): File = File(journalDir(), RestoreJournalStore.ACTIVE_FILE)

    protected fun committedJournalFile(): File = File(journalDir(), RestoreJournalStore.COMMITTED_FILE)

    protected fun hasActiveJournal(): Boolean = activeJournalFile().isFile

    /** 手工造一个「上一次进程被杀」的现场：直接把 active.json 写进去。 */
    protected fun writeActiveJournal(record: RestoreJournalRecord) {
        val dir = journalDir()
        if (!dir.isDirectory) dir.mkdirs()
        val journalJson = kotlinx.serialization.json.Json {
            encodeDefaults = true
            prettyPrint = true
        }
        activeJournalFile().writeText(
            journalJson.encodeToString(RestoreJournalRecord.serializer(), record),
            Charsets.UTF_8,
        )
    }

    protected fun writeActiveJournalRaw(text: String) {
        val dir = journalDir()
        if (!dir.isDirectory) dir.mkdirs()
        activeJournalFile().writeText(text, Charsets.UTF_8)
    }

    protected fun readActiveJournal(): RestoreJournalRecord? =
        runCatching { RestoreJournalStore(baseDir).readActive() }.getOrNull()

    protected fun readCommittedHistory(): RestoreJournalHistory? =
        RestoreJournalStore(baseDir).readCommitted()

    /** 一份「标准」的现场记录（测试按需 copy 覆盖字段）。 */
    protected fun journalRecord(
        id: String = "crash-1",
        phase: String = RestorePhase.SWAPPING,
        stagingDir: File? = null,
        preRestoreDbPath: File? = null,
        preRestoreMediaPath: File? = null,
        targetGeneration: Long = 0L,
        errorMessage: String? = null,
    ): RestoreJournalRecord = RestoreJournalRecord(
        id = id,
        phase = phase,
        stagingDir = stagingDir?.absolutePath,
        dbFile = dbFile().absolutePath,
        mediaDir = mediaDir().absolutePath,
        preRestoreDbPath = preRestoreDbPath?.absolutePath,
        preRestoreMediaPath = preRestoreMediaPath?.absolutePath,
        startedAtUtcMillis = t0,
        updatedAtUtcMillis = t0,
        errorMessage = errorMessage,
        targetGeneration = targetGeneration,
    )
}
