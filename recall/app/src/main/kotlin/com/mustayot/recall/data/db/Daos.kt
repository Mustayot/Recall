package com.mustayot.recall.data.db

import androidx.room3.Dao
import androidx.room3.Embedded
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Update
import kotlinx.coroutines.flow.Flow

private const val ACTIVE_DECK_MEMBERSHIP =
    "FROM deck_memberships dm JOIN decks d ON d.id = dm.deckId " +
        "WHERE dm.senseId = s.id AND d.deletedAtUtcMillis IS NULL"

private const val SEARCHABLE_SENSE =
    "FROM senses s JOIN lexemes l ON l.id = s.lexemeId " +
        "WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL " +
        "AND (l.displayText LIKE :pattern OR s.meaningZh LIKE :pattern)"

data class CatalogSenseRow(
    val senseId: String,
    val word: String,
    val pos: String,
    val meaningZh: String,
)

data class CatalogDeckMembership(val senseId: String, val deckName: String, val deckId: String)

data class CatalogCard(val senseId: String, val id: String)

data class CatalogReading(
    val senseId: String,
    @Embedded val reading: PronunciationEntity,
    val hasMedia: Boolean,
)

data class DeckMembershipCount(@Embedded val deck: DeckEntity, val membershipTotal: Int)

data class CatalogDeckSenseRow(
    @Embedded val sense: CatalogSenseRow,
    val cardCount: Int,
    val activeCardCount: Int,
    val audioEnabled: Boolean,
)

@Dao
interface LexemeDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(lexeme: LexemeEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(rows: List<LexemeEntity>)

    @Update
    suspend fun update(lexeme: LexemeEntity)

    @Query("SELECT * FROM lexemes WHERE id = :id")
    suspend fun byId(id: String): LexemeEntity?

    @Query("SELECT * FROM lexemes WHERE normalizedKey = :key AND deletedAtUtcMillis IS NULL")
    suspend fun byNormalizedKey(key: String): List<LexemeEntity>

    @Query("SELECT * FROM lexemes WHERE normalizedKey IN (:keys) AND deletedAtUtcMillis IS NULL ORDER BY rowid")
    suspend fun byNormalizedKeys(keys: List<String>): List<LexemeEntity>

    @Query("SELECT * FROM lexemes WHERE deletedAtUtcMillis IS NULL ORDER BY displayText")
    fun observeAll(): Flow<List<LexemeEntity>>

    @Query("SELECT * FROM lexemes WHERE deletedAtUtcMillis IS NULL ORDER BY displayText LIMIT :limit")
    suspend fun allActiveList(limit: Int = -1): List<LexemeEntity>

    @Query(
        "SELECT * FROM lexemes WHERE deletedAtUtcMillis IS NULL AND " +
            "(displayText LIKE :pattern OR normalizedKey LIKE :pattern) ORDER BY displayText LIMIT :limit",
    )
    suspend fun search(pattern: String, limit: Int = 100): List<LexemeEntity>

    @Query("SELECT COUNT(*) FROM lexemes WHERE deletedAtUtcMillis IS NULL")
    suspend fun countActive(): Int

    @Query("SELECT COUNT(*) FROM lexemes")
    suspend fun countAll(): Int
}

