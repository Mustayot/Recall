package com.mustayot.recall.data.db

import androidx.room3.Dao
import androidx.room3.Embedded
import androidx.room3.Query

/**
 * Read model for queue planning: one row per card joined with its sense, lexeme and memory state.
 * A `NULL` memory state means the card has never been rated formally.
 *
 * R1 整改 R06 追加了三列：两个方向的提示原文与该词形下未删除的词义数量，这样「提示是否泄露答案 /
 * 多义词有没有消歧语境」可以在**同一次查询**里判定，不需要为每张卡再查一次词义（禁止 N+1）。
 */
data class QueueRow(
    val deckId: String? = null,
    val cardId: String,
    val senseId: String,
    val lexemeId: String,
    /** 词形（R06 中译英提示的「目标英文是否被写进提示」判定需要它）。 */
    val word: String,
    /** 中文释义（R06 英译中提示的「中文答案是否泄露」判定需要它）。 */
    val meaningZh: String,
    val direction: String,
    val pronunciationId: String?,
    val pausedAtUtcMillis: Long?,
    val senseDeletedAtUtcMillis: Long?,
    val lexemeDeletedAtUtcMillis: Long?,
    val state: Int?,
    val step: Int?,
    val dueUtcMillis: Long?,
    val stability: Double?,
    val difficulty: Double?,
    val lastReviewUtcMillis: Long?,
    val senseEverRated: Int,
    val introducedToday: Int,
    val introducedAnyDay: Int,
    val audioAssetCount: Int,
    /** 该词义的英译中提示原文（R06 泄露判定用）。 */
    val promptEnToZh: String? = null,
    /** 该词义的中译英提示原文（R06 泄露判定用）。 */
    val promptZhToEn: String? = null,
    /** 该词形下**未删除**的词义数量；>1 表示多义，必须给能消歧的语境。 */
    val lexemeSenseCount: Int = 1,
)

/** One presentation = one card plus the content the study screen needs. */
data class CardContentRow(
    val cardId: String,
    val senseId: String,
    val lexemeId: String,
    val direction: String,
    val word: String,
    val kind: String,
    val pos: String,
    val meaningZh: String,
    val definitionEn: String?,
    val exampleEn: String?,
    val exampleZh: String?,
    val collocationsJson: String,
    val synonymNotesJson: String,
    val antonymsJson: String,
    val commonErrorsJson: String,
    val register: String?,
    val sourcesJson: String?,
    val promptEnToZh: String?,
    val promptZhToEn: String?,
    val ipaUs: String?,
    val pronunciationId: String?,
    val pronunciationStatus: String?,
    val audioRelativePath: String?,
    val audioSha256: String?,
    val audioVarianceStatus: String?,
    val ambiguousPronunciation: Int = 0,
    /** 该词形下未删除的词义数量（R06 队列准入与「待修正」清单共用）。 */
    val lexemeSenseCount: Int = 1,
)

/**
 * R06「待修正提示」审计行：一次性把全部可见卡片的提示原文与多义计数取出来，
 * 由 `StudyRepository.pendingPromptFixes()` 用 `PromptPolicy` 判定，不做逐卡查询。
 */
data class PromptAuditRow(
    val cardId: String,
    val senseId: String,
    val word: String,
    val direction: String,
    val meaningZh: String,
    val promptEnToZh: String?,
    val promptZhToEn: String?,
    val lexemeSenseCount: Int,
)

data class HomeCardRow(
    val inScope: Boolean,
    val lexemeId: String,
    val lastReviewUtcMillis: Long?,
    val introduced: Boolean,
    @Embedded val prompt: PromptAuditRow,
    val state: Int?,
    val dueUtcMillis: Long?,
    val pausedAtUtcMillis: Long?,
)

data class DeckStatsRow(
    val deckId: String,
    val deckName: String,
    val senseCount: Int,
    val dueCount: Int,
)

data class WordCountRow(
    val word: String,
    val senseId: String,
    val meaningZh: String,
    val lapseCount: Int,
)

@Dao
interface StudyDao {

