package com.mustayot.recall.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.pronunciation.TtsManager
import com.mustayot.recall.pronunciation.cache.DownloadHandle
import com.mustayot.recall.pronunciation.cache.DownloadProgress
import com.mustayot.recall.pronunciation.cache.DownloadState
import com.mustayot.recall.ui.audio.AudioUiBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 批量下载可选的词库。 */
data class AudioDeckChoice(val id: String, val name: String)

/**
 * 一个候选 voice 的校验结论（R08：**逐个**验证，失败的也要如实列出来）。
 *
 * @property readBackName 引擎回读到的实际 voice 名（用于证明「不是只看 setVoice 返回值」）
 */
data class VoiceVerdictLine(
    val name: String,
    val localeTag: String,
    val requiresNetwork: Boolean,
    val verified: Boolean,
    val readBackName: String?,
    val failureReason: String?,
)

data class PronunciationUiState(
    val busy: Boolean = false,
    val message: String? = null,
    /** 引擎可用性中文说明（含安装指引或初始化失败原因）。 */
    val ttsSummary: String = "还没检测",
    /** 逐个校验通过且不需要联网的语音。 */
    val voices: List<String> = emptyList(),
    /** R08：实际生效的 voice 名（回读得到）。 */
    val ttsActiveVoice: String? = null,
    /** R08：主 voice 是否通过「setVoice → 回读」校验。null = 还没检测。 */
    val ttsReadBackVerified: Boolean? = null,
    /** R08：每个候选 voice 的逐个校验结论（含失败项与失败原因）。 */
    val voiceVerdicts: List<VoiceVerdictLine> = emptyList(),
    /** 抽样试听：自动校验通过的音频条数。 */
    val autoVerifiedCount: Int = 0,
    /** 抽样试听：**真人听过**的音频条数（自动校验不算人工审听）。 */
    val humanAuditedCount: Int = 0,
    // ---------- 发音缓存（R1-A）----------
    val cachedCount: Int = 0,
    val cachedBytes: Long = 0L,
    val cacheDecks: List<AudioDeckChoice> = emptyList(),
    val selectedDeckId: String? = null,
    val downloadTotal: Int = 0,
    val downloadDone: Int = 0,
    val downloadFailed: Int = 0,
    val downloadSkipped: Int = 0,
    val downloadBytes: Long = 0L,
    val downloadCurrentWord: String? = null,
    val downloadState: String = DownloadState.IDLE.name,
    /** 清理缓存前的二次确认。 */
    val pendingClearCache: Boolean = false,
) {
    /** 批量下载进度（0–1）。总数为 0 时按 0 处理，避免除零。 */
    val downloadFraction: Float
        get() = if (downloadTotal <= 0) 0f else {
            ((downloadDone + downloadFailed).toFloat() / downloadTotal.toFloat()).coerceIn(0f, 1f)
        }

    /** 可读的中文进度文案：百分比 + 当前单词 + 完成/失败数。 */
    val downloadProgressText: String
        get() {
            if (downloadTotal <= 0) return "尚未开始"
            val percent = (downloadFraction * 100).toInt()
            val current = downloadCurrentWord?.let { "，当前：$it" } ?: ""
            return "$percent%（$downloadTotal 条：完成 $downloadDone，失败 $downloadFailed，" +
                "命中缓存 $downloadSkipped$current）"
        }

    val downloadRunning: Boolean
        get() = downloadState == DownloadState.RUNNING.name

    val cacheSummaryText: String
        get() = "已缓存 $cachedCount 条 · ${AudioUiBridge.formatBytes(cachedBytes)}"
}

/**
 * 发音能力页（对照原型 `pronunciation`）：引擎与**实际生效 voice**、逐个 voice 校验结论、
 * 自动校验 vs 人工审听两个独立数字、缓存条数/字节、按词库批量下载（进度/取消/重试）、清理缓存。
 *
 * 手动替换发音在「词义详情 → 发音音频」里做（必须绑定具体读音），这一页只做能力与缓存。
 */
class PronunciationViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(PronunciationUiState())
    val state: StateFlow<PronunciationUiState> = _state.asStateFlow()

    /** 当前批量下载句柄（可取消、可只重试失败项）。 */
    private var downloadHandle: DownloadHandle? = null
    private var downloadProgressJob: Job? = null

    init {
        refreshAudioCache()
        refreshSamplingStats()
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    /**
     * 检测语音引擎（R08）：把引擎**逐个**校验的结果全部列出来，失败的 voice 连同失败原因一起展示；
     * 明确写「回读校验通过/未通过」；没有可用离线语音时给安装指引，但不把 TTS 不可用说成发音模块不可用。
     */
    fun checkTts() {
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val availability = runCatching { container.tts.refresh() }
                .getOrElse { TtsManager.Availability.InitFailed(it.message ?: "检测失败") }
            val verdicts = runCatching { container.tts.voiceVerdicts() }.getOrDefault(emptyList())
            val activeVoice = runCatching { container.tts.activeVoiceName() }.getOrNull()
            val summary = when (availability) {
                is TtsManager.Availability.Ready ->
                    "可用：${availability.voice.name}（${availability.voice.localeTag}，" +
                        if (availability.voice.requiresNetwork) "需要联网）" else "离线）"

                is TtsManager.Availability.NoOfflineUsVoice ->
                    "没有可用且校验通过的 en-US 语音。发音不受影响（优先使用已缓存的真人录音）；" +
                        "如需语音合成后备，请在系统设置 → 语言与输入 → 文字转语音里安装「英语（美国）」语音包，" +
                        "再回来重新检测。"

                is TtsManager.Availability.InitFailed -> "语音引擎初始化失败：${availability.reason}"
            }
            _state.update {
                it.copy(
                    busy = false,
                    ttsSummary = summary,
                    voices = verdicts
                        .filter { verdict -> verdict.verified && !verdict.snapshot.requiresNetwork }
                        .map { verdict -> "${verdict.snapshot.name}（${verdict.snapshot.localeTag}）" },
                    voiceVerdicts = verdicts.map { verdict ->
                        VoiceVerdictLine(
                            name = verdict.snapshot.name,
                            localeTag = verdict.snapshot.localeTag,
                            requiresNetwork = verdict.snapshot.requiresNetwork,
                            verified = verdict.verified,
                            readBackName = verdict.readBackName,
                            failureReason = verdict.failureReason,
                        )
                    },
                    ttsActiveVoice = activeVoice,
                    ttsReadBackVerified = availability is TtsManager.Availability.Ready,
                )
            }
        }
    }

    fun testSpeak() {
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = runCatching { container.tts.speak("Recall") }
            val text = when (val value = result.getOrNull()) {
                is TtsManager.UtteranceResult.Spoken -> "试听成功：${value.voiceName}"
                is TtsManager.UtteranceResult.Failed -> "试听失败：${value.reason}"
                TtsManager.UtteranceResult.NoVoice -> "没有离线美式英语语音，无法试听"
                null -> "试听失败：${result.exceptionOrNull()?.message ?: "未知原因"}"
            }
            _state.update { it.copy(busy = false, message = text) }
        }
    }

    /** 抽样试听统计：自动校验通过 vs **人工审听**（两个数字分开写，绝不合并）。 */
    fun refreshSamplingStats() {
        viewModelScope.launch {
            val counts = withContext(Dispatchers.IO) {
                runCatching {
                    val assets = container.database.pronunciationDao().allMedia()
                    val autoVerified = assets.count { it.formatVerified }
                    val humanAudited = assets.count { it.humanAudited }
                    autoVerified to humanAudited
                }.getOrDefault(0 to 0)
            }
            _state.update { it.copy(autoVerifiedCount = counts.first, humanAuditedCount = counts.second) }
        }
    }

    /** 读缓存统计 + 可批量下载的词库列表（R1-A）。 */
    fun refreshAudioCache() {
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                runCatching {
                    val dao = container.database.audioDao()
                    CacheSnapshot(
                        count = dao.downloadedCount(),
                        bytes = dao.downloadedBytes(),
                        decks = container.catalog.decks().map { AudioDeckChoice(it.id, it.name) },
                    )
                }.getOrNull()
            }
            if (snapshot != null) {
                _state.update {
                    it.copy(
                        cachedCount = snapshot.count,
                        cachedBytes = snapshot.bytes,
                        cacheDecks = snapshot.decks,
                        selectedDeckId = it.selectedDeckId ?: snapshot.decks.firstOrNull()?.id,
                    )
                }
            }
        }
    }

    fun selectDeck(deckId: String) {
        _state.update { it.copy(selectedDeckId = deckId) }
    }

    /** 按词库批量下载发音：进度、当前单词、完成/失败数都可观察；可取消、可重试失败项。 */
    fun startDeckDownload() {
        val deckId = _state.value.selectedDeckId ?: run {
            _state.update { it.copy(message = "先选一个词库再下载。") }
            return
        }
        if (_state.value.downloadRunning) return
        viewModelScope.launch {
            val handle = runCatching {
                withContext(Dispatchers.IO) {
                    AudioUiBridge.cacheFor(container).downloadDeck(deckId)
                }
            }.getOrElse { error ->
                _state.update { it.copy(message = "下载启动失败：${error.message}") }
                return@launch
            }
            downloadHandle = handle
            downloadProgressJob?.cancel()
            downloadProgressJob = viewModelScope.launch {
                handle.progress.collect { progress -> publishDownloadProgress(progress) }
            }
        }
    }

    /** 取消批量下载：已下载并校验成功的条目保留在缓存里（可以离线播放）。 */
    fun cancelDownload() {
        downloadHandle?.cancel()
        _state.update { it.copy(downloadState = DownloadState.CANCELLED.name, downloadCurrentWord = null) }
        afterDownload("已取消。已下载完成的音频保留在缓存里，可以离线播放。")
    }

    /** 只重跑失败项。 */
    fun retryFailedDownloads() {
        val handle = downloadHandle ?: run {
            _state.update { it.copy(message = "没有可重试的下载任务。") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(downloadState = DownloadState.RUNNING.name) }
            runCatching { handle.retryFailures() }
                .onFailure { error -> _state.update { it.copy(message = "重试失败：${error.message}") } }
            publishDownloadProgress(handle.progress.value)
            refreshAudioCache()
            afterDownload("已完成失败项的重试。")
        }
    }

    fun requestClearCache() {
        if (_state.value.cachedCount <= 0) {
            _state.update { it.copy(message = "缓存已经是空的。") }
            return
        }
        _state.update { it.copy(pendingClearCache = true) }
    }

    fun dismissClearCache() {
        _state.update { it.copy(pendingClearCache = false) }
    }

    /** 清理全部「在线下载」的缓存：导入的媒体与手动替换的音频不受影响。 */
    fun confirmClearCache() {
        _state.update { it.copy(pendingClearCache = false, busy = true) }
        viewModelScope.launch {
            val freed = runCatching {
                withContext(Dispatchers.IO) { AudioUiBridge.cacheFor(container).clearDownloadedCache() }
            }.getOrElse { error ->
                _state.update { it.copy(busy = false, message = "清理失败：${error.message}") }
                return@launch
            }
            _state.update {
                it.copy(
                    busy = false,
                    message = "已清理下载缓存，释放 ${AudioUiBridge.formatBytes(freed)}。" +
                        "导入的音频与手动替换的音频未被删除。",
                    downloadState = DownloadState.IDLE.name,
                    downloadTotal = 0,
                    downloadDone = 0,
                    downloadFailed = 0,
                    downloadSkipped = 0,
                    downloadBytes = 0L,
                    downloadCurrentWord = null,
                )
            }
            refreshAudioCache()
            refreshSamplingStats()
        }
    }

    private fun publishDownloadProgress(progress: DownloadProgress) {
        _state.update {
            it.copy(
                downloadState = progress.state.name,
                downloadTotal = progress.total,
                downloadDone = progress.done,
                downloadFailed = progress.failed,
                downloadSkipped = progress.skipped,
                downloadBytes = progress.bytes,
                downloadCurrentWord = progress.currentWord,
            )
        }
        if (progress.state == DownloadState.COMPLETED) {
            refreshAudioCache()
            refreshSamplingStats()
        }
    }

    private fun afterDownload(summary: String) {
        _state.update {
            it.copy(message = "$summary 本次写入 ${AudioUiBridge.formatBytes(it.downloadBytes)}。")
        }
    }

    private class CacheSnapshot(
        val count: Int,
        val bytes: Long,
        val decks: List<AudioDeckChoice>,
    )

    companion object {
        fun factory(container: AppContainer) = viewModelFactory {
            initializer { PronunciationViewModel(container) }
        }
    }
}
