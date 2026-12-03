package com.mustayot.recall.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.AudioFeatureGate
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.PartOfSpeech
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DeckSenseRow(
    val senseId: String,
    val word: String,
    val pos: PartOfSpeech,
    val meaningZh: String,
    val paused: Boolean,
    val audioEnabled: Boolean,
    val cardCount: Int,
)

data class DeckDetailUiState(
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val deckName: String = "",
    val deckExists: Boolean = true,
    /** 词库真实词义数（来自 `observeDeckStats()`，不是当前页条数）。 */
    val senseCount: Int = 0,
    /** 词库真实待复习卡片数。 */
    val dueCount: Int = 0,
    val senses: List<DeckSenseRow> = emptyList(),
    /** 下一页的起始偏移；词义按词性与释义排序后分页。 */
    val nextOffset: Int = 0,
    /** 还有没有下一页；到底时「加载更多」按钮禁用。 */
    val hasMore: Boolean = false,
    val audioCardsGloballyEnabled: Boolean = false,
    val message: String? = null,
    val pendingDeleteDeck: Boolean = false,
    /** 词库已被删除：界面据此回到上级页面，不做本地假删除。 */
    val deleted: Boolean = false,
    val showRename: Boolean = false,
    val renameInput: String = "",
)

/**
 * 词库详情（V1.1 重绘）：真实词义数/待复习数、分页词义列表、新增词义、重命名、删除词库、
 * 全局听音卡开关。逐条词义的学习控制（暂停 / 听音 / 关联 / 回收站）在词义详情页里做，
 * 与原型 `word` 页一致，列表行只做「进入详情」一个动作。
 *
 * 所有计数与状态都来自真实卡片与词库关联，不做演示数字。
 */
