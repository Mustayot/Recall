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

data class ScheduledHomeCard(
    val lexemeId: String,
    val lastReviewUtcMillis: Long?,
    @Embedded val prompt: PromptAuditRow,
    val state: Int,
    val dueUtcMillis: Long,
)

data class NewHomeCard(
    val cursor: Long,
    val lexemeId: String,
    @Embedded val prompt: PromptAuditRow,
)

data class DeckStatsRow(
    val deckId: String,
    val deckName: String,
    val senseCount: Int,
    val dueCount: Int,
)

data class DeckSenseProgress(val deckId: String, val name: String, val total: Int, val introduced: Int)

data class DeckCardProgress(val deckId: String, val direction: String, val total: Int, val introduced: Int)

data class PracticeCardRow(
    val lexemeId: String,
    val pausedAtUtcMillis: Long?,
    @Embedded val prompt: PromptAuditRow,
)

data class FormalCardRow(
    val deckId: String?,
    val lexemeId: String,
    val pausedAtUtcMillis: Long?,
    @Embedded val prompt: PromptAuditRow,
    val state: Int?,
    val step: Int?,
    val dueUtcMillis: Long?,
    val stability: Double?,
    val difficulty: Double?,
    val lastReviewUtcMillis: Long?,
    val senseEverRated: Boolean,
    val introducedToday: Boolean,
    val introducedAnyDay: Boolean,
)

private const val PROMPT_COLUMNS = """
    c.id AS cardId, s.id AS senseId, l.displayText AS word, c.direction,
    s.meaningZh, s.promptEnToZh, s.promptZhToEn,
    (SELECT COUNT(*) FROM senses sibling
     WHERE sibling.lexemeId = l.id AND sibling.deletedAtUtcMillis IS NULL) AS lexemeSenseCount
"""

private const val IN_SCOPE = """(:allDecks OR EXISTS (
    SELECT 1 FROM deck_memberships dm WHERE dm.senseId = s.id AND dm.deckId IN (:deckIds)
))"""

private const val INTRODUCED = """(
    EXISTS (SELECT 1 FROM daily_ledger dl WHERE dl.senseId = s.id)
    OR EXISTS (SELECT 1 FROM review_events re WHERE re.senseId = s.id AND re.undone = 0)
)"""

// Scan the history once, filtering out non-lapses before grouping. The cardId
// index alone would fetch every wide event row in random card order.
private const val WEAK_CARDS = """
    SELECT cardId FROM review_events NOT INDEXED
    WHERE rating = 1 AND stateBefore = 2 AND undone = 0
    GROUP BY cardId HAVING COUNT(*) >= :threshold
"""

@Dao
interface StudyDao {
    // Library size includes paused cards. A sense with no visible directions does not count.
    @Query(
        """
        SELECT COUNT(*) FROM senses s JOIN lexemes l ON l.id = s.lexemeId
        WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL AND $IN_SCOPE
          AND EXISTS (SELECT 1 FROM cards c WHERE c.senseId = s.id AND (:includeAudio OR c.direction != 'audio_to_meaning'))
        """,
    )
    suspend fun homeSenseCount(allDecks: Boolean, deckIds: List<String>, includeAudio: Boolean): Int

    // An empty selection can still have reviews or introduced siblings from other decks.
    @Query(
        """
        SELECT EXISTS (
            SELECT 1 FROM cards c JOIN senses s ON s.id = c.senseId JOIN lexemes l ON l.id = s.lexemeId
            LEFT JOIN memory_states m ON m.cardId = c.id
            WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
              AND (:includeAudio OR c.direction != 'audio_to_meaning')
              AND (m.lastReviewUtcMillis IS NOT NULL OR $INTRODUCED)
        )
        """,
    )
    suspend fun hasLearnedCards(includeAudio: Boolean): Boolean

    // CROSS JOIN keeps SQLite from starting with every unpaused card in a large
    // library when only a small fraction have ever been scheduled.
    @Query(
        """
        SELECT $PROMPT_COLUMNS, l.id AS lexemeId, m.state, m.dueUtcMillis, m.lastReviewUtcMillis
        FROM memory_states m CROSS JOIN cards c ON c.id = m.cardId
        CROSS JOIN senses s ON s.id = c.senseId CROSS JOIN lexemes l ON l.id = s.lexemeId
        WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL AND c.pausedAtUtcMillis IS NULL
          AND (:includeAudio OR c.direction != 'audio_to_meaning')
          AND (m.lastReviewUtcMillis IS NOT NULL OR $IN_SCOPE OR $INTRODUCED)
        """,
    )
    suspend fun scheduledHomeCards(allDecks: Boolean, deckIds: List<String>, includeAudio: Boolean): List<ScheduledHomeCard>

    // Page through candidates, since several directions can share a sense and prompt
    // checks may reject a whole page. The cursor is local to one read transaction.
    @Query(
        """
        SELECT c.rowid AS cursor, $PROMPT_COLUMNS, l.id AS lexemeId
        FROM cards c JOIN senses s ON s.id = c.senseId JOIN lexemes l ON l.id = s.lexemeId
        WHERE c.rowid >= :firstRow AND c.pausedAtUtcMillis IS NULL
          AND s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
          AND (:includeAudio OR c.direction != 'audio_to_meaning')
          AND $IN_SCOPE AND NOT $INTRODUCED
          AND NOT EXISTS (SELECT 1 FROM memory_states m WHERE m.cardId = c.id)
        ORDER BY c.rowid LIMIT :limit
        """,
    )
    suspend fun newHomeCards(
        allDecks: Boolean, deckIds: List<String>, includeAudio: Boolean, firstRow: Long, limit: Int,
    ): List<NewHomeCard>

