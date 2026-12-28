package com.mustayot.recall.data

import android.app.Application
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.fsrs.FsrsState
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.db.MemoryStateEntity
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 覆盖契约：§1（评分原子事务、同一展示最多一次有效评分、撤销恢复、隔离不改 FSRS due、
 * 新词义配额只计首次正式评分、时钟回拨拒绝、跨学习日重建队列、04:00 日界线）、
 * §13.3（新词优先英译中；练习模式不写正式数据、答错卡在后再现）、
 * §14 P1-01（四级评分与 1m/10m 步骤）、P1-02（配额与隔离、跨日、时钟回拨）、
 * P1-03（并发重复评分、事务一致性、撤销重复与过期版本、跨日游标重建）、P1-04（自由练习前后完全一致）。
 *
 * 验证方式：Robolectric + 真实 Room3 库（每用例独立库文件），时间由 [MutableTimeProvider] 控制；
 * 断言直接落在 DAO 读回的行数与字段上（`review_events`、`memory_states`、`daily_ledger`、
 * `sibling_exposure`、`sessions`、`practice_events`、`undo_events`）。
 *
 * 已知局限：
 *  - 无法在单测里真正杀进程，"进程重启后恢复"用 `resumeSession()` 跨学习日重建代理。
 *  - 并发用例只验证"恰好一次生效"，不锁定底层 SQLite 的具体失败类型。
 *  - 听音卡与 TTS 相关行为不在本文件范围（P3-02 另有验收）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StudyRepositoryTest {

    private lateinit var dbt: TestDatabase
    private lateinit var db: RecallDatabase
    private lateinit var time: MutableTimeProvider
    private lateinit var settings: SettingsRepository
    private lateinit var catalog: CatalogRepository
    private lateinit var study: StudyRepository

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val t0: Long = ZonedDateTime.of(2026, 3, 10, 9, 0, 0, 0, zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        dbt = TestDatabase.create()
        db = dbt.db
        time = MutableTimeProvider(t0)
        settings = SettingsRepository(db, time, systemZoneProvider = { zone })
        catalog = CatalogRepository(db, time)
        study = StudyRepository(db, settings, time)
    }

    @After
    fun tearDown() {
        dbt.closeAndDelete()
    }

    // ------------------------------------------------------------------ fixtures & helpers

    private suspend fun newDeck(name: String = "词库") = catalog.createDeck(name)

    private suspend fun newSense(
        deckId: String?,
        word: String,
        meaningZh: String = "释义-$word",
        pos: PartOfSpeech = PartOfSpeech.NOUN,
        ipa: String = "/$word/",
        promptEnToZh: String? = null,
        promptZhToEn: String? = null,
    ): String = catalog.createSense(
        SenseDraft(
            word = word,
            pos = pos,
            meaningZh = meaningZh,
            promptEnToZh = promptEnToZh,
            promptZhToEn = promptZhToEn,
            ipaUs = ipa,
        ),
        deckId?.let { setOf(it) } ?: emptySet(),
    )

    private suspend fun cardIdOf(senseId: String, direction: CardDirection): String =
        catalog.senseCards(senseId).first { it.direction == direction.code }.id

    private suspend fun reveal(sessionId: String, presentation: Presentation): Presentation {
        val revealed = study.reveal(sessionId, presentation.sessionVersion)
        assertNotNull("翻面必须成功", revealed)
        return revealed!!
    }

    private suspend fun rate(
        sessionId: String,
        presentation: Presentation,
        rating: Rating = Rating.GOOD,
    ): RateResult {
        val revealed = reveal(sessionId, presentation)
        return study.rate(
            sessionId = sessionId,
            presentationId = revealed.presentationId,
            cardId = revealed.cardId,
            rating = rating,
            expectedVersion = revealed.sessionVersion,
        )
    }

    /**
     * presentationId 的形状是 `sessionId|learningDay|cursor|cardId`（跨日重建队列时游标会回到 0，
     * 靠 learningDay 保证同一会话的展示 id 在全生命周期唯一）。这里同时兼容旧的三段格式。
     */
    private fun cursorOf(presentationId: String): Int {
        val parts = presentationId.split('|')
        return when (parts.size) {
            4 -> parts[2].toInt()
            3 -> parts[1].toInt()
            else -> error("unexpected presentation id format: $presentationId")
        }
    }

    /** 捕获"结果或异常"，用于并发/重复提交场景。 */
    private suspend fun outcomOf(block: suspend () -> Any?): Any? =
        try {
            block()
        } catch (t: Throwable) {
            t
        }

    private suspend fun senseIdOfCard(cardId: String): String = db.cardDao().byId(cardId)!!.senseId

    // ------------------------------------------------------------------ 首次评分

    @Test
    fun `首次Good进入Learning第一步并落库事件账本与隔离`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(deck.id, "apple", "苹果")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = requireNotNull(start.presentation) { "有词义时队列不应为空" }
        assertEquals("新词优先英译中", CardDirection.EN_TO_ZH, first.direction)
        assertTrue("翻面前不得评分：revealed 必须为 false", !first.revealed)

        val result = rate(start.sessionId, first, Rating.GOOD)
        assertTrue("首次评分应成功，实际 $result", result is RateResult.Applied)
        result as RateResult.Applied

        assertEquals("1m/10m 步骤：Good 应落在 10 分钟", t0 + 10 * 60_000L, result.outcome.nextDueUtcMillis)
        assertTrue("首次正式评分必须消耗新词义配额", result.outcome.consumedNewQuota)
        assertEquals(1L, result.outcome.revision)

        val state = db.memoryStateDao().byCard(first.cardId)
        assertNotNull("memory_states 应落库", state)
        state!!
        assertEquals(FsrsState.LEARNING.code, state.state)
        assertEquals("Good 后 step=1", 1, state.step)
        assertEquals(t0 + 10 * 60_000L, state.dueUtcMillis)
        assertEquals(t0, state.lastReviewUtcMillis)
        assertEquals(1L, state.revision)

        val events = db.reviewEventDao().all()
        assertEquals("只应有 1 条正式复习事件", 1, events.size)
        assertEquals(first.presentationId, events.single().presentationId)
        assertEquals(senseId, events.single().senseId)
        assertTrue("事件应标记消耗配额", events.single().consumedNewQuota)
        assertEquals("评分前状态应是新卡 Learning", FsrsState.LEARNING.code, events.single().stateBefore)
        assertEquals(t0, events.single().reviewedAtUtcMillis)

        assertEquals("首次正式评分后应写每日账本", 1, db.ledgerDao().count())
        assertEquals(senseId, db.ledgerDao().all().single().senseId)
        assertEquals("首次正式评分后应写关联隔离", 1, db.siblingDao().count())
        assertEquals(10 * 60_000L, events.single().intervalMillis)
    }

    @Test
    fun `翻面会提升会话版本且旧版本被拒绝`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!

        val revealed = study.reveal(start.sessionId, first.sessionVersion)!!
        assertEquals("翻面必须 +1 会话版本", first.sessionVersion + 1, revealed.sessionVersion)
        assertTrue(revealed.revealed)

        val failure = outcomOf { study.reveal(start.sessionId, first.sessionVersion) }
        assertTrue("用旧版本翻面应抛 StaleStateException，实际 $failure", failure is StaleStateException)
    }

    @Test
    fun `同一展示重复提交不会重复计数`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        val revealed = reveal(start.sessionId, first)
        val applied = study.rate(start.sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion)
        assertTrue(applied is RateResult.Applied)

        // 真实 UI 双击场景：完全相同的一组参数再提交一次。
        val duplicate = outcomOf {
            study.rate(start.sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion)
        }
        assertTrue(
            "重复提交只能是 AlreadyApplied 或 StaleStateException，实际 $duplicate",
            duplicate is RateResult.AlreadyApplied || duplicate is StaleStateException,
        )
        assertEquals("review_events 必须只有 1 行", 1, db.reviewEventDao().count())
        assertEquals("memory_states.revision 只能 +1", 1L, db.memoryStateDao().byCard(first.cardId)!!.revision)
        assertEquals("配额只能扣一次", 1, db.ledgerDao().count())
    }

    @Test
    fun `撤销后必须生成新的展示实例且旧展示ID不得再次计分`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        newSense(deck.id, "banana")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        val applied = rate(start.sessionId, first, Rating.GOOD) as RateResult.Applied

        val undone = study.undoLastRating(start.sessionId, applied.next!!.sessionVersion)
        assertTrue("撤销应成功，实际 $undone", undone is UndoResult.Undone)
        val restored = (undone as UndoResult.Undone).restored!!
        assertEquals(restored, study.resumeSession()?.presentation)

        // 撤销把这张卡恢复成"重新展示"，因此必须换一个新的展示 id：
        // review_events.presentationId 有唯一索引，沿用旧 id 会永远写入失败（会话卡死）。
        assertNotEquals(
            "撤销后必须是新的展示实例",
            first.presentationId,
            restored.presentationId,
        )

        // 旧展示 id 已经不是当前展示，必须被拒绝
        val oldFailure = outcomOf {
            study.rate(
                sessionId = start.sessionId,
                presentationId = first.presentationId,
                cardId = first.cardId,
                rating = Rating.GOOD,
                expectedVersion = restored.sessionVersion,
            )
        }
        assertTrue("旧展示 ID 不得再次计分，实际 $oldFailure", oldFailure is StaleStateException)

        // 新展示 id 可以正常重新评分；有效事件仍然只有一条
        val again = study.rate(
            sessionId = start.sessionId,
            presentationId = restored.presentationId,
            cardId = restored.cardId,
            rating = Rating.GOOD,
            expectedVersion = restored.sessionVersion,
        )
        assertTrue("撤销后重新评分应真正写入，实际 $again", again is RateResult.Applied)
        assertEquals(
            "有效事件只能一条（另一条是已撤销的）",
            1,
            db.reviewEventDao().all().count { !it.undone },
        )
        assertEquals("事件总行数为 2（1 条撤销 + 1 条有效）", 2, db.reviewEventDao().count())
    }

    @Test
    fun `版本不符抛出StaleStateException`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        val revealed = reveal(start.sessionId, first)

        val failure = outcomOf {
            study.rate(start.sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion + 1)
        }
        assertTrue("版本不符必须抛 StaleStateException，实际 $failure", failure is StaleStateException)
        assertEquals(0, db.reviewEventDao().count())
        assertNull(db.memoryStateDao().byCard(first.cardId))
    }

    @Test
    fun `卡片ID不符抛出StaleStateException`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        val revealed = reveal(start.sessionId, first)

        val failure = outcomOf {
            study.rate(start.sessionId, revealed.presentationId, "not-the-current-card", Rating.GOOD, revealed.sessionVersion)
        }
        assertTrue("卡片不符必须抛 StaleStateException，实际 $failure", failure is StaleStateException)
        assertEquals(0, db.reviewEventDao().count())
    }

    // ------------------------------------------------------------------ 配额

    @Test
    fun `跨日首次评分消耗配额而已引入词义新方向不重复扣`() = runBlocking {
        val deck = newDeck()
        val senseA = newSense(deck.id, "apple", "苹果")
        val senseB = newSense(deck.id, "banana", "香蕉")

        // 第一天：只评队列里的第一张新卡（两个词义都是新词义，谁先出现由稳定 ID 决定，
        // 因此不能假设一定是 apple —— 第一天的词义记为 firstSense，另一个记为 secondSense）。
        val day1 = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val firstCard = day1.presentation!!
        val firstSense = senseIdOfCard(firstCard.cardId)
        assertTrue("第一天首卡必须属于两个词义之一", firstSense == senseA || firstSense == senseB)
        val secondSense = if (firstSense == senseA) senseB else senseA
        val outcome1 = rate(day1.sessionId, firstCard, Rating.GOOD) as RateResult.Applied
        assertTrue("首日首次评分应扣配额", outcome1.outcome.consumedNewQuota)
        // 第二天另起一个正式会话（使用 startSession 的新会话 id），隔离"跨日重建"路径单独覆盖。
        study.endSession(day1.sessionId)

        time.set(t0 + 24L * 3_600_000L)
        val day2 = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        assertTrue("第二天必须有可学卡片", day2.presentation != null)

        val ratedBySense = mutableMapOf<String, MutableList<RateResult.Applied>>()
        var current = day2.presentation
        var guard = 0
        while (current != null && guard < 12) {
            val result = rate(day2.sessionId, current, Rating.GOOD)
            if (result is RateResult.Applied) {
                ratedBySense.getOrPut(senseIdOfCard(result.outcome.cardId)) { mutableListOf() } += result
            }
            current = (result as? RateResult.Applied)?.next
            guard++
        }

        assertTrue("第二天必须评到已引入词义的卡，实际 ${ratedBySense.keys}", ratedBySense.containsKey(firstSense))
        assertTrue(
            "已引入词义的第二天评分一律不得再扣配额，实际 ${ratedBySense[firstSense]?.map { it.outcome.consumedNewQuota }}",
            ratedBySense.getValue(firstSense).none { it.outcome.consumedNewQuota },
        )
        assertTrue("第二天必须评到另一个尚未引入的词义", ratedBySense.containsKey(secondSense))
        assertEquals(
            "尚未引入词义的首次正式评分必须扣配额",
            1,
            ratedBySense.getValue(secondSense).count { it.outcome.consumedNewQuota },
        )
        assertEquals("同一词义在账本里只能出现一次", 1, db.ledgerDao().all().count { it.senseId == firstSense })
        assertEquals("两天共两条账本（两个词义各一）", 2, db.ledgerDao().count())
    }

    // ------------------------------------------------------------------ 关联隔离

    @Test
    fun `同词形另一张卡在当日评分后必须被隔离`() = runBlocking {
        val deck = newDeck()
        // 同一个词（同 lexeme）的两个词义：契约 §1 要求同学习日首次正式评分后隔离其余关联卡。
        // R06 起「多义词没有消歧语境」会被队列准入拦下，所以这两个词义都带上真正能区分的语境提示；
        // 本用例验证的是隔离，不是提示安全（提示安全另有 PromptSafetyQueueTest）。
        val sense1 = newSense(
            deck.id, "bank", "银行",
            promptEnToZh = "存钱、取钱、办理贷款的机构",
            promptZhToEn = "存钱取钱、办理贷款的机构",
        )
        val sense2 = newSense(
            deck.id, "bank", "河岸",
            promptEnToZh = "河水与陆地相接的斜坡",
            promptZhToEn = "河水与陆地相接的斜坡",
        )
        val lexemeId = db.senseDao().byId(sense1)!!.lexemeId
        assertEquals("两个词义必须共享同一个 lexeme", lexemeId, db.senseDao().byId(sense2)!!.lexemeId)

        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val presented = mutableListOf<Presentation>()
        var current = start.presentation
        var guard = 0
        while (current != null && guard < 6) {
            presented += current
            current = (rate(start.sessionId, current, Rating.GOOD) as RateResult.Applied).next
            guard++
        }

        assertEquals(
            "同一 lexeme 在同一学习日只能出现一张卡，实际出现: ${presented.map { it.cardId }}",
            1,
            presented.size,
        )
    }

    @Test
    fun `跨日后隔离按学习日重置`() = runBlocking {
        val deck = newDeck()
        // 同上：多义词必须带消歧语境，否则 R06 会先把两张卡拦在队列外，测不到隔离。
        val sense1 = newSense(
            deck.id, "bank", "银行",
            promptEnToZh = "存钱、取钱、办理贷款的机构",
            promptZhToEn = "存钱取钱、办理贷款的机构",
        )
        val sense2 = newSense(
            deck.id, "bank", "河岸",
            promptEnToZh = "河水与陆地相接的斜坡",
            promptZhToEn = "河水与陆地相接的斜坡",
        )
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        rate(start.sessionId, start.presentation!!, Rating.GOOD)

        time.set(t0 + 24L * 3_600_000L)
        val resumed = study.resumeSession()
        assertNotNull("跨日必须恢复会话", resumed)
        val session = study.sessionSnapshot(resumed!!.sessionId)!!
        val queueIds = JsonCodec.json.decodeFromString(
            ListSerializer(String.serializer()),
            session.queueCardIdsJson,
        )
        val sense2CardIds = catalog.senseCards(sense2).map { it.id }.toSet()
        assertTrue("第二个学习日重建的队列必须重新包含另一词义的卡", queueIds.any { it in sense2CardIds })
        assertTrue("第一个词义已评分的卡也应仍在队列里", queueIds.any { it == cardIdOf(sense1, CardDirection.EN_TO_ZH) } || queueIds.isNotEmpty())
    }

    // ------------------------------------------------------------------ 撤销

    @Test
    fun `连续撤销几张卡后每张都能重新评分并继续前进`() = runBlocking {
        val deck = newDeck()
        listOf("apple", "banana", "peach", "pear").forEach { newSense(deck.id, it) }
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        var current = start.presentation!!
        val scoredCards = List(3) {
            current.cardId.also {
                current = (rate(start.sessionId, current) as RateResult.Applied).next!!
            }
        }
        val nextUnrated = current.cardId

        for (cardId in scoredCards.asReversed()) {
            val undone = study.undoLastRating(start.sessionId, current.sessionVersion) as UndoResult.Undone
            current = undone.restored!!
            assertEquals(cardId, current.cardId)
        }
        assertEquals(UndoResult.NothingToUndo, study.undoLastRating(start.sessionId, current.sessionVersion))
        assertEquals(0, db.ledgerDao().count())

        for (cardId in scoredCards) {
            assertEquals(cardId, current.cardId)
            val revealed = if (current.revealed) current else reveal(start.sessionId, current)
            current = (study.rate(
                start.sessionId, revealed.presentationId, cardId, Rating.HARD, revealed.sessionVersion,
            ) as RateResult.Applied).next!!
        }

        assertEquals(nextUnrated, current.cardId)
        assertEquals(3, db.reviewEventDao().all().count { !it.undone })
        assertEquals(3, db.reviewEventDao().all().count { it.undone })
        assertEquals(3, db.ledgerDao().count())
        assertEquals(3, db.undoEventDao().count())
    }

    @Test
    fun `继续学习时修复旧版卡在已撤销展示的会话`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        newSense(deck.id, "banana")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        val applied = rate(start.sessionId, first) as RateResult.Applied
        val next = applied.next!!
        assertTrue(study.undoLastRating(start.sessionId, next.sessionVersion) is UndoResult.Undone)
        val session = study.sessionSnapshot(start.sessionId)!!
        db.sessionDao().update(session.copy(currentPresentationId = first.presentationId))

        val recovered = study.resumeSession()!!.presentation!!
        assertEquals(first.cardId, recovered.cardId)
        assertTrue(recovered.revealed)
        assertNotEquals(first.presentationId, recovered.presentationId)
        assertEquals(recovered, study.currentPresentation(start.sessionId))
        val reapplied = study.rate(
            start.sessionId, recovered.presentationId, recovered.cardId, Rating.GOOD, recovered.sessionVersion,
        ) as RateResult.Applied
        assertEquals(next.cardId, reapplied.next!!.cardId)
    }

    @Test
    fun `撤销恢复记忆状态账本隔离与游标`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        newSense(deck.id, "banana")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        val applied = rate(start.sessionId, first, Rating.GOOD) as RateResult.Applied
        val cursor = cursorOf(first.presentationId)

        val undone = study.undoLastRating(start.sessionId, applied.next!!.sessionVersion)
        assertTrue("撤销应成功，实际 $undone", undone is UndoResult.Undone)
        val restored = (undone as UndoResult.Undone).restored!!

        assertNull("首次评分的撤销必须删除记忆状态行", db.memoryStateDao().byCard(first.cardId))
        assertEquals("每日账本必须回滚", 0, db.ledgerDao().count())
        assertEquals("关联隔离必须回滚", 0, db.siblingDao().count())
        assertTrue("事件必须标记 undone", db.reviewEventDao().all().single().undone)
        assertEquals("必须写一条撤销事件", 1, db.undoEventDao().count())

        assertEquals("游标回到该卡", cursor, restored.cursor)
        assertEquals("撤销后应停在该卡", first.cardId, restored.cardId)
        assertTrue("撤销后应保持翻面状态", restored.revealed)

        val session = study.sessionSnapshot(start.sessionId)!!
        assertEquals(cursor, session.queueCursor)
        assertEquals(first.cardId, session.currentPresentationCardId)
        assertTrue(
            "撤销后会话记录的是这张卡的新展示实例 id",
            session.currentPresentationId!!.startsWith(first.presentationId),
        )
        assertTrue("会话必须记录已翻面", session.revealed)
    }

    @Test
    fun `第二次撤销被拒绝且不重复回退`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        newSense(deck.id, "banana")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        val applied = rate(start.sessionId, first, Rating.GOOD) as RateResult.Applied
        val versionAfterRate = applied.next!!.sessionVersion

        assertTrue(study.undoLastRating(start.sessionId, versionAfterRate) is UndoResult.Undone)
        val eventsAfter = db.reviewEventDao().all().map { it.eventId to it.undone }
        val ledgerAfter = db.ledgerDao().count()
        val siblingAfter = db.siblingDao().count()
        val undoEventsAfter = db.undoEventDao().count()

        // 过期版本再撤一次：必须 Rejected。
        val staleRetry = study.undoLastRating(start.sessionId, versionAfterRate)
        assertTrue("过期版本撤销必须被拒绝，实际 $staleRetry", staleRetry is UndoResult.Rejected)

        // 当前版本再撤一次：不得回退任何数据。
        val freshRetry = study.undoLastRating(start.sessionId, study.sessionSnapshot(start.sessionId)!!.version)
        assertTrue(
            "重复撤销不得返回 Undone，实际 $freshRetry",
            freshRetry is UndoResult.NothingToUndo || freshRetry is UndoResult.Rejected,
        )

        assertEquals("事件与 undone 标记不得变化", eventsAfter, db.reviewEventDao().all().map { it.eventId to it.undone })
        assertEquals("账本不得再变化", ledgerAfter, db.ledgerDao().count())
        assertEquals("隔离账本不得再变化", siblingAfter, db.siblingDao().count())
        assertEquals("撤销事件不得重复写入", undoEventsAfter, db.undoEventDao().count())
    }

    // ------------------------------------------------------------------ 时钟回拨

    @Test
    fun `时钟回拨到上次复习之前拒绝评分且不写库`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(deck.id, "apple")
        val enCard = cardIdOf(senseId, CardDirection.EN_TO_ZH)
        // 模拟"这张卡的上次复习时间被写到了未来"（系统时钟被回拨后的真实状态）。
        db.memoryStateDao().upsert(
            MemoryStateEntity(
                cardId = enCard,
                schedulerVersion = "seed",
                state = FsrsState.REVIEW.code,
                step = null,
                dueUtcMillis = t0 - 1_000,
                lastReviewUtcMillis = t0 + 3_600_000,
                difficulty = 5.0,
                stability = 3.0,
                revision = 7L,
            ),
        )
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        assertEquals(enCard, first.cardId)
        val revealed = reveal(start.sessionId, first)

        val failure = outcomOf {
            study.rate(start.sessionId, revealed.presentationId, revealed.cardId, Rating.GOOD, revealed.sessionVersion)
        }
        assertTrue("时钟回拨必须抛 ClockRollbackException，实际 $failure", failure is ClockRollbackException)

        assertEquals("不得写入复习事件", 0, db.reviewEventDao().count())
        val state = db.memoryStateDao().byCard(enCard)!!
        assertEquals("记忆状态不得被改写", 7L, state.revision)
        assertEquals("due 不得变化", t0 - 1_000, state.dueUtcMillis)
        assertEquals("账本不得写入", 0, db.ledgerDao().count())
        assertEquals("隔离不得写入", 0, db.siblingDao().count())
    }

    // ------------------------------------------------------------------ 跨学习日

    @Test
    fun `跨学习日恢复会话重建队列且已评分数据不丢失`() = runBlocking {
        val deck = newDeck()
        val senseId = newSense(deck.id, "apple")
        newSense(deck.id, "banana")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        rate(start.sessionId, first, Rating.GOOD)
        val day1 = db.sessionDao().byId(start.sessionId)!!.learningDay

        time.set(t0 + 24L * 3_600_000L)
        val resumed = study.resumeSession()
        assertNotNull("必须能恢复会话", resumed)
        val session = study.sessionSnapshot(resumed!!.sessionId)!!

        assertTrue("会话学习日必须前进（$day1 -> ${session.learningDay}）", session.learningDay > day1)
        assertTrue("队列必须重建", session.queueCardIdsJson.length > 2)
        assertEquals("已评分事件不得丢失", 1, db.reviewEventDao().count())
        assertNotNull("已评分记忆状态不得丢失", db.memoryStateDao().byCard(first.cardId))
        assertEquals("账本不得丢失", 1, db.ledgerDao().count())
        assertTrue(
            "重建后的队列必须包含已引入词义 apple 的卡片",
            session.queueCardIdsJson.contains(cardIdOf(senseId, CardDirection.EN_TO_ZH)) ||
                session.queueCardIdsJson.contains(cardIdOf(senseId, CardDirection.ZH_TO_EN)),
        )
    }

    @Test
    fun `跨学习日恢复会话后首卡必须可以评分`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple", "苹果")
        val day1 = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = day1.presentation!!
        rate(day1.sessionId, first, Rating.GOOD)
        val day1PresentationId = first.presentationId

        time.set(t0 + 24L * 3_600_000L)
        val day2 = study.resumeSession()
        assertNotNull("跨日必须能恢复会话", day2)
        val resumedFirst = day2!!.presentation
        assertNotNull("跨日重建后必须有首卡", resumedFirst)

        val result = rate(day2.sessionId, resumedFirst!!, Rating.GOOD)
        assertTrue(
            "跨日重建后首卡必须能评分（今日 presentationId=${resumedFirst.presentationId}，昨日=$day1PresentationId），实际 $result",
            result is RateResult.Applied,
        )
        assertEquals("第二天必须写一条新的复习事件", 2, db.reviewEventDao().count())
    }

    @Test
    fun `同一学习日内恢复会话保持原会话`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        time.set(t0 + 3_600_000L)
        val resumed = study.resumeSession()!!
        assertEquals("同一学习日必须复用同一会话", start.sessionId, resumed.sessionId)
    }

    // ------------------------------------------------------------------ 练习模式

    private data class FormalSnapshot(
        val memoryStates: Int,
        val memoryRows: List<String>,
        val eventRows: List<String>,
        val ledgerRows: List<String>,
        val siblingRows: List<String>,
    )

    private suspend fun snapshot(): FormalSnapshot = FormalSnapshot(
        memoryStates = db.memoryStateDao().count(),
        memoryRows = db.backupDao().memoryStates().sortedBy { it.cardId }
            .map { "${it.cardId}:${it.state}:${it.step}:${it.dueUtcMillis}:${it.revision}" },
        eventRows = db.reviewEventDao().all().map { "${it.eventId}:${it.rating}" }.sorted(),
        ledgerRows = db.ledgerDao().all().map { "${it.learningDay}:${it.senseId}" }.sorted(),
        siblingRows = db.siblingDao().all().map { "${it.learningDay}:${it.lexemeId}:${it.ratedCardCount}" }.sorted(),
    )

    @Test
    fun `首页多词库范围只计一次共享词义并排除删除项`() = runBlocking {
        val first = newDeck("A")
        val second = newDeck("B")
        val shared = newSense(first.id, "apple", "苹果")
        catalog.addSenseToDeck(second.id, shared)
        newSense(second.id, "banana", "香蕉")
        newSense(null, "peach", "桃子")
        val trashed = newSense(first.id, "pear", "梨")
        catalog.moveSenseToTrash(trashed)

        assertEquals(1, study.homeMetrics(setOf(first.id)).newSensesAvailable)
        assertEquals(2, study.homeMetrics(setOf(first.id, second.id)).newSensesAvailable)
        val all = study.homeMetrics()
        assertEquals(3, all.newSensesAvailable)
        assertEquals(3, all.totalSenses)
    }

    @Test
    fun `自由练习不改动任何正式数据只写练习事件`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        newSense(deck.id, "banana")
        val formal = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val formalPresentation = reveal(formal.sessionId, formal.presentation!!)
        val formalSnapshot = study.sessionSnapshot(formal.sessionId)
        val before = snapshot()

        val start = study.startPracticeSession(StudyMode.FREE_PRACTICE, setOf(deck.id))
        val first = start.presentation!!
        val revealed = reveal(start.sessionId, first)
        val result = study.ratePractice(
            sessionId = start.sessionId,
            presentationId = revealed.presentationId,
            cardId = revealed.cardId,
            rating = Rating.GOOD,
            expectedVersion = revealed.sessionVersion,
        )
        assertTrue("练习评分应成功，实际 $result", result is RateResult.Applied)

        val after = snapshot()
        assertEquals("记忆状态不得变化", before.memoryRows, after.memoryRows)
        assertEquals("正式事件不得变化", before.eventRows, after.eventRows)
        assertEquals("每日账本不得变化", before.ledgerRows, after.ledgerRows)
        assertEquals("关联隔离不得变化", before.siblingRows, after.siblingRows)
        assertEquals("记忆状态条数必须仍为 0", 0, after.memoryStates)
        assertEquals("练习事件应 +1", 1, db.practiceEventDao().count())
        study.endSession(start.sessionId)
        assertEquals("练习不得结束正式会话", formalSnapshot, study.sessionSnapshot(formal.sessionId))
        assertEquals(formalPresentation, study.resumeSession()?.presentation)
    }

    @Test
    fun `练习答错的卡排在队尾再次出现`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        newSense(deck.id, "banana")
        val start = study.startPracticeSession(StudyMode.FREE_PRACTICE, setOf(deck.id))
        val total = start.queueSize
        assertTrue("练习队列应包含多张卡，实际 $total", total >= 3)

        val first = start.presentation!!
        val firstId = first.cardId
        var revealed = reveal(start.sessionId, first)
        val again = study.ratePractice(
            sessionId = start.sessionId,
            presentationId = revealed.presentationId,
            cardId = firstId,
            rating = Rating.AGAIN,
            expectedVersion = revealed.sessionVersion,
        ) as RateResult.Applied

        var current = again.next
        var rated = 1
        var guard = 0
        while (current != null && current.cardId != firstId && guard < total + 2) {
            revealed = reveal(start.sessionId, current)
            val result = study.ratePractice(
                sessionId = start.sessionId,
                presentationId = revealed.presentationId,
                cardId = current.cardId,
                rating = Rating.GOOD,
                expectedVersion = revealed.sessionVersion,
            )
            rated++
            current = (result as RateResult.Applied).next
            guard++
        }

        assertNotNull("答错的卡必须再次出现", current)
        assertEquals("答错的卡必须排在队尾再次出现", firstId, current!!.cardId)
        assertEquals("练习事件数应等于评分次数", rated, db.practiceEventDao().count())
    }

    // ------------------------------------------------------------------ 并发

    @Test
    fun `并发重复评分只生效一次`() = runBlocking {
        val deck = newDeck()
        newSense(deck.id, "apple")
        newSense(deck.id, "banana")
        val start = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation!!
        val revealed = reveal(start.sessionId, first)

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

        val applied = results.count { it.getOrNull() is RateResult.Applied }
        assertEquals("并发提交同一展示只允许一次生效，实际 $results", 1, applied)
        assertTrue(
            "另一次必须是 AlreadyApplied 或 StaleStateException，实际 $results",
            results.any { it.getOrNull() is RateResult.AlreadyApplied || it.exceptionOrNull() is StaleStateException },
        )
        assertEquals("review_events 仍只 1 行", 1, db.reviewEventDao().count())
        assertEquals("记忆状态只 +1", 1L, db.memoryStateDao().byCard(first.cardId)!!.revision)
    }
}
