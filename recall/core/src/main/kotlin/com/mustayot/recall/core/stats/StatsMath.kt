package com.mustayot.recall.core.stats

import com.mustayot.recall.core.fsrs.Rating

/**
 * Statistic arithmetic that the statistics page depends on. Kept pure so it can be verified against
 * independently written SQL aggregation in the app tests (contract P3-03).
 *
 * Accuracy = (Hard + Good + Easy) / valid formal ratings. Undone events and practice events are
 * excluded by the caller. Zero ratings must render as "暂无数据", never as 0 %.
 */
data class ReviewCounts(
    val again: Int = 0,
    val hard: Int = 0,
    val good: Int = 0,
    val easy: Int = 0,
) {
    val total: Int get() = again + hard + good + easy
    val correct: Int get() = hard + good + easy

    fun plus(rating: Rating): ReviewCounts = when (rating) {
        Rating.AGAIN -> copy(again = again + 1)
        Rating.HARD -> copy(hard = hard + 1)
        Rating.GOOD -> copy(good = good + 1)
        Rating.EASY -> copy(easy = easy + 1)
    }
}

object StatsMath {
    /** Returns null when there is no data, so the UI can show “暂无数据” instead of a fake 0 %. */
    fun accuracyPercent(counts: ReviewCounts): Double? {
        if (counts.total == 0) return null
        return counts.correct * 100.0 / counts.total
    }

    fun formatAccuracy(counts: ReviewCounts): String {
        val percent = accuracyPercent(counts) ?: return "暂无数据"
        return "%.1f%%".format(percent)
    }

    /** Active study seconds: only time spent inside a study screen frame, never background time. */
    fun activeStudySeconds(activeMillis: Long): Long = activeMillis / 1000

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0) return "0 分钟"
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        return when {
            hours > 0 && minutes > 0 -> "$hours 小时 $minutes 分钟"
            hours > 0 -> "$hours 小时"
            minutes > 0 -> "$minutes 分钟"
            else -> "$seconds 秒"
        }
    }

    /**
     * Buckets due counts into the seven learning days that follow [todayOrdinal].
     * [dueDays] are learning-day ordinals (epoch day numbers) of future due cards.
     */
    fun futureSevenDayBuckets(todayOrdinal: Long, dueDays: List<Long>): List<Int> {
        val buckets = IntArray(7)
        for (day in dueDays) {
            val index = (day - todayOrdinal).toInt()
            if (index in 0..6) buckets[index]++
        }
        return buckets.toList()
    }
}
