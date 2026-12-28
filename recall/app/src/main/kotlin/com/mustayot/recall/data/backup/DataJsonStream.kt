package com.mustayot.recall.data.backup

import com.mustayot.recall.core.backup.BackupRejectReason
import com.mustayot.recall.core.backup.BackupRejection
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
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.Reader

/**
 * `data.json` 的**有界流式**解析器（R2-04）。
 *
 * 为什么不用 `Json.decodeFromString(BackupData)`：那是「整包 readText + 整包反序列化」，
 * 10 万条复习事件的 `data.json` 约 70 MB，反序列化后会膨胀成几百 MB 的对象图，
 * 峰值内存与备份规模线性相关，真机上直接 OOM。
 *
 * 这里只做一件事：按顶层字段名切成一张张表，把**单个元素**的原始 JSON 文本交给回调。
 * 内存里最多只有「一个元素的文本 + 一批（≤pageSize）实体」。
 *
 * 解析器是手写的（而不是依赖 kotlinx 的实验 API），因为我们要精确控制：
 *  - 单个元素的字符上限（[MAX_ELEMENT_CHARS]）；
 *  - 遇到截断 / 语法错误时立刻返回 `DATA_INVALID`，而不是吞掉继续。
 */
internal class DataJsonStreamReader(
    private val reader: Reader,
) {
    interface Sink {
        /** 遇到一个数组字段（一张表）的开始。 */
        suspend fun onTableStart(field: String) {}

        /** 一个元素（一条记录）的原始 JSON 文本。 */
        suspend fun onElement(field: String, rawJson: String)

        /** 一张表结束，[rows] 是该表本段的行数。 */
        suspend fun onTableEnd(field: String, rows: Int) {}

        /** `settings` 字段（对象或 null）。 */
        suspend fun onSettings(rawJson: String?) {}
    }

    private var lookahead: Int = -2

    suspend fun parse(sink: Sink) {
        skipWhitespace()
        expect('{')
        var first = true
        while (true) {
            skipWhitespace()
            val next = peek()
            if (next == '}'.code) {
                consume()
                break
            }
            if (!first) expect(',')
            first = false
            skipWhitespace()
            val field = readString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            when (val start = peek()) {
                '['.code -> readArray(field, sink)
                '{'.code, 'n'.code -> {
                    val raw = captureLiteralOrObject()
                    if (field == BackupData.FIELD_SETTINGS) {
                        sink.onSettings(if (raw == "null") null else raw)
                    }
                }

                else -> throw invalid("字段 $field 的值既不是数组也不是对象（首字符 '${start.toChar()}'）")
            }
        }
        skipWhitespace()
        if (peek() != -1 && peek() != '\n'.code && peek() != '\r'.code) {
            // 允许尾随空白，不允许尾随内容
            val rest = peek()
            if (rest != -1) {
                // 再跳过空白确认没有别的东西
                skipWhitespace()
                if (peek() != -1) throw invalid("data.json 结尾存在多余内容")
            }
        }
    }

    private suspend fun readArray(field: String, sink: Sink) {
        expect('[')
        var rows = 0
        sink.onTableStart(field)
        var firstElement = true
        while (true) {
            skipWhitespace()
            if (peek() == ']'.code) {
                consume()
                break
            }
            if (!firstElement) expect(',')
            firstElement = false
            skipWhitespace()
            val limit = if (field == BackupData.FIELD_SESSIONS) MAX_SESSION_CHARS else MAX_ELEMENT_CHARS
            val raw = captureElement(limit)
            sink.onElement(field, raw)
            rows++
        }
        sink.onTableEnd(field, rows)
    }

    /** 抓取一个数组元素：按括号配对 + 字符串状态，直到配对归零。 */
    private fun captureElement(limit: Int): String {
        val start = peek()
        if (start == '{'.code || start == '['.code) {
            val builder = StringBuilder(512)
            var depth = 0
            var inString = false
            var escape = false
            while (true) {
                val ch = nextChar()
                if (ch < 0) throw invalid("元素在文件结尾被截断")
                builder.append(ch.toChar())
                if (builder.length > limit) {
                    throw invalid("单个元素超过 $limit 字符")
                }
                if (inString) {
                    when {
                        escape -> escape = false
                        ch == '\\'.code -> escape = true
                        ch == '"'.code -> inString = false
                    }
                } else {
                    when (ch) {
                        '"'.code -> inString = true
                        '{'.code, '['.code -> depth++
                        '}'.code, ']'.code -> {
                            depth--
                            if (depth == 0) return builder.toString()
                        }
                    }
                }
            }
        }
        // 标量元素（理论上不会出现在我们这个格式里，但保持健壮）
        return captureLiteralOrObject()
    }

    /** 抓取一个对象或字面量（用于 `settings` 与异常情况）。 */
    private fun captureLiteralOrObject(): String {
        val start = peek()
        if (start == '{'.code || start == '['.code) {
            val builder = StringBuilder(256)
            var depth = 0
            var inString = false
            var escape = false
            while (true) {
                val ch = nextChar()
                if (ch < 0) throw invalid("对象在文件结尾被截断")
                builder.append(ch.toChar())
                if (inString) {
                    when {
                        escape -> escape = false
                        ch == '\\'.code -> escape = true
                        ch == '"'.code -> inString = false
                    }
                } else {
                    when (ch) {
                        '"'.code -> inString = true
                        '{'.code, '['.code -> depth++
                        '}'.code, ']'.code -> {
                            depth--
                            if (depth == 0) return builder.toString()
                        }
                    }
                }
            }
        }
        val builder = StringBuilder(16)
        while (true) {
            val ch = peek()
            if (ch < 0 || ch == ','.code || ch == '}'.code || ch == ']'.code || ch == ' '.code ||
                ch == '\n'.code || ch == '\r'.code || ch == '\t'.code
            ) {
                break
            }
            builder.append(nextChar().toChar())
        }
        return builder.toString()
    }

    private fun readString(): String {
        expect('"')
        val builder = StringBuilder(32)
        var escape = false
        while (true) {
            val ch = nextChar()
            if (ch < 0) throw invalid("字符串在文件结尾被截断")
            if (escape) {
                escape = false
                builder.append(ch.toChar())
                continue
            }
            when (ch) {
                '\\'.code -> escape = true
                '"'.code -> return builder.toString()
                else -> builder.append(ch.toChar())
            }
        }
    }

    private fun skipWhitespace() {
        while (true) {
            val ch = peek()
            if (ch == ' '.code || ch == '\n'.code || ch == '\r'.code || ch == '\t'.code) {
                consume()
            } else {
                return
            }
        }
    }

    private fun expect(expected: Char) {
        val ch = nextChar()
        if (ch != expected.code) {
            throw invalid("期望 '$expected'，实际 ${if (ch < 0) "EOF" else "'${ch.toChar()}'"}")
        }
    }

    private fun peek(): Int {
        if (lookahead == -2) lookahead = reader.read()
        return lookahead
    }

    private fun consume() {
        lookahead = -2
    }

    private fun nextChar(): Int {
        val ch = peek()
        lookahead = -2
        return ch
    }

    private fun invalid(detail: String): BackupRejection = BackupRejection(
        BackupRejectReason.DATA_INVALID,
        "data.json 结构非法：$detail",
    )

    companion object {
        /** 单个元素（一行记录）的字符上限：正常实体约 0.5~1 KB，这里留足 64 KiB。 */
        const val MAX_ELEMENT_CHARS = 64 * 1024
        // A full-deck practice session stores thousands of card IDs in queueCardIdsJson.
        const val MAX_SESSION_CHARS = 2 * 1024 * 1024
    }
}

