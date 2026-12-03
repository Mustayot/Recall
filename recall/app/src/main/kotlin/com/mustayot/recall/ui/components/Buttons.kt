package com.mustayot.recall.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import com.mustayot.recall.ui.theme.LocalReduceMotion
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 主按钮：品牌色底 + onPrimary 文字，圆角 12dp，最小高度 48dp，禁用态明显。
 */
@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fillWidth: Boolean = false,
    horizontalPadding: Dp = RecallDimens.spacing20,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val interaction = remember { MutableInteractionSource() }
    Button(
        onClick = onClick,
        interactionSource = interaction,
        modifier = modifier.cardPressScale(interaction, !LocalReduceMotion.current)
            .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = 56.dp),
        enabled = enabled,
        shape = RoundedCornerShape(RecallDimens.buttonRadius),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.brandPrimary,
            contentColor = colors.onPrimary,
            disabledContainerColor = colors.brandContainer,
            disabledContentColor = colors.onSurfaceSecondary,
        ),
        elevation = ButtonDefaults.buttonElevation(
            defaultElevation = 0.dp,
            pressedElevation = 0.dp,
            focusedElevation = 0.dp,
            hoveredElevation = 0.dp,
            disabledElevation = 0.dp,
        ),
        contentPadding = PaddingValues(
            horizontal = horizontalPadding,
            vertical = RecallDimens.spacing12,
        ),
    ) {
        Text(
            text = text,
            style = typography.body.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 次按钮：透明底 + 1dp 边线 + 强调色文字，圆角 12dp，最小高度 48dp。
 */
@Composable
fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fillWidth: Boolean = false,
    horizontalPadding: Dp = RecallDimens.spacing20,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val interaction = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick = onClick,
        interactionSource = interaction,
        modifier = modifier.cardPressScale(interaction, !LocalReduceMotion.current)
            .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = RecallDimens.minTouchTarget),
        enabled = enabled,
        shape = RoundedCornerShape(RecallDimens.buttonRadius),
        border = BorderStroke(
            width = RecallDimens.borderWidth,
            color = if (enabled) colors.outline else colors.brandContainer,
        ),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = colors.surface,
            contentColor = colors.accent,
            disabledContainerColor = colors.surface,
            disabledContentColor = colors.onSurfaceSecondary,
        ),
        contentPadding = PaddingValues(
            horizontal = horizontalPadding,
            vertical = RecallDimens.spacing12,
        ),
    ) {
        Text(
            text = text,
            style = typography.body.copy(fontWeight = FontWeight.Medium),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
