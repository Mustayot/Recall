package com.mustayot.recall.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.AudioFeatureGate
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.LexemeKind
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.SourceRef
import com.mustayot.recall.core.domain.SynonymNote
import com.mustayot.recall.core.domain.VerificationStatus
import com.mustayot.recall.data.EditIntent
import com.mustayot.recall.data.SenseDraft
import com.mustayot.recall.data.toDomain
import com.mustayot.recall.pronunciation.cache.AudioFetchOutcome
import com.mustayot.recall.ui.audio.AudioUiBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

/**
 * 一条读音挂着的音频（R1-A 手动替换 + 事实展示用）。
 *
 * 三个事实分开写清楚：来源页/作者/许可证（来源核验）、formatVerified（格式验证）、
 * humanAudited（**只有真人听过**才为 true）。
 */
data class AudioAssetUi(
    val relativePath: String,
    val isDefault: Boolean,
    val author: String?,
    val license: String?,
    val licenseUrl: String?,
    val sourcePage: String?,
    val remoteUrl: String?,
    val verificationStatus: String,
    val accent: String?,
    val formatVerified: Boolean,
    val humanAudited: Boolean,
    val cacheOrigin: String,
    val apiSource: String?,
    val bytes: Long,
    val durationMs: Long?,
)

/** 一条读音 + 它的音频列表（异音同形词会有多个读音，各自独立替换）。 */
data class PronunciationAudioUi(
    val pronunciationId: String,
    val ipaUs: String,
    val spokenForm: String?,
    val readingConfirmed: Boolean,
    val assets: List<AudioAssetUi>,
)

/** 表单模型（字符串形态，便于直接绑定输入框）。 */
data class SenseFormState(
    val word: String = "",
    val kind: LexemeKind = LexemeKind.WORD,
    val pos: PartOfSpeech = PartOfSpeech.NOUN,
    val meaningZh: String = "",
    val definitionEn: String = "",
    val exampleEn: String = "",
    val exampleZh: String = "",
    val collocations: String = "",
    val synonymNotes: String = "",
    val antonyms: String = "",
    val commonErrors: String = "",
    val register: String = "",
    val promptEnToZh: String = "",
    val promptZhToEn: String = "",
    val ipaUs: String = "",
    val ipaVerification: VerificationStatus = VerificationStatus.UNVERIFIED,
)

data class DeckLink(val id: String, val name: String)

/**
 * 词义页的两种形态（V1.1）：
 *  - [DETAIL] 词典编辑式详情：大词形、IPA、发音状态、释义与各存在字段、暂停/听音/关联管理；
 *  - [EDIT] 新增/编辑表单：草稿、校验、未保存退出确认。
 *
 * 新增词义直接进 [EDIT]；已存在的词义默认进 [DETAIL]，点「编辑」才进表单。
 */
enum class SenseEditorMode { DETAIL, EDIT }

data class SenseEditorUiState(
    val loading: Boolean = true,
    val saving: Boolean = false,
    val isNew: Boolean = true,
    val mode: SenseEditorMode = SenseEditorMode.EDIT,
    /** 该词义的卡片数（真实 `cardDao().forSense()` 结果）。 */
    val cardCount: Int = 0,
    /** 全部卡片都已暂停。 */
    val pausedAll: Boolean = false,
    /** 听音卡存在且未暂停。 */
    val audioCardEnabled: Boolean = false,
    /** 是否已经读过卡片状态（没读过时不显示暂停/听音结论，避免猜）。 */
    val cardsKnown: Boolean = false,
    /** 正在改关联词库（防重复点击）。 */
    val membershipBusy: Boolean = false,
    /** 详情态「移入回收站」的二次确认。 */
    val pendingTrash: Boolean = false,
    val form: SenseFormState = SenseFormState(),
    val decks: List<DeckLink> = emptyList(),
    val selectedDeckIds: Set<String> = emptySet(),
    val sources: List<SourceRef> = emptyList(),
    val dirty: Boolean = false,
    val error: String? = null,
    val showIntentDialog: Boolean = false,
    val showDiscardDialog: Boolean = false,
    val done: Boolean = false,
    val savedMessage: String? = null,
    /** R1-A：当前词义的读音与音频事实（手动替换后重新读取）。 */
    val pronunciations: List<PronunciationAudioUi> = emptyList(),
    /** 正在替换音频（按钮防重复点击）。 */
    val audioBusy: Boolean = false,
    /** 音频替换结果提示（成功/失败都有具体文字）。 */
    val audioMessage: String? = null,
)

