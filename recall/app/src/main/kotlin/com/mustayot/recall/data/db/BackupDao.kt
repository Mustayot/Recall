package com.mustayot.recall.data.db

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

/**
 * Full-table access used only by backup and restore. Everything is read through typed queries so the
 * backup format stays in sync with the schema at compile time.
 *
 * R01 起这里多了一整套**分页**查询：导出不能先把整张表读成 `List<Entity>` 再序列化（10 万条
 * `review_events` 会把峰值内存顶到几十 MB 并随表规模线性增长）。大表按主键游标（keyset）分批取，
 * 复合主键的小表用 `LIMIT/OFFSET`；两者都在 SQL 层完成，Kotlin 侧一次只持有一页。
 */
@Dao
interface BackupDao {
    @Query("SELECT * FROM lexemes") suspend fun lexemes(): List<LexemeEntity>
    @Query("SELECT * FROM senses") suspend fun senses(): List<SenseEntity>
    @Query("SELECT * FROM pronunciations") suspend fun pronunciations(): List<PronunciationEntity>
    @Query("SELECT * FROM sense_pronunciations") suspend fun sensePronunciations(): List<SensePronunciationEntity>
    @Query("SELECT * FROM media_assets") suspend fun mediaAssets(): List<MediaAssetEntity>
    @Query("SELECT * FROM pronunciation_media") suspend fun pronunciationMedia(): List<PronunciationMediaEntity>
    @Query("SELECT * FROM tags") suspend fun tags(): List<TagEntity>
    @Query("SELECT * FROM sense_tags") suspend fun senseTags(): List<SenseTagEntity>
    @Query("SELECT * FROM decks") suspend fun decks(): List<DeckEntity>
    @Query("SELECT * FROM deck_memberships") suspend fun deckMemberships(): List<DeckMembershipEntity>
    @Query("SELECT * FROM cards") suspend fun cards(): List<CardEntity>
    @Query("SELECT * FROM memory_states") suspend fun memoryStates(): List<MemoryStateEntity>
    @Query("SELECT * FROM review_events") suspend fun reviewEvents(): List<ReviewEventEntity>
    @Query("SELECT * FROM undo_events") suspend fun undoEvents(): List<UndoEventEntity>
    @Query("SELECT * FROM practice_events") suspend fun practiceEvents(): List<PracticeEventEntity>
    @Query("SELECT * FROM sessions") suspend fun sessions(): List<SessionEntity>
    @Query("SELECT * FROM daily_ledger") suspend fun dailyLedger(): List<DailyLedgerEntity>
    @Query("SELECT * FROM sibling_exposure") suspend fun siblingExposure(): List<SiblingExposureEntity>
    @Query("SELECT * FROM import_batches") suspend fun importBatches(): List<ImportBatchEntity>
    @Query("SELECT * FROM app_settings WHERE id = 1") suspend fun settings(): SettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLexemes(rows: List<LexemeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSenses(rows: List<SenseEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPronunciations(rows: List<PronunciationEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSensePronunciations(rows: List<SensePronunciationEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMediaAssets(rows: List<MediaAssetEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPronunciationMedia(rows: List<PronunciationMediaEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTags(rows: List<TagEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSenseTags(rows: List<SenseTagEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDecks(rows: List<DeckEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDeckMemberships(rows: List<DeckMembershipEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCards(rows: List<CardEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMemoryStates(rows: List<MemoryStateEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertReviewEvents(rows: List<ReviewEventEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertUndoEvents(rows: List<UndoEventEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPracticeEvents(rows: List<PracticeEventEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSessions(rows: List<SessionEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDailyLedger(rows: List<DailyLedgerEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSiblingExposure(rows: List<SiblingExposureEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertImportBatches(rows: List<ImportBatchEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSettings(row: SettingsEntity)

    // ────────────────────────────────────────────────────────────────────────────
    // 行数（导出清单 / 恢复后核对 / 世代指纹都用同一批查询，避免两套口径）
    // ────────────────────────────────────────────────────────────────────────────

    @Query("SELECT COUNT(*) FROM lexemes") suspend fun countLexemes(): Int
    @Query("SELECT COUNT(*) FROM senses") suspend fun countSenses(): Int
    @Query("SELECT COUNT(*) FROM pronunciations") suspend fun countPronunciations(): Int
    @Query("SELECT COUNT(*) FROM sense_pronunciations") suspend fun countSensePronunciations(): Int
    @Query("SELECT COUNT(*) FROM media_assets") suspend fun countMediaAssets(): Int
    @Query("SELECT COUNT(*) FROM pronunciation_media") suspend fun countPronunciationMedia(): Int
    @Query("SELECT COUNT(*) FROM tags") suspend fun countTags(): Int
    @Query("SELECT COUNT(*) FROM sense_tags") suspend fun countSenseTags(): Int
    @Query("SELECT COUNT(*) FROM decks") suspend fun countDecks(): Int
    @Query("SELECT COUNT(*) FROM deck_memberships") suspend fun countDeckMemberships(): Int
    @Query("SELECT COUNT(*) FROM cards") suspend fun countCards(): Int
    @Query("SELECT COUNT(*) FROM memory_states") suspend fun countMemoryStates(): Int
    @Query("SELECT COUNT(*) FROM review_events") suspend fun countReviewEvents(): Int
    @Query("SELECT COUNT(*) FROM undo_events") suspend fun countUndoEvents(): Int
    @Query("SELECT COUNT(*) FROM practice_events") suspend fun countPracticeEvents(): Int
    @Query("SELECT COUNT(*) FROM sessions") suspend fun countSessions(): Int
    @Query("SELECT COUNT(*) FROM daily_ledger") suspend fun countDailyLedger(): Int
    @Query("SELECT COUNT(*) FROM sibling_exposure") suspend fun countSiblingExposure(): Int
    @Query("SELECT COUNT(*) FROM import_batches") suspend fun countImportBatches(): Int

    // ────────────────────────────────────────────────────────────────────────────
    // 分页：单列主键表用 keyset（游标）分页 —— 每页都是一次索引区间扫描，代价与偏移量无关
    // ────────────────────────────────────────────────────────────────────────────

    @Query("SELECT * FROM lexemes WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pageLexemes(after: String, limit: Int): List<LexemeEntity>

    @Query("SELECT * FROM senses WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pageSenses(after: String, limit: Int): List<SenseEntity>

    @Query("SELECT * FROM pronunciations WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pagePronunciations(after: String, limit: Int): List<PronunciationEntity>

    @Query("SELECT * FROM media_assets WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pageMediaAssets(after: String, limit: Int): List<MediaAssetEntity>

    @Query("SELECT * FROM tags WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pageTags(after: String, limit: Int): List<TagEntity>

    @Query("SELECT * FROM decks WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pageDecks(after: String, limit: Int): List<DeckEntity>

    @Query("SELECT * FROM cards WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pageCards(after: String, limit: Int): List<CardEntity>

    @Query("SELECT * FROM memory_states WHERE cardId > :after ORDER BY cardId LIMIT :limit")
    suspend fun pageMemoryStates(after: String, limit: Int): List<MemoryStateEntity>

    @Query("SELECT * FROM review_events WHERE eventId > :after ORDER BY eventId LIMIT :limit")
    suspend fun pageReviewEvents(after: String, limit: Int): List<ReviewEventEntity>

    @Query("SELECT * FROM undo_events WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pageUndoEvents(after: String, limit: Int): List<UndoEventEntity>

    @Query("SELECT * FROM practice_events WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pagePracticeEvents(after: String, limit: Int): List<PracticeEventEntity>

    @Query("SELECT * FROM sessions WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pageSessions(after: String, limit: Int): List<SessionEntity>

    @Query("SELECT * FROM import_batches WHERE id > :after ORDER BY id LIMIT :limit")
    suspend fun pageImportBatches(after: String, limit: Int): List<ImportBatchEntity>

    @Query("SELECT * FROM pronunciations ORDER BY id LIMIT :limit OFFSET :offset")
    suspend fun pagePronunciationsByOffset(limit: Int, offset: Int): List<PronunciationEntity>

    // 复合主键表：数据量小，用 LIMIT/OFFSET 加全序排序即可，写法更直白
    @Query("SELECT * FROM sense_pronunciations ORDER BY senseId, pronunciationId LIMIT :limit OFFSET :offset")
    suspend fun pageSensePronunciations(limit: Int, offset: Int): List<SensePronunciationEntity>

    @Query("SELECT * FROM pronunciation_media ORDER BY pronunciationId, mediaAssetId LIMIT :limit OFFSET :offset")
    suspend fun pagePronunciationMedia(limit: Int, offset: Int): List<PronunciationMediaEntity>

    @Query("SELECT * FROM sense_tags ORDER BY senseId, tagId LIMIT :limit OFFSET :offset")
    suspend fun pageSenseTags(limit: Int, offset: Int): List<SenseTagEntity>

    @Query("SELECT * FROM deck_memberships ORDER BY deckId, senseId LIMIT :limit OFFSET :offset")
    suspend fun pageDeckMemberships(limit: Int, offset: Int): List<DeckMembershipEntity>

    @Query("SELECT * FROM daily_ledger ORDER BY learningDay, senseId LIMIT :limit OFFSET :offset")
    suspend fun pageDailyLedger(limit: Int, offset: Int): List<DailyLedgerEntity>

    @Query("SELECT * FROM sibling_exposure ORDER BY learningDay, lexemeId LIMIT :limit OFFSET :offset")
    suspend fun pageSiblingExposure(limit: Int, offset: Int): List<SiblingExposureEntity>

    // ────────────────────────────────────────────────────────────────────────────
    // 悬空引用检查（R2-04：流式装载后用 SQL 查引用完整性，不需要把整包读进内存）
    //
    // 用 LEFT JOIN ... IS NULL 数「子行有、父行没有」的行数；返回 0 才算干净。
    // ────────────────────────────────────────────────────────────────────────────

    @Query("SELECT COUNT(*) FROM senses s LEFT JOIN lexemes l ON l.id = s.lexemeId WHERE l.id IS NULL")
    suspend fun danglingSenseLexeme(): Int

    @Query("SELECT COUNT(*) FROM pronunciations p LEFT JOIN lexemes l ON l.id = p.lexemeId WHERE l.id IS NULL")
    suspend fun danglingPronunciationLexeme(): Int

    @Query("SELECT COUNT(*) FROM cards c LEFT JOIN senses s ON s.id = c.senseId WHERE s.id IS NULL")
    suspend fun danglingCardSense(): Int

    @Query("SELECT COUNT(*) FROM memory_states m LEFT JOIN cards c ON c.id = m.cardId WHERE c.id IS NULL")
    suspend fun danglingMemoryStateCard(): Int

    @Query("SELECT COUNT(*) FROM review_events e LEFT JOIN cards c ON c.id = e.cardId WHERE c.id IS NULL")
    suspend fun danglingReviewEventCard(): Int

    @Query("SELECT COUNT(*) FROM deck_memberships m LEFT JOIN decks d ON d.id = m.deckId WHERE d.id IS NULL")
    suspend fun danglingDeckMembershipDeck(): Int

    @Query("SELECT COUNT(*) FROM deck_memberships m LEFT JOIN senses s ON s.id = m.senseId WHERE s.id IS NULL")
    suspend fun danglingDeckMembershipSense(): Int

    @Query(
        "SELECT COUNT(*) FROM pronunciation_media pm LEFT JOIN media_assets ma ON ma.id = pm.mediaAssetId " +
            "WHERE ma.id IS NULL",
    )
    suspend fun danglingPronunciationMediaAsset(): Int

    @Query(
        "SELECT COUNT(*) FROM pronunciation_media pm LEFT JOIN pronunciations p ON p.id = pm.pronunciationId " +
            "WHERE p.id IS NULL",
    )
    suspend fun danglingPronunciationMediaPronunciation(): Int

    @Query(
        "SELECT COUNT(*) FROM sense_pronunciations sp LEFT JOIN senses s ON s.id = sp.senseId " +
            "WHERE s.id IS NULL",
    )
    suspend fun danglingSensePronunciationSense(): Int

    @Query(
        "SELECT COUNT(*) FROM sense_pronunciations sp LEFT JOIN pronunciations p ON p.id = sp.pronunciationId " +
            "WHERE p.id IS NULL",
    )
    suspend fun danglingSensePronunciationPronunciation(): Int
}
