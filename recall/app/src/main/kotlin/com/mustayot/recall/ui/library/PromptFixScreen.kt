package com.mustayot.recall.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.mustayot.recall.AppContainer
import com.mustayot.recall.ui.common.HintLine
import com.mustayot.recall.ui.common.SectionLabel
import com.mustayot.recall.ui.components.EmptyState
import com.mustayot.recall.ui.components.ErrorState
import com.mustayot.recall.ui.components.LoadingIndicator
import com.mustayot.recall.ui.components.RecallCard
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.components.SecondaryButton
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.components.TopBarTextAction
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 待修正提示清单（R06）。
 *
 * 这里列的卡片就是「因为提示泄露答案 / 多义词缺消歧语境」被拦在正式队列之外的卡片；
 * 每条都能直接跳到词义编辑器改提示，改完保存后卡片会自动恢复进队列。
 */
@Composable
fun PromptFixScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onEditSense: (String) -> Unit,
) {
    val viewModel: PromptFixViewModel = viewModel(factory = PromptFixViewModel.factory(container))
    val state by viewModel.state.collectAsState()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    Column(modifier = Modifier.fillMaxSize()) {
        RecallTopBar(
            title = "待修正提示",
            onBack = onBack,
            actions = { TopBarTextAction(text = "刷新", onClick = viewModel::refresh) },
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = RecallDimens.pageHorizontal, vertical = RecallDimens.spacing12),
            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
        ) {
            item(key = "header") {
                SectionHeader(
                    title = "需要修的提示",
                    supporting = if (state.loading) "读取中…" else "共 ${state.items.size} 条",
                )
            }
            item(key = "hint") {
                HintLine(
                    text = "这些卡片暂时不进正式队列：提示里出现了答案本身，或者多义词没有给出消歧语境。" +
                        "改好提示并保存后，卡片会自动回到队列。",
                )
            }

            when {
                state.loading && state.items.isEmpty() -> item(key = "loading") {
                    LoadingIndicator(text = "正在读取待修正清单…")
                }

                state.error != null -> item(key = "error") {
                    ErrorState(title = "读取失败", description = state.error, onRetry = viewModel::refresh)
                }

                state.items.isEmpty() -> item(key = "empty") {
                    EmptyState(
                        title = "没有需要修正的提示",
                        description = "当前所有卡片的提示都通过了检查（不含中文答案、不泄露目标英文、多义词有消歧语境）。",
                    )
                }

                else -> items(state.items, key = { it.cardId }) { item ->
                    RecallCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = item.word.ifBlank { "（词形缺失）" },
                            color = colors.onSurface,
                            style = typography.body.copy(
                                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                            ),
                        )
                        Text(
                            text = "${item.direction.labelZh()} · ${item.meaningZh}",
                            color = colors.onSurfaceSecondary,
                            style = typography.caption,
                        )
                        SectionLabel(text = "当前提示")
                        Text(
                            text = item.prompt?.takeIf { it.isNotBlank() } ?: "（没有填写提示）",
                            color = colors.onSurface,
                            style = typography.caption,
                        )
                        SectionLabel(text = "问题")
                        // 关键状态必须有文字，不只靠颜色区分。
                        HintLine(text = "${item.verdict.labelZh()}：${item.reason ?: "未给出具体原因"}")
                        SecondaryButton(
                            text = "去修正提示",
                            onClick = { onEditSense(item.senseId) },
                            fillWidth = true,
                        )
                    }
                }
            }
        }
    }
}
