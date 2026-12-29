package com.mustayot.recall.core.queue

import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.ExclusionReason
import com.mustayot.recall.core.domain.QueueBucket
import com.mustayot.recall.core.domain.QueueCard
import com.mustayot.recall.core.domain.QueuePlan
import com.mustayot.recall.core.fsrs.FsrsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖契约：§1（同一词汇关联卡片隔离、学习态例外、短期优先、无到期卡不死循环、提前复习 10 分钟窗口）、
 * §13.3（冻结桶顺序：短期到期 → 长期到期 → 已引入词义未引入方向 → 新词义；桶内按 due/稳定 ID）、
 * §14 P1-02（多词库并集队列、关联隔离及短期例外、全局新词义配额、听音卡音频条件）。
 *
 * 验证方式：纯函数直测 [QueuePlanner.plan]，用显式构造的 [QueueCard] 覆盖每个桶与每条排除理由；
 * 不依赖数据库、时钟或 FSRS 数学实现。
 *
 * 已知局限：
 *  - Planner 只接受 [QueueCard]，因此这里必须决定"从未正式评分的新卡"用什么状态表达。仓库层
 *    （app/data/StudyRepository.toQueueCard）把它映射成 `state=LEARNING, step=0, due=Long.MAX_VALUE`，
 *    本测试按契约语义用 `due=now`（新卡立即可学）与 `due=Long.MAX_VALUE` 两种表示各测一次，
 *    用来区分"桶逻辑缺失"和"仓库映射导致新卡被排除"两种可能缺陷。
 *  - 本测试不覆盖配额与隔离账本的持久化（那是 app 层 StudyRepositoryTest 的职责）。
 */
class QueuePlannerTest {

    @Test
    fun dueSiblingsAlwaysUseTheEarliestDifferentLexemeOrFallBackToTheHead() {
        val random = kotlin.random.Random(731)
        repeat(100) {
            val groups = random.nextInt(1, 6)
            val cards = List(60) { i ->
                card("c$i", lexemeId = "lex-${random.nextInt(groups)}", due = now - i, lastReview = now - 500)
            }
            val remaining = cards.sortedBy { it.dueUtcMillis }.toMutableList()
            val expected = mutableListOf<QueueCard>()
            while (remaining.isNotEmpty()) {
                val last = expected.lastOrNull()?.lexemeId
                val next = remaining.indexOfFirst { it.lexemeId != last }.coerceAtLeast(0)
                expected += remaining.removeAt(next)
            }
            val result = planner.plan(now, cards, setOf("lex-0"), 0, 0)
            assertEquals(expected, result.items.map { it.card })
            assertEquals(expected.indices.toList(), result.items.map { it.ordinal })
            assertEquals(expected.filter { it.lexemeId == "lex-0" }.map { it.cardId }.sorted(), result.siblingExceptions)
        }
    }

    @Test
    fun boundedDailySelectionMatchesFullOrderIncludingCollidingRanksAndUnevenDecks() {
        val day = "2026-12-27"
        // These IDs have the same string hash, hence the same seeded daily rank.
        val collisions = listOf(
            card("a", senseId = "BB", direction = CardDirection.ZH_TO_EN),
            card("z", senseId = "Aa"),
        )
        assertEquals("z", planner.plan(now, collisions, emptySet(), 1, 0, learningDay = day).items.single().card.cardId)
        val cards = (0..100).flatMap { i ->
            val deck = if (i < 2) "small" else "large"
            listOf(
                card("b$i", senseId = "s$i", direction = CardDirection.ZH_TO_EN).copy(deckId = deck),
                card("c$i", senseId = "s$i").copy(deckId = deck),
                card("a$i", senseId = "s$i").copy(deckId = deck),
            )
        }
        val full = planner.plan(now, cards, emptySet(), 0, 2, quotaUnlimited = true, learningDay = day)
        assertTrue(full.items.all { it.card.cardId.startsWith("a") })
        for (limit in listOf(0, 1, 2, 7, 99, 101, 102)) {
            val limited = planner.plan(now, cards.reversed(), emptySet(), limit + 2, 2, learningDay = day)
            assertEquals(full.items.take(limit), limited.items)
            assertEquals(3 * (101 - limit).coerceAtLeast(0), limited.excluded.size)
        }
    }

