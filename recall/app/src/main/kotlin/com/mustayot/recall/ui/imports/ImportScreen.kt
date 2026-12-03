package com.mustayot.recall.ui.imports

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mustayot.recall.AppContainer
import com.mustayot.recall.core.importing.ConflictResolution
import com.mustayot.recall.core.importing.PreviewDecision
import com.mustayot.recall.core.importing.PromptIssueAction
import com.mustayot.recall.ui.common.Chip
import com.mustayot.recall.ui.common.GroupDivider
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.common.GroupRow
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.RecallChipTone
import com.mustayot.recall.ui.common.RecallNoticeTone
import com.mustayot.recall.ui.common.RecallTextField
import com.mustayot.recall.ui.common.SectionLabel
import com.mustayot.recall.ui.components.EmptyState
import com.mustayot.recall.ui.components.LoadingIndicator
import com.mustayot.recall.ui.components.PrimaryButton
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.components.SecondaryButton
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 导入流程（对照原型 `import` / `preview` / `conflict` / `importdone`）：
 * 三个入口（JSON 文件 / 粘贴 JSON / `.flashdeck` 增强包）→ 预览（含 `promptIssues` 逐条明细）
 * → 冲突逐条人工确认 → 原子提交 → 结果页（含 `audioLinks`、`needsFixSenses`）。
 *
 * 预览阶段不写任何数据；提交要么整份成功、要么不改动现有词库（失败原子性）。
 */
