package com.mustayot.recall.ui.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.mustayot.recall.ui.components.RecallMotionMark
import com.mustayot.recall.ui.components.RecallMotif
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mustayot.recall.AppContainer
import com.mustayot.recall.ui.common.Chip
import com.mustayot.recall.ui.common.GroupDivider
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.common.GroupRow
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.RecallChipTone
import com.mustayot.recall.ui.common.RecallTextField
import com.mustayot.recall.ui.common.RowTextAction
import com.mustayot.recall.ui.common.labelZh
import com.mustayot.recall.ui.components.EmptyState
import com.mustayot.recall.ui.components.ErrorState
import com.mustayot.recall.ui.components.LoadingIndicator
import com.mustayot.recall.ui.components.PrimaryButton
import com.mustayot.recall.ui.components.SecondaryButton
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 词库页（对照原型 `library`）：
 * 「你的词库」→ 搜索 → 导入/新建 →
 * 词库分组列表（真实词义数 / 待复习数）→ 管理（未分类、回收站、待修正提示、新增词义）。
 *
 * 数据全部来自 [LibraryViewModel] 的真实查询；没有词库/词义时是空状态而不是 0 或示例数字。
 */
@Composable
fun LibraryScreen(
    container: AppContainer,
    onOpenDeck: (String) -> Unit,
    onEditSense: (String) -> Unit,
    onCreateDeck: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenTrash: () -> Unit,
    onOpenPromptFixes: () -> Unit = {},
) {
    val viewModel: LibraryViewModel = viewModel(factory = LibraryViewModel.factory(container))
    val state by viewModel.state.collectAsStateWithLifecycle()

    // 从导入页 / 编辑页返回时重新拉一次，避免看到过期计数与搜索结果。
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        viewModel.refresh()
    }

    LibraryContent(
        state = state,
        onQueryChange = viewModel::onQueryChange,
        onOpenDeck = onOpenDeck,
        onEditSense = onEditSense,
        onCreateDeck = onCreateDeck,
        onOpenImport = onOpenImport,
        onOpenTrash = onOpenTrash,
        onOpenPromptFixes = onOpenPromptFixes,
        onToggleUncategorized = viewModel::toggleUncategorized,
        onShowCreateDeck = viewModel::showCreateDeck,
        onDismissCreateDeck = viewModel::dismissCreateDeck,
        onCreateDeckNamed = viewModel::createDeck,
        onConsumeMessage = viewModel::consumeMessage,
        onRetry = viewModel::retry,
        onEnableBuiltin = viewModel::enableBuiltin,
    )
}

