package com.mustayot.recall.pronunciation

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * TTS 引擎的最小抽象。存在的理由和 HTTP 层一样：**严格校验逻辑必须可测**。
 *
 * 生产实现是 [AndroidTtsEngine]，测试用 fake 就能精确复现
 * 「`setVoice` 返回成功但回读不一致」「回调 id 不匹配」「引擎中途更新」这些真实故障。
 */
interface TtsEngineApi {

    /** 初始化（可能耗时、可能失败）。调用方会加超时。 */
    suspend fun initialise(): TtsInitResult

    /** 当前引擎枚举出来的全部 voice。 */
    fun voices(): List<TtsVoiceSnapshot>

    /** 请求切换 voice。返回 false 表示引擎拒绝。**成功也不代表真的切过去了**，必须回读。 */
    fun setVoice(voiceName: String): Boolean

    /** 回读引擎**当前实际生效**的 voice。回读不到返回 null。 */
    fun currentVoice(): TtsVoiceSnapshot?

    fun isLanguageAvailable(localeTag: String): Boolean

    fun setProgressListener(listener: TtsProgressListener)

    /** 入队合成。返回 0（TextToSpeech.SUCCESS）表示接受。 */
    fun speak(text: String, utteranceId: String): Int

    fun stop()

    fun shutdown()
}

/** 引擎 voice 快照。 */
data class TtsVoiceSnapshot(
    val name: String,
    val localeTag: String,
    val requiresNetwork: Boolean,
    val quality: Int,
    val latency: Int,
)

sealed interface TtsInitResult {
    data class Success(val engineLabel: String) : TtsInitResult
    data class Failure(val reason: String) : TtsInitResult
}

/** 合成回调（id 由调用方生成，回调必须带回同一个 id 才作数）。 */
interface TtsProgressListener {
    fun onStart(utteranceId: String)
    fun onDone(utteranceId: String)
    fun onError(utteranceId: String, errorCode: Int?, message: String?)
    fun onStop(utteranceId: String)
}

/**
 * 严格校验的 en-US 语音合成管理器（R08）。
 *
 * 整改前的两个致命点：
 *  1. 只看 `candidates.first()` 的 `setVoice` 返回值就宣布可用 —— 引擎完全可能「收下请求但仍说旧 voice」；
 *  2. 备用 voice 一个都没验过，主 voice 挂掉就直接不可用。
 *
 * 现在的规则（每条都有单测）：
 *  - **逐个**枚举候选 voice，对每个执行 `setVoice` → **回读** `currentVoice()`；名字或 locale 对不上就记
 *    「不可用 + 原因」，继续验下一个（不是只看第一个）；
 *  - 只有「回读名字 == 请求名字 且 locale 是 en-US」才算验证通过；
 *  - [refresh] 重新枚举并重新校验：voice 消失、引擎更新、用户换了 `preferredVoiceName` 都能被反映出来；
 *  - 合成用唯一 utteranceId，**回调 id 不匹配一律忽略**（否则别的播放器/上一次的回调会造成假成功）；
 *  - 并发播放串行化：新请求先 `stop()` 旧请求并等它收尾，再开始新的；被顶掉的请求明确返回
 *    「被新的播放请求取消」，不会误报成功；
 *  - 超时、`onError(code)`、初始化失败都返回**具体原因**（含离线/网络类错误码）。
 *
 * TTS 只是可选后备：它不可用**不构成**发音模块的发布阻塞（R1-A 第 4 节）。
 */
