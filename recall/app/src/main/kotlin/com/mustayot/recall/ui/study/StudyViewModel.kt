package com.mustayot.recall.ui.study

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.SourceRef
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.fsrs.FsrsCard
import com.mustayot.recall.core.fsrs.FsrsScheduler
import com.mustayot.recall.core.fsrs.FsrsState
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.ui.IntervalFormatter
import com.mustayot.recall.data.Presentation
import com.mustayot.recall.data.RateResult
import com.mustayot.recall.data.SessionStart
import com.mustayot.recall.data.StaleStateException
import com.mustayot.recall.data.StudyRejection
import com.mustayot.recall.data.UndoResult
import com.mustayot.recall.data.db.MemoryStateEntity
import com.mustayot.recall.ui.audio.StudyAudioPlayback
import com.mustayot.recall.ui.audio.StudyAudioResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 听音播放状态。听音卡没成功播放过就不允许评分。 */
enum class AudioUiState { IDLE, PLAYING, PLAYED, FAILED }

/**
 * 评分成功后的**离场快照**（V1.1 契约 §4 / §5.2）。
 *
 * 只在评分事务**明确成功**之后才创建：页面用它做 250–280ms 的离场动画，
 * 期间它是只读的、无交互、无障碍语义被清空；业务上评分早已提交完成，动画只是投影。
 * 期间新卡正文不得渲染，避免提前暴露答案。
 */
data class CardExitState(
    val snapshot: Presentation,
    /** Again 向左离场，其余向右。 */
    val ratingIsAgain: Boolean,
    /** 离场期间仍是这张卡自己的来源列表（避免离场中「来源」区块突然消失）。 */
    val sources: List<SourceRef> = emptyList(),
)

