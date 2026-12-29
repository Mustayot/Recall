package com.mustayot.recall.core.queue

import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.ExcludedCard
import com.mustayot.recall.core.domain.ExclusionReason
import com.mustayot.recall.core.domain.QueueBucket
import com.mustayot.recall.core.domain.QueueCard
import com.mustayot.recall.core.domain.QueuePlan
import com.mustayot.recall.core.domain.QueuedItem
import java.time.LocalDate
import java.util.PriorityQueue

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

        val byDue = compareBy<QueuedItem>({ it.card.dueUtcMillis }, { it.card.cardId })
        shortTerm.sortWith(byDue)
        interval.sortWith(byDue)
        val orderedIntroduced = preferredDirections(introducedNewDirection).sortedWith(byDirection)

        // Select a direction per sense before allocating the global quota. Neither SQL
        // insertion order nor the number of cards attached to a sense affects its chances.
        val orderedNew = rotateNew(brandNew, learningDay, newSensesIntroducedToday, quotaRemaining)
        val selected = orderedNew.mapTo(hashSetOf()) { it.card.senseId }
        for (item in brandNew) if (item.card.senseId !in selected) {
            excluded += ExcludedCard(item.card.cardId, item.card.senseId, ExclusionReason.NEW_QUOTA_EXHAUSTED)
        }

        val items = ArrayList<QueuedItem>(shortTerm.size + interval.size + orderedIntroduced.size + orderedNew.size)
        items += interleaveSiblings(shortTerm)
        items += interval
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
        val decks = preferredDirections(candidates).groupBy { it.card.deckId }.toSortedMap().values.map { group ->
            if (day.isEmpty()) group.sortedWith(byDirection).iterator() else rankedPrefix(group, day, limit).iterator()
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

    private val byDirection = compareBy<QueuedItem>({ directionOrder(it.card.direction) }, { it.card.cardId })

    private fun preferredDirections(items: List<QueuedItem>): Collection<QueuedItem> {
        val best = linkedMapOf<String, QueuedItem>()
        for (item in items) {
            val previous = best[item.card.senseId]
            if (previous == null || byDirection.compare(item, previous) < 0) best[item.card.senseId] = item
        }
        return best.values
    }

    private data class Ranked(val rank: Long, val item: QueuedItem)

    /** A deck cannot supply more than the entire quota. Break rank collisions in the
     * same direction/card order as the stable sort used before deck rotation. */
    private fun rankedPrefix(group: List<QueuedItem>, day: String, limit: Int): List<QueuedItem> {
        val order = compareBy<Ranked> { it.rank }.thenComparator { a, b -> byDirection.compare(a.item, b.item) }
        fun ranked(item: QueuedItem) = Ranked(
            kotlin.random.Random((day + ":" + item.card.senseId).hashCode()).nextLong(), item,
        )
        if (group.size <= limit) return group.map(::ranked).sortedWith(order).map { it.item }
        val best = PriorityQueue(order.reversed())
        for (item in group) {
            val candidate = ranked(item)
            if (best.size < limit) {
                best.add(candidate)
            } else if (order.compare(candidate, best.element()) < 0) {
                best.remove()
                best.add(candidate)
            }
        }
        return best.sortedWith(order).map { it.item }
    }

    /**
     * Avoid showing two cards of the same lexeme back to back in the short-term bucket. This only
     * reorders the presentation of due cards; persisted due times are untouched.
     */
    private fun interleaveSiblings(items: List<QueuedItem>): List<QueuedItem> {
        if (items.size < 2) return items
        // Only siblings of the last card can be waiting. After the next different
        // lexeme, the oldest waiting sibling is always the earliest eligible card.
        val waiting = ArrayDeque<QueuedItem>()
        val result = ArrayList<QueuedItem>(items.size)
        for (item in items) {
            if (item.card.lexemeId == result.lastOrNull()?.card?.lexemeId) {
                waiting.addLast(item)
            } else {
                result.add(item)
                if (waiting.isNotEmpty()) result.add(waiting.removeFirst())
            }
        }
        result.addAll(waiting)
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