class TtsManager internal constructor(
    private val engineFactory: () -> TtsEngineApi,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** 初始化超时（可注入，便于测试断言「超时要报具体原因」）。 */
    private val initTimeoutMs: Long = 8_000L,
    /** 合成超时。 */
    private val synthTimeoutMs: Long = 15_000L,
    /** 新请求等旧请求收尾的宽限时间。 */
    private val cancelGraceMs: Long = 1_500L,
) {

    @Suppress("unused")
    constructor(context: Context) : this({ AndroidTtsEngine(context) })

    data class VoiceInfo(
        val name: String,
        val localeTag: String,
        val requiresNetwork: Boolean,
        val quality: Int,
        val latency: Int,
    )

    sealed interface Availability {
        data class Ready(val voice: VoiceInfo) : Availability
        data object NoOfflineUsVoice : Availability
        data class InitFailed(val reason: String) : Availability
    }

    sealed interface UtteranceResult {
        data class Spoken(val voiceName: String) : UtteranceResult
        data class Failed(val reason: String) : UtteranceResult
        data object NoVoice : UtteranceResult
    }

    /** 单个候选 voice 的校验结论（证据用，也给设置页显示）。 */
    data class VoiceVerdict(
        val snapshot: TtsVoiceSnapshot,
        val verified: Boolean,
        val failureReason: String? = null,
        val readBackName: String? = null,
        val readBackLocaleTag: String? = null,
    )

    private val stateLock = Any()

    private var engine: TtsEngineApi? = null
    private var initError: String? = null
    private var verified: Boolean = false
    private var verdicts: List<VoiceVerdict> = emptyList()
    private var selected: VoiceVerdict? = null
    /** 最近一次真实校验通过的 voice（供事实查询同步读取）。 */
    @Volatile
    private var lastVerifiedVoice: VoiceInfo? = null

    @Volatile
    private var engineFingerprint: String? = null

    private var activeUtterance: CompletableDeferred<UtteranceResult>? = null
    private var activeUtteranceId: String? = null
    private var utteranceCounter = 0

    /** 上次校验的所有候选结论（设置页/测试可见）。 */
    fun voiceVerdicts(): List<VoiceVerdict> = synchronized(stateLock) { verdicts }

    /** 同步读取「当前是否真有校验通过的 voice」，供 [PronunciationFactsProvider] 用。 */
    fun verifiedVoice(): VoiceInfo? = lastVerifiedVoice

    /** 同步读取实际生效的 voice 名（没有则 null）。 */
    fun activeVoiceName(): String? = lastVerifiedVoice?.name

    // ── 初始化 + 逐个校验 ──

    private suspend fun ensureReady(): Availability {
        val current = synchronized(stateLock) { engine }
        if (current != null && verified) return currentAvailability()
        initError?.let { return Availability.InitFailed(it) }

        val created = engineFactory()
        synchronized(stateLock) { engine = created }
        val init = withContext(Dispatchers.Main) {
            withTimeoutOrNull(initTimeoutMs) { created.initialise() }
                ?: TtsInitResult.Failure("TextToSpeech 初始化超时（${initTimeoutMs} ms）")
        }
        return when (init) {
            is TtsInitResult.Failure -> {
                initError = init.reason
                synchronized(stateLock) {
                    verified = false
                    verdicts = emptyList()
                    selected = null
                    lastVerifiedVoice = null
                }
                Availability.InitFailed(init.reason)
            }

            is TtsInitResult.Success -> {
                synchronized(stateLock) { verified = true }
                verifyAll()
            }
        }
    }

    /** 枚举 + 逐个 `setVoice` + 回读。 */
    private suspend fun verifyAll(): Availability = withContext(Dispatchers.Main) {
        val api = synchronized(stateLock) { engine }
            ?: return@withContext Availability.InitFailed("引擎未创建")
        val voices = runCatching { api.voices() }.getOrElse { emptyList() }
        engineFingerprint = voices.joinToString("|") { "${it.name}@${it.localeTag}" }

        val candidates = voices
            .filter { it.localeTag.equals("en-US", ignoreCase = true) }
            .sortedWith(
                compareBy<TtsVoiceSnapshot> { it.requiresNetwork }
                    .thenByDescending { it.quality }
                    .thenBy { it.latency },
            )

        val results = mutableListOf<VoiceVerdict>()
        var chosen: VoiceVerdict? = null
        for (candidate in candidates) {
            val accepted = runCatching { api.setVoice(candidate.name) }.getOrDefault(false)
            if (!accepted) {
                results += VoiceVerdict(
                    snapshot = candidate,
                    verified = false,
                    failureReason = "引擎拒绝 setVoice（返回失败）",
                )
                continue
            }
            val readBack = runCatching { api.currentVoice() }.getOrNull()
            if (readBack == null) {
                results += VoiceVerdict(
                    snapshot = candidate,
                    verified = false,
                    failureReason = "setVoice 返回成功，但回读不到当前 voice",
                )
                continue
            }
            if (readBack.name != candidate.name) {
                // 这是 R08 点名的场景：引擎收下请求但仍是旧 voice —— 必须判不可用。
                results += VoiceVerdict(
                    snapshot = candidate,
                    verified = false,
                    failureReason = "setVoice 返回成功但回读不一致（实际 ${readBack.name}）",
                    readBackName = readBack.name,
                    readBackLocaleTag = readBack.localeTag,
                )
                continue
            }
            if (!readBack.localeTag.equals("en-US", ignoreCase = true)) {
                results += VoiceVerdict(
                    snapshot = candidate,
                    verified = false,
                    failureReason = "回读的 locale 不是 en-US（${readBack.localeTag}）",
                    readBackName = readBack.name,
                    readBackLocaleTag = readBack.localeTag,
                )
                continue
            }
            val ok = VoiceVerdict(
                snapshot = candidate,
                verified = true,
                readBackName = readBack.name,
                readBackLocaleTag = readBack.localeTag,
            )
            results += ok
            if (chosen == null) chosen = ok
        }

        synchronized(stateLock) {
            verdicts = results
            selected = chosen
            lastVerifiedVoice = chosen?.snapshot?.toInfo()
        }
        if (chosen == null) Availability.NoOfflineUsVoice else Availability.Ready(chosen.snapshot.toInfo())
    }

    private fun currentAvailability(): Availability {
        val info = lastVerifiedVoice ?: return Availability.NoOfflineUsVoice
        return Availability.Ready(info)
    }

    /** 首次可用性检查（会初始化和逐个校验）。 */
    suspend fun availability(): Availability {
        if (!isVerified()) return ensureReady()
        return currentAvailability()
    }

    private fun isVerified(): Boolean = synchronized(stateLock) { verified }

    /**
     * 重新枚举 + 重新校验。用于：用户在系统设置里换语音、装了新语音包、引擎更新、voice 消失。
     * voice 全消失时 [currentAvailability] 会如实变成 [Availability.NoOfflineUsVoice]。
     */
    suspend fun refresh(): Availability {
        if (!isVerified()) return ensureReady()
        return verifyAll()
    }

    /** 上次枚举的 voice 指纹（名字@locale），引擎更新/装包后变化即可被测试断言。 */
    fun voicesFingerprint(): String? = synchronized(stateLock) { engineFingerprint }

    /** 设置页里选了 `preferredVoiceName`：切过去并回读校验。 */
    suspend fun selectVoice(preferredVoiceName: String): Availability {
        val state = availability()
        if (state !is Availability.Ready) return state
        return withContext(Dispatchers.Main) {
            val api = synchronized(stateLock) { engine }
                ?: return@withContext Availability.InitFailed("引擎未创建")
            val accepted = runCatching { api.setVoice(preferredVoiceName) }.getOrDefault(false)
            val readBack = runCatching { api.currentVoice() }.getOrNull()
            val ok = accepted && readBack != null && readBack.name == preferredVoiceName
            if (!ok) {
                synchronized(stateLock) { lastVerifiedVoice = null }
                return@withContext Availability.NoOfflineUsVoice
            }
            val info = readBack!!.toInfo()
            synchronized(stateLock) { lastVerifiedVoice = info }
            Availability.Ready(info)
        }
    }

    /** 所有**校验通过**的离线 en-US voice（设置页展示用）。 */
    suspend fun offlineUsVoices(): List<VoiceInfo> {
        availability()
        return synchronized(stateLock) {
            verdicts.filter { it.verified && !it.snapshot.requiresNetwork }.map { it.snapshot.toInfo() }
        }
    }

    // ── 合成 ──

    suspend fun speak(text: String): UtteranceResult {
        val state = availability()
        when (state) {
            is Availability.InitFailed -> return UtteranceResult.Failed(state.reason)
            Availability.NoOfflineUsVoice -> return UtteranceResult.NoVoice
            is Availability.Ready -> Unit
        }
        val engine = synchronized(stateLock) { engine }
            ?: return UtteranceResult.Failed("引擎不可用")

        val deferred = CompletableDeferred<UtteranceResult>()
        val utteranceId = nextUtteranceId()
        val previous = synchronized(stateLock) {
            val prev = activeUtterance
            activeUtterance = deferred
            activeUtteranceId = utteranceId
            prev
        }
        if (previous != null) {
            // 串行化：先停旧的，并等它真的收尾（最多 CANCEL_GRACE_MS），再开始新的。
            runCatching { engine.stop() }
            runCatching { withTimeoutOrNull(cancelGraceMs) { previous.await() } }
            if (previous.isActive) previous.complete(UtteranceResult.Failed("被新的播放请求取消"))
        }

        engine.setProgressListener(object : TtsProgressListener {
            override fun onStart(utteranceId: String) = Unit

            override fun onDone(utteranceId: String) {
                completeFor(utteranceId) { voice -> UtteranceResult.Spoken(voice) }
            }

            override fun onError(utteranceId: String, errorCode: Int?, message: String?) {
                completeFor(utteranceId) { UtteranceResult.Failed(describeError(errorCode, message)) }
            }

            override fun onStop(utteranceId: String) {
                completeFor(utteranceId) { UtteranceResult.Failed("播放被停止") }
            }
        })

        val queued = runCatching { engine.speak(text, utteranceId) }.getOrElse { -1 }
        if (queued != 0) {
            finish(deferred)
            return UtteranceResult.Failed("语音合成请求被拒绝（status=$queued）")
        }
        val result = withTimeoutOrNull(synthTimeoutMs) { deferred.await() }
            ?: UtteranceResult.Failed("语音合成超时（${synthTimeoutMs} ms 内没有回调）")
        finish(deferred)
        return result
    }

    /** 只有 id 与当前 utterance 完全一致的回调才生效；不匹配一律忽略（R08 回调 id 校验）。 */
    private fun completeFor(utteranceId: String, build: (String) -> UtteranceResult) {
        val deferred = synchronized(stateLock) {
            if (utteranceId != activeUtteranceId) return
            activeUtterance
        } ?: return
        val voiceName = lastVerifiedVoice?.name ?: "unknown"
        deferred.complete(build(voiceName))
    }

    private fun finish(deferred: CompletableDeferred<UtteranceResult>) {
        synchronized(stateLock) {
            if (activeUtterance === deferred) {
                activeUtterance = null
                activeUtteranceId = null
            }
        }
    }

    private fun nextUtteranceId(): String {
        val counter = synchronized(stateLock) { ++utteranceCounter }
        return "recall-$counter-${clock()}"
    }

    fun stop() {
        runCatching { synchronized(stateLock) { engine }?.stop() }
        val deferred = synchronized(stateLock) {
            val current = activeUtterance
            activeUtterance = null
            activeUtteranceId = null
            current
        }
        deferred?.complete(UtteranceResult.Failed("播放被停止"))
    }

    fun shutdown() {
        runCatching { synchronized(stateLock) { engine }?.shutdown() }
        synchronized(stateLock) {
            engine = null
            verified = false
            verdicts = emptyList()
            selected = null
            lastVerifiedVoice = null
            engineFingerprint = null
            initError = null
        }
    }

    private fun TtsVoiceSnapshot.toInfo() = VoiceInfo(
        name = name,
        localeTag = localeTag,
        requiresNetwork = requiresNetwork,
        quality = quality,
        latency = latency,
    )

    companion object {
        /**
         * `TextToSpeech.onError` 错误码 → 中文原因。数值与 Android 常量一致
         * （ERROR_SYNTHESIS=-3、ERROR_SERVICE=-4、ERROR_OUTPUT=-5、ERROR_NETWORK=-6、
         * ERROR_NETWORK_TIMEOUT=-7、ERROR_INVALID_REQUEST=-8、ERROR_NOT_INSTALLED_YET=-9）。
         */
        fun describeError(errorCode: Int?, message: String?): String = when (errorCode) {
            null -> "语音合成失败${message?.let { "：$it" } ?: ""}"
            -1 -> "语音合成失败（ERROR）"
            -2 -> "语音合成失败（引擎通用错误 -2）"
            -3 -> "语音合成失败（ERROR_SYNTHESIS）"
            -4 -> "语音服务异常（ERROR_SERVICE）"
            -5 -> "音频输出失败（ERROR_OUTPUT）"
            -6 -> "网络不可用，该语音需要联网（ERROR_NETWORK）"
            -7 -> "网络超时（ERROR_NETWORK_TIMEOUT）"
            -8 -> "无效的合成请求（ERROR_INVALID_REQUEST）"
            -9 -> "语音包尚未安装完成（ERROR_NOT_INSTALLED_YET）"
            else -> "语音合成失败（code=$errorCode）"
        }
    }
}

