package com.mustayot.recall.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.mustayot.recall.ui.common.ConfirmDialog
import com.mustayot.recall.ui.common.GroupDivider
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.common.GroupRow
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.RecallNoticeTone
import com.mustayot.recall.ui.components.PrimaryButton
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.components.SecondaryButton
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 备份与恢复（对照原型 `backup`）：
 * 导出复习历史 CSV → 创建备份（带真实导出阶段）→ 选择备份文件 → 只读校验预览 →
 * 二次确认 → 恢复结果（逐类真实文案）→ 成功后提示「需重启进程」。
 *
 * 恢复本身走 `BackupRepository.restore(input, RestoreRequest(...))`，界面不自己动数据库文件。
 */
@Composable
fun BackupPage(
    state: BackupUiState,
    automatic: Boolean,
    automaticFailed: Boolean,
    snapshots: List<java.io.File>,
    onToggleAutomatic: () -> Unit,
    onPreviewSnapshot: (java.io.File) -> Unit,
    onBack: () -> Unit,
    onExportCsv: () -> Unit,
    onCreateBackup: () -> Unit,
    onPickBackupFile: () -> Unit,
    onRequestRestore: () -> Unit,
    onDismissRestore: () -> Unit,
    onConfirmRestore: () -> Unit,
    onDismissOutcome: () -> Unit,
    onClearPreview: () -> Unit,
    onConsumeMessage: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    Column(modifier = Modifier.fillMaxSize()) {
        RecallTopBar(title = "备份与恢复", onBack = onBack)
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
                    eyebrow = "DATA",
                    title = "备份与恢复",
                )
            }

            state.message?.let { message ->
                item(key = "message") {
                    GroupPanel { GroupRow(title = message, onClick = onConsumeMessage) }
                }
            }

            item(key = "exportHeader") { SectionHeader(title = "导出") }
            item(key = "export") {
                GroupPanel {
                    GroupRow(
                        title = "导出复习历史 CSV",
                        subtitle = "逐条复习记录，含撤销标记",
                        value = "导出",
                        onClick = onExportCsv,
                        enabled = !state.busy,
                    )
                    GroupDivider()
                    GroupRow(
                        title = "创建完整备份",
                        subtitle = "逻辑数据 + 媒体 + 配置，ZIP 格式",
                        value = if (state.busy) "处理中…" else "备份",
                        onClick = onCreateBackup,
                        enabled = !state.busy,
                    )
                }
            }
            state.csvStatus?.let { status ->
                item(key = "csvStatus") { NoticePanel(text = status) }
            }
            state.backupStatus?.let { status ->
                item(key = "backupStatus") { NoticePanel(text = status) }
            }
            state.exportPhase?.let { phase ->
                item(key = "exportPhase") { NoticePanel(text = phase) }
            }

            item(key = "automatic") {
                GroupPanel {
                    GroupRow(
                        title = "本机自动备份",
                        subtitle = "退到后台后更新，每天一份，最多保留 7 天。卸载会清除本机副本，换机前请另存完整备份。",
                        enabled = !state.busy,
                        onClick = onToggleAutomatic,
                        trailing = {
                            androidx.compose.material3.Switch(
                                checked = automatic, onCheckedChange = null, enabled = !state.busy,
                            )
                        },
                    )
                }
            }
            if (automatic && automaticFailed) {
                item(key = "automaticFailure") {
                    NoticePanel(text = "上次自动备份失败，请检查剩余空间或手动创建完整备份。", tone = RecallNoticeTone.DANGER)
                }
            }
            item(key = "restoreHeader") { SectionHeader(title = "从备份恢复") }
            item(key = "pick") {
                Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                    SecondaryButton(
                        text = if (state.busy) "校验中…" else "选择备份文件并校验",
                        onClick = onPickBackupFile,
                        enabled = !state.busy,
                        fillWidth = true,
                    )
                }
            }

            if (snapshots.isNotEmpty() && state.preview == null) {
                item(key = "snapshots") {
                    GroupPanel {
                        snapshots.forEachIndexed { index, file ->
                            if (index > 0) GroupDivider()
                            GroupRow(
                                title = "自动备份 " + file.name.take(10),
                                subtitle = java.time.Instant.ofEpochMilli(file.lastModified())
                                    .atZone(java.time.ZoneId.systemDefault())
                                    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")) +
                                    " · " + BackupViewModel.formatBytes(file.length()),
                                value = "预览",
                                enabled = !state.busy,
                                onClick = { onPreviewSnapshot(file) },
                            )
                        }
                    }
                }
            }

            state.verifyError?.let { error ->
                item(key = "verifyError") {
                    NoticePanel(text = error, tone = RecallNoticeTone.DANGER)
                }
            }

            state.preview?.let { preview ->
                item(key = "preview") {
                    GroupPanel {
                        Column(
                            modifier = Modifier.padding(RecallDimens.spacing16),
                            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                        ) {
                            Text(
                                text = "校验通过：${state.fileName ?: "所选备份"}",
                                color = colors.onSurface,
                                style = typography.body.copy(fontWeight = FontWeight.SemiBold),
                            )
                            Text(
                                text = "备份内容（只读解析，未改动任何数据）",
                                color = colors.onSurfaceSecondary,
                                style = typography.caption,
                            )
                        }
                        GroupDivider()
                        GroupRow(title = "词义", value = "${preview.senseCount} 个")
                        GroupDivider()
                        GroupRow(title = "卡片", value = "${preview.cardCount} 张")
                        GroupDivider()
                        GroupRow(title = "复习记录", value = "${preview.reviewEventCount} 条")
                        GroupDivider()
                        GroupRow(title = "词库", value = "${preview.deckCount} 个")
                        GroupDivider()
                        GroupRow(title = "音频文件", value = "${preview.mediaCount} 个")
                    }
                }
                item(key = "restoreAction") {
                    Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                        PrimaryButton(
                            text = "用这份备份覆盖当前数据",
                            onClick = onRequestRestore,
                            enabled = !state.busy,
                            fillWidth = true,
                        )
                        SecondaryButton(
                            text = "清除已选备份",
                            onClick = onClearPreview,
                            enabled = !state.busy,
                            fillWidth = true,
                        )
                        NoticePanel(
                            text = "恢复会替换当前的词库、卡片、复习历史与设置（音频一并恢复）。" +
                                "校验或替换失败时不会改动现有数据。",
                            tone = RecallNoticeTone.DANGER,
                        )
                    }
                }
            }

            state.outcome?.let { outcome ->
                item(key = "outcome") {
                    GroupPanel {
                        Column(
                            modifier = Modifier.padding(RecallDimens.spacing16),
                            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                        ) {
                            Text(
                                text = outcome.title,
                                color = if (outcome.success) colors.onSurface else colors.scores.again,
                                style = typography.body.copy(fontWeight = FontWeight.SemiBold),
                            )
                            Text(
                                text = outcome.detail,
                                color = colors.onSurfaceSecondary,
                                style = typography.caption,
                            )
                            SecondaryButton(
                                text = "知道了",
                                onClick = onDismissOutcome,
                                fillWidth = true,
                            )
                        }
                    }
                }
            }

        }
    }

    if (state.pendingRestore) {
        ConfirmDialog(
            title = "用备份覆盖当前数据？",
            message = "这会替换当前的词库、卡片、复习历史与设置（音频一并恢复）。" +
                "校验或恢复失败时不会改动现有数据；恢复成功后需要重启应用。",
            confirmLabel = "开始恢复",
            onConfirm = onConfirmRestore,
            onDismiss = onDismissRestore,
        )
    }
}
