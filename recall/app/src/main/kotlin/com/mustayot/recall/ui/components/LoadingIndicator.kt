package com.mustayot.recall.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 加载中：细环形进度 + 一句文案。不做骨架屏、不做额外动画。
 */
@Composable
fun LoadingIndicator(
    modifier: Modifier = Modifier,
    text: String = "加载中…",
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val label = text

    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(RecallDimens.loadingIndicatorSize),
            color = colors.brandPrimary,
            trackColor = colors.brandContainer,
            strokeWidth = 2.dp,
        )
        Text(
            text = text,
            color = colors.onSurfaceSecondary,
            style = typography.caption,
        )
    }
}
