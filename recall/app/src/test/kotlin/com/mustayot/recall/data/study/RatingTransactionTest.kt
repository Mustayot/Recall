package com.mustayot.recall.data.study

import android.app.Application
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.data.RateResult
import com.mustayot.recall.data.RateFaultPoint
import com.mustayot.recall.data.StudyRepository
import com.mustayot.recall.data.StudyRejection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
 * R07 评分事务。
 *
 * 核心仓储层必须强制校验：未翻面、当前展示身份、会话模式、会话版本、听音卡发音有效性，
 * 并且任何一环失败都要整笔回滚（`memory_states` / `review_events` / `daily_ledger` /
 * `sibling_exposure` 不留半条记录）。每种拒绝都有独立的异常类型，测试逐个断言类型。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RatingTransactionTest : StudyTestSupport() {

    @Test
    fun changingScopeKeepsSessionAndReplacesUnseenWords() = runBlocking {
        val a = newDeck("A").id
        val b = newDeck("B").id
        newSense(a, "apple", "苹果")
        newSense(a, "orange", "橙子")
        val pear = newSense(b, "pear", "梨")
        val first = study.startSession(StudyMode.FORMAL, setOf(a))
        rate(first.sessionId, first.presentation!!)
        val second = study.resumeSession(setOf(b))!!
        assertEquals(first.sessionId, second.sessionId)
        assertEquals(pear, second.presentation!!.senseId)
        assertEquals(second.presentation, study.resumeSession()?.presentation)
        rate(second.sessionId, second.presentation!!)
        assertEquals(2, study.homeMetrics(setOf(a)).introducedToday)
        assertEquals(1, study.homeMetrics(setOf(a)).newSensesAvailable)
        assertEquals(0, study.homeMetrics(setOf(b)).newSensesAvailable)
        assertEquals(2, db.memoryStateDao().count())
    }

    @Test
    fun siblingIsolationFollowsTheWordAcrossDecks() = runBlocking {
        val a = newDeck("A").id
        val b = newDeck("B").id
        val empty = newDeck("Empty").id
        newSense(a, "bank", "银行", "bank account", "银行｜____ account")
        newSense(b, "bank", "河岸", "river bank", "河岸｜river ____")
        val first = study.startSession(StudyMode.FORMAL, setOf(a))
        rate(first.sessionId, first.presentation!!)
        assertEquals(0, study.homeMetrics(setOf(b)).newSensesAvailable)
        assertNull(study.startSession(StudyMode.FORMAL, setOf(b)).presentation)
        assertEquals(0, study.homeMetrics(setOf(empty)).totalSenses)
    }

    @Test
    fun changingNewDeckKeepsDueLearningAndGlobalQuota() = runBlocking {
        val old = newDeck("旧词库").id
        val next = newDeck("自建词库").id
        newSense(old, "apple", "苹果")
        newSense(old, "orange", "橙子")
        val fresh = newSense(next, "pear", "梨")
        val first = study.startSession(StudyMode.FORMAL, setOf(old))
        val learned = first.presentation!!
        rate(first.sessionId, learned, Rating.AGAIN)
        val remaining = study.homeMetrics(setOf(old)).newQuotaRemaining
        time.set(t0 + 120_000L)
        val metrics = study.homeMetrics(setOf(next))
        assertEquals(1, metrics.dueLearning)
        assertEquals(1, metrics.newSensesAvailable)
        assertEquals(remaining, metrics.newQuotaRemaining)
        val changed = study.resumeSession(setOf(next))!!
        assertEquals(learned.cardId, changed.presentation!!.cardId)
        assertEquals(1, changed.presentation!!.cursor)
        assertEquals(3, changed.queueSize)
        rate(changed.sessionId, changed.presentation!!, Rating.GOOD)
        assertEquals(fresh, study.resumeSession(setOf(next))!!.presentation!!.senseId)
        assertEquals(remaining, study.homeMetrics(setOf(next)).newQuotaRemaining)
    }

    @Test
    fun emptyNewDeckStillReviewsUnfiledAndOtherDeckCards() = runBlocking {
        val scope = setOf(newDeck("空词库").id)
        val other = newDeck("其他词库").id
        val a = newSense(null, "apple", "苹果")
        val b = newSense(other, "orange", "橙子")
        newSense(other, "pear", "梨")
        seedDueReview(cardIdOf(a, CardDirection.EN_TO_ZH))
        seedDueReview(cardIdOf(b, CardDirection.EN_TO_ZH))
        val metrics = study.homeMetrics(scope)
        assertEquals(2, metrics.dueReviews)
        assertEquals(0, metrics.newSensesAvailable)
        assertEquals(2, study.startSession(StudyMode.FORMAL, scope).queueSize)
        assertNull(study.startPracticeSession(StudyMode.FREE_PRACTICE, scope).presentation)
    }


    @Test
    fun exhaustedNewQuotaDoesNotBlockOtherDeckReviews() = runBlocking {
        settings.update { it.copy(dailyNewSenseQuota = 1) }
        val old = newDeck("A").id
        val next = newDeck("B").id
        newSense(old, "apple", "苹果")
        newSense(next, "pear", "梨")
        val session = study.startSession(StudyMode.FORMAL, setOf(old))
        val card = session.presentation!!
        rate(session.sessionId, card, Rating.AGAIN)
        time.set(t0 + 120_000L)
        val scope = setOf(next)
        assertEquals(0, study.homeMetrics(scope).newSensesAvailable)
        val resumed = study.resumeSession(scope)!!
        assertEquals(card.cardId, resumed.presentation!!.cardId)
        rate(resumed.sessionId, resumed.presentation!!, Rating.GOOD)
        assertEquals(1, study.homeMetrics(scope).introducedToday)
        assertEquals(0, study.homeMetrics(scope).newQuotaRemaining)
    }

    private suspend fun assertNoFormalWrites() {
        assertEquals("不得写记忆状态", 0, db.memoryStateDao().count())
        assertEquals("不得写复习事件", 0, db.reviewEventDao().count())
        assertEquals("不得写账本", 0, db.ledgerDao().count())
        assertEquals("不得写隔离账本", 0, db.siblingDao().count())
    }

    // ------------------------------------------------------------------ 1. 未翻面

    @Test
    fun `未翻面评分被拒绝且不写任何数据`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val presentation = start.presentation!!

        val failure = outcomeOf {
            study.rate(
                sessionId = start.sessionId,
                presentationId = presentation.presentationId,
                cardId = presentation.cardId,
                rating = Rating.GOOD,
                expectedVersion = presentation.sessionVersion,
            )
        }
        assertTrue("未翻面必须抛 NotRevealed，实际 $failure", failure is StudyRejection.NotRevealed)
        assertNoFormalWrites()
    }

    // ------------------------------------------------------------------ 2. 过期 / 伪造展示

    @Test
    fun `伪造的展示ID被拒绝`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val revealed = reveal(start.sessionId, start.presentation!!)

        val failure = outcomeOf {
            study.rate(
                sessionId = start.sessionId,
                presentationId = "${revealed.presentationId}#forged",
                cardId = revealed.cardId,
                rating = Rating.GOOD,
                expectedVersion = revealed.sessionVersion,
            )
        }
        assertTrue("伪造展示 id 必须抛 StalePresentation，实际 $failure", failure is StudyRejection.StalePresentation)
        assertNoFormalWrites()
    }

    @Test
    fun `过期快照的展示ID被拒绝`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        newSense(deck.id, "banana", "香蕉")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        val applied = rate(start.sessionId, first, Rating.GOOD) as RateResult.Applied
        assertNotNull("评分后必须还有下一张卡", applied.next)

        // 上一张卡已经翻页：再用它的展示 id 评分必须被拒，而不是按当前版本写入。
        val failure = outcomeOf {
            study.rate(
                sessionId = start.sessionId,
                presentationId = first.presentationId,
                cardId = first.cardId,
                rating = Rating.GOOD,
                expectedVersion = applied.next!!.sessionVersion,
            )
        }
        assertTrue("过期展示必须抛 StalePresentation，实际 $failure", failure is StudyRejection.StalePresentation)
        assertEquals("有效事件只能一条", 1, db.reviewEventDao().count())
    }

    // ------------------------------------------------------------------ 3. 会话存在 / 结束 / 模式

    @Test
    fun `会话不存在时拒绝评分`() = runBlocking {
        val failure = outcomeOf {
            study.rate(
                sessionId = "no-such-session",
                presentationId = "p",
                cardId = "c",
                rating = Rating.GOOD,
                expectedVersion = 0L,
            )
        }
        assertTrue("必须抛 SessionNotFound，实际 $failure", failure is StudyRejection.SessionNotFound)
        assertNoFormalWrites()
    }

    @Test
    fun `会话已结束时拒绝评分`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val revealed = reveal(start.sessionId, start.presentation!!)
        study.endSession(start.sessionId)

        val failure = outcomeOf {
            study.rate(start.sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion)
        }
        assertTrue("必须抛 SessionEnded，实际 $failure", failure is StudyRejection.SessionEnded)
        assertNoFormalWrites()
    }

    @Test
    fun `正式会话不得走练习评分通道`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val presentation = start.presentation!!

        val failure = outcomeOf {
            study.ratePractice(
                start.sessionId,
                presentation.presentationId,
                presentation.cardId,
                Rating.GOOD,
                presentation.sessionVersion,
            )
        }
        assertTrue("必须抛 WrongSessionMode，实际 $failure", failure is StudyRejection.WrongSessionMode)
        assertEquals("不得写练习事件", 0, db.practiceEventDao().count())
        assertNoFormalWrites()
    }

    @Test
    fun `练习会话不得走正式评分通道`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        val practice = study.startPracticeSession(StudyMode.FREE_PRACTICE, setOf(deck.id))
        val presentation = practice.presentation!!

        val failure = outcomeOf {
            study.rate(
                practice.sessionId,
                presentation.presentationId,
                presentation.cardId,
                Rating.GOOD,
                presentation.sessionVersion,
            )
        }
        assertTrue("必须抛 WrongSessionMode，实际 $failure", failure is StudyRejection.WrongSessionMode)
        assertNoFormalWrites()
    }

    // ------------------------------------------------------------------ 4. 版本 / 并发

    @Test
    fun `旧版本评分被拒绝`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val revealed = reveal(start.sessionId, start.presentation!!)

        val failure = outcomeOf {
            study.rate(
                start.sessionId,
                revealed.presentationId,
                revealed.cardId,
                Rating.GOOD,
                revealed.sessionVersion + 1,
            )
        }
        assertTrue("必须抛 StaleVersion，实际 $failure", failure is StudyRejection.StaleVersion)
        assertNoFormalWrites()
    }

    @Test
    fun `并发两次评分只成功一次且另一次是显式拒绝`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        newSense(deck.id, "banana", "香蕉")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val revealed = reveal(start.sessionId, start.presentation!!)

        val results = listOf(
            async(Dispatchers.IO) {
                runCatching {
                    study.rate(start.sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion)
                }
            },
            async(Dispatchers.IO) {
                runCatching {
                    study.rate(start.sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion)
                }
            },
        ).awaitAll()

        assertEquals("只允许一次生效，实际 $results", 1, results.count { it.getOrNull() is RateResult.Applied })
        val rejected = results.filterNot { it.getOrNull() is RateResult.Applied }
        assertTrue(
            "另一次必须是 StaleVersion / DuplicateRating / StalePresentation，实际 $rejected",
            rejected.any { result ->
                result.exceptionOrNull().let {
                    it is StudyRejection.StaleVersion ||
                        it is StudyRejection.DuplicateRating ||
                        it is StudyRejection.StalePresentation
                }
            },
        )
        assertEquals("复习事件只能 1 条", 1, db.reviewEventDao().count())
    }

    // ------------------------------------------------------------------ 5. 重复评分

    @Test
    fun `同一展示第二次评分被显式拒绝`() = runBlocking {
        val senseId = newSense(null, "apple", "苹果")
        val cardId = cardIdOf(senseId, CardDirection.EN_TO_ZH)
        val presentationId = "dup|2026-03-10|0|$cardId"
        val sessionId = insertSession(
            queue = listOf(cardId),
            currentCardId = cardId,
            currentPresentationId = presentationId,
            revealed = true,
        )
        val first = study.rate(sessionId, presentationId, cardId, Rating.GOOD, 0L)
        assertTrue("第一次评分应成功，实际 $first", first is RateResult.Applied)

        // 模拟真实竞态：会话仍指向同一展示，而事件已经写过一条。
        val session = db.sessionDao().byId(sessionId)!!
        db.sessionDao().update(
            session.copy(
                currentPresentationCardId = cardId,
                currentPresentationId = presentationId,
                revealed = true,
            ),
        )
        val failure = outcomeOf {
            study.rate(sessionId, presentationId, cardId, Rating.GOOD, session.version)
        }
        assertTrue("必须抛 DuplicateRating，实际 $failure", failure is StudyRejection.DuplicateRating)
        assertEquals("复习事件仍只有 1 条", 1, db.reviewEventDao().count())
    }

    // ------------------------------------------------------------------ 6. 听音卡有效性

    @Test
    fun `听音卡发音失效时拒绝评分`() = runBlocking {
        val senseId = newSense(null, "apple", "苹果")
        val audioCardId = cardIdOf(senseId, CardDirection.AUDIO_TO_MEANING)
        facts.set(audioCardId, FakePronunciationFactsProvider.usableRecording())
        val sessionId = insertSession(queue = listOf(audioCardId))

        val presentation = study.currentPresentation(sessionId)
        assertNotNull("可用时应能出听音卡", presentation)
        val revealed = reveal(sessionId, presentation!!)
        assertEquals(CardDirection.AUDIO_TO_MEANING, revealed.direction)

        // 快照之后音频被清理/下载失败：评分必须再核一次。
        facts.remove(audioCardId)

        val failure = outcomeOf {
            study.rate(sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion)
        }
        assertTrue("必须抛 AudioUnavailable，实际 $failure", failure is StudyRejection.AudioUnavailable)
        assertNoFormalWrites()
    }

    // ------------------------------------------------------------------ 7. 异常回滚

    @Test
    fun `事务内异常时所有正式数据完整回滚`() = runBlocking {
        val failing = StudyRepository(
            db,
            settings,
            time,
            pronunciationFacts = facts,
            rateFaultInjector = { point ->
                if (point == RateFaultPoint.AFTER_SIBLING) throw IllegalStateException("注入：账本已写、事件未写")
            },
        )
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        val start = failing.startSession(StudyMode.FORMAL, setOf(deck.id))
        val revealed = failing.reveal(start.sessionId, start.presentation!!.sessionVersion)!!

        val failure = outcomeOf {
            failing.rate(start.sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion)
        }
        assertTrue("注入的异常必须穿透出来，实际 $failure", failure is IllegalStateException)

        assertNoFormalWrites()
        val session = db.sessionDao().byId(start.sessionId)!!
        assertEquals("会话游标不得前进", 0, session.queueCursor)
        assertEquals("会话版本不得变化", revealed.sessionVersion, session.version)
        assertEquals("当前展示必须保持不变", revealed.cardId, session.currentPresentationCardId)
        assertNull("记忆状态必须回滚", db.memoryStateDao().byCard(revealed.cardId))
    }

    @Test
    fun `记忆状态写入后异常也必须回滚`() = runBlocking {
        val failing = StudyRepository(
            db,
            settings,
            time,
            pronunciationFacts = facts,
            rateFaultInjector = { point ->
                if (point == RateFaultPoint.AFTER_MEMORY_STATE) throw IllegalStateException("注入：只写了记忆状态")
            },
        )
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        val start = failing.startSession(StudyMode.FORMAL, setOf(deck.id))
        val revealed = failing.reveal(start.sessionId, start.presentation!!.sessionVersion)!!

        val failure = outcomeOf {
            failing.rate(start.sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion)
        }
        assertTrue("注入的异常必须穿透出来，实际 $failure", failure is IllegalStateException)

        assertEquals("memory_states 必须回滚", 0, db.memoryStateDao().count())
        assertNoFormalWrites()
    }
}
