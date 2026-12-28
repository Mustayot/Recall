package com.mustayot.recall.data.study

import android.app.Application
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.data.SenseDraft
import com.mustayot.recall.data.EditIntent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R06 队列侧的主动回忆与歧义消除。
 *
 * 整改前：示例词库把答案直接写进提示（英译中提示里带中文答案），多义词没语境也照样出卡。
 * 现在：每张要出的卡都过 `PromptPolicy`，`blocksCard` 的卡不进正式队列，并集中到
 * `StudyRepository.pendingPromptFixes()` 这张「待修正」清单里；修好提示后自动放行。
 *
 * 示例词库的自检在 [SampleDeckPromptTest]。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PromptSafetyQueueTest : StudyTestSupport() {

    @Test
    fun `英译中提示泄露中文答案的卡不进队列并进入待修正清单`() = runBlocking {
        val deck = newDeck()
        // 提示里直接写了「放弃、抛弃」，正是中文目标答案 —— 学生不用回忆。
        val senseId = newSense(
            deckId = deck.id,
            word = "abandon",
            meaningZh = "放弃；抛弃",
            promptEnToZh = "动词：放弃、抛弃",
        )
        val enCardId = cardIdOf(senseId, CardDirection.EN_TO_ZH)
        val zhCardId = cardIdOf(senseId, CardDirection.ZH_TO_EN)

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val queue = queueIds(start.sessionId)

        assertTrue("泄露答案的英译中卡不得进入队列", enCardId !in queue)
        assertTrue("合规的中译英卡仍应出卡", zhCardId in queue)
        assertEquals("必须如实统计被提示判定拦下的卡", 1, start.promptBlockedCount)
        assertEquals(
            "统计口径必须与排除明细一致",
            start.promptBlockedCount,
            start.excludedByReason["prompt_unsafe"],
        )

        val fixes = study.pendingPromptFixes()
        val fix = fixes.single { it.cardId == enCardId }
        assertEquals(com.mustayot.recall.core.recall.PromptSafetyVerdict.LEAKS_ZH_ANSWER, fix.verdict)
        assertEquals(CardDirection.EN_TO_ZH, fix.direction)
        assertEquals("动词：放弃、抛弃", fix.prompt)
        assertEquals("abandon", fix.word)
        assertTrue("必须给出可读原因", !fix.reason.isNullOrBlank())
    }

    @Test
    fun `中译英提示泄露目标英文的卡不进队列`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(
            deckId = deck.id,
            word = "abandon",
            meaningZh = "放弃",
            promptZhToEn = "abandon 表示放弃",
        )
        val enCardId = cardIdOf(senseId, CardDirection.EN_TO_ZH)
        val zhCardId = cardIdOf(senseId, CardDirection.ZH_TO_EN)

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val queue = queueIds(start.sessionId)

        assertTrue("中译英提示里出现了目标英文，不得出卡", zhCardId !in queue)
        assertTrue("英译中卡（无提示、单义词）应正常出卡", enCardId in queue)

        val fix = study.pendingPromptFixes().single()
        assertEquals(CardDirection.ZH_TO_EN, fix.direction)
        assertEquals(com.mustayot.recall.core.recall.PromptSafetyVerdict.LEAKS_EN_ANSWER, fix.verdict)
    }

    @Test
    fun `多义词没给消歧语境时两个方向的卡都被拦下`() = runBlocking {
        val deck = newDeck()
        // 同一个词形的两个词义（银行 / 河岸），一个提示都没写 —— 出卡只能靠猜。
        val bankMoney = newSense(deck.id, "bank", "银行")
        val bankRiver = newSense(deck.id, "bank", "河岸")

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))

        assertEquals("队列里不该有任何一张 bank 的卡", 0, start.queueSize)
        assertNull("没有合规卡时不应有当前卡", start.presentation)
        assertEquals(
            "两个词义 × 两个文字方向 = 4 张卡必须全部被拦下",
            4,
            start.promptBlockedCount,
        )
        val fixes = study.pendingPromptFixes()
        assertEquals(4, fixes.size)
        assertTrue(
            "全部应为「多义词缺消歧语境」，实际 ${fixes.map { it.verdict }}",
            fixes.all {
                it.verdict == com.mustayot.recall.core.recall.PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS
            },
        )
        assertEquals(
            "清单必须覆盖两个词义",
            setOf(bankMoney, bankRiver),
            fixes.map { it.senseId }.toSet(),
        )
    }

    @Test
    fun `提示是笼统占位语时按无效语境拦下`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(
            deckId = deck.id,
            word = "abandon",
            meaningZh = "放弃",
            promptEnToZh = "根据语境选择",
        )
        val enCardId = cardIdOf(senseId, CardDirection.EN_TO_ZH)

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))

        assertTrue("占位提示不算消歧语境", enCardId !in queueIds(start.sessionId))
        val fix = study.pendingPromptFixes().single()
        assertEquals(
            com.mustayot.recall.core.recall.PromptSafetyVerdict.CONTEXT_TOO_GENERIC,
            fix.verdict,
        )
    }

    @Test
    fun `补齐消歧语境后卡片重新放行且清单清空`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(deck.id, "bank", "银行")

        // 先制造「多义词 + 空提示」：第二个词义让词形变成多义。
        val second = newSense(deck.id, "bank", "河岸")
        val blocked = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        assertEquals("初始状态必须被拦下", 0, blocked.queueSize)
        assertTrue(study.pendingPromptFixes().isNotEmpty())

        // 修好两个词义的提示（真正能消歧的语境）。
        catalog.updateSense(
            senseId,
            SenseDraft(
                word = "bank",
                meaningZh = "银行",
                promptEnToZh = "存钱、取钱、办理贷款的机构",
                promptZhToEn = "存钱取钱、办理贷款的机构",
                ipaUs = "/bæŋk/",
            ),
            EditIntent.CORRECTION,
        )
        catalog.updateSense(
            second,
            SenseDraft(
                word = "bank",
                meaningZh = "河岸",
                promptEnToZh = "河水与陆地相接的斜坡",
                promptZhToEn = "河水与陆地相接的斜坡",
                ipaUs = "/bæŋk/",
            ),
            EditIntent.CORRECTION,
        )

        val fixed = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        assertTrue("修好提示后必须重新出卡", fixed.queueSize > 0)
        assertEquals("清单必须清空", 0, study.pendingPromptFixes().size)
        assertNotNull("必须有当前卡", fixed.presentation)
        assertEquals(CardDirection.EN_TO_ZH, fixed.presentation!!.direction)
    }

    @Test
    fun `提示合规的卡片不会出现在待修正清单`() = runBlocking {
        val deck = newDeck()
        newSense(
            deckId = deck.id,
            word = "abandon",
            meaningZh = "放弃",
            promptEnToZh = "动词：不再继续做某事，或把某物留在身后",
            promptZhToEn = "不再继续做某事；把东西留在身后",
        )

        assertEquals("合规提示不该进清单", 0, study.pendingPromptFixes().size)
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        assertEquals("合规卡必须能出卡", 1, start.queueSize)
    }

    @Test
    fun `被拦下的卡必须同时记入排除明细且两条统计口径一致`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "bank", "银行")
        newSense(deck.id, "bank", "河岸")

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))

        assertEquals("两个词义 × 两个文字方向", 4, start.promptBlockedCount)
        assertEquals(
            "promptBlockedCount 必须等于排除明细里的 prompt_unsafe 条数",
            start.promptBlockedCount,
            start.excludedByReason["prompt_unsafe"],
        )
        assertEquals(
            "排除明细的各项之和必须等于 excludedCount",
            start.excludedCount,
            start.excludedByReason.values.sum(),
        )
    }
}