@Composable
fun ImportScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onOpenSense: (String) -> Unit = {},
) {
    val viewModel: ImportViewModel = viewModel(factory = ImportViewModel.factory(container))
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current

    val jsonPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = displayName(context, uri)
            viewModel.previewFile(name) { context.contentResolver.openInputStream(uri) }
        }
    }
    val flashdeckPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val picked = displayName(context, uri)
            // SAF 有时拿不到真实文件名，这里保证走 `.flashdeck` 流式通路时名字带正确后缀。
            val name = if (picked.endsWith(".flashdeck", ignoreCase = true)) picked else "$picked.flashdeck"
            viewModel.previewFile(name) { context.contentResolver.openInputStream(uri) }
        }
    }

    Column(modifier = Modifier.fillMaxSize().imePadding()) {
        RecallTopBar(title = "导入词库", onBack = onBack)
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
                    eyebrow = "IMPORT",
                    title = "导入词库",
                    subtitle = "JSON 文本或 .flashdeck 增强包，先校验再提交。",
                )
            }

            state.message?.let { message ->
                item(key = "message") {
                    GroupPanel {
                        GroupRow(title = message, onClick = viewModel::consumeMessage)
                    }
                }
            }

            when (val step = state.step) {
                is ImportStep.Working -> item(key = "working") {
                    LoadingIndicator(text = "正在校验与预览…")
                }

                is ImportStep.Idle -> {
                    item(key = "idleEntries") {
                        GroupPanel {
                            GroupRow(
                                title = "选择 JSON 文件",
                                subtitle = "导入协议 JSON（.json，纯文字内容）",
                                onClick = { jsonPicker.launch(arrayOf("application/json", "text/plain")) },
                            )
                            GroupDivider()
                            GroupRow(
                                title = "选择 .flashdeck 增强包",
                                subtitle = "含音频与授权元数据的 ZIP 包，音频按读音逐条绑定",
                                onClick = {
                                    flashdeckPicker.launch(
                                        arrayOf("application/zip", "application/octet-stream"),
                                    )
                                },
                            )
                        }
                    }
                    item(key = "paste") {
                        GroupPanel {
                            Column(
                                modifier = Modifier.padding(RecallDimens.spacing16),
                                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
                            ) {
                                SectionLabel(text = "或者直接粘贴 JSON")
                                RecallTextField(
                                    label = "JSON 内容",
                                    value = state.pastedText,
                                    onValueChange = viewModel::onPastedTextChange,
                                    singleLine = false,
                                    minLines = 6,
                                    placeholder = "{\"format\":\"recall.deck\",\"schemaVersion\":1,...}",
                                )
                                PrimaryButton(
                                    text = "校验并预览",
                                    onClick = viewModel::previewPastedText,
                                    fillWidth = true,
                                )
                                SecondaryButton(
                                    text = "清空",
                                    onClick = viewModel::reset,
                                    fillWidth = true,
                                )
                            }
                        }
                    }
                    item(key = "idleNotice") {
                        NoticePanel(
                            text = "导入确认前不会写入任何数据；任何一条校验失败都会整份拒绝，" +
                                "现有词库、卡片与学习进度保持原样。",
                        )
                    }
                }

                is ImportStep.Preview -> {
                    item(key = "preview") {
                        ImportPreviewSection(
                            step = step,
                            onResolution = viewModel::setResolution,
                            onCommit = viewModel::commit,
                            onDiscard = viewModel::reset,
                        )
                    }
                }

                is ImportStep.Done -> {
                    val report = step.report
                    item(key = "doneHead") {
                        PageHead(
                            eyebrow = "IMPORT / RESULT",
                            title = "导入完成",
                            subtitle = "词库「${report.deckName}」已更新。",
                        )
                    }
                    item(key = "doneMetrics") {
                        GroupPanel {
                            GroupRow(title = "新建词义", value = "${report.createdSenses} 条")
                            GroupDivider()
                            GroupRow(title = "关联到已有词义", value = "${report.linkedExisting} 条")
                            GroupDivider()
                            GroupRow(title = "跳过完全重复", value = "${report.skippedDuplicates} 条")
                            GroupDivider()
                            GroupRow(title = "按导入内容修正", value = "${report.corrected} 条")
                            GroupDivider()
                            GroupRow(title = "处理冲突", value = "${report.conflictsResolved} 条")
                            GroupDivider()
                            GroupRow(title = "导入音频文件", value = "${report.mediaImported} 个")
                            GroupDivider()
                            GroupRow(
                                title = "音频关联行数",
                                subtitle = "每条读音各自一行，多读音不会被合并",
                                value = "${report.audioLinks} 行",
                            )
                            if (report.needsFixSenses > 0) {
                                GroupDivider()
                                GroupRow(
                                    title = "标记待修正",
                                    subtitle = "名下卡片已暂停，不进正式队列",
                                    value = "${report.needsFixSenses} 个",
                                )
                            }
                        }
                    }
                    if (report.messages.isNotEmpty()) {
                        item(key = "doneMessages") {
                            GroupPanel {
                                Column(
                                    modifier = Modifier.padding(RecallDimens.spacing16),
                                    verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
                                ) {
                                    SectionLabel(text = "系统说明")
                                    report.messages.forEach { line ->
                                        Text(
                                            text = "· $line",
                                            color = LocalRecallColors.current.onSurfaceSecondary,
                                            style = LocalRecallTypographyTokens.current.caption,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (step.pendingFixes.isNotEmpty()) {
                        item(key = "fixHeader") {
                            SectionHeader(
                                title = "待修正的词义",
                                supporting = "${step.pendingFixes.size} 个：修好并保存后卡片会自动恢复进队列",
                            )
                        }
                        items(step.pendingFixes, key = { it.senseId }) { fix ->
                            GroupPanel {
                                GroupRow(
                                    title = fix.word.ifBlank { "（词形缺失）" },
                                    subtitle = fix.meaningZh,
                                    value = "去修正",
                                    onClick = { onOpenSense(fix.senseId) },
                                )
                            }
                        }
                    }
                    item(key = "doneActions") {
                        Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                            PrimaryButton(text = "再导入一个", onClick = viewModel::reset, fillWidth = true)
                            SecondaryButton(text = "返回", onClick = onBack, fillWidth = true)
                        }
                    }
                }

                is ImportStep.Duplicate -> {
                    item(key = "dupHead") {
                        EmptyState(
                            title = "该文件已导入过",
                            description = "内容完全相同的文件只会被导入一次。想重新导入，请先修改文件内容。",
                        )
                    }
                    item(key = "dupReport") {
                        GroupPanel {
                            Column(
                                modifier = Modifier.padding(RecallDimens.spacing16),
                                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
                            ) {
                                SectionLabel(text = "上一次的导入报告")
                                Text(
                                    text = step.previousReportJson,
                                    color = LocalRecallColors.current.onSurfaceSecondary,
                                    style = LocalRecallTypographyTokens.current.caption,
                                )
                            }
                        }
                    }
                    item(key = "dupAction") {
                        PrimaryButton(text = "重新选择", onClick = viewModel::reset, fillWidth = true)
                    }
                }

                is ImportStep.Rejected -> {
                    item(key = "rejectHead") {
                        EmptyState(
                            title = "导入被拒绝，数据未改动",
                            description = "共 ${step.errors.size} 个问题，修好后可以再试。",
                        )
                    }
                    item(key = "rejectNotice") {
                        NoticePanel(
                            text = "整份文件校验失败时不会写入任何一条数据：现有词库、卡片与学习进度都保持原样。",
                            tone = RecallNoticeTone.DANGER,
                        )
                    }
                    val shown = step.errors.take(ERROR_PAGE_LIMIT)
                    items(shown, key = { "${it.code}-${it.path}-${it.message.hashCode()}" }) { error ->
                        GroupPanel {
                            Column(
                                modifier = Modifier.padding(RecallDimens.spacing16),
                                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
                            ) {
                                Text(
                                    text = "${error.code.name}：${error.message}",
                                    color = LocalRecallColors.current.scores.again,
                                    style = LocalRecallTypographyTokens.current.caption,
                                )
                                error.path?.let {
                                    Text(
                                        text = "位置：$it",
                                        color = LocalRecallColors.current.onSurfaceSecondary,
                                        style = LocalRecallTypographyTokens.current.caption,
                                    )
                                }
                            }
                        }
                    }
                    if (step.errors.size > ERROR_PAGE_LIMIT) {
                        item(key = "rejectLimit") {
                            NoticePanel(text = "仅显示前 $ERROR_PAGE_LIMIT 条错误。")
                        }
                    }
                    item(key = "rejectAction") {
                        PrimaryButton(text = "重新选择", onClick = viewModel::reset, fillWidth = true)
                    }
                }
            }
        }
    }
}

/**
 * 预览区：汇总数字 + `promptIssues` 逐条明细 + 冲突条目的逐条决策 + 提交/放弃。
 *
 * 单独抽成公开 Composable，便于 JVM Compose 测试直接断言「提示问题逐条列出」这类可验收行为。
 */
@Composable
fun ImportPreviewSection(
    step: ImportStep.Preview,
    onResolution: (Int, ConflictResolution) -> Unit,
    onCommit: () -> Unit,
    onDiscard: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val preview = step.preview

    Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12)) {
        SectionHeader(
            title = "预览：「${preview.deckName}」",
            supporting = "共 ${step.entryCount} 条，确认之前不会写入任何数据",
        )
        GroupPanel {
            GroupRow(title = "条目", value = "${step.entryCount} 条")
            GroupDivider()
            GroupRow(
                title = "音频",
                subtitle = if (step.audioCount > 0) {
                    "按读音逐条关联，不按条目归并"
                } else {
                    "这个文件只包含文字内容"
                },
                value = "${step.audioCount} 条",
            )
            if (step.audioCount > 0) {
                GroupDivider()
                GroupRow(title = "多读音条目", value = "${step.multiReadingEntryCount} 条")
            }
            GroupDivider()
            GroupRow(title = "新建词义", value = "${preview.newSenseCount} 条")
            GroupDivider()
            GroupRow(title = "完全重复（只关联到词库）", value = "${preview.exactDuplicateCount} 条")
            GroupDivider()
            GroupRow(title = "稳定 ID 冲突", value = "${preview.idConflictCount} 条")
            GroupDivider()
            GroupRow(title = "疑似重复", subtitle = "同词形同词性但释义不同", value = "${preview.suspectCount} 条")
        }

        // R06：提示问题必须逐条列出，并说明每条的处置动作。
        if (step.promptIssues.isNotEmpty()) {
            GroupPanel {
                Column(
                    modifier = Modifier.padding(RecallDimens.spacing16),
                    verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                ) {
                    Text(
                        text = "提示问题 ${step.promptIssues.size} 条",
                        color = colors.onSurface,
                        style = typography.body.copy(fontWeight = FontWeight.SemiBold),
                    )
                    Text(
                        text = "英译中提示不能包含中文答案，中译英提示不能包含目标英文；" +
                            "同一词形有多个词义时提示必须能消歧。",
                        color = colors.onSurfaceSecondary,
                        style = typography.caption,
                    )
                    step.promptIssues.take(PROMPT_ISSUE_PAGE_LIMIT).forEach { issue ->
                        Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Chip(text = "第 ${issue.entryIndex + 1} 条", tone = RecallChipTone.DANGER)
                                Chip(text = promptActionLabel(issue.action), tone = RecallChipTone.DANGER)
                            }
                            Text(
                                text = "${issue.word}：${issue.reason}",
                                color = colors.scores.again,
                                style = typography.caption,
                            )
                        }
                    }
                    if (step.promptIssues.size > PROMPT_ISSUE_PAGE_LIMIT) {
                        Text(
                            text = "仅显示前 $PROMPT_ISSUE_PAGE_LIMIT 条提示问题。",
                            color = colors.onSurfaceSecondary,
                            style = typography.caption,
                        )
                    }
                    if (step.promptMode == PromptIssueAction.MARK_NEEDS_FIX) {
                        Text(
                            text = "继续导入：上面这些词义会被标记「待修正」，名下卡片暂停、不进正式队列，" +
                                "导入完成后可以逐条修。",
                            color = colors.onSurfaceSecondary,
                            style = typography.caption,
                        )
                    }
                }
            }
        }

        if (preview.needsHumanReview) {
            NoticePanel(
                text = "下面这些条目需要你逐条决定：关联到已有词义、作为新词义，或按导入内容修正已有词义。" +
                    "不会自动合并、不会静默覆盖。",
            )
        }

        preview.entries.take(ENTRY_PAGE_LIMIT).forEach { entry ->
            val decision = entry.decision
            val needsChoice = decision is PreviewDecision.IdConflict ||
                decision is PreviewDecision.SuspectDuplicate
            val resolution = step.resolutions[entry.index]
            GroupPanel {
                Column(
                    modifier = Modifier.padding(RecallDimens.spacing16),
                    verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                ) {
                    Text(
                        text = "#${entry.index + 1} ${entry.word}",
                        color = colors.onSurface,
                        style = typography.body.copy(fontWeight = FontWeight.SemiBold),
                    )
                    Text(
                        text = entry.meaningZh,
                        color = colors.onSurfaceSecondary,
                        style = typography.caption,
                    )
                    Text(
                        text = decisionLabel(decision),
                        color = if (needsChoice) colors.scores.again else colors.onSurfaceSecondary,
                        style = typography.caption,
                    )
                    if (needsChoice) {
                        SectionLabel(text = "这一条怎么处理")
                        ResolutionRow(
                            selected = resolution,
                            onSelect = { onResolution(entry.index, it) },
                        )
                    }
                }
            }
        }
        if (preview.entries.size > ENTRY_PAGE_LIMIT) {
            NoticePanel(
                text = "仅显示前 $ENTRY_PAGE_LIMIT 条；提交时会按上面的默认决策处理其余条目。",
            )
        }

        PrimaryButton(text = "提交导入", onClick = onCommit, fillWidth = true)
        SecondaryButton(text = "放弃", onClick = onDiscard, fillWidth = true)
        NoticePanel(
            text = "提交是原子的：任何一条写入失败都会整份回滚，不会留下「导入了一半」的词库。",
        )
    }
}

