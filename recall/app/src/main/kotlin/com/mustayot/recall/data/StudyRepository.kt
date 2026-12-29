package com.mustayot.recall.data

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import com.mustayot.recall.AudioFeatureGate
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.ExcludedCard
import com.mustayot.recall.core.domain.ExclusionReason
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.QueueCard
import com.mustayot.recall.core.domain.QueuePlan
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.domain.SynonymNote
import com.mustayot.recall.core.fsrs.FsrsCard
import com.mustayot.recall.core.fsrs.FsrsScheduler
import com.mustayot.recall.core.fsrs.FsrsState
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.pronunciation.AudioAvailability
import com.mustayot.recall.core.pronunciation.PronunciationFacts
import com.mustayot.recall.core.pronunciation.PronunciationPolicy
import com.mustayot.recall.core.queue.QueuePlanner
import com.mustayot.recall.core.recall.PromptPolicy
import com.mustayot.recall.core.recall.PromptSafetyResult
import com.mustayot.recall.core.recall.PromptSafetyVerdict
import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.db.CardContentRow
import com.mustayot.recall.data.db.CardEntity
import com.mustayot.recall.data.db.DailyLedgerEntity
import com.mustayot.recall.data.db.FormalCardRow
import com.mustayot.recall.data.db.MemoryStateEntity
import com.mustayot.recall.data.db.PracticeEventEntity
import com.mustayot.recall.data.db.PromptAuditRow
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.ReviewEventEntity
import com.mustayot.recall.data.db.SessionEntity
import com.mustayot.recall.data.db.SiblingExposureEntity
import com.mustayot.recall.data.db.UndoEventEntity
import com.mustayot.recall.pronunciation.PronunciationFactsProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.util.UUID

/** Content of one presentation, already free of persistence details. */
data class CardContent(
    val word: String,
    val kind: String,
    val pos: PartOfSpeech,
    val meaningZh: String,
    val definitionEn: String?,
    val exampleEn: String?,
    val exampleZh: String?,
    val collocations: List<String>,
    val synonymNotes: List<SynonymNote>,
    val antonyms: List<String>,
    val commonErrors: List<String>,
    val register: String?,
    val ipaUs: String?,
    val pronunciationId: String?,
    val pronunciationVerification: String?,
    val audioRelativePath: String?,
    val audioSha256: String?,
    val audioVerification: String?,
    val promptEnToZh: String?,
    val promptZhToEn: String?,
    val sources: List<com.mustayot.recall.core.domain.SourceRef> = emptyList(),
    /** True when the lexeme has more than one recorded reading, i.e. a possible heteronym. */
    val requiresAuditedRecording: Boolean = false,
    /** R06：该词形下未删除的词义数量；>1 表示多义词，提示必须能消歧。 */
    val lexemeSenseCount: Int = 1,
) {
    val hasAudio: Boolean get() = audioRelativePath != null
}

/**
 * 一张展示卡。
 *
 * R04：`audioAvailable` / `audioReason` / `audioSourceKind` 一律由
 * [com.mustayot.recall.core.pronunciation.PronunciationPolicy] 对真实发音事实的判定结果填充，
 * 不再用 `audioEnabled`、音频条数之类的近似值（Lead 已在 UI 侧接线使用这三个字段）。
 */
data class Presentation(
    val presentationId: String,
    val sessionId: String,
    val cardId: String,
    val senseId: String,
    val direction: CardDirection,
    val content: CardContent,
    val revealed: Boolean,
    val sessionVersion: Long,
    val cursor: Int,
    val queueSize: Int,
    val siblingException: Boolean,
    /** 发音按钮是否可用（真人录音可用，或 TTS 引擎已实测回读通过）。 */
    val audioAvailable: Boolean = false,
    /** 不可用/降级的中文原因；真人录音完全可用时为 null。 */
    val audioReason: String? = null,
    /** 发音来源：`recording` / `tts` / `none`。UI 必须如实标注，不许把 TTS 画成录音。 */
    val audioSourceKind: String? = null,
    /** 本卡是否被允许进入正式听音队列（只有 `audio_to_meaning` 方向才有实际意义）。 */
    val listeningAllowed: Boolean = false,
)

data class SessionStart(
    val sessionId: String,
    val mode: StudyMode,
    val presentation: Presentation?,
    val queueSize: Int,
    val nextAvailableUtcMillis: Long?,
    val excludedCount: Int,
    /** R04：本次快照里因为发音不可用而被排除的听音卡数量（已包含在 [excludedCount] 中）。 */
    val audioExcludedCount: Int = 0,
    /** R06：本次快照里因为提示泄露答案/缺少消歧语境而被拦下的卡片数量。 */
    val promptBlockedCount: Int = 0,
    /**
     * 本次快照的排除明细（`ExclusionReason.code` → 条数）。
     *
     * R06 的统计口径锁死在这里：`promptBlockedCount == excludedByReason["prompt_unsafe"]`。
     */
    val excludedByReason: Map<String, Int> = emptyMap(),
)

sealed interface RateResult {
    data class Applied(
        val outcome: RatingOutcomeLite,
        val next: Presentation?,
    ) : RateResult

    /**
     * 历史返回值：同一展示已经评过分。
     *
     * R07 之后这种情况改为直接抛 [StudyRejection.DuplicateRating]（显式错误类型），
     * 本类型仅为接口兼容保留，`rate*` 不再返回它。
     */
    data class AlreadyApplied(val next: Presentation?) : RateResult
}

data class RatingOutcomeLite(
    val presentationId: String,
    val cardId: String,
    val rating: Rating,
    val nextDueUtcMillis: Long,
    val intervalMillis: Long,
    val consumedNewQuota: Boolean,
    val isolatedLexemes: List<String>,
    val revision: Long,
)

sealed interface UndoResult {
    data class Undone(val restored: Presentation?) : UndoResult
    data object NothingToUndo : UndoResult
    data class Rejected(val reason: String) : UndoResult
}

/**
 * R06：一张因为提示不安全而被拦在正式队列之外、需要人工修正的卡片。
 *
 * @property prompt 该方向的提示原文（可能为 null = 完全没写提示）
 * @property verdict [PromptPolicy] 给出的判定（泄露答案 / 缺消歧语境 / 语境过于笼统）
 */
data class PendingPromptFix(
    val cardId: String,
    val senseId: String,
    val word: String,
    val direction: CardDirection,
    val meaningZh: String,
    val prompt: String?,
    val verdict: PromptSafetyVerdict,
    val reason: String?,
)

/** 会话/展示/版本类状态冲突的基类。UI 已按它统一提示「状态已变化，已刷新」。 */
open class StaleStateException(message: String) : Exception(message)

class ClockRollbackException(message: String) : Exception(message)

/**
 * R07：评分事务的**显式拒绝类型**。
 *
 * 每一条核心校验都对应一个具体类型，测试可以按类型断言到底拒绝在哪一步；同时它们全部继承
 * [StaleStateException]，所以 UI 既有的「会话状态已变化，已刷新当前卡片」分支不需要改动。
 */
sealed class StudyRejection(message: String) : StaleStateException(message) {
    /** 会话不存在（伪造/已删除的 sessionId）。 */
    class SessionNotFound(val sessionId: String) : StudyRejection("会话不存在：$sessionId")

    /** 会话已经结束，不能再写入任何评分。 */
    class SessionEnded(val sessionId: String) : StudyRejection("会话已结束：$sessionId")