@Dao
interface SenseDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(sense: SenseEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(rows: List<SenseEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(sense: SenseEntity)

    @Update
    suspend fun update(sense: SenseEntity)

    @Query("SELECT * FROM senses WHERE id = :id")
    suspend fun byId(id: String): SenseEntity?

    @Query("SELECT * FROM senses WHERE lexemeId = :lexemeId AND deletedAtUtcMillis IS NULL ORDER BY pos, meaningZh")
    suspend fun activeForLexeme(lexemeId: String): List<SenseEntity>

    @Query("SELECT * FROM senses WHERE lexemeId IN (:lexemeIds) AND deletedAtUtcMillis IS NULL ORDER BY pos, meaningZh, rowid")
    suspend fun activeForLexemes(lexemeIds: List<String>): List<SenseEntity>

    @Query(
        "SELECT s.* FROM deck_memberships dm JOIN senses s ON s.id = dm.senseId " +
            "WHERE dm.deckId = :deckId AND s.deletedAtUtcMillis IS NULL ORDER BY dm.senseId",
    )
    suspend fun activeInDeck(deckId: String): List<SenseEntity>

    @Query("SELECT * FROM senses WHERE lexemeId = :lexemeId ORDER BY pos, meaningZh")
    suspend fun allForLexeme(lexemeId: String): List<SenseEntity>

    @Query("SELECT * FROM senses WHERE deletedAtUtcMillis IS NOT NULL ORDER BY deletedAtUtcMillis DESC")
    fun observeTrash(): Flow<List<SenseEntity>>

    @Query("SELECT * FROM senses WHERE deletedAtUtcMillis IS NOT NULL ORDER BY deletedAtUtcMillis DESC")
    suspend fun trash(): List<SenseEntity>

    @Query(
        """
        SELECT s.id AS senseId, COALESCE(l.displayText, '') AS word, s.pos, s.meaningZh
        FROM senses s LEFT JOIN lexemes l ON l.id = s.lexemeId
        WHERE s.deletedAtUtcMillis IS NOT NULL
        ORDER BY s.deletedAtUtcMillis DESC
        """,
    )
    suspend fun trashRows(): List<CatalogSenseRow>

    @Query("SELECT COUNT(*) FROM senses WHERE deletedAtUtcMillis IS NOT NULL")
    suspend fun countTrash(): Int

    @Query(
        "SELECT COUNT(*) FROM senses s WHERE s.deletedAtUtcMillis IS NULL " +
            "AND NOT EXISTS (" + "SELECT 1 " + ACTIVE_DECK_MEMBERSHIP + ")",
    )
    suspend fun countUncategorized(): Int

    @Query("SELECT * FROM senses WHERE deletedAtUtcMillis IS NULL")
    suspend fun allActive(): List<SenseEntity>

    @Query("SELECT COUNT(*) FROM senses WHERE deletedAtUtcMillis IS NULL")
    suspend fun countActive(): Int

    @Query("SELECT COUNT(*) FROM senses")
    suspend fun countAll(): Int

    @Query(
        "UPDATE senses SET deletedAtUtcMillis = :at, updatedAtUtcMillis = :at WHERE id = :id",
    )
    suspend fun softDelete(id: String, at: Long)

    @Query("UPDATE senses SET deletedAtUtcMillis = NULL, updatedAtUtcMillis = :at WHERE id = :id")
    suspend fun restore(id: String, at: Long)

    @Query("DELETE FROM senses WHERE id = :id")
    suspend fun hardDelete(id: String)

    @Query(
        "SELECT s.* " + SEARCHABLE_SENSE + " ORDER BY l.displayText, s.id LIMIT :limit",
    )
    suspend fun search(pattern: String, limit: Int = 100): List<SenseEntity>

    @Query(
        "SELECT s.id AS senseId, l.displayText AS word, s.pos, s.meaningZh " +
            SEARCHABLE_SENSE + " ORDER BY l.displayText, s.id LIMIT :limit",
    )
    suspend fun searchRows(pattern: String, limit: Int): List<CatalogSenseRow>

    @Query(
        "SELECT s.id AS senseId, l.displayText AS word, s.pos, s.meaningZh " +
            "FROM senses s JOIN lexemes l ON l.id = s.lexemeId WHERE s.deletedAtUtcMillis IS NULL " +
            "AND NOT EXISTS (" + "SELECT 1 " + ACTIVE_DECK_MEMBERSHIP + ") ORDER BY s.rowid LIMIT :limit",
    )
    suspend fun uncategorizedRows(limit: Int): List<CatalogSenseRow>

    @Query("SELECT COUNT(*) FROM senses s JOIN lexemes l ON l.id = s.lexemeId WHERE s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL")
    suspend fun countVisible(): Int
}

@Dao
interface PronunciationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(pronunciation: PronunciationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<PronunciationEntity>)

    @Query("SELECT * FROM pronunciations WHERE id = :id")
    suspend fun byId(id: String): PronunciationEntity?

    @Query("SELECT * FROM pronunciations WHERE lexemeId = :lexemeId")
    suspend fun forLexeme(lexemeId: String): List<PronunciationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun linkSense(link: SensePronunciationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun linkSenses(rows: List<SensePronunciationEntity>)

    @Query("SELECT p.* FROM pronunciations p JOIN sense_pronunciations sp ON sp.pronunciationId = p.id WHERE sp.senseId = :senseId")
    suspend fun forSense(senseId: String): List<PronunciationEntity>

    @Query(
        """
        SELECT sp.senseId, p.*,
               EXISTS (SELECT 1 FROM pronunciation_media pm JOIN media_assets m ON m.id = pm.mediaAssetId
                       WHERE pm.pronunciationId = p.id) AS hasMedia
        FROM sense_pronunciations sp JOIN pronunciations p ON p.id = sp.pronunciationId
        WHERE sp.senseId IN (:senseIds)
        """,
    )
    suspend fun readingsForSenses(senseIds: List<String>): List<CatalogReading>

    @Query("SELECT * FROM sense_pronunciations WHERE senseId = :senseId AND isDefault = 1 LIMIT 1")
    suspend fun defaultLink(senseId: String): SensePronunciationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMedia(asset: MediaAssetEntity)

    @Query("SELECT * FROM media_assets WHERE sha256 = :sha256")
    suspend fun mediaBySha(sha256: String): MediaAssetEntity?

    @Query("SELECT * FROM media_assets WHERE id = :id")
    suspend fun mediaById(id: String): MediaAssetEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun linkMedia(link: PronunciationMediaEntity)

    @Query(
        "SELECT m.* FROM media_assets m JOIN pronunciation_media pm ON pm.mediaAssetId = m.id " +
            "WHERE pm.pronunciationId = :pronunciationId ORDER BY pm.isDefault DESC LIMIT 1",
    )
    suspend fun mediaForPronunciation(pronunciationId: String): MediaAssetEntity?

    @Query(
        "SELECT COUNT(*) FROM pronunciation_media pm JOIN sense_pronunciations sp " +
            "ON sp.pronunciationId = pm.pronunciationId WHERE sp.senseId = :senseId",
    )
    suspend fun audioAssetCountForSense(senseId: String): Int

    @Query("SELECT COUNT(*) FROM media_assets")
    suspend fun countMedia(): Int

    @Query("SELECT * FROM media_assets")
    suspend fun allMedia(): List<MediaAssetEntity>

    @Query("DELETE FROM media_assets WHERE id = :id")
    suspend fun deleteMedia(id: String)
}

@Dao
interface DeckDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(deck: DeckEntity)

    @Query("UPDATE decks SET name = :name, updatedAtUtcMillis = :at WHERE id = :id")
    suspend fun rename(id: String, name: String, at: Long)

    @Query("SELECT * FROM decks WHERE deletedAtUtcMillis IS NULL ORDER BY name")
    fun observeActive(): Flow<List<DeckEntity>>

    @Query("SELECT * FROM decks WHERE deletedAtUtcMillis IS NULL ORDER BY name")
    suspend fun active(): List<DeckEntity>

    @Query(
        "SELECT d.*, (SELECT COUNT(*) FROM deck_memberships dm WHERE dm.deckId = d.id) AS membershipTotal " +
            "FROM decks d WHERE d.deletedAtUtcMillis IS NULL ORDER BY d.name",
    )
    suspend fun activeMembershipCounts(): List<DeckMembershipCount>

    @Query("SELECT * FROM decks WHERE id = :id")
    suspend fun byId(id: String): DeckEntity?

    @Query("UPDATE decks SET deletedAtUtcMillis = :at, updatedAtUtcMillis = :at WHERE id = :id")
    suspend fun softDelete(id: String, at: Long)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addMembership(membership: DeckMembershipEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addMemberships(rows: List<DeckMembershipEntity>)

    @Query("DELETE FROM deck_memberships WHERE deckId = :deckId AND senseId = :senseId")
    suspend fun removeMembership(deckId: String, senseId: String)

    @Query("SELECT COUNT(*) FROM deck_memberships WHERE deckId = :deckId")
    suspend fun membershipCount(deckId: String): Int

    @Query(
        "SELECT COUNT(DISTINCT dm.senseId) FROM deck_memberships dm " +
            "JOIN senses s ON s.id = dm.senseId JOIN lexemes l ON l.id = s.lexemeId " +
            "WHERE dm.deckId = :deckId AND s.deletedAtUtcMillis IS NULL AND l.deletedAtUtcMillis IS NULL",
    )
    suspend fun activeSenseCount(deckId: String): Int

    @Query("SELECT senseId FROM deck_memberships WHERE deckId = :deckId")
    suspend fun senseIds(deckId: String): List<String>

    @Query(
        "SELECT d.id FROM decks d JOIN deck_memberships dm ON dm.deckId = d.id " +
            "WHERE dm.senseId = :senseId AND d.deletedAtUtcMillis IS NULL ORDER BY d.name",
    )
    suspend fun activeDeckIdsForSense(senseId: String): List<String>

    @Query(
        "SELECT dm.senseId, d.name AS deckName, d.id AS deckId FROM deck_memberships dm JOIN decks d ON d.id = dm.deckId " +
            "WHERE dm.senseId IN (:senseIds) AND d.deletedAtUtcMillis IS NULL ORDER BY d.name, dm.rowid",
    )
    suspend fun activeDeckNamesForSenses(senseIds: List<String>): List<CatalogDeckMembership>

    @Query(
        """
        WITH page AS (
            SELECT s.id AS senseId, l.displayText AS word, s.pos, s.meaningZh
            FROM deck_memberships dm
            JOIN senses s ON s.id = dm.senseId
            JOIN lexemes l ON l.id = s.lexemeId
            WHERE dm.deckId = :deckId AND s.deletedAtUtcMillis IS NULL
            ORDER BY s.pos, s.meaningZh, s.id
            LIMIT :limit OFFSET :offset
        )
        SELECT p.*,
            COUNT(c.id) AS cardCount,
            COUNT(CASE WHEN c.pausedAtUtcMillis IS NULL THEN c.id END) AS activeCardCount,
            COALESCE((
                SELECT audio.pausedAtUtcMillis IS NULL
                FROM cards audio
                WHERE audio.senseId = p.senseId AND audio.direction = :audioDirection
                ORDER BY audio.rowid LIMIT 1
            ), 0) AS audioEnabled
        FROM page p LEFT JOIN cards c ON c.senseId = p.senseId
        GROUP BY p.senseId
        ORDER BY p.pos, p.meaningZh, p.senseId
        """,
    )
    suspend fun senseRows(deckId: String, limit: Int, offset: Int, audioDirection: String): List<CatalogDeckSenseRow>

    @Query("SELECT COUNT(*) FROM deck_memberships")
    suspend fun totalMemberships(): Int
}

@Dao
interface CardDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(card: CardEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(rows: List<CardEntity>)

    @Query("SELECT * FROM cards WHERE id = :id")
    suspend fun byId(id: String): CardEntity?

    @Query("SELECT * FROM cards WHERE senseId = :senseId")
    suspend fun forSense(senseId: String): List<CardEntity>

    @Query("SELECT senseId, id FROM cards WHERE senseId IN (:senseIds) ORDER BY rowid")
    suspend fun cardIdsForSenses(senseIds: List<String>): List<CatalogCard>

    @Query("SELECT * FROM cards WHERE senseId = :senseId AND direction = :direction AND pronunciationVariantKey = :variantKey LIMIT 1")
    suspend fun find(senseId: String, direction: String, variantKey: String): CardEntity?

    @Query("UPDATE cards SET pausedAtUtcMillis = :at WHERE id = :id")
    suspend fun pause(id: String, at: Long?)

    @Query("SELECT COUNT(*) FROM cards")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM cards WHERE pausedAtUtcMillis IS NULL")
    suspend fun countActive(): Int
}

@Dao
interface MemoryStateDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: MemoryStateEntity)

    @Query("SELECT * FROM memory_states WHERE cardId = :cardId")
    suspend fun byCard(cardId: String): MemoryStateEntity?

    @Query("SELECT MIN(dueUtcMillis) FROM memory_states WHERE cardId IN (:cardIds) AND dueUtcMillis > :now")
    suspend fun earliestDueAfter(cardIds: List<String>, now: Long): Long?

    @Query("SELECT COUNT(*) FROM memory_states")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM memory_states WHERE dueUtcMillis <= :now AND state <> 1 AND state <> 3")
    suspend fun countDueReview(now: Long): Int

    @Query("SELECT COUNT(*) FROM memory_states WHERE dueUtcMillis <= :now AND (state = 1 OR state = 3)")
    suspend fun countDueLearning(now: Long): Int

    @Query("SELECT dueUtcMillis FROM memory_states WHERE dueUtcMillis > :now AND dueUtcMillis <= :until")
    suspend fun dueBetween(now: Long, until: Long): List<Long>

    @Query("DELETE FROM memory_states WHERE cardId = :cardId")
    suspend fun delete(cardId: String)
}