    @Test
    fun inputOrderCannotDetermineNewQuota() {
        val cards = (1..20).map { card("word-$it") }
        assertEquals(plan(*cards.toTypedArray(), quota = 4).items,
            plan(*cards.reversed().toTypedArray(), quota = 4).items)
    }

    @Test
    fun rotateEvenWhenRebuiltAndFillFromRemainingDeck() {
        val cards = (1..6).map { card("a$it").copy(deckId = "a") } + card("b").copy(deckId = "b")
        fun pick(input: List<QueueCard>, used: Int) =
            planner.plan(now, input, emptySet(), 5, used, learningDay = "2026-12-27")
                .items.map { it.card }
        val first = pick(cards, 0)
        assertEquals(setOf("a", "b"), first.take(2).map { it.deckId }.toSet())
        assertEquals(4, first.count { it.deckId == "a" })
        val tomorrow = planner.plan(now, cards, emptySet(), 1, 0, learningDay = "2026-12-28")
        assertTrue(first.first().deckId != tomorrow.items.single().card.deckId)
        assertEquals(first, pick(cards.reversed(), 0))
        assertEquals(first.drop(1), pick(cards - first.first(), 1))
    }

    private val planner = QueuePlanner()
    private val now = 1_700_000_000_000L

    // ------------------------------------------------------------------ helpers

    private fun card(
        cardId: String,
        senseId: String = "sense-$cardId",
        lexemeId: String = "lex-$cardId",
        direction: CardDirection = CardDirection.EN_TO_ZH,
        state: FsrsState = FsrsState.LEARNING,
        step: Int? = 0,
        due: Long = now,
        lastReview: Long? = null,
        senseEverRated: Boolean = false,
        introducedToday: Boolean = false,
        introducedAnyDay: Boolean = false,
        playableAudio: Boolean = false,
        paused: Boolean = false,
        senseDeleted: Boolean = false,
    ): QueueCard = QueueCard(
        cardId = cardId,
        senseId = senseId,
        lexemeId = lexemeId,
        direction = direction,
        state = state,
        step = step,
        dueUtcMillis = due,
        stability = if (state == FsrsState.REVIEW) 3.0 else null,
        difficulty = if (state == FsrsState.REVIEW) 5.0 else null,
        lastReviewUtcMillis = lastReview,
        senseEverRated = senseEverRated,
        senseIntroducedToday = introducedToday,
        senseIntroducedAnyDay = introducedAnyDay,
        hasPlayableAudio = playableAudio,
        paused = paused,
        senseDeleted = senseDeleted,
    )

    private fun plan(
        vararg cards: QueueCard,
        isolated: Set<String> = emptySet(),
        quota: Int = 20,
        introducedToday: Int = 0,
        allowEarly: Boolean = false,
    ): QueuePlan = planner.plan(
        nowUtcMillis = now,
        cards = cards.toList(),
        isolatedLexemeIds = isolated,
        dailyNewQuota = quota,
        newSensesIntroducedToday = introducedToday,
        allowEarlyLearningReview = allowEarly,
    )

    private fun reasonOf(plan: QueuePlan, cardId: String): ExclusionReason? =
        plan.excluded.firstOrNull { it.cardId == cardId }?.reason

    // ------------------------------------------------------------------ 空输入 / 稳定性

    @Test
    fun `空输入不进入死循环且返回空队列`() {
        val result = plan()
        assertTrue("空输入必须返回空 items", result.items.isEmpty())
        assertTrue("空输入不应产出排除项", result.excluded.isEmpty())
        assertNull("没有卡片时不应有下次可用时间", result.nextAvailableUtcMillis)
    }

    @Test
    fun `下次可用时间取未来最早到期`() {
        val result = plan(
            card("a", state = FsrsState.REVIEW, step = null, due = now + 5_000, lastReview = now - 1_000),
            card("b", state = FsrsState.REVIEW, step = null, due = now + 1_000, lastReview = now - 1_000),
        )
        assertEquals(now + 1_000, result.nextAvailableUtcMillis)
        assertTrue("未到期的长期卡不得提前进入队列", result.items.isEmpty())
        assertEquals(ExclusionReason.NOT_DUE, reasonOf(result, "a"))
        assertEquals(ExclusionReason.NOT_DUE, reasonOf(result, "b"))
    }

