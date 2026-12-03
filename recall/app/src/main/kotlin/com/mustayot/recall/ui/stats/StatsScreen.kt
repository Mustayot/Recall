package com.mustayot.recall.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mustayot.recall.AppContainer
import com.mustayot.recall.ui.common.GroupDivider
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.common.GroupRow
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.StatCell
import com.mustayot.recall.ui.components.EmptyState
import com.mustayot.recall.ui.components.ErrorState
import com.mustayot.recall.ui.components.LoadingIndicator
import com.mustayot.recall.ui.components.ProgressLine
import com.mustayot.recall.ui.components.rememberEditorialArrival
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.components.TopBarTextAction
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 统计页（对照原型 `stats`）：`INSIGHTS` + 「你的积累」。
 *
 * 只展示契约允许的指标，全部来自 `StatsRepository.today()` 的既有口径：
 * 今日新词义、不同复习卡片、正式有效评分、活动学习时长、自评正确率、薄弱词义、
 * 未来七日到期、词库与方向引入进度。**没有任何演示数字**：没有数据时显示「暂无数据」。
 */
@Composable
fun StatsScreen(container: AppContainer) {
    val viewModel: StatsViewModel = viewModel(factory = StatsViewModel.factory(container))
    val state by viewModel.state.collectAsStateWithLifecycle()

    // 每次回到统计页都重新计算，避免看到上一次会话的旧数字。
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        viewModel.refresh()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        RecallTopBar(
            title = "统计",
            actions = { TopBarTextAction(text = "刷新", onClick = viewModel::refresh) },
        )
        StatsContent(state = state, onRefresh = viewModel::refresh)
    }
}