@Dao
interface ReviewEventDao {
    @Query("SELECT * FROM review_events WHERE presentationId = :presentationId LIMIT 1")
    suspend fun byPresentation(presentationId: String): ReviewEventEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(event: ReviewEventEntity)

    @Query("SELECT * FROM review_events WHERE sessionId = :sessionId AND undone = 0 ORDER BY reviewedAtUtcMillis DESC, rowid DESC LIMIT 1")
    suspend fun latestActiveForSession(sessionId: String): ReviewEventEntity?

    @Query("SELECT * FROM review_events WHERE cardId = :cardId ORDER BY reviewedAtUtcMillis DESC, rowid DESC LIMIT 1")
    suspend fun latestForCard(cardId: String): ReviewEventEntity?

    @Query("SELECT COUNT(*) FROM review_events WHERE cardId = :cardId AND reviewedAtUtcMillis > :afterMillis")
    suspend fun countEventsAfter(cardId: String, afterMillis: Long): Int

    @Query("UPDATE review_events SET undone = 1 WHERE eventId = :eventId")
    suspend fun markUndone(eventId: String)

    @Query("SELECT COUNT(*) FROM review_events WHERE learningDay = :learningDay AND undone = 0")
    suspend fun countForDay(learningDay: String): Int

    @Query("SELECT COUNT(DISTINCT cardId) FROM review_events WHERE learningDay = :learningDay AND undone = 0")
    suspend fun distinctCardsForDay(learningDay: String): Int