    // The planner only needs to know whether a rating or ledger row exists. Stop at
    // the first match and keep learned cards in scope even outside the selected decks.
    @Query(
        """
        SELECT $PROMPT_COLUMNS, l.id AS lexemeId, c.pausedAtUtcMillis,
               CASE WHEN :allDecks THEN (
                   SELECT MIN(dm.deckId) FROM deck_memberships dm JOIN decks d ON d.id = dm.deckId
                   WHERE dm.senseId = s.id AND d.deletedAtUtcMillis IS NULL
               ) ELSE (
                   SELECT MIN(dm.deckId) FROM deck_memberships dm
                   WHERE dm.senseId = s.id AND dm.deckId IN (:deckIds)
               ) END AS deckId,
               m.state, m.step, m.dueUtcMillis, m.stability, m.difficulty, m.lastReviewUtcMillis,
               EXISTS (SELECT 1 FROM review_events re WHERE re.senseId = s.id AND re.undone = 0) AS senseEverRated,
               EXISTS (SELECT 1 FROM daily_ledger dl WHERE dl.senseId = s.id AND dl.learningDay = :learningDay) AS introducedToday,
               EXISTS (SELECT 1 FROM daily_ledger dl WHERE dl.senseId = s.id) AS introducedAnyDay
          FROM cards c
          JOIN senses s ON s.id = c.senseId
          JOIN lexemes l ON l.id = s.lexemeId
          LEFT JOIN memory_states m ON m.cardId = c.id
         WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
           AND (:includeAudio OR c.direction != 'audio_to_meaning')
           AND (:allDecks OR deckId IS NOT NULL OR m.lastReviewUtcMillis IS NOT NULL
                OR introducedAnyDay OR senseEverRated)
        """,
    )
    suspend fun formalCards(
        learningDay: String,
        allDecks: Boolean,
        deckIds: List<String>,
        includeAudio: Boolean,
    ): List<FormalCardRow>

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
        SELECT $PROMPT_COLUMNS
          FROM cards c
          JOIN senses s ON s.id = c.senseId
          JOIN lexemes l ON l.id = s.lexemeId
         WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
           AND c.direction != 'audio_to_meaning'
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
        SELECT DISTINCT c.senseId
        FROM ($WEAK_CARDS) weak CROSS JOIN cards c ON c.id = weak.cardId
        """,
    )
    suspend fun weakSenseIds(threshold: Int): List<String>

    @Query(
        """
        SELECT COUNT(*) FROM ($WEAK_CARDS) weak
        CROSS JOIN cards c ON c.id = weak.cardId
        CROSS JOIN senses s ON s.id = c.senseId
        CROSS JOIN lexemes l ON l.id = s.lexemeId
        WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
          AND (:allDecks OR EXISTS (
              SELECT 1 FROM deck_memberships dm WHERE dm.senseId = s.id AND dm.deckId IN (:deckIds)
          ))
        """,
    )
    suspend fun weakCardCount(threshold: Int, allDecks: Boolean = true, deckIds: List<String> = emptyList()): Int

    // All-deck practice historically omits paused cards here. An explicit selection
    // includes them for the per-reason counts, including cards shared across decks.
    @Query(
        """
        SELECT $PROMPT_COLUMNS, l.id AS lexemeId, c.pausedAtUtcMillis
          FROM cards c JOIN senses s ON s.id = c.senseId JOIN lexemes l ON l.id = s.lexemeId
         WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL
           AND ((:allDecks AND c.pausedAtUtcMillis IS NULL) OR EXISTS (
               SELECT 1 FROM deck_memberships dm WHERE dm.senseId = s.id AND dm.deckId IN (:deckIds)
           ))
        """,
    )
    suspend fun practiceCards(allDecks: Boolean, deckIds: List<String>): List<PracticeCardRow>

    @Query("SELECT COUNT(DISTINCT senseId) FROM review_events WHERE undone = 0")
    suspend fun introducedSenseCount(): Int

    // Visible sense totals exclude soft deletions. Introduction and card totals have
    // always used all retained memberships, including histories still in the trash.
    @Query(
        """
        SELECT d.id AS deckId, d.name,
               COUNT(CASE WHEN s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL THEN l.id END) AS total,
               COUNT(CASE WHEN EXISTS (
                   SELECT 1 FROM review_events re WHERE re.senseId = dm.senseId AND re.undone = 0
               ) THEN 1 END) AS introduced
          FROM decks d LEFT JOIN deck_memberships dm ON dm.deckId = d.id
          LEFT JOIN senses s ON s.id = dm.senseId
          LEFT JOIN lexemes l ON l.id = s.lexemeId
         WHERE d.deletedAtUtcMillis IS NULL
         GROUP BY d.id
         ORDER BY d.name, d.rowid
        """,
    )
    suspend fun deckSenseProgress(): List<DeckSenseProgress>

    @Query(
        """
        SELECT dm.deckId, c.direction, COUNT(*) AS total, COUNT(m.cardId) AS introduced
          FROM decks d JOIN deck_memberships dm ON dm.deckId = d.id
          JOIN cards c ON c.senseId = dm.senseId
          LEFT JOIN memory_states m ON m.cardId = c.id
         WHERE d.deletedAtUtcMillis IS NULL
         GROUP BY dm.deckId, c.direction
        """,
    )
    suspend fun deckCardProgress(): List<DeckCardProgress>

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
