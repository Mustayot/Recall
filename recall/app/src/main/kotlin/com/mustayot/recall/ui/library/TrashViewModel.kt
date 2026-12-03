package com.mustayot.recall.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.core.domain.PartOfSpeech
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class TrashItem(
    val senseId: String,
    val word: String,
    val pos: PartOfSpeech,
    val meaningZh: String,
)

data class TrashUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val items: List<TrashItem> = emptyList(),
    val pendingDelete: TrashItem? = null,
    val message: String? = null,
)

/** 回收站：恢复与永久删除（永久删除必须二次确认并说明影响）。 */
class TrashViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(TrashUiState())
    val state: StateFlow<TrashUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    container.catalog.trashSenses().map { view ->
                        val word = runCatching {
                            container.database.lexemeDao().byId(view.sense.lexemeId)?.displayText
                        }.getOrNull().orEmpty()
                        TrashItem(
                            senseId = view.sense.id,
                            word = word,
                            pos = view.sense.pos,
                            meaningZh = view.sense.meaningZh,
                        )
                    }
                }
            }
            result.onSuccess { items ->
                _state.update { it.copy(loading = false, items = items) }
            }.onFailure { error ->
                _state.update { it.copy(loading = false, error = error.message ?: "回收站读取失败") }
            }
        }
    }

    fun restore(item: TrashItem) {
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { container.catalog.restoreSense(item.senseId) }
            }
            result.onSuccess {
                _state.update { it.copy(message = "已恢复「${item.word}」") }
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(message = error.message ?: "恢复失败") }
            }
        }
    }

    fun requestDelete(item: TrashItem) {
        _state.update { it.copy(pendingDelete = item) }
    }

    fun dismissDelete() {
        _state.update { it.copy(pendingDelete = null) }
    }

    fun confirmDelete() {
        val item = _state.value.pendingDelete ?: return
        _state.update { it.copy(pendingDelete = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { container.catalog.deleteSensePermanently(item.senseId) }
            }
            result.onSuccess { orphanMedia ->
                val extra = if (orphanMedia.isEmpty()) "" else "，并清理了 ${orphanMedia.size} 个不再被引用的音频文件"
                _state.update { it.copy(message = "已永久删除「${item.word}」$extra") }
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(message = error.message ?: "永久删除失败") }
            }
        }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    companion object {
        fun factory(container: AppContainer) = viewModelFactory {
            initializer { TrashViewModel(container) }
        }
    }
}
