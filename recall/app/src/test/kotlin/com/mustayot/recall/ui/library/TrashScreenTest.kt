package com.mustayot.recall.ui.library

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.mustayot.recall.core.domain.PartOfSpeech
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 回收站契约（UI-06 的自动化部分）：**永久删除必须二次确认**，点一次按钮不删除任何数据。
 *
 * 用真实的状态提升方式驱动同一个 Composable：点「永久删除」只发出确认请求，
 * 只有再点对话框里的「确认永久删除」才会调用删除。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h2400dp-xhdpi")
class TrashScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private val item = TrashItem(
        senseId = "sense-1",
        word = "albeit",
        pos = PartOfSpeech.CONJUNCTION,
        meaningZh = "尽管；虽然",
    )

    @Test
    fun `永久删除需要二次确认`() {
        var confirmCalls = 0
        compose.setContent {
            var state by remember { mutableStateOf(TrashUiState(loading = false, items = listOf(item))) }
            TrashContent(
                state = state,
                onBack = {},
                onRestore = {},
                onRequestDelete = { target -> state = state.copy(pendingDelete = target) },
                onConfirmDelete = {
                    confirmCalls += 1
                    state = state.copy(pendingDelete = null, items = emptyList())
                },
                onDismissDelete = { state = state.copy(pendingDelete = null) },
                onRetry = {},
                onConsumeMessage = {},
            )
        }

        // 第一次点：只弹确认，不动数据
        compose.onNodeWithText("永久删除").performClick()
        compose.onNodeWithText("永久删除「albeit」？").assertIsDisplayed()
        compose.onNodeWithText("确认永久删除").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, confirmCalls) }

        // 二次确认后才真正删除
        compose.onNodeWithText("确认永久删除").performClick()
        compose.runOnIdle { assertEquals(1, confirmCalls) }
    }

    @Test
    fun `取消确认不会删除数据`() {
        var confirmCalls = 0
        compose.setContent {
            var state by remember { mutableStateOf(TrashUiState(loading = false, items = listOf(item))) }
            TrashContent(
                state = state,
                onBack = {},
                onRestore = {},
                onRequestDelete = { target -> state = state.copy(pendingDelete = target) },
                onConfirmDelete = {
                    confirmCalls += 1
                    state = state.copy(pendingDelete = null)
                },
                onDismissDelete = { state = state.copy(pendingDelete = null) },
                onRetry = {},
                onConsumeMessage = {},
            )
        }
        compose.onNodeWithText("永久删除").performClick()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertEquals(0, confirmCalls) }
        compose.onNodeWithText("albeit").assertIsDisplayed()
    }

    @Test
    fun `恢复按钮把词义交回仓库处理`() {
        val restored = mutableListOf<String>()
        compose.setContent {
            TrashContent(
                state = TrashUiState(loading = false, items = listOf(item)),
                onBack = {},
                onRestore = { restored += it.senseId },
                onRequestDelete = {},
                onConfirmDelete = {},
                onDismissDelete = {},
                onRetry = {},
                onConsumeMessage = {},
            )
        }
        compose.onNodeWithText("恢复").performClick()
        compose.runOnIdle { assertEquals(listOf("sense-1"), restored) }
    }

    @Test
    fun `空回收站显示空状态而不是零值列表`() {
        compose.setContent {
            TrashContent(
                state = TrashUiState(loading = false, items = emptyList()),
                onBack = {},
                onRestore = {},
                onRequestDelete = {},
                onConfirmDelete = {},
                onDismissDelete = {},
                onRetry = {},
                onConsumeMessage = {},
            )
        }
        compose.onNodeWithText("回收站是空的").assertIsDisplayed()
    }
}
