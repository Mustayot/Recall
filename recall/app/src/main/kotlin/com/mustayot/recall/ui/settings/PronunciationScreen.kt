package com.mustayot.recall.ui.settings

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.mustayot.recall.ui.common.Chip
import com.mustayot.recall.ui.common.GroupDivider
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.common.GroupRow
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.RecallChipTone
import com.mustayot.recall.ui.common.RowTextAction
import com.mustayot.recall.ui.common.SettingActionRow
import com.mustayot.recall.ui.common.SettingSwitchRow
import com.mustayot.recall.ui.common.ConfirmDialog
import com.mustayot.recall.ui.components.PrimaryButton
import com.mustayot.recall.ui.components.ProgressLine
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.components.SecondaryButton
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 发音能力页（对照原型 `pronunciation`）：
 * 引擎状态、**实际生效 voice**、逐个候选 voice 的校验结论、自动校验 vs 人工审听、缓存条数与字节、
 * 按词库批量下载（进度 / 取消 / 重试）、清理缓存。
 *
 * 手动替换发音必须绑定具体读音，入口在「词义详情 → 发音音频」。
 */
@Composable
fun PronunciationPage(
    state: PronunciationUiState,
    autoPlay: Boolean,
    audioCardsEnabled: Boolean,
    onBack: () -> Unit,
    onCheckTts: () -> Unit,
    onTestSpeak: () -> Unit,
    onRefreshSampling: () -> Unit,
    onToggleAutoPlay: (Boolean) -> Unit,
    onToggleAudioCards: (Boolean) -> Unit,
    onSelectDeck: (String) -> Unit,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onRetryFailed: () -> Unit,
    onRequestClearCache: () -> Unit,
    onDismissClearCache: () -> Unit,
    onConfirmClearCache: () -> Unit,
    onConsumeMessage: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    var advanced by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        RecallTopBar(title = "发音能力", onBack = onBack)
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
                    eyebrow = "AUDIO",
                    title = "发音能力",
                    subtitle = "发音优先使用已缓存的真人录音；语音合成只是后备。",
                )
            }

            state.message?.let { message ->
                item(key = "message") {
                    GroupPanel { GroupRow(title = message, onClick = onConsumeMessage) }
                }
            }

            item(key = "advanced") {
                GroupPanel {
                    SettingSwitchRow(
                        title = "高级诊断",
                        checked = advanced,
                        onCheckedChange = { advanced = it },
                        supporting = "语音引擎、候选语音校验、抽样审听等诊断信息，默认隐藏",
                    )
                }
            }

            item(key = "engine") {
                if (advanced) {
                GroupPanel {
                    Column(
                        modifier = Modifier.padding(RecallDimens.spacing16),
                        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                    ) {
                        SectionHeader(title = "语音引擎", supporting = "不会因为 TTS 缺席就宣称发音不可用（R1-A）")
                        Text(
                            text = state.ttsSummary,
                            color = colors.onSurface,
                            style = typography.body,
                        )
                        Text(
                            text = "实际生效的 voice：${
                                state.ttsActiveVoice ?: "无（尚未检测，或没有通过回读校验的 en-US 语音）"
                            }",
                            color = colors.onSurfaceSecondary,
                            style = typography.caption,
                        )
                        state.ttsReadBackVerified?.let { verified ->
                            Text(
                                text = if (verified) {
                                    "回读校验：通过（setVoice 之后回读到的 voice 与请求一致）"
                                } else {
                                    "回读校验：未通过（引擎没有真正切到请求的 voice，已按不可用处理）"
                                },
                                color = colors.onSurfaceSecondary,
                                style = typography.caption,
                            )
                        }
                        SecondaryButton(
                            text = "检测语音引擎",
                            onClick = onCheckTts,
                            enabled = !state.busy,
                            fillWidth = true,
                        )
                    }
                }
                }
            }

            item(key = "verdicts") {
                if (advanced) {
                GroupPanel {
                    Column(
                        modifier = Modifier.padding(RecallDimens.spacing16),
                        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                    ) {
                        SectionHeader(
                            title = "候选语音逐个校验",
                            supporting = if (state.voiceVerdicts.isEmpty()) {
                                "还没有逐个校验，点上面的「检测语音引擎」"
                            } else {
                                "${state.voiceVerdicts.size} 个候选，失败的也如实列出"
                            },
                        )
                        state.voiceVerdicts.forEach { verdict ->
                            Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4)) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                ) {
                                    Chip(
                                        text = if (verdict.verified) "校验通过" else "校验失败",
                                        tone = if (verdict.verified) RecallChipTone.NEUTRAL else RecallChipTone.DANGER,
                                    )
                                    Text(
                                        text = "${verdict.name}（${verdict.localeTag}，" +
                                            if (verdict.requiresNetwork) "需联网）" else "离线）",
                                        color = colors.onSurface,
                                        style = typography.caption,
                                    )
                                }
                                Text(
                                    text = if (verdict.verified) {
                                        "回读 ${verdict.readBackName ?: verdict.name}，与实际请求一致"
                                    } else {
                                        "失败原因：${verdict.failureReason ?: "未知"}"
                                    },
                                    color = colors.onSurfaceSecondary,
                                    style = typography.caption,
                                )
                            }
                        }
                        if (state.voices.isEmpty()) {
                            Text(
                                text = "没有可用且校验通过的 en-US 语音。发音不受影响（优先用已缓存的真人录音）；" +
                                    "如需语音合成后备，请在系统设置 → 语言与输入 → 文字转语音 → " +
                                    "安装语音数据里安装「英语（美国）」，然后回到这里重新检测。",
                                color = colors.onSurfaceSecondary,
                                style = typography.caption,
                            )
                        } else {
                            Text(
                                text = "可用离线语音（${state.voices.size} 个）：" + state.voices.joinToString("、"),
                                color = colors.onSurfaceSecondary,
                                style = typography.caption,
                            )
                        }
                    }
                }
                }
            }

            item(key = "toggles") {
                GroupPanel {
                    SettingSwitchRow(
                        title = "自动发音",
                        checked = autoPlay,
                        onCheckedChange = onToggleAutoPlay,
                        supporting = "只为方便；听音卡仍需要手动点播放，不会自动播放。",
                    )
                    GroupDivider()
                    SettingSwitchRow(
                        title = "听音学习",
                        checked = audioCardsEnabled,
                        onCheckedChange = onToggleAudioCards,
                        supporting = "关闭时，只有带可用录音的词义才进入听音队列。",
                    )
                }
            }

            item(key = "preview") {
                GroupPanel {
                    SettingActionRow(
                        title = "试听",
                        actionLabel = "播放",
                        onAction = onTestSpeak,
                        enabled = !state.busy,
                        supporting = "用系统语音引擎试听一段美式发音",
                    )
                }
            }

            item(key = "sampling") {
                if (advanced) {
                GroupPanel {
                    Column(
                        modifier = Modifier.padding(RecallDimens.spacing16),
                        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                    ) {
                        SectionHeader(title = "抽样试听状态")
                        // R1-A：自动校验通过**不等于**人工审听，两个数字必须分开写，不能合并。
                        Text(
                            text = "自动校验通过 ${state.autoVerifiedCount} 条 / " +
                                "人工审听 ${state.humanAuditedCount} 条（当前 M=${state.humanAuditedCount}）",
                            color = colors.onSurface,
                            style = typography.body,
                        )
                        Text(
                            text = "自动校验 = 来源可信 + 格式/可解码性实测通过；人工审听只有真人实际听过才会置位，" +
                                "系统不会自动把它标成已审听。",
                            color = colors.onSurfaceSecondary,
                            style = typography.caption,
                        )
                        SecondaryButton(text = "刷新统计", onClick = onRefreshSampling, fillWidth = true)
                    }
                }
                }
            }

            item(key = "cacheHeader") {
                SectionHeader(
                    title = "发音缓存",
                    supporting = "已缓存音频可离线播放；清理缓存不影响导入与手动替换的音频",
                )
            }
            item(key = "cache") {
                GroupPanel {
                    Column(
                        modifier = Modifier.padding(RecallDimens.spacing16),
                        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                    ) {
                        Text(
                            text = state.cacheSummaryText,
                            color = colors.onSurface,
                            style = typography.body.copy(fontWeight = FontWeight.SemiBold),
                        )
                        Text(
                            text = "缓存位置在应用私有目录；断网时仍然可以播放已缓存的音频。",
                            color = colors.onSurfaceSecondary,
                            style = typography.caption,
                        )

                        if (state.cacheDecks.isEmpty()) {
                            Text(
                                text = "还没有词库，暂时没有可以批量下载的目标。",
                                color = colors.onSurfaceSecondary,
                                style = typography.caption,
                            )
                        } else {
                            Text(
                                text = "按词库批量下载：",
                                color = colors.onSurfaceSecondary,
                                style = typography.caption,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                            ) {
                                state.cacheDecks.forEach { deck ->
                                    val selected = deck.id == state.selectedDeckId
                                    SecondaryButton(
                                        text = if (selected) "✓ ${deck.name}" else deck.name,
                                        onClick = { onSelectDeck(deck.id) },
                                        enabled = !state.downloadRunning,
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                                PrimaryButton(
                                    text = if (state.downloadRunning) "下载中…" else "开始下载",
                                    onClick = onStartDownload,
                                    enabled = !state.downloadRunning && !state.busy,
                                    modifier = Modifier.weight(1f),
                                )
                                SecondaryButton(
                                    text = "取消",
                                    onClick = onCancelDownload,
                                    enabled = state.downloadRunning,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }

                        if (state.downloadTotal > 0) {
                            ProgressLine(
                                progress = state.downloadFraction,
                                contentDescription = "发音下载进度 ${state.downloadProgressText}",
                            )
                            Text(
                                text = state.downloadProgressText,
                                color = colors.onSurfaceSecondary,
                                style = typography.caption,
                            )
                            if (state.downloadFailed > 0 && !state.downloadRunning) {
                                SecondaryButton(
                                    text = "重试失败项（${state.downloadFailed} 条）",
                                    onClick = onRetryFailed,
                                    fillWidth = true,
                                )
                            }
                        }

                        RowTextAction(
                            text = if (state.cachedCount > 0) {
                                "清理全部缓存（可释放 ${BackupViewModel.formatBytes(state.cachedBytes)}）"
                            } else {
                                "清理全部缓存（当前没有可清理的缓存）"
                            },
                            onClick = onRequestClearCache,
                            enabled = state.cachedCount > 0 && !state.downloadRunning,
                        )
                    }
                }
            }

            item(key = "manual") {
                NoticePanel(
                    text = "手动替换发音：在「词库 → 词库详情 → 词义详情 → 发音音频」里逐条替换。" +
                        "替换必须绑定具体读音，所以不放在这里；替换后会实测格式与可解码性，未通过的文件不会入库。",
                )
            }
        }
    }

    if (state.pendingClearCache) {
        ConfirmDialog(
            title = "清理全部下载缓存？",
            message = "将删除 ${state.cachedCount} 条在线下载的音频，可释放 " +
                "${BackupViewModel.formatBytes(state.cachedBytes)}。" +
                "导入的音频和手动替换的音频不会被删除；清理后听音卡需要重新下载才能离线播放。",
            confirmLabel = "清理缓存",
            onConfirm = onConfirmClearCache,
            onDismiss = onDismissClearCache,
        )
    }
}