    @Query(
        """
        SELECT c.id AS cardId, s.id AS senseId, l.displayText AS word, c.direction,
               s.meaningZh, s.promptEnToZh, s.promptZhToEn, m.state, m.dueUtcMillis,
               l.id AS lexemeId, m.lastReviewUtcMillis,
               c.pausedAtUtcMillis,
               (:allDecks OR EXISTS (
                   SELECT 1 FROM deck_memberships dm WHERE dm.senseId = s.id AND dm.deckId IN (:deckIds)
               )) AS inScope,
               (EXISTS (SELECT 1 FROM daily_ledger dl WHERE dl.senseId = s.id)
                 OR EXISTS (SELECT 1 FROM review_events re WHERE re.senseId = s.id AND re.undone = 0)) AS introduced,
               (SELECT COUNT(*) FROM senses sibling
                WHERE sibling.lexemeId = l.id AND sibling.deletedAtUtcMillis IS NULL) AS lexemeSenseCount
          FROM cards c
          JOIN senses s ON s.id = c.senseId
          JOIN lexemes l ON l.id = s.lexemeId
          LEFT JOIN memory_states m ON m.cardId = c.id
         WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
           AND (:includeAudio OR c.direction != 'audio_to_meaning')
           AND (inScope OR introduced OR m.lastReviewUtcMillis IS NOT NULL)
        """,
    )
    suspend fun homeCardRows(allDecks: Boolean, deckIds: List<String>, includeAudio: Boolean): List<HomeCardRow>

    @Query(
        """
        SELECT (SELECT MIN(dm.deckId) FROM deck_memberships dm JOIN decks d ON d.id = dm.deckId
                 WHERE dm.senseId = s.id AND d.deletedAtUtcMillis IS NULL) AS deckId,
               c.id AS cardId, s.id AS senseId, l.id AS lexemeId, l.displayText AS word,
               s.meaningZh AS meaningZh, c.direction AS direction,
               c.pronunciationId AS pronunciationId, c.pausedAtUtcMillis AS pausedAtUtcMillis,
               s.deletedAtUtcMillis AS senseDeletedAtUtcMillis,
               l.deletedAtUtcMillis AS lexemeDeletedAtUtcMillis,
               m.state AS state, m.step AS step, m.dueUtcMillis AS dueUtcMillis,
               m.stability AS stability, m.difficulty AS difficulty,
               m.lastReviewUtcMillis AS lastReviewUtcMillis,
               COALESCE(re.c, 0) AS senseEverRated,
               COALESCE(dl.c, 0) AS introducedToday,
               COALESCE(dla.c, 0) AS introducedAnyDay,
               COALESCE(au.c, 0) AS audioAssetCount,
               s.promptEnToZh AS promptEnToZh, s.promptZhToEn AS promptZhToEn,
               COALESCE(sc.c, 1) AS lexemeSenseCount
          FROM cards c
          JOIN senses s ON s.id = c.senseId
          JOIN lexemes l ON l.id = s.lexemeId
          LEFT JOIN memory_states m ON m.cardId = c.id
          LEFT JOIN (SELECT senseId, COUNT(*) AS c FROM review_events WHERE undone = 0 GROUP BY senseId) re
                 ON re.senseId = s.id
          LEFT JOIN (SELECT senseId, COUNT(*) AS c FROM daily_ledger WHERE learningDay = :learningDay GROUP BY senseId) dl
                 ON dl.senseId = s.id
          LEFT JOIN (SELECT senseId, COUNT(*) AS c FROM daily_ledger GROUP BY senseId) dla
                 ON dla.senseId = s.id
          LEFT JOIN (SELECT sp.senseId AS senseId, COUNT(*) AS c FROM pronunciation_media pm
                       JOIN sense_pronunciations sp ON sp.pronunciationId = pm.pronunciationId
                      GROUP BY sp.senseId) au ON au.senseId = s.id
          LEFT JOIN (SELECT lexemeId AS lexemeId, COUNT(*) AS c FROM senses
                      WHERE deletedAtUtcMillis IS NULL GROUP BY lexemeId) sc ON sc.lexemeId = l.id
         WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
        """
    )
    suspend fun queueRowsAllDecks(learningDay: String): List<QueueRow>

