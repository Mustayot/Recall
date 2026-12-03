package com.mustayot.recall.data.study

import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.fsrs.FsrsState
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.pronunciation.PronunciationFacts
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.CatalogRepository
import com.mustayot.recall.data.JsonCodec
import com.mustayot.recall.data.Presentation
import com.mustayot.recall.data.RateResult
import com.mustayot.recall.data.SenseDraft
import com.mustayot.recall.data.SettingsRepository
import com.mustayot.recall.data.StudyRepository
import com.mustayot.recall.data.TestDatabase
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SessionEntity
import com.mustayot.recall.pronunciation.PronunciationFactsProvider
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Before
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

/**
 * R04 测试用假事实来源。
 *
 * 除了按卡返回预设事实，它还**记录每次调用的 id 列表**：任何一个快照都必须是一次批量查询，
 * 不能退化成逐卡 N+1（这是 R04 的硬要求）。
 */
class FakePronunciationFactsProvider : PronunciationFactsProvider {

    private val facts = LinkedHashMap<String, PronunciationFacts>()

    /** 每次调用的入参快照，测试据此断言「批量一次」而不是「逐卡 N 次」。 */
    val calls: MutableList<List<String>> = mutableListOf()

    val callCount: Int get() = calls.size

    fun set(cardId: String, value: PronunciationFacts) {
        facts[cardId] = value
    }

    fun remove(cardId: String) {
        facts.remove(cardId)
    }

    fun resetCalls() {
        calls.clear()
    }

    override suspend fun factsForCards(cardIds: List<String>): Map<String, PronunciationFacts> {
        calls += cardIds.toList()
        return cardIds.mapNotNull { id -> facts[id]?.let { id to it } }.toMap()
    }

    override suspend fun factsForPronunciation(pronunciationId: String): PronunciationFacts? = null

    companion object {
        /** 可用的美式真人录音：文件在、格式已实测、来源已核验、读音已确认。 */
        fun usableRecording(): PronunciationFacts = PronunciationFacts(
            isAmbiguousReading = false,
            recordingPresent = true,
            recordingFormatVerified = true,
            recordingSourceVerified = true,
            recordingAccentAmerican = true,
            recordingReadingConfirmed = true,
            ttsEngineVerified = false,
        )

        /** 有录音文件，但容器/可解码性没实测过。 */
        fun unverifiedFormat(): PronunciationFacts = usableRecording().copy(recordingFormatVerified = false)

        /** 录音口音不是美式（不许静默当成可用）。 */
        fun nonAmericanAccent(): PronunciationFacts = usableRecording().copy(recordingAccentAmerican = false)

        /** 异音同形词：读音未确认，且「有」一个回读通过的 TTS（TTS 不能替代）。 */
        fun ambiguousReadingUnconfirmed(): PronunciationFacts = PronunciationFacts(
            isAmbiguousReading = true,
            recordingPresent = true,
            recordingFormatVerified = true,
            recordingSourceVerified = true,
            recordingAccentAmerican = true,
            recordingReadingConfirmed = false,
            ttsEngineVerified = true,
        )

        /** 同音词组：能放音，但听音卡无法靠读音区分。 */
        fun homophoneGroup(): PronunciationFacts = usableRecording().copy(homophoneGrouped = true)

        /** 没有录音，只有回读校验通过的离线美式 TTS。 */
        fun verifiedTts(): PronunciationFacts = PronunciationFacts(
            isAmbiguousReading = false,
            recordingPresent = false,
            recordingFormatVerified = false,
            recordingSourceVerified = false,
            recordingAccentAmerican = false,
            recordingReadingConfirmed = false,
            ttsEngineVerified = true,
            ttsVoiceName = "en-us-x-sfg#female_1",
        )

        /** 既没有录音也没有可用的 TTS。 */
        fun nothing(): PronunciationFacts = PronunciationFacts(
            isAmbiguousReading = false,
            recordingPresent = false,
            recordingFormatVerified = false,
            recordingSourceVerified = false,
            recordingAccentAmerican = false,
            recordingReadingConfirmed = false,
            ttsEngineVerified = false,
        )
    }
}

/**
 * 学习单元（R04/R06/R07）测试基类：Robolectric + 真实 Room3 库（每用例一个独立库文件）+ 可控时间。
 *
 * 发音事实全部来自 [FakePronunciationFactsProvider]（生产实现属发音单元）；这里只依赖
 * `PronunciationFactsProvider` 接口，不碰发音模块内部实现。
 */
abstract class StudyTestSupport {

