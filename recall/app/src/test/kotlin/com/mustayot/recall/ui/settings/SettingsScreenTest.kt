package com.mustayot.recall.ui.settings

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 设置页的分组契约（UI-01 / UI-06 的自动化部分）：
 * 「偏好设置」必须按 学习 / 外观 / 发音 / 提醒 / 数据管理 / 关于 六组排列，
 * 且数据管理里保留导入、CSV 导出与备份恢复三个既有入口。
 *
 * 页面是可滚动的长表单，因此断言前先 `performScrollTo()`（模拟用户滚到该组）。
 */
@RunWith(RobolectricTestRunner::class)
// 高窗口：设置总览是长表单，测试需要一次把六组都纳入布局。
@Config(sdk = [34], qualifiers = "w411dp-h2400dp-xhdpi")
class SettingsScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private fun showOverview() {
        compose.setContent {
            SettingsOverview(
                state = SettingsUiState(
                    loading = false,
                    themeMode = "system",
                    dailyNewSenseQuota = 20,
                    desiredRetention = 0.90,
                    zoneId = "Asia/Shanghai",
                    zoneInput = "Asia/Shanghai",
                    reminderEnabled = true,
                    reminderMinuteOfDay = 20 * 60,
                ),
                onPreviewQuota = {},
                onPersistQuota = {},
                onPreviewRetention = {},
                onPersistRetention = {},
                onZoneInputChange = {},
                onSaveZone = {},
                onSetTheme = {},
                onOpenImport = {},
                onExportCsv = {},
                onOpenPronunciation = {},
                onOpenReminder = {},
                onOpenBackup = {},
                onOpenAbout = {},
                onConsumeMessage = {},
            )
        }
    }

    @Test
    fun `偏好设置分组标题齐全`() {
        showOverview()
        compose.onNodeWithText("偏好设置").assertIsDisplayed()
        listOf("学习", "外观", "发音", "提醒", "数据管理", "关于").forEach { title ->
            compose.onNodeWithText(title).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun `数据管理保留导入导出与备份恢复入口`() {
        showOverview()
        compose.onNodeWithText("导入词库").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("导出复习历史 CSV").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("备份与恢复").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `发音与提醒子页入口写清当前状态`() {
        showOverview()
        compose.onNodeWithText("发音能力 / 语音选择").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("每日提醒").performScrollTo().assertIsDisplayed()
        // 提醒开启时展示真实时间，而不是「示例」
        compose.onNodeWithText("已开启 · 每天 20:00").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `学习参数展示真实生效范围`() {
        showOverview()
        compose.onNodeWithText("20 个/天（0–200，全局共享，不按词库乘算）").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("0.90（0.70–0.99，默认 0.90）").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("当前：Asia/Shanghai（每日 04:00 切换学习日；旅行时不会自动切换）")
            .performScrollTo()
            .assertIsDisplayed()
    }
}
