package com.mustayot.recall.ui.home

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.ui.IntervalFormatter
import com.mustayot.recall.ui.common.studyDayLabel
import com.mustayot.recall.ui.common.zoneOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 可选词库（首页「新词范围」选择器）。 */
data class DeckOption(
    val id: String,
    val name: String,
    val senseCount: Int,
)

data class HomeUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val dayLabel: String = "",
    val dueReviews: Int = 0,
    val dueLearning: Int = 0,
    val newSensesAvailable: Int = 0,
    val newQuotaRemaining: Int = 0,
    val introducedToday: Int = 0,
    val weakCount: Int = 0,
    val totalSenses: Int = 0,
    val hasAnySense: Boolean = false,
    val nextAvailableLabel: String? = null,
    val decks: List<DeckOption> = emptyList(),
    /** 空集合表示「全部词库」，与仓库的约定一致。 */
    val selectedDeckIds: Set<String> = emptySet(),
    val hasResume: Boolean = false,
    val resumeMode: StudyMode? = null,
) {
    val dueTotal: Int get() = dueReviews + dueLearning
    val selectionLabel: String
        get() = if (selectedDeckIds.isEmpty()) {
            "全部词库"
        } else {
            "已选 ${selectedDeckIds.size} 个词库"
        }
}

/**
 * 首页状态：今日指标、会话能否继续、新词范围（多词库选择，记住上次选择）。
 *
 * 所有数值来自 `container.study.homeMetrics()` 与 `container.study.resumeSession()`，不使用任何演示数字。
 */
class HomeViewModel(private val container: AppContainer) : ViewModel() {

    private val prefs = container.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(HomeUiState(selectedDeckIds = loadSelection()))
    val state: StateFlow<HomeUiState> = _state.asStateFlow()
    private var refreshJob: Job? = null

    fun refresh() {
        refresh(showLoading = false)
    }

    private fun refresh(showLoading: Boolean) {
        refreshJob?.cancel()
        val requestedSelection = _state.value.selectedDeckIds
        _state.update { it.copy(loading = it.loading || showLoading, error = null) }
        refreshJob = viewModelScope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    val settingsRow = container.settings.current()
                    val zone = zoneOf(settingsRow.zoneId)
                    val now = container.timeProvider.nowUtcMillis()
                    val decks = container.catalog.deckBreakdown().map { (deck, count) ->
                        DeckOption(id = deck.id, name = deck.name, senseCount = count)
                    }
                    val existing = decks.map { it.id }.toSet()
                    val selection = requestedSelection.intersect(existing)
                    val metrics = container.study.homeMetrics(selection)
                    val resume = container.study.resumeSession(selection)
                    HomeSnapshot(
                        dayLabel = studyDayLabel(now, zone),
                        metrics = metrics,
                        resume = resume,
                        nextLabel = metrics.nextAvailableUtcMillis?.let {
                            IntervalFormatter.dueLabel(now, it, zone)
                        },
                        decks = decks,
                        selection = selection,
                    )
                }
                if (snapshot.selection != requestedSelection) persistSelection(snapshot.selection)
                _state.update {
                    it.copy(
                        loading = false,
                        error = null,
                        dayLabel = snapshot.dayLabel,
                        dueReviews = snapshot.metrics.dueReviews,
                        dueLearning = snapshot.metrics.dueLearning,
                        newSensesAvailable = snapshot.metrics.newSensesAvailable,
                        newQuotaRemaining = snapshot.metrics.newQuotaRemaining,
                        introducedToday = snapshot.metrics.introducedToday,
                        weakCount = snapshot.metrics.weakCount,
                        totalSenses = snapshot.metrics.totalSenses,
                        hasAnySense = snapshot.metrics.hasAnySense,
                        nextAvailableLabel = snapshot.nextLabel,
                        decks = snapshot.decks,
                        selectedDeckIds = snapshot.selection,
                        hasResume = snapshot.resume?.presentation != null,
                        resumeMode = snapshot.resume?.mode,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.update {
                    it.copy(loading = false, error = error.message ?: "首页数据读取失败")
                }
            }
        }
    }

    fun toggleDeck(deckId: String) {
        _state.update {
            val next = if (deckId in it.selectedDeckIds) it.selectedDeckIds - deckId else it.selectedDeckIds + deckId
            it.copy(selectedDeckIds = next)
        }
        persistSelection(_state.value.selectedDeckIds)
        refresh(showLoading = true)
    }

    fun selectAllDecks() {
        _state.update { it.copy(selectedDeckIds = emptySet()) }
        persistSelection(emptySet())
        refresh(showLoading = true)
    }

    private fun loadSelection(): Set<String> =
        prefs.getStringSet(KEY_SELECTED_DECKS, emptySet())?.toSet().orEmpty()

    private fun persistSelection(ids: Set<String>) {
        prefs.edit().putStringSet(KEY_SELECTED_DECKS, ids).apply()
    }

    private class HomeSnapshot(
        val dayLabel: String,
        val metrics: com.mustayot.recall.data.StudyRepository.HomeMetrics,
        val resume: com.mustayot.recall.data.SessionStart?,
        val nextLabel: String?,
        val decks: List<DeckOption>,
        val selection: Set<String>,
    )

    companion object {
        // Previous ZIP formats store the source decks on the session, not in preferences.
        internal suspend fun restoreSelection(container: AppContainer) {
            val session = container.database.sessionDao().activeFormal()
            val ids = session?.let { com.mustayot.recall.data.JsonCodec.decodeStrings(it.deckIdsJson).toSet() }
            container.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY_SELECTED_DECKS, ids).apply()
        }

        private const val PREFS_NAME = "recall.ui_prefs"
        private const val KEY_SELECTED_DECKS = "home.selected_deck_ids"

        fun factory(container: AppContainer) = viewModelFactory {
            initializer { HomeViewModel(container) }
        }
    }
}
