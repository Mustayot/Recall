package com.mustayot.recall.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.ui.components.RecallCard
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 中文词性标签。英文学习内容保持原文，只有界面标签翻译。 */
fun PartOfSpeech.labelZh(): String = when (this) {
    PartOfSpeech.NOUN -> "名词"
    PartOfSpeech.VERB -> "动词"
    PartOfSpeech.ADJECTIVE -> "形容词"
    PartOfSpeech.ADVERB -> "副词"
    PartOfSpeech.PRONOUN -> "代词"
    PartOfSpeech.PREPOSITION -> "介词"
    PartOfSpeech.CONJUNCTION -> "连词"
    PartOfSpeech.DETERMINER -> "限定词"
    PartOfSpeech.INTERJECTION -> "感叹词"
    PartOfSpeech.NUMERAL -> "数词"
    PartOfSpeech.PHRASE -> "短语"
    PartOfSpeech.OTHER -> "其他"
}

private val weekdayFormatter = DateTimeFormatter.ofPattern("M 月 d 日 EEE", Locale.SIMPLIFIED_CHINESE)
private val monthDayFormatter = DateTimeFormatter.ofPattern("M 月 d 日", Locale.SIMPLIFIED_CHINESE)

/** 首页日期文案，例如「11 月 24 日 周一」，按学习时区计算。 */
fun studyDayLabel(nowUtcMillis: Long, zone: ZoneId): String =
    weekdayFormatter.format(Instant.ofEpochMilli(nowUtcMillis).atZone(zone))

/** 统计页日期短文案，例如「11 月 24 日」。 */
fun shortDayLabel(nowUtcMillis: Long, zone: ZoneId): String =
    monthDayFormatter.format(Instant.ofEpochMilli(nowUtcMillis).atZone(zone))

/** 学习时区。设置里的 zoneId 非法时退回设备时区。 */
fun zoneOf(zoneId: String): ZoneId = runCatching { ZoneId.of(zoneId) }.getOrElse { ZoneId.systemDefault() }

/** 统一确认对话框：永久删除、放弃编辑、恢复覆盖等必须二次确认。 */
@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmLabel: String = "确认",
    dismissLabel: String = "取消",
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        shape = RoundedCornerShape(RecallDimens.cardRadius),
        titleContentColor = colors.onSurface,
        textContentColor = colors.onSurfaceSecondary,
        title = { Text(text = title, style = typography.body.copy(fontWeight = FontWeight.SemiBold)) },
        text = { Text(text = message, style = typography.caption) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = confirmLabel, color = colors.scores.again, style = typography.body)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = dismissLabel, color = colors.accent, style = typography.body)
            }
        },
    )
}

/** 设置项：标题 + 说明 + 右侧开关。整行 48dp 触控目标。 */
@Composable
fun SettingSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    enabled: Boolean = true,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = RecallDimens.minTouchTarget)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(
                horizontal = RecallDimens.pageHorizontal,
                vertical = RecallDimens.spacing16,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing16),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4)) {
            Text(
                text = title,
                color = if (enabled) colors.onSurface else colors.onSurfaceSecondary,
                style = typography.body,
                softWrap = true,
            )
            if (supporting != null) {
                Text(
                    text = supporting,
                    color = colors.onSurfaceSecondary,
                    style = typography.caption,
                    softWrap = true,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

/** 设置项：标题 + 说明，右侧是整行可点的动作文字。 */
@Composable
fun SettingActionRow(
    title: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    enabled: Boolean = true,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    RecallCard(
        modifier = modifier.fillMaxWidth(),
        onClick = if (enabled) onAction else null,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            horizontal = RecallDimens.spacing16,
            vertical = RecallDimens.spacing12,
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4)) {
                Text(
                    text = title,
                    color = if (enabled) colors.onSurface else colors.onSurfaceSecondary,
                    style = typography.body,
                )
                if (supporting != null) {
                    Text(text = supporting, color = colors.onSurfaceSecondary, style = typography.caption)
                }
            }
            Text(
                text = actionLabel,
                color = if (enabled) colors.accent else colors.onSurfaceSecondary,
                style = typography.body.copy(fontWeight = FontWeight.Medium),
            )
        }
    }
}

/** 统一输入框：颜色、圆角、边线全部走设计令牌。 */
@Composable
fun RecallTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    minLines: Int = 1,
    enabled: Boolean = true,
    supporting: String? = null,
    placeholder: String? = null,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4)) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            singleLine = singleLine,
            minLines = minLines,
            shape = RoundedCornerShape(RecallDimens.buttonRadius),
            textStyle = typography.body,
            placeholder = placeholder?.let { hint ->
                { Text(text = hint, color = colors.onSurfaceSecondary, style = typography.caption) }
            },
            label = { Text(text = label, style = typography.caption, color = colors.onSurfaceSecondary) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = colors.onSurface,
                unfocusedTextColor = colors.onSurface,
                disabledTextColor = colors.onSurfaceSecondary,
                focusedBorderColor = colors.accent,
                unfocusedBorderColor = colors.outline,
                disabledBorderColor = colors.outline,
                focusedLabelColor = colors.accent,
                unfocusedLabelColor = colors.onSurfaceSecondary,
                cursorColor = colors.accent,
                focusedContainerColor = colors.surface,
                unfocusedContainerColor = colors.surface,
                disabledContainerColor = colors.surface,
            ),
        )
        if (supporting != null) {
            Text(text = supporting, color = colors.onSurfaceSecondary, style = typography.caption)
        }
    }
}

/** 区块小标题。 */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Text(
        text = text,
        modifier = modifier,
        color = colors.onSurfaceSecondary,
        style = typography.caption.copy(fontWeight = FontWeight.Medium),
    )
}

/** 正文段落。 */
@Composable
fun BodyLine(text: String, modifier: Modifier = Modifier, emphasize: Boolean = false) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Text(
        text = text,
        modifier = modifier.fillMaxWidth(),
        color = colors.onSurface,
        style = if (emphasize) typography.body.copy(fontWeight = FontWeight.SemiBold) else typography.body,
    )
}

/** 辅助说明文字。 */
@Composable
fun HintLine(text: String, modifier: Modifier = Modifier) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Text(
        text = text,
        modifier = modifier.fillMaxWidth(),
        color = colors.onSurfaceSecondary,
        style = typography.caption,
    )
}

/** 分隔卡片内部小节用的细线。 */
@Composable
fun TokenDivider(modifier: Modifier = Modifier) {
    val colors = LocalRecallColors.current
    androidx.compose.material3.HorizontalDivider(
        modifier = modifier.fillMaxWidth(),
        thickness = RecallDimens.borderWidth,
        color = colors.outline,
    )
}
