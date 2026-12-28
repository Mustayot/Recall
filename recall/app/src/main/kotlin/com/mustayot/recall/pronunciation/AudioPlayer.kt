package com.mustayot.recall.pronunciation

import android.media.MediaPlayer
import android.util.Log
import com.mustayot.recall.core.domain.VerificationStatus
import com.mustayot.recall.data.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/**
 * 播放的最小原语（R2-05 注入点）：[PronunciationService] 只依赖这个接口，
 * 测试可以用假实现精确复现「播放阻塞 / 播放失败 / 迟到回调」，生产实现是 [AudioPlayer]。
 */
interface AudioPlaybackEngine {
    suspend fun playFile(relativePath: String): AudioPlayer.PlaybackResult
    suspend fun speakWord(text: String): AudioPlayer.PlaybackResult
}

/**
 * 播放器：只负责「把文件放出来 / 让 TTS 说话」，不做来源判定。
 *
 * 播放优先级（R1-A 口径，判定在
 * [com.mustayot.recall.pronunciation.service.PronunciationService.preparePlayback]）：
 *   1. 本地缓存的美式真人录音（文件在磁盘上、格式已实测、读音已确认）——**不要求人工审听**；
 *   2. 经验证（voice 回读通过）的离线美式 TTS，仅普通词可用；
 *   3. 明确不可用，并把中文原因交给 UI。
 *
 * 这里刻意保留 [playFile]/[speakWord] 两个原语：判定逻辑不在这层，避免又出现
 * 「各处自己拼条件判断能不能播」的老问题（R04）。
 */
class AudioPlayer(
    private val mediaStore: MediaStore,
    private val tts: TtsManager,
) : AudioPlaybackEngine {
    private var player: MediaPlayer? = null

    sealed interface PlaybackResult {
        data class RecordingPlayed(val path: String) : PlaybackResult
        data class TtsPlayed(val voiceName: String) : PlaybackResult
        data class Unavailable(val reason: String) : PlaybackResult
    }

    override suspend fun playFile(relativePath: String): PlaybackResult = withContext(Dispatchers.IO) {
        val file = mediaStore.fileFor(relativePath)
        if (!file.isFile) return@withContext PlaybackResult.Unavailable("音频文件缺失：$relativePath")
        release()
        return@withContext suspendCancellableCoroutine<PlaybackResult> { continuation ->
            try {
                val mp = MediaPlayer()
                player = mp
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener {
                    release()
                    if (continuation.isActive) continuation.resume(PlaybackResult.RecordingPlayed(relativePath))
                }
                mp.setOnErrorListener { _, what, extra ->
                    release()
                    if (continuation.isActive) {
                        continuation.resume(
                            PlaybackResult.Unavailable("音频播放失败（what=$what, extra=$extra）"),
                        )
                    }
                    true
                }
                mp.prepare()
                mp.start()
            } catch (e: Exception) {
                release()
                if (continuation.isActive) {
                    continuation.resume(PlaybackResult.Unavailable("音频无法播放：${e.message}"))
                }
            }
        }
    }

    override suspend fun speakWord(text: String): PlaybackResult = when (val result = tts.speak(text)) {
        is TtsManager.UtteranceResult.Spoken -> PlaybackResult.TtsPlayed(result.voiceName)
        is TtsManager.UtteranceResult.Failed -> PlaybackResult.Unavailable(result.reason)
        TtsManager.UtteranceResult.NoVoice -> PlaybackResult.Unavailable("设备没有离线美式英语语音")
    }

    fun release() {
        runCatching {
            player?.stop()
        }
        runCatching {
            player?.release()
        }
        player = null
    }

    fun stopAll() {
        release()
        tts.stop()
    }

    companion object {
        private const val TAG = "AudioPlayer"

        fun logUnavailable(reason: String) = Log.i(TAG, reason)
    }
}

/** Decides which pronunciation source may be used for a card. */
class PronunciationResolver(
    private val mediaStore: MediaStore,
) {
    data class Source(
        val kind: Kind,
        val audioPath: String?,
        val verification: VerificationStatus?,
        val ttsAllowed: Boolean,
        val reason: String?,
    ) {
        enum class Kind { AUDITED_RECORDING, UNVERIFIED_RECORDING, TTS, UNAVAILABLE }
    }

    /**
     * @param requiresAuditedRecording true for heteronyms / ambiguous phrases, where a synthetic voice
     *        cannot prove the intended reading.
     */
    fun resolve(
        audioRelativePath: String?,
        audioVerification: VerificationStatus?,
        ttsAvailable: Boolean,
        requiresAuditedRecording: Boolean,
    ): Source {
        val fileExists = audioRelativePath != null && mediaStore.exists(audioRelativePath)
        if (fileExists && audioVerification == VerificationStatus.AUDIO_AUDITED) {
            return Source(Source.Kind.AUDITED_RECORDING, audioRelativePath, audioVerification, false, null)
        }
        if (requiresAuditedRecording) {
            return Source(
                kind = Source.Kind.UNAVAILABLE,
                audioPath = null,
                verification = audioVerification,
                ttsAllowed = false,
                reason = if (fileExists) "该读音需要人工审听音频，当前音频未审听" else "该读音缺少已审听的录音",
            )
        }
        if (ttsAvailable) {
            return Source(Source.Kind.TTS, audioRelativePath, audioVerification, true, null)
        }
        if (fileExists) {
            return Source(
                kind = Source.Kind.UNVERIFIED_RECORDING,
                audioPath = audioRelativePath,
                verification = audioVerification,
                ttsAllowed = false,
                reason = "音频尚未审听，仅作辅助播放",
            )
        }
        return Source(
            kind = Source.Kind.UNAVAILABLE,
            audioPath = null,
            verification = audioVerification,
            ttsAllowed = false,
            reason = "没有可播放的音频，也没有离线美式英语语音",
        )
    }
}
