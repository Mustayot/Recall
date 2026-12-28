package com.mustayot.recall.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.mustayot.recall.ui.components.RecallHeroEmblem
import com.mustayot.recall.ui.components.EditorialEntrance
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mustayot.recall.AppContainer
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.ui.common.HintLine
import com.mustayot.recall.ui.common.SectionLabel
import com.mustayot.recall.ui.components.EmptyState
import com.mustayot.recall.ui.components.ErrorState
import com.mustayot.recall.ui.components.LoadingIndicator
import com.mustayot.recall.ui.components.PrimaryButton
import com.mustayot.recall.ui.components.SecondaryButton
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.components.TopBarTextAction
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 首页（V1.1 契约 §6.1）。
 *
 * `recall.` + 真实日期 + 英文编辑式标题；主区域是**一张**浅紫容器，里面并列
 * 「待复习 / 待学新词义」两项真实指标，下方是全宽开始/继续按钮；再下面是对等的
 * 自由练习 / 薄弱词汇两个入口；新词范围（多词库）保留在开始之前。
 *
 * 所有数字来自 `container.study.homeMetrics(deckIds)` 与 `resumeSession()`，
 * 没有任何演示数值；「本周活动」在没有可靠口径时不显示（契约允许省略）。
 */
@Composable
fun HomeScreen(
    container: AppContainer,
    onStartStudy: (StudyMode, Set<String>, Boolean) -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenImport: () -> Unit,
) {
    val viewModel: HomeViewModel = viewModel(factory = HomeViewModel.factory(container))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    var showDeckDialog by remember { mutableStateOf(false) }

    // 从学习页 / 词库页回到首页时刷新今日指标与会话状态，不显示过期数字。
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = RecallDimens.pageHorizontal, vertical = RecallDimens.spacing24),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = "recall.", color = colors.onSurface, style = typography.brandWord)
            Text(
                text = state.dayLabel.ifBlank { "今天" },
                color = colors.onSurfaceSecondary,
                style = typography.caption,
            )
        }

        Spacer(modifier = Modifier.height(RecallDimens.spacing24))

        EditorialEntrance(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                Text("THE ART OF REMEMBERING", color = colors.accent,
                    style = typography.caption.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(buildAnnotatedString {
                        append("One word\n")
                        withStyle(SpanStyle(color = colors.accent, fontStyle = FontStyle.Italic)) { append("at a time.") }
                    }, color = colors.onSurface, style = typography.pageTitleEn, modifier = Modifier.weight(1f))
                    if (androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.25f) RecallHeroEmblem(Modifier.size(112.dp))
                }
            }
        }

        Spacer(modifier = Modifier.height(RecallDimens.spacing12))

        when {
            state.loading -> LoadingIndicator(text = "正在读取今日任务…")

            state.error != null -> ErrorState(description = state.error, onRetry = viewModel::refresh)

            else -> {
                EditorialEntrance(modifier = Modifier.fillMaxWidth(), delayMillis = 65) {
                    DailySessionPanel(
                        state = state,
                        onContinue = { onStartStudy(StudyMode.FORMAL, state.selectedDeckIds, true) },
                        onStart = { onStartStudy(StudyMode.FORMAL, state.selectedDeckIds, false) },
                        onImport = if (state.decks.isEmpty()) onOpenImport else onOpenLibrary,
                    )
                }

                // 开始前的多词库选择（真实词库与本机记住的上次选择）。
                if (state.decks.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(RecallDimens.spacing12))
                    SectionHeader(
                        title = "新词范围",
                        supporting = state.selectionLabel,
                        trailing = { TopBarTextAction(text = "更改", onClick = { showDeckDialog = true }) },
                    )
                    HintLine(
                        text = if (state.selectedDeckIds.isEmpty()) {
                            "已学词按原计划复习。"
                        } else {
                            state.decks.filter { it.id in state.selectedDeckIds }
                                .joinToString("、") { it.name }
                                .ifBlank { "全部词库" }
                        },
                    )
                }

                Spacer(modifier = Modifier.height(RecallDimens.spacing24))

                Text(
                    text = "按自己的节奏",
                    color = colors.onSurface,
                    style = typography.body.copy(fontWeight = FontWeight.SemiBold),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                    PracticeTile(
                        modifier = Modifier.weight(1f),
                        title = "自由练习",
                        detail = "不改变正式进度",
                        actionLabel = "开始",
                        enabled = state.totalSenses > 0,
                        onClick = {
                            onStartStudy(StudyMode.FREE_PRACTICE, state.selectedDeckIds, false)
                        },
                    )
                    PracticeTile(
                        modifier = Modifier.weight(1f),
                        title = "薄弱词汇",
                        detail = if (state.weakCount > 0) {
                            "巩固困难词义（${state.weakCount} 张）"
                        } else {
                            "巩固困难词义"
                        },
                        actionLabel = "开始",
                        enabled = state.hasAnySense && state.weakCount > 0,
                        onClick = {
                            onStartStudy(StudyMode.WEAK_PRACTICE, state.selectedDeckIds, false)
                        },
                    )
                }
                HintLine(
                    text = "自由练习与薄弱词汇只写练习记录，不改变正式记忆进度，也不消耗每日新词义额度。",
                )

                if (!state.hasAnySense && state.decks.isEmpty()) {
                    Spacer(modifier = Modifier.height(RecallDimens.spacing12))
                    EmptyState(
                        title = "还没有词库",
                        description = "导入 JSON 或 .flashdeck 词库文件后就能开始学习。",
                        actionLabel = "去导入",
                        onAction = onOpenImport,
                    )
                }

                if (state.nextAvailableLabel != null && state.dueTotal == 0 &&
                    state.newSensesAvailable == 0
                ) {
                    Spacer(modifier = Modifier.height(RecallDimens.spacing12))
                    HintLine(text = "当前没有到期卡片，下一张可用时间：${state.nextAvailableLabel}")
                }

                Spacer(modifier = Modifier.height(RecallDimens.spacing12))
                TopBarTextAction(text = "管理词库", onClick = onOpenLibrary)
            }
        }
    }

    if (showDeckDialog) {
        DeckSelectionDialog(
            decks = state.decks,
            selected = state.selectedDeckIds,
            onToggle = viewModel::toggleDeck,
            onSelectAll = viewModel::selectAllDecks,
            onDismiss = { showDeckDialog = false },
        )
    }
}

