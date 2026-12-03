package com.mustayot.recall.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.SettingSwitchRow
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens
import kotlin.math.roundToInt

/**
 * 每日提醒（对照原型 `reminders`）：开关 + 时间选择。
 *
 * 时间取 5 分钟粒度，写入 `SettingsRepository` 后同步重排 WorkManager 任务；
 * 只使用近似时间的周期任务，不申请精确闹钟权限。
 */
@Composable
fun ReminderPage(
    state: SettingsUiState,
    onBack: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onPreviewMinute: (Int) -> Unit,
    onPersistMinute: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    Column(modifier = Modifier.fillMaxSize()) {
        RecallTopBar(title = "每日提醒", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = RecallDimens.pageHorizontal,
                end = RecallDimens.pageHorizontal,
                top = RecallDimens.spacing8,
                bottom = RecallDimens.spacing24,
            ),
            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
        ) {
            item(key = "head") {
                PageHead(
                    eyebrow = "REMINDERS",
                    title = "每日提醒",
                    subtitle = "只有当天确实有内容需要学习时才提醒。",
                )
            }

            item(key = "switch") {
                GroupPanel {
                    SettingSwitchRow(
                        title = "开启每日提醒",
                        checked = state.reminderEnabled,
                        onCheckedChange = onToggle,
                        supporting = "默认 20:00（学习时区）；系统可能延后，强制停止应用时不保证提醒。",
                    )
                }
            }

            item(key = "time") {
                GroupPanel {
                    Column(
                        modifier = Modifier.padding(RecallDimens.spacing16),
                        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                    ) {
                        Text(
                            text = "提醒时间：${state.reminderLabel}",
                            color = colors.onSurface,
                            style = typography.body.copy(fontWeight = FontWeight.SemiBold),
                        )
                        Text(
                            text = "学习时区：${state.zoneId.ifBlank { "（尚未读取）" }}",
                            color = colors.onSurfaceSecondary,
                            style = typography.caption,
                        )
                        Slider(
                            value = state.reminderMinuteOfDay.toFloat(),
                            onValueChange = { value -> onPreviewMinute((value / 5).roundToInt() * 5) },
                            onValueChangeFinished = onPersistMinute,
                            valueRange = 0f..(24 * 60 - 5).toFloat(),
                            enabled = state.reminderEnabled,
                        )
                        Text(
                            text = if (state.reminderEnabled) {
                                "拖动调整时间，松手即保存。"
                            } else {
                                "先打开上面的开关，时间设置才会生效。"
                            },
                            color = colors.onSurfaceSecondary,
                            style = typography.caption,
                        )
                    }
                }
            }

            item(key = "notice") {
                NoticePanel(
                    text = "提醒使用近似时间的周期任务，不申请精确闹钟权限；" +
                        "Android 13 及以上首次开启时会请求通知权限，拒绝后提醒不会弹出。",
                )
            }
        }
    }
}
