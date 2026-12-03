package com.mustayot.recall.core.time

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 覆盖契约：§1（学习日默认 04:00 切换，首次安装捕获 IANA 时区，时间戳一律 UTC）、
 * §14 P1-02（跨日 / DST / 时区）。
 *
 * 验证方式：对 [LearningCalendar] 做边界直测——04:00 前一分钟与整点、夏令时切换日（America/New_York
 * 3 月与 11 月）、以及 `nextDayStartUtcMillis` 的 UTC 毫秒值；全部用显式 ZoneId 与显式本地时间构造，
 * 不依赖测试机时区。
 *
 * 已知局限：
 *  - 只验证纯日历换算；仓库层"跨学习日重建队列"的行为在 app 层 StudyRepositoryTest 覆盖。
 *  - 没有覆盖 04:00 在夏令时切换中不存在的时区/日期组合（America/New_York 的切换发生在 02:00，
 *    因此 04:00 恒存在）；此类时区（如 Lord_Howe 的部分历史规则）未纳入。
 */
class LearningCalendarTest {

    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val newYork = ZoneId.of("America/New_York")

    private fun utc(zone: ZoneId, local: LocalDateTime): Long =
        local.atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `04点前属于前一天`() {
        val calendar = LearningCalendar(shanghai, 4)
        val at0359 = utc(shanghai, LocalDateTime.of(2026, 3, 10, 3, 59, 59))
        assertEquals(LocalDate.of(2026, 3, 9), calendar.learningDayOf(at0359))
        assertTrue(
            "03:59 应仍在 03-10 04:00 这个学习日之前",
            at0359 < calendar.dayStartUtcMillis(LocalDate.of(2026, 3, 10)),
        )
    }

    @Test
    fun `04点整属于当天`() {
        val calendar = LearningCalendar(shanghai, 4)
        val at0400 = utc(shanghai, LocalDateTime.of(2026, 3, 10, 4, 0, 0))
        assertEquals(LocalDate.of(2026, 3, 10), calendar.learningDayOf(at0400))
        assertEquals(at0400, calendar.dayStartUtcMillis(LocalDate.of(2026, 3, 10)))
    }

    @Test
    fun `日界线可配置且0点等价自然日`() {
        val midnight = LearningCalendar(shanghai, 0)
        val justBefore = utc(shanghai, LocalDateTime.of(2026, 3, 10, 23, 59, 59))
        assertEquals(LocalDate.of(2026, 3, 10), midnight.learningDayOf(justBefore))

        val invalid = runCatching { LearningCalendar(shanghai, 24) }
        assertTrue("非法的日界线小时必须被拒绝", invalid.isFailure)
    }

    @Test
    fun `nextDayStartUtcMillis指向下一个04点`() {
        val calendar = LearningCalendar(shanghai, 4)
        val noon = utc(shanghai, LocalDateTime.of(2026, 3, 10, 12, 0))
        assertEquals(
            utc(shanghai, LocalDateTime.of(2026, 3, 11, 4, 0)),
            calendar.nextDayStartUtcMillis(noon),
        )
        // 03:00 属于前一天，所以"下一个学习日开始"就是当天的 04:00。
        val earlyMorning = utc(shanghai, LocalDateTime.of(2026, 3, 10, 3, 0))
        assertEquals(
            utc(shanghai, LocalDateTime.of(2026, 3, 10, 4, 0)),
            calendar.nextDayStartUtcMillis(earlyMorning),
        )
    }

    @Test
    fun `同学习日判断`() {
        val calendar = LearningCalendar(shanghai, 4)
        val a = utc(shanghai, LocalDateTime.of(2026, 3, 10, 4, 0))
        val b = utc(shanghai, LocalDateTime.of(2026, 3, 11, 3, 59))
        val c = utc(shanghai, LocalDateTime.of(2026, 3, 11, 4, 0))
        assertTrue(calendar.isSameLearningDay(a, b))
        assertFalse(calendar.isSameLearningDay(b, c))
    }

    // ------------------------------------------------------------------ 夏令时

    @Test
    fun `春季夏令时切换日仍按04点切日`() {
        val calendar = LearningCalendar(newYork, 4)
        // 2026-03-08 02:00 EST -> 03:00 EDT。04:00 仍然存在（EDT）。
        val before = utc(newYork, LocalDateTime.of(2026, 3, 8, 3, 59))
        val after = utc(newYork, LocalDateTime.of(2026, 3, 8, 4, 0))
        assertEquals(LocalDate.of(2026, 3, 7), calendar.learningDayOf(before))
        assertEquals(LocalDate.of(2026, 3, 8), calendar.learningDayOf(after))

        val start = calendar.dayStartUtcMillis(LocalDate.of(2026, 3, 8))
        assertEquals("夏令时后 04:00 EDT = 08:00Z", utc(newYork, LocalDateTime.of(2026, 3, 8, 4, 0)), start)
        val previousStart = calendar.dayStartUtcMillis(LocalDate.of(2026, 3, 7))
        assertEquals("春季切换日之间只有 23 小时", 23L * 3_600_000L, start - previousStart)
    }