private const val ENTRY_PAGE_LIMIT = 100
private const val ERROR_PAGE_LIMIT = 30
private const val PROMPT_ISSUE_PAGE_LIMIT = 50

/** 提示问题的处置动作文案（R06）：拒绝整份导入，还是先导入并标记待修正。 */
private fun promptActionLabel(action: String): String = when (action) {
    "MARK_NEEDS_FIX", "mark_needs_fix" -> "已标记待修正"
    "REJECT", "reject" -> "拒绝整份导入"
    else -> action
}

@Composable
private fun ResolutionRow(
    selected: ConflictResolution?,
    onSelect: (ConflictResolution) -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val options = listOf(
        ConflictResolution.LINK_EXISTING to "关联已有词义",
        ConflictResolution.CREATE_NEW_SENSE to "作为新词义",
        ConflictResolution.APPLY_CORRECTION to "按导入内容修正",
    )
    Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
        options.forEach { (value, label) ->
            val active = value == selected
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = RecallDimens.minTouchTarget)
                    .background(
                        color = if (active) colors.brandContainer else colors.surface,
                        shape = RoundedCornerShape(RecallDimens.buttonRadius),
                    )
                    .clickable { onSelect(value) }
                    .padding(horizontal = RecallDimens.spacing12, vertical = RecallDimens.spacing12),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (active) "✓ $label" else label,
                    color = if (active) colors.accent else colors.onSurface,
                    style = typography.caption,
                )
            }
        }
    }
}

private fun decisionLabel(decision: PreviewDecision): String = when (decision) {
    is PreviewDecision.CreateNew -> "将新建词义"
    is PreviewDecision.ExactDuplicate -> "已存在完全相同的词义，只会关联到词库"
    is PreviewDecision.IdConflict ->
        "稳定 ID 相同但内容有变化（变更字段：${decision.changedFields.joinToString(",")}）"

    is PreviewDecision.SuspectDuplicate -> "疑似重复：${decision.reason}"
}

private fun displayName(context: Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) {
                val value = cursor.getString(index)
                if (!value.isNullOrBlank()) return value
            }
        }
    }
    return uri.lastPathSegment ?: "import.json"
}
