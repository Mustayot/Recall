package com.mustayot.recall.core.ui

import kotlin.math.abs

/**
 * Human readable interval labels used by the study screen and the statistics page.
 * Labels are Chinese because the whole UI is Chinese; English learning content stays in English.
 */
object IntervalFormatter {
    fun compact(millis: Long): String {
        if (millis <= 0) return "现在"
        val minutes = millis / 60_000.0
        return when {
            minutes < 1 -> "${(millis / 1000).coerceAtLeast(1)} 秒"
            minutes < 60 -> "${minutes.toLong().coerceAtLeast(1)} 分钟"
            minutes < 60 * 24 -> "${(minutes / 60).toLong()} 小时"
            minutes < 60 * 24 * 30 -> "${(minutes / (60 * 24)).toLong()} 天"
            minutes < 60 * 24 * 365 -> "${(minutes / (60 * 24 * 30)).toLong()} 个月"
            else -> "${(minutes / (60 * 24 * 365)).toLong()} 年"
        }
    }

    /** Absolute due label, e.g. "今天 21:04" / "明天 04:12" / "3 月 4 日 09:00". */
    fun dueLabel(nowUtcMillis: Long, dueUtcMillis: Long, zone: java.time.ZoneId): String {
        val now = java.time.Instant.ofEpochMilli(nowUtcMillis).atZone(zone)
        val due = java.time.Instant.ofEpochMilli(dueUtcMillis).atZone(zone)
        val days = java.time.temporal.ChronoUnit.DAYS.between(now.toLocalDate(), due.toLocalDate())
        val time = "%02d:%02d".format(due.hour, due.minute)
        return when {
            days == 0L -> "今天 $time"
            days == 1L -> "明天 $time"
            days == -1L -> "昨天 $time"
            abs(days) < 7 -> "${days} 天后 $time"
            due.year == now.year -> "${due.monthValue} 月 ${due.dayOfMonth} 日 $time"
            else -> "${due.year} 年 ${due.monthValue} 月 ${due.dayOfMonth} 日 $time"
        }
    }

    fun minutesAndSeconds(millis: Long): String {
        val totalSeconds = (millis / 1000).coerceAtLeast(0)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return if (minutes > 0) "%d 分 %02d 秒".format(minutes, seconds) else "%d 秒".format(seconds)
    }
}
