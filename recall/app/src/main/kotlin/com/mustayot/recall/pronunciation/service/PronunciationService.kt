package com.mustayot.recall.pronunciation.service

import android.util.Log
import com.mustayot.recall.AudioFeatureGate
import com.mustayot.recall.core.pronunciation.AudioAvailability
import com.mustayot.recall.core.pronunciation.AudioSourceKind
import com.mustayot.recall.core.pronunciation.PronunciationPolicy
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.pronunciation.AudioPlaybackEngine
import com.mustayot.recall.pronunciation.AudioPlayer
import com.mustayot.recall.pronunciation.PronunciationFactsProvider
import com.mustayot.recall.pronunciation.TtsManager
import com.mustayot.recall.pronunciation.cache.AudioCacheRepository
import com.mustayot.recall.pronunciation.cache.AudioFetchOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * 一次发音播放请求的身份令牌（R2-05）。
 *
 * 下载、播放与完成回调都挂在这个令牌上：迟到的回调若 [presentationId]/[requestId] 与当前
 * 不符必须丢弃并记录，不许把 A 卡的结果污染到 B 卡。
 */
data class PronunciationPlayRequest(
    val pronunciationId: String,
    val presentationId: String?,
    val requestId: String,
) {
    /** 同读音且同展示才算「同一个播放请求」，才允许单飞复用。 */
    fun sameCardAs(other: PronunciationPlayRequest): Boolean =
        pronunciationId == other.pronunciationId && presentationId == other.presentationId
}

/** R2-02：学习页发音动作的唯一结果口径。 */
sealed interface PlaybackOutcome {
    /** 命中本地缓存并播放。 */
    data class PlayingCache(val assetId: String, val relativePath: String) : PlaybackOutcome

    /** 缓存缺失，刚联网获取并校验入库后播放的那一份。 */
    data class PlayingRecording(
        val assetId: String,
        val relativePath: String,
        val bytes: Long,
    ) : PlaybackOutcome

    /** 拿不到录音，用已验证的离线语音合成兜底（明确是合成，不是真人录音）。 */
    data class PlayingFallbackTts(val voiceName: String) : PlaybackOutcome

    data class Unavailable(val reason: String) : PlaybackOutcome
}

/**
 * 一次播放的「计划」。**离线可用性从这里就能看出来**：
 * 只有 [LocalRecording] 是本地已缓存文件，其它两种都不会碰网络。
 */
sealed interface PlaybackPlan {
    data class LocalRecording(
        val pronunciationId: String,
        val relativePath: String,
        val file: File,
        val durationMs: Long?,
    ) : PlaybackPlan

    /** 本地缓存缺失，但已验证的 TTS 引擎可用（仅普通词允许，异音同形词永远不走这条）。 */
    data class TtsFallback(
        val pronunciationId: String,
        val text: String,
        val voiceName: String,
        val reason: String?,
    ) : PlaybackPlan

    data class Unavailable(val reason: String) : PlaybackPlan
}

/**
 * 发音服务（R1-A 第 3 节 / R08 / R2-02 / R2-05）：队列、评分、UI 共用的唯一入口。
 *
 * 分工：
 *  - [availabilityForCard] 走 [PronunciationFactsProvider] + [PronunciationPolicy]，与队列/评分同一判定；
 *  - [preparePlayback] **只查本地缓存**（`MediaStore` 磁盘实测），缓存缺失就明确给出原因，
 *    **不发任何网络请求**（离线场景的硬要求）；
 *  - [downloadFor] 才是唯一会联网的动作（按需下载 + 校验 + 入库）；
 *  - [playOrFetch] 是学习页发音按钮的完整语义：缓存优先 → 自动获取 → TTS 兜底；
 *  - TTS 只是后备：`ttsEngineVerified == false` 时普通词仍可用真人录音；两者都没有就明确不可用。
 */
