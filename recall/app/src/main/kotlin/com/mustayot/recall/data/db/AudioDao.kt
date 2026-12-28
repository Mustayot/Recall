package com.mustayot.recall.data.db

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Update

/**
 * 发音缓存 / 音频关联 DAO（R1-A、R05、R04）。
 *
 * 所有权：发音单元。Lead 只在此文件已声明的方法基础上保持 `RecallDatabase.audioDao()` 可用，
 * 方法可任意扩充；**禁止**把多读音音频压成 `Map<entryIndex, audio>`，每条关联都必须落到
 * `pronunciation_media(pronunciationId, mediaAssetId)` 一行。
 *
 * R1-A 新增部分说明：
 *  - 批量事实查询 [cardAudioFactsRows] / [ipaCountsForLexemes] / [lexemeCountsForIpa]：
 *    无论多少张卡片，永远只跑 3 条 SQL（禁止 N+1）；
 *  - 缓存清理 [downloadedAssets] + [deleteLinksForAsset] + [clearTasks]：先删关联再删媒体，
 *    不依赖外键级联的 PRAGMA 状态；
 *  - 默认绑定切换 [clearDefaultLinks]：手动替换/重新下载时先摘掉旧默认，再挂新的；
 *  - [markReadingConfirmed]：异音同形词的「具体读音已被来源确认」由下载流程写入
 *    （依据是文件名里的 spokenForm，例如 `En-us-read-past.ogg` ↔ `/red/`）。
 */
@Dao
interface AudioDao {

    @Query("SELECT * FROM media_assets WHERE id = :mediaId")
    suspend fun mediaById(mediaId: String): MediaAssetEntity?

    @Query("SELECT * FROM media_assets WHERE sha256 = :sha256")
    suspend fun mediaBySha(sha256: String): MediaAssetEntity?

    @Query("SELECT * FROM pronunciation_media WHERE pronunciationId = :pronunciationId")
    suspend fun mediaLinksFor(pronunciationId: String): List<PronunciationMediaEntity>

    /** 某个读音挂着的全部媒体（默认绑定排最前）。 */
    @Query(
        """
        SELECT m.* FROM media_assets m
        JOIN pronunciation_media pm ON pm.mediaAssetId = m.id
        WHERE pm.pronunciationId = :pronunciationId
        ORDER BY pm.isDefault DESC, m.bytes ASC
        """
    )
    suspend fun assetsForPronunciation(pronunciationId: String): List<MediaAssetEntity>

    @Query(
        """
        SELECT p.id AS pronunciationId, p.ipaUs AS ipaUs, p.dialect AS dialect,
               p.spokenForm AS spokenForm, p.verificationStatus AS verificationStatus,
               p.readingConfirmed AS readingConfirmed,
               m.verificationStatus AS mediaVerificationStatus,
               m.id AS mediaId, m.relativePath AS relativePath, m.mime AS mime,
               m.bytes AS bytes, m.sha256 AS sha256, m.accent AS accent,
               m.formatVerified AS formatVerified, m.sourcePage AS sourcePage,
               m.author AS author, m.license AS license, m.humanAudited AS humanAudited,
               pm.matchedSpokenForm AS matchedSpokenForm
        FROM pronunciations p
        LEFT JOIN pronunciation_media pm ON pm.pronunciationId = p.id AND pm.isDefault = 1
        LEFT JOIN media_assets m ON m.id = pm.mediaAssetId
        WHERE p.id = :pronunciationId
        LIMIT 1
        """
    )
    suspend fun audioFactsRow(pronunciationId: String): AudioFactsRow?

    /**
     * 批量取「卡片 → 读音 → 默认媒体」的事实行（R04 的关键查询）。
     *
     * 一次 SQL 拿完一批卡片：卡片没显式绑读音时回落到该 sense 的默认读音（`sense_pronunciations`），
     * 媒体只取默认绑定。**禁止**改成「循环里一条条查」。
     */
    @Query(
        """
        SELECT c.id AS cardId, c.direction AS direction,
               COALESCE(p.id, p2.id) AS pronunciationId,
               COALESCE(p.lexemeId, p2.lexemeId) AS lexemeId,
               COALESCE(p.ipaUs, p2.ipaUs) AS ipaUs,
               COALESCE(p.dialect, p2.dialect) AS dialect,
               COALESCE(p.spokenForm, p2.spokenForm) AS spokenForm,
               COALESCE(p.verificationStatus, p2.verificationStatus) AS verificationStatus,
               COALESCE(p.readingConfirmed, p2.readingConfirmed) AS readingConfirmed,
               m.verificationStatus AS mediaVerificationStatus,
               m.id AS mediaId, m.relativePath AS relativePath, m.accent AS accent,
               m.formatVerified AS formatVerified, m.humanAudited AS humanAudited,
               m.author AS author, m.license AS license, m.licenseUrl AS licenseUrl,
               m.sourcePage AS sourcePage, pm.matchedSpokenForm AS matchedSpokenForm
        FROM cards c
        LEFT JOIN pronunciations p ON p.id = c.pronunciationId
        LEFT JOIN sense_pronunciations sp2
               ON sp2.senseId = c.senseId AND sp2.isDefault = 1 AND p.id IS NULL
        LEFT JOIN pronunciations p2 ON p2.id = sp2.pronunciationId
        LEFT JOIN pronunciation_media pm
               ON pm.pronunciationId = COALESCE(p.id, p2.id) AND pm.isDefault = 1
        LEFT JOIN media_assets m ON m.id = pm.mediaAssetId
        WHERE c.id IN (:cardIds)
        """
    )
    suspend fun cardAudioFactsRows(cardIds: List<String>): List<CardAudioFactsRow>