    /** 正式评分与练习评分不允许串味（practice 写入正式数据 / formal 只写练习事件）。 */
    class WrongSessionMode(
        val sessionId: String,
        val actualMode: String,
        val expectedMode: String,
    ) : StudyRejection("会话模式不符：$actualMode，此处只接受 $expectedMode")

    /** `presentationId` / `cardId` 与 session 当前展示不一致（过期快照或伪造 id）。 */
    class StalePresentation(
        val expectedPresentationId: String?,
        val actualPresentationId: String,
        val expectedCardId: String?,
        val actualCardId: String,
    ) : StudyRejection(
        "评分请求与当前展示不一致（当前 $expectedPresentationId/$expectedCardId，" +
            "收到 $actualPresentationId/$actualCardId）",
    )

    /** 没翻面就评分：答案还没揭示，评分没有意义。 */
    class NotRevealed(val presentationId: String) : StudyRejection("未翻面不得评分：$presentationId")

    /** 乐观锁版本不符（并发/重复提交）。 */
    class StaleVersion(val actualVersion: Long, val expectedVersion: Long) :
        StudyRejection("会话版本已变化（当前 $actualVersion，收到 $expectedVersion）")

    /** 同一 `presentationId` 第二次评分。 */
    class DuplicateRating(val presentationId: String) :
        StudyRejection("该展示已经评过分，不会重复计入：$presentationId")

    /** 听音卡在评分前复检发音不可用（快照过期后音频被清理/下载失败/读音被撤回）。 */
    class AudioUnavailable(val cardId: String, val detail: String?) :
        StudyRejection("听音卡没有可播放的发音，已拒绝评分：${detail ?: "不可用"}")

    /** 卡片本身不可评分（已暂停、词义进回收站、卡片不存在）。 */
    class CardUnavailable(val cardId: String, val detail: String) :
        StudyRejection("卡片不可评分：$detail（$cardId）")
}

/**
 * R07-6 回滚测试的注入点。生产环境永远不注入（默认 [NO_FAULT]），测试用来在事务中段人为抛错，
 * 验证 `memory_states` / `review_events` / `daily_ledger` / `sibling_exposure` 全部回滚。
 */
enum class RateFaultPoint {
    AFTER_MEMORY_STATE,
    AFTER_LEDGER,
    AFTER_SIBLING,
    AFTER_REVIEW_EVENT,
}

/** 占位发音事实：任何字段都为 false，[PronunciationPolicy] 会判定「不可播放且不可进听音队列」。 */
private val NO_FACTS = PronunciationFacts(
    isAmbiguousReading = false,
    recordingPresent = false,
    recordingFormatVerified = false,
    recordingSourceVerified = false,
    recordingAccentAmerican = false,
    recordingReadingConfirmed = false,
    ttsEngineVerified = false,
)

/** 取不到事实时的统一结论：不可播放、不可进队列，并给出可展示的中文原因。 */
private val NO_AVAILABILITY: AudioAvailability = PronunciationPolicy.evaluate(NO_FACTS)

/**
 * 未接线时的发音事实来源：什么都不返回。
 *
 * R04 的口径是「拿不到事实 ≠ 可用」，所以默认实现让所有听音卡一律判定为不可用，
 * 而不是像整改前那样靠 `audioEnabled` 开关把没音频的听音卡放进队列。
 * 生产装配在 `AppContainer`（Lead 负责）里换成发音单元的真实实现。
 */
object NoPronunciationFactsProvider : PronunciationFactsProvider {
    override suspend fun factsForCards(cardIds: List<String>): Map<String, PronunciationFacts> = emptyMap()

    override suspend fun factsForPronunciation(pronunciationId: String): PronunciationFacts? = null
}

/**
 * Formal study: queue, rating transaction, undo and non-formal practice.
 *
 * A rating is one atomic transaction: it validates the presentation, updates the memory state, writes
 * the review event, updates the daily ledger and sibling isolation, and moves the session cursor. Any
 * failure rolls all of it back (contract §1).
 *
 * R1 整改追加（本文件负责 R04 / R06 / R07）：
 *  - 队列快照里的听音卡必须经 [PronunciationPolicy] 判定（一次批量取事实，禁止逐卡查询）；
 *  - 提示泄露答案 / 多义词缺消歧语境的卡片不得进入正式队列，并集中到 [pendingPromptFixes]；
 *  - 评分事务强制校验未翻面、展示身份、会话模式、版本、发音可用性，并显式区分错误类型。
 */