    @Query("SELECT rating, COUNT(*) as count FROM review_events WHERE learningDay = :learningDay AND undone = 0 GROUP BY rating")
    suspend fun ratingCountsForDay(learningDay: String): List<RatingCountRow>

    @Query("SELECT COUNT(*) FROM review_events WHERE senseId = :senseId AND undone = 0")
    suspend fun countForSense(senseId: String): Int

    @Query("SELECT COUNT(*) FROM review_events")
    suspend fun count(): Int

    @Query("SELECT * FROM review_events ORDER BY reviewedAtUtcMillis DESC")
    suspend fun all(): List<ReviewEventEntity>

    @Query(
        "SELECT COUNT(*) FROM review_events WHERE cardId = :cardId AND rating = 1 AND undone = 0 " +
            "AND stateBefore = 2",
    )
    suspend fun reviewLapseCount(cardId: String): Int
}

data class RatingCountRow(val rating: Int, val count: Int)

@Dao
interface UndoEventDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(event: UndoEventEntity)

    @Query("SELECT COUNT(*) FROM undo_events")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM undo_events WHERE reviewEventId = :reviewEventId")
    suspend fun countForReview(reviewEventId: String): Int
}

@Dao
interface PracticeEventDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(event: PracticeEventEntity)

    @Query("SELECT COUNT(*) FROM practice_events")
    suspend fun count(): Int
}