    // ------------------------------------------------------------------ 桶顺序与桶内排序

    @Test
    fun `短期到期卡排在长期到期卡之前`() {
        val learning = card("learn", state = FsrsState.LEARNING, step = 1, due = now - 30_000, lastReview = now - 90_000)
        val review = card("review", state = FsrsState.REVIEW, step = null, due = now - 600_000, lastReview = now - 900_000)
        val result = plan(learning, review)
        assertEquals(2, result.items.size)
        assertEquals(QueueBucket.SHORT_TERM_DUE, result.items[0].bucket)
        assertEquals(QueueBucket.INTERVAL_DUE, result.items[1].bucket)
    }

    @Test
    fun `桶内按到期时间再按稳定ID排序`() {
        val result = plan(
            card("b", state = FsrsState.LEARNING, step = 1, due = now - 5_000, lastReview = now - 60_000),
            card("a", state = FsrsState.LEARNING, step = 1, due = now - 5_000, lastReview = now - 60_000),
            card("c", state = FsrsState.LEARNING, step = 1, due = now - 9_000, lastReview = now - 60_000),
        )
        assertEquals(listOf("c", "a", "b"), result.items.map { it.card.cardId })
    }

    @Test
    fun `长期到期桶内按到期时间排序`() {
        val result = plan(
            card("later", state = FsrsState.REVIEW, step = null, due = now - 1_000, lastReview = now - 90_000_000),
            card("sooner", state = FsrsState.REVIEW, step = null, due = now - 900_000, lastReview = now - 100_000_000),
        )
        assertEquals(listOf("sooner", "later"), result.items.map { it.card.cardId })
        assertTrue(result.items.all { it.bucket == QueueBucket.INTERVAL_DUE })
    }

    /**
     * 契约 §13.3：桶顺序固定为 短期到期 → 长期到期 → 已引入词义未引入方向 → 新词义。
     * 该用例同时验证第 3、4 桶确实存在（否则配额与"新方向"策略根本无法生效）。
     */
    @Test
    fun `四类桶按冻结顺序排列`() {
        val shortDue = card("s1", state = FsrsState.LEARNING, step = 1, due = now - 60_000, lastReview = now - 120_000)
        val longDue = card("i1", state = FsrsState.REVIEW, step = null, due = now - 60_000, lastReview = now - 86_400_000)
        val introduced = card(
            "d1",
            senseId = "sense-introduced",
            lexemeId = "lex-introduced",
            introducedAnyDay = true,
            due = now,
        )
        val brandNew = card("n1", senseId = "sense-new", lexemeId = "lex-new", due = now)

        val result = plan(shortDue, longDue, introduced, brandNew)

        assertEquals(
            listOf(
                QueueBucket.SHORT_TERM_DUE,
                QueueBucket.INTERVAL_DUE,
                QueueBucket.INTRODUCED_SENSE_NEW_DIRECTION,
                QueueBucket.NEW_SENSE,
            ),
            result.items.map { it.bucket },
        )
    }

    /**
     * 契约 §13.3：新词优先英译中，其次中译英，听音最后。
     */
    @Test
    fun `新词义桶内方向顺序为英译中_中译英_听音`() {
        val audio = card(
            "n-audio",
            senseId = "sense-audio",
            lexemeId = "lex-audio",
            direction = CardDirection.AUDIO_TO_MEANING,
            playableAudio = true,
            due = now,
        )
        val zhToEn = card("n-zh", senseId = "sense-zh", lexemeId = "lex-zh", direction = CardDirection.ZH_TO_EN, due = now)
        val enToZh = card("n-en", senseId = "sense-en", lexemeId = "lex-en", direction = CardDirection.EN_TO_ZH, due = now)

        val result = plan(zhToEn, audio, enToZh)

        assertEquals(
            listOf(CardDirection.EN_TO_ZH, CardDirection.ZH_TO_EN, CardDirection.AUDIO_TO_MEANING),
            result.items.map { it.card.direction },
        )
    }

    // ------------------------------------------------------------------ 配额

