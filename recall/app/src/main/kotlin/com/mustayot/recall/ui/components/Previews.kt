package com.mustayot.recall.ui.components

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens
import com.mustayot.recall.ui.theme.RecallTheme
import com.mustayot.recall.ui.theme.ThemeMode

/*
 * 预览页。全部只用假数据，不碰业务层。
 * 浅色 / 深色两份：深色用 uiMode = UI_MODE_NIGHT_YES，RecallTheme(SYSTEM) 会跟着切。
 */

@Composable
private fun PreviewScaffold(content: @Composable ColumnScope.() -> Unit) {
    RecallTheme(themeMode = ThemeMode.SYSTEM) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = LocalRecallColors.current.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = RecallDimens.pageHorizontal, vertical = RecallDimens.spacing24),
                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing16),
                content = content,
            )
        }
    }
}

// ---------------- RecallTopBar ----------------

@Preview(name = "TopBar Light", showBackground = true, widthDp = 384)
@Preview(
    name = "TopBar Dark",
    showBackground = true,
    widthDp = 384,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun RecallTopBarPreview() {
    PreviewScaffold {
        RecallTopBar(
            title = "Recall",
            onBack = {},
            actions = { TopBarTextAction(text = "设置", onClick = {}) },
        )
    }
}

// ---------------- Buttons ----------------

@Preview(name = "Buttons Light", showBackground = true, widthDp = 384)
@Preview(
    name = "Buttons Dark",
    showBackground = true,
    widthDp = 384,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ButtonsPreview() {
    PreviewScaffold {
        PrimaryButton(text = "开始复习", onClick = {}, fillWidth = true)
        SecondaryButton(text = "稍后再说", onClick = {}, fillWidth = true)
        PrimaryButton(text = "已禁用", onClick = {}, enabled = false, fillWidth = true)
        SecondaryButton(text = "已禁用", onClick = {}, enabled = false, fillWidth = true)
    }
}

// ---------------- RecallCard ----------------

@Preview(name = "Card Light", showBackground = true, widthDp = 384)
@Preview(
    name = "Card Dark",
    showBackground = true,
    widthDp = 384,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun RecallCardPreview() {
    PreviewScaffold {
        val typography = LocalRecallTypographyTokens.current
        val colors = LocalRecallColors.current
        RecallCard {
            // 42sp 放不下时自动降到 36sp，仍放不下才换行
            WordText(word = "serendipity", modifier = Modifier.fillMaxWidth())
            Text(
                text = "/ˌserənˈdɪpəti/",
                color = colors.onSurfaceSecondary,
                style = typography.ipa,
            )
            Text(text = "意外发现珍奇事物的能力", color = colors.onSurface, style = typography.meaningZh)
        }
    }
}

// ---------------- MetricTile ----------------

@Preview(name = "MetricTiles Light", showBackground = true, widthDp = 384)
@Preview(
    name = "MetricTiles Dark",
    showBackground = true,
    widthDp = 384,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun MetricTilePreview() {
    PreviewScaffold {
        Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
            MetricTile(
                label = "待复习",
                value = "128",
                modifier = Modifier.weight(1f),
                supporting = "含 12 个逾期",
            )
            MetricTile(
                label = "待学新词义",
                value = "46",
                modifier = Modifier.weight(1f),
                supporting = "今日建议 20",
            )
        }
    }
}

// ---------------- ScoreBar ----------------

@Preview(name = "ScoreBar Light", showBackground = true, widthDp = 384)
@Preview(
    name = "ScoreBar Dark",
    showBackground = true,
    widthDp = 384,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ScoreBarPreview() {
    PreviewScaffold {
        ScoreBar(onScore = {})
        Spacer(modifier = Modifier.width(RecallDimens.spacing8))
        ScoreBar(onScore = {}, enabled = false)
    }
}

@Preview(name = "ScoreBar Narrow Light", showBackground = true, widthDp = 260)
@Preview(
    name = "ScoreBar Narrow Dark",
    showBackground = true,
    widthDp = 260,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ScoreBarNarrowPreview() {
    PreviewScaffold {
        ScoreBar(onScore = {})
    }
}

// ---------------- EmptyState / ErrorState ----------------

@Preview(name = "EmptyState Light", showBackground = true, widthDp = 384)
@Preview(
    name = "EmptyState Dark",
    showBackground = true,
    widthDp = 384,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun EmptyStatePreview() {
    PreviewScaffold {
        EmptyState(
            title = "今天没有待复习的词义",
            description = "新词义会在你第一次复习后进入计划。",
            actionLabel = "去学新词",
            onAction = {},
        )
    }
}

@Preview(name = "ErrorState Light", showBackground = true, widthDp = 384)
@Preview(
    name = "ErrorState Dark",
    showBackground = true,
    widthDp = 384,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun ErrorStatePreview() {
    PreviewScaffold {
        ErrorState(
            description = "词库读取失败，请稍后再试。",
            onRetry = {},
        )
    }
}

// ---------------- ProgressLine / SectionHeader / LoadingIndicator ----------------

@Preview(name = "Misc Light", showBackground = true, widthDp = 384)
@Preview(
    name = "Misc Dark",
    showBackground = true,
    widthDp = 384,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
)
@Composable
private fun MiscPreview() {
    PreviewScaffold {
        SectionHeader(
            title = "今日进度",
            supporting = "已完成 68 / 120",
            trailing = { TopBarTextAction(text = "详情", onClick = {}) },
        )
        ProgressLine(progress = 0.56f, contentDescription = "今日进度 56%")
        LoadingIndicator()
    }
}
