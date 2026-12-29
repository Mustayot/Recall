package com.mustayot.recall.data.db

import androidx.room3.Dao
import androidx.room3.Embedded
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

data class ImportSenseKey(val senseId: String, val word: String)

data class ExportSense(@Embedded val sense: SenseEntity, val word: String, val kind: String)

data class ExportMedia(@Embedded val link: PronunciationMediaEntity, @Embedded val asset: MediaAssetEntity)

data class ImportSenseDetails(
    val senseId: String,
    val lexemeId: String,
    val pos: String,
    val meaningZh: String,
    val definitionEn: String?,
    val readings: String?,
)

/**
 * 导入路径专用 DAO（R03/R05）。
 *
 * 所有权：导入单元。方法可任意扩充；Lead 只保证 `RecallDatabase.importDao()` 存在。
 * 约定：所有查询必须能在流式读取过程中逐条落库，禁止把整个文件先读进内存。
 */
@Dao
interface ImportDao {
    @Query("SELECT id FROM senses WHERE deletedAtUtcMillis IS NULL ORDER BY rowid")
    suspend fun activeSenseIds(): List<String>

    @Query(
        "SELECT s.*, l.displayText AS word, l.kind FROM senses s JOIN lexemes l ON l.id = s.lexemeId " +
            "WHERE s.id IN (:ids) AND s.deletedAtUtcMillis IS NULL",
    )
    suspend fun exportSenses(ids: List<String>): List<ExportSense>

    @Query(
        "SELECT pm.*, m.* FROM pronunciation_media pm JOIN media_assets m ON m.id = pm.mediaAssetId " +
            "WHERE pm.pronunciationId IN (:ids) ORDER BY pm.pronunciationId, pm.mediaAssetId",
    )
    suspend fun exportMedia(ids: List<String>): List<ExportMedia>

    // Preserve the original encounter order when several senses match the same word.
    @Query(
        """
        SELECT s.id AS senseId, l.displayText AS word
        FROM senses s JOIN lexemes l ON l.id = s.lexemeId
        WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
        ORDER BY s.rowid
        """,
    )
    suspend fun activeSenseKeys(): List<ImportSenseKey>

    @Query(
        """
        SELECT s.id AS senseId, s.lexemeId, s.pos, s.meaningZh, s.definitionEn,
               (SELECT group_concat(p.ipaUs || '@' || p.dialect, '|')
                FROM pronunciations p JOIN sense_pronunciations sp ON sp.pronunciationId = p.id
                WHERE sp.senseId = s.id) AS readings
        FROM senses s
        WHERE s.id IN (:senseIds)
        ORDER BY s.rowid
        """,
    )
    suspend fun senseDetails(senseIds: List<String>): List<ImportSenseDetails>

    @Query("""
        SELECT s.* FROM senses s JOIN lexemes l ON l.id = s.lexemeId
        JOIN deck_memberships dm ON dm.senseId = s.id
        WHERE dm.deckId = :deck AND l.displayText = :word AND s.pos = :pos
          AND s.promptEnToZh = :prompt
          AND s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
    """)
    suspend fun originalSense(deck: String, word: String, pos: String, prompt: String): List<SenseEntity>

    @Query("""
        UPDATE pronunciations SET ipaUs = :replacement
        WHERE ipaUs = :original AND dialect = 'en-US' AND readingConfirmed = 0
          AND id IN (SELECT pronunciationId FROM sense_pronunciations WHERE senseId = :sense AND isDefault = 1)
          AND NOT EXISTS (SELECT 1 FROM sense_pronunciations other
                          WHERE other.pronunciationId = pronunciations.id AND other.senseId != :sense)
    """)
    suspend fun reviseDefaultReading(sense: String, original: String, replacement: String)


    @Query("SELECT COUNT(*) FROM import_batches WHERE fingerprint = :fingerprint")
    suspend fun batchCountByFingerprint(fingerprint: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertBatch(batch: ImportBatchEntity)

    /**
     * R06「待修正清单」：导入时被判为「泄露答案 / 无消歧语境」而标记 needsFix 的词义。
     *
     * 标记方式是往 `senses.sourcesJson` 里追加一条保留来源 `recall.import.pendingFix`
     * （数据库 schema 由 Lead 锁定，不能新增列；复用来源列表是唯一不动 schema 的持久化通道）。
     */
    @Query(
        "SELECT DISTINCT s.id FROM senses s WHERE s.deletedAtUtcMillis IS NULL " +
            "AND s.sourcesJson LIKE '%' || :marker || '%'",
    )
    suspend fun senseIdsWithSourceMarker(marker: String): List<String>

    /**
     * R05：某个导入条目下标上的**全部**音频关联。
     *
     * 这里返回的是逐行 (pronunciationId, mediaAssetId)，故意不提供任何"按条目下标聚合"的查询：
     * 同一个词条的两个读音必须各占一行，压成 Map 会让第二个读音的音频被覆盖。
     */
    @Query("SELECT * FROM pronunciation_media WHERE entryIndex = :entryIndex ORDER BY pronunciationIndex")
    suspend fun mediaLinksForEntry(entryIndex: Int): List<PronunciationMediaEntity>

    /**
     * R06：把某个词义的卡片全部暂停 = 不进正式队列（队列查询以 `pausedAtUtcMillis IS NULL` 过滤）。
     * needsFix 的词义用这个动作保证「导入但不进正式队列」。
     */
    @Query("UPDATE cards SET pausedAtUtcMillis = :at WHERE senseId = :senseId")
    suspend fun pauseCardsForSense(senseId: String, at: Long)

    /**
     * R05：**原地更新**一条读音的「读音确认 / 实际朗读词形 / 核验状态」。
     *
     * ⚠️ 绝对不能用 `PronunciationDao.insert`（`OnConflictStrategy.REPLACE`）来改既有读音：
     * SQLite 的 `INSERT OR REPLACE` 是「先 DELETE 再 INSERT」，而 `sense_pronunciations` 与
     * `pronunciation_media` 对 `pronunciations(id)` 都是 `ON DELETE CASCADE`——
     * 一次 REPLACE 会把这个读音挂着的**全部音频关联**和**词义关联**一起级联删掉
     * （真实故障：多读音导入后 `forSense` 只剩一条、`pronunciation_media` 全空）。
     */
    @Query(
        "UPDATE pronunciations SET readingConfirmed = :readingConfirmed, readingSource = :readingSource, " +
            "spokenForm = :spokenForm, verificationStatus = :verificationStatus WHERE id = :pronunciationId",
    )
    suspend fun updateReading(
        pronunciationId: String,
        readingConfirmed: Boolean,
        readingSource: String?,
        spokenForm: String?,
        verificationStatus: String,
    )
}