    @Test
    fun `配额为0时新词义全部排除为NEW_QUOTA_EXHAUSTED`() {
        val result = plan(
            card("n1", senseId = "s1", lexemeId = "l1", due = now),
            card("n2", senseId = "s2", lexemeId = "l2", due = now),
            quota = 0,
        )
        assertTrue("配额 0 时不得产出任何卡片，实际: ${result.items.map { it.card.cardId }}", result.items.isEmpty())
        assertEquals(ExclusionReason.NEW_QUOTA_EXHAUSTED, reasonOf(result, "n1"))
        assertEquals(ExclusionReason.NEW_QUOTA_EXHAUSTED, reasonOf(result, "n2"))
        assertEquals(0, result.newSenseQuotaRemaining)
    }

    @Test
    fun `配额只按词义计数且不足的排在后面`() {
        // 同一词义的三个方向共享一个配额槽位。
        val result = plan(
            card("n1-en", senseId = "s1", lexemeId = "l1", direction = CardDirection.EN_TO_ZH, due = now),
            card("n1-zh", senseId = "s1", lexemeId = "l1", direction = CardDirection.ZH_TO_EN, due = now),
            card("n2-en", senseId = "s2", lexemeId = "l2", direction = CardDirection.EN_TO_ZH, due = now),
            quota = 1,
        )
        val newSenseItems = result.items.filter { it.bucket == QueueBucket.NEW_SENSE }
        assertEquals("配额 1 只允许 1 个词义进入队列", 1, newSenseItems.size)
        assertEquals("s1", newSenseItems.single().card.senseId)
        assertEquals(0, result.newSenseQuotaRemaining)
    }

    @Test
    fun `已消耗的今日配额会从剩余额度中扣除`() {
        val result = plan(
            card("n1", senseId = "s1", lexemeId = "l1", due = now),
            card("n2", senseId = "s2", lexemeId = "l2", due = now),
            quota = 5,
            introducedToday = 4,
        )
        assertEquals(1, result.items.count { it.bucket == QueueBucket.NEW_SENSE })
        assertEquals(0, result.newSenseQuotaRemaining)
        assertEquals(ExclusionReason.NEW_QUOTA_EXHAUSTED, reasonOf(result, "n2"))
    }

    // ------------------------------------------------------------------ 关联隔离

    @Test
    fun `同词形今日已评分后其他卡排除为SIBLING_ISOLATION`() {
        val sibling = card(
            "other-direction",
            senseId = "s1",
            lexemeId = "lex-1",
            direction = CardDirection.ZH_TO_EN,
            state = FsrsState.REVIEW,
            step = null,
            due = now - 1_000,
            lastReview = now - 86_400_000,
        )
        val result = plan(sibling, isolated = setOf("lex-1"))
        assertTrue(result.items.isEmpty())
        assertEquals(ExclusionReason.SIBLING_ISOLATION, reasonOf(result, "other-direction"))
    }

    /**
     * 契约 §1 / §13.3：已进入 Learning/Relearning 的兄弟卡仍按自身到期规则出现（学习态例外），
     * 且不得连续显示；例外必须被记录。
     */
    @Test
    fun `学习态兄弟卡例外出现且不连续并记录例外`() {
        val l1a = card("l1-a", senseId = "s1a", lexemeId = "lex-1", step = 1, due = now - 1_000, lastReview = now - 60_000)
        val l1b = card("l1-b", senseId = "s1b", lexemeId = "lex-1", step = 1, due = now - 3_000, lastReview = now - 60_000)
        val l2 = card("l2", senseId = "s2", lexemeId = "lex-2", step = 1, due = now - 2_000, lastReview = now - 60_000)

        val result = plan(l1a, l1b, l2, isolated = setOf("lex-1"))

        assertEquals("学习态兄弟卡不得被隔离排除", 3, result.items.size)
        val ids = result.items.map { it.card.cardId }
        for (i in 1 until ids.size) {
            val prev = result.items[i - 1].card.lexemeId
            val cur = result.items[i].card.lexemeId
            assertTrue("同词形卡片不得连续出现: $ids", prev != cur)
        }
        assertEquals(listOf("l1-a", "l1-b"), result.siblingExceptions.sorted())
        assertTrue(result.items.filter { it.card.lexemeId == "lex-1" }.all { it.siblingException })
        assertTrue(result.items.first { it.card.lexemeId == "lex-2" }.siblingException.not())
    }