    @Query(
        """
        SELECT MIN(dm.deckId) AS deckId, c.id AS cardId, s.id AS senseId, l.id AS lexemeId, l.displayText AS word,
               s.meaningZh AS meaningZh, c.direction AS direction,
               c.pronunciationId AS pronunciationId, c.pausedAtUtcMillis AS pausedAtUtcMillis,
               s.deletedAtUtcMillis AS senseDeletedAtUtcMillis,
               l.deletedAtUtcMillis AS lexemeDeletedAtUtcMillis,
               m.state AS state, m.step AS step, m.dueUtcMillis AS dueUtcMillis,
               m.stability AS stability, m.difficulty AS difficulty,
               m.lastReviewUtcMillis AS lastReviewUtcMillis,
               COALESCE(re.c, 0) AS senseEverRated,
               COALESCE(dl.c, 0) AS introducedToday,
               COALESCE(dla.c, 0) AS introducedAnyDay,
               COALESCE(au.c, 0) AS audioAssetCount,
               s.promptEnToZh AS promptEnToZh, s.promptZhToEn AS promptZhToEn,
               COALESCE(sc.c, 1) AS lexemeSenseCount
          FROM cards c
          JOIN senses s ON s.id = c.senseId
          JOIN lexemes l ON l.id = s.lexemeId
          LEFT JOIN deck_memberships dm ON dm.senseId = s.id AND dm.deckId IN (:deckIds)
          LEFT JOIN memory_states m ON m.cardId = c.id
          LEFT JOIN (SELECT senseId, COUNT(*) AS c FROM review_events WHERE undone = 0 GROUP BY senseId) re
                 ON re.senseId = s.id
          LEFT JOIN (SELECT senseId, COUNT(*) AS c FROM daily_ledger WHERE learningDay = :learningDay GROUP BY senseId) dl
                 ON dl.senseId = s.id
          LEFT JOIN (SELECT senseId, COUNT(*) AS c FROM daily_ledger GROUP BY senseId) dla
                 ON dla.senseId = s.id
          LEFT JOIN (SELECT sp.senseId AS senseId, COUNT(*) AS c FROM pronunciation_media pm
                       JOIN sense_pronunciations sp ON sp.pronunciationId = pm.pronunciationId
                      GROUP BY sp.senseId) au ON au.senseId = s.id
          LEFT JOIN (SELECT lexemeId AS lexemeId, COUNT(*) AS c FROM senses
                      WHERE deletedAtUtcMillis IS NULL GROUP BY lexemeId) sc ON sc.lexemeId = l.id
         WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
           AND (dm.deckId IS NOT NULL OR
                (:includeLearned AND (m.lastReviewUtcMillis IS NOT NULL OR re.c IS NOT NULL OR dla.c IS NOT NULL)))
         GROUP BY c.id
        """
    )
    suspend fun queueRowsForDecks(learningDay: String, deckIds: List<String>, includeLearned: Boolean): List<QueueRow>

    @Query(
        """
        SELECT c.id AS cardId, s.id AS senseId, l.id AS lexemeId, c.direction AS direction,
               l.displayText AS word, l.kind AS kind, s.pos AS pos, s.meaningZh AS meaningZh,
               s.definitionEn AS definitionEn, s.exampleEn AS exampleEn, s.exampleZh AS exampleZh,
               s.collocationsJson AS collocationsJson, s.synonymNotesJson AS synonymNotesJson,
               s.antonymsJson AS antonymsJson, s.commonErrorsJson AS commonErrorsJson,
               s.register AS register, s.sourcesJson AS sourcesJson,
               s.promptEnToZh AS promptEnToZh, s.promptZhToEn AS promptZhToEn,
               p.ipaUs AS ipaUs, p.id AS pronunciationId, p.verificationStatus AS pronunciationStatus,
               ma.relativePath AS audioRelativePath, ma.sha256 AS audioSha256,
               ma.verificationStatus AS audioVarianceStatus,
               (SELECT COUNT(*) FROM pronunciations p2 WHERE p2.lexemeId = l.id) > 1 AS ambiguousPronunciation,
               (SELECT COUNT(*) FROM senses s3
                 WHERE s3.lexemeId = l.id AND s3.deletedAtUtcMillis IS NULL) AS lexemeSenseCount
          FROM cards c
          JOIN senses s ON s.id = c.senseId
          JOIN lexemes l ON l.id = s.lexemeId
          LEFT JOIN sense_pronunciations sp ON sp.senseId = s.id AND sp.isDefault = 1
          LEFT JOIN pronunciations p ON p.id = sp.pronunciationId
          LEFT JOIN pronunciation_media pm ON pm.pronunciationId = p.id
          LEFT JOIN media_assets ma ON ma.id = pm.mediaAssetId
         WHERE c.id = :cardId
         LIMIT 1
        """
    )
    suspend fun content(cardId: String): CardContentRow?

    /**
     * R04：一次查询取出「给定卡片里属于听音方向」的 id，供调用方**一次性**批量拉发音事实。
     * 空列表安全（Room 会生成恒假条件），不会退化成逐卡查询。
     */
    @Query("SELECT id FROM cards WHERE direction = 'audio_to_meaning' AND id IN (:cardIds)")
    suspend fun audioCardIdsAmong(cardIds: List<String>): List<String>

