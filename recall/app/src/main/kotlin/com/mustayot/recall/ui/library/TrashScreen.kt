package com.mustayot.recall.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mustayot.recall.AppContainer
import com.mustayot.recall.ui.common.ConfirmDialog
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.common.GroupRow
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.RowTextAction
import com.mustayot.recall.ui.common.labelZh
import com.mustayot.recall.ui.components.EmptyState
import com.mustayot.recall.ui.components.ErrorState
import com.mustayot.recall.ui.components.LoadingIndicator
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 回收站（对照原型 `trash`）：恢复 / 永久删除。
 *
 * 永久删除必须二次确认，并在对话框里写清「卡片、复习历史、撤销记录、练习记录与孤儿音频」一并清理；
 * 确认前不调用任何删除事务。
 */
@Composable
fun TrashScreen(
    container: AppContainer,
    onBack: () -> Unit,
) {
    val viewModel: TrashViewModel = viewModel(factory = TrashViewModel.factory(container))
    val state by viewModel.state.collectAsState()

    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        viewModel.refresh()
    }

    TrashContent(
        state = state,
        onBack = onBack,
        onRestore = viewModel::restore,
        onRequestDelete = viewModel::requestDelete,
        onConfirmDelete = viewModel::confirmDelete,
        onDismissDelete = viewModel::dismissDelete,
        onRetry = viewModel::refresh,
        onConsumeMessage = viewModel::consumeMessage,
    )
}

/** 无状态内容（供 JVM Compose 断言测试直接驱动，含二次确认对话框）。 */
@Composable
fun TrashContent(
    state: TrashUiState,
    onBack: () -> Unit,
    onRestore: (TrashItem) -> Unit,
    onRequestDelete: (TrashItem) -> Unit,
    onConfirmDelete: () -> Unit,
    onDismissDelete: () -> Unit,
    onRetry: () -> Unit,
    onConsumeMessage: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        RecallTopBar(title = "回收站", onBack = onBack)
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
                    eyebrow = "TRASH",
                    title = "回收站",
                    subtitle = "永久删除不可撤销：会清理关联卡片、复习历史与媒体引用。",
                )
            }

            state.message?.let { message ->
                item(key = "message") {
                    GroupPanel {
                        GroupRow(title = message, onClick = onConsumeMessage)
                    }
                }
            }

            when {
                state.loading -> item(key = "loading") { LoadingIndicator(text = "正在读取回收站…") }

                state.error != null -> item(key = "error") {
                    ErrorState(description = state.error, onRetry = onRetry)
                }

                state.items.isEmpty() -> item(key = "empty") {
                    EmptyState(
                        title = "回收站是空的",
                        description = "在词义详情里把词义移入回收站后会出现在这里。",
                    )
                }

                else -> items(state.items, key = { it.senseId }) { item ->
                    GroupPanel {
                        GroupRow(
                            title = item.word.ifBlank { "（词形缺失）" },
                            subtitle = "${item.pos.labelZh()} · ${item.meaningZh}",
                            onClick = null,
                            trailing = {
                                RowTextAction(
                                    text = "恢复",
                                    onClick = { onRestore(item) },
                                    contentDescription = "恢复「${item.word}」",
                                )
                                RowTextAction(
                                    text = "永久删除",
                                    onClick = { onRequestDelete(item) },
                                    contentDescription = "永久删除「${item.word}」，需要确认",
                                )
                            },
                        )
                    }
                }
            }

            if (state.items.isNotEmpty() && !state.loading) {
                item(key = "note") {
                    NoticePanel(text = "回收站里的词义不参与学习；恢复后学习进度会原样回来。")
                }
            }
        }
    }

    state.pendingDelete?.let { item ->
        ConfirmDialog(
            title = "永久删除「${item.word}」？",
            message = "永久删除不可撤销：这个词义连同它的卡片、正式复习历史、撤销记录、" +
                "练习记录以及不再被其他词义引用的音频文件都会被一并清理。",
            confirmLabel = "确认永久删除",
            onConfirm = onConfirmDelete,
            onDismiss = onDismissDelete,
        )
    }
}
