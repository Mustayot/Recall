package com.mustayot.recall.ui.imports

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.core.importing.ConflictResolution
import com.mustayot.recall.core.importing.ImportDocument
import com.mustayot.recall.core.importing.ImportError
import com.mustayot.recall.core.importing.ImportPreview
import com.mustayot.recall.core.importing.PromptIssueAction
import com.mustayot.recall.data.ImportReport
import com.mustayot.recall.data.ImportResult
import com.mustayot.recall.data.PromptIssueReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

/** 待修正清单里的一条（导入完成后可以点「去修正」跳到编辑器）。 */
data class PendingFixItem(
    val senseId: String,
    val word: String,
    val meaningZh: String,
)

/** 导入流程的阶段：输入 → 预览 → 冲突 → 提交 → 结果。 */
sealed interface ImportStep {
    data object Idle : ImportStep
    data object Working : ImportStep

    /**
     * 预览（R06）：除了冲突决策，还要展示条目数、音频数、多读音条目数与提示问题清单，
     * 用户确认后才会真正写库。
     */
    data class Preview(
        val preview: ImportPreview,
        val resolutions: Map<Int, ConflictResolution>,
        /** 包里实际可用的音频条数（`.flashdeck` 才有，其它格式为 0）。 */
        val audioCount: Int,
        /** 包里声明的条目数。 */
        val entryCount: Int,
        /** 同一条目声明了 ≥2 个读音的条目数（多读音/异音同形词，R05）。 */
        val multiReadingEntryCount: Int,
        /** 提示问题逐条明细（R06）。 */
        val promptIssues: List<PromptIssueReport>,
        /** 本包的提示处置口径：`.flashdeck` 用 MARK_NEEDS_FIX，其它格式用 REJECT。 */
        val promptMode: PromptIssueAction,
    ) : ImportStep

    data class Rejected(val errors: List<ImportError>) : ImportStep
    data class Duplicate(val previousReportJson: String) : ImportStep

    /** 完成页：除报告数字外，列出被标记「待修正」的词义，供直接跳编辑器。 */
    data class Done(
        val report: ImportReport,
        val pendingFixes: List<PendingFixItem>,
    ) : ImportStep
}

data class ImportUiState(
    val step: ImportStep = ImportStep.Idle,
    val pastedText: String = "",
    val sourceName: String? = null,
    val message: String? = null,
)

/**
 * 导入：文件 / 粘贴 → 预览 → 冲突逐条决策 → 原子提交 → 结果。
 *
 * R1 整改（R03 / R05 / R06）：
 *  - `.flashdeck` 走 **`previewFlashdeck` → 用户确认 → `importFlashdeck`** 的流式通路，
 *    音频按 `(entryIndex, pronunciationIndex)` 逐条绑定；旧的
 *    `commit(..., audio = Map<entryIndex, ByteArray>)` 聚合路径（会把第二个读音覆盖掉）
 *    **在界面层已停用**，只保留仓库方法以兼容旧调用点；
 *  - 预览页必须逐条列出 `promptIssues`，完成页展示 `audioLinks` / `needsFixSenses`；
 *  - 被标记「待修正」的词义可以直接跳到 `SenseEditorScreen` 修提示。
 */
class ImportViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(ImportUiState())
    val state: StateFlow<ImportUiState> = _state.asStateFlow()

    private var document: ImportDocument? = null
    private var preview: ImportPreview? = null
    private var fingerprint: String? = null
    /** `.flashdeck` 的流式入口：每次调用都必须返回从头开始的新流。 */
    private var flashdeckOpener: (() -> InputStream)? = null
    private var isFlashdeck: Boolean = false

    fun onPastedTextChange(text: String) {
        _state.update { it.copy(pastedText = text) }
    }

    fun previewPastedText() {
        val text = _state.value.pastedText
        if (text.isBlank()) {
            _state.update { it.copy(message = "先粘贴 JSON 内容，或者选择文件。") }
            return
        }
        startPreview(sourceName = null, openStream = null, pasted = text)
    }

    fun previewFile(name: String, openStream: () -> InputStream?) {
        startPreview(sourceName = name, openStream = openStream, pasted = null)
    }

    private fun startPreview(sourceName: String?, openStream: (() -> InputStream?)?, pasted: String?) {
        _state.update { it.copy(step = ImportStep.Working, message = null, sourceName = sourceName) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    when {
                        pasted != null -> {
                            isFlashdeck = false
                            flashdeckOpener = null
                            container.imports.previewJson(pasted)
                        }

                        sourceName != null && openStream != null -> {
                            val opener = { openStream() ?: throw IllegalStateException("无法打开所选文件") }
                            if (sourceName.endsWith(".flashdeck", ignoreCase = true)) {
                                isFlashdeck = true
                                flashdeckOpener = opener
                                // 预览阶段不写库、不落媒体：只做校验 + 冲突检测 + 提示判定。
                                container.imports.previewFlashdeck(
                                    openStream = opener,
                                    promptMode = PromptIssueAction.MARK_NEEDS_FIX,
                                )
                            } else {
                                isFlashdeck = false
                                flashdeckOpener = null
                                // 流式校验：不把整个文件先读进内存再判大小（R03）。
                                container.imports.previewStream(openStream = opener)
                            }
                        }

                        else -> throw IllegalStateException("没有输入内容")
                    }
                }
            }
            result.onSuccess { outcome -> handlePreviewOutcome(outcome) }
                .onFailure { error ->
                    _state.update {
                        it.copy(step = ImportStep.Idle, message = error.message ?: "读取文件失败")
                    }
                }
        }
    }

    private fun handlePreviewOutcome(outcome: ImportResult) {
        when (outcome) {
            is ImportResult.NeedsPreview -> {
                document = outcome.document
                preview = outcome.preview
                fingerprint = outcome.fingerprint
                // 默认决策：冲突条目先按「新建词义」预选，用户可逐条改动。
                val defaults = outcome.preview.entries.mapNotNull { entry ->
                    val needsChoice =
                        entry.decision is com.mustayot.recall.core.importing.PreviewDecision.IdConflict ||
                            entry.decision is com.mustayot.recall.core.importing.PreviewDecision.SuspectDuplicate
                    if (needsChoice) entry.index to ConflictResolution.CREATE_NEW_SENSE else null
                }.toMap()
                val multiReading = outcome.document.entries.count { it.pronunciations.size > 1 }
                _state.update {
                    it.copy(
                        step = ImportStep.Preview(
                            preview = outcome.preview,
                            resolutions = defaults,
                            audioCount = outcome.audioCount,
                            entryCount = outcome.document.entries.size,
                            multiReadingEntryCount = multiReading,
                            promptIssues = outcome.promptIssues,
                            promptMode = if (isFlashdeck) {
                                PromptIssueAction.MARK_NEEDS_FIX
                            } else {
                                PromptIssueAction.REJECT
                            },
                        ),
                    )
                }
            }

            is ImportResult.Rejected -> {
                clearPreviewState()
                _state.update { it.copy(step = ImportStep.Rejected(outcome.errors)) }
            }

            is ImportResult.DuplicateFile -> {
                clearPreviewState()
                _state.update { it.copy(step = ImportStep.Duplicate(outcome.previousReportJson)) }
            }

            is ImportResult.Committed -> {
                loadDone(outcome.report)
            }
        }
    }

    fun setResolution(index: Int, resolution: ConflictResolution) {
        val step = _state.value.step as? ImportStep.Preview ?: return
        _state.update {
            it.copy(step = step.copy(resolutions = step.resolutions + (index to resolution)))
        }
    }

    fun commit() {
        val step = _state.value.step as? ImportStep.Preview ?: return
        val previewValue = preview ?: return
        val fingerprintValue = fingerprint ?: return
        _state.update { it.copy(step = ImportStep.Working) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    if (isFlashdeck) {
                        // R05：多读音正式通路。流式读取 + 逐条落临时文件 + 按读音精确绑定。
                        val opener = flashdeckOpener
                            ?: throw IllegalStateException("导入包已失效，请重新选择文件")
                        container.imports.importFlashdeck(
                            openStream = opener,
                            resolutions = step.resolutions,
                            promptMode = step.promptMode,
                            sourceName = _state.value.sourceName,
                        )
                    } else {
                        val doc = document ?: throw IllegalStateException("导入文档已失效，请重新选择文件")
                        // 纯 JSON（无音频）依旧走预览结果 + 原子提交。
                        container.imports.commit(
                            document = doc,
                            preview = previewValue,
                            fingerprint = fingerprintValue,
                            resolutions = step.resolutions,
                            sourceName = _state.value.sourceName,
                        )
                    }
                }
            }
            result.onSuccess { outcome ->
                when (outcome) {
                    is ImportResult.Committed -> loadDone(outcome.report)
                    is ImportResult.DuplicateFile ->
                        _state.update { it.copy(step = ImportStep.Duplicate(outcome.previousReportJson)) }

                    is ImportResult.Rejected -> _state.update { it.copy(step = ImportStep.Rejected(outcome.errors)) }
                    // 理论上不会再回到预览：这里如实退回预览并保留用户已做的决策。
                    is ImportResult.NeedsPreview -> _state.update {
                        it.copy(
                            step = step.copy(
                                preview = outcome.preview,
                                promptIssues = outcome.promptIssues,
                                audioCount = outcome.audioCount,
                            ),
                        )
                    }
                }
            }.onFailure { error ->
                _state.update {
                    it.copy(step = step, message = error.message ?: "提交失败")
                }
            }
        }
    }

    /** 完成页需要「待修正」清单：导入后按 pendingFix 标记反查词义，一次查询取全库。 */
    private fun loadDone(report: ImportReport) {
        viewModelScope.launch {
            val pending = withContext(Dispatchers.IO) {
                runCatching {
                    container.imports.pendingFixSenseIds().take(PENDING_FIX_LIMIT).mapNotNull { senseId ->
                        val sense = container.database.senseDao().byId(senseId) ?: return@mapNotNull null
                        val word = container.database.lexemeDao().byId(sense.lexemeId)?.displayText.orEmpty()
                        PendingFixItem(senseId = sense.id, word = word, meaningZh = sense.meaningZh)
                    }
                }.getOrDefault(emptyList())
            }
            document = null
            preview = null
            fingerprint = null
            flashdeckOpener = null
            _state.update { it.copy(step = ImportStep.Done(report, pending)) }
        }
    }

    private fun clearPreviewState() {
        document = null
        preview = null
        fingerprint = null
        flashdeckOpener = null
    }

    fun reset() {
        clearPreviewState()
        isFlashdeck = false
        _state.update { ImportUiState(pastedText = it.pastedText) }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    companion object {
        /** 完成页最多列出多少条待修正词义（避免一次渲染上千条卡片）。 */
        private const val PENDING_FIX_LIMIT = 50

        fun factory(container: AppContainer) = viewModelFactory {
            initializer { ImportViewModel(container) }
        }
    }
}