/**
 * 新增 / 编辑词义共用同一表单。编辑时必须由用户选择「修正（保留进度）」或「作为新词义」，
 * 不允许界面偷偷决定身份变化。
 */
class SenseEditorViewModel(
    private val container: AppContainer,
    private val senseId: String?,
    private val initialDeckId: String?,
) : ViewModel() {

    private val _state = MutableStateFlow(SenseEditorUiState(isNew = senseId == null))
    val state: StateFlow<SenseEditorUiState> = _state.asStateFlow()

    init {
        load()
    }

    private fun load() {
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val decks = container.catalog.decks().map { DeckLink(it.id, it.name) }
                    val view = senseId?.let { loadEditorSense(it) }
                    val word = view?.sense?.let { sense ->
                        runCatching { container.database.lexemeDao().byId(sense.lexemeId)?.displayText }
                            .getOrNull()
                    }.orEmpty()
                    Loaded(
                        decks = decks,
                        view = view,
                        word = word,
                    )
                }
            }
            result.onSuccess { loaded ->
                val sense = loaded.view?.sense
                val form = if (sense != null) {
                    SenseFormState(
                        word = loaded.word,
                        kind = guessKind(loaded.word),
                        pos = sense.pos,
                        meaningZh = sense.meaningZh,
                        definitionEn = sense.definitionEn.orEmpty(),
                        exampleEn = sense.exampleEn.orEmpty(),
                        exampleZh = sense.exampleZh.orEmpty(),
                        collocations = sense.collocations.joinToString("\n"),
                        synonymNotes = sense.synonymNotes.joinToString("\n") { "${it.term}|${it.distinction}" },
                        antonyms = sense.antonyms.joinToString("\n"),
                        commonErrors = sense.commonErrors.joinToString("\n"),
                        register = sense.register.orEmpty(),
                        promptEnToZh = sense.promptEnToZh.orEmpty(),
                        promptZhToEn = sense.promptZhToEn.orEmpty(),
                        ipaUs = loaded.view.pronunciations.firstOrNull()?.ipaUs.orEmpty(),
                        ipaVerification = loaded.view.pronunciations.firstOrNull()?.verificationStatus
                            ?: VerificationStatus.UNVERIFIED,
                    )
                } else {
                    SenseFormState()
                }
                val selected = when {
                    senseId != null -> loaded.view?.deckIds?.toSet().orEmpty()
                    initialDeckId != null -> setOf(initialDeckId)
                    else -> emptySet()
                }
                _state.update {
                    it.copy(
                        loading = false,
                        form = form,
                        decks = loaded.decks,
                        selectedDeckIds = selected,
                        sources = sense?.sources.orEmpty(),
                        dirty = false,
                        // 已有词义先看详情；新增词义直接进表单。
                        mode = if (sense != null) SenseEditorMode.DETAIL else SenseEditorMode.EDIT,
                    )
                }
            }.onFailure { error ->
                _state.update { it.copy(loading = false, error = error.message ?: "词义读取失败") }
            }
            if (senseId != null) {
                if (AudioFeatureGate.pronunciationEnabled) refreshAudio()
                refreshCards()
            }
        }
    }

    /** 切到编辑表单（详情态的「编辑」入口）。 */
    fun startEdit() {
        _state.update { it.copy(mode = SenseEditorMode.EDIT, error = null) }
    }

    /** 读这个词义的卡片状态：张数、是否全部暂停、听音卡是否启用。 */
    fun refreshCards() {
        val id = senseId ?: return
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                runCatching {
                    val cards = container.catalog.senseCards(id)
                    val audioCard = cards.firstOrNull { it.direction == CardDirection.AUDIO_TO_MEANING.code }
                    CardsSnapshot(
                        count = cards.size,
                        pausedAll = cards.isNotEmpty() && cards.all { it.pausedAtUtcMillis != null },
                        audioEnabled = audioCard != null && audioCard.pausedAtUtcMillis == null,
                    )
                }.getOrNull()
            }
            if (snapshot != null) {
                _state.update {
                    it.copy(
                        cardCount = snapshot.count,
                        pausedAll = snapshot.pausedAll,
                        audioCardEnabled = snapshot.audioEnabled,
                        cardsKnown = true,
                    )
                }
            }
        }
    }

    /** 暂停 / 恢复这个词义的全部卡片（不改变到期时间，也不删数据）。 */
    fun togglePauseAll() {
        val id = senseId ?: return
        val target = !_state.value.pausedAll
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    container.catalog.senseCards(id).forEach { container.catalog.pauseCard(it.id, target) }
                }
            }
            result.onSuccess {
                _state.update {
                    it.copy(error = null, savedMessage = if (target) "已暂停这个词义的全部卡片" else "已恢复这个词义的全部卡片")
                }
                refreshCards()
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: "暂停失败") }
            }
        }
    }

    /** 听音卡启停：只影响这个词义的听音方向。 */
    fun toggleListeningCard() {
        if (!AudioFeatureGate.pronunciationEnabled) return
        val id = senseId ?: return
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val audioCard = container.catalog.senseCards(id)
                        .firstOrNull { it.direction == CardDirection.AUDIO_TO_MEANING.code }
                        ?: throw IllegalStateException("这个词义还没有听音卡")
                    container.catalog.pauseCard(audioCard.id, _state.value.audioCardEnabled)
                }
            }
            result.onSuccess {
                _state.update {
                    it.copy(
                        error = null,
                        savedMessage = if (it.audioCardEnabled) "已停用这个词义的听音卡" else "已启用这个词义的听音卡",
                    )
                }
                refreshCards()
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: "听音开关失败") }
            }
        }
    }

    /**
     * 详情态直接改关联词库：多对多关联是独立事务（不是表单草稿），改完立即生效。
     *
     * 保存表单时 [syncDecks] 会按 `selectedDeckIds` 再对账一次，不会重复添加。
     */
    fun toggleDeckNow(deckId: String) {
        val id = senseId ?: return
        if (_state.value.membershipBusy) return
        val selected = deckId in _state.value.selectedDeckIds
        _state.update { it.copy(membershipBusy = true) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    if (selected) {
                        container.catalog.removeSenseFromDeck(deckId, id)
                    } else {
                        container.catalog.addSenseToDeck(deckId, id)
                    }
                }
            }
            result.onSuccess {
                _state.update {
                    it.copy(
                        membershipBusy = false,
                        error = null,
                        selectedDeckIds = if (selected) {
                            it.selectedDeckIds - deckId
                        } else {
                            it.selectedDeckIds + deckId
                        },
                    )
                }
                refreshCountsQuietly()
            }.onFailure { error ->
                _state.update { it.copy(membershipBusy = false, error = error.message ?: "关联词库失败") }
            }
        }
    }

    /** 关联变化后同步一次真实所属词库（以数据库为准，不信本地累加）。 */
    private fun refreshCountsQuietly() {
        val id = senseId ?: return
        viewModelScope.launch {
            val decks = withContext(Dispatchers.IO) {
                runCatching { container.catalog.decksForSense(id).toSet() }.getOrNull()
            }
            if (decks != null) {
                _state.update { it.copy(selectedDeckIds = decks) }
            }
        }
    }

    // ---------------- 移入回收站（二次确认） ----------------

    fun requestTrash() {
        if (senseId == null) return
        _state.update { it.copy(pendingTrash = true) }
    }

    fun dismissTrash() {
        _state.update { it.copy(pendingTrash = false) }
    }

    fun confirmTrash() {
        val id = senseId ?: return
        _state.update { it.copy(pendingTrash = false) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { container.catalog.moveSenseToTrash(id) }
            }
            result.onSuccess {
                _state.update { it.copy(dirty = false, done = true) }
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: "移入回收站失败") }
            }
        }
    }

    fun consumeSavedMessage() {
        _state.update { it.copy(savedMessage = null) }
    }

    /**
     * 重新读取当前词义的读音与音频事实（R1-A）。
     *
     * 一次查询拿「读音 → 音频」，不逐条查媒体：`forSense` + `assetsForPronunciation` +
     * `mediaLinksFor` 已经够用，且只在编辑器打开/替换成功后调用。
     */
    fun refreshAudio() {
        val id = senseId ?: return
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching { loadPronunciationAudio(id) }.getOrDefault(emptyList())
            }
            _state.update { it.copy(pronunciations = loaded) }
        }
    }

    private suspend fun loadPronunciationAudio(senseId: String): List<PronunciationAudioUi> {
        val pronunciations = container.database.pronunciationDao().forSense(senseId)
        return pronunciations.map { pronunciation ->
            val links = container.database.audioDao().mediaLinksFor(pronunciation.id)
            val defaultIds = links.filter { it.isDefault }.map { it.mediaAssetId }.toSet()
            PronunciationAudioUi(
                pronunciationId = pronunciation.id,
                ipaUs = pronunciation.ipaUs,
                spokenForm = pronunciation.spokenForm,
                readingConfirmed = pronunciation.readingConfirmed,
                assets = container.database.audioDao().assetsForPronunciation(pronunciation.id).map { asset ->
                    AudioAssetUi(
                        relativePath = asset.relativePath,
                        isDefault = asset.id in defaultIds,
                        author = asset.author,
                        license = asset.license,
                        licenseUrl = asset.licenseUrl,
                        sourcePage = asset.sourcePage,
                        remoteUrl = asset.remoteUrl,
                        verificationStatus = asset.verificationStatus,
                        accent = asset.accent,
                        formatVerified = asset.formatVerified,
                        humanAudited = asset.humanAudited,
                        cacheOrigin = asset.cacheOrigin,
                        apiSource = asset.apiSource,
                        bytes = asset.bytes,
                        durationMs = asset.durationMs,
                    )
                },
            )
        }
    }

    /**
     * 手动替换某条读音的音频（R1-A 第 3 节）。
     *
     * 走发音单元已有的 `replaceAudio`：格式/可解码性实测通过才入库，口音固定按 en-US 声明，
     * 旧音频保留为非默认绑定（可回退），`humanAudited` 不会因此变成 true。
     */
    fun replaceAudio(pronunciationId: String, openInput: () -> InputStream?) {
        if (!AudioFeatureGate.pronunciationEnabled) return
        if (senseId == null) {
            _state.update { it.copy(audioMessage = "先保存词义，再替换发音。") }
            return
        }
        if (_state.value.audioBusy) return
        _state.update { it.copy(audioBusy = true, audioMessage = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val stream = openInput() ?: throw IllegalStateException("无法打开所选音频文件")
                    stream.use { input ->
                        AudioUiBridge.cacheFor(container).replaceAudio(pronunciationId, input)
                    }
                }
            }
            val message = when (val outcome = result.getOrNull()) {
                is AudioFetchOutcome.Cached ->
                    "已替换为本地音频（${AudioUiBridge.formatBytes(outcome.bytes)}，" +
                        "格式与可解码性已实测；未人工审听）。旧音频保留为备用绑定。"

                is AudioFetchOutcome.Failed -> "替换失败：${outcome.reason}"
                is AudioFetchOutcome.Unavailable -> "未替换：${outcome.reason}"
                null -> "替换失败：${result.exceptionOrNull()?.message ?: "未知原因"}"
            }
            _state.update { it.copy(audioBusy = false, audioMessage = message) }
            refreshAudio()
        }
    }

    fun consumeAudioMessage() {
        _state.update { it.copy(audioMessage = null) }
    }

    /**
     * 编辑表单需要的那一个词义：词义本体 + 读音 + 所属词库。
     *
     * 词库页已改为按词库分页取词义，这里只按 id 补一条；词义不存在时返回 null，
     * 表单按「新词义」处理。
     */
    private suspend fun loadEditorSense(senseId: String): EditorSense? {
        val entity = container.database.senseDao().byId(senseId) ?: return null
        return EditorSense(
            sense = entity.toDomain(),
            pronunciations = container.database.pronunciationDao().forSense(senseId).map { it.toDomain() },
            deckIds = container.catalog.decksForSense(senseId),
        )
    }

    private fun guessKind(word: String): LexemeKind =
        if (word.trim().contains(' ')) LexemeKind.PHRASE else LexemeKind.WORD

    fun updateForm(transform: (SenseFormState) -> SenseFormState) {
        _state.update {
            if (it.saving) it else it.copy(form = transform(it.form), dirty = true, error = null)
        }
    }

    fun toggleDeck(deckId: String) {
        _state.update {
            if (it.saving) return@update it
            val next = if (deckId in it.selectedDeckIds) it.selectedDeckIds - deckId else it.selectedDeckIds + deckId
            it.copy(selectedDeckIds = next, dirty = true)
        }
    }

    fun save() {
        val current = _state.value
        if (current.saving) return
        val form = current.form
        if (form.word.isBlank() || form.meaningZh.isBlank()) {
            _state.update { it.copy(error = "词形和中文释义都不能为空") }
            return
        }
        if (!current.isNew) {
            // 编辑：先让用户明确这次修改的身份含义。
            _state.update { it.copy(showIntentDialog = true) }
            return
        }
        persist(EditIntent.NEW_SENSE)
    }

    fun chooseIntent(intent: EditIntent) {
        if (!_state.value.showIntentDialog || _state.value.saving) return
        _state.update { it.copy(showIntentDialog = false) }
        persist(intent)
    }

    fun dismissIntent() {
        _state.update { it.copy(showIntentDialog = false) }
    }

    private fun persist(intent: EditIntent) {
        val current = _state.value
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    container.catalog.saveEditedSense(
                        senseId, current.form.toDraft(current.sources), intent, current.selectedDeckIds,
                    )
                }
            }
            result.onSuccess {
                _state.update { it.copy(saving = false, dirty = false, done = true) }
            }.onFailure { error ->
                _state.update { it.copy(saving = false, error = error.message ?: "保存失败") }
            }
        }
    }

    /** 返回键：有未保存修改时先询问，绝不静默丢弃。 */
    fun requestBack() {
        if (_state.value.saving || _state.value.done) return
        if (_state.value.dirty && !_state.value.done) {
            _state.update { it.copy(showDiscardDialog = true) }
        } else {
            _state.update { it.copy(done = true) }
        }
    }

    fun confirmDiscard() {
        _state.update { it.copy(showDiscardDialog = false, done = true) }
    }

    fun dismissDiscard() {
        _state.update { it.copy(showDiscardDialog = false) }
    }

    private data class Loaded(
        val decks: List<DeckLink>,
        val view: EditorSense?,
        val word: String,
    )

    /** 一次 `cardDao().forSense()` 的读结果：张数、是否全部暂停、听音卡是否启用。 */
    private class CardsSnapshot(
        val count: Int,
        val pausedAll: Boolean,
        val audioEnabled: Boolean,
    )

    /** 编辑表单需要的单条词义快照（不依赖词库浏览用的视图类型）。 */
    private class EditorSense(
        val sense: com.mustayot.recall.core.domain.Sense,
        val pronunciations: List<com.mustayot.recall.core.domain.Pronunciation>,
        val deckIds: List<String>,
    )

    companion object {
        fun factory(container: AppContainer, senseId: String?, deckId: String?) = viewModelFactory {
            initializer { SenseEditorViewModel(container, senseId, deckId) }
        }
    }
}