/**
 * 生产实现：`android.speech.tts.TextToSpeech`。
 *
 * - 创建必须在有 Looper 的线程（[TtsManager] 用 Dispatchers.Main 调 [initialise]）；
 * - `voices` 直接来自引擎枚举，不做任何「应该有」的假设；
 * - `currentVoice` 就是引擎回读，是校验的唯一依据。
 */
class AndroidTtsEngine(private val context: Context) : TtsEngineApi {

    private var tts: TextToSpeech? = null
    private val ready = CompletableDeferred<Boolean>()
    private var listener: TtsProgressListener? = null

    override suspend fun initialise(): TtsInitResult {
        if (tts != null) return TtsInitResult.Success("android-tts")
        val created = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) ready.complete(true) else ready.complete(false)
        }
        tts = created
        val ok = withTimeoutOrNull(8_000L) { ready.await() } ?: false
        if (!ok) return TtsInitResult.Failure("TextToSpeech 初始化失败或超时")
        created.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                utteranceId?.let { listener?.onStart(it) }
            }

            override fun onDone(utteranceId: String?) {
                utteranceId?.let { listener?.onDone(it) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                utteranceId?.let { listener?.onError(it, null, null) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                utteranceId?.let { listener?.onError(it, errorCode, null) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                utteranceId?.let { listener?.onStop(it) }
            }
        })
        return TtsInitResult.Success("android-tts")
    }

    override fun voices(): List<TtsVoiceSnapshot> =
        tts?.voices.orEmpty().map { it.toSnapshot() }

    override fun setVoice(voiceName: String): Boolean {
        val engine = tts ?: return false
        val voice: Voice = engine.voices.orEmpty().firstOrNull { it.name == voiceName } ?: return false
        return engine.setVoice(voice) == TextToSpeech.SUCCESS
    }

    override fun currentVoice(): TtsVoiceSnapshot? = runCatching { tts?.voice?.toSnapshot() }.getOrNull()

    override fun isLanguageAvailable(localeTag: String): Boolean {
        val engine = tts ?: return false
        val locale = Locale.forLanguageTag(localeTag)
        return engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE
    }

    override fun setProgressListener(listener: TtsProgressListener) {
        this.listener = listener
    }

    override fun speak(text: String, utteranceId: String): Int =
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId) ?: -1

    override fun stop() {
        runCatching { tts?.stop() }
    }

    override fun shutdown() {
        runCatching { tts?.shutdown() }
        tts = null
    }

    private fun Voice.toSnapshot() = TtsVoiceSnapshot(
        name = name ?: "unknown",
        localeTag = locale.toLanguageTag(),
        requiresNetwork = isNetworkConnectionRequired,
        quality = quality,
        latency = latency,
    )
}
