package com.mustayot.recall.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 区块标题：标题 + 可选副标题 + 可选右侧内容（例如「全部 →」）。
 */
@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
        ) {
            Text(
                text = title,
                color = colors.onSurface,
                style = typography.body.copy(fontWeight = FontWeight.SemiBold),
            )
            if (supporting != null) {
                Text(
                    text = supporting,
                    color = colors.onSurfaceSecondary,
                    style = typography.caption,
                )
            }
        }
        if (trailing != null) {
            trailing()
        }
    }
}