/**
 * 今日学习主区域：一张纯色浅紫容器，两项真实指标 + 全宽主按钮。
 *
 * 按钮文案按真实状态切换：有未完成会话 → 继续学习；有词义 → 开始今日学习；空库 → 导入。
 */
@Composable
private fun DailySessionPanel(
    state: HomeUiState,
    onContinue: () -> Unit,
    onStart: () -> Unit,
    onImport: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(RecallDimens.containerRadius),
        color = colors.brandContainer,
        border = BorderStroke(1.dp, colors.accent.copy(alpha = .13f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.linearGradient(listOf(colors.brandContainer, colors.surface.copy(alpha = .55f))))
                .padding(horizontal = RecallDimens.spacing16, vertical = RecallDimens.spacing24),
            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing16),
        ) {
            Text(
                text = "DAILY SESSION",
                color = colors.onSurfaceSecondary,
                style = typography.caption.copy(fontWeight = FontWeight.Medium, letterSpacing = 1.2.sp),
            )
            Text(
                text = "今日学习",
                color = colors.onSurface,
                style = typography.body.copy(fontWeight = FontWeight.SemiBold),
            )
            Row(
                modifier = Modifier.height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
            ) {
                MetricBlock(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    value = state.dueTotal.toString(),
                    label = "待复习",
                    supporting = "到期 ${state.dueReviews} · 学习中 ${state.dueLearning}",
                )
                MetricBlock(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    value = state.newSensesAvailable.toString(),
                    label = "待学新词义",
                    supporting = "今日剩余额度 ${state.newQuotaRemaining}",
                )
            }

            val label = when {
                state.hasResume -> "继续学习 →"
                state.hasAnySense -> "开始今日学习 →"
                state.decks.isEmpty() -> "导入第一份词库 →"
                else -> "当前范围没有词义，管理词库 →"
            }
            PrimaryButton(
                text = label,
                onClick = {
                    when {
                        state.hasResume -> onContinue()
                        state.hasAnySense -> onStart()
                        else -> onImport()
                    }
                },
                fillWidth = true,
            )
            if (state.nextAvailableLabel != null && state.dueTotal == 0 &&
                state.newSensesAvailable == 0
            ) {
                Text(
                    text = "下一张可用时间：${state.nextAvailableLabel}",
                    color = colors.onSurfaceSecondary,
                    style = typography.caption,
                )
            }
        }
    }
}

