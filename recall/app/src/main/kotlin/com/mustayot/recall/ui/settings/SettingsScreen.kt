package com.mustayot.recall.ui.settings

import com.mustayot.recall.ui.components.RecallMotif
import android.content.Context
import android.content.Intent
import android.os.Process
import com.mustayot.recall.AudioFeatureGate
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mustayot.recall.AppContainer
import com.mustayot.recall.ui.common.ConfirmDialog
import com.mustayot.recall.ui.common.GroupDivider
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.common.GroupRow
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.RecallTextField
import com.mustayot.recall.ui.common.SectionLabel
import com.mustayot.recall.ui.components.LoadingIndicator
import com.mustayot.recall.ui.components.PrimaryButton
import com.mustayot.recall.ui.components.SecondaryButton
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens
import kotlin.math.roundToInt

/** 设置内的子页（不新建导航栈：系统返回键先回总览，再退出设置页）。 */
private enum class SettingsSubPage { OVERVIEW, PRONUNCIATION, REMINDER, BACKUP, ABOUT }

/**
 * 设置（对照原型 `settings`）：`PREFERENCES` + 「偏好设置」，按
 * 学习 / 外观 / 发音 / 提醒 / 数据管理 / 关于 六组排列。
 *
 * 子页（发音能力、每日提醒、备份与恢复、关于与许可）用内部状态切换，避免改动全局导航；
 * 系统返回键先回总览。所有字段、校验范围、确认对话框与备份恢复机制都复用既有实现。
 */
