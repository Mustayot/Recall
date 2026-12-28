package com.mustayot.recall.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 空状态：文字 + 可选主按钮（不画插画/图标位）。
 */
@Composable
fun EmptyState(
    title: String,
    modifier: Modifier = Modifier,
    description: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = RecallDimens.pageHorizontal, vertical = RecallDimens.spacing32),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
    ) {
        Text(
            text = title,
            color = colors.onSurface,
            style = typography.body.copy(fontWeight = FontWeight.SemiBold),
            textAlign = TextAlign.Center,
        )
        if (description != null) {
            Text(
                text = description,
                color = colors.onSurfaceSecondary,
                style = typography.caption,
                textAlign = TextAlign.Center,
            )
        }
        if (actionLabel != null && onAction != null) {
            PrimaryButton(
                text = actionLabel,
                onClick = onAction,
                modifier = Modifier.padding(top = RecallDimens.spacing8),
            )
        }
    }
}

/**
 * 错误状态：文字说明 + 「重试」主按钮。
 */
@Composable
fun ErrorState(
    modifier: Modifier = Modifier,
    title: String = "加载失败",
    description: String? = null,
    retryLabel: String = "重试",
    onRetry: (() -> Unit)? = null,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = RecallDimens.pageHorizontal, vertical = RecallDimens.spacing32),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
    ) {
        Text(
            text = title,
            color = colors.scores.again,
            style = typography.body.copy(fontWeight = FontWeight.SemiBold),
            textAlign = TextAlign.Center,
        )
        if (description != null) {
            Text(
                text = description,
                color = colors.onSurfaceSecondary,
                style = typography.caption,
                textAlign = TextAlign.Center,
            )
        }
        if (onRetry != null) {
            Row(
                modifier = Modifier.padding(top = RecallDimens.spacing8),
                horizontalArrangement = Arrangement.Center,
            ) {
                PrimaryButton(text = retryLabel, onClick = onRetry)
            }
        }
    }
}