/**
 * 流式把 `data.json` 灌进临时库：**边解析边分批写入**（每批 ≤ [pageSize] 行）。
 *
 * 表顺序与导出顺序一致（父表先于子表），所以外键约束在流式插入下依然成立。
 */
internal class StreamingDataLoader(
    private val dao: BackupDao,
    private val json: Json,
    private val pageSize: Int = 500,
) {
    data class LoadResult(
        val rowCounts: Map<String, Int>,
        val settingsLoaded: Boolean,
        val maxBatchRows: Int,
        val maxElementChars: Int,
        val elementCount: Int,
    )

    private interface Sink {
        suspend fun accept(rawJson: String)
        suspend fun flush()
    }

    private inner class ChunkSink<T>(
        private val serializer: KSerializer<T>,
        private val insert: suspend (List<T>) -> Unit,
    ) : Sink {
        private val buffer = ArrayList<T>(minOf(pageSize, 512))
        var rows: Int = 0
            private set

        override suspend fun accept(rawJson: String) {
            buffer.add(json.decodeFromString(serializer, rawJson))
            rows++
            if (buffer.size >= pageSize) flush()
        }

        override suspend fun flush() {
            if (buffer.isEmpty()) return
            insert(buffer.toList())
            buffer.clear()
        }
    }

    suspend fun load(dataFile: File): LoadResult {
        val counts = LinkedHashMap<String, Int>(32)
        var settingsLoaded = false
        var maxBatchRows = 0
        var maxElementChars = 0
        var elementCount = 0

        BufferedReader(
            InputStreamReader(FileInputStream(dataFile), Charsets.UTF_8),
            64 * 1024,
        ).use { reader ->
            var current: Sink? = null

            DataJsonStreamReader(reader).parse(object : DataJsonStreamReader.Sink {
                override suspend fun onTableStart(field: String) {
                    current = sinkFor(field)
                }

                override suspend fun onElement(field: String, rawJson: String) {
                    val sink = current ?: return
                    if (rawJson.length > maxElementChars) maxElementChars = rawJson.length
                    elementCount++
                    sink.accept(rawJson)
                    // Never accumulate a page of large session queues in memory.
                    if (rawJson.length > DataJsonStreamReader.MAX_ELEMENT_CHARS) sink.flush()
                }

                override suspend fun onTableEnd(field: String, rows: Int) {
                    current?.flush()
                    counts[field] = rows
                    if (minOf(rows, pageSize) > maxBatchRows) maxBatchRows = minOf(rows, pageSize)
                    current = null
                }

                override suspend fun onSettings(rawJson: String?) {
                    if (rawJson != null) {
                        dao.insertSettings(json.decodeFromString(SettingsEntity.serializer(), rawJson))
                        settingsLoaded = true
                    }
                }
            })
        }

        return LoadResult(
            rowCounts = counts,
            settingsLoaded = settingsLoaded,
            maxBatchRows = maxBatchRows,
            maxElementChars = maxElementChars,
            elementCount = elementCount,
        )
    }

    /** 字段名 → 分块插入器。未知字段返回 null（前向兼容，忽略即可）。 */
    private fun sinkFor(field: String): Sink? = when (field) {
        BackupData.FIELD_LEXEMES -> ChunkSink(LexemeEntity.serializer(), dao::insertLexemes)
        BackupData.FIELD_SENSES -> ChunkSink(SenseEntity.serializer(), dao::insertSenses)
        BackupData.FIELD_PRONUNCIATIONS ->
            ChunkSink(PronunciationEntity.serializer(), dao::insertPronunciations)

        BackupData.FIELD_SENSE_PRONUNCIATIONS ->
            ChunkSink(SensePronunciationEntity.serializer(), dao::insertSensePronunciations)

        BackupData.FIELD_MEDIA_ASSETS -> ChunkSink(MediaAssetEntity.serializer(), dao::insertMediaAssets)
        BackupData.FIELD_PRONUNCIATION_MEDIA ->
            ChunkSink(PronunciationMediaEntity.serializer(), dao::insertPronunciationMedia)

        BackupData.FIELD_TAGS -> ChunkSink(TagEntity.serializer(), dao::insertTags)
        BackupData.FIELD_SENSE_TAGS -> ChunkSink(SenseTagEntity.serializer(), dao::insertSenseTags)
        BackupData.FIELD_DECKS -> ChunkSink(DeckEntity.serializer(), dao::insertDecks)
        BackupData.FIELD_DECK_MEMBERSHIPS ->
            ChunkSink(DeckMembershipEntity.serializer(), dao::insertDeckMemberships)

        BackupData.FIELD_CARDS -> ChunkSink(CardEntity.serializer(), dao::insertCards)
        BackupData.FIELD_MEMORY_STATES -> ChunkSink(MemoryStateEntity.serializer(), dao::insertMemoryStates)
        BackupData.FIELD_REVIEW_EVENTS -> ChunkSink(ReviewEventEntity.serializer(), dao::insertReviewEvents)
        BackupData.FIELD_UNDO_EVENTS -> ChunkSink(UndoEventEntity.serializer(), dao::insertUndoEvents)
        BackupData.FIELD_PRACTICE_EVENTS ->
            ChunkSink(PracticeEventEntity.serializer(), dao::insertPracticeEvents)

        BackupData.FIELD_SESSIONS -> ChunkSink(SessionEntity.serializer(), dao::insertSessions)
        BackupData.FIELD_DAILY_LEDGER -> ChunkSink(DailyLedgerEntity.serializer(), dao::insertDailyLedger)
        BackupData.FIELD_SIBLING_EXPOSURE ->
            ChunkSink(SiblingExposureEntity.serializer(), dao::insertSiblingExposure)

        BackupData.FIELD_IMPORT_BATCHES -> ChunkSink(ImportBatchEntity.serializer(), dao::insertImportBatches)
        else -> null
    }
}