    // ------------------------------------------------------------------ 提前复习窗口

    @Test
    fun `提前复习窗口默认关闭`() {
        val soon = card("soon", step = 1, due = now + 5 * 60_000, lastReview = now - 60_000)
        val result = plan(soon)
        assertTrue(result.items.isEmpty())
        assertEquals(ExclusionReason.NOT_DUE, reasonOf(result, "soon"))
    }

    @Test
    fun `显式开启后10分钟内的短期卡可提前`() {
        val inside = card("inside", step = 1, due = now + 5 * 60_000, lastReview = now - 60_000)
        val outside = card("outside", step = 1, due = now + 15 * 60_000, lastReview = now - 60_000)
        val result = plan(inside, outside, allowEarly = true)
        assertEquals(listOf("inside"), result.items.map { it.card.cardId })
        assertEquals(ExclusionReason.NOT_DUE, reasonOf(result, "outside"))
    }

    @Test
    fun `提前复习不得作用于长期卡`() {
        val review = card("review", state = FsrsState.REVIEW, step = null, due = now + 60_000, lastReview = now - 86_400_000)
        val result = plan(review, allowEarly = true)
        assertTrue("长期卡不得被提前复习", result.items.isEmpty())
        assertEquals(ExclusionReason.NOT_DUE, reasonOf(result, "review"))
    }

    // ------------------------------------------------------------------ 排除条件

    @Test
    fun `听音卡没有可播放音频时排除为AUDIO_UNAVAILABLE`() {
        val audio = card(
            "audio-no-file",
            direction = CardDirection.AUDIO_TO_MEANING,
            state = FsrsState.REVIEW,
            step = null,
            due = now - 1_000,
            lastReview = now - 86_400_000,
            playableAudio = false,
        )
        val result = plan(audio)
        assertTrue(result.items.isEmpty())
        assertEquals(ExclusionReason.AUDIO_UNAVAILABLE, reasonOf(result, "audio-no-file"))
    }

    @Test
    fun `有音频的听音卡正常入队`() {
        val audio = card(
            "audio-ok",
            direction = CardDirection.AUDIO_TO_MEANING,
            state = FsrsState.REVIEW,
            step = null,
            due = now - 1_000,
            lastReview = now - 86_400_000,
            playableAudio = true,
        )
        val result = plan(audio)
        assertEquals(1, result.items.size)
        assertEquals(QueueBucket.INTERVAL_DUE, result.items.single().bucket)
    }

    @Test
    fun `暂停与回收站卡片被排除`() {
        val paused = card("paused", state = FsrsState.REVIEW, step = null, due = now - 1_000, lastReview = now - 9_000_000, paused = true)
        val deleted = card("deleted", state = FsrsState.REVIEW, step = null, due = now - 1_000, lastReview = now - 9_000_000, senseDeleted = true)
        val result = plan(paused, deleted)
        assertEquals(ExclusionReason.PAUSED, reasonOf(result, "paused"))
        assertEquals(ExclusionReason.SENSE_DELETED, reasonOf(result, "deleted"))
        assertTrue(result.items.isEmpty())
    }

    @Test
    fun `从未评分的卡无论默认状态与due都进入新词义桶`() {
        // app 层 `toQueueCard` 把从未正式评分的卡映射成 state=LEARNING、step=0、lastReview=null、
        // due=0（早期实现是 Long.MAX_VALUE）。两种 due 都必须进新词义桶，而不是被当成短期到期或未到期。
        val dueZero = card("brand-new-zero", senseId = "s-0", lexemeId = "l-0", due = 0L)
        val dueMax = card("brand-new-max", senseId = "s-max", lexemeId = "l-max", due = Long.MAX_VALUE)

        val result = plan(dueZero, dueMax, quota = 20)

        assertEquals(
            "从未评分的卡必须进新词义桶，实际 ${result.items.map { "${it.card.cardId}:${it.bucket}" }}",
            listOf(QueueBucket.NEW_SENSE, QueueBucket.NEW_SENSE),
            result.items.map { it.bucket },
        )
    }
}