@Dao
interface SessionDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(session: SessionEntity)

    @Update
    suspend fun update(session: SessionEntity)

    @Query(
        """
        UPDATE sessions
        SET queueCursor = :cursor, currentPresentationCardId = :cardId,
            currentPresentationId = :presentationId, revealed = :revealed, version = :version
        WHERE id = :id
        """,
    )
    suspend fun updateProgress(
        id: String, cursor: Int, cardId: String?, presentationId: String?, revealed: Boolean, version: Long,
    )

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun byId(id: String): SessionEntity?

    @Query("SELECT * FROM sessions WHERE endedAtUtcMillis IS NULL AND mode = 'formal' ORDER BY startedAtUtcMillis DESC LIMIT 1")
    suspend fun activeFormal(): SessionEntity?

    @Query("SELECT * FROM sessions WHERE endedAtUtcMillis IS NULL ORDER BY startedAtUtcMillis DESC")
    suspend fun allActive(): List<SessionEntity>

    @Query("UPDATE sessions SET endedAtUtcMillis = :at WHERE id = :id")
    suspend fun end(id: String, at: Long)

    @Query("UPDATE sessions SET endedAtUtcMillis = :at WHERE endedAtUtcMillis IS NULL")
    suspend fun endAllActive(at: Long)

    @Query("UPDATE sessions SET endedAtUtcMillis = :at WHERE endedAtUtcMillis IS NULL AND mode != 'formal'")
    suspend fun endActivePractice(at: Long)

    @Query("SELECT COUNT(*) FROM sessions")
    suspend fun count(): Int

    @Query("SELECT * FROM sessions ORDER BY startedAtUtcMillis")
    suspend fun all(): List<SessionEntity>
}

