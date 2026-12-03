package com.mustayot.recall.data

import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.fsrs.FsrsScheduler
import com.mustayot.recall.core.stats.ReviewCounts
import com.mustayot.recall.core.stats.StatsMath
import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.db.RecallDatabase

/**
 * Statistics that the statistics page shows. Accuracy uses only valid formal ratings; undone events
 * and practice events are excluded by construction (`undone = 0`, review_events only).
 */
class StatsRepository(
    private val db: RecallDatabase,
    private val settings: SettingsRepository,
    private val timeProvider: TimeProvider,
) {
    data class DeckProgress(
        val deckId: String,
        val name: String,
        val introducedSenses: Int,
        val totalSenses: Int,
        val introducedCards: Int,
        val totalCards: Int,
        val introducedCardsByDirection: Map<String, Int> = emptyMap(),
        val totalCardsByDirection: Map<String, Int> = emptyMap(),
    )

    data class DayStats(
        val newSenses: Int,
        val reviewedCards: Int,
        val ratings: ReviewCounts,
        val accuracyPercent: Double?,
        val accuracyText: String,
        val activeStudyMillis: Long,
        val weakCount: Int,
        val futureSevenDays: List<Int>,
        val deckProgress: List<DeckProgress>,
        val totalSenses: Int,
        val introducedSenses: Int,
    )

    suspend fun today(): DayStats {
        val now = timeProvider.nowUtcMillis()
        val calendar = settings.calendar()
        val learningDay = calendar.learningDayOf(now).toString()

        val counts = db.reviewEventDao().ratingCountsForDay(learningDay)
        var reviewCounts = ReviewCounts()
        for (row in counts) {
            val rating = runCatching { Rating.fromValue(row.rating) }.getOrNull() ?: continue
            reviewCounts = reviewCounts.plus(rating)
        }

        val settingsRow = settings.current()
        val scheduler = FsrsScheduler(desiredRetention = settingsRow.desiredRetention)
        val weekMillis = 7L * FsrsScheduler.MILLIS_PER_DAY
        val dueDays = db.memoryStateDao().dueBetween(now, now + weekMillis)
            .map { calendar.learningDayOf(it).toEpochDay() }
        val todayOrdinal = calendar.learningDayOf(now).toEpochDay()

        val decks = db.deckDao().active()
        val progress = decks.map { deck ->
            // Per-direction counts are computed in SQL, not by scanning whole tables.
            val directions = com.mustayot.recall.core.domain.CardDirection.entries
            DeckProgress(
                deckId = deck.id,
                name = deck.name,
                introducedSenses = db.studyDao().introducedSenseCountForDeck(deck.id),
                totalSenses = db.deckDao().activeSenseCount(deck.id),
                introducedCards = db.studyDao().introducedCardCountForDeck(deck.id),
                totalCards = db.studyDao().cardCountForDeck(deck.id),
                introducedCardsByDirection = directions.associate { direction ->
                    direction.code to db.studyDao()
                        .introducedCardCountForDeckAndDirection(deck.id, direction.code)
                },
                totalCardsByDirection = directions.associate { direction ->
                    direction.code to db.studyDao().cardCountForDeckAndDirection(deck.id, direction.code)
                },
            )
        }

        return DayStats(
            newSenses = db.ledgerDao().countForDay(learningDay),
            reviewedCards = db.reviewEventDao().distinctCardsForDay(learningDay),
            ratings = reviewCounts,
            accuracyPercent = StatsMath.accuracyPercent(reviewCounts),
            accuracyText = StatsMath.formatAccuracy(reviewCounts),
            activeStudyMillis = settingsRow.activeStudyMillis,
            weakCount = db.studyDao().weakCardCount(StudyRepository.WEAK_LAPSE_THRESHOLD),
            futureSevenDays = StatsMath.futureSevenDayBuckets(todayOrdinal, dueDays),
            deckProgress = progress,
            totalSenses = db.senseDao().countVisible(),
            introducedSenses = db.studyDao().introducedSenseCount(),
        )
    }

    /** Independent SQL cross-check used by the P3-03 evidence test. */
    suspend fun rawAccuracySql(learningDay: String): Pair<Int, Int> {
        val total = db.reviewEventDao().countForDay(learningDay)
        val ratings = db.reviewEventDao().ratingCountsForDay(learningDay)
        val again = ratings.firstOrNull { it.rating == Rating.AGAIN.value }?.count ?: 0
        return (total - again) to total
    }

    suspend fun recentHistoryCsv(): String {
        val events = db.reviewEventDao().all()
        val rows = events.mapNotNull { event ->
            val card = db.cardDao().byId(event.cardId) ?: return@mapNotNull null
            val sense = db.senseDao().byId(card.senseId) ?: return@mapNotNull null
            val lexeme = db.lexemeDao().byId(sense.lexemeId)
            com.mustayot.recall.core.export.ReviewHistoryRow(
                reviewedAtUtcMillis = event.reviewedAtUtcMillis,
                learningDay = event.learningDay,
                word = lexeme?.displayText ?: "",
                pos = sense.pos,
                meaningZh = sense.meaningZh,
                direction = event.direction,
                rating = Rating.fromValue(event.rating),
                stateBefore = com.mustayot.recall.core.fsrs.FsrsState.fromCode(event.stateBefore).name,
                stateAfter = com.mustayot.recall.core.fsrs.FsrsState.fromCode(event.stateAfter).name,
                stabilityBefore = event.stabilityBefore,
                stabilityAfter = event.stabilityAfter,
                dueAfterUtcMillis = event.dueAfterUtcMillis,
                undone = event.undone,
                sessionId = event.sessionId,
            )
        }
        return com.mustayot.recall.core.export.CsvExporter.historyCsv(rows)
    }
}