    protected lateinit var dbt: TestDatabase
    protected lateinit var db: RecallDatabase
    protected lateinit var time: MutableTimeProvider
    protected lateinit var settings: SettingsRepository
    protected lateinit var catalog: CatalogRepository
    protected lateinit var facts: FakePronunciationFactsProvider
    protected lateinit var study: StudyRepository

    protected val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    protected val t0: Long = ZonedDateTime.of(2026, 3, 10, 9, 0, 0, 0, zone).toInstant().toEpochMilli()

    @Before
    fun setUpEnvironment() {
        dbt = TestDatabase.create()
        db = dbt.db
        time = MutableTimeProvider(t0)
        settings = SettingsRepository(db, time, systemZoneProvider = { zone })
        catalog = CatalogRepository(db, time)
        facts = FakePronunciationFactsProvider()
        study = StudyRepository(db, settings, time, pronunciationFacts = facts)
    }

    @After
    fun tearDownEnvironment() {
        dbt.closeAndDelete()
    }

    // ------------------------------------------------------------------ fixtures

    protected suspend fun newDeck(name: String = "词库") = catalog.createDeck(name)

    protected suspend fun newSense(
        deckId: String?,
        word: String,
        meaningZh: String = "释义-$word",
        promptEnToZh: String? = null,
        promptZhToEn: String? = null,
        pos: PartOfSpeech = PartOfSpeech.NOUN,
    ): String = catalog.createSense(
        SenseDraft(
            word = word,
            pos = pos,
            meaningZh = meaningZh,
            promptEnToZh = promptEnToZh,
            promptZhToEn = promptZhToEn,
            ipaUs = "/$word/",
        ),
        deckId?.let { setOf(it) } ?: emptySet(),
    )

    protected suspend fun cardIdOf(senseId: String, direction: CardDirection): String =
        catalog.senseCards(senseId).first { it.direction == direction.code }.id

    /**
     * 给某张卡种一个「已到期复习」的记忆状态。
     *
     * 为什么要它：全新词义在正式队列里每个词义只会出一张卡（planQueue 的 distinctBySense），
     * 听音卡通常要等下一个学习日才出现。要验证「听音卡准入」必须让听音卡**本来就在**队列里，
     * 否则「被排除」的断言会变成空断言（不管有没有准入逻辑它都不在）。
     */
    protected suspend fun seedDueReview(cardId: String, due: Long = t0 - 60_000L) {
        db.memoryStateDao().upsert(
            com.mustayot.recall.data.db.MemoryStateEntity(
                cardId = cardId,
                schedulerVersion = "fsrs-6",
                state = FsrsState.REVIEW.code,
                step = null,
                dueUtcMillis = due,
                lastReviewUtcMillis = due - 86_400_000L,
                difficulty = 5.0,
                stability = 10.0,
                revision = 1L,
            ),
        )
    }

    // ------------------------------------------------------------------ session helpers

    protected suspend fun learningDay(): String = settings.calendar().learningDayOf(t0).toString()

    /** 直接落一条会话行（用于构造「快照已过期 / 队列只有听音卡」之类无法用规划器造出来的状态）。 */
    protected suspend fun insertSession(
        queue: List<String>,
        mode: String = StudyMode.FORMAL.code,
        currentCardId: String? = null,
        currentPresentationId: String? = null,
        revealed: Boolean = false,
        cursor: Int = 0,
    ): String {
        val session = SessionEntity(
            id = UUID.randomUUID().toString(),
            mode = mode,
            deckIdsJson = JsonCodec.encodeStrings(emptyList()),
            startedAtUtcMillis = t0,
            learningDay = learningDay(),
            queueCardIdsJson = JsonCodec.json.encodeToString(
                ListSerializer(String.serializer()),
                queue,
            ),
            queueCursor = cursor,
            currentPresentationCardId = currentCardId,
            currentPresentationId = currentPresentationId,
            revealed = revealed,
        )
        db.sessionDao().insert(session)
        return session.id
    }

    protected suspend fun queueIds(sessionId: String): List<String> {
        val session = db.sessionDao().byId(sessionId) ?: error("会话不存在: $sessionId")
        return JsonCodec.json.decodeFromString(
            ListSerializer(String.serializer()),
            session.queueCardIdsJson,
        )
    }

    protected suspend fun reveal(sessionId: String, presentation: Presentation): Presentation {
        val revealed = study.reveal(sessionId, presentation.sessionVersion)
        assertNotNull("翻面必须成功", revealed)
        return revealed!!
    }

    protected suspend fun rate(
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

    /** 捕获「结果或异常」，用于断言拒绝类型的场景。 */
    protected suspend fun outcomeOf(block: suspend () -> Any?): Any? =
        try {
            block()
        } catch (t: Throwable) {
            t
        }
}
