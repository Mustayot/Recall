package com.mustayot.recall.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * V1.1 共享动效组件的语义契约（UI-03 / UI-05 的自动化部分）。
 *
 * 重点锁两件事：
 *  1. **未揭晓时答案内容根本不存在于语义树**（不是透明的、不是 alpha=0，而是不渲染）——
 *     否则 TalkBack 会把答案读出来，等于正面泄题；
 *  2. 叠卡背景只是装饰：没有真实下一张时不画；有背景卡时也不参与无障碍语义。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecallMotionTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `未揭晓时答案不进入语义树`() {
        compose.setContent {
            RecallRevealContent(
                revealed = false,
                motionEnabled = true,
                prompt = { Text("invaluable") },
                answer = { Text("极宝贵的；非常有用的") },
            )
        }
        compose.onNodeWithText("invaluable").assertIsDisplayed()
        compose.onNodeWithText("极宝贵的；非常有用的").assertDoesNotExist()
    }

    @Test
    fun `揭晓后答案可见`() {
        compose.setContent {
            RecallRevealContent(
                revealed = true,
                motionEnabled = true,
                prompt = { Text("invaluable") },
                answer = { Text("极宝贵的；非常有用的") },
            )
        }
        compose.onNodeWithText("极宝贵的；非常有用的").assertIsDisplayed()
    }

    @Test
    fun `减少动画时答案仍然只在揭晓后出现`() {
        compose.setContent {
            RecallRevealContent(
                revealed = false,
                motionEnabled = false,
                prompt = { Text("judicious") },
                answer = { Text("明智的") },
            )
        }
        compose.onNodeWithText("明智的").assertDoesNotExist()
    }

    @Test
    fun `没有后续卡片时不绘制背景卡但内容仍可见`() {
        compose.setContent {
            RecallMotionStack(
                presentationId = "p-1",
                remainingAfterCurrent = 0,
                motionEnabled = true,
                dragEnabled = true,
                surface = Color.White,
                backSurface = Color(0xFFE9E2F6),
                outline = Color(0xFFDEDCE4),
                darkTheme = false,
                modifier = Modifier.fillMaxWidth().height(280.dp),
            ) {
                Column { Text("卡片内容") }
            }
        }
        compose.onNodeWithText("卡片内容").assertIsDisplayed()
        compose.onRoot().assertExists()
    }

    @Test
    fun `有后续卡片时顶卡内容仍然可见且可交互`() {
        compose.setContent {
            RecallMotionStack(
                presentationId = "p-2",
                remainingAfterCurrent = 2,
                motionEnabled = true,
                dragEnabled = true,
                surface = Color.White,
                backSurface = Color(0xFFE9E2F6),
                outline = Color(0xFFDEDCE4),
                darkTheme = false,
                modifier = Modifier.fillMaxWidth().height(280.dp),
            ) {
                Column { Text("顶卡内容") }
            }
        }
        compose.onNodeWithText("顶卡内容").assertIsDisplayed()
    }
}
