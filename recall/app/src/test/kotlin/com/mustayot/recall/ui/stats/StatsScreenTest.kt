package com.mustayot.recall.ui.stats

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 统计页的「无假数据」契约（UI-07 的自动化部分）。
 *
 * 锁三件事：
 *  1. 没有任何真实数据时显示「暂无数据」，**不是 0 / 0% / 演示数值**；
 *  2. 有真实数据时原样显示真实数字（不取整、不美化、不设上限）；
 *  3. 七日到期全为 0 时不画柱子，而不是画七根 0 高度的假图。
 */
@RunWith(RobolectricTestRunner::class)
// 高窗口：统计页是长列表，测试需要一次把整页纳入布局，避免「在树里但不可见」的误判。
@Config(sdk = [34], qualifiers = "w411dp-h2400dp-xhdpi")
class StatsScreenTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `没有任何数据时显示暂无数据而不是零值`() {
        compose.setContent {
            StatsContent(
                state = StatsUiState(loading = false),
                onRefresh = {},
            )
        }
        compose.onNodeWithText("暂无数据").assertIsDisplayed()
        // 空状态下不应该出现任何统计数字
        compose.onNodeWithText("0").assertDoesNotExist()
    }

    @Test
    fun `有真实数据时显示真实数值与正确率`() {
        compose.setContent {
            StatsContent(
                state = StatsUiState(
                    loading = false,
                    newSenses = 7,
                    reviewedCards = 23,
                    ratingTotal = 31,
                    accuracyText = "84%",
                    activeDurationText = "12 分钟",
                    weakCount = 4,
                    totalSenses = 120,
                    introducedSenses = 45,
                    futureDays = listOf(
                        FutureDay("今天", 3),
                        FutureDay("明天", 1),
                        FutureDay("11 月 27 日", 0),
                    ),
                ),
                onRefresh = {},
            )
        }
        compose.onNodeWithText("7").assertIsDisplayed()
        compose.onNodeWithText("23").assertIsDisplayed()
        compose.onNodeWithText("31").assertIsDisplayed()
        compose.onNodeWithText("84%").assertIsDisplayed()
        compose.onNodeWithText("12 分钟").assertIsDisplayed()
        compose.onNodeWithText("4").assertIsDisplayed()
        compose.onNodeWithText("45 / 120").assertIsDisplayed()
        compose.onNodeWithText("暂无数据").assertDoesNotExist()
    }

    @Test
    fun `七日到期全为零时不画柱状图`() {
        compose.setContent {
            StatsContent(
                state = StatsUiState(
                    loading = false,
                    ratingTotal = 5,
                    accuracyText = "80%",
                    totalSenses = 10,
                    introducedSenses = 10,
                    futureDays = List(7) { FutureDay("第 ${it + 1} 天", 0) },
                ),
                onRefresh = {},
            )
        }
        compose.onNodeWithText("未来七天没有到期卡片，所以没有柱状图可画。").assertIsDisplayed()
    }

    @Test
    fun `加载中不显示统计数字`() {
        compose.setContent {
            StatsContent(
                state = StatsUiState(loading = true, ratingTotal = 99, newSenses = 99),
                onRefresh = {},
            )
        }
        compose.onNodeWithText("正在统计…").assertIsDisplayed()
        compose.onNodeWithText("99").assertDoesNotExist()
    }
}