/** 无状态内容（供 JVM Compose 断言测试直接驱动真实 UI 状态）。 */
@Composable
fun StatsContent(state: StatsUiState, onRefresh: () -> Unit) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val hasAnyData = state.totalSenses > 0 ||
        state.ratingTotal > 0 ||
        state.reviewedCards > 0 ||
        state.newSenses > 0 ||
        state.deckProgress.isNotEmpty()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = RecallDimens.pageHorizontal,
            end = RecallDimens.pageHorizontal,
            top = RecallDimens.spacing8,
            bottom = RecallDimens.spacing24,
        ),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
    ) {
        item(key = "head") {
            PageHead(
                eyebrow = "INSIGHTS",
                title = "你的积累",
                subtitle = "学习行为统计，不等同于英语能力。",
            )
        }

        when {
            state.loading -> item(key = "loading") { LoadingIndicator(text = "正在统计…") }

            state.error != null -> item(key = "error") {
                ErrorState(description = state.error, onRetry = onRefresh)
            }

            !hasAnyData -> item(key = "empty") {
                EmptyState(
                    title = "暂无数据",
                    description = "导入词库并完成一次正式学习后，这里会出现真实的统计结果。",
                )
            }

            else -> {
                item(key = "todayHeader") { SectionHeader(title = "今天") }
                item(key = "today") {
                    GroupPanel {
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(colors.brandContainer, colors.surface)))
                                .padding(RecallDimens.spacing24),
                            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing20),
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing16)) {
                                StatCell(
                                    label = "今日新词义",
                                    value = state.newSenses.toString(),
                                    modifier = Modifier.weight(1f),
                                )
                                StatCell(
                                    label = "已复习卡片",
                                    value = state.reviewedCards.toString(),
                                    modifier = Modifier.weight(1f),
                                    supporting = "不同卡片数",
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing16)) {
                                StatCell(
                                    label = "正式有效评分",
                                    value = state.ratingTotal.toString(),
                                    modifier = Modifier.weight(1f),
                                    supporting = "不含撤销与自由练习",
                                )
                                StatCell(
                                    label = "活动学习时长",
                                    value = state.activeDurationText,
                                    modifier = Modifier.weight(1f),
                                    supporting = "后台时间不计",
                                )
                            }
                        }
                    }
                }

                item(key = "moreHeader") { SectionHeader(title = "更多指标") }
                item(key = "more") {
                    GroupPanel {
                        GroupRow(
                            title = "自评正确率",
                            subtitle = "记得 / 轻松 / 困难 ÷ 有效评分",
                            value = state.accuracyText,
                        )
                        GroupDivider()
                        GroupRow(
                            title = "薄弱词义",
                            subtitle = "累计 8 次遗忘的词义",
                            value = state.weakCount.toString(),
                        )
                        GroupDivider()
                        GroupRow(
                            title = "已引入词义",
                            subtitle = "已建立卡片 / 全部词义",
                            value = "${state.introducedSenses} / ${state.totalSenses}",
                        )
                    }
                }

                item(key = "forecastHeader") {
                    SectionHeader(
                        title = "未来七日到期",
                        supporting = "按学习日统计的真实预测，不含尚未发生的学习行为",
                    )
                }
                item(key = "forecast") {
                    if (state.futureDays.isEmpty()) {
                        EmptyState(title = "暂无数据", description = "还没有可展示的到期预测。")
                    } else if (state.futureDays.all { it.count == 0 }) {
                        EmptyState(
                            title = "暂无数据",
                            description = "未来七天没有到期卡片，所以没有柱状图可画。",
                        )
                    } else {
                        GroupPanel {
                            Column(
                                modifier = Modifier.padding(RecallDimens.spacing16),
                                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                            ) {
                                ForecastBarChart(days = state.futureDays)
                                Text(
                                    text = state.futureDays.joinToString(" · ") { "${it.label} ${it.count} 张" },
                                    color = colors.onSurfaceSecondary,
                                    style = typography.caption,
                                )
                            }
                        }
                    }
                }

                item(key = "deckHeader") {
                    SectionHeader(
                        title = "词库进度",
                        supporting = "已引入词义 / 总词义：${state.introducedSenses} / ${state.totalSenses}",
                    )
                }
                if (state.deckProgress.isEmpty()) {
                    item(key = "deckEmpty") {
                        NoticePanel(text = "还没有词库。导入词库后这里会显示每个词库的引入情况。")
                    }
                } else {
                    items(state.deckProgress, key = { it.deckId }) { deck ->
                        GroupPanel {
                            Column(
                                modifier = Modifier.padding(RecallDimens.spacing16),
                                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                            ) {
                                Text(
                                    text = deck.name,
                                    color = colors.onSurface,
                                    style = typography.body.copy(fontWeight = FontWeight.SemiBold),
                                )
                                Text(
                                    text = "已引入词义 ${deck.introducedSenses} / ${deck.totalSenses} · " +
                                        "已引入卡片 ${deck.introducedCards} / ${deck.totalCards}",
                                    color = colors.onSurfaceSecondary,
                                    style = typography.caption,
                                )
                                ProgressLine(
                                    progress = if (deck.totalSenses > 0) {
                                        deck.introducedSenses.toFloat() / deck.totalSenses.toFloat()
                                    } else {
                                        0f
                                    },
                                    contentDescription = "「${deck.name}」已引入词义 " +
                                        "${deck.introducedSenses} / ${deck.totalSenses}",
                                )
                                deck.directions.forEach { direction ->
                                    Text(
                                        text = "${direction.label}：已引入 ${direction.introduced} / ${direction.total} 张",
                                        color = colors.onSurfaceSecondary,
                                        style = typography.caption,
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "footNote") {
                    NoticePanel(
                        text = "正确率只统计正式有效评分（撤销记录与自由练习不计），" +
                            "没有任何评分时显示「暂无数据」而不是 0%。",
                    )
                }
            }
        }
    }
}

/**
 * 七日到期柱状图：只用真实数值，初次进入从 0 生长到实际值（一次性、非阻塞）。
 *
 * 返回统计页时直接显示实际高度；开启「减少动画」时也是如此。
 * 柱子上方是真实张数、下方是日标签，另外整体提供一段可读文本等价信息。
 */
@Composable
fun ForecastBarChart(
    days: List<FutureDay>,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val max = (days.maxOfOrNull { it.count } ?: 0).coerceAtLeast(1)
    val grow = rememberEditorialArrival()

    val summary = "未来七日到期：" + days.joinToString("，") { "${it.label} ${it.count} 张" }
    val maxBarHeight = RecallDimens.spacing32 * 3
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(RecallDimens.spacing32 * 5)
            .semantics { contentDescription = summary },
        horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
        verticalAlignment = Alignment.Bottom,
    ) {
        days.forEach { day ->
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clearAndSetSemantics {},
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom,
            ) {
                Text(
                    text = day.count.toString(),
                    color = colors.onSurfaceSecondary,
                    style = typography.caption,
                    maxLines = 1,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.6f)
                        .height(
                            (maxBarHeight * (day.count.toFloat() / max.toFloat()))
                                .coerceAtLeast(RecallDimens.progressBarHeight),
                        )
                        .then(if (grow == null) Modifier else Modifier.graphicsLayer {
                            scaleY = grow.value
                            // 从底部生长，而不是从中间撑开
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f)
                        })
                        .clip(RoundedCornerShape(topStart = RecallDimens.spacing4, topEnd = RecallDimens.spacing4))
                        .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(colors.brandPrimary, colors.accent.copy(alpha = .58f)))),
                )
                Text(
                    text = day.shortLabel,
                    modifier = Modifier.padding(top = RecallDimens.spacing4),
                    color = colors.onSurfaceSecondary,
                    style = typography.caption,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
        }
    }
}
