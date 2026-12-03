package com.mustayot.recall.data.backup

import com.mustayot.recall.core.backup.BackupLimits
import com.mustayot.recall.data.db.BackupDao
import com.mustayot.recall.data.db.CardEntity
import com.mustayot.recall.data.db.DailyLedgerEntity
import com.mustayot.recall.data.db.DeckEntity
import com.mustayot.recall.data.db.DeckMembershipEntity
import com.mustayot.recall.data.db.ImportBatchEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.MediaAssetEntity
import com.mustayot.recall.data.db.MemoryStateEntity
import com.mustayot.recall.data.db.PracticeEventEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.PronunciationMediaEntity
import com.mustayot.recall.data.db.ReviewEventEntity
import com.mustayot.recall.data.db.SenseEntity
import com.mustayot.recall.data.db.SensePronunciationEntity
import com.mustayot.recall.data.db.SenseTagEntity
import com.mustayot.recall.data.db.SessionEntity
import com.mustayot.recall.data.db.SettingsEntity
import com.mustayot.recall.data.db.SiblingExposureEntity
import com.mustayot.recall.data.db.TagEntity
import com.mustayot.recall.data.db.UndoEventEntity
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.OutputStream
import java.security.MessageDigest

/** 字节数组 → 小写十六进制（app 模块本地实现，core 的 internal 工具跨模块不可见）。 */
internal fun ByteArray.hexLower(): String {
    val digits = "0123456789abcdef"
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = digits[v ushr 4]
        out[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(out)
}

/** 边写边计数边算哈希的输出流：用于「一个 ZIP 条目写进去的同时拿到它的 sha256 与字节数」。 */
internal class CountingDigestOutputStream(
    private val delegate: OutputStream,
) : OutputStream() {
    private val digest: MessageDigest = MessageDigest.getInstance("SHA-256")
    var count: Long = 0L
        private set

    override fun write(b: Int) {
        delegate.write(b)
        digest.update(b.toByte())
        count++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        delegate.write(b, off, len)
        digest.update(b, off, len)
        count += len
    }

    override fun flush() {
        delegate.flush()
    }

    /** 取哈希（调用后本流不可再用）。 */
    fun sha256Hex(): String = digest.digest().hexLower()
}

/**
 * 一张表的按主键分页游标。
 *
 * 约定：[nextPage] 返回空列表即表示结束；游标是**有状态**的，一次导出/一次指纹计算各建一个，
 * 不许跨用途复用（否则第二遍会从中间开始读）。
 */
internal interface TableCursor<T> {
    val tableName: String
    suspend fun count(): Int
    suspend fun nextPage(pageSize: Int): List<T>
}

/** 单列主键表：keyset（游标）分页，第 N 页的代价与前面的行数无关。 */
internal class KeysetCursor<T>(
    override val tableName: String,
    private val countRows: suspend () -> Int,
    private val keyOf: (T) -> String,
    private val fetch: suspend (after: String, limit: Int) -> List<T>,
) : TableCursor<T> {
    private var cursor: String? = null
    private var finished = false

    override suspend fun count(): Int = countRows()

    override suspend fun nextPage(pageSize: Int): List<T> {
        if (finished) return emptyList()
        val rows = fetch(cursor ?: "", pageSize)
        if (rows.isEmpty()) {
            finished = true
            return emptyList()
        }
        cursor = keyOf(rows.last())
        if (rows.size < pageSize) finished = true
        return rows
    }
}

/** 复合主键小表：`LIMIT/OFFSET` + 全序排序，写法直白且总量有界。 */
internal class OffsetCursor<T>(
    override val tableName: String,
    private val countRows: suspend () -> Int,
    private val fetch: suspend (limit: Int, offset: Int) -> List<T>,
) : TableCursor<T> {
    private var offset = 0
    private var finished = false

    override suspend fun count(): Int = countRows()

    override suspend fun nextPage(pageSize: Int): List<T> {
        if (finished) return emptyList()
        val rows = fetch(pageSize, offset)
        if (rows.isEmpty()) {
            finished = true
            return emptyList()
        }
        offset += rows.size
        if (rows.size < pageSize) finished = true
        return rows
    }
}

/**
 * 一张表的导出/哈希描述。泛型放在这里，才能既写出 JSON 数组，又对同样的行做内容哈希。
 */
internal class TableDump<T>(
    val field: String,
    val serializer: KSerializer<T>,
    val cursor: TableCursor<T>,
) {
    /** 当前行数（同一次会话里可能变化，调用方自己决定什么时候取）。 */
    suspend fun count(): Int = cursor.count()


    /** 逐批把本表写进 `data.json` 的数组里（调用方负责写 `[`/`]`）。返回总行数。 */
    suspend fun writeArrayInto(
        json: Json,
        out: OutputStream,
        pageSize: Int,
        onPage: (table: String, pageIndex: Int, rows: Int) -> Unit,
    ): Int {
        var rows = 0
        var pageIndex = 0
        var firstRow = true
        while (true) {
            val batch = cursor.nextPage(pageSize)
            if (batch.isEmpty()) break
            for (row in batch) {
                if (!firstRow) out.writeAscii(",")
                firstRow = false
                out.writeUtf8(json.encodeToString(serializer, row))
            }
            rows += batch.size
            onPage(field, pageIndex++, batch.size)
        }
        return rows
    }

    /** 对同样的行流做内容哈希（与导出用同一套分页与排序，结果可比）。 */
    suspend fun hashInto(json: Json, digest: MessageDigest, pageSize: Int): Int {
        var rows = 0
        while (true) {
            val batch = cursor.nextPage(pageSize)
            if (batch.isEmpty()) break
            for (row in batch) {
                digest.update(json.encodeToString(serializer, row).toByteArray(Charsets.UTF_8))
                digest.update(0)
            }
            rows += batch.size
        }
        return rows
    }
}

internal fun OutputStream.writeAscii(text: String) = write(text.toByteArray(Charsets.UTF_8))

internal fun OutputStream.writeUtf8(text: String) = write(text.toByteArray(Charsets.UTF_8))

/**
 * 表清单（唯一真相）。
 *
 * 导出、恢复、差异指纹三处都从这里取表定义：新增一张表只改这一处，不会出现
 * 「某处备份了、某处没备份」的静默不一致。
 *
 * 每次调用都新建游标实例（游标有状态）。
 */
internal fun tableDumps(dao: BackupDao): List<TableDump<*>> = listOf(
    TableDump(
        BackupData.FIELD_LEXEMES,
        LexemeEntity.serializer(),
        KeysetCursor("lexemes", dao::countLexemes, { it.id }, dao::pageLexemes),
    ),
    TableDump(
        BackupData.FIELD_SENSES,
        SenseEntity.serializer(),
        KeysetCursor("senses", dao::countSenses, { it.id }, dao::pageSenses),
    ),
    TableDump(
        BackupData.FIELD_PRONUNCIATIONS,
        PronunciationEntity.serializer(),
        KeysetCursor("pronunciations", dao::countPronunciations, { it.id }, dao::pagePronunciations),
    ),
    TableDump(
        BackupData.FIELD_SENSE_PRONUNCIATIONS,
        SensePronunciationEntity.serializer(),
        OffsetCursor("sense_pronunciations", dao::countSensePronunciations, dao::pageSensePronunciations),
    ),
    TableDump(
        BackupData.FIELD_MEDIA_ASSETS,
        MediaAssetEntity.serializer(),
        KeysetCursor("media_assets", dao::countMediaAssets, { it.id }, dao::pageMediaAssets),
    ),
    TableDump(
        BackupData.FIELD_PRONUNCIATION_MEDIA,
        PronunciationMediaEntity.serializer(),
        OffsetCursor("pronunciation_media", dao::countPronunciationMedia, dao::pagePronunciationMedia),
    ),
    TableDump(
        BackupData.FIELD_TAGS,
        TagEntity.serializer(),
        KeysetCursor("tags", dao::countTags, { it.id }, dao::pageTags),
    ),
    TableDump(
        BackupData.FIELD_SENSE_TAGS,
        SenseTagEntity.serializer(),
        OffsetCursor("sense_tags", dao::countSenseTags, dao::pageSenseTags),
    ),
    TableDump(
        BackupData.FIELD_DECKS,
        DeckEntity.serializer(),
        KeysetCursor("decks", dao::countDecks, { it.id }, dao::pageDecks),
    ),
    TableDump(
        BackupData.FIELD_DECK_MEMBERSHIPS,
        DeckMembershipEntity.serializer(),
        OffsetCursor("deck_memberships", dao::countDeckMemberships, dao::pageDeckMemberships),
    ),
    TableDump(
        BackupData.FIELD_CARDS,
        CardEntity.serializer(),
        KeysetCursor("cards", dao::countCards, { it.id }, dao::pageCards),
    ),
    TableDump(
        BackupData.FIELD_MEMORY_STATES,
        MemoryStateEntity.serializer(),
        KeysetCursor("memory_states", dao::countMemoryStates, { it.cardId }, dao::pageMemoryStates),
    ),
    TableDump(
        BackupData.FIELD_REVIEW_EVENTS,
        ReviewEventEntity.serializer(),
        KeysetCursor("review_events", dao::countReviewEvents, { it.eventId }, dao::pageReviewEvents),
    ),
    TableDump(
        BackupData.FIELD_UNDO_EVENTS,
        UndoEventEntity.serializer(),
        KeysetCursor("undo_events", dao::countUndoEvents, { it.id }, dao::pageUndoEvents),
    ),
    TableDump(
        BackupData.FIELD_PRACTICE_EVENTS,
        PracticeEventEntity.serializer(),
        KeysetCursor("practice_events", dao::countPracticeEvents, { it.id }, dao::pagePracticeEvents),
    ),
    TableDump(
        BackupData.FIELD_SESSIONS,
        SessionEntity.serializer(),
        KeysetCursor("sessions", dao::countSessions, { it.id }, dao::pageSessions),
    ),
    TableDump(
        BackupData.FIELD_DAILY_LEDGER,
        DailyLedgerEntity.serializer(),
        OffsetCursor("daily_ledger", dao::countDailyLedger, dao::pageDailyLedger),
    ),
    TableDump(
        BackupData.FIELD_SIBLING_EXPOSURE,
        SiblingExposureEntity.serializer(),
        OffsetCursor("sibling_exposure", dao::countSiblingExposure, dao::pageSiblingExposure),
    ),
    TableDump(
        BackupData.FIELD_IMPORT_BATCHES,
        ImportBatchEntity.serializer(),
        KeysetCursor("import_batches", dao::countImportBatches, { it.id }, dao::pageImportBatches),
    ),
)

/**
 * 把整份逻辑数据**流式**写成 `data.json`：
 * `{"lexemes":[...],"senses":[...],…,"settings":{…}}`
 *
 * 关键点：任何时候内存里只有一页（`pageSize` 行）。10 万条 `review_events` 与 1000 条的
 * 峰值内存完全一样，都是「一页实体 + 一页序列化文本」。
 */
internal suspend fun dumpDataJson(
    json: Json,
    out: OutputStream,
    tables: List<TableDump<*>>,
    settings: SettingsEntity?,
    pageSize: Int,
    onTableComplete: (table: String, rows: Int) -> Unit,
    onPage: (table: String, pageIndex: Int, rows: Int) -> Unit,
) {
    out.writeAscii("{")
    var firstTable = true
    for (table in tables) {
        if (!firstTable) out.writeAscii(",")
        firstTable = false
        out.writeAscii("\"${table.field}\":[")
        val rows = table.writeArrayInto(json, out, pageSize, onPage)
        out.writeAscii("]")
        onTableComplete(table.field, rows)
    }
    out.writeAscii(",\"${BackupData.FIELD_SETTINGS}\":")
    if (settings == null) {
        out.writeAscii("null")
    } else {
        out.writeUtf8(json.encodeToString(SettingsEntity.serializer(), settings))
    }
    out.writeAscii("}")
}

/**
 * 反向：把已经解析好的 [BackupData] 按同一份表清单分批写进临时库。
 *
 * 分批插入是为了让单条 SQL 的参数个数有界（SQLite 有 999 个变量上限），同时让进度的粒度
 * 与导出侧的分页一致。
 */
internal suspend fun insertInto(
    dao: BackupDao,
    data: BackupData,
    pageSize: Int = BackupLimits.PAGE_ROWS,
) {
    data.lexemes.chunked(pageSize).forEach { dao.insertLexemes(it) }
    data.senses.chunked(pageSize).forEach { dao.insertSenses(it) }
    data.pronunciations.chunked(pageSize).forEach { dao.insertPronunciations(it) }
    data.sensePronunciations.chunked(pageSize).forEach { dao.insertSensePronunciations(it) }
    data.mediaAssets.chunked(pageSize).forEach { dao.insertMediaAssets(it) }
    data.pronunciationMedia.chunked(pageSize).forEach { dao.insertPronunciationMedia(it) }
    data.tags.chunked(pageSize).forEach { dao.insertTags(it) }
    data.senseTags.chunked(pageSize).forEach { dao.insertSenseTags(it) }
    data.decks.chunked(pageSize).forEach { dao.insertDecks(it) }
    data.deckMemberships.chunked(pageSize).forEach { dao.insertDeckMemberships(it) }
    data.cards.chunked(pageSize).forEach { dao.insertCards(it) }
    data.memoryStates.chunked(pageSize).forEach { dao.insertMemoryStates(it) }
    data.reviewEvents.chunked(pageSize).forEach { dao.insertReviewEvents(it) }
    data.undoEvents.chunked(pageSize).forEach { dao.insertUndoEvents(it) }
    data.practiceEvents.chunked(pageSize).forEach { dao.insertPracticeEvents(it) }
    data.sessions.chunked(pageSize).forEach { dao.insertSessions(it) }
    data.dailyLedger.chunked(pageSize).forEach { dao.insertDailyLedger(it) }
    data.siblingExposure.chunked(pageSize).forEach { dao.insertSiblingExposure(it) }
    data.importBatches.chunked(pageSize).forEach { dao.insertImportBatches(it) }
    data.settings?.let { dao.insertSettings(it) }
}
