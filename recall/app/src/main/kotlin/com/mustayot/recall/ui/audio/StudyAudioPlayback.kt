package com.mustayot.recall.ui.audio

import com.mustayot.recall.pronunciation.service.PlaybackOutcome
import com.mustayot.recall.pronunciation.service.PronunciationService

/**
 * 学习页发音动作的结果（R2-02 / R2-05，UI 侧口径）。
 *
 * 与发音域 `PronunciationService.PlaybackOutcome` 一一对应：
 *  - [PlayingCache] 命中本地缓存直接播放；
 *  - [PlayingRecording] 缓存缺失、刚刚自动获取并校验入库后播放；
 *  - [PlayingFallbackTts] 没有可用录音，用已验证的离线语音合成兜底（**不是真人录音**）；
 *  - [Unavailable] 确实播不了，带具体中文原因。
 */
sealed interface StudyAudioResult {
    data object PlayingCache : StudyAudioResult

    data class PlayingRecording(val bytes: Long? = null) : StudyAudioResult

    data class PlayingFallbackTts(val voiceName: String? = null) : StudyAudioResult

    data class Unavailable(val reason: String) : StudyAudioResult
}

/**
 * 学习页「发音」按钮的唯一动作入口（R2-02）。
 *
 * 语义固定为：**先放本地缓存 → 缓存缺失才自动联网获取 → 校验/原子入库 → 播放刚校验的那一份**；
 * 录音拿不到时才用已验证的离线语音合成兜底；都不行就如实返回原因。
 * 这里不判断「用户有没有整库下载」，也不需要用户先下载。
 *
 * 实现直接委托 `PronunciationService.playOrFetch`，这样「校验的 mediaAssetId 与播放的是同一个」
 * 和「presentationId 绑定、迟到回调丢弃」都由发音域保证（R2-05），UI 不再自己拼。
 */
object StudyAudioPlayback {

    suspend fun playOrFetch(
        service: PronunciationService,
        pronunciationId: String,
        presentationId: String? = null,
    ): StudyAudioResult = when (val outcome = service.playOrFetch(pronunciationId, presentationId)) {
        is PlaybackOutcome.PlayingCache -> StudyAudioResult.PlayingCache
        is PlaybackOutcome.PlayingRecording -> StudyAudioResult.PlayingRecording(outcome.bytes)
        is PlaybackOutcome.PlayingFallbackTts -> StudyAudioResult.PlayingFallbackTts(outcome.voiceName)
        is PlaybackOutcome.Unavailable -> StudyAudioResult.Unavailable(outcome.reason)
    }

    /** 结果 → 界面提示文案。每一句都必须是真话：TTS 永远标成「合成」，不写成真人录音。 */
    fun noticeText(result: StudyAudioResult): String = when (result) {
        StudyAudioResult.PlayingCache -> "离线缓存：已播放本地缓存的美式录音。"
        is StudyAudioResult.PlayingRecording -> "已获取美式音频并播放" +
            (result.bytes?.takeIf { it > 0 }?.let { "（${formatBytes(it)}）" } ?: "") + "。"

        is StudyAudioResult.PlayingFallbackTts -> "语音合成（后备）：${result.voiceName ?: "离线美式语音"}，" +
            "不是真人录音。"

        is StudyAudioResult.Unavailable -> result.reason
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    }
}
