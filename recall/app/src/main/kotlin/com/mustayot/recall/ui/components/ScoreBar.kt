package com.mustayot.recall.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import com.mustayot.recall.ui.theme.LocalReduceMotion
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens
import com.mustayot.recall.ui.theme.ScoreColors

/**
 * 复习评分四档。顺序固定：Again / Hard / Good / Easy。
 */
enum class RecallScore(
    val labelZh: String,
    val labelEn: String,
) {
    AGAIN("忘记", "Again"),
    HARD("困难", "Hard"),
    GOOD("记得", "Good"),
    EASY("轻松", "Easy"),
}

/**
 * 四档评分条。
 *
 * - 顺序固定 Again → Hard → Good → Easy。
 * - 每个按钮都是「表面底色 + 1dp 有色描边 + 有色文字」，不填充大面积色块。
 * - 宽度不足（[RecallDimens.scoreBarStackBreakpoint]）或字体放大（[RecallDimens.scoreBarStackFontScale]）
 *   时自动切成 2×2 布局，保证中文标签不被压扁。
 * - 每个按钮带完整无障碍语义，TalkBack 读作「忘记，对应 Again」。
 */
@Composable
fun ScoreBar(
    onScore: (RecallScore) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val stacked = maxWidth < RecallDimens.scoreBarStackBreakpoint ||
            fontScale > RecallDimens.scoreBarStackFontScale

        if (stacked) {
            // 2×2：Again/Hard 一行，Good/Easy 一行
            Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                    ScoreButton(RecallScore.AGAIN, enabled, onScore, Modifier.weight(1f))
                    ScoreButton(RecallScore.HARD, enabled, onScore, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                    ScoreButton(RecallScore.GOOD, enabled, onScore, Modifier.weight(1f))
                    ScoreButton(RecallScore.EASY, enabled, onScore, Modifier.weight(1f))
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                ScoreButton(RecallScore.AGAIN, enabled, onScore, Modifier.weight(1f))
                ScoreButton(RecallScore.HARD, enabled, onScore, Modifier.weight(1f))
                ScoreButton(RecallScore.GOOD, enabled, onScore, Modifier.weight(1f))
                ScoreButton(RecallScore.EASY, enabled, onScore, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun RowScope.ScoreButton(
    score: RecallScore,
    enabled: Boolean,
    onScore: (RecallScore) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val tint: Color = colors.scores.tintOf(score)
    // TalkBack 语义：「忘记，对应 Again」
    val talkBackLabel = "${score.labelZh}，对应 ${score.labelEn}"

    val interaction = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick = { onScore(score) },
        interactionSource = interaction,
        modifier = modifier.cardPressScale(interaction, !LocalReduceMotion.current)
            .heightIn(min = RecallDimens.minTouchTarget)
            .semantics(mergeDescendants = true) { contentDescription = talkBackLabel },
        enabled = enabled,
        shape = RoundedCornerShape(RecallDimens.buttonRadius),
        border = BorderStroke(
            width = RecallDimens.borderWidth,
            color = if (enabled) tint.copy(alpha = .35f) else colors.outline,
        ),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (enabled) tint.copy(alpha = .075f).compositeOver(colors.surface) else colors.surface,
            contentColor = tint,
            disabledContainerColor = colors.surface,
            disabledContentColor = colors.onSurfaceSecondary,
        ),
        contentPadding = PaddingValues(
            horizontal = RecallDimens.spacing8,
            vertical = RecallDimens.spacing12,
        ),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = score.labelZh,
                color = if (enabled) tint else colors.onSurfaceSecondary,
                style = typography.body.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
            Text(
                text = score.labelEn,
                color = if (enabled) tint.copy(alpha = 0.85f) else colors.onSurfaceSecondary,
                style = typography.caption,
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private fun ScoreColors.tintOf(score: RecallScore): Color = when (score) {
    RecallScore.AGAIN -> again
    RecallScore.HARD -> hard
    RecallScore.GOOD -> good
    RecallScore.EASY -> easy
}
