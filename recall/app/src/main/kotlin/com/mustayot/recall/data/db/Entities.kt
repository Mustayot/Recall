package com.mustayot.recall.data.db

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import kotlinx.serialization.Serializable

/**
 * Room v1 schema for Recall.
 *
 * Conventions:
 *  - All identifiers are UUID strings (room to grow towards sync; no auto-increment identity).
 *  - All timestamps are UTC epoch milliseconds.
 *  - Soft deletion uses `deletedAtUtcMillis`; the recycle bin is a query, not a separate table.
 *  - List/structured fields are stored as JSON text through [JsonConverters].
 */
@Entity(tableName = "lexemes", indices = [Index("normalizedKey"), Index("deletedAtUtcMillis")])
@Serializable
data class LexemeEntity(
    @PrimaryKey val id: String,
    val displayText: String,
    val normalizedKey: String,
    val kind: String,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long,
    val deletedAtUtcMillis: Long? = null,
)

@Entity(
    tableName = "senses",
    indices = [
        Index("lexemeId"),
        Index("deletedAtUtcMillis"),
        Index(value = ["lexemeId", "pos"]),
    ],
    foreignKeys = [
        ForeignKey(
            entity = LexemeEntity::class,
            parentColumns = ["id"],
            childColumns = ["lexemeId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
@Serializable
data class SenseEntity(
    @PrimaryKey val id: String,
    val lexemeId: String,
    val pos: String,
    val meaningZh: String,
    val definitionEn: String? = null,
    val exampleEn: String? = null,
    val exampleZh: String? = null,
    val collocationsJson: String = "[]",
    val synonymNotesJson: String = "[]",
    val antonymsJson: String = "[]",
    val commonErrorsJson: String = "[]",
    val register: String? = null,
    val sourcesJson: String = "[]",
    val promptEnToZh: String? = null,
    val promptZhToEn: String? = null,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long,
    val deletedAtUtcMillis: Long? = null,
)

@Entity(
    tableName = "pronunciations",
    indices = [Index("lexemeId")],
    foreignKeys = [
        ForeignKey(
            entity = LexemeEntity::class,
            parentColumns = ["id"],
            childColumns = ["lexemeId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
@Serializable
data class PronunciationEntity(
    @PrimaryKey val id: String,
    val lexemeId: String,
    val ipaUs: String,
    val dialect: String = "en-US",
    val spokenForm: String? = null,
    val sourceRefsJson: String = "[]",
    val verificationStatus: String = "unverified",
    /**
     * R1/R05：异音同形词（read /red/ 与 /riːd/ 之类）**具体读音**是否已被来源确认。
     * 靠拼写猜出来的读音不许置 true；音频与读音的绑定必须能追溯到本条。
     */
    @ColumnInfo(defaultValue = "0") val readingConfirmed: Boolean = false,
    /** 读音确认依据（来源页 URL 或说明）。 */
    val readingSource: String? = null,
)

@Entity(
    tableName = "sense_pronunciations",
    primaryKeys = ["senseId", "pronunciationId"],
    indices = [Index("pronunciationId"), Index("senseId")],
    foreignKeys = [
        ForeignKey(
            entity = SenseEntity::class,
            parentColumns = ["id"],
            childColumns = ["senseId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = PronunciationEntity::class,
            parentColumns = ["id"],
            childColumns = ["pronunciationId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
@Serializable
data class SensePronunciationEntity(
    val senseId: String,
    val pronunciationId: String,
    val isDefault: Boolean = false,
)

@Entity(tableName = "media_assets", indices = [Index(value = ["sha256"], unique = true)])
@Serializable
data class MediaAssetEntity(
    @PrimaryKey val id: String,
    val sha256: String,
    val relativePath: String,
    val mime: String,
    val bytes: Long,
    val sourcePage: String? = null,
    val author: String? = null,
    val license: String? = null,
    val licenseUrl: String? = null,
    val modifications: String? = null,
    val provenance: String? = null,
    val verificationStatus: String = "unverified",
    // ── R1/R1-A 新增：音频缓存与「来源核验 / 格式验证 / 人工审听」三级事实分离 ──
    /** 下载来源的最终 HTTPS URL（缓存条目可追溯）。 */
    val remoteUrl: String? = null,
    /** `imported`（导入包内媒体）或 `downloaded`（在线获取后本地缓存）。 */
    @ColumnInfo(defaultValue = "'imported'") val cacheOrigin: String = "imported",
    /** 下载完成时间（UTC 毫秒）。 */
    val fetchedAtUtcMillis: Long? = null,
    /** 容器/编码/可解码性是否已实测通过（扩展名不算证据）。 */
    @ColumnInfo(defaultValue = "0") val formatVerified: Boolean = false,
    val formatVerifiedAtUtcMillis: Long? = null,
    /** 实测时长；无法解码时为 null。 */
    val durationMs: Long? = null,
    val sampleRateHz: Int? = null,
    val channels: Int? = null,
    /** `en-US` / `en-GB` / `unknown`；只有 en-US 允许用于正式发音。 */
    val accent: String? = null,
    /** 具有明确许可、且真人实际听过确认的事实位。自动校验永远不许写 true。 */
    @ColumnInfo(defaultValue = "0") val humanAudited: Boolean = false,
    val auditedAtUtcMillis: Long? = null,
    /** 元数据来源：`commons` / `freedictionary` / `wiktionary` / `kaikki` / `import`。 */
    val apiSource: String? = null,
)

@Entity(
    tableName = "pronunciation_media",
    primaryKeys = ["pronunciationId", "mediaAssetId"],
    indices = [Index("mediaAssetId")],
    foreignKeys = [
        ForeignKey(
            entity = PronunciationEntity::class,
            parentColumns = ["id"],
            childColumns = ["pronunciationId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = MediaAssetEntity::class,
            parentColumns = ["id"],
            childColumns = ["mediaAssetId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
@Serializable
data class PronunciationMediaEntity(
    val pronunciationId: String,
    val mediaAssetId: String,
    val isDefault: Boolean = false,
    // ── R05：音频与「条目下标 / 读音下标 / 实际读音词形」的完整关联，禁止压成 Map<条目下标, audio> ──
    /** 该音频在导入条目里的条目下标（导入来源可追溯；手动/下载来源为 null）。 */
    val entryIndex: Int? = null,
    /** 条目内读音下标。 */
    val pronunciationIndex: Int? = null,
    /** 该音频实际朗读的词形（如 `read`、`read-past`），用于确认异音同形词的读音。 */
    val matchedSpokenForm: String? = null,
    /** 关联依据：文件名 / 来源元数据 / 手工指定。 */
    val matchReason: String? = null,
)

@Entity(tableName = "tags", indices = [Index(value = ["name"], unique = true)])
@Serializable
data class TagEntity(
    @PrimaryKey val id: String,
    val name: String,
)

@Entity(
    tableName = "sense_tags",
    primaryKeys = ["senseId", "tagId"],
    indices = [Index("tagId")],
    foreignKeys = [
        ForeignKey(
            entity = SenseEntity::class,
            parentColumns = ["id"],
            childColumns = ["senseId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = TagEntity::class,
            parentColumns = ["id"],
            childColumns = ["tagId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
@Serializable
data class SenseTagEntity(
    val senseId: String,
    val tagId: String,
)

@Entity(tableName = "decks", indices = [Index("deletedAtUtcMillis")])
@Serializable
data class DeckEntity(
    @PrimaryKey val id: String,
    val name: String,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long,
    val deletedAtUtcMillis: Long? = null,
)

@Entity(
    tableName = "deck_memberships",
    primaryKeys = ["deckId", "senseId"],
    indices = [Index("senseId")],
    foreignKeys = [
        ForeignKey(
            entity = DeckEntity::class,
            parentColumns = ["id"],
            childColumns = ["deckId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = SenseEntity::class,
            parentColumns = ["id"],
            childColumns = ["senseId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
@Serializable
data class DeckMembershipEntity(
    val deckId: String,
    val senseId: String,
    val addedAtUtcMillis: Long,
)

/**
 * A card is unique per (senseId, direction, pronunciationVariantKey). The variant key is a non-null
 * empty string for the default pronunciation, because SQLite treats NULLs as distinct inside a unique
 * index and would otherwise allow duplicate non-audio cards (contract §13.3).
 */
@Entity(
    tableName = "cards",
    indices = [
        Index(value = ["senseId", "direction", "pronunciationVariantKey"], unique = true),
        Index("senseId"),
        Index("pausedAtUtcMillis"),
    ],
    foreignKeys = [
        ForeignKey(
            entity = SenseEntity::class,
            parentColumns = ["id"],
            childColumns = ["senseId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
@Serializable
data class CardEntity(
    @PrimaryKey val id: String,
    val senseId: String,
    val direction: String,
    val pronunciationId: String? = null,
    @ColumnInfo(defaultValue = "") val pronunciationVariantKey: String = "",
    val createdAtUtcMillis: Long,
    val pausedAtUtcMillis: Long? = null,
)

@Entity(
    tableName = "memory_states",
    indices = [Index("dueUtcMillis"), Index(value = ["dueUtcMillis", "cardId"])],
    foreignKeys = [
        ForeignKey(
            entity = CardEntity::class,
            parentColumns = ["id"],
            childColumns = ["cardId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
@Serializable
data class MemoryStateEntity(
    @PrimaryKey val cardId: String,
    val schedulerVersion: String,
    val state: Int,
    val step: Int? = null,
    val dueUtcMillis: Long,
    val lastReviewUtcMillis: Long? = null,
    val difficulty: Double? = null,
    val stability: Double? = null,
    val revision: Long = 0L,
)

@Entity(
    tableName = "review_events",
    indices = [
        Index(value = ["presentationId"], unique = true),
        Index("cardId"),
        Index("senseId"),
        Index("sessionId"),
        Index("learningDay"),
        Index(value = ["cardId", "reviewedAtUtcMillis"]),
    ],
    foreignKeys = [
        ForeignKey(
            entity = CardEntity::class,
            parentColumns = ["id"],
            childColumns = ["cardId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
@Serializable
data class ReviewEventEntity(
    @PrimaryKey val eventId: String,
    /** Equals the presentation id; makes "one valid rating per presentation" a database guarantee. */
    val presentationId: String,
    val cardId: String,
    val senseId: String,
    val sessionId: String,
    val direction: String,
    val rating: Int,
    val reviewedAtUtcMillis: Long,
    val learningDay: String,
    val schedulerVersion: String,
    val stateBefore: Int,
    val stepBefore: Int? = null,
    val dueBeforeUtcMillis: Long,
    val lastReviewBeforeUtcMillis: Long? = null,
    val stabilityBefore: Double? = null,
    val difficultyBefore: Double? = null,
    val revisionBefore: Long = 0L,
    val stateAfter: Int,
    val stepAfter: Int? = null,
    val dueAfterUtcMillis: Long,
    val lastReviewAfterUtcMillis: Long,
    val stabilityAfter: Double? = null,
    val difficultyAfter: Double? = null,
    val revisionAfter: Long = 0L,
    val consumedNewQuota: Boolean = false,
    val elapsedDays: Int? = null,
    val intervalMillis: Long = 0L,
    val undone: Boolean = false,
)

@Entity(
    tableName = "undo_events",
    indices = [Index("reviewEventId"), Index("sessionId")],
)
@Serializable
data class UndoEventEntity(
    @PrimaryKey val id: String,
    val reviewEventId: String,
    val sessionId: String,
    val undoneAtUtcMillis: Long,
    val restoredPresentationId: String,
)

@Entity(
    tableName = "practice_events",
    indices = [Index("cardId"), Index("sessionId")],
)
@Serializable
data class PracticeEventEntity(
    @PrimaryKey val id: String,
    val cardId: String,
    val sessionId: String,
    val mode: String,
    val rating: Int,
    val reviewedAtUtcMillis: Long,
    val learningDay: String,
)

@Entity(tableName = "sessions", indices = [Index("endedAtUtcMillis")])
@Serializable
data class SessionEntity(
    @PrimaryKey val id: String,
    val mode: String,
    val deckIdsJson: String,
    val startedAtUtcMillis: Long,
    val learningDay: String,
    val endedAtUtcMillis: Long? = null,
    val currentPresentationCardId: String? = null,
    val currentPresentationId: String? = null,
    val revealed: Boolean = false,
    val queueCursor: Int = 0,
    val queueCardIdsJson: String = "[]",
    val version: Long = 0L,
    val activeStudyMillis: Long = 0L,
)

@Entity(
    tableName = "daily_ledger",
    primaryKeys = ["learningDay", "senseId"],
    indices = [Index("senseId")],
)
@Serializable
data class DailyLedgerEntity(
    val learningDay: String,
    val senseId: String,
    val firstRatedAtUtcMillis: Long,
    val cardId: String,
)

@Entity(
    tableName = "sibling_exposure",
    primaryKeys = ["learningDay", "lexemeId"],
    indices = [Index("lexemeId")],
)
@Serializable
data class SiblingExposureEntity(
    val learningDay: String,
    val lexemeId: String,
    val firstRatedAtUtcMillis: Long,
    val ratedCardCount: Int,
)

@Entity(tableName = "import_batches", indices = [Index(value = ["fingerprint"], unique = true)])
@Serializable
data class ImportBatchEntity(
    @PrimaryKey val id: String,
    val fingerprint: String,
    val importedAtUtcMillis: Long,
    val deckId: String? = null,
    val sourceName: String? = null,
    val entriesCount: Int,
    val newSenses: Int,
    val exactDuplicates: Int,
    val conflicts: Int,
    val reportJson: String,
)

@Entity(tableName = "app_settings")
@Serializable
data class SettingsEntity(
    @PrimaryKey val id: Int = 1,
    val schemaVersion: Int = 1,
    val desiredRetention: Double = 0.90,
    val dailyNewSenseQuota: Int = 20,
    val dayBoundaryHour: Int = 4,
    val zoneId: String = "Asia/Shanghai",
    val zoneCaptured: Boolean = false,
    val themeMode: String = "system",
    val ttsAutoPlay: Boolean = false,
    val preferredVoiceName: String? = null,
    val reminderEnabled: Boolean = false,
    val reminderMinuteOfDay: Int = 20 * 60,
    val audioCardsEnabled: Boolean = false,
    val activeStudyMillis: Long = 0L,
    val updatedAtUtcMillis: Long = 0L,
)

/**
 * R01：数据库与媒体目录的世代号。恢复时必须同世代提交——数据库换新而媒体还是旧的（或反之）会造成
 * 「库里有实体、磁盘没有文件」或是「文件在、实体消失」，属于不可接受的半恢复状态。
 *
 * `files/media/generation.txt` 存同一个 [mediaGeneration]，启动时两边不一致即视为半恢复并回滚。
 */
@Entity(tableName = "data_generation")
@Serializable
data class DataGenerationEntity(
    @PrimaryKey val id: Int = 1,
    /** 数据库内容世代（每次恢复成功 +1）。 */
    val generation: Long = 1L,
    /** 媒体目录世代（必须与数据库同世代）。 */
    val mediaGeneration: Long = 1L,
    val committedAtUtcMillis: Long = 0L,
)

/**
 * R01：恢复提交协议日志。任何一次恢复都要先落一条 journal，再按
 * STAGING → STAGED → SWAPPING → SWAPPED 推进；进程中途崩溃时启动流程读 journal 决定回滚还是续做。
 */
@Entity(tableName = "restore_journal")
@Serializable
data class RestoreJournalEntity(
    @PrimaryKey val id: String,
    /** STAGING / STAGED / SWAPPING / SWAPPED / FAILED */
    val phase: String,
    val stagingDir: String? = null,
    val preRestoreDbPath: String? = null,
    val preRestoreMediaPath: String? = null,
    val startedAtUtcMillis: Long,
    val updatedAtUtcMillis: Long,
    val errorMessage: String? = null,
    val dbGeneration: Long = 0L,
    val mediaGeneration: Long = 0L,
)

/**
 * R1-A：批量下载发音的持久化任务队列，支持进度、取消、重试与断点恢复（进程被杀也能续）。
 * `state ∈ {PENDING, DOWNLOADING, DONE, FAILED, SKIPPED}`
 */
@Entity(
    tableName = "audio_download_tasks",
    indices = [Index("pronunciationId"), Index("state")],
)
@Serializable
data class AudioDownloadTaskEntity(
    @PrimaryKey val id: String,
    val pronunciationId: String,
    val word: String,
    val remoteUrl: String? = null,
    val apiSource: String? = null,
    val state: String = "PENDING",
    val attempts: Int = 0,
    val lastError: String? = null,
    val createdAtUtcMillis: Long = 0L,
    val updatedAtUtcMillis: Long = 0L,
)
