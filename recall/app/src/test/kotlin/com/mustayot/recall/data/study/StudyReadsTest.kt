package com.mustayot.recall.data.study

import android.app.Application
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.data.JsonCodec
import com.mustayot.recall.data.RateResult
import com.mustayot.recall.data.StatsRepository
import com.mustayot.recall.data.StudyRepository
import com.mustayot.recall.data.db.CardEntity
import com.mustayot.recall.data.db.DeckMembershipEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.ReviewEventEntity
import com.mustayot.recall.data.db.SenseEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StudyReadsTest : StudyTestSupport() {
    @Test
    fun homePagesPastUnsafePromptsAndCountsEachEligibleSenseOnce() = runBlocking {
        val deck = newDeck().id
        val empty = newDeck("Empty").id
        val dao = db.backupDao()
        val indices = (0 until 150).toList()
        dao.insertLexemes(indices.map { LexemeEntity("l$it", "test-$it", "test-$it", "word", t0, t0) })
        dao.insertSenses(indices.map {
            SenseEntity("s$it", "l$it", "noun", "含义$it", promptEnToZh = "含义$it",
                createdAtUtcMillis = t0, updatedAtUtcMillis = t0)
        })
        dao.insertDeckMemberships(indices.map { DeckMembershipEntity(deck, "s$it", t0) })
        dao.insertCards(indices.map {
            CardEntity("c$it", "s$it", CardDirection.EN_TO_ZH.code, createdAtUtcMillis = t0)
        })
        val paused = newSense(deck, "paused")
        catalog.senseCards(paused).forEach { catalog.pauseCard(it.id, true) }
        val eligible = newSense(deck, "eligible")
        val next = newSense(deck, "next")
        catalog.moveSenseToTrash(newSense(deck, "trashed"))

        val scope = setOf(deck)
        val initial = study.homeMetrics(scope)
        assertEquals(153, initial.totalSenses)
        assertEquals(2, initial.newSensesAvailable)
        assertFalse(study.homeMetrics(setOf(empty)).hasAnySense)
        settings.update { it.copy(dailyNewSenseQuota = 1) }
        assertEquals(1, study.homeMetrics(scope).newSensesAvailable)
        settings.update { it.copy(dailyNewSenseQuota = 0) }
        val due = t0 + 60_000
        seedDueReview(cardIdOf(eligible, CardDirection.EN_TO_ZH), due)
        seedDueReview(cardIdOf(next, CardDirection.EN_TO_ZH), due + 5_000)
        val outside = study.homeMetrics(setOf(empty))
        assertTrue(outside.hasAnySense)
        assertEquals(0, outside.totalSenses)
        assertEquals(0, outside.newSensesAvailable)
        assertEquals(due, outside.nextAvailableUtcMillis)
        time.set(due)
        val later = study.homeMetrics(scope)
        assertEquals(1, later.dueReviews)
        assertEquals(due + 5_000, later.nextAvailableUtcMillis)
    }

    @Test
    fun sameLengthQueueReplacementAndPracticeRetryAreVisibleImmediately() = runBlocking {
        val a = cardIdOf(newSense(null, "a"), CardDirection.EN_TO_ZH)
        val b = cardIdOf(newSense(null, "b"), CardDirection.EN_TO_ZH)
        val id = insertSession(listOf(a, b), mode = StudyMode.FREE_PRACTICE.code)
        assertEquals(a, study.currentPresentation(id)!!.cardId)
        val session = db.sessionDao().byId(id)!!
        db.sessionDao().update(session.copy(queueCardIdsJson = JsonCodec.encodeStrings(listOf(b, a))))
        val current = study.currentPresentation(id)!!
        assertEquals(b, current.cardId)
        val shown = reveal(id, current)
        val result = study.ratePractice(id, shown.presentationId, b, Rating.AGAIN, shown.sessionVersion) as RateResult.Applied
        val second = requireNotNull(result.next)
        assertEquals(a, second.cardId)
        assertEquals(3, second.queueSize)
        assertEquals(listOf(b, a, b), queueIds(id))
        assertEquals(second, study.currentPresentation(id))
        val last = study.skipCurrentCard(id, second.sessionVersion)!!
        assertEquals(b, last.cardId)
        assertNull(study.skipCurrentCard(id, last.sessionVersion))
        val finished = db.sessionDao().byId(id)!!
        assertEquals(3, finished.queueCursor)
        assertEquals(last.sessionVersion + 1, finished.version)
        assertNull(finished.currentPresentationId)
        assertFalse(finished.revealed)
        assertEquals(1, db.practiceEventDao().count())
        assertEquals(0, db.reviewEventDao().count())
    }

    @Test
    fun progressKeepsSharedAndTrashedHistoryButOmitsDeletedDecks() = runBlocking {
        val a = newDeck("A").id
        val b = newDeck("B").id
        val c = newDeck("C").id
        val deleted = newDeck("D").id
        val shared = newSense(a, "apple")
        catalog.addSenseToDeck(b, shared)
        catalog.addSenseToDeck(deleted, shared)
        newSense(a, "pear")
        val session = study.startSession(StudyMode.FORMAL, setOf(b))
        rate(session.sessionId, session.presentation!!)
        catalog.moveSenseToTrash(shared)
        catalog.deleteDeck(deleted)
        val progress = StatsRepository(db, settings, time).today().deckProgress
        assertEquals(listOf(a, b, c), progress.map { it.deckId })
        assertEquals(listOf(1, 0, 0), progress.map { it.totalSenses })
        assertEquals(listOf(1, 1, 0), progress.map { it.introducedSenses })
        assertEquals(listOf(6, 3, 0), progress.map { it.totalCards })
        assertEquals(listOf(1, 1, 0), progress.map { it.introducedCards })
        for (row in progress) {
            assertEquals(CardDirection.entries.map { it.code }, row.totalCardsByDirection.keys.toList())
            assertEquals(row.totalCards, row.totalCardsByDirection.values.sum())
            assertEquals(row.introducedCards, row.introducedCardsByDirection.getValue(CardDirection.EN_TO_ZH.code))
            assertEquals(0, row.introducedCardsByDirection.getValue(CardDirection.ZH_TO_EN.code))
        }
    }

    @Test
    fun weakPracticeCountsLapsesPerCardAndPreservesScopeAndExclusions() = runBlocking {
        val a = newDeck("A").id
        val b = newDeck("B").id
        val shared = newSense(a, "example")
        catalog.addSenseToDeck(b, shared)
        val forward = cardIdOf(shared, CardDirection.EN_TO_ZH)
        val reverse = cardIdOf(shared, CardDirection.ZH_TO_EN)
        val day = learningDay()
        fun lapse(i: Int, card: String, undone: Boolean = false) = ReviewEventEntity(
            eventId = "event-$i", presentationId = "p-$i", cardId = card, senseId = shared,
            sessionId = "past", direction = if (card == forward) "en_to_zh" else "zh_to_en",
            rating = Rating.AGAIN.value, reviewedAtUtcMillis = t0 - i, learningDay = day,
            schedulerVersion = "fsrs-6", stateBefore = 2, dueBeforeUtcMillis = t0,
            stateAfter = 3, dueAfterUtcMillis = t0, lastReviewAfterUtcMillis = t0 - i, undone = undone,
        )
        val limit = StudyRepository.WEAK_LAPSE_THRESHOLD
        db.backupDao().insertReviewEvents(
            (1 until limit).map { lapse(it, forward) } + lapse(limit, forward, undone = true) + lapse(limit + 1, reverse),
        )
        val mode = StudyMode.WEAK_PRACTICE
        assertEquals(0, study.startPracticeSession(mode, setOf(a, b)).queueSize)
        db.reviewEventDao().insert(lapse(limit + 2, forward))
        val start = study.startPracticeSession(mode, setOf(a, b))
        assertEquals(setOf(forward, reverse), queueIds(start.sessionId).toSet())
        assertEquals(2, start.queueSize)
        assertEquals(1, start.audioExcludedCount)
        catalog.pauseCard(reverse, true)
        assertEquals(1, study.startPracticeSession(mode, emptySet()).queueSize)
        assertEquals(1, study.startPracticeSession(mode, setOf(a)).excludedByReason["paused"])
        val outOfScope = newDeck("Other").id
        assertEquals(0, study.startPracticeSession(mode, setOf(outOfScope)).queueSize)
    }
}