/** 表单 → 仓库草稿。列表字段按行拆分，「词 | 区别」解析成结构化近义辨析。 */
private fun SenseFormState.toDraft(sources: List<SourceRef>): SenseDraft = SenseDraft(
    word = word.trim(),
    kind = kind,
    pos = pos,
    meaningZh = meaningZh.trim(),
    definitionEn = definitionEn.trim().ifBlank { null },
    exampleEn = exampleEn.trim().ifBlank { null },
    exampleZh = exampleZh.trim().ifBlank { null },
    collocations = collocations.lines().map { it.trim() }.filter { it.isNotEmpty() },
    synonymNotes = synonymNotes.lines().mapNotNull { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return@mapNotNull null
        val byPipe = trimmed.split("|", limit = 2)
        if (byPipe.size == 2) {
            SynonymNote(byPipe[0].trim(), byPipe[1].trim())
        } else {
            val byColon = trimmed.split("：", limit = 2)
            if (byColon.size == 2) {
                SynonymNote(byColon[0].trim(), byColon[1].trim())
            } else {
                SynonymNote(trimmed, "")
            }
        }
    },
    antonyms = antonyms.lines().map { it.trim() }.filter { it.isNotEmpty() },
    commonErrors = commonErrors.lines().map { it.trim() }.filter { it.isNotEmpty() },
    register = register.trim().ifBlank { null },
    sources = sources,
    promptEnToZh = promptEnToZh.trim().ifBlank { null },
    promptZhToEn = promptZhToEn.trim().ifBlank { null },
    ipaUs = ipaUs.trim(),
    ipaVerification = ipaVerification,
)