/** 无状态内容（供 JVM Compose 断言测试直接驱动真实 UI 状态）。 */
@Composable
fun LibraryContent(
    state: LibraryUiState,
    onQueryChange: (String) -> Unit,
    onOpenDeck: (String) -> Unit,
    onEditSense: (String) -> Unit,
    onCreateDeck: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenTrash: () -> Unit,
    onOpenPromptFixes: () -> Unit,
    onToggleUncategorized: () -> Unit,
    onShowCreateDeck: () -> Unit,
    onDismissCreateDeck: () -> Unit,
    onCreateDeckNamed: (String) -> Unit,
    onConsumeMessage: () -> Unit,
    onRetry: () -> Unit,
    onEnableBuiltin: (String) -> Unit = {},
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    var newDeckName by rememberSaveable { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
        contentPadding = PaddingValues(
            start = RecallDimens.pageHorizontal,
            end = RecallDimens.pageHorizontal,
            top = RecallDimens.spacing20,
            bottom = RecallDimens.spacing24,
        ),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
    ) {
        item(key = "head") {
            PageHead(
                eyebrow = "RECALL / LIBRARY",
                motif = RecallMotif.LIBRARY,
                title = "你的词库",
            )
        }

        item(key = "search") {
            RecallTextField(
                label = "搜索词形或中文释义",
                value = state.query,
                onValueChange = onQueryChange,
                placeholder = "例如 serendipity 或「珍宝」",
            )
        }

        item(key = "actions") {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val padding = if (maxWidth < 310.dp && LocalDensity.current.fontScale >= 1.5f) {
                    RecallDimens.spacing8
                } else {
                    RecallDimens.spacing20
                }
                Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                    PrimaryButton(
                        text = "导入词库",
                        onClick = onOpenImport,
                        modifier = Modifier.weight(1f),
                        horizontalPadding = padding,
                    )
                    SecondaryButton(
                        text = "新建词库",
                        onClick = {
                            newDeckName = ""
                            onShowCreateDeck()
                        },
                        modifier = Modifier.weight(1f),
                        horizontalPadding = padding,
                    )
                }
            }
        }

        state.message?.let { message ->
            item(key = "message") {
                GroupPanel {
                    GroupRow(
                        title = message,
                        onClick = onConsumeMessage,
                    )
                }
            }
        }

        if (state.loading) {
            item(key = "loading") { LoadingIndicator(text = "正在读取词库…") }
        }

        if (state.error != null) {
            item(key = "error") {
                ErrorState(description = state.error, onRetry = onRetry)
            }
        }

        // ---------------- 词库分组列表 ----------------
        if (state.query.isBlank() && !state.filterUncategorized) {
            item(key = "deckHeader") {
                SectionHeader(
                    title = "词库",
                    supporting = "共 ${state.decks.size} 个",
                )
            }
            items(state.available, key = { "builtin-$it" }) { name ->
                GroupPanel {
                    GroupRow(title = name, value = if (state.installing) "正在启用…" else "启用内置词库",
                        onClick = { onEnableBuiltin(name) })
                }
            }
            if (state.decks.isEmpty() && state.available.isEmpty()) {
                item(key = "deckEmpty") {
                    EmptyState(
                        title = "还没有词库",
                        description = "导入 JSON 或 .flashdeck 会按文件里声明的词库名自动创建，也可以手动新建。",
                    )
                }
            } else {
                items(state.decks, key = { "deck-${it.id}" }) { deck ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpenDeck(deck.id) },
                        shape = RoundedCornerShape(24.dp), color = colors.surface,
                        border = BorderStroke(1.dp, colors.outline),
                    ) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            Box(Modifier.size(64.dp).background(Brush.linearGradient(listOf(colors.brandContainer, colors.surface)),
                                RoundedCornerShape(17.dp)), contentAlignment = Alignment.Center) {
                                RecallMotionMark(Modifier.size(60.dp),
                                    motif = deckMotif(deck),
                                    animateEntrance = false)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(deck.name, color = colors.onSurface, style = typography.body.copy(fontWeight = FontWeight.SemiBold))
                                Text("${deck.senseCount} 个词义 · ${deck.dueCount} 张待复习", color = colors.onSurfaceSecondary, style = typography.caption)
                            }
                            Text("›", color = colors.accent, style = typography.meaningZh)
                        }
                    }
                }
            }

            item(key = "manageHeader") { SectionHeader(title = "管理") }
            item(key = "manage") {
                GroupPanel {
                    GroupRow(
                        title = "未分类词义",
                        subtitle = "${state.uncategorizedCount} 个词义不在任何词库里",
                        onClick = onToggleUncategorized,
                    )
                    GroupDivider()
                    GroupRow(
                        title = "回收站",
                        subtitle = "${state.trashCount} 个词义",
                        onClick = onOpenTrash,
                    )
                    GroupDivider()
                    GroupRow(
                        title = "待修正提示",
                        subtitle = "修正后可继续学习",
                        onClick = onOpenPromptFixes,
                    )
                    GroupDivider()
                    GroupRow(
                        title = "新增词义",
                        subtitle = "可选择所属词库",
                        onClick = onCreateDeck,
                    )
                }
            }
        }

        // ---------------- 搜索结果 / 未分类清单 ----------------
        if (state.query.isNotBlank() || state.filterUncategorized) {
            item(key = "resultHeader") {
                SectionHeader(
                    title = state.senseListTitle,
                    supporting = if (state.searching) "正在读取…" else "共 ${state.senses.size} 条",
                    trailing = if (state.filterUncategorized) {
                        { RowTextAction(text = "返回词库", onClick = onToggleUncategorized) }
                    } else {
                        null
                    },
                )
            }
            if (state.searching) {
                item(key = "searching") { LoadingIndicator(text = "正在搜索词义…") }
            } else if (state.error == null && state.senses.isEmpty()) {
                item(key = "senseEmpty") {
                    EmptyState(
                        title = if (state.query.isBlank()) "没有未分类词义" else "没有匹配的词义",
                        description = if (state.query.isBlank()) {
                            "所有词义都已经归到词库里了。"
                        } else {
                            "换个词形或释义再试试。"
                        },
                    )
                }
            } else {
                items(state.senses, key = { it.senseId }) { sense ->
                    GroupPanel {
                        GroupRow(
                            title = sense.word.ifBlank { "（词形缺失）" },
                            subtitle = buildString {
                                append(sense.pos.labelZh())
                                append(" · ")
                                append(sense.meaningZh)
                                // 词库名放进副标题，随文字自然换行，不会被标签宽度裁掉。
                                if (sense.deckNames.isNotEmpty()) {
                                    append(" · 词库：")
                                    append(sense.deckNames.joinToString("、"))
                                }
                            },
                            onClick = { onEditSense(sense.senseId) },
                            trailing = {
                                if (sense.deckNames.isEmpty()) {
                                    Chip(text = "未分类", tone = RecallChipTone.DANGER)
                                }
                            },
                        )
                    }
                }
                if (state.senses.size == LibraryViewModel.SENSE_PAGE_LIMIT) item(key = "searchLimit") {
                    Text(
                        text = if (state.query.isBlank()) "最多显示 100 条未分类词义。"
                            else "最多显示 100 条匹配结果；缩小关键词可以找得更准。",
                        color = colors.onSurfaceSecondary,
                        style = typography.caption,
                    )
                }
            }
        }

        item(key = "footNote") {
            NoticePanel(text = "删除词库只解除关联，词义与学习记录都会保留；词义要删先进回收站。")
        }
    }

    if (state.showCreateDeck) {
        AlertDialog(
            onDismissRequest = { if (!state.creatingDeck) onDismissCreateDeck() },
            containerColor = colors.surface,
            title = { Text(text = "新建词库", style = typography.body.copy(fontWeight = FontWeight.SemiBold)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                    RecallTextField(
                        label = "词库名称",
                        value = newDeckName,
                        onValueChange = { newDeckName = it },
                        placeholder = "例如 学术英语",
                    )
                    state.createDeckError?.let { Text(it, color = colors.scores.again, style = typography.caption) }
                }
            },
            confirmButton = {
                TextButton(onClick = { onCreateDeckNamed(newDeckName) }, enabled = !state.creatingDeck) {
                    Text(text = if (state.creatingDeck) "创建中…" else "创建", style = typography.body)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissCreateDeck, enabled = !state.creatingDeck) {
                    Text(text = "取消", color = colors.accent, style = typography.body)
                }
            },
        )
    }
}

internal fun deckMotif(deck: LibraryDeckRow): RecallMotif = when (deck.builtin ?: deck.name) {
    "CET-4" -> RecallMotif.BOOK
    "CET-6" -> RecallMotif.LAYERS
    else -> listOf(RecallMotif.BOOKMARK, RecallMotif.LIBRARY, RecallMotif.MEMORY)[Math.floorMod(deck.id.hashCode(), 3)]
}
