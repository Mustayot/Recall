package com.mustayot.recall.data.study

import android.app.Application
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.data.StudyRepository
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
 * R04 听音卡准入。
 *
 * 整改前：队列与评分事务各自用 `settings.audioCardsEnabled` / `media_assets` 条数判断「能不能放音」，
 * 于是「有文件但格式坏」「有文件但口音不对」「异音同形词的录音念的是另一个读音」都会被当成可播放，
 * 听音卡被塞进正式队列。
 *
 * 现在：队列快照、当前卡、评分事务一律走 `PronunciationFactsProvider` + `PronunciationPolicy`，
 * 并且**一次批量**取事实（禁止逐卡 N+1）。不允许的听音卡直接从快照里排除，跳过不记分。
 *
 * 注意：全新词义在每个学习日只会出一张卡（规划器的 distinctBySense），所以这里先用
 * [StudyTestSupport.seedDueReview] 把听音卡种成「已到期复习」——这样它本来就在候选队列里，
 * 「被排除」的断言才有意义（否则不管有没有准入逻辑它都不在）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AudioAdmissionTest : StudyTestSupport() {

    private suspend fun audioCardOf(senseId: String): String =
        cardIdOf(senseId, CardDirection.AUDIO_TO_MEANING)

    @Test
    fun audioRevalidationStopsAtTheFirstUsableBatchAndChecksAgainAfterChanges() = runBlocking {
        val first = audioCardOf(newSense(null, "first"))
        val blocked = audioCardOf(newSense(null, "blocked"))
        val last = audioCardOf(newSense(null, "last"))
        val batch = StudyRepository.CARD_ID_QUERY_BATCH
        val id = insertSession(listOf(first) + List(batch * 2) { blocked } + last)
        facts.set(first, FakePronunciationFactsProvider.usableRecording())
        facts.set(last, FakePronunciationFactsProvider.usableRecording())
        facts.resetCalls()
        assertEquals(first, study.currentPresentation(id)!!.cardId)
        assertEquals(setOf(first, blocked), facts.calls.single().toSet())
        facts.remove(first)
        facts.resetCalls()
        val next = study.currentPresentation(id)!!
        assertEquals(last, next.cardId)
        assertEquals(2 * batch + 1, next.cursor)
        assertEquals(setOf(first, blocked, last), facts.calls.flatten().toSet())
        assertEquals(0, db.reviewEventDao().count())
    }

    @Test
    fun `美式真人录音可用时听音卡进入队列快照`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(deck.id, "apple", "苹果")
        val audioCardId = audioCardOf(senseId)
        facts.set(audioCardId, FakePronunciationFactsProvider.usableRecording())
        seedDueReview(audioCardId)

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val queue = queueIds(start.sessionId)

        assertTrue("可用的听音卡必须进入队列快照，实际 $queue", audioCardId in queue)
        assertEquals("没有听音卡应当被排除", 0, start.audioExcludedCount)
        assertNotNull("必须能出卡", start.presentation)
        val first = start.presentation!!
        assertEquals("到期的听音卡排在全新卡之前", CardDirection.AUDIO_TO_MEANING, first.direction)
        assertTrue("发音按钮应可用", first.audioAvailable)
        assertEquals("真人录音必须如实标注来源", "recording", first.audioSourceKind)
        assertNull("可用时不该有原因文案", first.audioReason)
        assertTrue("听音卡准入结论必须为真", first.listeningAllowed)
    }

    @Test
    fun `既无录音也无TTS的听音卡被排除且计入排除数`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(deck.id, "apple", "苹果")
        val audioCardId = audioCardOf(senseId)
        val enCardId = cardIdOf(senseId, CardDirection.EN_TO_ZH)
        facts.set(audioCardId, FakePronunciationFactsProvider.nothing())
        seedDueReview(audioCardId)

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val queue = queueIds(start.sessionId)

        assertTrue("没有可播放音频的听音卡不得进入队列", audioCardId !in queue)
        assertEquals("必须如实统计被排除的听音卡", 1, start.audioExcludedCount)
        assertEquals(
            "排除明细必须能对上（AudioUnavailable 走规划器的 AUDIO_UNAVAILABLE）",
            1,
            start.excludedByReason["audio_unavailable"],
        )
        assertTrue("同一词义的文字卡仍应正常出卡", enCardId in queue)
    }

    @Test
    fun `录音格式未验证的听音卡被排除`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(deck.id, "apple", "苹果")
        val audioCardId = audioCardOf(senseId)
        facts.set(audioCardId, FakePronunciationFactsProvider.unverifiedFormat())
        seedDueReview(audioCardId)

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))

        assertTrue("格式/可解码性没验过的录音不得当作可播放", audioCardId !in queueIds(start.sessionId))
        assertEquals(1, start.audioExcludedCount)
    }

    @Test
    fun `录音口音非美式时不静默降级并排除听音卡`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(deck.id, "apple", "苹果")
        val audioCardId = audioCardOf(senseId)
        facts.set(audioCardId, FakePronunciationFactsProvider.nonAmericanAccent())
        seedDueReview(audioCardId)

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))

        assertTrue("口音不是 en-US 时不许静默使用", audioCardId !in queueIds(start.sessionId))
        assertEquals(1, start.audioExcludedCount)
    }

    @Test
    fun `异音同形词读音未确认时禁止听音卡且不用TTS顶替`() = runBlocking {
        val deck = newDeck()
        // read 的两种读音共用同一个词形：听音卡必须能确认「念的是哪个 read」，
        // 未确认时连 TTS 也不许顶替（读音歧义不是音质问题）。
        val senseId = newSense(deck.id, "read", "阅读（过去式）")
        val audioCardId = audioCardOf(senseId)
        facts.set(audioCardId, FakePronunciationFactsProvider.ambiguousReadingUnconfirmed())
        seedDueReview(audioCardId)

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))

        assertTrue("读音未确认的异音同形词不得进听音队列", audioCardId !in queueIds(start.sessionId))
        assertEquals(1, start.audioExcludedCount)
    }

    @Test
    fun `同音词组的听音卡被排除`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(deck.id, "right", "正确的")
        val audioCardId = audioCardOf(senseId)
        facts.set(audioCardId, FakePronunciationFactsProvider.homophoneGroup())
        seedDueReview(audioCardId)

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))

        assertTrue("同音词组无法靠读音区分，听音卡必须禁用", audioCardId !in queueIds(start.sessionId))
        assertEquals(1, start.audioExcludedCount)
    }

    @Test
    fun `只有经验证TTS时听音卡可用并如实标注来源`() = runBlocking {
        val senseId = newSense(null, "apple", "苹果")
        val audioCardId = audioCardOf(senseId)
        facts.set(audioCardId, FakePronunciationFactsProvider.verifiedTts())
        val sessionId = insertSession(queue = listOf(audioCardId))

        val presentation = study.currentPresentation(sessionId)

        assertNotNull("有回读校验通过的 TTS 时听音卡可用", presentation)
        presentation!!
        assertEquals(CardDirection.AUDIO_TO_MEANING, presentation.direction)
        assertTrue("发音按钮应可用", presentation.audioAvailable)
        assertEquals("来源必须如实标为 TTS，不许冒充录音", "tts", presentation.audioSourceKind)
        assertTrue("TTS 准入即听音卡准入", presentation.listeningAllowed)
    }

    @Test
    fun `批量取发音事实只查一次且一次包含全部听音卡`() = runBlocking {
        val audioCards = (1..3).map { i ->
            val senseId = newSense(null, "word$i", "释义$i")
            audioCardOf(senseId).also { facts.set(it, FakePronunciationFactsProvider.usableRecording()) }
        }
        val sessionId = insertSession(queue = audioCards)
        facts.resetCalls()

        val presentation = study.currentPresentation(sessionId)

        assertEquals("必须整批查一次，不能逐卡查", 1, facts.callCount)
        assertTrue(
            "一次调用里必须包含队列里全部听音卡，实际 ${facts.calls}",
            facts.calls.single().containsAll(audioCards),
        )
        assertNotNull(presentation)
    }

    @Test
    fun `快照过期后不可用的听音卡被跳过且不记分`() = runBlocking {
        val senseId = newSense(null, "apple", "苹果")
        val audioCardId = audioCardOf(senseId)
        // 规划时可用，进入学习后音频被清理：事实来源不再返回该卡的事实。
        facts.set(audioCardId, FakePronunciationFactsProvider.usableRecording())
        val sessionId = insertSession(queue = listOf(audioCardId))
        facts.remove(audioCardId)

        val presentation = study.currentPresentation(sessionId)

        assertNull("不可用的听音卡不得作为当前卡出现", presentation)
        assertEquals("游标必须越过这张卡", 1, study.sessionSnapshot(sessionId)!!.queueCursor)
        assertEquals("跳过不记分：不得写复习事件", 0, db.reviewEventDao().count())
        assertEquals("跳过不记分：不得写练习事件", 0, db.practiceEventDao().count())
        assertEquals("跳过不记分：不得写记忆状态", 0, db.memoryStateDao().count())
        assertEquals("跳过不记分：不得扣配额", 0, db.ledgerDao().count())
    }

    @Test
    fun `会话恢复时不会出现不可用的听音卡`() = runBlocking {
        val senseId = newSense(null, "apple", "苹果")
        val audioCardId = audioCardOf(senseId)
        facts.set(audioCardId, FakePronunciationFactsProvider.usableRecording())
        val sessionId = insertSession(queue = listOf(audioCardId))
        facts.set(audioCardId, FakePronunciationFactsProvider.unverifiedFormat())

        val resumed = study.resumeSession()

        assertNotNull("必须能恢复会话", resumed)
        assertNull("恢复时不得把录音不可用的听音卡重新放出来", resumed!!.presentation)
        assertEquals(1, study.sessionSnapshot(sessionId)!!.queueCursor)
    }
}
