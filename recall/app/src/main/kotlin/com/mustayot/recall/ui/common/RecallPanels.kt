package com.mustayot.recall.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.sp
import com.mustayot.recall.ui.components.RecallMotionMark
import com.mustayot.recall.ui.components.RecallMotif
import com.mustayot.recall.ui.components.EditorialEntrance
import com.mustayot.recall.ui.components.editorialBreathing
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * V1.1「编辑式排版」页面基础面板（页面组 B 共用）。
 *
 * 全部只取设计令牌（`RecallDimens` / `RecallColors` / `RecallTypographyTokens`），
 * 不新增色值、字号、圆角与动效时长。视觉对应 `Recall_Full_Prototype.html` 中的：
 *  - `.eyebrow` + `.title` + `.muted`（页头）
 *  - `.list` + `.listrow`（分组列表：一个白底容器 + 细分隔线，不给每行叠卡片）
 *  - `.chip` / `.notice` / `.detailblock`
 */

/** 状态标签色调。文案本身就说明状态，颜色只是辅助（不靠颜色单独传递信息）。 */
enum class RecallChipTone { NEUTRAL, DANGER }

/** 提示条色调。 */
enum class RecallNoticeTone { INFO, DANGER }

/**
 * 页头：英文小标签（可选）+ 中文大标题 + 中文说明。
 *
 * 对应原型 `header()`：`RECALL / LIBRARY` 小字 → `你的词库` → `每一个词，都是积累。`
 * 中文标题只用 `pageTitleZh` 令牌，不自造字号。
 */
@Composable
fun PageHead(
    title: String,
    modifier: Modifier = Modifier,
    eyebrow: String? = null,
    subtitle: String? = null,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    EditorialEntrance(modifier = modifier.fillMaxWidth()) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
       Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
        if (eyebrow != null) {
            Text(
                text = eyebrow,
                color = colors.accent,
                style = typography.caption.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 1.5.sp),
            )
        }
        Text(text = title, color = colors.onSurface, style = typography.pageTitleZh)
        if (subtitle != null) {
            Text(text = subtitle, color = colors.onSurfaceSecondary, style = typography.caption)
        }
       }
       if (androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.25f) RecallMotionMark(Modifier.size(80.dp).editorialBreathing(), motif = when (eyebrow) {
           "RECALL / LIBRARY" -> RecallMotif.LIBRARY
           "INSIGHTS" -> RecallMotif.STATS
           "PREFERENCES" -> RecallMotif.SETTINGS
           else -> RecallMotif.LAYERS
       }, animateEntrance = false)
      }
    }
}

/**
 * 分组容器：surface 底 + 1dp 边线 + 普通容器圆角，内部用 [GroupDivider] 画细分隔线。
 *
 * 用法：
 * ```
 * GroupPanel {
 *     GroupRow("回收站", subtitle = "3 个词义", onClick = ...)
 *     GroupDivider()
 *     GroupRow("未分类词义", subtitle = "12 个词义", onClick = ...)
 * }
 * ```
 */
@Composable
fun GroupPanel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalRecallColors.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(RecallDimens.containerRadius),
        color = colors.surface,
        contentColor = colors.onSurface,
        border = BorderStroke(RecallDimens.borderWidth, colors.outline),
        tonalElevation = 0.dp,
        shadowElevation = 1.dp,
        content = { Column(content = content) },
    )
}

/** 分组容器内部的分隔线（细分隔，不给每行叠卡片）。 */
@Composable
fun GroupDivider(modifier: Modifier = Modifier) {
    val colors = LocalRecallColors.current
    HorizontalDivider(
        modifier = modifier.fillMaxWidth(),
        thickness = RecallDimens.borderWidth,
        color = colors.outline,
    )
}

/**
 * 分组列表行：标题 + 可选副标题 + 可选右侧数值 + 可选右侧动作/自定义尾部件。
 *
 * 触控目标 ≥48dp；传 [onClick] 时整行可点，并带「›」提示。
 * `role` 默认 Button，勾选类动作可传 `Role.Checkbox`。
 */