    /** 每个词条有几种不同的 IPA（>1 即异音同形词 → 歧义读音）。 */
    @Query(
        """
        SELECT p.lexemeId AS lexemeId, COUNT(DISTINCT p.ipaUs) AS ipaCount
        FROM pronunciations p
        WHERE p.lexemeId IN (:lexemeIds)
        GROUP BY p.lexemeId
        """
    )
    suspend fun ipaCountsForLexemes(lexemeIds: List<String>): List<LexemeIpaCountRow>

    /** 每个 IPA 被几个不同词条共用（>1 即同音词组 → 听音卡区分不了词）。 */
    @Query(
        """
        SELECT p.ipaUs AS ipaUs, COUNT(DISTINCT p.lexemeId) AS lexemeCount
        FROM pronunciations p
        WHERE p.ipaUs IN (:ipas)
        GROUP BY p.ipaUs
        """
    )
    suspend fun lexemeCountsForIpa(ipas: List<String>): List<IpaLexemeCountRow>

    /** 异音同形词的读音确认（只允许由「文件名/来源页证据」驱动，不许按拼写猜）。 */
    @Query("UPDATE pronunciations SET readingConfirmed = 1, readingSource = :source WHERE id = :pronunciationId")
    suspend fun markReadingConfirmed(pronunciationId: String, source: String?)

    /** 某个词库（deck）里所有读音，供批量下载使用。 */
    @Query(
        """
        SELECT DISTINCT p.id AS pronunciationId, l.displayText AS word,
               p.spokenForm AS spokenForm, p.ipaUs AS ipaUs, l.id AS lexemeId
        FROM deck_memberships dm
        JOIN senses s ON s.id = dm.senseId AND s.deletedAtUtcMillis IS NULL
        JOIN lexemes l ON l.id = s.lexemeId AND l.deletedAtUtcMillis IS NULL
        JOIN sense_pronunciations sp ON sp.senseId = s.id
        JOIN pronunciations p ON p.id = sp.pronunciationId
        WHERE dm.deckId = :deckId
        ORDER BY l.displayText, p.ipaUs
        """
    )
    suspend fun deckPronunciationRows(deckId: String): List<DeckPronunciationRow>

    // ── 默认绑定切换 ──

    @Query("UPDATE pronunciation_media SET isDefault = 0 WHERE pronunciationId = :pronunciationId")
    suspend fun clearDefaultLinks(pronunciationId: String)

    @Query("DELETE FROM pronunciation_media WHERE mediaAssetId = :assetId")
    suspend fun deleteLinksForAsset(assetId: String)

    @Query("DELETE FROM pronunciation_media WHERE pronunciationId = :pronunciationId")
    suspend fun deleteLinksForPronunciation(pronunciationId: String)

    @Query("SELECT COUNT(*) FROM pronunciation_media WHERE mediaAssetId = :assetId")
    suspend fun linkCountForAsset(assetId: String): Int

    @Query("DELETE FROM media_assets WHERE id = :assetId")
    suspend fun deleteAssetRow(assetId: String)

    // ── 下载任务队列（R1-A 断点恢复） ──

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(task: AudioDownloadTaskEntity)

    @Query("SELECT * FROM audio_download_tasks WHERE state IN ('PENDING', 'DOWNLOADING') ORDER BY createdAtUtcMillis")
    suspend fun pendingTasks(): List<AudioDownloadTaskEntity>

    /**
     * R2-03：分页读取可恢复任务（PENDING / 残留 DOWNLOADING）。
     * 用 LIMIT/OFFSET 分块，禁止把整批 id 拼进 `IN (...)` 超 SQLite 999 变量上限。
     */
    @Query("SELECT * FROM audio_download_tasks WHERE state IN ('PENDING', 'DOWNLOADING') ORDER BY createdAtUtcMillis LIMIT :limit OFFSET :offset")
    suspend fun resumableTasksPage(limit: Int, offset: Int): List<AudioDownloadTaskEntity>