/** 真实指标：大号数字 + 中文标签 + 口径说明（不用来替代图表）。 */
@Composable
private fun MetricBlock(
    value: String,
    label: String,
    supporting: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(colors.surface.copy(alpha = .72f))
            .padding(horizontal = RecallDimens.spacing12, vertical = RecallDimens.spacing16)
            .semantics(mergeDescendants = true) { contentDescription = "$label $value" },
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
    ) {
        Text(
            text = value,
            color = colors.onSurface,
            style = typography.statValue.copy(color = colors.accent, fontSize = 34.sp),
            maxLines = 2,
            textAlign = TextAlign.Start,
        )
        Text(
            text = label,
            modifier = Modifier.padding(top = RecallDimens.spacing4),
            color = colors.onSurface,
            style = typography.body,
        )
        Text(text = supporting, color = colors.onSurfaceSecondary, style = typography.caption)
    }
}

/** 自由练习 / 薄弱词汇入口：对等两块，各自说明是否影响正式进度。 */
@Composable
private fun PracticeTile(
    title: String,
    detail: String,
    actionLabel: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(RecallDimens.containerRadius),
        color = colors.surface,
        border = BorderStroke(RecallDimens.borderWidth, colors.outline),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(RecallDimens.spacing16),
            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
        ) {
            Text(
                text = title,
                color = colors.onSurface,
                style = typography.body.copy(fontWeight = FontWeight.SemiBold),
            )
            Text(text = detail, color = colors.onSurfaceSecondary, style = typography.caption)
            SecondaryButton(
                text = actionLabel,
                onClick = onClick,
                enabled = enabled,
                fillWidth = true,
            )
        }
    }
}

/** 新词范围选择：勾选若干词库，或回到「全部词库」。 */
@Composable
private fun DeckSelectionDialog(
    decks: List<DeckOption>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onSelectAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        titleContentColor = colors.onSurface,
        textContentColor = colors.onSurfaceSecondary,
        title = { Text(text = "选择新词范围", style = typography.body.copy(fontWeight = FontWeight.SemiBold)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                SectionLabel(text = "新词从所选词库加入，已学词照常复习。")
                DeckRow(
                    title = "全部词库",
                    subtitle = "包含所有词库与未分类词义",
                    checked = selected.isEmpty(),
                    onToggle = {
                        onSelectAll()
                        onDismiss()
                    },
                )
                decks.forEach { deck ->
                    DeckRow(
                        title = deck.name,
                        subtitle = "${deck.senseCount} 个词义",
                        checked = deck.id in selected,
                        onToggle = { onToggle(deck.id) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = "完成", color = colors.accent, style = typography.body)
            }
        },
    )
}

@Composable
private fun DeckRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = RecallDimens.minTouchTarget)
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(vertical = RecallDimens.spacing8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
    ) {
        Text(
            text = if (checked) "✓" else "○",
            color = if (checked) colors.accent else colors.onSurfaceSecondary,
            style = typography.body,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, color = colors.onSurface, style = typography.body)
            Text(text = subtitle, color = colors.onSurfaceSecondary, style = typography.caption)
        }
    }
}
