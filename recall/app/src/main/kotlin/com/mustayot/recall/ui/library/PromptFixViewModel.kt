package com.mustayot.recall.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.recall.PromptSafetyVerdict
import com.mustayot.recall.data.PendingPromptFix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PromptFixUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val items: List<PendingPromptFix> = emptyList(),
)

/**
 * 「待修正提示」清单（R06）。
 *
 * 数据源是 `StudyRepository.pendingPromptFixes()`：判定口径与队列准入完全一致
 * （`PromptPolicy`），所以这里列出来的卡片**就是**当前进不了正式队列的那些，
 * 修好提示并保存后会自动消失、队列重新放行。
 */
class PromptFixViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(PromptFixUiState())
    val state: StateFlow<PromptFixUiState> = _state.asStateFlow()
    private var refreshJob: Job? = null

    fun refresh() {
        refreshJob?.cancel()
        _state.update { it.copy(loading = true, error = null) }
        refreshJob = viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) { container.study.pendingPromptFixes() }
                _state.update { it.copy(loading = false, error = null, items = items) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.update {
                    it.copy(loading = false, error = error.message ?: "读取待修正清单失败")
                }
            }
        }
    }

    companion object {
        fun factory(container: AppContainer) = viewModelFactory {
            initializer { PromptFixViewModel(container) }
        }
    }
}

/** 方向的中文标签。 */
internal fun CardDirection.labelZh(): String = when (this) {
    CardDirection.EN_TO_ZH -> "英译中"
    CardDirection.ZH_TO_EN -> "中译英"
    CardDirection.AUDIO_TO_MEANING -> "听音辨义"
}

/** 提示判定结论的中文说明（R06）。 */
internal fun PromptSafetyVerdict.labelZh(): String = when (this) {
    PromptSafetyVerdict.OK -> "无问题"
    PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS -> "多义词缺少消歧语境"
    PromptSafetyVerdict.LEAKS_ZH_ANSWER -> "提示泄露了中文答案"
    PromptSafetyVerdict.LEAKS_EN_ANSWER -> "提示泄露了英文答案"
    PromptSafetyVerdict.CONTEXT_TOO_GENERIC -> "提示过于笼统，起不到消歧作用"
}
