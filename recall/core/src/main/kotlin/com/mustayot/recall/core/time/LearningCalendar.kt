package com.mustayot.recall.core.time

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** Wall-clock source. All persisted timestamps are UTC epoch milliseconds. */
fun interface TimeProvider {
    fun nowUtcMillis(): Long
}

object SystemTimeProvider : TimeProvider {
    override fun nowUtcMillis(): Long = System.currentTimeMillis()
}

/** A clock whose value can be moved forward/backward in tests. */
class MutableTimeProvider(private var current: Long) : TimeProvider {
    override fun nowUtcMillis(): Long = current
    fun set(utcMillis: Long) {
        current = utcMillis
    }

    fun advanceSeconds(seconds: Long) {
        current += seconds * 1000L
    }
}

/**
 * Learning-day arithmetic.
 *
 * Contract: the learning day switches at 04:00 in the user's captured IANA zone (default Asia/Shanghai
 * on first install, explicit later). Timestamps are always stored in UTC; the zone only decides which
 * learning day an instant belongs to.
 */
class LearningCalendar(
    val zoneId: ZoneId,
    val dayBoundaryHour: Int = DEFAULT_BOUNDARY_HOUR,
) {
    init {
        require(dayBoundaryHour in 0..23) { "dayBoundaryHour must be 0..23, was $dayBoundaryHour" }
    }

    /**
     * The learning day an instant belongs to.
     *
     * Compared on the local wall clock, not by subtracting hours from the instant: on a spring-forward
     * day the wall clock skips an hour, so "instant minus 4 hours" would land on the previous date and
     * break the invariant `learningDayOf(dayStartUtcMillis(day)) == day`.
     */
    fun learningDayOf(utcMillis: Long): LocalDate {
        val zoned = Instant.ofEpochMilli(utcMillis).atZone(zoneId)
        return if (zoned.hour < dayBoundaryHour) zoned.toLocalDate().minusDays(1) else zoned.toLocalDate()
    }

    /** First instant of [day] (i.e. the 04:00 boundary that opens that learning day). */
    fun dayStartUtcMillis(day: LocalDate): Long =
        day.atTime(dayBoundaryHour, 0).atZone(zoneId).toInstant().toEpochMilli()

    /** First instant of the learning day that follows the day containing [utcMillis]. */
    fun nextDayStartUtcMillis(utcMillis: Long): Long = dayStartUtcMillis(learningDayOf(utcMillis).plusDays(1))

    /** True when [utcMillis] falls in the same learning day as [referenceUtcMillis]. */
    fun isSameLearningDay(utcMillis: Long, referenceUtcMillis: Long): Boolean =
        learningDayOf(utcMillis) == learningDayOf(referenceUtcMillis)

    /** Offset of this zone at [utcMillis] (used to detect DST transitions in tests). */
    fun offsetAt(utcMillis: Long): Duration =
        zoneId.rules.getOffset(Instant.ofEpochMilli(utcMillis)).let { Duration.ofSeconds(it.totalSeconds.toLong()) }

    fun zonedAt(utcMillis: Long): ZonedDateTime = Instant.ofEpochMilli(utcMillis).atZone(zoneId)

    companion object {
        const val DEFAULT_BOUNDARY_HOUR = 4
        fun default(): LearningCalendar = LearningCalendar(ZoneId.systemDefault(), DEFAULT_BOUNDARY_HOUR)
    }
}