class PronunciationService(
    private val db: RecallDatabase,
    private val mediaStore: MediaStore,
    private val factsProvider: PronunciationFactsProvider,
    private val cache: AudioCacheRepository,
    private val player: AudioPlaybackEngine,
    private val tts: TtsManager,
) {

    private val inFlightMutex = Mutex()
    private val requestCounter = AtomicLong(0L)
    private val inFlight = mutableMapOf<String, InFlightPlay>()

    /** R2-05 证据：被丢弃的迟到回调（presentationId/requestId 不匹配）。测试与诊断用。 */
    val droppedCallbacks = ConcurrentLinkedQueue<String>()

    /** F5 测试可见：当前仍在飞行中的播放请求数（正常应为 0）。 */
    val inFlightCount: Int get() = inFlightSize

    @Volatile
    private var inFlightSize = 0

    private class InFlightPlay(
        val request: PronunciationPlayRequest,
        val deferred: CompletableDeferred<PlaybackOutcome>,
    )

    private sealed interface Registration {
        /** 已有同卡请求在飞：复用它的结果。 */
        data class Shared(val deferred: CompletableDeferred<PlaybackOutcome>) : Registration

        /** 本请求成功占坑：由它自己跑并负责清坑。 */
        data class Owner(val deferred: CompletableDeferred<PlaybackOutcome>) : Registration
    }

    suspend fun availabilityForCard(cardId: String): AudioAvailability {
        if (!AudioFeatureGate.pronunciationEnabled) {
            return AudioAvailability(
                playable = false,
                listeningCardAllowed = false,
                kind = AudioSourceKind.NONE,
                reason = "发音功能已暂停",
            )
        }
        val facts = factsProvider.factsForCards(listOf(cardId))[cardId]
            ?: return AudioAvailability(
                playable = false,
                listeningCardAllowed = false,
                kind = AudioSourceKind.NONE,
                reason = "找不到该卡片的读音信息，无法判断发音可用性",
            )
        return PronunciationPolicy.evaluate(facts)
    }

    suspend fun availabilityForPronunciation(pronunciationId: String): AudioAvailability {
        if (!AudioFeatureGate.pronunciationEnabled) {
            return AudioAvailability(
                playable = false,
                listeningCardAllowed = false,
                kind = AudioSourceKind.NONE,
                reason = "发音功能已暂停",
            )
        }
        val facts = factsProvider.factsForPronunciation(pronunciationId)
            ?: return AudioAvailability(
                playable = false,
                listeningCardAllowed = false,
                kind = AudioSourceKind.NONE,
                reason = "读音不存在：$pronunciationId",
            )
        return PronunciationPolicy.evaluate(facts)
    }

    /**
     * 准备播放计划。**不联网**：本地没有缓存文件时，要么退到已验证的 TTS（普通词），
     * 要么明确报不可用（含具体原因）。绝不在这里偷偷下载。
     */
    suspend fun preparePlayback(pronunciationId: String): PlaybackPlan = withContext(Dispatchers.IO) {
        val facts = factsProvider.factsForPronunciation(pronunciationId)
            ?: return@withContext PlaybackPlan.Unavailable("读音不存在：$pronunciationId")
        val availability = PronunciationPolicy.evaluate(facts)

        // 本地录音优先：文件必须在磁盘上，且口音/格式/读音确认都通过（facts 里已是实测值）。
        if (facts.recordingPresent && facts.recordingFormatVerified &&
            facts.recordingAccentAmerican && facts.recordingReadingConfirmed
        ) {
            val asset = db.audioDao().assetsForPronunciation(pronunciationId)
                .firstOrNull { it.accent.equals("en-US", ignoreCase = true) && it.formatVerified }
            if (asset != null) {
                val file = mediaStore.fileFor(asset.relativePath)
                if (file.isFile && file.length() > 0L) {
                    return@withContext PlaybackPlan.LocalRecording(
                        pronunciationId = pronunciationId,
                        relativePath = asset.relativePath,
                        file = file,
                        durationMs = asset.durationMs,
                    )
                }
            }
        }

        val voice = tts.verifiedVoice()
        if (availability.kind == AudioSourceKind.TTS && voice != null) {
            val word = pronunciationWord(pronunciationId) ?: return@withContext PlaybackPlan.Unavailable(
                "本地没有缓存音频，且取不到单词文本",
            )
            return@withContext PlaybackPlan.TtsFallback(
                pronunciationId = pronunciationId,
                text = word,
                voiceName = voice.name,
                reason = "尚未缓存真人录音，使用已验证的离线美式语音（${voice.name}）",
            )
        }

        PlaybackPlan.Unavailable(
            availability.reason ?: "本地没有缓存音频，且没有可用的语音引擎",
        )
    }

    /** 播放：有缓存放缓存，缓存缺失时才允许 TTS 后备。 */
    suspend fun play(pronunciationId: String): AudioPlayer.PlaybackResult =
        when (val plan = preparePlayback(pronunciationId)) {
            is PlaybackPlan.LocalRecording -> player.playFile(plan.relativePath)
            is PlaybackPlan.TtsFallback -> player.speakWord(plan.text)
            is PlaybackPlan.Unavailable -> AudioPlayer.PlaybackResult.Unavailable(plan.reason)
        }

    /** 按需下载（唯一联网入口）。 */
    suspend fun downloadFor(pronunciationId: String): AudioFetchOutcome = cache.downloadFor(pronunciationId)

    /**
     * R2-05：只按「已经确认的 [relativePath]」播放，**不再按 pronunciationId 重查默认媒体**。
     * 这是堵住「验 A 播 B」的关键：`playOrFetch` 全程用它，拿到哪份就播哪份。
     */
    suspend fun playAsset(relativePath: String, presentationId: String?): AudioPlayer.PlaybackResult =
        player.playFile(relativePath)

    /**
     * R2-02 + R2-05：学习页发音按钮的完整动作。
     *
     * ① 先查**有效**本地缓存（`factsForPronunciation` + `PronunciationPolicy.recordingUsable`），
     *    命中就播那份文件 → [PlaybackOutcome.PlayingCache]；
     * ② 缺失则走 [downloadFor]（唯一联网入口），成功就播 `AudioFetchOutcome.Cached` 返回的
     *    **同一个** assetId/relativePath → [PlaybackOutcome.PlayingRecording]；
     * ③ 拿不到录音且已有验证通过的 TTS（仅普通词）→ [PlaybackOutcome.PlayingFallbackTts]；
     * ④ 都不行 → [PlaybackOutcome.Unavailable]。
     *
     * 二次点击必须命中缓存、零网络请求。并发点击同一读音同一展示（单飞）只触发一次下载、一次播放；
     * 迟到的回调若 presentationId/requestId 与当前不符会被丢弃并记录。
     */
    suspend fun playOrFetch(
        pronunciationId: String,
        presentationId: String? = null,
    ): PlaybackOutcome {
        // 发音功能暂停：不查询、不下载、不合成（保留全部实现供日后恢复）。
        if (!AudioFeatureGate.pronunciationEnabled) {
            return PlaybackOutcome.Unavailable("发音功能已暂停")
        }
        val request = PronunciationPlayRequest(pronunciationId, presentationId, nextRequestId())

        // F5：检查 inFlight 与注册必须在**同一把 Mutex** 里原子完成，
        // 否则两个并发请求会各自以为占坑成功，留下孤儿 deferred。
        val registration = inFlightMutex.withLock {
            val existing = inFlight[pronunciationId]
            if (existing != null && existing.request.sameCardAs(request)) {
                Registration.Shared(existing.deferred)
            } else {
                val created = CompletableDeferred<PlaybackOutcome>()
                val previous = inFlight.put(pronunciationId, InFlightPlay(request, created))
                if (previous == null) inFlightSize++
                if (previous != null) {
                    // 上一个请求还挂着但 presentationId 与当前不同：它完成时按迟到回调丢弃。
                    drop(previous.request, request, "同读音被新的播放请求取代")
                }
                Registration.Owner(created)
            }
        }

        return when (registration) {
            is Registration.Shared -> {
                val shared = registration.deferred.await()
                Log.i("PronunciationService", "playOrFetch 合并并发请求：joined=$request")
                shared
            }

            is Registration.Owner -> runOwned(request, registration.deferred)
        }
    }

    /** 占坑成功的请求：无论成功、异常还是被取消，finally 都必须清理自己的坑位。 */
    private suspend fun runOwned(
        request: PronunciationPlayRequest,
        deferred: CompletableDeferred<PlaybackOutcome>,
    ): PlaybackOutcome {
        try {
            return completeOwned(request, deferred)
        } finally {
            // 取消/异常也要清理，只清「还属于本请求」的坑位，绝不误删新请求。
            inFlightMutex.withLock {
                if (inFlight[request.pronunciationId]?.request?.requestId == request.requestId) {
                    if (inFlight.remove(request.pronunciationId) != null) inFlightSize--
                }
            }
        }
    }

    private suspend fun completeOwned(
        request: PronunciationPlayRequest,
        deferred: CompletableDeferred<PlaybackOutcome>,
    ): PlaybackOutcome {
        val outcome = try {
            doPlayOrFetch(request)
        } catch (e: CancellationException) {
            // 被取消的请求：先给等待者一个明确结果（否则单飞等待者会永远挂起），再向上抛取消。
            deferred.complete(PlaybackOutcome.Unavailable("本次播放已被取消"))
            throw e
        } catch (e: Exception) {
            PlaybackOutcome.Unavailable("播放流程异常：${e.message ?: e.javaClass.simpleName}")
        }

        val stillCurrent = inFlightMutex.withLock {
            inFlight[request.pronunciationId]?.request?.requestId == request.requestId
        }
        if (!stillCurrent) {
            drop(
                request,
                inFlightMutex.withLock { inFlight[request.pronunciationId]?.request },
                "完成时已被更新的请求取代",
            )
            deferred.complete(PlaybackOutcome.Unavailable("本次播放已被新的请求取代"))
            return deferred.await()
        }
        deferred.complete(outcome)
        return outcome
    }

    private suspend fun doPlayOrFetch(request: PronunciationPlayRequest): PlaybackOutcome {
        val pronunciationId = request.pronunciationId
        val facts = factsProvider.factsForPronunciation(pronunciationId)
            ?: return PlaybackOutcome.Unavailable("读音不存在：$pronunciationId")
        val availability = PronunciationPolicy.evaluate(facts)

        // ① 有效本地缓存：policy 判定可用后，播 `existingUsableAsset` 返回的那一份本身。
        if (facts.recordingUsable) {
            val asset = cache.existingUsableAsset(pronunciationId)
            if (asset != null) {
                return when (val result = playAsset(asset.relativePath, request.presentationId)) {
                    is AudioPlayer.PlaybackResult.RecordingPlayed ->
                        PlaybackOutcome.PlayingCache(asset.id, asset.relativePath)

                    is AudioPlayer.PlaybackResult.TtsPlayed ->
                        PlaybackOutcome.PlayingFallbackTts(result.voiceName)

                    is AudioPlayer.PlaybackResult.Unavailable ->
                        PlaybackOutcome.Unavailable(result.reason)
                }
            }
        }

        // ② 缓存缺失：唯一联网入口。成功就播返回的那一份（验 A 播 A，禁止重查默认媒体）。
        val fetched = downloadFor(pronunciationId)
        if (fetched is AudioFetchOutcome.Cached) {
            return when (val result = playAsset(fetched.relativePath, request.presentationId)) {
                is AudioPlayer.PlaybackResult.RecordingPlayed ->
                    PlaybackOutcome.PlayingRecording(fetched.assetId, fetched.relativePath, fetched.bytes)

                is AudioPlayer.PlaybackResult.TtsPlayed ->
                    PlaybackOutcome.PlayingFallbackTts(result.voiceName)

                is AudioPlayer.PlaybackResult.Unavailable ->
                    PlaybackOutcome.Unavailable(result.reason)
            }
        }

        // ③ 拿不到录音 → 已验证 TTS 兜底（明确标注合成，不是真人录音）；异音同形词禁止合成替代。
        if (!facts.isAmbiguousReading && facts.ttsEngineVerified) {
            val voiceName = facts.ttsVoiceName
            val word = pronunciationWord(pronunciationId)
            if (voiceName != null && word != null) {
                return when (val spoken = player.speakWord(word)) {
                    is AudioPlayer.PlaybackResult.TtsPlayed ->
                        PlaybackOutcome.PlayingFallbackTts(spoken.voiceName)

                    is AudioPlayer.PlaybackResult.Unavailable ->
                        PlaybackOutcome.Unavailable(spoken.reason)

                    is AudioPlayer.PlaybackResult.RecordingPlayed ->
                        PlaybackOutcome.Unavailable("语音合成内部错误")
                }
            }
        }

        // ④ 都不行，把最具体的原因交给 UI。
        val reason = (fetched as? AudioFetchOutcome.Unavailable)?.reason
            ?: (fetched as? AudioFetchOutcome.Failed)?.reason
            ?: availability.reason
            ?: "没有可播放的音频，也没有验证通过的语音引擎"
        return PlaybackOutcome.Unavailable(reason)
    }

    private suspend fun pronunciationWord(pronunciationId: String): String? {
        val pronunciation = db.pronunciationDao().byId(pronunciationId) ?: return null
        return db.lexemeDao().byId(pronunciation.lexemeId)?.displayText
    }

    private fun nextRequestId(): String = "play-${requestCounter.incrementAndGet()}"

    private fun drop(
        stale: PronunciationPlayRequest,
        current: PronunciationPlayRequest?,
        reason: String,
    ) {
        val line = "丢弃迟到回调：stale=$stale current=$current reason=$reason"
        droppedCallbacks.add(line)
        Log.w("PronunciationService", line)
    }
}
