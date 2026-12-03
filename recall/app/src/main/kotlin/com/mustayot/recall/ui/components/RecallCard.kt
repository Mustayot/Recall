package com.mustayot.recall.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 通用卡片：surface 背景 + 20dp 圆角 + 1dp 边线，无重阴影、无渐变。
 *
 * 传了 [onClick] 才是可点击卡片（整卡一个触控目标）。
 */
@Composable
fun RecallCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(RecallDimens.spacing16),
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalRecallColors.current
    val shape = RoundedCornerShape(RecallDimens.cardRadius)

    Surface(
        modifier = if (onClick != null) {
            modifier
                .heightIn(min = RecallDimens.minTouchTarget)
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick)
        } else {
            modifier
        },
        shape = shape,
        color = colors.surface,
        contentColor = colors.onSurface,
        border = BorderStroke(RecallDimens.borderWidth, colors.outline),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.padding(contentPadding), content = content)
    }
}
