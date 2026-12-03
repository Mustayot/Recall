package com.mustayot.recall.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.CircleShape
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 顶栏：标题 + 可选返回 + 可选右侧动作。
 *
 * 不自带 Surface / 阴影，由页面决定底色；返回键触控区固定 48×48dp。
 */
@Composable
fun RecallTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    backLabel: String = "返回",
    actions: @Composable RowScope.() -> Unit = {},
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = RecallDimens.topBarHeight)
            .padding(horizontal = RecallDimens.spacing12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            BackTouchTarget(label = backLabel, onClick = onBack)
            Spacer(modifier = Modifier.width(RecallDimens.spacing4))
        }
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            color = colors.onSurface,
            style = typography.body.copy(
                fontSize = 20.sp,
                lineHeight = 28.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
            content = actions,
        )
    }
}

/** 无图标依赖的返回键：48×48dp 触控区 + 完整无障碍语义。 */
@Composable
private fun BackTouchTarget(
    label: String,
    onClick: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Box(
        modifier = Modifier
            .size(RecallDimens.minTouchTarget)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "\u2190",
                color = colors.onSurface,
                style = typography.body.copy(fontSize = 20.sp),
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** 顶栏右侧的文字型动作按钮（同样 48dp 高，避免小触控区）。 */
@Composable
fun TopBarTextAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Box(
        modifier = modifier
            .heightIn(min = RecallDimens.minTouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = RecallDimens.spacing12),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (enabled) colors.accent else colors.onSurfaceSecondary,
            style = typography.body.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}