class StudyRepository(
    private val db: RecallDatabase,
    private val settings: SettingsRepository,
    private val timeProvider: TimeProvider,
    private val planner: QueuePlanner = QueuePlanner(),
    private val idFactory: () -> String = { UUID.randomUUID().toString() },
    private val pronunciationFacts: PronunciationFactsProvider = NoPronunciationFactsProvider,
    /**
     * 事务内失败注入点（只为 R07 回滚测试存在）。抛出的异常会让整笔评分事务回滚。
     * 生产装配不传，默认不注入。
     */
    private val rateFaultInjector: (RateFaultPoint) -> Unit = {},
) {
    private val cardIdsSerializer = ListSerializer(String.serializer())

    // ------------------------------------------------------------------ sessions

    suspend fun startSession(
        mode: StudyMode,
        deckIds: Set<String>,
        allowEarlyLearningReview: Boolean = false,
    ): SessionStart {
        val now = timeProvider.nowUtcMillis()
        val settingsRow = settings.current()
        val learningDay = settings.calendar(settingsRow).learningDayOf(now).toString()

        db.sessionDao().endAllActive(now)

        val outcome = planQueue(
            deckIds = deckIds,
            learningDay = learningDay,
            now = now,
            dailyNewQuota = settingsRow.dailyNewSenseQuota,
            allowEarlyLearningReview = allowEarlyLearningReview,
        )
        val cardIds = outcome.plan.items.map { it.card.cardId }
        val session = SessionEntity(
            id = idFactory(),
            mode = mode.code,
            deckIdsJson = JsonCodec.encodeStrings(deckIds.toList()),
            startedAtUtcMillis = now,
            learningDay = learningDay,
            queueCardIdsJson = JsonCodec.json.encodeToString(cardIdsSerializer, cardIds),
            queueCursor = 0,
        )
        db.sessionDao().insert(session)
        // 复用规划阶段已经批量取到的发音事实，避免同一次快照再查一遍发音。
        val withPresentation = refreshPresentation(session, outcome.audioAvailability)
        return SessionStart(
            sessionId = session.id,
            mode = mode,
            presentation = withPresentation.presentation,
            queueSize = cardIds.size,
            nextAvailableUtcMillis = outcome.plan.nextAvailableUtcMillis,
            excludedCount = outcome.plan.excluded.size,
            audioExcludedCount = outcome.audioExcludedCount,
            promptBlockedCount = outcome.promptBlockedCount,
            excludedByReason = outcome.excludedByReason,
        )
    }

    /** Replan the unfinished session on a new day or a change of new-word sources. */
    suspend fun resumeSession(scope: Set<String>? = null): SessionStart? {
        val session = db.sessionDao().activeFormal() ?: return null
        val previousScope = JsonCodec.decodeStrings(session.deckIdsJson).toSet()
        val deckIds = scope ?: previousScope
        val now = timeProvider.nowUtcMillis()
        val settingsRow = settings.current()
        val learningDay = settings.calendar(settingsRow).learningDayOf(now).toString()
        var known: Map<String, AudioAvailability> = emptyMap()
        var promptBlocked = 0
        var excludedByReason: Map<String, Int> = emptyMap()
        var excludedCount = 0
        var audioExcluded = 0
        val current = if (session.learningDay != learningDay || deckIds != previousScope) {
            val outcome = planQueue(
                deckIds = deckIds,
                learningDay = learningDay,
                now = now,
                dailyNewQuota = settingsRow.dailyNewSenseQuota,
                allowEarlyLearningReview = false,
            )
            known = outcome.audioAvailability
            promptBlocked = outcome.promptBlockedCount
            excludedByReason = outcome.excludedByReason
            excludedCount = outcome.plan.excluded.size
            audioExcluded = outcome.audioExcludedCount
            // Keep today's completed slots. Their cursor is part of the unique rating ID,
            // and a learning card may already be due again when the source changes.
            val completed = if (session.learningDay == learningDay) {
                decodeQueue(session).take(session.queueCursor)
            } else {
                emptyList()
            }
            val rebuilt = session.copy(
                deckIdsJson = JsonCodec.encodeStrings(deckIds.toList()),
                learningDay = learningDay,
                queueCardIdsJson = JsonCodec.json.encodeToString(
                    cardIdsSerializer,
                    completed + outcome.plan.items.map { it.card.cardId },
                ),
                queueCursor = completed.size,
                currentPresentationCardId = null,
                currentPresentationId = null,
                revealed = false,
                version = session.version + 1,
            )
            db.sessionDao().update(rebuilt)
            rebuilt
        } else {
            session
        }
        // 同一学习日恢复时队列是旧快照：refreshPresentation 会重新核对听音卡与提示准入，
        // 已经不可用的听音卡不会出现在「继续学习」里（跳过不记分）。
        val refreshed = refreshPresentation(current, known)
        return SessionStart(
            sessionId = current.id,
            mode = StudyMode.fromCode(current.mode),
            presentation = refreshed.presentation,
            queueSize = refreshed.queueSize,
            nextAvailableUtcMillis = refreshed.nextAvailableUtcMillis,
            excludedCount = excludedCount,
            audioExcludedCount = audioExcluded,
            promptBlockedCount = promptBlocked,
            excludedByReason = excludedByReason,
        )
    }

    suspend fun endSession(sessionId: String) {
        db.sessionDao().end(sessionId, timeProvider.nowUtcMillis())
    }

    suspend fun sessionSnapshot(sessionId: String): SessionEntity? = db.sessionDao().byId(sessionId)

    /**
     * Returns the presentation the study screen must show, creating it (and bumping the session
     * version) when the cursor moved. Never mutates memory state.
     *
     * R04：听音卡在这里**再核对一次**发音可用性；不可用的直接跳过（不记分、不写事件）。
     */
    suspend fun currentPresentation(sessionId: String): Presentation? =
        refreshPresentation(db.sessionDao().byId(sessionId) ?: return null).presentation

    suspend fun reveal(sessionId: String, expectedVersion: Long): Presentation? =
        db.withWriteTransaction {
            val session = db.sessionDao().byId(sessionId) ?: throw StudyRejection.SessionNotFound(sessionId)
            if (session.endedAtUtcMillis != null) throw StudyRejection.SessionEnded(sessionId)
            if (session.version != expectedVersion) {
                throw StudyRejection.StaleVersion(session.version, expectedVersion)
            }
            val updated = session.copy(revealed = true, version = session.version + 1)
            saveProgress(session, updated)
            buildPresentation(updated, session.queueCursor, emptySet())
        }

    /**
     * R06：需要人工修正提示的卡片清单（默认只列当前会被拦下的卡）。
     *
     * 判定规则与队列准入完全一致（[PromptPolicy]），一次查询取全部行，不做逐卡查询。
     * 修好提示（`CatalogRepository.updateSense`）后这里会自动消失，队列也会重新放行。
     */
    suspend fun pendingPromptFixes(): List<PendingPromptFix> =
        db.studyDao().promptAuditRows().mapNotNull { it.toPromptFix() }

    // ------------------------------------------------------------------ rating

    /**
     * 正式评分。整笔操作在一个事务里完成，任何一条前置校验失败都抛 [StudyRejection] 且不写入任何数据：
     *
     *  1. 会话必须存在、未结束、且是正式会话（[StudyRejection.SessionNotFound] /
     *     [StudyRejection.SessionEnded] / [StudyRejection.WrongSessionMode]）；
     *  2. `presentationId`/`cardId` 必须是会话当前展示（[StudyRejection.StalePresentation]）；
     *  3. 必须已经翻面（[StudyRejection.NotRevealed]）；
     *  4. 同一展示不得重复评分（[StudyRejection.DuplicateRating]）；
     *  5. 会话版本必须匹配（[StudyRejection.StaleVersion]）；
     *  6. 听音卡必须仍然发音可用（[StudyRejection.AudioUnavailable]）。
     */
    suspend fun rate(
        sessionId: String,
        presentationId: String,
        cardId: String,
        rating: Rating,
        expectedVersion: Long,
        allowEarlyLearningReview: Boolean = false,
    ): RateResult = db.withWriteTransaction {
        // (1) 会话存在 / 未结束 / 模式匹配
        val session = db.sessionDao().byId(sessionId) ?: throw StudyRejection.SessionNotFound(sessionId)
        if (session.mode != StudyMode.FORMAL.code) {
            throw StudyRejection.WrongSessionMode(sessionId, session.mode, StudyMode.FORMAL.code)
        }
        if (session.endedAtUtcMillis != null) throw StudyRejection.SessionEnded(sessionId)

        // (2) 当前展示身份
        if (session.currentPresentationCardId != cardId || session.currentPresentationId != presentationId) {
            throw StudyRejection.StalePresentation(
                expectedPresentationId = session.currentPresentationId,
                actualPresentationId = presentationId,
                expectedCardId = session.currentPresentationCardId,
                actualCardId = cardId,
            )
        }

        // (3) 未翻面不得评分
        if (!session.revealed) throw StudyRejection.NotRevealed(presentationId)

        // (4) 同一展示只允许一次有效评分（唯一索引是数据库兜底，这里给出显式错误类型）
        if (db.reviewEventDao().byPresentation(presentationId) != null) {
            throw StudyRejection.DuplicateRating(presentationId)
        }

        // (5) 乐观锁：并发两次评分只允许一次成功
        if (session.version != expectedVersion) {
            throw StudyRejection.StaleVersion(session.version, expectedVersion)
        }

        val card = db.cardDao().byId(cardId) ?: throw StudyRejection.CardUnavailable(cardId, "卡片不存在")
        if (card.pausedAtUtcMillis != null) throw StudyRejection.CardUnavailable(cardId, "卡片已暂停")
        val sense = db.senseDao().byId(card.senseId) ?: throw StudyRejection.CardUnavailable(cardId, "词义不存在")
        if (sense.deletedAtUtcMillis != null) throw StudyRejection.CardUnavailable(cardId, "词义已在回收站")

        // (6) 听音卡：评分前再核一次发音可用性（快照可能已经过期）
        if (card.direction == CardDirection.AUDIO_TO_MEANING.code) {
            val availability = availabilityFor(listOf(cardId))[cardId] ?: NO_AVAILABILITY
            if (!availability.listeningCardAllowed) {
                throw StudyRejection.AudioUnavailable(cardId, availability.reason)
            }
        }

        val now = timeProvider.nowUtcMillis()
        val settingsRow = settings.current()
        val scheduler = FsrsScheduler(desiredRetention = settingsRow.desiredRetention)
        val calendar = settings.calendar(settingsRow)
        val learningDay = calendar.learningDayOf(now).toString()

        val memoryRow = db.memoryStateDao().byCard(cardId)
        val lastReview = memoryRow?.lastReviewUtcMillis
        if (lastReview != null && now < lastReview) {
            throw ClockRollbackException("设备时间早于该卡片上次复习时间，请先修正系统时钟")
        }
        if (lastReview != null && now == lastReview) {
            // Two ratings in the same millisecond are legal but must not fake a 0-day interval floor.
            // The scheduler handles elapsedDays = 0 exactly like the reference implementation.
        }

        val currentFsrs = memoryRow?.toFsrsCard() ?: FsrsCard.newCard(now)
        val result = scheduler.review(currentFsrs, rating, now)

        val revisionAfter = (memoryRow?.revision ?: 0L) + 1
        db.memoryStateDao().upsert(
            MemoryStateEntity(
                cardId = cardId,
                schedulerVersion = scheduler.configurationVersion,
                state = result.card.state.code,
                step = result.card.step,
                dueUtcMillis = result.card.dueUtcMillis,
                lastReviewUtcMillis = now,
                difficulty = result.card.difficulty,
                stability = result.card.stability,
                revision = revisionAfter,
            ),
        )
        rateFaultInjector(RateFaultPoint.AFTER_MEMORY_STATE)

        // Daily new-sense quota: the ledger is the source of truth. A sense that already has an entry
        // for an earlier learning day has been introduced and never consumes quota again; an undone
        // first rating deletes its entry, so a later re-rating consumes the quota again.
        val consumedQuota = db.ledgerDao().countForSense(sense.id) == 0
        if (consumedQuota) {
            db.ledgerDao().insert(
                DailyLedgerEntity(
                    learningDay = learningDay,
                    senseId = sense.id,
                    firstRatedAtUtcMillis = now,
                    cardId = cardId,
                ),
            )
        }
        rateFaultInjector(RateFaultPoint.AFTER_LEDGER)

        // Sibling isolation ledger for the lexeme of this sense.
        val sibling = db.siblingDao().entry(learningDay, sense.lexemeId)
        if (sibling == null) {
            db.siblingDao().insert(
                SiblingExposureEntity(
                    learningDay = learningDay,
                    lexemeId = sense.lexemeId,
                    firstRatedAtUtcMillis = now,
                    ratedCardCount = 1,
                ),
            )
        } else {
            db.siblingDao().increment(learningDay, sense.lexemeId)
        }
        rateFaultInjector(RateFaultPoint.AFTER_SIBLING)

        db.reviewEventDao().insert(
            ReviewEventEntity(
                eventId = presentationId,
                presentationId = presentationId,
                cardId = cardId,
                senseId = sense.id,
                sessionId = sessionId,
                direction = card.direction,
                rating = rating.value,
                reviewedAtUtcMillis = now,
                learningDay = learningDay,
                schedulerVersion = scheduler.configurationVersion,
                stateBefore = currentFsrs.state.code,
                stepBefore = currentFsrs.step,
                dueBeforeUtcMillis = currentFsrs.dueUtcMillis,
                lastReviewBeforeUtcMillis = currentFsrs.lastReviewUtcMillis,
                stabilityBefore = currentFsrs.stability,
                difficultyBefore = currentFsrs.difficulty,
                revisionBefore = memoryRow?.revision ?: 0L,
                stateAfter = result.card.state.code,
                stepAfter = result.card.step,
                dueAfterUtcMillis = result.card.dueUtcMillis,
                lastReviewAfterUtcMillis = now,
                stabilityAfter = result.card.stability,
                difficultyAfter = result.card.difficulty,
                revisionAfter = revisionAfter,
                consumedNewQuota = consumedQuota,
                elapsedDays = result.elapsedDays,
                intervalMillis = result.intervalMillis,
            ),
        )
        rateFaultInjector(RateFaultPoint.AFTER_REVIEW_EVENT)

        val cursor = cursorOf(session, presentationId)
        val advanced = session.copy(
            queueCursor = cursor + 1,
            currentPresentationCardId = null,
            currentPresentationId = null,
            revealed = false,
            version = session.version + 1,
        )
        val refreshed = refreshPresentation(advanced, persisted = session)
        RateResult.Applied(
            outcome = RatingOutcomeLite(
                presentationId = presentationId,
                cardId = cardId,
                rating = rating,
                nextDueUtcMillis = result.card.dueUtcMillis,
                intervalMillis = result.intervalMillis,
                consumedNewQuota = consumedQuota,
                isolatedLexemes = listOf(sense.lexemeId),
                revision = revisionAfter,
            ),
            next = refreshed.presentation,
        )
    }

    // ------------------------------------------------------------------ skip

    /**
     * Advances past the current card without scoring it. Nothing is written except the session cursor:
     * no review event, no practice event, no memory-state change, no quota consumption. Used for audio
     * cards whose playback failed (contract §13.2: “跳过不记分”) and for cards the queue snapshot has
     * to drop on the fly (R04/R06 准入失效).
     */
    suspend fun skipCurrentCard(sessionId: String, expectedVersion: Long): Presentation? =
        db.withWriteTransaction {
            val session = db.sessionDao().byId(sessionId) ?: return@withWriteTransaction null
            if (session.version != expectedVersion) {
                throw StudyRejection.StaleVersion(session.version, expectedVersion)
            }
            val cursor = session.queueCursor
            val advanced = session.copy(
                queueCursor = cursor + 1,
                currentPresentationCardId = null,
                currentPresentationId = null,
                revealed = false,
                version = session.version + 1,
            )
            refreshPresentation(advanced, persisted = session).presentation
        }

    // ------------------------------------------------------------------ undo

    suspend fun undoLastRating(sessionId: String, expectedVersion: Long): UndoResult = db.withWriteTransaction {
        val session = db.sessionDao().byId(sessionId) ?: return@withWriteTransaction UndoResult.Rejected("会话不存在")
        if (session.version != expectedVersion) {
            return@withWriteTransaction UndoResult.Rejected("会话已变化，请刷新后再撤销")
        }
        val event = db.reviewEventDao().latestActiveForSession(sessionId)
            ?: return@withWriteTransaction UndoResult.NothingToUndo

        // A later write to the same card makes this rating final.
        val latestForCard = db.reviewEventDao().latestForCard(event.cardId)
        if (latestForCard != null && latestForCard.eventId != event.eventId) {
            return@withWriteTransaction UndoResult.Rejected("该评分已被后续复习覆盖，无法撤销")
        }
        if (db.undoEventDao().countForReview(event.eventId) > 0) {
            return@withWriteTransaction UndoResult.Rejected("该评分已撤销过，不会重复回退")
        }

        if (event.revisionBefore == 0L) {
            db.memoryStateDao().delete(event.cardId)
        } else {
            db.memoryStateDao().upsert(
                MemoryStateEntity(
                    cardId = event.cardId,
                    schedulerVersion = event.schedulerVersion,
                    state = event.stateBefore,
                    step = event.stepBefore,
                    dueUtcMillis = event.dueBeforeUtcMillis,
                    lastReviewUtcMillis = event.lastReviewBeforeUtcMillis,
                    difficulty = event.difficultyBefore,
                    stability = event.stabilityBefore,
                    revision = event.revisionBefore,
                ),
            )
        }

        if (event.consumedNewQuota) {
            val ledger = db.ledgerDao().entry(event.learningDay, event.senseId)
            if (ledger != null && ledger.firstRatedAtUtcMillis == event.reviewedAtUtcMillis) {
                db.ledgerDao().delete(event.learningDay, event.senseId)
            }
        }

        val card = db.cardDao().byId(event.cardId)
        val sense = card?.let { db.senseDao().byId(it.senseId) }
        if (sense != null) {
            db.siblingDao().decrement(event.learningDay, sense.lexemeId)
            db.siblingDao().deleteIfEmpty(event.learningDay, sense.lexemeId)
        }

        db.reviewEventDao().markUndone(event.eventId)
        db.undoEventDao().insert(
            UndoEventEntity(
                id = idFactory(),
                reviewEventId = event.eventId,
                sessionId = sessionId,
                undoneAtUtcMillis = timeProvider.nowUtcMillis(),
                restoredPresentationId = event.presentationId,
            ),
        )

        val cursor = parseCursor(event.presentationId).coerceAtLeast(0)
        // Undo restores the presentation with a fresh id: `review_events.presentationId` is unique, so
        // re-rating the same card at the same cursor must not collide with the undone event's id.
        val restoredPresentationId = "${event.presentationId}#${db.undoEventDao().count() + 1}"
        val restored = session.copy(
            queueCursor = cursor,
            currentPresentationCardId = event.cardId,
            currentPresentationId = restoredPresentationId,
            revealed = true,
            version = session.version + 1,
        )
        saveProgress(session, restored)
        UndoResult.Undone(buildPresentation(restored, cursor, emptySet(), forceCardId = event.cardId))
    }

    // ------------------------------------------------------------------ practice

    suspend fun startPracticeSession(mode: StudyMode, deckIds: Set<String>): SessionStart {
        require(mode != StudyMode.FORMAL) { "正式会话请使用 startSession" }
        val now = timeProvider.nowUtcMillis()
        val learningDay = settings.calendar().learningDayOf(now).toString()

        val rawRows = db.studyDao().practiceCards(deckIds.isEmpty(), deckIds.toList())
        val audioCardIds = rawRows.mapNotNull { it.prompt.audioCardId() }
        val audioAvailability = availabilityFor(audioCardIds)
        val blockedIds = rawRows.mapNotNullTo(hashSetOf()) { row ->
            row.prompt.cardId.takeIf { row.prompt.promptCheck()?.blocksCard == true }
        }
        val rows = rawRows.filter { row ->
            val prompt = row.prompt
            prompt.cardId !in blockedIds &&
                (prompt.direction != CardDirection.AUDIO_TO_MEANING.code ||
                    audioAvailability[prompt.cardId]?.listeningCardAllowed == true)
        }

        val cardIds = if (mode == StudyMode.WEAK_PRACTICE) {
            val weak = db.studyDao().weakSenseIds(WEAK_LAPSE_THRESHOLD).toHashSet()
            rows.filter { it.prompt.senseId in weak }
                .sortedWith(compareBy({ it.lexemeId }, { it.prompt.cardId }))
                .map { it.prompt.cardId }
        } else {
            rows.filter { it.pausedAtUtcMillis == null }
                .sortedWith(compareBy({ it.lexemeId }, { it.prompt.direction }, { it.prompt.cardId }))
                .map { it.prompt.cardId }
        }

        val session = SessionEntity(
            id = idFactory(),
            mode = mode.code,
            deckIdsJson = JsonCodec.encodeStrings(deckIds.toList()),
            startedAtUtcMillis = now,
            learningDay = learningDay,
            queueCardIdsJson = JsonCodec.json.encodeToString(cardIdsSerializer, cardIds),
        )
        db.withWriteTransaction {
            db.sessionDao().endActivePractice(now)
            db.sessionDao().insert(session)
        }
        val refreshed = refreshPresentation(session, audioAvailability)

        // 与正式队列同一口径：promptBlockedCount == excludedByReason["prompt_unsafe"]。
        val audioBlockedIds = audioCardIds
            .filterNot { audioAvailability[it]?.listeningCardAllowed == true }
            .toSet()
        val pausedIds = rawRows.filter { it.pausedAtUtcMillis != null }.map { it.prompt.cardId }.toSet()
        val excludedByReason = mapOf(
            ExclusionReason.PROMPT_UNSAFE.code to blockedIds.size,
            ExclusionReason.AUDIO_UNAVAILABLE.code to (audioBlockedIds - blockedIds).size,
            ExclusionReason.PAUSED.code to (pausedIds - blockedIds - audioBlockedIds).size,
        )
        return SessionStart(
            sessionId = session.id,
            mode = mode,
            presentation = refreshed.presentation,
            queueSize = cardIds.size,
            nextAvailableUtcMillis = null,
            excludedCount = rawRows.size - rows.size,
            audioExcludedCount = audioBlockedIds.size,
            promptBlockedCount = blockedIds.size,
            excludedByReason = excludedByReason,
        )
    }

    /**
     * Practice rating: writes a practice event only. Memory state, review events, the daily ledger and
     * sibling isolation are provably untouched (contract §1, P1-04).
     *
     * R07 的同一套前置校验照样生效（会话/模式/展示身份/未翻面/版本/发音可用性），只是**不写**正式数据。
     */
    suspend fun ratePractice(
        sessionId: String,
        presentationId: String,
        cardId: String,
        rating: Rating,
        expectedVersion: Long,
    ): RateResult = db.withWriteTransaction {
        val session = db.sessionDao().byId(sessionId) ?: throw StudyRejection.SessionNotFound(sessionId)
        if (session.mode == StudyMode.FORMAL.code) {
            throw StudyRejection.WrongSessionMode(sessionId, session.mode, "practice")
        }
        if (session.endedAtUtcMillis != null) throw StudyRejection.SessionEnded(sessionId)
        if (session.currentPresentationId != presentationId || session.currentPresentationCardId != cardId) {
            throw StudyRejection.StalePresentation(
                expectedPresentationId = session.currentPresentationId,
                actualPresentationId = presentationId,
                expectedCardId = session.currentPresentationCardId,
                actualCardId = cardId,
            )
        }
        if (!session.revealed) throw StudyRejection.NotRevealed(presentationId)
        if (session.version != expectedVersion) {
            throw StudyRejection.StaleVersion(session.version, expectedVersion)
        }
        val card = db.cardDao().byId(cardId) ?: throw StudyRejection.CardUnavailable(cardId, "卡片不存在")
        if (card.direction == CardDirection.AUDIO_TO_MEANING.code) {
            val availability = availabilityFor(listOf(cardId))[cardId] ?: NO_AVAILABILITY
            if (!availability.listeningCardAllowed) {
                throw StudyRejection.AudioUnavailable(cardId, availability.reason)
            }
        }

        val now = timeProvider.nowUtcMillis()
        val learningDay = settings.calendar().learningDayOf(now).toString()
        db.practiceEventDao().insert(
            PracticeEventEntity(
                id = idFactory(),
                cardId = cardId,
                sessionId = sessionId,
                mode = session.mode,
                rating = rating.value,
                reviewedAtUtcMillis = now,
                learningDay = learningDay,
            ),
        )

        val cursor = cursorOf(session, presentationId)
        val advanced = session.copy(
            queueCursor = cursor + 1,
            queueCardIdsJson = if (rating == Rating.AGAIN) {
                JsonCodec.encodeStrings(decodeQueue(session) + cardId)
            } else {
                session.queueCardIdsJson
            },
            currentPresentationCardId = null,
            currentPresentationId = null,
            revealed = false,
            version = session.version + 1,
        )
        val refreshed = refreshPresentation(advanced, persisted = session)
        RateResult.Applied(
            outcome = RatingOutcomeLite(
                presentationId = presentationId,
                cardId = cardId,
                rating = rating,
                nextDueUtcMillis = 0L,
                intervalMillis = 0L,
                consumedNewQuota = false,
                isolatedLexemes = emptyList(),
                revision = 0L,
            ),
            next = refreshed.presentation,
        )
    }

    // ------------------------------------------------------------------ home metrics

    data class HomeMetrics(
        val dueReviews: Int,
        val dueLearning: Int,
        val newSensesAvailable: Int,
        val newQuotaRemaining: Int,
        val introducedToday: Int,
        val totalSenses: Int,
        val weakCount: Int,
        val hasAnySense: Boolean,
        val nextAvailableUtcMillis: Long?,
    )

    suspend fun homeMetrics(deckIds: Set<String> = emptySet()): HomeMetrics {
        val now = timeProvider.nowUtcMillis()
        val settingsRow = settings.current()
        val learningDay = settings.calendar(settingsRow).learningDayOf(now).toString()
        val studyDao = db.studyDao()
        val scope = deckIds.toList()
        val all = scope.isEmpty()
        val audio = AudioFeatureGate.pronunciationEnabled
        return db.withReadTransaction {
            val introducedToday = db.ledgerDao().countForDay(learningDay)
            val quota = (settingsRow.dailyNewSenseQuota - introducedToday).coerceAtLeast(0)
            val isolated = db.siblingDao().isolatedLexemes(learningDay).toHashSet()
            val total = studyDao.homeSenseCount(all, scope, audio)
            val scheduled = studyDao.scheduledHomeCards(all, scope, audio)
            val availability = availabilityFor(scheduled.mapNotNull { it.prompt.audioCardId() })
            var reviews = 0
            var learning = 0
            var nextDue: Long? = null
            for (row in scheduled) {
                val inLearningFlow = row.lastReviewUtcMillis != null &&
                    (row.state == FsrsState.LEARNING.code || row.state == FsrsState.RELEARNING.code)
                if (row.lexemeId in isolated && !inLearningFlow) continue
                if (!row.prompt.allowed(availability)) continue
                if (row.dueUtcMillis > now) {
                    if (nextDue == null || row.dueUtcMillis < nextDue) nextDue = row.dueUtcMillis
                } else {
                    when (row.state) {
                        FsrsState.REVIEW.code -> reviews++
                        FsrsState.LEARNING.code, FsrsState.RELEARNING.code -> learning++
                    }
                }
            }
            HomeMetrics(
                dueReviews = reviews,
                dueLearning = learning,
                newSensesAvailable = countAvailableNewSenses(scope, isolated, quota),
                newQuotaRemaining = quota,
                introducedToday = introducedToday,
                totalSenses = total,
                weakCount = studyDao.weakCardCount(WEAK_LAPSE_THRESHOLD, all, scope),
                hasAnySense = total > 0 || (!all && studyDao.hasLearnedCards(audio)),
                nextAvailableUtcMillis = nextDue,
            )
        }
    }

    private suspend fun countAvailableNewSenses(scope: List<String>, isolated: Set<String>, quota: Int): Int {
        val selected = HashSet<String>()
        var firstRow = Long.MIN_VALUE
        while (selected.size < quota) {
            val page = db.studyDao().newHomeCards(
                scope.isEmpty(), scope, AudioFeatureGate.pronunciationEnabled, firstRow, HOME_PAGE_SIZE,
            )
            val availability = availabilityFor(page.mapNotNull { it.prompt.audioCardId() })
            for (row in page) {
                if (row.lexemeId in isolated || row.prompt.senseId in selected) continue
                if (row.prompt.allowed(availability)) selected += row.prompt.senseId
                if (selected.size == quota) return quota
            }
            if (page.size < HOME_PAGE_SIZE || page.last().cursor == Long.MAX_VALUE) break
            firstRow = page.last().cursor + 1
        }
        return selected.size
    }

    private fun PromptAuditRow.audioCardId(): String? = cardId.takeIf { direction == CardDirection.AUDIO_TO_MEANING.code }

    private fun PromptAuditRow.allowed(audio: Map<String, AudioAvailability>): Boolean =
        if (direction == CardDirection.AUDIO_TO_MEANING.code) audio[cardId]?.listeningCardAllowed == true
        else promptCheck()?.blocksCard != true

    fun observeDeckStats(): Flow<List<com.mustayot.recall.data.db.DeckStatsRow>> =
        db.studyDao().observeDeckStats(timeProvider.nowUtcMillis())

    // ------------------------------------------------------------------ internals

    private class RefreshResult(
        val presentation: Presentation?,
        val queueSize: Int,
        val nextAvailableUtcMillis: Long?,
    )

    /** 规划结果：队列计划 + 已经批量取到的发音结论 + 被提示判定拦下的卡（R04/R06）。 */
    private class PlanOutcome(
        val plan: QueuePlan,
        val audioAvailability: Map<String, AudioAvailability>,
        val audioExcludedCount: Int,
        /** 与 `plan.excluded.count { it.reason == PROMPT_UNSAFE }` 严格相等的统计值。 */
        val promptBlockedCount: Int,
        val excludedByReason: Map<String, Int>,
    )

    /**
     * 批量取发音结论。**这是唯一允许调用 [PronunciationFactsProvider] 的入口**，
     * 并且按批次整批查询（900 个 id 一批，规避 SQLite 绑定变量上限），绝不逐卡调用。
     */
    private suspend fun availabilityFor(cardIds: List<String>): Map<String, AudioAvailability> {
        if (!AudioFeatureGate.pronunciationEnabled) return emptyMap()
        val wanted = cardIds.distinct()
        if (wanted.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, AudioAvailability>(wanted.size)
        wanted.chunked(FACTS_BATCH_SIZE).forEach { batch ->
            val facts = pronunciationFacts.factsForCards(batch)
            batch.forEach { id ->
                // 取不到事实 = 不可用；绝不默认当作可用。
                result[id] = PronunciationPolicy.evaluate(facts[id] ?: NO_FACTS)
            }
        }
        return result
    }

    /** A rating can advance, skip siblings and present a card in a single transaction.
     * Only rewrite the potentially large queue when it actually changes. */
    private suspend fun saveProgress(before: SessionEntity, after: SessionEntity) {
        if (before === after) return
        if (before.queueCardIdsJson != after.queueCardIdsJson) {
            db.sessionDao().update(after)
        } else {
            db.sessionDao().updateProgress(
                after.id, after.queueCursor, after.currentPresentationCardId,
                after.currentPresentationId, after.revealed, after.version,
            )
        }
    }

    private suspend fun refreshPresentation(
        session: SessionEntity,
        knownAudio: Map<String, AudioAvailability> = emptyMap(),
        persisted: SessionEntity = session,
    ): RefreshResult {
        var working = session
        var queue = decodeQueue(working)
        var cursor = working.queueCursor

        // Extend the queue with cards that became due while studying (e.g. 1m/10m steps).
        if (working.mode == StudyMode.FORMAL.code && cursor >= queue.size) {
            val extended = extendQueue(working, queue)
            if (extended.size != queue.size) {
                queue = extended
                working = working.copy(
                    queueCardIdsJson = JsonCodec.json.encodeToString(cardIdsSerializer, queue),
                )
            }
        }
        if (cursor >= queue.size) {
            saveProgress(persisted, working)
            return RefreshResult(null, queue.size, nextAvailableUtcMillis(queue))
        }

        // Only validate audio in the window that can supply the current card. A
        // long practice session should not reload its entire tail after each rating.
        val pronunciationEnabled = AudioFeatureGate.pronunciationEnabled
        var audioEnd = cursor
        var blockedAudio = emptySet<String>()
        val checked = mutableMapOf<String, AudioAvailability>()

        // Re-validate sibling isolation at presentation time: the queue is a snapshot, so a sibling
        // rated moments ago may have isolated the next card after planning.
        val isolated = db.siblingDao().isolatedLexemes(working.learningDay).toSet()
        var currentContent: CardContentRow? = null
        while (cursor < queue.size) {
            val candidate = queue[cursor]
            if (pronunciationEnabled && cursor >= audioEnd) {
                audioEnd = minOf(cursor + CARD_ID_QUERY_BATCH, queue.size)
                val audioIds = db.studyDao().audioCardIdsAmong(queue.subList(cursor, audioEnd))
                val missing = (audioIds + candidate).filterNot { it in knownAudio || it in checked }
                checked.putAll(availabilityFor(missing))
                blockedAudio = audioIds.filterTo(hashSetOf()) {
                    (knownAudio[it] ?: checked[it])?.listeningCardAllowed != true
                }
            }
            if (candidate in blockedAudio) {
                cursor++
                continue
            }
            val content = if (!pronunciationEnabled || isolated.isNotEmpty()) {
                db.studyDao().content(candidate)
            } else {
                null
            }
            if ((!pronunciationEnabled && content?.direction == CardDirection.AUDIO_TO_MEANING.code) ||
                isBlockedBySiblingIsolation(candidate, content?.lexemeId, isolated)
            ) {
                cursor++
                continue
            }
            currentContent = content
            break
        }
        if (cursor != working.queueCursor) {
            working = working.copy(queueCursor = cursor)
        }
        if (cursor >= queue.size) {
            saveProgress(persisted, working)
            return RefreshResult(null, queue.size, nextAvailableUtcMillis(queue))
        }

        val cardId = queue[cursor]
        val cardAvailability = knownAudio[cardId] ?: checked[cardId] ?: availabilityFor(listOf(cardId))[cardId] ?: NO_AVAILABILITY
        val slotId = presentationId(working, cursor, cardId)
        val savedId = working.currentPresentationId?.takeIf {
            working.currentPresentationCardId == cardId && (it == slotId || it.startsWith("$slotId#"))
        }
        val candidateId = savedId ?: slotId
        // 已撤销的评分仍保留在历史里，重新展示时必须避开它占用的唯一 ID。
        val wasUndone = working.mode == StudyMode.FORMAL.code &&
            db.reviewEventDao().byPresentation(candidateId)?.undone == true
        if (savedId == null || wasUndone) {
            val nextVersion = working.version + 1
            working = working.copy(
                currentPresentationCardId = cardId,
                currentPresentationId = if (wasUndone) "$slotId#v$nextVersion" else candidateId,
                revealed = savedId != null && working.revealed,
                version = nextVersion,
            )
        }
        saveProgress(persisted, working)
        val presentation = buildPresentation(
            working,
            cursor,
            isolated,
            forceCardId = cardId,
            availability = cardAvailability,
            contentRow = currentContent,
            queueSize = queue.size,
        )
        return RefreshResult(presentation, queue.size, null)
    }

    /**
     * A card is blocked by sibling isolation when its lexeme already had a formal rating today and the
     * card itself has not entered a learning flow (contract §1: learning-state cards keep their own due).
     */
    private suspend fun isBlockedBySiblingIsolation(cardId: String, lexemeId: String?, isolated: Set<String>): Boolean {
        if (lexemeId !in isolated) return false
        val memory = db.memoryStateDao().byCard(cardId) ?: return true
        memory.lastReviewUtcMillis ?: return true
        val inLearningFlow = memory.state == FsrsState.LEARNING.code || memory.state == FsrsState.RELEARNING.code
        return !inLearningFlow
    }

    private suspend fun extendQueue(session: SessionEntity, current: List<String>): List<String> {
        val now = timeProvider.nowUtcMillis()
        val settingsRow = settings.current()
        val deckIds = JsonCodec.decodeStrings(session.deckIdsJson).toSet()
        val outcome = planQueue(
            deckIds = deckIds,
            learningDay = session.learningDay,
            now = now,
            dailyNewQuota = settingsRow.dailyNewSenseQuota,
            allowEarlyLearningReview = false,
        )
        val existing = current.toSet()
        val additions = outcome.plan.items.map { it.card.cardId }.filterNot { it in existing }
        return if (additions.isEmpty()) current else current + additions
    }

    private suspend fun nextAvailableUtcMillis(queue: List<String>): Long? {
        if (queue.isEmpty()) return null
        val now = timeProvider.nowUtcMillis()
        return queue.chunked(CARD_ID_QUERY_BATCH)
            .mapNotNull { ids -> db.memoryStateDao().earliestDueAfter(ids, now) }
            .minOrNull()
    }

    private suspend fun buildPresentation(
        session: SessionEntity,
        cursor: Int,
        isolated: Set<String>,
        forceCardId: String? = null,
        availability: AudioAvailability? = null,
        contentRow: CardContentRow? = null,
        queueSize: Int = decodeQueue(session).size,
    ): Presentation? {
        val cardId = forceCardId ?: session.currentPresentationCardId ?: return null
        val row = contentRow ?: db.studyDao().content(cardId) ?: return null
        val direction = CardDirection.fromCode(row.direction)
        val audio = availability ?: availabilityFor(listOf(cardId))[cardId] ?: NO_AVAILABILITY
        val content = CardContent(
            word = row.word,
            kind = row.kind,
            pos = PartOfSpeech.fromCode(row.pos),
            meaningZh = row.meaningZh,
            definitionEn = row.definitionEn,
            exampleEn = row.exampleEn,
            exampleZh = row.exampleZh,
            collocations = JsonCodec.decodeStrings(row.collocationsJson),
            synonymNotes = JsonCodec.decodeSynonymNotes(row.synonymNotesJson),
            antonyms = JsonCodec.decodeStrings(row.antonymsJson),
            commonErrors = JsonCodec.decodeStrings(row.commonErrorsJson),
            register = row.register,
            ipaUs = row.ipaUs,
            pronunciationId = row.pronunciationId,
            pronunciationVerification = row.pronunciationStatus,
            audioRelativePath = row.audioRelativePath,
            audioSha256 = row.audioSha256,
            audioVerification = row.audioVarianceStatus,
            promptEnToZh = row.promptEnToZh,
            promptZhToEn = row.promptZhToEn,
            sources = JsonCodec.decodeSources(row.sourcesJson),
            requiresAuditedRecording = row.ambiguousPronunciation > 0,
            lexemeSenseCount = row.lexemeSenseCount,
        )
        return Presentation(
            presentationId = session.currentPresentationId
                ?: presentationId(session, cursor, cardId),
            sessionId = session.id,
            cardId = cardId,
            senseId = row.senseId,
            direction = direction,
            content = content,
            revealed = session.revealed,
            sessionVersion = session.version,
            cursor = cursor,
            queueSize = queueSize,
            siblingException = cardId in isolated || row.lexemeId in isolated,
            audioAvailable = audio.playable,
            audioReason = audio.reason,
            audioSourceKind = audio.kind.name.lowercase(),
            listeningAllowed = audio.listeningCardAllowed,
        )
    }

    private suspend fun planQueue(
        deckIds: Set<String>,
        learningDay: String,
        now: Long,
        dailyNewQuota: Int,
        allowEarlyLearningReview: Boolean,
    ): PlanOutcome {
        val rows = db.studyDao().formalCards(
            learningDay, deckIds.isEmpty(), deckIds.toList(), AudioFeatureGate.pronunciationEnabled,
        )
        val audioCardIds = rows.mapNotNull { it.prompt.audioCardId() }
        val audioAvailability = availabilityFor(audioCardIds)

        // Screen each direction before selecting the preferred card for a new sense.
        val promptBlocked = mutableListOf<ExcludedCard>()
        val cards = ArrayList<QueueCard>(rows.size)
        for (row in rows) {
            val prompt = row.prompt
            if (prompt.promptCheck()?.blocksCard == true) {
                promptBlocked += ExcludedCard(prompt.cardId, prompt.senseId, ExclusionReason.PROMPT_UNSAFE)
            } else {
                cards += row.toQueueCard(audioAvailability[prompt.cardId]?.listeningCardAllowed == true)
            }
        }
        val plan = planner.plan(
            nowUtcMillis = now,
            cards = cards,
            learningDay = learningDay,
            isolatedLexemeIds = db.siblingDao().isolatedLexemes(learningDay).toSet(),
            dailyNewQuota = dailyNewQuota,
            newSensesIntroducedToday = db.ledgerDao().countForDay(learningDay),
            allowEarlyLearningReview = allowEarlyLearningReview,
        ).let { planned ->
            if (promptBlocked.isEmpty()) {
                planned
            } else {
                planned.copy(excluded = planned.excluded + promptBlocked)
            }
        }
        return PlanOutcome(
            plan = plan,
            audioAvailability = audioAvailability,
            audioExcludedCount = audioAvailability.values.count { !it.listeningCardAllowed },
            promptBlockedCount = promptBlocked.size,
            excludedByReason = plan.excluded.groupingBy { it.reason.code }.eachCount(),
        )
    }

    private fun FormalCardRow.toQueueCard(listeningAllowed: Boolean): QueueCard {
        val state = state?.let { FsrsState.fromCode(it) }
        return QueueCard(
            cardId = prompt.cardId,
            senseId = prompt.senseId,
            lexemeId = lexemeId,
            direction = CardDirection.fromCode(prompt.direction),
            state = state ?: FsrsState.LEARNING,
            step = step ?: 0,
            // A card without a memory state is available now; 0 keeps it out of the
            // "next available later" calculation.
            dueUtcMillis = dueUtcMillis ?: 0L,
            stability = stability,
            difficulty = difficulty,
            lastReviewUtcMillis = lastReviewUtcMillis,
            senseEverRated = senseEverRated,
            deckId = deckId.orEmpty(),
            senseIntroducedToday = introducedToday,
            senseIntroducedAnyDay = introducedAnyDay,
            hasPlayableAudio = listeningAllowed,
            paused = pausedAtUtcMillis != null,
        )
    }

    /** R06：审计行的提示判定。 */
    private fun PromptAuditRow.toPromptFix(): PendingPromptFix? {
        val result = promptCheck() ?: return null
        if (!result.blocksCard) return null
        val cardDirection = CardDirection.fromCode(direction)
        return PendingPromptFix(
            cardId = cardId,
            senseId = senseId,
            word = word,
            direction = cardDirection,
            meaningZh = meaningZh,
            prompt = if (cardDirection == CardDirection.EN_TO_ZH) promptEnToZh else promptZhToEn,
            verdict = result.verdict,
            reason = result.reason,
        )
    }

    // Only the audit screen needs a PendingPromptFix. Planning just needs the verdict.
    private fun PromptAuditRow.promptCheck(): PromptSafetyResult? = when (CardDirection.fromCode(direction)) {
        CardDirection.EN_TO_ZH -> PromptPolicy.checkEnToZh(meaningZh, promptEnToZh, lexemeSenseCount)
        CardDirection.ZH_TO_EN -> PromptPolicy.checkZhToEn(word, promptZhToEn, lexemeSenseCount)
        CardDirection.AUDIO_TO_MEANING -> null
    }

    private class DecodedQueue(val json: String, val ids: List<String>)

    // A cursor or reveal changes the session version without changing the queue. Match
    // the entire serialized value so replacements, including equal-length ones, win.
    @Volatile private var lastQueue: DecodedQueue? = null

    private fun decodeQueue(session: SessionEntity): List<String> {
        val json = session.queueCardIdsJson
        lastQueue?.let { if (it.json == json) return it.ids }
        val ids = JsonCodec.decodeStrings(json)
        lastQueue = DecodedQueue(json, ids)
        return ids
    }

    /**
     * A presentation id must stay unique for the whole life of a session, **including** queue rebuilds
     * on a new learning day (the cursor restarts at 0 then), so it carries the learning day.
     */
    private fun presentationId(session: SessionEntity, cursor: Int, cardId: String): String =
        "${session.id}|${session.learningDay}|$cursor|$cardId"

    private fun cursorOf(session: SessionEntity, presentationId: String): Int =
        parseCursor(presentationId).takeIf { it >= 0 } ?: session.queueCursor

    private fun parseCursor(presentationId: String): Int {
        val parts = presentationId.split('|')
        return if (parts.size == 4) parts[2].toIntOrNull() ?: -1 else -1
    }

    private fun MemoryStateEntity.toFsrsCard(): FsrsCard = FsrsCard(
        state = FsrsState.fromCode(state),
        step = step,
        stability = stability,
        difficulty = difficulty,
        dueUtcMillis = dueUtcMillis,
        lastReviewUtcMillis = lastReviewUtcMillis,
    )

    companion object {
        private const val HOME_PAGE_SIZE = 128

        /** Contract §13.3: a card is "weak" after 8 forgotten Review-stage ratings. */
        const val WEAK_LAPSE_THRESHOLD: Int = 8

        /**
         * 发音事实的批量上限（不是「每次查一张」）。取 900 是为了留在 SQLite 绑定变量上限之内，
         * 正常规模下一次快照只需要一次 [PronunciationFactsProvider.factsForCards]。
         */
        const val FACTS_BATCH_SIZE: Int = 900

        /** `cards.id IN (...)` 的分块大小（SQLite 绑定变量上限 999，留出余量）。 */
        const val CARD_ID_QUERY_BATCH: Int = 500
    }
}