class DeckDetailViewModel(
    private val container: AppContainer,
    private val deckId: String,
) : ViewModel() {

    private val _state = MutableStateFlow(DeckDetailUiState())
    val state: StateFlow<DeckDetailUiState> = _state.asStateFlow()

    private var statsJob: Job? = null
    private var pageJob: Job? = null

    init {
        refresh()
    }

    /** 真实词义数与待复习数（与首页/词库列表同一口径）。 */
    private fun observeStats() {
        statsJob?.cancel()
        statsJob = viewModelScope.launch {
            container.study.observeDeckStats().catch { emit(emptyList()) }.collect { rows ->
                val row = rows.firstOrNull { it.deckId == deckId } ?: return@collect
                _state.update { it.copy(senseCount = row.senseCount, dueCount = row.dueCount) }
            }
        }
    }

    fun refresh() {
        observeStats()
        loadPage(offset = 0, requested = maxOf(PAGE_SIZE, _state.value.senses.size), append = false)
    }

    /** 加载更多：偏移按已读条数累加，到底后不再请求。 */
    fun loadMore() {
        val current = _state.value
        if (!current.hasMore || pageJob?.isActive == true) return
        loadPage(offset = current.nextOffset, requested = PAGE_SIZE, append = true)
    }

    private fun loadPage(offset: Int, requested: Int, append: Boolean) {
        pageJob?.cancel()
        _state.update {
            if (append) it.copy(loadingMore = true)
            else it.copy(loading = it.senses.isEmpty(), loadingMore = false, error = null)
        }
        pageJob = viewModelScope.launch {
            try {
                val page = withContext(Dispatchers.IO) { readPage(offset, requested) }
                _state.update {
                    it.copy(
                        loading = false,
                        loadingMore = false,
                        error = null,
                        deckName = page.deckName,
                        deckExists = page.deckExists,
                        senses = if (append && page.deckExists) (it.senses + page.rows).distinctBy { row -> row.senseId }
                            else page.rows,
                        nextOffset = offset + page.rows.size,
                        hasMore = page.hasMore,
                        audioCardsGloballyEnabled = page.audioCardsEnabled,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.update {
                    if (append) {
                        it.copy(loadingMore = false, message = error.message ?: "加载更多失败")
                    } else {
                        it.copy(loading = false, error = error.message ?: "词库读取失败")
                    }
                }
            }
        }
    }

    /** 读一页词义：多取一条用来判断还有没有下一页。 */
    private suspend fun readPage(offset: Int, requested: Int): Snapshot {
        val decks = container.database.deckDao()
        val deck = decks.byId(deckId)?.takeIf { it.deletedAtUtcMillis == null }
            ?: return Snapshot(PLACEHOLDER_DECK_NAME, false, emptyList(), false, false)
        val page = decks.senseRows(deckId, requested + 1, offset, CardDirection.AUDIO_TO_MEANING.code)
        val rows = page.take(requested).map { row ->
            DeckSenseRow(
                senseId = row.sense.senseId,
                word = row.sense.word,
                pos = PartOfSpeech.fromCode(row.sense.pos),
                meaningZh = row.sense.meaningZh,
                paused = row.cardCount > 0 && row.activeCardCount == 0,
                audioEnabled = row.audioEnabled,
                cardCount = row.cardCount,
            )
        }
        return Snapshot(
            deckName = deck.name,
            deckExists = true,
            rows = rows,
            hasMore = page.size > requested,
            audioCardsEnabled = AudioFeatureGate.pronunciationEnabled && container.settings.current().audioCardsEnabled,
        )
    }

    /**
     * 关联管理：把这一条词义移出当前词库。
     *
     * 只解除关联，词义、卡片与学习进度全部保留；词义仍然可以在词义详情里重新关联回来。
     */
    fun removeFromDeck(row: DeckSenseRow) {
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { container.catalog.removeSenseFromDeck(deckId, row.senseId) }
            }
            result.onSuccess {
                _state.update { it.copy(message = "已把「${row.word}」移出本词库（词义仍然保留）") }
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(message = error.message ?: "解除关联失败") }
            }
        }
    }

    fun toggleGlobalAudioCards() {        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    container.settings.update { it.copy(audioCardsEnabled = !it.audioCardsEnabled) }
                }
            }
            result.onSuccess {
                _state.update { it.copy(message = "已更新全局听音卡开关") }
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(message = error.message ?: "更新失败") }
            }
        }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    /** 打开重命名输入框，初值是当前词库名。 */
    fun startRename() {
        val current = _state.value
        if (!current.deckExists) return
        _state.update { it.copy(showRename = true, renameInput = it.deckName) }
    }

    fun onRenameInputChange(value: String) {
        _state.update { it.copy(renameInput = value) }
    }

    fun dismissRename() {
        _state.update { it.copy(showRename = false) }
    }

    /** 确认重命名：名称只在本地校验非空，真正写入走仓库。 */
    fun confirmRename() {
        val current = _state.value
        if (!current.showRename) return
        val name = current.renameInput.trim()
        if (name.isEmpty()) {
            _state.update { it.copy(message = "词库名称不能为空") }
            return
        }
        _state.update { it.copy(showRename = false) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { container.catalog.renameDeck(deckId, name) }
            }
            result.onSuccess {
                _state.update { it.copy(message = "词库已重命名为「$name」") }
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(message = error.message ?: "重命名失败") }
            }
        }
    }

    // ---------------- 删除词库（二次确认，只解除关联） ----------------

    fun requestDeleteDeck() {
        if (!_state.value.deckExists) return
        _state.update { it.copy(pendingDeleteDeck = true) }
    }

    fun dismissDeleteDeck() {
        _state.update { it.copy(pendingDeleteDeck = false) }
    }

    fun confirmDeleteDeck() {
        if (!_state.value.pendingDeleteDeck) return
        _state.update { it.copy(pendingDeleteDeck = false) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { container.catalog.deleteDeck(deckId) }
            }
            result.onSuccess {
                _state.update { it.copy(message = "词库已删除，词义与学习记录仍然保留。", deleted = true) }
            }.onFailure { error ->
                _state.update { it.copy(message = error.message ?: "删除词库失败") }
            }
        }
    }

    private class Snapshot(
        val deckName: String,
        val deckExists: Boolean,
        val rows: List<DeckSenseRow>,
        val hasMore: Boolean,
        val audioCardsEnabled: Boolean,
    )

    companion object {
        /** 每页词义条数。 */
        private const val PAGE_SIZE = 100

        private const val PLACEHOLDER_DECK_NAME = "（词库不存在）"

        fun factory(container: AppContainer, deckId: String) = viewModelFactory {
            initializer { DeckDetailViewModel(container, deckId) }
        }
    }
}
