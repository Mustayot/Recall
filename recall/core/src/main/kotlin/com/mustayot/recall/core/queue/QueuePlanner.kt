package com.mustayot.recall.core.queue

import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.ExcludedCard
import com.mustayot.recall.core.domain.ExclusionReason
import com.mustayot.recall.core.domain.QueueBucket
import com.mustayot.recall.core.domain.QueueCard
import com.mustayot.recall.core.domain.QueuePlan
import com.mustayot.recall.core.domain.QueuedItem
import java.time.LocalDate

/**
 * Pure formal-queue planner. Frozen ordering (contract §13.3):
 *
 *  1. short-term due (Learning / Relearning whose due time has arrived),
 *  2. long-term due (Review whose due time has arrived),
 *  3. already-introduced senses that still lack a given direction,
 *  4. brand-new senses, capped by the global daily new-sense quota.
 *
 * Due cards keep their due-time order. New senses rotate across decks with a stable daily order.
 * Sibling isolation (§1) removes lexeme siblings that already had a formal rating today, except cards
 * that are themselves in a learning state — those keep their own due rule (recorded as exceptions) so
 * they can never be postponed indefinitely.
 */
class QueuePlanner(
    private val earlyLearningReviewWindowMillis: Long = DEFAULT_EARLY_WINDOW_MILLIS,
) {
    fun plan(
        nowUtcMillis: Long,
        cards: List<QueueCard>,
        isolatedLexemeIds: Set<String>,
        dailyNewQuota: Int,
        newSensesIntroducedToday: Int,
        allowEarlyLearningReview: Boolean = false,
        quotaUnlimited: Boolean = false,
        learningDay: String = "",
    ): QueuePlan {
        val excluded = mutableListOf<ExcludedCard>()
        val shortTerm = mutableListOf<QueuedItem>()
        val interval = mutableListOf<QueuedItem>()
        val introducedNewDirection = mutableListOf<QueuedItem>()
        val brandNew = mutableListOf<QueuedItem>()
        val exceptions = mutableSetOf<String>()

        val quotaRemaining = if (quotaUnlimited) Int.MAX_VALUE
        else (dailyNewQuota - newSensesIntroducedToday).coerceAtLeast(0)


        for (card in cards) {
            if (card.paused) {
                excluded += ExcludedCard(card.cardId, card.senseId, ExclusionReason.PAUSED)
                continue
            }
            if (card.senseDeleted) {
                excluded += ExcludedCard(card.cardId, card.senseId, ExclusionReason.SENSE_DELETED)
                continue
            }
            if (card.direction == CardDirection.AUDIO_TO_MEANING && !card.hasPlayableAudio) {
                // An audio card without playable audio may never be silently enabled.
                excluded += ExcludedCard(card.cardId, card.senseId, ExclusionReason.AUDIO_UNAVAILABLE)
                continue
            }

            val isolated = card.lexemeId in isolatedLexemeIds
            // The sibling exception is only for cards that actually entered a learning state. A card
            // that has never been rated is still "Learning" by default in FSRS-6 but is not in a
            // learning flow, so it must respect sibling isolation like any other new card.
            val inLearningFlow = card.isLearningState && card.lastReviewUtcMillis != null
            if (isolated && !inLearningFlow) {
                excluded += ExcludedCard(card.cardId, card.senseId, ExclusionReason.SIBLING_ISOLATION)
                continue
            }

            when {
                // Never formally rated: a brand-new card, regardless of its default Learning state.
                card.lastReviewUtcMillis == null -> {
                    if (card.senseIntroducedToday) {
                        // First formal rating already happened today; the rest of the lexeme waits for
                        // the next learning day (sibling isolation) unless it is in a learning state.
                        excluded += ExcludedCard(card.cardId, card.senseId, ExclusionReason.SIBLING_ISOLATION)
                    } else if (card.senseIntroducedAnyDay || card.senseEverRated) {
                        introducedNewDirection += QueuedItem(
                            card = card,
                            bucket = QueueBucket.INTRODUCED_SENSE_NEW_DIRECTION,
                            ordinal = 0,
                        )
                    } else {
                        brandNew += QueuedItem(card = card, bucket = QueueBucket.NEW_SENSE, ordinal = 0)
                    }
                }

                card.isLearningState -> {
                    val dueReached = card.dueUtcMillis <= nowUtcMillis
                    val early = allowEarlyLearningReview &&
                        card.dueUtcMillis - nowUtcMillis <= earlyLearningReviewWindowMillis
                    if (dueReached || early) {
                        shortTerm += QueuedItem(
                            card = card,
                            bucket = QueueBucket.SHORT_TERM_DUE,
                            ordinal = 0,
                            siblingException = isolated,
                        )
                        if (isolated) exceptions += card.cardId
                    } else {
                        excluded += ExcludedCard(card.cardId, card.senseId, ExclusionReason.NOT_DUE)
                    }
                }

                card.isReviewState -> {
                    if (card.dueUtcMillis <= nowUtcMillis) {
                        interval += QueuedItem(card = card, bucket = QueueBucket.INTERVAL_DUE, ordinal = 0)
                    } else {
                        excluded += ExcludedCard(card.cardId, card.senseId, ExclusionReason.NOT_DUE)
                    }
                }

                // A card with a memory state but neither Learning nor Review cannot be scheduled.
                else -> excluded += ExcludedCard(card.cardId, card.senseId, ExclusionReason.NOT_DUE)
            }
        }

        val orderedShortTerm = shortTerm.sortedWith(
            compareBy({ it.card.dueUtcMillis }, { it.card.cardId }),
        ).let { interleaveSiblings(it) }

        val orderedInterval = interval.sortedWith(
            compareBy({ it.card.dueUtcMillis }, { it.card.cardId }),
        )

        val orderedIntroduced = introducedNewDirection
            .sortedWith(compareBy({ directionOrder(it.card.direction) }, { it.card.cardId }))
            .let { distinctBySense(it) }

        // Select a direction per sense before allocating the global quota. Neither SQL
        // insertion order nor the number of cards attached to a sense affects its chances.
        val candidates = brandNew.sortedWith(compareBy({ directionOrder(it.card.direction) }, { it.card.cardId }))
            .distinctBy { it.card.senseId }
        val orderedNew = rotateNew(candidates, learningDay, newSensesIntroducedToday, quotaRemaining)
        val selected = orderedNew.mapTo(hashSetOf()) { it.card.senseId }
        for (item in brandNew) if (item.card.senseId !in selected) {
            excluded += ExcludedCard(item.card.cardId, item.card.senseId, ExclusionReason.NEW_QUOTA_EXHAUSTED)
        }

        val items = mutableListOf<QueuedItem>()
        items += orderedShortTerm
        items += orderedInterval
        items += orderedIntroduced
        items += orderedNew

        val nextAvailable = cards
            .asSequence()
            .filterNot { it.paused || it.senseDeleted }
            .map { it.dueUtcMillis }
            .filter { it > nowUtcMillis }
            .minOrNull()

        return QueuePlan(
            items = items.mapIndexed { index, item -> item.copy(ordinal = index) },
            excluded = excluded,
            newSenseQuotaRemaining = if (quotaRemaining == Int.MAX_VALUE) Int.MAX_VALUE else
                (quotaRemaining - orderedNew.size).coerceAtLeast(0),
            nextAvailableUtcMillis = nextAvailable,
            siblingExceptions = exceptions.toList().sorted(),
        )
    }

    private fun rotateNew(
        candidates: List<QueuedItem>, day: String, introduced: Int, limit: Int,
    ): List<QueuedItem> {
        if (limit == 0 || candidates.isEmpty()) return emptyList()
        // A stable per-sense rank survives removal of an answered card and process restarts.
        val decks = candidates.groupBy { it.card.deckId }.toSortedMap().values.map { group ->
            if (day.isEmpty()) group.iterator() else group.map { item ->
                val rank = kotlin.random.Random((day + ":" + item.card.senseId).hashCode()).nextLong()
                rank to item
            }.sortedBy { it.first }.map { it.second }.iterator()
        }
        val active = ArrayDeque(decks)
        // Rotate the starting deck across days, even for learners with a quota of one.
        val offset = if (day.isEmpty()) 0L else LocalDate.parse(day).toEpochDay()
        repeat(Math.floorMod(offset + introduced, decks.size.toLong()).toInt()) {
            active.addLast(active.removeFirst())
        }
        return buildList {
            while (active.isNotEmpty() && size < limit) {
                val deck = active.removeFirst()
                add(deck.next())
                if (deck.hasNext()) active.addLast(deck)
            }
        }
    }

    /** Keep at most one card per sense inside a bucket so a fresh sense is not shown twice in a row. */
    private fun distinctBySense(items: List<QueuedItem>): List<QueuedItem> {
        val seen = mutableSetOf<String>()
        return items.filter { seen.add(it.card.senseId) }
    }

    /**
     * Avoid showing two cards of the same lexeme back to back in the short-term bucket. This only
     * reorders the presentation of due cards; persisted due times are untouched.
     */
    private fun interleaveSiblings(items: List<QueuedItem>): List<QueuedItem> {
        if (items.size < 2) return items
        val remaining = items.toMutableList()
        val result = mutableListOf<QueuedItem>()
        var lastLexeme: String? = null
        while (remaining.isNotEmpty()) {
            val index = remaining.indexOfFirst { it.card.lexemeId != lastLexeme }
                .let { if (it >= 0) it else 0 }
            val next = remaining.removeAt(index)
            result += next
            lastLexeme = next.card.lexemeId
        }
        return result
    }

    private fun directionOrder(direction: CardDirection): Int = when (direction) {
        CardDirection.EN_TO_ZH -> 0
        CardDirection.ZH_TO_EN -> 1
        CardDirection.AUDIO_TO_MEANING -> 2
    }

    companion object {
        /** A learning card may be pulled forward by at most this much, and only on explicit request. */
        const val DEFAULT_EARLY_WINDOW_MILLIS: Long = 10 * 60 * 1000L
    }
}
