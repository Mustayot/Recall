package com.mustayot.recall.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.data.backup.BackupExportObserver
import com.mustayot.recall.data.backup.backupPhaseLabel
import com.mustayot.recall.data.backup.RestoreOutcome
import com.mustayot.recall.data.backup.RestoreRequest
import com.mustayot.recall.data.backup.RestoreResult
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.time.ZoneId

/** 备份校验预览：**只读**解析出的真实行数（没有任何改动）。 */
data class BackupPreview(
    val senseCount: Int,
    val cardCount: Int,
    val reviewEventCount: Int,
    val mediaCount: Int,
    val deckCount: Int,
)

/** 恢复结果展示模型：四类 `RestoreOutcome` 逐类对应真实文案，失败绝不显示成成功。 */
data class RestoreOutcomeUi(
    val title: String,
    val detail: String,
    val success: Boolean,
)

data class BackupUiState(
    val busy: Boolean = false,
    val message: String? = null,
    /** 导出复习历史 CSV 的结果文案。 */
    val csvStatus: String? = null,
    /** 创建备份的结果文案（含真实行数）。 */
    val backupStatus: String? = null,
    /** 导出阶段（checkpoint / 表名 / media），来自 `BackupExportObserver`。 */
    val exportPhase: String? = null,
    /** 已选中的备份文件名（校验预览的标题用）。 */
    val fileName: String? = null,
    /** 校验预览；null 表示还没通过校验。 */
    val preview: BackupPreview? = null,
    /** 校验失败的**具体原因**（备份包的拒绝码 + 说明）。 */
    val verifyError: String? = null,
    /** 恢复覆盖前的人工确认。 */
    val pendingRestore: Boolean = false,
    /** 恢复结果（Committed / Rejected / InsufficientSpace / RolledBack / Failed）。 */
    val outcome: RestoreOutcomeUi? = null,
    /** 恢复成功后必须提示「需重启进程」。 */
    val needsRestart: Boolean = false,
)

/**
 * 备份与恢复（对照原型 `backup`）。
 *
 * 流程固定为：选择文件 → `backup.verify { }` 只读校验 → 展示真实行数预览 → 二次确认 →
 * `backup.restore(input, RestoreRequest(openScratchDatabase, openLiveDatabase))`。
 *
 * 恢复结果按 `RestoreOutcome` **逐类**显示：只有 `Committed` 才说成功并要求重启进程；
 * `Rejected` / `InsufficientSpace` / `RolledBack` / `Failed` 都如实说明「现有数据未改动」或
 * 「已回滚」，不会把失败显示成成功。
 */
class BackupViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(BackupUiState())
    val state: StateFlow<BackupUiState> = _state.asStateFlow()

    /** 每次重开都返回从头开始的新流（SAF 的 openInputStream 每次调用都是新流）。 */
    private var pendingOpener: (() -> InputStream?)? = null

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    fun dismissOutcome() {
        _state.update { it.copy(outcome = null, needsRestart = false) }
    }

    // ---------------- 导出复习历史 CSV ----------------

    fun exportCsv(openOutput: () -> OutputStream?) {
        _state.update { it.copy(busy = true, csvStatus = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val csv = container.stats.recentHistoryCsv()
                    openOutput()?.use { stream ->
                        stream.write(csv.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException("无法写入所选文件")
                    csv.length
                }
            }
            result.onSuccess { length ->
                _state.update { it.copy(busy = false, csvStatus = "已导出复习历史 CSV（$length 个字符）") }
            }.onFailure { error ->
                _state.update { it.copy(busy = false, csvStatus = "导出失败：${error.message}") }
            }
        }
    }

    // ---------------- 创建备份 ----------------

    fun exportBackup(openOutput: () -> OutputStream?) {
        _state.update { it.copy(busy = true, backupStatus = null, exportPhase = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val observer = object : BackupExportObserver {
                        override fun onPhase(phase: String) {
                            _state.update { it.copy(exportPhase = backupPhaseLabel(phase)) }
                        }

                        override fun onTableComplete(table: String, rows: Int) {
                            _state.update { it.copy(exportPhase = "已导出表 $table（$rows 行）") }
                        }
                    }
                    val manifest = openOutput()?.use { stream ->
                        container.autoBackups.lock.withLock {
                            container.backup.export(
                                output = stream,
                                deviceTimezone = ZoneId.systemDefault().id,
                                observer = observer,
                            )
                        }
                    } ?: throw IllegalStateException("无法写入所选文件")
                    manifest
                }
            }
            result.onSuccess { manifest ->
                _state.update {
                    it.copy(
                        busy = false,
                        exportPhase = null,
                        backupStatus = "备份完成：词义 ${manifest.counts.senses} 个 / 卡片 ${manifest.counts.cards} 张 / " +
                            "复习记录 ${manifest.counts.reviewEvents} 条 / 音频 ${manifest.counts.mediaAssets} 个 / " +
                            "词库 ${manifest.counts.decks} 个",
                    )
                }
            }.onFailure { error ->
                _state.update { it.copy(busy = false, exportPhase = null, backupStatus = "备份失败：${error.message}") }
            }
        }
    }

    // ---------------- 选择备份文件 + 只读校验预览 ----------------

    fun pickBackup(name: String, openInput: () -> InputStream?) {
        pendingOpener = openInput
        _state.update {
            it.copy(busy = true, fileName = name, preview = null, verifyError = null, outcome = null, needsRestart = false)
        }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    when (val verified = container.backup.verify { openInput() ?: throw IllegalStateException("无法读取备份文件") }) {
                        is RestoreResult.Verified -> BackupPreview(
                            senseCount = verified.data.senses.size,
                            cardCount = verified.data.cards.size,
                            reviewEventCount = verified.data.reviewEvents.size,
                            mediaCount = verified.media.size,
                            deckCount = verified.data.decks.size,
                        )

                        is RestoreResult.Corrupt ->
                            throw IllegalArgumentException("备份校验失败（${verified.code.name}）：${verified.reason}")
                    }
                }
            }
            result.onSuccess { preview ->
                _state.update { it.copy(busy = false, preview = preview, verifyError = null) }
            }.onFailure { error ->
                _state.update {
                    it.copy(busy = false, preview = null, verifyError = error.message ?: "备份校验失败")
                }
            }
        }
    }

    fun requestRestore() {
        if (_state.value.preview == null) {
            _state.update { it.copy(message = "先选择并通过校验的备份文件，再开始恢复。") }
            return
        }
        _state.update { it.copy(pendingRestore = true) }
    }

    fun dismissRestore() {
        _state.update { it.copy(pendingRestore = false) }
    }

    /**
     * 真正执行恢复：走 `BackupRepository.restore(input, RestoreRequest(...))`。
     *
     * 临时库建在应用 databases 目录（`RecallDatabase.build(context, name)`），交换完成后用
     * `openLiveDatabase` 重建整个仓储图；返回结果逐类上报。
     */
    fun confirmRestore() {
        val opener = pendingOpener ?: run {
            _state.update { it.copy(pendingRestore = false, message = "备份文件已失效，请重新选择。") }
            return
        }
        _state.update { it.copy(pendingRestore = false, busy = true, outcome = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val request = RestoreRequest(
                        openScratchDatabase = { name -> RecallDatabase.build(container.context, name) },
                        openLiveDatabase = {
                            container.rebuildAfterRestore()
                            container.database
                        },
                    )
                    val input = opener() ?: throw IllegalStateException("无法读取备份文件")
                    val restored = input.use {
                        container.autoBackups.lock.withLock { container.backup.restore(it, request) }
                    }
                    if (restored is RestoreOutcome.Committed) {
                        // Commit is final. A catalog failure cannot be reported as a failed restore.
                        // Its transaction rolls back and the startup gate retries on restart.
                        try {
                            com.mustayot.recall.ui.home.HomeViewModel.restoreSelection(container)
                            com.mustayot.recall.data.BuiltinCatalog(container.context, container.database).prepare()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            android.util.Log.w("Recall", "词库更新将在重启后重试", error)
                        }
                    }
                    restored
                }
            }
            result.onSuccess { outcome ->
                _state.update {
                    it.copy(
                        busy = false,
                        outcome = outcome.toUi(),
                        needsRestart = outcome is RestoreOutcome.Committed,
                    )
                }
            }.onFailure { error ->
                _state.update {
                    it.copy(
                        busy = false,
                        outcome = RestoreOutcomeUi(
                            title = "恢复失败，现有数据未改动",
                            detail = error.message ?: "未知原因",
                            success = false,
                        ),
                        needsRestart = false,
                    )
                }
            }
        }
    }

    /** 恢复成功并重启后，清掉预览状态，避免再次误触。 */
    fun clearPreview() {
        pendingOpener = null
        _state.update {
            it.copy(fileName = null, preview = null, verifyError = null, outcome = null, needsRestart = false)
        }
    }

    private fun RestoreOutcome.toUi(): RestoreOutcomeUi = when (this) {
        is RestoreOutcome.Committed -> RestoreOutcomeUi(
            title = "恢复完成，需要重启应用",
            detail = "词库、学习记录和设置已恢复。重启后即可继续学习。",
            success = true,
        )

        is RestoreOutcome.JournalUnavailable -> RestoreOutcomeUi(
            title = "无法开始恢复",
            detail = "请检查存储空间和文件权限后重试。现有数据未改动。",
            success = false,
        )

        is RestoreOutcome.Rejected -> RestoreOutcomeUi(
            title = "恢复被拒绝，现有数据未改动",
            detail = "拒绝原因：${rejection.code.name}\n${rejection.detail}",
            success = false,
        )

        is RestoreOutcome.InsufficientSpace -> RestoreOutcomeUi(
            title = "磁盘空间不足，现有数据未改动",
            detail = "需要约 ${formatBytes(requiredBytes)}，当前可用 ${formatBytes(availableBytes)}。" +
                "清理出足够空间后可以重试。",
            success = false,
        )

        is RestoreOutcome.RolledBack -> RestoreOutcomeUi(
            title = "恢复失败，已回滚到恢复前状态",
            detail = buildString {
                append("失败原因：")
                append(cause)
                diff?.let {
                    append("\n\n已回滚，当前数据与恢复前一致。")
                }
                append("\n日志编号：")
                append(journalId)
            },
            success = false,
        )

        is RestoreOutcome.Failed -> RestoreOutcomeUi(
            title = "恢复失败，现有数据未改动",
            detail = "失败原因：$cause\n日志编号：$journalId",
            success = false,
        )

        // `RestoreOutcome` 里有 open class（Failed 可被扩展成更具体的失败类型），
        // 因此这里必须有兜底分支：宁可显示"未预期的结果"，也不能编译期假装穷尽。
        else -> RestoreOutcomeUi(
            title = "恢复未完成，现有数据未改动",
            detail = "未预期的恢复结果：${this::class.simpleName}",
            success = false,
        )
    }

    companion object {
        private fun phaseLabel(phase: String): String = when (phase) {
            "checkpoint" -> "正在准备备份…"
            "data" -> "正在导出数据…"
            "media" -> "正在导出媒体文件…"
            "finish" -> "正在收尾…"
            else -> "正在导出…"
        }

        /** 人类可读的字节数（1 位小数）。 */
        fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return "%.1f KB".format(kb)
            val mb = kb / 1024.0
            if (mb < 1024) return "%.1f MB".format(mb)
            return "%.2f GB".format(mb / 1024.0)
        }

        fun factory(container: AppContainer) = viewModelFactory {
            initializer { BackupViewModel(container) }
        }
    }
}