@Composable
fun SettingsScreen(
    container: AppContainer,
    onRequestNotificationPermission: () -> Unit,
    onOpenImport: () -> Unit,
) {
    val settingsViewModel: SettingsViewModel = viewModel(factory = SettingsViewModel.factory(container))
    val backupViewModel: BackupViewModel = viewModel(factory = BackupViewModel.factory(container))

    val state by settingsViewModel.state.collectAsStateWithLifecycle()
    val backup by backupViewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var page by rememberSaveable { mutableStateOf(SettingsSubPage.OVERVIEW) }

    val csvLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri -> if (uri != null) backupViewModel.exportCsv { context.contentResolver.openOutputStream(uri) } }

    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> if (uri != null) backupViewModel.exportBackup { context.contentResolver.openOutputStream(uri) } }

    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val name = uri.lastPathSegment ?: "recall-backup.zip"
            backupViewModel.pickBackup(name) { context.contentResolver.openInputStream(uri) }
        }
    }

    BackHandler(enabled = page != SettingsSubPage.OVERVIEW) { page = SettingsSubPage.OVERVIEW }

    val visiblePage = if (page == SettingsSubPage.PRONUNCIATION && !AudioFeatureGate.pronunciationEnabled) {
        SettingsSubPage.OVERVIEW
    } else {
        page
    }
    when (visiblePage) {
        SettingsSubPage.OVERVIEW -> SettingsOverview(
            state = state,
            onPreviewQuota = settingsViewModel::previewDailyQuota,
            onPersistQuota = settingsViewModel::persistDailyQuota,
            onPreviewRetention = settingsViewModel::previewRetention,
            onPersistRetention = settingsViewModel::persistRetention,
            onZoneInputChange = settingsViewModel::onZoneInputChange,
            onSaveZone = settingsViewModel::saveZone,
            onSetTheme = settingsViewModel::setTheme,
            onOpenImport = onOpenImport,
            onExportCsv = { csvLauncher.launch("recall-history.csv") },
            onOpenPronunciation = { page = SettingsSubPage.PRONUNCIATION },
            onOpenReminder = { page = SettingsSubPage.REMINDER },
            onOpenBackup = { page = SettingsSubPage.BACKUP },
            onOpenAbout = { page = SettingsSubPage.ABOUT },
            onConsumeMessage = settingsViewModel::consumeMessage,
        )

        SettingsSubPage.PRONUNCIATION -> {
            val pronunciationViewModel: PronunciationViewModel = viewModel(
                factory = PronunciationViewModel.factory(container),
            )
            val pronunciation by pronunciationViewModel.state.collectAsStateWithLifecycle()
            PronunciationPage(
                state = pronunciation,
                autoPlay = state.ttsAutoPlay,
                audioCardsEnabled = state.audioCardsEnabled,
                onBack = { page = SettingsSubPage.OVERVIEW },
                onCheckTts = pronunciationViewModel::checkTts,
                onTestSpeak = pronunciationViewModel::testSpeak,
                onRefreshSampling = pronunciationViewModel::refreshSamplingStats,
                onToggleAutoPlay = settingsViewModel::setTtsAutoPlay,
                onToggleAudioCards = settingsViewModel::setAudioCardsEnabled,
                onSelectDeck = pronunciationViewModel::selectDeck,
                onStartDownload = pronunciationViewModel::startDeckDownload,
                onCancelDownload = pronunciationViewModel::cancelDownload,
                onRetryFailed = pronunciationViewModel::retryFailedDownloads,
                onRequestClearCache = pronunciationViewModel::requestClearCache,
                onDismissClearCache = pronunciationViewModel::dismissClearCache,
                onConfirmClearCache = pronunciationViewModel::confirmClearCache,
                onConsumeMessage = pronunciationViewModel::consumeMessage,
            )
        }

        SettingsSubPage.REMINDER -> ReminderPage(
            state = state,
            onBack = { page = SettingsSubPage.OVERVIEW },
            onToggle = { enabled ->
                settingsViewModel.setReminderEnabled(enabled)
                if (enabled) onRequestNotificationPermission()
            },
            onPreviewMinute = settingsViewModel::previewReminderMinute,
            onPersistMinute = settingsViewModel::persistReminderMinute,
        )

        SettingsSubPage.BACKUP -> BackupPage(
            state = backup,
            automatic = container.autoBackups.enabled.collectAsStateWithLifecycle().value,
            automaticFailed = container.autoBackups.failed.collectAsStateWithLifecycle().value,
            snapshots = container.autoBackups.files.collectAsStateWithLifecycle().value,
            onToggleAutomatic = container.autoBackups::toggle,
            onPreviewSnapshot = { file ->
                backupViewModel.pickBackup("自动备份 " + file.name.take(10)) { file.inputStream() }
            },
            onBack = { page = SettingsSubPage.OVERVIEW },
            onExportCsv = { csvLauncher.launch("recall-history.csv") },
            onCreateBackup = { backupLauncher.launch("recall-backup.zip") },
            onPickBackupFile = {
                restoreLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
            },
            onRequestRestore = backupViewModel::requestRestore,
            onDismissRestore = backupViewModel::dismissRestore,
            onConfirmRestore = backupViewModel::confirmRestore,
            onDismissOutcome = backupViewModel::dismissOutcome,
            onClearPreview = backupViewModel::clearPreview,
            onConsumeMessage = backupViewModel::consumeMessage,
        )

        SettingsSubPage.ABOUT -> AboutPage(onBack = { page = SettingsSubPage.OVERVIEW })
    }

    // 恢复成功后的「必须重启」提示：沿用既有语义，不给「已经生效」的错觉。
    if (backup.needsRestart) {
        ConfirmDialog(
            title = "恢复完成，必须重启应用",
            message = backup.outcome?.detail ?: "重启后即可继续学习。",
            confirmLabel = "立即重启",
            dismissLabel = "稍后手动重启",
            onConfirm = {
                backupViewModel.dismissOutcome()
                restartApp(context)
            },
            onDismiss = backupViewModel::dismissOutcome,
        )
    }
}