@Composable
fun GroupRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    role: Role = Role.Button,
    contentDescription: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val clickable = if (onClick != null && enabled) {
        Modifier.clickable(role = role, onClick = onClick)
    } else {
        Modifier
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = RecallDimens.minTouchTarget)
            .then(clickable)
            .padding(horizontal = RecallDimens.spacing16, vertical = RecallDimens.spacing12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
        ) {
            Text(
                text = title,
                color = if (enabled) colors.onSurface else colors.onSurfaceSecondary,
                style = typography.body.copy(fontWeight = FontWeight.SemiBold),
            )
            if (subtitle != null) {
                Text(text = subtitle, color = colors.onSurfaceSecondary, style = typography.caption)
            }
        }
        if (value != null) {
            Text(text = value, color = colors.onSurfaceSecondary, style = typography.caption)
        }
        if (trailing != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                content = trailing,
            )
        }
        if (onClick != null) {
            // 「›」只是视觉提示，语义由 clickable 合并后的标题承担，避免 TalkBack 读符号。
            Text(
                text = "›",
                modifier = Modifier.clearAndSetSemantics {},
                color = colors.onSurfaceSecondary,
                style = typography.body,
            )
        }
    }
}

/** 行内小动作文字（同一行里的次要动作，触控区仍 ≥48dp）。 */
@Composable
fun RowTextAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String? = null,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val label = contentDescription
    Text(
        text = text,
        modifier = modifier
            .heightIn(min = RecallDimens.minTouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = RecallDimens.spacing12, vertical = RecallDimens.spacing12)
            .semantics { if (label != null) this.contentDescription = label },
        color = if (enabled) colors.accent else colors.onSurfaceSecondary,
        style = typography.caption.copy(fontWeight = FontWeight.Medium),
        maxLines = 1,
    )
}

/** 状态标签：文案说明状态，颜色辅助。 */
@Composable
fun Chip(
    text: String,
    modifier: Modifier = Modifier,
    tone: RecallChipTone = RecallChipTone.NEUTRAL,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val background = colors.brandContainer
    val foreground = when (tone) {
        RecallChipTone.NEUTRAL -> colors.accent
        RecallChipTone.DANGER -> colors.scores.again
    }
    Text(
        text = text,
        modifier = modifier
            .background(background, RoundedCornerShape(RecallDimens.buttonRadius))
            .padding(horizontal = RecallDimens.spacing8, vertical = RecallDimens.spacing4),
        color = foreground,
        style = typography.caption,
        maxLines = 3,
    )
}

/** 提示条：边线容器 + 说明文字（原型 `.notice`）。 */
@Composable
fun NoticePanel(
    text: String,
    modifier: Modifier = Modifier,
    tone: RecallNoticeTone = RecallNoticeTone.INFO,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(RecallDimens.containerRadius),
        color = colors.surface,
        contentColor = colors.onSurface,
        border = BorderStroke(RecallDimens.borderWidth, colors.outline),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(
                horizontal = RecallDimens.spacing16,
                vertical = RecallDimens.spacing12,
            ),
            color = when (tone) {
                RecallNoticeTone.INFO -> colors.onSurfaceSecondary
                RecallNoticeTone.DANGER -> colors.scores.again
            },
            style = typography.caption,
        )
    }
}

/**
 * 词典编辑式小节：细分隔线 + 小标签 + 正文（原型 `.detailblock`）。
 *
 * 正文用 `body` 令牌并允许自然换行，不截断、不缩放。
 */
@Composable
fun DetailBlock(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    if (value.isBlank()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
    ) {
        GroupDivider()
        Text(
            text = label,
            modifier = Modifier.padding(top = RecallDimens.spacing12),
            color = colors.onSurfaceSecondary,
            style = typography.caption.copy(fontWeight = FontWeight.Medium),
        )
        Text(text = value, color = colors.onSurface, style = typography.body)
    }
}

/**
 * 统计数值单元：大数字（`statValue` 令牌）+ 说明。
 *
 * 无数据时调用方传「暂无数据」，这里不做任何 0 的兜底替换。
 */
@Composable
fun StatCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
    ) {
        Text(
            text = value,
            color = colors.onSurface,
            style = typography.statValue,
        )
        Text(text = label, color = colors.onSurfaceSecondary, style = typography.caption)
        if (supporting != null) {
            Text(text = supporting, color = colors.onSurfaceSecondary, style = typography.caption)
        }
    }
}
