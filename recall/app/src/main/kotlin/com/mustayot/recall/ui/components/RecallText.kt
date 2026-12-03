package com.mustayot.recall.ui.components

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens

/**
 * 词条主文本（英文单词）。
 *
 * 契约：默认 42sp；整词在当前宽度下放不下时先降到 36sp（wordCompact），
 * 仍然放不下才换行。宽度测量用 [rememberTextMeasurer]，因此系统字体放大也会被正确感知。
 */
@Composable
fun WordText(
    word: String,
    modifier: Modifier = Modifier,
    color: Color = LocalRecallColors.current.onSurface,
    textAlign: TextAlign = TextAlign.Center,
) {
    val typography = LocalRecallTypographyTokens.current
    val measurer = rememberTextMeasurer()

    BoxWithConstraints(modifier = modifier, contentAlignment = Alignment.Center) {
        val availableWidth: Dp = maxWidth
        val widthPx = remember(availableWidth) {
            if (availableWidth == Dp.Infinity) Constraints.Infinity else constraints.maxWidth
        }
        val style = remember(word, widthPx) {
            wordStyle(
                measurer = measurer,
                word = word,
                widthPx = widthPx,
                wordStyle = typography.word,
                compactStyle = typography.wordCompact,
            )
        }
        Text(
            text = word,
            color = color,
            style = style,
            textAlign = textAlign,
            maxLines = 2,
        )
    }
}

private fun wordStyle(
    measurer: androidx.compose.ui.text.TextMeasurer,
    word: String,
    widthPx: Int,
    wordStyle: androidx.compose.ui.text.TextStyle,
    compactStyle: androidx.compose.ui.text.TextStyle,
): androidx.compose.ui.text.TextStyle {
    if (widthPx == Constraints.Infinity || widthPx <= 0) return wordStyle
    val singleLine = measurer.measure(
        text = AnnotatedString(word),
        style = wordStyle,
        softWrap = false,
        maxLines = 1,
    )
    return if (singleLine.size.width <= widthPx) wordStyle else compactStyle
}
