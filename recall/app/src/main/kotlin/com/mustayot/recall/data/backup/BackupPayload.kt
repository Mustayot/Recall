package com.mustayot.recall.data.backup

import com.mustayot.recall.core.backup.BackupRejectReason
import com.mustayot.recall.core.backup.BackupRejection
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
import kotlinx.serialization.Serializable

/**
 * 完整逻辑转储：一次完整备份需要的全部数据，且不含只对内存有意义的东西。
 *
 * 字段顺序就是 `data.json` 里数组的书写顺序；导出端按同一份表清单流式写（见 `BackupStreaming`），
 * 两边靠 `tableDumps()` 这份唯一清单保持一致，避免「加了一张表但备份里悄悄漏了」。
 */
@Serializable
data class BackupData(
    val lexemes: List<LexemeEntity> = emptyList(),
    val senses: List<SenseEntity> = emptyList(),
    val pronunciations: List<PronunciationEntity> = emptyList(),
    val sensePronunciations: List<SensePronunciationEntity> = emptyList(),
    val mediaAssets: List<MediaAssetEntity> = emptyList(),
    val pronunciationMedia: List<PronunciationMediaEntity> = emptyList(),
    val tags: List<TagEntity> = emptyList(),
    val senseTags: List<SenseTagEntity> = emptyList(),
    val decks: List<DeckEntity> = emptyList(),
    val deckMemberships: List<DeckMembershipEntity> = emptyList(),
    val cards: List<CardEntity> = emptyList(),
    val memoryStates: List<MemoryStateEntity> = emptyList(),
    val reviewEvents: List<ReviewEventEntity> = emptyList(),
    val undoEvents: List<UndoEventEntity> = emptyList(),
    val practiceEvents: List<PracticeEventEntity> = emptyList(),
    val sessions: List<SessionEntity> = emptyList(),
    val dailyLedger: List<DailyLedgerEntity> = emptyList(),
    val siblingExposure: List<SiblingExposureEntity> = emptyList(),
    val importBatches: List<ImportBatchEntity> = emptyList(),
    val settings: SettingsEntity? = null,
) {
    /** 逐表行数（键为 `data.json` 字段名，和 [tableDumps] 一致）。 */
    fun rowCounts(): Map<String, Int> = linkedMapOf(
        FIELD_LEXEMES to lexemes.size,
        FIELD_SENSES to senses.size,
        FIELD_PRONUNCIATIONS to pronunciations.size,
        FIELD_SENSE_PRONUNCIATIONS to sensePronunciations.size,
        FIELD_MEDIA_ASSETS to mediaAssets.size,
        FIELD_PRONUNCIATION_MEDIA to pronunciationMedia.size,
        FIELD_TAGS to tags.size,
        FIELD_SENSE_TAGS to senseTags.size,
        FIELD_DECKS to decks.size,
        FIELD_DECK_MEMBERSHIPS to deckMemberships.size,
        FIELD_CARDS to cards.size,
        FIELD_MEMORY_STATES to memoryStates.size,
        FIELD_REVIEW_EVENTS to reviewEvents.size,
        FIELD_UNDO_EVENTS to undoEvents.size,
        FIELD_PRACTICE_EVENTS to practiceEvents.size,
        FIELD_SESSIONS to sessions.size,
        FIELD_DAILY_LEDGER to dailyLedger.size,
        FIELD_SIBLING_EXPOSURE to siblingExposure.size,
        FIELD_IMPORT_BATCHES to importBatches.size,
    )

    companion object {
        const val FIELD_LEXEMES = "lexemes"
        const val FIELD_SENSES = "senses"
        const val FIELD_PRONUNCIATIONS = "pronunciations"
        const val FIELD_SENSE_PRONUNCIATIONS = "sensePronunciations"
        const val FIELD_MEDIA_ASSETS = "mediaAssets"
        const val FIELD_PRONUNCIATION_MEDIA = "pronunciationMedia"
        const val FIELD_TAGS = "tags"
        const val FIELD_SENSE_TAGS = "senseTags"
        const val FIELD_DECKS = "decks"
        const val FIELD_DECK_MEMBERSHIPS = "deckMemberships"
        const val FIELD_CARDS = "cards"
        const val FIELD_MEMORY_STATES = "memoryStates"
        const val FIELD_REVIEW_EVENTS = "reviewEvents"
        const val FIELD_UNDO_EVENTS = "undoEvents"
        const val FIELD_PRACTICE_EVENTS = "practiceEvents"
        const val FIELD_SESSIONS = "sessions"
        const val FIELD_DAILY_LEDGER = "dailyLedger"
        const val FIELD_SIBLING_EXPOSURE = "siblingExposure"
        const val FIELD_IMPORT_BATCHES = "importBatches"
        const val FIELD_SETTINGS = "settings"
    }
}

