package com.mustayot.recall.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mustayot.recall.AppContainer
import com.mustayot.recall.AudioFeatureGate
import com.mustayot.recall.ui.common.ConfirmDialog
import com.mustayot.recall.ui.common.GroupDivider
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.common.GroupRow
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.RecallTextField
import com.mustayot.recall.ui.common.RowTextAction
import com.mustayot.recall.ui.common.SettingSwitchRow
import com.mustayot.recall.ui.common.abbreviatePos
import com.mustayot.recall.ui.common.labelZh
import com.mustayot.recall.ui.components.EmptyState
import com.mustayot.recall.ui.components.ErrorState
import com.mustayot.recall.ui.components.LoadingIndicator
import com.mustayot.recall.ui.components.PrimaryButton
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.components.SecondaryButton
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.components.TopBarTextAction
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 词库详情（对照原型 `deck`）：
 * `COLLECTION` + 词库名 + 「N 个词义 · M 待复习」→ 新增词义 → 词义列表 → 重命名 / 删除词库。
 *
 * 删除词库只解除关联（词义与学习记录保留），走二次确认；成功后回到上级页面。
 */
@Composable
fun DeckDetailScreen(
    container: AppContainer,
    deckId: String,
    onBack: () -> Unit,
    onEditSense: (String) -> Unit,
    onAddSense: () -> Unit,
) {
    val viewModel: DeckDetailViewModel = viewModel(
        key = "deck-$deckId",
        factory = DeckDetailViewModel.factory(container, deckId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()

    // 编辑词义返回后刷新，保证暂停/听音/关联状态是真实的。
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        viewModel.refresh()
    }

    LaunchedEffect(state.deleted) {
        if (state.deleted) onBack()
    }

    DeckDetailContent(
        state = state,
        onBack = onBack,
        onEditSense = onEditSense,
        onAddSense = onAddSense,
        onLoadMore = viewModel::loadMore,
        onRetry = viewModel::refresh,
        onStartRename = viewModel::startRename,
        onRenameInputChange = viewModel::onRenameInputChange,
        onConfirmRename = viewModel::confirmRename,
        onDismissRename = viewModel::dismissRename,
        onRequestDeleteDeck = viewModel::requestDeleteDeck,
        onDismissDeleteDeck = viewModel::dismissDeleteDeck,
        onConfirmDeleteDeck = viewModel::confirmDeleteDeck,
        onRemoveFromDeck = viewModel::removeFromDeck,
        onToggleGlobalAudio = viewModel::toggleGlobalAudioCards,
        onConsumeMessage = viewModel::consumeMessage,
    )
}

/** 无状态内容（供 JVM Compose 断言测试直接驱动）。 */
@Composable
fun DeckDetailContent(
    state: DeckDetailUiState,
    onBack: () -> Unit,
    onEditSense: (String) -> Unit,
    onAddSense: () -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onStartRename: () -> Unit,
    onRenameInputChange: (String) -> Unit,
    onConfirmRename: () -> Unit,
    onDismissRename: () -> Unit,
    onRequestDeleteDeck: () -> Unit,
    onDismissDeleteDeck: () -> Unit,
    onConfirmDeleteDeck: () -> Unit,
    onRemoveFromDeck: (DeckSenseRow) -> Unit,
    onToggleGlobalAudio: () -> Unit,
    onConsumeMessage: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    Column(modifier = Modifier.fillMaxSize()) {
        RecallTopBar(
            title = state.deckName.ifBlank { "词库" },
            onBack = onBack,
            actions = {
                TopBarTextAction(
                    text = "重命名",
                    onClick = onStartRename,
                    enabled = state.deckExists && !state.loading,
                )
            },
        )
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
                    eyebrow = "COLLECTION",
                    title = state.deckName.ifBlank { "词库" },
                    subtitle = "${state.senseCount} 个词义 · ${state.dueCount} 张待复习",
                )
            }

            item(key = "add") {
                PrimaryButton(text = "新增词义", onClick = onAddSense, enabled = state.deckExists && !state.loading, fillWidth = true)
            }

            state.message?.let { message ->
                item(key = "message") {
                    GroupPanel {
                        GroupRow(title = message, onClick = onConsumeMessage)
                    }
                }
            }

            if (AudioFeatureGate.pronunciationEnabled) {
                item(key = "audioSwitch") {
                    GroupPanel {
                        SettingSwitchRow(
                            title = "全局听音卡",
                            checked = state.audioCardsGloballyEnabled,
                            onCheckedChange = { onToggleGlobalAudio() },
                            supporting = if (state.audioCardsGloballyEnabled) {
                                "已开启：没有录音的词义可以用离线美式语音进入听音队列。"
                            } else {
                                "已关闭：只有带可用发音的词义才会进入听音队列。"
                            },
                        )
                    }
                }
            }

            item(key = "senseHeader") {
                SectionHeader(
                    title = "词义列表",
                    supporting = if (state.senses.isEmpty()) {
                        "还没有词义"
                    } else {
                        "已加载 ${state.senses.size} 个" + if (state.hasMore) "，还有更多" else ""
                    },
                )
            }

            when {
                state.loading -> item(key = "loading") { LoadingIndicator(text = "正在读取词义…") }

                state.error != null -> item(key = "error") {
                    ErrorState(description = state.error, onRetry = onRetry)
                }

                state.senses.isEmpty() -> item(key = "empty") {
                    EmptyState(
                        title = "这个词库还没有词义",
                        description = "用「新增词义」手动添加，或在词库页导入词库文件。",
                    )
                }

                else -> items(state.senses, key = { it.senseId }) { row ->
                    GroupPanel {
                        GroupRow(
                            title = row.word.ifBlank { "（词形缺失）" },
                            subtitle = buildString {
                                append(abbreviatePos(row.pos.code))
                                append(" ")
                                append(row.meaningZh)
                                append(" · ")
                                append("${row.cardCount} 张卡片")
                                if (row.paused) append(" · 已暂停")
                                if (AudioFeatureGate.pronunciationEnabled && !row.audioEnabled) append(" · 听音停用")
                            },
                            onClick = { onEditSense(row.senseId) },
                            trailing = {
                                var menuOpen by remember(row.senseId) { mutableStateOf(false) }
                                Box {
                                    TextButton(
                                        onClick = { menuOpen = true },
                                        contentPadding = PaddingValues(horizontal = 8.dp),
                                    ) {
                                        Text(
                                            text = "⋯",
                                            fontSize = 20.sp,
                                            color = LocalRecallColors.current.onSurfaceSecondary,
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = menuOpen,
                                        onDismissRequest = { menuOpen = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("查看详情") },
                                            onClick = {
                                                menuOpen = false
                                                onEditSense(row.senseId)
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("移出本词库") },
                                            onClick = {
                                                menuOpen = false
                                                onRemoveFromDeck(row)
                                            },
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
            }

            if (!state.loading && state.error == null && state.senses.isNotEmpty()) {
                item(key = "more") {
                    SecondaryButton(
                        text = if (state.hasMore) "加载更多" else "已到末尾",
                        onClick = onLoadMore,
                        enabled = state.hasMore && !state.loadingMore,
                        fillWidth = true,
                    )
                }
                if (state.loadingMore) {
                    item(key = "loadingMore") { LoadingIndicator(text = "正在加载更多词义…") }
                }
            }

            item(key = "dangerZone") {
                Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                    SectionHeader(title = "词库设置")
                    GroupPanel {
                        GroupRow(
                            title = "重命名词库",
                            subtitle = "只改名称，词义与学习进度不受影响",
                            onClick = onStartRename,
                            enabled = state.deckExists,
                        )
                        GroupDivider()
                        GroupRow(
                            title = "删除词库",
                            subtitle = "解除它与词义的关联；词义与学习记录都会保留",
                            onClick = onRequestDeleteDeck,
                            enabled = state.deckExists,
                        )
                    }
                    NoticePanel(
                        text = "逐条词义的学习控制（暂停、听音、关联、回收站）在词义详情页里做，" +
                            "点上面任意一条词义即可进入。",
                    )
                }
            }
        }
    }

    if (state.pendingDeleteDeck) {
        ConfirmDialog(
            title = "删除词库「${state.deckName}」？",
            message = "删除词库只解除它与词义的关联，词义本身、卡片与学习记录都会保留，之后还能重新关联。",
            confirmLabel = "删除词库",
            onConfirm = onConfirmDeleteDeck,
            onDismiss = onDismissDeleteDeck,
        )
    }

    if (state.showRename) {
        AlertDialog(
            onDismissRequest = onDismissRename,
            containerColor = colors.surface,
            title = { Text(text = "重命名词库", style = typography.body.copy(fontWeight = FontWeight.SemiBold)) },
            text = {
                RecallTextField(
                    label = "词库名称",
                    value = state.renameInput,
                    onValueChange = onRenameInputChange,
                    supporting = "只改名称，词义、卡片与学习进度都不受影响。",
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmRename) {
                    Text(text = "确认", color = colors.accent, style = typography.body)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissRename) {
                    Text(text = "取消", color = colors.accent, style = typography.body)
                }
            },
        )
    }
}
