package com.mustayot.recall.ui.stats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.stats.StatsMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

data class DirectionProgress(
    val direction: CardDirection,
    val label: String,
    val introduced: Int,
    val total: Int,
)

data class DeckProgressUi(
    val deckId: String,
    val name: String,
    val introducedSenses: Int,
    val totalSenses: Int,
    val introducedCards: Int,
    val totalCards: Int,
    val directions: List<DirectionProgress>,
)

/**
 * 未来七日到期的一天。
 *
 * @property label 完整标签（今天 / 明天 / 11 月 27 日），用于列表与文本等价说明；
 * @property shortLabel 柱状图列的极短标签（今天 / 明天 / +2…），保证大字体下也不会被挤断。
 */
data class FutureDay(val label: String, val count: Int, val shortLabel: String = label)

data class StatsUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val newSenses: Int = 0,
    val reviewedCards: Int = 0,
    val ratingTotal: Int = 0,
    val accuracyText: String = "暂无数据",
    val activeDurationText: String = "0 分钟",
    val weakCount: Int = 0,
    val futureDays: List<FutureDay> = emptyList(),
    val deckProgress: List<DeckProgressUi> = emptyList(),
    val totalSenses: Int = 0,
    val introducedSenses: Int = 0,
)

/**
 * 统计页：今日新词义、已复习不同卡片数、有效评分次数、自评正确率、活动学习时长、薄弱词义数、
 * 未来七日到期分布与各词库进度（含各方向已引入卡片数）。
 *
 * 数据全部来自 `container.stats.today()`（各方向卡片数由数据层在 SQL 里算好，
 * 界面不再做全表扫描）；正确率没有数据时显示「暂无数据」而不是 0%。
 */
class StatsViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(StatsUiState())
    val state: StateFlow<StatsUiState> = _state.asStateFlow()
    private var refreshJob: Job? = null

    fun refresh() {
        refreshJob?.cancel()
        _state.update { it.copy(error = null) }
        refreshJob = viewModelScope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    val stats = container.stats.today()
                    val calendar = container.settings.calendar()
                    val now = container.timeProvider.nowUtcMillis()
                    val today = calendar.learningDayOf(now)
                    val labels = (0..6).map { offset -> dayLabel(today.plusDays(offset.toLong()), offset) }

                    StatsSnapshot(
                        newSenses = stats.newSenses,
                        reviewedCards = stats.reviewedCards,
                        ratingTotal = stats.ratings.total,
                        accuracyText = stats.accuracyText,
                        activeDurationText = StatsMath.formatDuration(StatsMath.activeStudySeconds(stats.activeStudyMillis)),
                        weakCount = stats.weakCount,
                        futureDays = stats.futureSevenDays.mapIndexed { index, count ->
                            FutureDay(
                                label = labels[index],
                                count = count,
                                shortLabel = shortDayLabel(index),
                            )
                        },
                        deckProgress = stats.deckProgress.map { deck ->
                            DeckProgressUi(
                                deckId = deck.deckId,
                                name = deck.name,
                                introducedSenses = deck.introducedSenses,
                                totalSenses = deck.totalSenses,
                                introducedCards = deck.introducedCards,
                                totalCards = deck.totalCards,
                                // 各方向计数由数据层在 SQL 里算好，界面只按方向码取值。
                                directions = CardDirection.entries.map { direction ->
                                    DirectionProgress(
                                        direction = direction,
                                        label = directionLabel(direction),
                                        introduced = deck.introducedCardsByDirection[direction.code] ?: 0,
                                        total = deck.totalCardsByDirection[direction.code] ?: 0,
                                    )
                                },
                            )
                        },
                        totalSenses = stats.totalSenses,
                        introducedSenses = stats.introducedSenses,
                    )
                }
                _state.update {
                    it.copy(
                        loading = false,
                        error = null,
                        newSenses = snapshot.newSenses,
                        reviewedCards = snapshot.reviewedCards,
                        ratingTotal = snapshot.ratingTotal,
                        accuracyText = snapshot.accuracyText,
                        activeDurationText = snapshot.activeDurationText,
                        weakCount = snapshot.weakCount,
                        futureDays = snapshot.futureDays,
                        deckProgress = snapshot.deckProgress,
                        totalSenses = snapshot.totalSenses,
                        introducedSenses = snapshot.introducedSenses,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(loading = false, error = error.message ?: "统计读取失败") }
            }
        }
    }

    private fun dayLabel(date: LocalDate, offset: Int): String = when (offset) {
        0 -> "今天"
        1 -> "明天"
        else -> date.format(monthDayFormatter)
    }

    /** 柱状图列的极短标签：大字体下（2.0）也不会把日期挤断。 */
    private fun shortDayLabel(offset: Int): String = when (offset) {
        0 -> "今天"
        1 -> "明天"
        else -> "+$offset"
    }

    private fun directionLabel(direction: CardDirection): String = when (direction) {
        CardDirection.EN_TO_ZH -> "英译中"
        CardDirection.ZH_TO_EN -> "中译英"
        CardDirection.AUDIO_TO_MEANING -> "听音"
    }

    private class StatsSnapshot(
        val newSenses: Int,
        val reviewedCards: Int,
        val ratingTotal: Int,
        val accuracyText: String,
        val activeDurationText: String,
        val weakCount: Int,
        val futureDays: List<FutureDay>,
        val deckProgress: List<DeckProgressUi>,
        val totalSenses: Int,
        val introducedSenses: Int,
    )

    companion object {
        private val monthDayFormatter = DateTimeFormatter.ofPattern("M 月 d 日", Locale.SIMPLIFIED_CHINESE)

        fun factory(container: AppContainer) = viewModelFactory {
            initializer { StatsViewModel(container) }
        }
    }
}
