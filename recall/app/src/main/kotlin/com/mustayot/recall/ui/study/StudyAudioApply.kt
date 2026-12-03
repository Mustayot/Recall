package com.mustayot.recall.ui.study

import com.mustayot.recall.ui.audio.StudyAudioPlayback
import com.mustayot.recall.ui.audio.StudyAudioResult

/**
 * 把一次发音动作的结果写回界面状态（R2-02 / R2-05）。
 *
 * **唯一守则：只写给「它自己那张卡」。** 播放是异步的：用户点了发音之后可能马上评分、
 * 撤销或跳过，上一卡的获取/播放回调这时才回来。如果当前展示已经不是发起请求的那张卡，
 * 这里原样返回旧状态，不把旧卡的成功/失败/提示残留到新卡上
 * （发音域还会在单飞接口里按 `presentationId` 丢弃迟到的回调，UI 侧这道守卫是第二道防线）。
 *
 * 抽成纯函数是为了能在 JVM 上直接断言「切卡后旧状态不残留」，不必起整个 ViewModel 容器。
 */
internal fun applyStudyAudioResult(
    state: StudyUiState,
    presentationId: String,
    result: StudyAudioResult,
): StudyUiState {
    if (state.presentation?.presentationId != presentationId) return state
    return when (result) {
        StudyAudioResult.PlayingCache, is StudyAudioResult.PlayingRecording ->
            state.copy(
                audioState = AudioUiState.PLAYED,
                audioPlayedOnce = true,
                audioPlaybackError = null,
                audioNotice = StudyAudioPlayback.noticeText(result),
            )

        // TTS 只是后备：文案里必须出现「语音合成」，不许冒充真人录音。
        is StudyAudioResult.PlayingFallbackTts -> state.copy(
            audioState = AudioUiState.PLAYED,
            audioPlayedOnce = true,
            audioPlaybackError = null,
            audioNotice = StudyAudioPlayback.noticeText(result),
        )

        // 播放失败不给评分：audioPlayedOnce 必须保持/回到 false。
        is StudyAudioResult.Unavailable -> state.copy(
            audioState = AudioUiState.FAILED,
            audioPlayedOnce = false,
            audioPlaybackError = result.reason,
            audioNotice = null,
        )
    }
}