    /**
     * R06：全库提示审计行，供「待修正」清单使用。
     *
     * **包含已暂停的卡**：导入侧的 `MARK_NEEDS_FIX` 会把需要修提示的词义整卡暂停，
     * 用户的「待修正清单」正是要把这些卡列出来。暂停本身不会让它们进队列，判定与准入互不干扰。
     */
    @Query(
        """
        SELECT c.id AS cardId, s.id AS senseId, l.displayText AS word, c.direction AS direction,
               s.meaningZh AS meaningZh, s.promptEnToZh AS promptEnToZh, s.promptZhToEn AS promptZhToEn,
               (SELECT COUNT(*) FROM senses s2
                 WHERE s2.lexemeId = l.id AND s2.deletedAtUtcMillis IS NULL) AS lexemeSenseCount
          FROM cards c
          JOIN senses s ON s.id = c.senseId
          JOIN lexemes l ON l.id = s.lexemeId
         WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
         ORDER BY l.displayText, c.direction
        """
    )
    suspend fun promptAuditRows(): List<PromptAuditRow>

    @Query(
        """
        SELECT d.id AS deckId, d.name AS deckName,
               (SELECT COUNT(DISTINCT dm.senseId) FROM deck_memberships dm
                 JOIN senses s ON s.id = dm.senseId JOIN lexemes l ON l.id = s.lexemeId
                WHERE dm.deckId = d.id AND s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL) AS senseCount,
               (SELECT COUNT(DISTINCT c.id) FROM deck_memberships dm2
                 JOIN cards c ON c.senseId = dm2.senseId
                 JOIN memory_states m ON m.cardId = c.id
                 LEFT JOIN senses s2 ON s2.id = c.senseId
                WHERE dm2.deckId = d.id AND m.dueUtcMillis <= :now
                  AND (s2.deletedAtUtcMillis IS NULL)) AS dueCount
          FROM decks d
         WHERE d.deletedAtUtcMillis IS NULL
         ORDER BY d.name
        """
    )
    fun observeDeckStats(now: Long): kotlinx.coroutines.flow.Flow<List<DeckStatsRow>>

    @Query(
        """
        SELECT word, senseId, meaningZh, lapseCount FROM (
            SELECT l.displayText AS word, s.id AS senseId, s.meaningZh AS meaningZh,
                   (SELECT COUNT(*) FROM review_events re WHERE re.cardId = c.id AND re.rating = 1
                      AND re.stateBefore = 2 AND re.undone = 0) AS lapseCount
              FROM cards c JOIN senses s ON s.id = c.senseId JOIN lexemes l ON l.id = s.lexemeId
             WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
             GROUP BY c.id
        )
        WHERE lapseCount >= :threshold
        ORDER BY lapseCount DESC, word
        """
    )
    suspend fun weakCards(threshold: Int): List<WordCountRow>

    @Query(
        """
        SELECT COUNT(*) FROM (
            SELECT cardId FROM review_events
            WHERE rating = 1 AND stateBefore = 2 AND undone = 0
            GROUP BY cardId HAVING COUNT(*) >= :threshold
        ) weak
        JOIN cards c ON c.id = weak.cardId
        JOIN senses s ON s.id = c.senseId
        JOIN lexemes l ON l.id = s.lexemeId
        WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
          AND (:allDecks OR EXISTS (
              SELECT 1 FROM deck_memberships dm WHERE dm.senseId = s.id AND dm.deckId IN (:deckIds)
          ))
        """,
    )
    suspend fun weakCardCount(threshold: Int, allDecks: Boolean = true, deckIds: List<String> = emptyList()): Int

    @Query(
        """
        SELECT NULL AS deckId, c.id AS cardId, s.id AS senseId, l.id AS lexemeId, l.displayText AS word,
               s.meaningZh AS meaningZh, c.direction AS direction,
               c.pronunciationId AS pronunciationId, c.pausedAtUtcMillis AS pausedAtUtcMillis,
               s.deletedAtUtcMillis AS senseDeletedAtUtcMillis,
               l.deletedAtUtcMillis AS lexemeDeletedAtUtcMillis,
               m.state AS state, m.step AS step, m.dueUtcMillis AS dueUtcMillis,
               m.stability AS stability, m.difficulty AS difficulty,
               m.lastReviewUtcMillis AS lastReviewUtcMillis,
               COALESCE(re.c, 0) AS senseEverRated,
               0 AS introducedToday, 1 AS introducedAnyDay,
               COALESCE(au.c, 0) AS audioAssetCount,
               s.promptEnToZh AS promptEnToZh, s.promptZhToEn AS promptZhToEn,
               COALESCE(sc.c, 1) AS lexemeSenseCount
          FROM cards c JOIN senses s ON s.id = c.senseId JOIN lexemes l ON l.id = s.lexemeId
          LEFT JOIN memory_states m ON m.cardId = c.id
          LEFT JOIN (SELECT senseId, COUNT(*) AS c FROM review_events WHERE undone = 0 GROUP BY senseId) re
                 ON re.senseId = s.id
          LEFT JOIN (SELECT sp.senseId AS senseId, COUNT(*) AS c FROM pronunciation_media pm
                       JOIN sense_pronunciations sp ON sp.pronunciationId = pm.pronunciationId
                      GROUP BY sp.senseId) au ON au.senseId = s.id
          LEFT JOIN (SELECT lexemeId AS lexemeId, COUNT(*) AS c FROM senses
                      WHERE deletedAtUtcMillis IS NULL GROUP BY lexemeId) sc ON sc.lexemeId = l.id
         WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL AND c.pausedAtUtcMillis IS NULL
         ORDER BY l.displayText
        """
    )
    suspend fun practiceRows(): List<QueueRow>