/** 设置总览（六组：学习 / 外观 / 发音 / 提醒 / 数据管理 / 关于）。 */
@Composable
fun SettingsOverview(
    state: SettingsUiState,
    onPreviewQuota: (Int) -> Unit,
    onPersistQuota: () -> Unit,
    onPreviewRetention: (Double) -> Unit,
    onPersistRetention: () -> Unit,
    onZoneInputChange: (String) -> Unit,
    onSaveZone: () -> Unit,
    onSetTheme: (String) -> Unit,
    onOpenImport: () -> Unit,
    onExportCsv: () -> Unit,
    onOpenPronunciation: () -> Unit,
    onOpenReminder: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenAbout: () -> Unit,
    onConsumeMessage: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(
                horizontal = RecallDimens.pageHorizontal,
                vertical = RecallDimens.spacing20,
            ),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
    ) {
        PageHead(
            eyebrow = "PREFERENCES",
            motif = RecallMotif.SETTINGS,
            title = "偏好设置",
        )

        state.message?.let { message ->
            GroupPanel { GroupRow(title = message, onClick = onConsumeMessage) }
        }

        if (state.loading) {
            LoadingIndicator(text = "正在读取设置…")
            return@Column
        }
        state.error?.let { NoticePanel(text = it) }

        // ---------------- 学习 ----------------
        SectionHeader(title = "学习")
        GroupPanel {
            Column(
                modifier = Modifier.padding(RecallDimens.spacing16),
                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
            ) {
                SectionLabel(text = "每日新词义额度")
                Text(
                    text = "${state.dailyNewSenseQuota} 个/天 · 所有词库共享",
                    color = colors.onSurface,
                    style = typography.body,
                )
                Slider(
                    value = state.dailyNewSenseQuota.toFloat(),
                    onValueChange = { onPreviewQuota(it.roundToInt()) },
                    onValueChangeFinished = onPersistQuota,
                    valueRange = 0f..200f,
                )
            }
            GroupDivider()
            Column(
                modifier = Modifier.padding(RecallDimens.spacing16),
                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
            ) {
                SectionLabel(text = "目标保留率")
                Text(
                    text = "%.2f（默认 0.90）".format(state.desiredRetention),
                    color = colors.onSurface,
                    style = typography.body,
                )
                Slider(
                    value = state.desiredRetention.toFloat(),
                    onValueChange = { onPreviewRetention((it * 100).roundToInt() / 100.0) },
                    onValueChangeFinished = onPersistRetention,
                    valueRange = 0.70f..0.99f,
                    steps = 28,
                )
            }
            GroupDivider()
            Column(
                modifier = Modifier.padding(RecallDimens.spacing16),
                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
            ) {
                SectionLabel(text = "学习时区")
                Text(
                    text = "当前：${state.zoneId} · 每日 04:00 更新",
                    color = colors.onSurfaceSecondary,
                    style = typography.caption,
                )
                RecallTextField(
                    label = "IANA 时区",
                    value = state.zoneInput,
                    onValueChange = onZoneInputChange,
                    placeholder = "Asia/Shanghai",
                    supporting = state.zoneError,
                )
                PrimaryButton(text = "保存时区", onClick = onSaveZone, fillWidth = true)
            }
        }

        // ---------------- 外观 ----------------
        SectionHeader(title = "外观")
        GroupPanel {
            Column(
                modifier = Modifier.padding(RecallDimens.spacing16),
                verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
            ) {
                SectionLabel(text = "主题")
                Text(
                    text = "当前：${state.themeLabel}",
                    color = colors.onSurface,
                    style = typography.body,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                ) {
                    listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色").forEach { (value, label) ->
                        val selected = state.themeMode == value
                        SecondaryButton(
                            text = if (selected) "✓ $label" else label,
                            onClick = { onSetTheme(value) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // 发音功能暂停：彻底隐藏发音入口，视觉上像从未包含该功能。
        if (AudioFeatureGate.pronunciationEnabled) {
            // ---------------- 发音 ----------------
            SectionHeader(title = "发音", supporting = "发音优先使用已缓存的真人录音，语音合成只是后备")
            GroupPanel {
                GroupRow(
                    title = "发音能力 / 语音选择",
                    subtitle = "语音、缓存与批量下载",
                    onClick = onOpenPronunciation,
                )
            }
        }

        // ---------------- 提醒 ----------------
        SectionHeader(title = "提醒")
        GroupPanel {
            GroupRow(
                title = "每日提醒",
                subtitle = "有待学内容时提醒",
                value = state.reminderSummary,
                onClick = onOpenReminder,
            )
        }

        // ---------------- 数据管理 ----------------
        SectionHeader(title = "数据管理")
        GroupPanel {
            GroupRow(
                title = "导入词库",
                subtitle = "JSON 或 .flashdeck 增强包",
                onClick = onOpenImport,
            )
            GroupDivider()
            GroupRow(
                title = "导出复习历史 CSV",
                subtitle = "逐条复习记录，含撤销标记",
                onClick = onExportCsv,
            )
            GroupDivider()
            GroupRow(
                title = "备份与恢复",
                subtitle = "备份或恢复本机学习数据",
                onClick = onOpenBackup,
            )
        }

        // ---------------- 关于 ----------------
        SectionHeader(title = "关于")
        GroupPanel {
            GroupRow(
                title = "关于与开源许可",
                subtitle = "版本与第三方许可",
                onClick = onOpenAbout,
            )
        }

    }
}

/** 恢复后必须重建进程内数据库实例，因此直接重启进程（数据已写入磁盘）。 */
private fun restartApp(context: Context) {
    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
    if (intent != null) {
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
    Process.killProcess(Process.myPid())
}
