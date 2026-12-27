package com.mustayot.recall.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.data.BuiltinCatalog
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.data.db.CatalogSenseRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class LibraryDeckRow(
    val id: String,
    val name: String,
    val senseCount: Int,
    val dueCount: Int,
    val builtin: String? = null,
)

data class LibrarySenseRow(
    val senseId: String,
    val word: String,
    val pos: PartOfSpeech,
    val meaningZh: String,
    val deckNames: List<String>,
)

data class LibraryUiState(
    val loading: Boolean = true,
    val searching: Boolean = false,
    val available: List<String> = emptyList(),
    val installing: Boolean = false,
    val error: String? = null,
    val query: String = "",
    val decks: List<LibraryDeckRow> = emptyList(),
    /** 搜索命中或「未分类」清单；没有查询也没有打开未分类时为空。 */
    val senses: List<LibrarySenseRow> = emptyList(),
    /** 不属于任何词库的词义数量（真实集合差集，不是「总数 − 各词库之和」）。 */
    val uncategorizedCount: Int = 0,
    /** 回收站里的词义数量。 */
    val trashCount: Int = 0,
    /** 是否正在看「未分类词义」清单。 */
    val filterUncategorized: Boolean = false,
    val message: String? = null,
    val showCreateDeck: Boolean = false,
    val creatingDeck: Boolean = false,
    val createDeckError: String? = null,
) {
    /** 列表小标题：搜索优先，其次未分类，否则直接展示词库。 */
    val senseListTitle: String
        get() = when {
            query.isNotBlank() -> "搜索结果"
            filterUncategorized -> "未分类词义"
            else -> ""
        }
}

/**
 * 词库页（V1.1 重绘）：搜索、导入/新建入口、真实词义数/待复习数、未分类词义、回收站入口。
 *
 * 数据来源全部是既有仓储：
 *  - 词库与计数：`StudyRepository.observeDeckStats()`（真实词义数 + 真实待复习数）；
 *  - 词义搜索、未分类与回收站计数：数据库按需返回列表字段与计数。
 *
 * 界面不做任何演示数字：没有数据时列表为空状态，计数为真实 0。
 */
class LibraryViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    private var statsJob: Job? = null
    private var countsJob: Job? = null
    private var senseJob: Job? = null

    init {
        refresh()
    }

    /** 词库列表 + 每个词库的真实词义数/待复习数。 */
    fun enableBuiltin(name: String) {
        if (_state.value.installing) return
        _state.update { it.copy(installing = true) }
        viewModelScope.launch {
            try {
                BuiltinCatalog(container.context, container.database).enable(name)
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(message = "词库启用失败，请重试") }
            } finally {
                _state.update { it.copy(installing = false) }
            }
        }
    }

    private fun observeDecks() {
        statsJob?.cancel()
        statsJob = viewModelScope.launch {
            val installed = BuiltinCatalog(container.context, container.database).installed()
            container.study.observeDeckStats().catch { emit(emptyList()) }.collect { rows ->
                _state.update { current ->
                    current.copy(
                        loading = false,
                        available = BuiltinCatalog.legacy.keys.filterNot { it in installed.values },
                        decks = rows.map {
                            LibraryDeckRow(
                                id = it.deckId,
                                name = it.deckName,
                                senseCount = it.senseCount,
                                dueCount = it.dueCount,
                                builtin = installed[it.deckId],
                            )
                        },
                    )
                }
            }
        }
    }

    /** 未分类与回收站计数（一次 IO 里把成员关系算完）。 */
    private fun refreshCounts() {
        countsJob?.cancel()
        countsJob = viewModelScope.launch {
            val counts = withContext(Dispatchers.IO) {
                val senses = container.database.senseDao()
                try {
                    senses.countUncategorized() to senses.countTrash()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@withContext null
                }
            }
            if (counts != null) {
                _state.update { it.copy(uncategorizedCount = counts.first, trashCount = counts.second) }
            }
        }
    }

    fun onQueryChange(query: String) {
        val previous = _state.value.query
        _state.update { it.copy(query = query) }
        if (previous.trim() != query.trim()) reloadSenses(debounce = true)
    }

    /** 打开/收起「未分类词义」清单（只切视图，不改数据）。 */
    fun toggleUncategorized() {
        val next = !_state.value.filterUncategorized
        _state.update { it.copy(filterUncategorized = next, query = "") }
        reloadSenses()
    }

    /** 从导入页 / 编辑页返回时调用：刷新计数并重新跑当前查询。 */
    fun refresh() {
        observeDecks() // 到期数查询使用当前时间，页面重新可见时更新查询的时间参数。
        refreshCounts()
        reloadSenses()
    }

    private fun reloadSenses(debounce: Boolean = false) {
        senseJob?.cancel()
        val current = _state.value
        val query = current.query.trim()
        val uncategorized = current.filterUncategorized
        if (query.isBlank() && !uncategorized) {
            _state.update { it.copy(senses = emptyList(), searching = false, error = null) }
            return
        }
        _state.update { it.copy(searching = true, error = null, senses = emptyList()) }
        senseJob = viewModelScope.launch {
            if (debounce && query.isNotEmpty()) delay(160)
            try {
                val rows = withContext(Dispatchers.IO) {
                    if (query.isNotEmpty()) {
                        readMatching(query)
                    } else {
                        container.database.senseDao().uncategorizedRows(SENSE_PAGE_LIMIT).map { it.toRow() }
                    }
                }
                _state.update { it.copy(searching = false, error = null, senses = rows) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(searching = false, error = error.message ?: "词义读取失败") }
            }
        }
    }

    private suspend fun readMatching(query: String): List<LibrarySenseRow> {
        val database = container.database
        val rows = database.senseDao().searchRows("%$query%", SENSE_PAGE_LIMIT)
        if (rows.isEmpty()) return emptyList()
        val names = database.deckDao().activeDeckNamesForSenses(rows.map { it.senseId })
            .groupBy({ it.senseId }, { it.deckName })
        return rows.map { it.toRow(names[it.senseId].orEmpty()) }
    }

    private fun CatalogSenseRow.toRow(deckNames: List<String> = emptyList()) = LibrarySenseRow(
        senseId = senseId,
        word = word,
        pos = runCatching { PartOfSpeech.fromCode(pos) }.getOrDefault(PartOfSpeech.OTHER),
        meaningZh = meaningZh,
        deckNames = deckNames,
    )

    fun showCreateDeck() {
        _state.update { it.copy(showCreateDeck = true, createDeckError = null) }
    }

    fun dismissCreateDeck() {
        _state.update { it.copy(showCreateDeck = false) }
    }

    /** 新建词库：名称只做非空校验，真正写入走 `CatalogRepository.createDeck`。 */
    fun createDeck(name: String) {
        if (_state.value.creatingDeck) return
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            _state.update { it.copy(createDeckError = "词库名称不能为空") }
            return
        }
        _state.update { it.copy(creatingDeck = true, createDeckError = null) }
        viewModelScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { container.catalog.createDeck(trimmed) } }
            result.onSuccess {
                _state.update { it.copy(showCreateDeck = false, creatingDeck = false, message = "已新建词库「$trimmed」") }
                refreshCounts()
            }.onFailure { error ->
                _state.update { it.copy(creatingDeck = false, createDeckError = error.message ?: "新建词库失败") }
            }
        }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    fun retry() {
        refresh()
    }

    companion object {
        internal const val SENSE_PAGE_LIMIT = 100

        fun factory(container: AppContainer) = viewModelFactory {
            initializer { LibraryViewModel(container) }
        }
    }
}