    @Query("SELECT COUNT(DISTINCT senseId) FROM review_events WHERE undone = 0")
    suspend fun introducedSenseCount(): Int

    @Query(
        "SELECT COUNT(DISTINCT re.senseId) FROM review_events re JOIN deck_memberships dm ON dm.senseId = re.senseId " +
            "WHERE dm.deckId = :deckId AND re.undone = 0",
    )
    suspend fun introducedSenseCountForDeck(deckId: String): Int

    @Query(
        "SELECT COUNT(DISTINCT m.cardId) FROM memory_states m JOIN cards c ON c.id = m.cardId " +
            "JOIN deck_memberships dm ON dm.senseId = c.senseId WHERE dm.deckId = :deckId",
    )
    suspend fun introducedCardCountForDeck(deckId: String): Int

    @Query(
        "SELECT COUNT(*) FROM cards c JOIN deck_memberships dm ON dm.senseId = c.senseId WHERE dm.deckId = :deckId",
    )
    suspend fun cardCountForDeck(deckId: String): Int

    @Query(
        "SELECT COUNT(DISTINCT m.cardId) FROM memory_states m JOIN cards c ON c.id = m.cardId " +
            "JOIN deck_memberships dm ON dm.senseId = c.senseId " +
            "WHERE dm.deckId = :deckId AND c.direction = :direction",
    )
    suspend fun introducedCardCountForDeckAndDirection(deckId: String, direction: String): Int

    @Query(
        "SELECT COUNT(*) FROM cards c JOIN deck_memberships dm ON dm.senseId = c.senseId " +
            "WHERE dm.deckId = :deckId AND c.direction = :direction",
    )
    suspend fun cardCountForDeckAndDirection(deckId: String, direction: String): Int

    @Query(
        """
        SELECT NULL AS deckId, c.id AS cardId, s.id AS senseId, l.id AS lexemeId, l.displayText AS word,
               s.meaningZh AS meaningZh, c.direction AS direction,
               c.pronunciationId AS pronunciationId, c.pausedAtUtcMillis AS pausedAtUtcMillis,
               s.deletedAtUtcMillis AS senseDeletedAtUtcMillis,
               l.deletedAtUtcMillis AS lexemeDeletedAtUtcMillis,
               m.state AS state, m.step AS step, m.dueUtcMillis AS dueUtcMillis,
               m.stability AS stability, m.difficulty AS difficulty,
               m.lastReviewUtcMillis AS lastReviewUtcMillis,
               (SELECT COUNT(*) FROM review_events re WHERE re.senseId = s.id AND re.undone = 0) AS senseEverRated,
               0 AS introducedToday,
               (SELECT COUNT(*) FROM daily_ledger dl2 WHERE dl2.senseId = s.id) AS introducedAnyDay,
               (SELECT COUNT(*) FROM pronunciation_media pm
                  JOIN sense_pronunciations sp ON sp.pronunciationId = pm.pronunciationId
                 WHERE sp.senseId = s.id) AS audioAssetCount,
               s.promptEnToZh AS promptEnToZh, s.promptZhToEn AS promptZhToEn,
               (SELECT COUNT(*) FROM senses s4
                 WHERE s4.lexemeId = l.id AND s4.deletedAtUtcMillis IS NULL) AS lexemeSenseCount
          FROM cards c JOIN senses s ON s.id = c.senseId JOIN lexemes l ON l.id = s.lexemeId
          JOIN deck_memberships dm ON dm.senseId = s.id
          LEFT JOIN memory_states m ON m.cardId = c.id
         WHERE dm.deckId = :deckId AND s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
         GROUP BY c.id
         ORDER BY l.displayText, c.direction
        """
    )
    suspend fun cardsInDeck(deckId: String): List<QueueRow>
}
