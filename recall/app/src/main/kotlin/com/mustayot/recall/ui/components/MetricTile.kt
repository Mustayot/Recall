package com.mustayot.recall.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 指标卡片：标签 + 数值，用于首页「待复习 / 待学新词义」并排两栏。
 *
 * 用法：`Row { MetricTile(Modifier.weight(1f), ...); Spacer(8dp); MetricTile(Modifier.weight(1f), ...) }`
 */
@Composable
fun MetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    RecallCard(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = RecallDimens.spacing32 * 2),
        onClick = onClick,
        contentPadding = PaddingValues(RecallDimens.spacing16),
    ) {
        Text(
            text = label,
            color = colors.onSurfaceSecondary,
            style = typography.caption,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4)) {
            Text(
                text = value,
                color = colors.onSurface,
                style = typography.meaningZh.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            if (supporting != null) {
                Text(
                    text = supporting,
                    color = colors.onSurfaceSecondary,
                    style = typography.caption,
                    maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
    }
}
