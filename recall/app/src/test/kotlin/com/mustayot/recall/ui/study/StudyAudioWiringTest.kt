package com.mustayot.recall.ui.study

import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.data.CardContent
import com.mustayot.recall.data.Presentation
import com.mustayot.recall.ui.audio.StudyAudioPlayback
import com.mustayot.recall.ui.audio.StudyAudioResult
import com.mustayot.recall.ui.theme.RecallTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R2-02 / R2-05 学习页发音接线的界面与状态断言。
 *
 * 锁四件事：
 *  1. 获取中（`AudioUiState.PLAYING`）按钮显示「获取中…」并且**不再接受点击**（防重复触发）；
 *  2. `Unavailable` 时评分仍然 disabled（未成功播放不可评分，不许退化）；
 *  3. `PlayingFallbackTts` 的文案**必须写明「语音合成」**（不许把 TTS 说成真人录音）；
 *  4. 切卡后上一卡迟到的播放结果**不残留**到新卡（纯函数 `applyStudyAudioResult` 守卫）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StudyAudioWiringTest {

    @get:Rule
    val compose = createComposeRule()

    private val word = "invaluable"
    private val meaningZh = "极宝贵的；非常有用的"
    private val ipaUs = "/ɪnˈvæljuəbl/"

    @Test
    fun `获取中时按钮显示获取中且不可再点`() {
        compose.setContent {
            RecallTheme {
                CardFace(
                    presentation = presentation(CardDirection.AUDIO_TO_MEANING),
                    state = frontState(CardDirection.AUDIO_TO_MEANING).copy(
                        audioState = AudioUiState.PLAYING,
                    ),
                    onReveal = {},
                    onPlay = {},
                )
            }
        }
        compose.onNodeWithText("获取中…").assertIsDisplayed()
        // 播放控件这一轮没有挂点击动作 → 重复点击不会再次发起获取。
        compose.onNodeWithContentDescription("正在获取发音").assertHasNoClickAction()
        // 正面依然不泄答案。
        compose.onNodeWithText(word).assertDoesNotExist()
        compose.onNodeWithText(meaningZh).assertDoesNotExist()
    }

    @Test
    fun `播放失败时评分仍然不可用`() {
        val state = backState(CardDirection.AUDIO_TO_MEANING, audioPlayedOnce = false).copy(
            // 播放失败：卡片拿不到可用发音，评分区必须明确「这张卡不能评分」。
            audioAvailable = false,
            audioReason = "该读音有歧义，缺少已确认读音的美式录音",
            audioSourceKind = "none",
            listeningAllowed = false,
            audioState = AudioUiState.FAILED,
            audioPlaybackError = "该读音有歧义，缺少已确认读音的美式录音",
        )
        compose.setContent {
            RecallTheme {
                BottomActions(
                    state = state,
                    presentation = presentation(CardDirection.AUDIO_TO_MEANING, revealed = true),
                    onReveal = {},
                    onRate = {},
                    onSkip = {},
                )
            }
        }
        // 未播放成功 → 评分区必须明确写出「不能评分」，并且四档不可用。
        compose.onNodeWithText("这张卡不能评分", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("忘记，对应 Again").assertIsNotEnabled()
        compose.onNodeWithContentDescription("轻松，对应 Easy").assertIsNotEnabled()
    }

    @Test
    fun `语音合成后备的文案必须写明语音合成`() {
        val notice = StudyAudioPlayback.noticeText(
            StudyAudioResult.PlayingFallbackTts(voiceName = "en-us-x-sfg#female_1"),
        )
        assertTrue("TTS 文案必须出现「语音合成」：$notice", notice.contains("语音合成"))
        assertTrue("TTS 文案必须明确写「不是真人录音」：$notice", notice.contains("不是真人录音"))

        compose.setContent {
            RecallTheme {
                CardFace(
                    presentation = presentation(CardDirection.AUDIO_TO_MEANING),
                    state = frontState(CardDirection.AUDIO_TO_MEANING).copy(
                        audioState = AudioUiState.PLAYED,
                        audioNotice = notice,
                    ),
                    onReveal = {},
                    onPlay = {},
                )
            }
        }
        // 语音合成提示在卡片上如实出现（正面不泄答案的前提下）。
        val ttsNodes = compose.onAllNodesWithText("语音合成", substring = true).fetchSemanticsNodes()
        assertTrue("卡片上必须出现「语音合成」提示", ttsNodes.isNotEmpty())
    }

    @Test
    fun `命中缓存与刚获取的文案都可区分且都是真话`() {
        val cache = StudyAudioPlayback.noticeText(StudyAudioResult.PlayingCache)
        assertTrue(cache, cache.contains("离线缓存"))
        val fetched = StudyAudioPlayback.noticeText(StudyAudioResult.PlayingRecording(bytes = 24_576L))
        assertTrue(fetched, fetched.contains("已获取美式音频"))
        assertTrue(fetched, fetched.contains("24.0 KB"))
        val unavailable = StudyAudioPlayback.noticeText(
            StudyAudioResult.Unavailable("没有明确美式口音的录音（已拒绝英式/未知口音，不静默降级）"),
        )
        assertTrue(unavailable, unavailable.contains("不静默降级"))
    }

    @Test
    fun `切卡后上一卡迟到的播放结果不残留`() {
        val cardA = presentation(CardDirection.AUDIO_TO_MEANING, presentationId = "presentation-A")
        val cardB = presentation(CardDirection.AUDIO_TO_MEANING, presentationId = "presentation-B")

        val stateOnB = frontState(CardDirection.AUDIO_TO_MEANING).copy(
            presentation = cardB,
            audioState = AudioUiState.IDLE,
            audioPlayedOnce = false,
            audioNotice = null,
            audioPlaybackError = null,
        )

        // A 卡的成功结果迟到（此时界面已经在 B 卡上）。
        val afterLateSuccess = applyStudyAudioResult(
            state = stateOnB,
            presentationId = cardA.presentationId,
            result = StudyAudioResult.PlayingRecording(bytes = 1024L),
        )
        assertFalse("A 卡的播放成功不许写到 B 卡上", afterLateSuccess.audioPlayedOnce)
        assertEquals(AudioUiState.IDLE, afterLateSuccess.audioState)
        assertNull(afterLateSuccess.audioNotice)

        // A 卡的失败结果迟到，同样不许污染 B 卡。
        val afterLateFailure = applyStudyAudioResult(
            state = stateOnB,
            presentationId = cardA.presentationId,
            result = StudyAudioResult.Unavailable("网络不可用"),
        )
        assertEquals(AudioUiState.IDLE, afterLateFailure.audioState)
        assertNull(afterLateFailure.audioPlaybackError)

        // 同一个 presentationId 的结果才生效。
        val applied = applyStudyAudioResult(
            state = stateOnB,
            presentationId = cardB.presentationId,
            result = StudyAudioResult.PlayingCache,
        )
        assertTrue(applied.audioPlayedOnce)
        assertEquals(AudioUiState.PLAYED, applied.audioState)
    }

    @Test
    fun `不可用原因原样展示`() {
        val reason = "该读音有歧义，缺少已确认读音的美式录音"
        compose.setContent {
            RecallTheme {
                CardFace(
                    presentation = presentation(
                        CardDirection.AUDIO_TO_MEANING,
                        audioAvailable = false,
                        requiresAuditedRecording = true,
                    ),
                    state = frontState(CardDirection.AUDIO_TO_MEANING).copy(
                        audioAvailable = false,
                        audioReason = reason,
                        audioSourceKind = "none",
                        listeningAllowed = false,
                        audioState = AudioUiState.FAILED,
                        audioPlaybackError = reason,
                    ),
                    onReveal = {},
                    onPlay = {},
                )
            }
        }
        val reasonNodes = compose.onAllNodesWithText(reason, substring = true).fetchSemanticsNodes()
        assertTrue("不可用原因必须原样出现在界面上", reasonNodes.isNotEmpty())
        compose.onNodeWithText("发音不可用").assertIsDisplayed()
    }

    @Test
    fun `未缓存但可获取的普通词_发音按钮可点且点击触发播放`() {
        var played = false
        val p = presentation(CardDirection.AUDIO_TO_MEANING, revealed = false, audioAvailable = false)
        compose.setContent {
            RecallTheme {
                CardFace(
                    presentation = p,
                    state = frontState(CardDirection.AUDIO_TO_MEANING).copy(
                        audioAvailable = false,
                        audioReason = "尚未缓存",
                        audioSourceKind = "none",
                        listeningAllowed = false,
                    ),
                    onReveal = {},
                    onPlay = { played = true },
                )
            }
        }
        // 真实 Compose 点击路径：按钮可见、可点，点击触发播放（由 ViewModel/Service 完成获取）。
        compose.onNodeWithText("获取发音").assertIsDisplayed()
        compose.onNodeWithContentDescription("获取美式发音").performClick()
        assertTrue("未缓存但可获取的普通词，点击必须触发播放", played)
    }

    // ---------------------------------------------------------------- fixtures

    private fun frontState(direction: CardDirection) = StudyUiState(
        loading = false,
        presentation = presentation(direction),
        revealed = false,
        queueSize = 5,
        audioAvailable = true,
        audioSourceKind = "recording",
        listeningAllowed = true,
    )

    private fun backState(direction: CardDirection, audioPlayedOnce: Boolean = true) = StudyUiState(
        loading = false,
        presentation = presentation(direction, revealed = true),
        revealed = true,
        queueSize = 5,
        audioAvailable = true,
        audioSourceKind = "recording",
        listeningAllowed = true,
        audioPlayedOnce = audioPlayedOnce,
    )

    private fun presentation(
        direction: CardDirection,
        revealed: Boolean = false,
        presentationId: String = "presentation-1",
        audioAvailable: Boolean = true,
        requiresAuditedRecording: Boolean = false,
    ) = Presentation(
        presentationId = presentationId,
        sessionId = "session-1",
        cardId = "card-1",
        senseId = "sense-1",
        direction = direction,
        content = CardContent(
            word = word,
            kind = "word",
            pos = PartOfSpeech.ADJECTIVE,
            meaningZh = meaningZh,
            definitionEn = null,
            exampleEn = null,
            exampleZh = null,
            collocations = emptyList(),
            synonymNotes = emptyList(),
            antonyms = emptyList(),
            commonErrors = emptyList(),
            register = null,
            ipaUs = ipaUs,
            pronunciationId = "pronunciation-1",
            pronunciationVerification = "source_checked",
            audioRelativePath = "audio/sample.ogg",
            audioSha256 = null,
            audioVerification = null,
            promptEnToZh = null,
            promptZhToEn = null,
            requiresAuditedRecording = requiresAuditedRecording,
        ),
        revealed = revealed,
        sessionVersion = 3L,
        cursor = 0,
        queueSize = 5,
        siblingException = false,
        audioAvailable = audioAvailable,
        audioReason = if (audioAvailable) null else "该读音有歧义，缺少已确认读音的美式录音",
        audioSourceKind = if (audioAvailable) "recording" else "none",
        listeningAllowed = audioAvailable,
    )
}
