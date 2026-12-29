package com.mustayot.recall.data

import android.app.Application
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.export.CsvExporter
import com.mustayot.recall.core.export.ReviewHistoryRow
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.db.ReviewEventEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReviewHistoryExportTest {
    private val testDb = TestDatabase.create()
    private val db = testDb.db
    private val time = MutableTimeProvider(1_000)
    private val catalog = CatalogRepository(db, time)
    private val stats = StatsRepository(db, SettingsRepository(db, time) { ZoneId.of("UTC") }, time)

    @After
    fun close() = testDb.closeAndDelete()

    @Test
    fun exportStreamsMultipleChunksAndCountsCharactersIncludingSupplementaryText() = runBlocking {
        val draft = SenseDraft("foo,bar", meaningZh = "汉字𠀋\"示例")
        val id = catalog.createSense(draft)
        val card = catalog.senseCards(id).first()
        val event = ReviewEventEntity(
            eventId = "0", presentationId = "0", cardId = card.id, senseId = id, sessionId = "test",
            direction = card.direction, rating = 3, reviewedAtUtcMillis = 0L, learningDay = "2026-03-10",
            schedulerVersion = "fsrs-6", stateBefore = 1, dueBeforeUtcMillis = -10L, stabilityBefore = 0.012,
            stateAfter = 2, dueAfterUtcMillis = 123L, lastReviewAfterUtcMillis = 0L,
        )
        val events = (0L..2000L).map { i ->
            event.copy(eventId = "e$i", presentationId = "p$i", reviewedAtUtcMillis = i)
        }
        db.backupDao().insertReviewEvents(events)
        val expected = CsvExporter.historyCsv(events.asReversed().map {
            ReviewHistoryRow(
                it.reviewedAtUtcMillis, it.learningDay, draft.word, "noun", draft.meaningZh,
                it.direction, Rating.GOOD, "LEARNING", "REVIEW", it.stabilityBefore, null,
                it.dueAfterUtcMillis, false, it.sessionId,
            )
        })
        val output = ByteArrayOutputStream()
        val length = output.bufferedWriter(Charsets.UTF_8).use { stats.writeHistoryCsv(it) }
        assertEquals(expected.length, length)
        assertEquals(expected, output.toString("UTF-8"))

        val broken = object : Appendable by StringBuilder() {
            override fun append(csq: CharSequence?): Appendable = throw IOException("write failed")
        }
        assertTrue(runCatching { stats.writeHistoryCsv(broken) }.exceptionOrNull() is IOException)
        // A failed destination must not retain the Room reader or change the data.
        assertEquals(expected, stats.recentHistoryCsv())
    }

    @Test
    fun exportsCurrentTextAndEveryReviewInTimeOrderIncludingTiesAndUndos() = runBlocking {
        assertEquals(CsvExporter.historyCsv(emptyList()), stats.recentHistoryCsv())
        val draft = SenseDraft("example", pos = PartOfSpeech.NOUN, meaningZh = "原始内容")
        val id = catalog.createSense(draft, setOf(catalog.createDeck("A").id, catalog.createDeck("B").id))
        val card = catalog.senseCards(id).single { it.direction == CardDirection.EN_TO_ZH.code }
        val event = ReviewEventEntity(
            eventId = "z", presentationId = "first", cardId = card.id, senseId = id,
            sessionId = "=formula", direction = card.direction, rating = 1, reviewedAtUtcMillis = 100L,
            learningDay = "2026-03-10", schedulerVersion = "fsrs-6", stateBefore = 2, dueBeforeUtcMillis = 90L,
            stateAfter = 3, dueAfterUtcMillis = 300L, lastReviewAfterUtcMillis = 100L, stabilityAfter = 0.25,
        )
        db.reviewEventDao().insert(event)
        db.reviewEventDao().insert(event.copy(eventId = "a", presentationId = "second", rating = 2, undone = true))
        db.reviewEventDao().insert(event.copy(eventId = "m", presentationId = "third", reviewedAtUtcMillis = 200L))
        val edited = draft.copy(word = "=x,y", meaningZh = "含\"引号\"\n的释义")
        catalog.updateSense(id, edited, EditIntent.CORRECTION)
        catalog.moveSenseToTrash(id)

        val row = ReviewHistoryRow(
            100L, event.learningDay, edited.word, "noun", edited.meaningZh, card.direction, Rating.AGAIN,
            "REVIEW", "RELEARNING", null, 0.25, 300L, false, event.sessionId,
        )
        val expected = listOf(row.copy(reviewedAtUtcMillis = 200L), row, row.copy(rating = Rating.HARD, undone = true))
        assertEquals(CsvExporter.historyCsv(expected), stats.recentHistoryCsv())
    }
}
