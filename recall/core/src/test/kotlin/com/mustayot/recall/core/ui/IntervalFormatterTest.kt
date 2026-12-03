package com.mustayot.recall.core.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 覆盖契约：§13.2（学习页/统计页的中文时间文案；进度必须反映真实即将到期时间，不用假数字）、
 * §14 P1-01（预计时间与真实评分同配置）。
 *
 * 验证方式：对 [IntervalFormatter.compact] 的五个量级边界（秒/分/时/天/月/年）、
 * `dueLabel` 的今天/明天/昨天/N 天后/同年日期/跨年日期、以及 `minutesAndSeconds` 的进位做直测。
 *
 * 已知局限：
 *  - 文案本身是产品措辞，本测试锁定的是"当前实现输出"，用于防止回归；若产品要改文案，
 *    应同步修改本测试并在报告中记录。
 *  - `dueLabel` 只按自然日差显示，不代表契约里的"学习日"概念（学习日由 LearningCalendar 决定）；
 *    该差异在报告中记录。
 */
class IntervalFormatterTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun millis(y: Int, m: Int, d: Int, h: Int, min: Int): Long =
        ZonedDateTime.of(y, m, d, h, min, 0, 0, zone).toInstant().toEpochMilli()

    // ------------------------------------------------------------------ 间隔文案

    @Test
    fun `间隔为0或负数显示现在`() {
        assertEquals("现在", IntervalFormatter.compact(0))
        assertEquals("现在", IntervalFormatter.compact(-1))
    }

    @Test
    fun `秒级边界`() {
        assertEquals("1 秒", IntervalFormatter.compact(500))
        assertEquals("1 秒", IntervalFormatter.compact(1_000))
        assertEquals("59 秒", IntervalFormatter.compact(59_000))
    }

    @Test
    fun `分钟级边界`() {
        assertEquals("1 分钟", IntervalFormatter.compact(60_000))
        assertEquals("1 分钟", IntervalFormatter.compact(90_000))
        assertEquals("10 分钟", IntervalFormatter.compact(10 * 60_000L))
        assertEquals("59 分钟", IntervalFormatter.compact(59 * 60_000L))
    }

    @Test
    fun `小时级边界`() {
        assertEquals("1 小时", IntervalFormatter.compact(60 * 60_000L))
        assertEquals("23 小时", IntervalFormatter.compact(23 * 3_600_000L))
    }

    @Test
    fun `天级边界`() {
        assertEquals("1 天", IntervalFormatter.compact(24 * 3_600_000L))
        assertEquals("7 天", IntervalFormatter.compact(7 * 24 * 3_600_000L))
        assertEquals("29 天", IntervalFormatter.compact(29 * 24 * 3_600_000L))
    }

    @Test
    fun `月与年级边界`() {
        assertEquals("1 个月", IntervalFormatter.compact(30L * 24 * 3_600_000))
        assertEquals("12 个月", IntervalFormatter.compact(364L * 24 * 3_600_000))
        assertEquals("1 年", IntervalFormatter.compact(365L * 24 * 3_600_000))
        assertEquals("2 年", IntervalFormatter.compact(2L * 365 * 24 * 3_600_000))
    }

    @Test
    fun `学习步骤10分钟与1分钟的真实文案`() {
        // 契约 §1：学习步骤 1m、10m；重新学习 10m。
        assertEquals("1 分钟", IntervalFormatter.compact(1L * 60_000))
        assertEquals("10 分钟", IntervalFormatter.compact(10L * 60_000))
    }

    // ------------------------------------------------------------------ 到期标签

    @Test
    fun `今天与明天昨天标签`() {
        val now = millis(2026, 3, 10, 21, 0)
        assertEquals("今天 21:04", IntervalFormatter.dueLabel(now, millis(2026, 3, 10, 21, 4), zone))
        assertEquals("明天 04:12", IntervalFormatter.dueLabel(now, millis(2026, 3, 11, 4, 12), zone))
        assertEquals("昨天 09:00", IntervalFormatter.dueLabel(now, millis(2026, 3, 9, 9, 0), zone))
    }

    @Test
    fun `七天内显示相对天数`() {
        val now = millis(2026, 3, 10, 12, 0)
        assertEquals("3 天后 09:00", IntervalFormatter.dueLabel(now, millis(2026, 3, 13, 9, 0), zone))
    }

    @Test
    fun `同年更远显示月日`() {
        val now = millis(2026, 3, 10, 12, 0)
        assertEquals("4 月 2 日 09:00", IntervalFormatter.dueLabel(now, millis(2026, 4, 2, 9, 0), zone))
    }

    @Test
    fun `跨年显示年月日`() {
        val now = millis(2026, 12, 20, 12, 0)
        assertEquals("2027 年 1 月 5 日 09:00", IntervalFormatter.dueLabel(now, millis(2027, 1, 5, 9, 0), zone))
    }

    // ------------------------------------------------------------------ 分秒

    @Test
    fun `分秒文案进位`() {
        assertEquals("0 秒", IntervalFormatter.minutesAndSeconds(0))
        assertEquals("5 秒", IntervalFormatter.minutesAndSeconds(5_400))
        assertEquals("1 分 05 秒", IntervalFormatter.minutesAndSeconds(65_000))
        assertEquals("10 分 00 秒", IntervalFormatter.minutesAndSeconds(600_000))
        assertEquals("0 秒", IntervalFormatter.minutesAndSeconds(-100))
    }
}