data class StudyUiState(
    val loading: Boolean = true,
    val busy: Boolean = false,
    val mode: StudyMode = StudyMode.FORMAL,
    val sessionId: String? = null,
    val presentation: Presentation? = null,
    val revealed: Boolean = false,
    /** 评分/撤销必须回传的会话版本号，来自 Presentation.sessionVersion。 */
    val version: Long = 0L,
    val cursor: Int = 0,
    val queueSize: Int = 0,
    /** 四档评分的真实预计间隔文案（FsrsScheduler 试算，不是演示数字）。 */
    val intervals: Map<Rating, String> = emptyMap(),
    val sources: List<SourceRef> = emptyList(),
    /**
     * R04：发音可用性**全部来自 [Presentation]**（仓储层用 `PronunciationPolicy` 判定），
     * UI 不再自己拼「录音已审听 / TTS 可用」之类的条件。
     */
    val audioAvailable: Boolean = false,
    /** 不可用/降级的中文原因，由仓储给出；可用且是真人录音时为 null。 */
    val audioReason: String? = null,
    /** `recording` / `tts` / `none`，界面必须如实标注来源。 */
    val audioSourceKind: String? = null,
    /** 本卡是否被允许进入正式听音队列（队列已过滤，这里只用于如实展示）。 */
    val listeningAllowed: Boolean = false,
    val audioState: AudioUiState = AudioUiState.IDLE,
    val audioPlayedOnce: Boolean = false,
    /** 上一次播放失败的具体原因（与「发音不可用」的原因分开，避免互相覆盖）。 */
    val audioPlaybackError: String? = null,
    /**
     * 一次成功播放的如实说明（R2-02）：离线缓存 / 已获取美式音频 / 语音合成（后备）。
     * 与 [audioPlaybackError] 互斥，播放失败时清空。
     */
    val audioNotice: String? = null,
    /** R04：本次快照因发音不可用被排除的听音卡数量。 */
    val audioExcludedCount: Int = 0,
    /** R06：本次快照因提示不合规被拦下的卡片数量。 */
    val promptBlockedCount: Int = 0,
    /**
     * 评分成功后的离场快照；非 null 时页面只渲染这张只读快照，**不渲染新卡正文**。
     * 动画结束后由页面调用 [StudyViewModel.onCardExitFinished] 清空。
     */
    val exit: CardExitState? = null,
    /** 展示身份切换计数：每次换成另一张卡（或进入完成态）都 +1，页面用它重启动画。 */
    val switchToken: Long = 0L,
    /** 本次切换是否允许播放入场动画（只有评分成功后才会是 true；撤销/刷新一律瞬切）。 */
    val animateEnter: Boolean = false,
    /**
     * 动画世代（V1.1 §4「epoch」）。
     *
     * 导航、撤销、恢复、生命周期变化、权威状态刷新都会 +1，旧世代的离场 ACK 一律作废，
     * 不允许跨重进重播；ACK 只能消费一次（[onCardExitFinished]）。
     */
    val epoch: Long = 0L,
    val finished: Boolean = false,
    val finishedDetail: String? = null,
    val error: String? = null,
    val lastError: String? = null,
) {
    /** 发音来源的中文标注：真人录音 / 语音合成 / 无。绝不把 TTS 说成真人录音。 */
    val audioSourceLabel: String
        get() = when (audioSourceKind) {
            "recording" -> "真人录音（美式）"
            "tts" -> "语音合成（离线美式，非真人录音）"
            "none" -> "无可用发音"
            else -> if (audioAvailable) "发音来源未知" else "无可用发音"
        }

    val progressText: String
        get() = if (queueSize <= 0) "0/0" else "${(cursor + 1).coerceAtMost(queueSize)}/$queueSize"

    val progressFraction: Float
        get() = if (queueSize <= 0) 0f else (cursor.toFloat() / queueSize.toFloat()).coerceIn(0f, 1f)

    val isPractice: Boolean get() = mode != StudyMode.FORMAL

    /** 听音卡的成功播放是评分前置条件；播放失败必须说明原因并且不给评分。 */
    val canRate: Boolean
        get() = revealed && !busy && presentation != null &&
            // 离场/入场动画期间（transitioning）新卡不可提交，避免动画里再插一笔评分。
            exit == null &&
            (presentation.direction != CardDirection.AUDIO_TO_MEANING || audioPlayedOnce)
}

/**
 * 学习页状态机：正式学习（FSRS）与自由/薄弱练习共用同一套界面，评分走不同的仓库方法。
 *
 * - 评分前必须翻面；撤销只能撤销本会话最近一次评分。
 * - 时钟回拨时拒绝评分并提示修正系统时钟，不写任何数据。
 * - R04：发音可用性**只读** [Presentation.audioAvailable] / `audioReason` / `audioSourceKind` /
 *   `listeningAllowed`，界面不再用 `PronunciationResolver` 之类的近似判断自己拼条件。
 * - R07：评分拒绝按 [StudyRejection] 的具体类型给中文提示（旧 [StaleStateException] 分支保留兜底）。
 */
class StudyViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(StudyUiState())
    val state: StateFlow<StudyUiState> = _state.asStateFlow()

    private var deckIds: Set<String> = emptySet()
    private var started = false
    private var activeStartedAt: Long? = null

    fun startIfNeeded(mode: StudyMode, deckIds: Set<String>, resume: Boolean) {
        if (started) return
        started = true
        this.deckIds = deckIds
        _state.update { it.copy(loading = true, error = null, mode = mode) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val session: SessionStart? = when {
                        mode != StudyMode.FORMAL -> container.study.startPracticeSession(mode, deckIds)
                        resume -> container.study.resumeSession(deckIds) ?: container.study.startSession(mode, deckIds)
                        else -> container.study.startSession(mode, deckIds)
                    }
                    session
                }
            }
            result.onSuccess { session ->
                _state.update {
                    it.copy(
                        audioExcludedCount = session?.audioExcludedCount ?: 0,
                        promptBlockedCount = session?.promptBlockedCount ?: 0,
                    )
                }
                if (session == null || session.presentation == null) {
                    finishSession(session?.sessionId)
                } else {
                    applyPresentation(session.sessionId, session.presentation, session.queueSize)
                }
            }.onFailure { error ->
                _state.update {
                    it.copy(loading = false, error = error.message ?: "会话启动失败")
                }
            }
        }
    }

    fun reveal() {
        val current = _state.value
        val presentation = current.presentation ?: return
        val sessionId = current.sessionId ?: return
        if (current.revealed || current.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { container.study.reveal(sessionId, presentation.sessionVersion) }
            }
            result.onSuccess { revealed ->
                if (revealed == null) {
                    refreshCurrent()
                } else {
                    _state.update {
                        it.copy(
                            busy = false,
                            presentation = revealed,
                            revealed = revealed.revealed,
                            version = revealed.sessionVersion,
                            cursor = revealed.cursor,
                            queueSize = revealed.queueSize,
                        )
                    }
                }
            }.onFailure { error ->
                if (error is StaleStateException) {
                    _state.update { it.copy(busy = false, lastError = "会话状态已变化，已刷新，请重新翻面。") }
                    refreshCurrent()
                } else {
                    _state.update { it.copy(busy = false, lastError = error.message ?: "翻面失败") }
                }
            }
        }
    }

    fun rate(rating: Rating) {
        val current = _state.value
        val presentation = current.presentation ?: return
        val sessionId = current.sessionId ?: return
        if (!current.canRate) return
        _state.update { it.copy(busy = true, lastError = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    if (current.mode == StudyMode.FORMAL) {
                        container.study.rate(
                            sessionId = sessionId,
                            presentationId = presentation.presentationId,
                            cardId = presentation.cardId,
                            rating = rating,
                            expectedVersion = presentation.sessionVersion,
                        )
                    } else {
                        container.study.ratePractice(
                            sessionId = sessionId,
                            presentationId = presentation.presentationId,
                            cardId = presentation.cardId,
                            rating = rating,
                            expectedVersion = presentation.sessionVersion,
                        )
                    }
                }
            }
            result.onSuccess { outcome ->
                when (outcome) {
                    is RateResult.AlreadyApplied -> {
                        // 同一展示 ID 只计一次；不假装写入成功。
                        _state.update { it.copy(busy = false, lastError = "这次评分已经记录过，未重复计入。") }
                        refreshCurrent()
                    }

                    is RateResult.Applied -> {
                        val next = outcome.next
                        // V1.1 §5.2：只有**事务明确成功**才会创建离场快照；失败路径一律不动旧卡。
                        val exit = CardExitState(
                            snapshot = presentation,
                            ratingIsAgain = rating == Rating.AGAIN,
                            sources = current.sources,
                        )
                        if (next == null) {
                            _state.update { it.copy(exit = exit) }
                            finishSession(sessionId)
                        } else {
                            applyPresentation(
                                sessionId = sessionId,
                                presentation = next,
                                queueSize = next.queueSize,
                                animateEnter = true,
                                exit = exit,
                            )
                        }
                    }
                }
            }.onFailure { error ->
                when (error) {
                    is com.mustayot.recall.data.ClockRollbackException -> _state.update {
                        it.copy(
                            busy = false,
                            lastError = "设备时间早于这张卡片上次复习的时间，已拒绝评分且没有写入数据。" +
                                "请先在系统设置里修正日期与时间。",
                        )
                    }

                    // R07：先按具体拒绝类型给出准确提示（StudyRejection 继承自 StaleStateException，
                    // 所以必须排在它前面匹配）。
                    is StudyRejection -> {
                        _state.update { it.copy(busy = false, lastError = rateRejectionMessage(error)) }
                        refreshCurrent()
                    }

                    is StaleStateException -> {
                        _state.update {
                            it.copy(busy = false, lastError = "会话状态已变化，已刷新当前卡片，请重新评分。")
                        }
                        refreshCurrent()
                    }

                    else -> _state.update {
                        it.copy(busy = false, lastError = error.message ?: "评分失败")
                    }
                }
            }
        }
    }

    /**
     * 跳过本卡：只推进会话游标，不写事件、不改记忆状态、不消耗配额。
     *
     * 返回的展示不为 null 就换成下一张；为 null 说明队列已耗尽，走正常的结束分支。
     */
    fun skipCard() {
        val current = _state.value
        val sessionId = current.sessionId ?: return
        if (current.busy) return
        _state.update { it.copy(busy = true, lastError = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    container.study.skipCurrentCard(sessionId, current.version)
                }
            }
            result.onSuccess { next ->
                if (next == null) {
                    finishSession(sessionId)
                } else {
                    // 跳过不是评分，不做离场动画，直接瞬切到权威状态。
                    applyPresentation(sessionId, next, next.queueSize, animateEnter = false)
                }
            }.onFailure { error ->
                if (error is StaleStateException) {
                    _state.update { it.copy(busy = false, lastError = "会话状态已变化，已刷新当前卡片，请重新跳过。") }
                    refreshCurrent()
                } else {
                    _state.update { it.copy(busy = false, lastError = error.message ?: "跳过失败") }
                }
            }
        }
    }

    fun undo() {
        val current = _state.value
        val sessionId = current.sessionId ?: return
        if (current.busy) return
        // 撤销会改变权威状态：先作废进行中的离场/入场动画，避免和撤销结果打架。
        invalidateTransition()
        _state.update { it.copy(busy = true, lastError = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    container.study.undoLastRating(sessionId, current.version)
                }
            }
            result.onSuccess { outcome ->
                when (outcome) {
                    is UndoResult.Undone -> {
                        val restored = outcome.restored
                        if (restored == null) {
                            _state.update { it.copy(busy = false, lastError = "没有可恢复的展示，已退回上一张。") }
                            refreshCurrent()
                        } else {
                            _state.update {
                                it.copy(
                                    busy = false,
                                    presentation = restored,
                                    revealed = true,
                                    version = restored.sessionVersion,
                                    cursor = restored.cursor,
                                    queueSize = restored.queueSize,
                                    finished = false,
                                    finishedDetail = null,
                                    // 撤销：取消任何进行中的离场/入场，瞬切到权威状态（V1.1 §5.2）。
                                    exit = null,
                                    animateEnter = false,
                                    switchToken = it.switchToken + 1,
                                    audioState = AudioUiState.IDLE,
                                    audioPlayedOnce = false,
                                    audioPlaybackError = null,
                                    audioNotice = null,
                                )
                            }
                            loadExtras(restored, runIntervals = true)
                        }
                    }

                    is UndoResult.NothingToUndo -> _state.update {
                        it.copy(busy = false, lastError = "本会话还没有可撤销的评分。")
                    }

                    is UndoResult.Rejected -> _state.update {
                        it.copy(busy = false, lastError = outcome.reason)
                    }
                }
            }.onFailure { error ->
                _state.update { it.copy(busy = false, lastError = error.message ?: "撤销失败") }
            }
        }
    }

    /**
     * 播放当前卡片的发音（R2-02「点一下就出声」，R2-05 绑定当前展示）。
     *
     * 行为：本地缓存优先 → 缺缓存时由发音域自动联网获取、校验、原子入库 → 播放；
     * 录音拿不到才用已验证的离线语音合成兜底；都不行就如实展示原因。
     * **不需要用户先整库下载**，UI 也不再自己判断「有没有缓存」——这一步交给发音域。
     *
     * R2-05：请求带上当前 `presentationId`；回调回来时如果当前卡已经换成别的卡
     * （评分/撤销/跳过/前进），结果一律丢弃，不会污染新卡的状态。
     */
    fun playAudio() {
        val current = _state.value
        val presentation = current.presentation ?: return
        if (current.audioState == AudioUiState.PLAYING) return
        val pronunciationId = presentation.content.pronunciationId
        if (pronunciationId == null) {
            _state.update {
                it.copy(
                    audioState = AudioUiState.FAILED,
                    audioNotice = null,
                    audioPlaybackError = presentation.audioReason ?: "这张卡片没有可播放的发音",
                )
            }
            return
        }
        _state.update {
            it.copy(audioState = AudioUiState.PLAYING, audioPlaybackError = null, audioNotice = null)
        }
        viewModelScope.launch {
            val presentationId = presentation.presentationId
            val result = runCatching {
                StudyAudioPlayback.playOrFetch(
                    service = container.pronunciationService,
                    pronunciationId = pronunciationId,
                    presentationId = presentationId,
                )
            }.getOrElse { error ->
                StudyAudioResult.Unavailable(error.message ?: "发音获取失败")
            }
            // R2-05：只把结果写回「它自己那张卡」；上一卡迟到的结果到此为止。
            _state.update { previous -> applyStudyAudioResult(previous, presentationId, result) }
        }
    }

    /** 当前展示是否还是 [presentationId]（R2-05：跨卡片迟到回调一律丢弃）。 */
    fun isCurrentPresentation(presentationId: String): Boolean =
        _state.value.presentation?.presentationId == presentationId

    fun consumeLastError() {
        _state.update { it.copy(lastError = null) }
    }

    /** 进入学习页开始计时（后台时间不计）。 */
    fun onScreenStart() {
        if (activeStartedAt == null) activeStartedAt = System.currentTimeMillis()
    }

    /** 离开学习页：把这一段的活跃时长累加到设置里。 */
    fun onScreenStop() {
        val startedAt = activeStartedAt ?: return
        activeStartedAt = null
        val delta = (System.currentTimeMillis() - startedAt).coerceAtLeast(0)
        if (delta <= 0) return
        viewModelScope.launch { runCatching { container.settings.addActiveStudyMillis(delta) } }
    }

    /** 退出学习页：正式会话保留在数据库里，下次可以继续。 */
    fun exit() {
        // 导航离开：作废动画世代，避免下次进来重播旧离场。
        invalidateTransition()
        onScreenStop()
        if (_state.value.mode != StudyMode.FORMAL) {
            val sessionId = _state.value.sessionId
            if (sessionId != null) viewModelScope.launch { runCatching { container.study.endSession(sessionId) } }
        }
    }

    private fun refreshCurrent() {
        val sessionId = _state.value.sessionId ?: return
        viewModelScope.launch {
            val presentation = runCatching {
                withContext(Dispatchers.IO) { container.study.currentPresentation(sessionId) }
            }.getOrNull()
            if (presentation == null) {
                finishSession(sessionId)
            } else {
                applyPresentation(sessionId, presentation, presentation.queueSize)
            }
        }
    }

    /**
     * 切换到一张权威展示。
     *
     * @param animateEnter 只有「评分成功后自然前进」才为 true；撤销 / 跳过 / 刷新 / 会话启动一律瞬切，
     *        因为这些情况下页面必须立刻等于仓库的权威状态，不能播一段来历不明的动画。
     * @param exit 评分成功后的旧卡只读快照；非 null 时页面先把它送走，再渲染新卡。
     */
    private fun applyPresentation(
        sessionId: String,
        presentation: Presentation,
        queueSize: Int,
        animateEnter: Boolean = false,
        exit: CardExitState? = null,
    ) {
        _state.update {
            it.copy(
                loading = false,
                busy = false,
                sessionId = sessionId,
                presentation = presentation,
                revealed = presentation.revealed,
                version = presentation.sessionVersion,
                cursor = presentation.cursor,
                queueSize = queueSize.coerceAtLeast(presentation.queueSize),
                finished = false,
                finishedDetail = null,
                error = null,
                audioState = AudioUiState.IDLE,
                audioPlayedOnce = false,
                // R04：发音字段一律直接来自 Presentation（判定发生在仓储层），UI 不自己推。
                audioAvailable = presentation.audioAvailable,
                audioReason = presentation.audioReason,
                audioSourceKind = presentation.audioSourceKind,
                listeningAllowed = presentation.listeningAllowed,
                audioPlaybackError = null,
                audioNotice = null,
                intervals = emptyMap(),
                sources = emptyList(),
                exit = exit,
                animateEnter = animateEnter,
                switchToken = it.switchToken + 1,
                // 有离场 ACK 的切换沿用当前世代；其它切换（跳过/刷新/启动）作废旧世代。
                epoch = if (exit != null) it.epoch else it.epoch + 1,
            )
        }
        loadExtras(presentation, runIntervals = true)
    }

    /** 页面离场动画播完后调用：清掉只读快照，露出新卡或完成页（ACK 一次性消费）。 */
    fun onCardExitFinished() {
        _state.update { it.copy(exit = null) }
    }

    /**
     * 作废当前动画世代（V1.1 §5.2）。
     *
     * 导航离开、撤销、恢复、生命周期变化、权威状态刷新时调用：立即丢弃离场快照与入场动画，
     * 页面直接等于仓库的权威状态；旧 ACK 不允许在重新进入时重播。
     */
    fun invalidateTransition() {
        _state.update { it.copy(exit = null, animateEnter = false, epoch = it.epoch + 1) }
    }

    /** 卡片附加信息：真实 FSRS 预计间隔与词义来源（发音可用性不再在这里计算）。 */
    private fun loadExtras(presentation: Presentation, runIntervals: Boolean) {
        viewModelScope.launch {
            val extras = withContext(Dispatchers.IO) {
                val settingsRow = container.settings.current()
                val now = container.timeProvider.nowUtcMillis()
                val memory = runCatching { container.database.memoryStateDao().byCard(presentation.cardId) }.getOrNull()
                val card = memory?.toFsrsCard(now) ?: FsrsCard.newCard(now)
                val intervals: Map<Rating, String> = if (runIntervals) {
                    val scheduler = FsrsScheduler(desiredRetention = settingsRow.desiredRetention)
                    Rating.entries.associateWith { rating ->
                        val millis = runCatching { scheduler.review(card, rating, now).intervalMillis }.getOrNull()
                        millis?.let { IntervalFormatter.compact(it) } ?: "—"
                    }
                } else {
                    emptyMap()
                }
                Extras(
                    intervals = intervals,
                    // 来源随展示内容一起来，不再为拿来源额外查一次词义。
                    sources = presentation.content.sources,
                )
            }
            _state.update {
                it.copy(
                    intervals = extras.intervals,
                    sources = extras.sources,
                    audioAvailable = presentation.audioAvailable,
                    audioReason = presentation.audioReason,
                    audioSourceKind = presentation.audioSourceKind,
                    listeningAllowed = presentation.listeningAllowed,
                )
            }
        }
    }

    private class Extras(
        val intervals: Map<Rating, String>,
        val sources: List<SourceRef>,
    )

    /**
     * R07 评分拒绝的中文提示：每类拒绝一句准确说明，不把技术错误直接甩给用户，
     * 也不假装写入成功。
     */
    private fun rateRejectionMessage(error: StudyRejection): String = when (error) {
        is StudyRejection.NotRevealed -> "这张卡还没有翻面，答案尚未显示，评分没有写入。请先点「显示答案」。"
        is StudyRejection.StalePresentation ->
            "这张卡已经不是会话当前展示的卡片（可能在别处已经前进或翻面），已刷新，请重新评分。"

        is StudyRejection.StaleVersion -> "会话状态已变化（版本不一致），已刷新当前卡片，请重新评分。"
        is StudyRejection.SessionNotFound -> "这次学习会话已不存在，评分没有写入。请退出后重新开始学习。"
        is StudyRejection.SessionEnded -> "这次学习会话已经结束，评分没有写入。请回到首页重新开始。"
        is StudyRejection.WrongSessionMode ->
            "会话模式不符（正式与练习评分不能混用），评分没有写入。请退出后重新进入对应模式。"

        is StudyRejection.DuplicateRating -> "这张卡刚刚已经评过分，本次不会重复计入。"
        is StudyRejection.AudioUnavailable ->
            "这张听音卡当前没有可播放的发音（${error.detail ?: "音频不可用"}），已拒绝评分。"

        is StudyRejection.CardUnavailable ->
            "这张卡片当前不可评分（${error.detail}），可能已暂停或词义在回收站里。"
    }

    /** 队列耗尽：结束会话并显示下次可用时间，不做死循环重排。 */
    private fun finishSession(sessionId: String?) {
        viewModelScope.launch {
            if (sessionId != null) {
                runCatching { withContext(Dispatchers.IO) { container.study.endSession(sessionId) } }
            }
            val detail = withContext(Dispatchers.IO) {
                runCatching {
                    val metrics = container.study.homeMetrics(deckIds)
                    val next = metrics.nextAvailableUtcMillis
                    val zone = com.mustayot.recall.ui.common.zoneOf(container.settings.current().zoneId)
                    if (next != null) {
                        "下次可用时间：" + IntervalFormatter.dueLabel(
                            container.timeProvider.nowUtcMillis(),
                            next,
                            zone,
                        )
                    } else {
                        "今天完成了。"
                    }
                }.getOrElse { "今天完成了。" }
            }
            // R04 / R06：被排除的卡片不是「消失了」，要如实告诉用户为什么、去哪儿修。
            val excludedNotes = buildList {
                val snapshot = _state.value
                if (com.mustayot.recall.AudioFeatureGate.pronunciationEnabled && snapshot.audioExcludedCount > 0) {
                    add("本队列排除了 ${snapshot.audioExcludedCount} 张发音不可用的听音卡。")
                }
                if (snapshot.promptBlockedCount > 0) {
                    add(
                        "本队列拦下了 ${snapshot.promptBlockedCount} 张提示不合规的卡片" +
                            "（泄露答案或缺少消歧语境），可在词库页「待修正提示」里修。",
                    )
                }
            }
            _state.update {
                it.copy(
                    loading = false,
                    busy = false,
                    finished = true,
                    finishedDetail = (listOf(detail) + excludedNotes).joinToString("\n"),
                    presentation = null,
                    revealed = false,
                    intervals = emptyMap(),
                )
            }
        }
    }

    private fun MemoryStateEntity.toFsrsCard(now: Long): FsrsCard {
        val state = runCatching { FsrsState.fromCode(this.state) }.getOrNull()
        return if (state == null || (state == FsrsState.LEARNING && step == null) ||
            (state == FsrsState.REVIEW && step != null)
        ) {
            FsrsCard.newCard(now)
        } else {
            FsrsCard(
                state = state,
                step = step,
                stability = stability,
                difficulty = difficulty,
                dueUtcMillis = dueUtcMillis,
                lastReviewUtcMillis = lastReviewUtcMillis,
            )
        }
    }

    /**
     * 页面销毁时 viewModelScope 会立刻取消，最后一段活跃时长用独立作用域写回，避免丢时间。
     */
    override fun onCleared() {
        val startedAt = activeStartedAt
        activeStartedAt = null
        if (startedAt != null) {
            val delta = (System.currentTimeMillis() - startedAt).coerceAtLeast(0)
            if (delta > 0) {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    runCatching { container.settings.addActiveStudyMillis(delta) }
                }
            }
        }
        super.onCleared()
    }

    companion object {
        fun factory(container: AppContainer) = viewModelFactory {
            initializer { StudyViewModel(container) }
        }
    }
}
