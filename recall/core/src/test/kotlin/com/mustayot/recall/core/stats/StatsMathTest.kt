package com.mustayot.recall.core.stats

import com.mustayot.recall.core.fsrs.Rating
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖契约：§13.2（统计页：正确率=(Hard+Good+Easy)/有效正式评分，无评分显示"暂无数据"而不是 0%）、
 * §14 P3-03（正确率 / 时间 / 未来七日分桶）。
 *
 * 验证方式：纯函数断言 + 边界值（0 评分、全 Again、全 Easy、四档混合、七日窗口边界 0/6/7 天）。
 *
 * 已知局限：这里只验证算术；"撤销记录与自由练习被排除"依赖调用方的 SQL（ReviewEventDao 里
 * `undone = 0` 过滤），本测试无法证明该过滤存在，需在 app 层 SQL 对照中验证（P3-03 独立 SQL 对照）。
 */
class StatsMathTest {

    @Test
    fun `零评分时正确率为null并显示暂无数据`() {
        val counts = ReviewCounts()
        assertNull("没有评分时不得返回 0.0", StatsMath.accuracyPercent(counts))
        assertEquals("暂无数据", StatsMath.formatAccuracy(counts))
    }

    @Test
    fun `四档计数与正确数`() {
        val counts = ReviewCounts(again = 2, hard = 3, good = 4, easy = 1)
        assertEquals(10, counts.total)
        assertEquals(8, counts.correct)
        assertEquals(80.0, StatsMath.accuracyPercent(counts)!!, 1e-9)
        assertEquals("80.0%", StatsMath.formatAccuracy(counts))
    }

    @Test
    fun `全部评分正确时正确率为100`() {
        assertEquals(100.0, StatsMath.accuracyPercent(ReviewCounts(hard = 1))!!, 1e-9)
        assertEquals("100.0%", StatsMath.formatAccuracy(ReviewCounts(easy = 3)))
    }

    @Test
    fun `全部评分错误时正确率为0而非null`() {
        val counts = ReviewCounts(again = 5)
        assertEquals(0.0, StatsMath.accuracyPercent(counts)!!, 1e-9)
        assertEquals("0.0%", StatsMath.formatAccuracy(counts))
    }

    @Test
    fun `plus按档位累加`() {
        val counts = ReviewCounts()
            .plus(Rating.AGAIN)
            .plus(Rating.HARD)
            .plus(Rating.GOOD)
            .plus(Rating.GOOD)
            .plus(Rating.EASY)
        assertEquals(ReviewCounts(again = 1, hard = 1, good = 2, easy = 1), counts)
    }

    @Test
    fun `正确率保留一位小数`() {
        assertEquals("66.7%", StatsMath.formatAccuracy(ReviewCounts(good = 2, again = 1)))
        assertEquals("33.3%", StatsMath.formatAccuracy(ReviewCounts(hard = 1, again = 2)))
    }

    // ------------------------------------------------------------------ 未来七日

    @Test
    fun `未来七日分桶按天序号归位`() {
        val today = 20_000L
        val buckets = StatsMath.futureSevenDayBuckets(
            todayOrdinal = today,
            dueDays = listOf(today, today, today + 1, today + 3, today + 6),
        )
        assertEquals(listOf(2, 1, 0, 1, 0, 0, 1), buckets)
    }

    @Test
    fun `超出七日窗口与过去日期不计入`() {
        val today = 100L
        val buckets = StatsMath.futureSevenDayBuckets(
            todayOrdinal = today,
            dueDays = listOf(today - 1, today + 7, today + 30, today + 6),
        )
        assertEquals(listOf(0, 0, 0, 0, 0, 0, 1), buckets)
        assertEquals(7, buckets.size)
    }

    @Test
    fun `空预测返回七个零`() {
        assertEquals(List(7) { 0 }, StatsMath.futureSevenDayBuckets(1L, emptyList()))
    }

    // ------------------------------------------------------------------ 时长

    @Test
    fun `活动学习时长按秒计并格式化`() {
        assertEquals(0L, StatsMath.activeStudySeconds(999))
        assertEquals(1L, StatsMath.activeStudySeconds(1_000))
        assertEquals(61L, StatsMath.activeStudySeconds(61_500))
        assertEquals("0 分钟", StatsMath.formatDuration(0))
        assertEquals("30 秒", StatsMath.formatDuration(30))
        assertEquals("1 分钟", StatsMath.formatDuration(60))
        assertEquals("1 小时", StatsMath.formatDuration(3_600))
        assertEquals("1 小时 30 分钟", StatsMath.formatDuration(5_400))
        assertTrue(StatsMath.formatDuration(-5).isNotEmpty())
    }
}