@Dao
interface LedgerDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entry: DailyLedgerEntity)

    @Query("SELECT * FROM daily_ledger WHERE learningDay = :learningDay AND senseId = :senseId")
    suspend fun entry(learningDay: String, senseId: String): DailyLedgerEntity?

    @Query("SELECT COUNT(*) FROM daily_ledger WHERE learningDay = :learningDay")
    suspend fun countForDay(learningDay: String): Int

    @Query("DELETE FROM daily_ledger WHERE senseId = :senseId")
    suspend fun deleteForSense(senseId: String)

    @Query("SELECT COUNT(*) FROM daily_ledger WHERE senseId = :senseId")
    suspend fun countForSense(senseId: String): Int

    @Query("DELETE FROM daily_ledger WHERE learningDay = :learningDay AND senseId = :senseId")
    suspend fun delete(learningDay: String, senseId: String)

    @Query("SELECT COUNT(*) FROM daily_ledger")
    suspend fun count(): Int

    @Query("SELECT * FROM daily_ledger")
    suspend fun all(): List<DailyLedgerEntity>
}

@Dao
interface SiblingDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entry: SiblingExposureEntity)

    @Query("SELECT * FROM sibling_exposure WHERE learningDay = :learningDay AND lexemeId = :lexemeId")
    suspend fun entry(learningDay: String, lexemeId: String): SiblingExposureEntity?

    @Query("SELECT lexemeId FROM sibling_exposure WHERE learningDay = :learningDay")
    suspend fun isolatedLexemes(learningDay: String): List<String>

    @Query("UPDATE sibling_exposure SET ratedCardCount = ratedCardCount + 1 WHERE learningDay = :learningDay AND lexemeId = :lexemeId")
    suspend fun increment(learningDay: String, lexemeId: String)

    @Query("UPDATE sibling_exposure SET ratedCardCount = ratedCardCount - 1 WHERE learningDay = :learningDay AND lexemeId = :lexemeId")
    suspend fun decrement(learningDay: String, lexemeId: String)

    @Query("DELETE FROM sibling_exposure WHERE learningDay = :learningDay AND lexemeId = :lexemeId AND ratedCardCount <= 0")
    suspend fun deleteIfEmpty(learningDay: String, lexemeId: String)

    @Query("SELECT COUNT(*) FROM sibling_exposure")
    suspend fun count(): Int

    @Query("DELETE FROM sibling_exposure WHERE lexemeId = :lexemeId")
    suspend fun deleteForLexeme(lexemeId: String)

    @Query("SELECT * FROM sibling_exposure")
    suspend fun all(): List<SiblingExposureEntity>
}

@Dao
interface ImportBatchDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(batch: ImportBatchEntity)

    @Query("SELECT * FROM import_batches WHERE fingerprint = :fingerprint LIMIT 1")
    suspend fun byFingerprint(fingerprint: String): ImportBatchEntity?

    @Query("SELECT * FROM import_batches ORDER BY importedAtUtcMillis DESC")
    suspend fun all(): List<ImportBatchEntity>

    @Query("SELECT COUNT(*) FROM import_batches")
    suspend fun count(): Int
}

@Dao
interface SettingsDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(settings: SettingsEntity)

    @Query("SELECT * FROM app_settings WHERE id = 1")
    suspend fun current(): SettingsEntity?

    @Query("SELECT * FROM app_settings WHERE id = 1")
    fun observe(): Flow<SettingsEntity?>
}