    /** R2-03：可恢复任务总数（测试与诊断用）。 */
    @Query("SELECT COUNT(*) FROM audio_download_tasks WHERE state IN ('PENDING', 'DOWNLOADING')")
    suspend fun resumableTaskCount(): Int

    /** R2-03：用户主动取消单个读音的下载任务（只取消未完成态，已完成的不动）。 */
    @Query("UPDATE audio_download_tasks SET state = 'CANCELLED', lastError = :reason, updatedAtUtcMillis = :nowUtcMillis WHERE pronunciationId = :pronunciationId AND state IN ('PENDING', 'DOWNLOADING')")
    suspend fun cancelTaskForPronunciation(pronunciationId: String, reason: String?, nowUtcMillis: Long)

    /** R2-03：批量取消（调用方必须按 ≤500 分块，避免 IN 参数超上限）。 */
    @Query("UPDATE audio_download_tasks SET state = 'CANCELLED', lastError = :reason, updatedAtUtcMillis = :nowUtcMillis WHERE pronunciationId IN (:pronunciationIds) AND state IN ('PENDING', 'DOWNLOADING')")
    suspend fun cancelTasksForPronunciations(pronunciationIds: List<String>, reason: String?, nowUtcMillis: Long)

    @Query("SELECT * FROM audio_download_tasks ORDER BY createdAtUtcMillis")
    suspend fun allTasks(): List<AudioDownloadTaskEntity>

    @Query("SELECT * FROM audio_download_tasks WHERE state = 'FAILED' ORDER BY createdAtUtcMillis")
    suspend fun failedTasks(): List<AudioDownloadTaskEntity>

    @Query("SELECT * FROM audio_download_tasks WHERE pronunciationId = :pronunciationId LIMIT 1")
    suspend fun taskFor(pronunciationId: String): AudioDownloadTaskEntity?

    @Update
    suspend fun updateTask(task: AudioDownloadTaskEntity)

    @Query("DELETE FROM audio_download_tasks WHERE state = 'DONE'")
    suspend fun deleteDoneTasks()

    @Query("DELETE FROM audio_download_tasks")
    suspend fun clearTasks()

    // ── 缓存统计与清理 ──

    @Query("SELECT COUNT(*) FROM media_assets WHERE cacheOrigin = 'downloaded'")
    suspend fun downloadedCount(): Int

    @Query("SELECT COALESCE(SUM(bytes), 0) FROM media_assets WHERE cacheOrigin = 'downloaded'")
    suspend fun downloadedBytes(): Long

    @Query("SELECT * FROM media_assets WHERE cacheOrigin = 'downloaded'")
    suspend fun downloadedAssets(): List<MediaAssetEntity>
}

/** 一条读音的音频事实（单条查询用）。 */
data class AudioFactsRow(
    val pronunciationId: String,
    val ipaUs: String,
    val dialect: String,
    val spokenForm: String?,
    val verificationStatus: String,
    val readingConfirmed: Boolean,
    /** 媒体自身的核验状态（来源/授权核验用的是这条，不是读音的）。 */
    val mediaVerificationStatus: String?,
    val mediaId: String?,
    val relativePath: String?,
    val mime: String?,
    val bytes: Long?,
    val sha256: String?,
    val accent: String?,
    val formatVerified: Boolean?,
    val sourcePage: String?,
    val author: String?,
    val license: String?,
    val humanAudited: Boolean?,
    val matchedSpokenForm: String?,
)

/** 批量事实查询结果（一张卡片一行）。 */
data class CardAudioFactsRow(
    val cardId: String,
    val direction: String,
    val pronunciationId: String?,
    val lexemeId: String?,
    val ipaUs: String?,
    val dialect: String?,
    val spokenForm: String?,
    val verificationStatus: String?,
    val readingConfirmed: Boolean?,
    /** 媒体自身的核验状态（来源/授权核验用的是这条）。 */
    val mediaVerificationStatus: String?,
    val mediaId: String?,
    val relativePath: String?,
    val accent: String?,
    val formatVerified: Boolean?,
    val humanAudited: Boolean?,
    val author: String?,
    val license: String?,
    val licenseUrl: String?,
    val sourcePage: String?,
    val matchedSpokenForm: String?,
)

data class LexemeIpaCountRow(
    val lexemeId: String,
    val ipaCount: Int,
)

data class IpaLexemeCountRow(
    val ipaUs: String,
    val lexemeCount: Int,
)

data class DeckPronunciationRow(
    val pronunciationId: String,
    val word: String,
    val spokenForm: String?,
    val ipaUs: String?,
    val lexemeId: String,
)
