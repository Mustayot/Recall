package com.mustayot.recall.data

import androidx.room3.withReadTransaction
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.export.CsvExporter
import com.mustayot.recall.core.export.ReviewHistoryRow
import com.mustayot.recall.core.fsrs.FsrsScheduler
import com.mustayot.recall.core.fsrs.FsrsState
import com.mustayot.recall.core.fsrs.Rating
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
        val settingsRow = settings.current()
        val calendar = settings.calendar(settingsRow)
        val learningDay = calendar.learningDayOf(now).toString()

        val counts = db.reviewEventDao().ratingCountsForDay(learningDay)
        var reviewCounts = ReviewCounts()
        for (row in counts) {
            val rating = runCatching { Rating.fromValue(row.rating) }.getOrNull() ?: continue
            reviewCounts = reviewCounts.plus(rating)
        }

        val weekMillis = 7L * FsrsScheduler.MILLIS_PER_DAY
        val dueDays = db.memoryStateDao().dueBetween(now, now + weekMillis)
            .map { calendar.learningDayOf(it).toEpochDay() }
        val todayOrdinal = calendar.learningDayOf(now).toEpochDay()

        val progress = db.withReadTransaction {
            val study = db.studyDao()
            val byDeck = study.deckCardProgress().groupBy { it.deckId }
            study.deckSenseProgress().map { deck ->
                val cards = byDeck[deck.deckId].orEmpty()
                val byDirection = cards.associateBy { it.direction }
                DeckProgress(
                    deckId = deck.deckId,
                    name = deck.name,
                    introducedSenses = deck.introduced,
                    totalSenses = deck.total,
                    introducedCards = cards.sumOf { it.introduced },
                    totalCards = cards.sumOf { it.total },
                    introducedCardsByDirection = CardDirection.entries.associate {
                        it.code to (byDirection[it.code]?.introduced ?: 0)
                    },
                    totalCardsByDirection = CardDirection.entries.associate {
                        it.code to (byDirection[it.code]?.total ?: 0)
                    },
                )
            }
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

    suspend fun recentHistoryCsv(): String = buildString { writeHistoryCsv(this) }

    /** Consume the history in one consistent read. Include undone ratings and
     * soft-deleted senses, using the current card text and insertion order for ties. */
    suspend fun writeHistoryCsv(destination: Appendable): Int {
        val writer = CsvExporter.HistoryWriter(destination)
        db.withReadTransaction {
            usePrepared(
                """
                SELECT e.reviewedAtUtcMillis, e.learningDay, COALESCE(l.displayText, ''),
                       s.pos, s.meaningZh, e.direction, e.rating, e.stateBefore, e.stateAfter,
                       e.stabilityBefore, e.stabilityAfter, e.dueAfterUtcMillis, e.undone, e.sessionId
                FROM review_events e NOT INDEXED
                JOIN cards c ON c.id = e.cardId
                JOIN senses s ON s.id = c.senseId
                LEFT JOIN lexemes l ON l.id = s.lexemeId
                ORDER BY e.reviewedAtUtcMillis DESC, e.rowid
                """,
            ) { row ->
                while (row.step()) {
                    writer.append(
                        ReviewHistoryRow(
                            reviewedAtUtcMillis = row.getLong(0),
                            learningDay = row.getText(1),
                            word = row.getText(2),
                            pos = row.getText(3),
                            meaningZh = row.getText(4),
                            direction = row.getText(5),
                            rating = Rating.fromValue(row.getLong(6).toInt()),
                            stateBefore = FsrsState.fromCode(row.getLong(7).toInt()).name,
                            stateAfter = FsrsState.fromCode(row.getLong(8).toInt()).name,
                            stabilityBefore = if (row.isNull(9)) null else row.getDouble(9),
                            stabilityAfter = if (row.isNull(10)) null else row.getDouble(10),
                            dueAfterUtcMillis = row.getLong(11),
                            undone = row.getLong(12) != 0L,
                            sessionId = row.getText(13),
                        ),
                    )
                }
            }
        }
        return writer.finish()
    }
}
