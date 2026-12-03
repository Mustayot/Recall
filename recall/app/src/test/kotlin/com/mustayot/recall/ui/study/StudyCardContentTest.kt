package com.mustayot.recall.ui.study

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.data.CardContent
import com.mustayot.recall.data.Presentation
import com.mustayot.recall.ui.theme.RecallTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 学习页卡面与评分区的硬约束（契约 UI-03 / UI-05 的自动化部分）。
 *
 * 锁死三件事：
 *  1. 三个方向的**正面都不泄漏答案**（英译中不给中文释义、中译英不给英文拼写、听音卡两个都不给）；
 *  2. 未揭晓时四档评分**不存在**，只有「显示答案」；揭晓后才出现四档；
 *  3. 听音卡**没有成功播放过**时四档评分是 disabled（R04/原契约：播过才可评）。
 *
 * 这里渲染的是页面真实使用的卡面/评分区 composable（`CardFace` / `BottomActions`），
 * 不是另写一份示例实现，所以断言的对象就是线上界面。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StudyCardContentTest {

    @get:Rule
    val compose = createComposeRule()

    private val word = "invaluable"
    private val meaningZh = "极宝贵的；非常有用的"
    private val ipaUs = "/ɪnˈvæljuəbl/"

    @Test
    fun `英译中正面显示词形但不显示中文释义与音标`() {
        compose.setContent {
            RecallTheme {
                CardFace(
                    presentation = presentation(CardDirection.EN_TO_ZH),
                    state = frontState(),
                    onReveal = {},
                    onPlay = {},
                )
            }
        }
        compose.onNodeWithText(word).assertIsDisplayed()
        compose.onNodeWithText(meaningZh).assertDoesNotExist()
        compose.onNodeWithText(ipaUs).assertDoesNotExist()
    }

    @Test
    fun `中译英正面显示中文测试提示但不显示英文拼写与音标`() {
        compose.setContent {
            RecallTheme {
                CardFace(
                    presentation = presentation(CardDirection.ZH_TO_EN),
                    state = frontState(CardDirection.ZH_TO_EN),
                    onReveal = {},
                    onPlay = {},
                )
            }
        }
        compose.onNodeWithText(meaningZh).assertIsDisplayed()
        compose.onNodeWithText(word).assertDoesNotExist()
        compose.onNodeWithText(ipaUs).assertDoesNotExist()
    }

    @Test
    fun `听音卡正面不显示词形音标与中文答案`() {
        compose.setContent {
            RecallTheme {
                CardFace(
                    presentation = presentation(CardDirection.AUDIO_TO_MEANING),
                    state = frontState(CardDirection.AUDIO_TO_MEANING),
                    onReveal = {},
                    onPlay = {},
                )
            }
        }
        // 只有播放控件与状态，任何答案信息都不出现。
        compose.onNodeWithText("播放发音").assertIsDisplayed()
        compose.onNodeWithText(word).assertDoesNotExist()
        compose.onNodeWithText(meaningZh).assertDoesNotExist()
        compose.onNodeWithText(ipaUs).assertDoesNotExist()
    }

    @Test
    fun `未揭晓时只有显示答案四档评分不可见`() {
        compose.setContent {
            RecallTheme {
                BottomActions(
                    state = frontState(),
                    presentation = presentation(CardDirection.EN_TO_ZH),
                    onReveal = {},
                    onRate = {},
                    onSkip = {},
                )
            }
        }
        compose.onNodeWithText("显示答案").assertIsDisplayed()
        compose.onNodeWithText("忘记").assertDoesNotExist()
        compose.onNodeWithText("记得").assertDoesNotExist()
    }

    @Test
    fun `揭晓后四档评分可见`() {
        compose.setContent {
            RecallTheme {
                BottomActions(
                    state = backState(),
                    presentation = presentation(CardDirection.EN_TO_ZH, revealed = true),
                    onReveal = {},
                    onRate = {},
                    onSkip = {},
                )
            }
        }
        compose.onNodeWithText("忘记").assertIsDisplayed()
        compose.onNodeWithText("困难").assertIsDisplayed()
        compose.onNodeWithText("记得").assertIsDisplayed()
        compose.onNodeWithText("轻松").assertIsDisplayed()
    }

    @Test
    fun `听音卡未成功播放时四档评分不可用`() {
        compose.setContent {
            RecallTheme {
                BottomActions(
                    state = backState(CardDirection.AUDIO_TO_MEANING, audioPlayedOnce = false),
                    presentation = presentation(CardDirection.AUDIO_TO_MEANING, revealed = true),
                    onReveal = {},
                    onRate = {},
                    onSkip = {},
                )
            }
        }
        compose.onNodeWithContentDescription("忘记，对应 Again").assertIsNotEnabled()
        compose.onNodeWithContentDescription("记得，对应 Good").assertIsNotEnabled()
    }

    @Test
    fun `听音卡播放成功后四档评分可用`() {
        compose.setContent {
            RecallTheme {
                BottomActions(
                    state = backState(CardDirection.AUDIO_TO_MEANING, audioPlayedOnce = true),
                    presentation = presentation(CardDirection.AUDIO_TO_MEANING, revealed = true),
                    onReveal = {},
                    onRate = {},
                    onSkip = {},
                )
            }
        }
        compose.onNodeWithContentDescription("忘记，对应 Again").assertIsEnabled()
        compose.onNodeWithContentDescription("记得，对应 Good").assertIsEnabled()
    }

    @Test
    fun `提交中四档评分不可用`() {
        // 连点保护：提交中（busy=true）四档必须全部 disabled，UI 层不再放第二个评分事件。
        compose.setContent {
            RecallTheme {
                BottomActions(
                    state = backState().copy(busy = true),
                    presentation = presentation(CardDirection.EN_TO_ZH, revealed = true),
                    onReveal = {},
                    onRate = {},
                    onSkip = {},
                )
            }
        }
        compose.onNodeWithContentDescription("忘记，对应 Again").assertIsNotEnabled()
        compose.onNodeWithContentDescription("轻松，对应 Easy").assertIsNotEnabled()
    }

    @Test
    fun `离场动画期间新卡不可评分`() {
        // transitioning（exit != null）时 canRate 必须为 false：动画里不能再插一笔评分。
        val old = presentation(CardDirection.EN_TO_ZH, revealed = true)
        val transitioning = backState().copy(
            exit = CardExitState(snapshot = old, ratingIsAgain = false),
        )
        compose.setContent {
            RecallTheme {
                BottomActions(
                    state = transitioning,
                    presentation = presentation(CardDirection.EN_TO_ZH, revealed = true),
                    onReveal = {},
                    onRate = {},
                    onSkip = {},
                )
            }
        }
        compose.onNodeWithContentDescription("忘记，对应 Again").assertIsNotEnabled()
    }

    // ---------------------------------------------------------------- fixtures

    private fun frontState(direction: CardDirection = CardDirection.EN_TO_ZH) = StudyUiState(
        loading = false,
        presentation = presentation(direction),
        revealed = false,
        queueSize = 5,
        audioAvailable = true,
        audioSourceKind = "recording",
        listeningAllowed = true,
    )

    /** 状态里的展示必须与页面渲染的那张卡一致，否则 `canRate` 会按另一张卡判断。 */
    private fun backState(
        direction: CardDirection = CardDirection.EN_TO_ZH,
        audioPlayedOnce: Boolean = true,
    ) = StudyUiState(
        loading = false,
        presentation = presentation(direction, revealed = true),
        revealed = true,
        queueSize = 5,
        audioAvailable = true,
        audioSourceKind = "recording",
        listeningAllowed = true,
        audioPlayedOnce = audioPlayedOnce,
    )

    private fun presentation(direction: CardDirection, revealed: Boolean = false) = Presentation(
        presentationId = "presentation-1",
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
        ),
        revealed = revealed,
        sessionVersion = 3L,
        cursor = 0,
        queueSize = 5,
        siblingException = false,
        audioAvailable = true,
        audioReason = null,
        audioSourceKind = "recording",
        listeningAllowed = true,
    )
}