    @Test
    fun `秋季夏令时切换日仍按04点切日`() {
        val calendar = LearningCalendar(newYork, 4)
        // 2026-11-01 02:00 EDT -> 01:00 EST。
        val before = utc(newYork, LocalDateTime.of(2026, 11, 1, 0, 30))
        val after = utc(newYork, LocalDateTime.of(2026, 11, 1, 4, 0))
        assertEquals(LocalDate.of(2026, 10, 31), calendar.learningDayOf(before))
        assertEquals(LocalDate.of(2026, 11, 1), calendar.learningDayOf(after))

        val start = calendar.dayStartUtcMillis(LocalDate.of(2026, 11, 1))
        val previousStart = calendar.dayStartUtcMillis(LocalDate.of(2026, 10, 31))
        assertEquals("秋季切换日之间有 25 小时", 25L * 3_600_000L, start - previousStart)
        assertEquals("切换后 04:00 EST = 09:00Z", utc(newYork, LocalDateTime.of(2026, 11, 1, 4, 0)), start)
    }

    @Test
    fun `DST切换日的跨日重建时间点正确`() {
        val calendar = LearningCalendar(newYork, 4)
        // 03-07 晚上 23:00（EST）学习，跨到 03-08 04:00 EDT 才是下一学习日。
        val evening = utc(newYork, LocalDateTime.of(2026, 3, 7, 23, 0))
        val nextStart = calendar.nextDayStartUtcMillis(evening)
        assertEquals(utc(newYork, LocalDateTime.of(2026, 3, 8, 4, 0)), nextStart)
        assertEquals("从 23:00 EST 到 04:00 EDT 只有 4 小时", 4L * 3_600_000L, nextStart - evening)
    }

    /**
     * 不变式：某个学习日的起点时刻必须**属于**该学习日。
     * 春季夏令时前跳后，用"时刻减 4 小时"计算的实现会把 04:00 EDT 归到前一天，违反该不变式。
     */
    @Test
    fun `日界线时刻必须落在它开启的那个学习日`() {
        val calendar = LearningCalendar(newYork, 4)
        val days = listOf(
            LocalDate.of(2026, 3, 6),
            LocalDate.of(2026, 3, 7),
            LocalDate.of(2026, 3, 8),   // 春季前跳当天
            LocalDate.of(2026, 3, 9),
            LocalDate.of(2026, 10, 31),
            LocalDate.of(2026, 11, 1),  // 秋季回拨当天
            LocalDate.of(2026, 11, 2),
        )
        for (day in days) {
            val start = calendar.dayStartUtcMillis(day)
            assertEquals("dayStart(day) 必须属于 day 本身: $day", day, calendar.learningDayOf(start))
            assertEquals(
                "日界线前一毫秒必须属于前一天: $day",
                day.minusDays(1),
                calendar.learningDayOf(start - 1),
            )
        }
    }

    @Test
    fun `时区偏移在切换前后不同`() {
        val calendar = LearningCalendar(newYork, 4)
        val winter = utc(newYork, LocalDateTime.of(2026, 1, 15, 12, 0))
        val summer = utc(newYork, LocalDateTime.of(2026, 7, 15, 12, 0))
        assertEquals(Duration.ofHours(-5), calendar.offsetAt(winter))
        assertEquals(Duration.ofHours(-4), calendar.offsetAt(summer))
    }

    @Test
    fun `同一UTC时刻在不同时区属于不同学习日`() {
        // 2026-03-10T21:00Z = 上海 03-11 05:00（已过 04:00 日界线） / 纽约 03-10 17:00（未到次日）。
        val instant = utc(ZoneId.of("UTC"), LocalDateTime.of(2026, 3, 10, 21, 0))
        assertEquals(LocalDate.of(2026, 3, 11), LearningCalendar(shanghai, 4).learningDayOf(instant))
        assertEquals(LocalDate.of(2026, 3, 10), LearningCalendar(newYork, 4).learningDayOf(instant))
        // 北京时区里"学习日"按本地钟点算，不受 UTC 日期影响。
        val shanghaiCalendar = LearningCalendar(shanghai, 4)
        assertEquals(
            LocalDate.of(2026, 3, 11),
            shanghaiCalendar.learningDayOf(utc(shanghai, LocalDateTime.of(2026, 3, 11, 4, 0))),
        )
        assertEquals(
            LocalDate.of(2026, 3, 10),
            shanghaiCalendar.learningDayOf(utc(shanghai, LocalDateTime.of(2026, 3, 11, 3, 59, 59))),
        )
    }
}