/**
 * 校验结果。
 *
 * [Corrupt] 保留 `reason` 字符串（面向用户/日志），同时带 [code] 结构化原因码（面向测试与统计），
 * 这样「每一项失败都有专属错误类型」不会退化成一句「格式错误」。
 */
sealed interface RestoreResult {
    data class Verified(val data: BackupData, val media: Map<String, ByteArray>) : RestoreResult
    data class Corrupt(
        val reason: String,
        val code: BackupRejectReason = BackupRejectReason.UNKNOWN,
    ) : RestoreResult

    val rejection: BackupRejection?
        get() = (this as? Corrupt)?.let { BackupRejection(it.code, it.reason) }
}

data class RestoreReport(
    val lexemes: Int,
    val senses: Int,
    val cards: Int,
    val reviewEvents: Int,
    val mediaFiles: Int,
    val preRestoreBackup: String?,
)

/**
 * 导出过程观察者：测试用它证明「大表是分批写入的」，UI 用它做进度。
 * 默认实现什么都不做，所以老调用点不需要改。
 */
interface BackupExportObserver {
    fun onPhase(phase: String) {}
    fun onPage(table: String, pageIndex: Int, rows: Int) {}
    fun onTableComplete(table: String, rows: Int) {}
    fun onMedia(archivePath: String, bytes: Long) {}

    companion object {
        val NONE: BackupExportObserver = object : BackupExportObserver {}
    }
}

/**
 * 导出实测统计（R01 证据用）。
 *
 * `dbFileShaBefore/After` 相等 + `walCheckpointResult` 一起证明：导出期间没有任何事务插进来
 * 改动数据库文件，导出的逻辑快照对应磁盘上唯一一个已提交状态。
 */
data class BackupExportStats(
    val tableRows: Map<String, Int>,
    val tablePages: Map<String, Int>,
    val totalPages: Int,
    val maxPageRows: Int,
    val mediaFiles: Int,
    val entryCount: Int,
    val dataBytes: Long,
    val walCheckpointResult: String,
    val foreignKeyViolations: Int,
    val dbFileBytesBefore: Long,
    val dbFileBytesAfter: Long,
    val dbFileShaBefore: String,
    val dbFileShaAfter: String,
    val transactionMillis: Long,
) {
    /** 是否真的分页了（任何一张表页数 > 1）。 */
    val paginated: Boolean get() = tablePages.values.any { it > 1 }
    val singlePageMax: Int get() = maxPageRows

    fun summary(): String = buildString {
        append("entries=").append(entryCount)
        append(" dataBytes=").append(dataBytes)
        append(" pages=").append(totalPages).append(" maxPageRows=").append(maxPageRows)
        append(" media=").append(mediaFiles)
        append(" checkpoint=").append(walCheckpointResult)
        append(" fkViolations=").append(foreignKeyViolations)
        append(" dbBytes=").append(dbFileBytesBefore).append("->").append(dbFileBytesAfter)
        append(" dbShaStable=").append(dbFileShaBefore == dbFileShaAfter)
        append(" txMillis=").append(transactionMillis)
    }
}

/**
 * 导出阶段码 → 面向用户的中文标签（UI 展示进度用）。
 *
 * 阶段码来自 [BackupExportObserver.onPhase]（`checkpoint` / `snapshot` / `data` / `media` /
 * `manifest` / `done`）；未知阶段原样返回，避免把内部码硬编码进 UI。
 */
fun backupPhaseLabel(phase: String): String = when (phase) {
    "checkpoint" -> "整理数据库…"
    "snapshot" -> "生成一致性快照…"
    "data" -> "导出词库与学习记录…"
    "media" -> "导出音频…"
    "manifest" -> "写入校验清单…"
    "done" -> "备份完成"
    else -> phase
}
