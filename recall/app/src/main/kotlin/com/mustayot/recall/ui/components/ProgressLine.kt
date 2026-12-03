package com.mustayot.recall.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalReduceMotion
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 进度条：brandPrimary 进度 + brandContainer 轨道，高度 6dp、两端圆头。
 *
 * 进度变化走 150ms 级淡入淡出；开启「减少动画」时时长归零。
 */
@Composable
fun ProgressLine(
    progress: Float,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    val colors = LocalRecallColors.current
    val reduceMotion = LocalReduceMotion.current
    val target = progress.coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(
            durationMillis = if (reduceMotion) 0 else RecallDimens.fadeMillis,
        ),
        label = "ProgressLine",
    )
    // 注意：语义属性名与入参同名会被遮蔽，这里换个局部名再赋值
    val accessibilityLabel = contentDescription

    LinearProgressIndicator(
        progress = { animatedProgress },
        modifier = modifier
            .fillMaxWidth()
            .height(RecallDimens.progressBarHeight)
            .clip(CircleShape)
            .semantics { if (accessibilityLabel != null) this.contentDescription = accessibilityLabel },
        color = colors.brandPrimary,
        trackColor = colors.brandContainer,
        strokeCap = StrokeCap.Round,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}
