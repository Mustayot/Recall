package com.mustayot.recall.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.mustayot.recall.AppContainer
import com.mustayot.recall.data.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

/**
 * 设置总览的状态（学习 / 外观 / 发音开关 / 提醒）。
 *
 * 发音引擎检测与缓存管理在 [PronunciationViewModel]，备份与恢复在 [BackupViewModel]，
 * 各自只持有自己那部分真实状态，不把系统动作混在一个巨型状态里。
 */
data class SettingsUiState(
    val loading: Boolean = true,
    val error: String? = null,
    val themeMode: String = "system",
    val dailyNewSenseQuota: Int = 20,
    val desiredRetention: Double = 0.90,
    val zoneId: String = "",
    val zoneInput: String = "",
    val zoneError: String? = null,
    val reminderEnabled: Boolean = false,
    val reminderMinuteOfDay: Int = 20 * 60,
    val ttsAutoPlay: Boolean = false,
    val audioCardsEnabled: Boolean = false,
    val message: String? = null,
) {
    val reminderLabel: String
        get() = "%02d:%02d".format(reminderMinuteOfDay / 60, reminderMinuteOfDay % 60)

    val themeLabel: String
        get() = when (themeMode) {
            "light" -> "浅色"
            "dark" -> "深色"
            else -> "跟随系统"
        }

    val reminderSummary: String
        get() = if (reminderEnabled) "已开启 · 每天 $reminderLabel" else "已关闭"
}

/**
 * 设置总览：每日新词义额度、目标保留率、学习时区、主题、听音卡与自动播放开关、每日提醒。
 *
 * 全部写入走 `SettingsRepository`；提醒开启时同步重排 WorkManager 任务。主题改动由
 * `RecallApp` 观察同一条设置流即时应用，不需要重启（恢复备份除外）。
 */
class SettingsViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { container.settings.current() }
            }
            result.onSuccess { row ->
                _state.update {
                    it.copy(
                        loading = false,
                        error = null,
                        themeMode = row.themeMode,
                        dailyNewSenseQuota = row.dailyNewSenseQuota,
                        desiredRetention = row.desiredRetention,
                        zoneId = row.zoneId,
                        zoneInput = it.zoneInput.ifBlank { row.zoneId },
                        reminderEnabled = row.reminderEnabled,
                        reminderMinuteOfDay = row.reminderMinuteOfDay,
                        ttsAutoPlay = row.ttsAutoPlay,
                        audioCardsEnabled = row.audioCardsEnabled,
                    )
                }
            }.onFailure { error ->
                _state.update { it.copy(loading = false, error = error.message ?: "设置读取失败") }
            }
        }
    }

    fun setTheme(mode: String) {
        update { it.copy(themeMode = mode) }
    }

    /** 拖动时只改本地显示值，松手才写库（避免每次移动都写一次设置）。 */
    fun previewDailyQuota(value: Int) {
        _state.update { it.copy(dailyNewSenseQuota = value.coerceIn(0, SettingsRepository.MAX_DAILY_NEW)) }
    }

    fun persistDailyQuota() {
        val value = _state.value.dailyNewSenseQuota
        update { it.copy(dailyNewSenseQuota = value) }
    }

    fun previewRetention(value: Double) {
        _state.update {
            it.copy(
                desiredRetention = value.coerceIn(SettingsRepository.MIN_RETENTION, SettingsRepository.MAX_RETENTION),
            )
        }
    }

    fun persistRetention() {
        val value = _state.value.desiredRetention
        update { it.copy(desiredRetention = value) }
    }

    fun previewReminderMinute(minuteOfDay: Int) {
        _state.update { it.copy(reminderMinuteOfDay = minuteOfDay.coerceIn(0, 24 * 60 - 1)) }
    }

    /** 提醒时间松手后写库；已经开启提醒时同步重排后台任务。 */
    fun persistReminderMinute() {
        val minute = _state.value.reminderMinuteOfDay
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    container.settings.update { it.copy(reminderMinuteOfDay = minute) }
                }
            }
            result.onSuccess { row ->
                if (row.reminderEnabled) {
                    runCatching { container.reminders.schedule(row.reminderMinuteOfDay) }
                }
                _state.update { it.copy(reminderMinuteOfDay = row.reminderMinuteOfDay) }
            }
        }
    }

    fun onZoneInputChange(value: String) {
        _state.update { it.copy(zoneInput = value, zoneError = null) }
    }

    fun saveZone() {
        val input = _state.value.zoneInput.trim()
        val parsed = runCatching { ZoneId.of(input) }.getOrNull()
        if (parsed == null) {
            _state.update { it.copy(zoneInput = input, zoneError = "不是合法的 IANA 时区，例如 Asia/Shanghai") }
            return
        }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    container.settings.update { it.copy(zoneId = parsed.id, zoneCaptured = true) }
                }
            }
            result.onSuccess {
                _state.update {
                    it.copy(zoneId = parsed.id, zoneInput = parsed.id, zoneError = null, message = "学习时区已保存为 ${parsed.id}")
                }
            }.onFailure { error ->
                _state.update { it.copy(zoneError = error.message ?: "时区保存失败") }
            }
        }
    }

    /** @return true 表示开启提醒，调用方需要申请通知权限（Android 13+）。 */
    fun setReminderEnabled(enabled: Boolean): Boolean {
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    container.settings.update { it.copy(reminderEnabled = enabled) }
                }
            }
            result.onSuccess { row ->
                if (row.reminderEnabled) {
                    runCatching { container.reminders.schedule(row.reminderMinuteOfDay) }
                } else {
                    runCatching { container.reminders.cancel() }
                }
                _state.update {
                    it.copy(
                        reminderEnabled = row.reminderEnabled,
                        reminderMinuteOfDay = row.reminderMinuteOfDay,
                        message = if (row.reminderEnabled) {
                            "每天 ${"%02d:%02d".format(row.reminderMinuteOfDay / 60, row.reminderMinuteOfDay % 60)} 提醒一次（系统可能延后）"
                        } else {
                            "已关闭每日提醒"
                        },
                    )
                }
            }.onFailure { error ->
                _state.update { it.copy(message = error.message ?: "提醒设置失败") }
            }
        }
        return enabled
    }

    fun setTtsAutoPlay(enabled: Boolean) {
        update { it.copy(ttsAutoPlay = enabled) }
    }

    fun setAudioCardsEnabled(enabled: Boolean) {
        update { it.copy(audioCardsEnabled = enabled) }
    }

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    private fun update(transform: (com.mustayot.recall.data.db.SettingsEntity) -> com.mustayot.recall.data.db.SettingsEntity) {
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { container.settings.update(transform) }
            }
            result.onSuccess { row ->
                _state.update {
                    it.copy(
                        themeMode = row.themeMode,
                        dailyNewSenseQuota = row.dailyNewSenseQuota,
                        desiredRetention = row.desiredRetention,
                        zoneId = row.zoneId,
                        ttsAutoPlay = row.ttsAutoPlay,
                        audioCardsEnabled = row.audioCardsEnabled,
                    )
                }
            }.onFailure { error ->
                _state.update { it.copy(message = error.message ?: "保存失败") }
            }
        }
    }

    companion object {
        /** 真实许可证清单：全部来自实际使用的依赖，不写没有用到的库。 */
        val LICENSES: List<String> = listOf(
            "Android Gradle Plugin —— Apache License 2.0",
            "Kotlin / Kotlin 标准库 —— Apache License 2.0",
            "Jetpack Compose（BOM、Material 3、Foundation）—— Apache License 2.0",
            "AndroidX Room 3 / SQLite —— Apache License 2.0",
            "AndroidX WorkManager、Lifecycle、Navigation —— Apache License 2.0",
            "kotlinx.coroutines / kotlinx.serialization —— Apache License 2.0",
            "Py-FSRS 6.3.3（FSRS-6 调度参考实现，MIT License，Copyright (c) 2022 Open Spaced Repetition）" +
                "—— 本项目按其 MIT 许可移植了必要部分，保留版权声明",
            "yalexaner/fsrs-kt 作为候选实现经过比对评估（MIT License）",
            "发音音频来源：Wikimedia Commons（MediaWiki API）与 Free Dictionary API —— 元数据（作者、" +
                "许可证、来源页）随音频一起保存；仅通过 HTTPS 获取当前需要的音频，不上传任何学习记录",
            "Android 系统文字转语音（TextToSpeech）—— 仅作为可选后备，不构成发音模块的发布前置条件",
            "本应用不申请任何账号与第三方统计/广告服务；联网仅用于发音音频的按需获取",
        )

        fun factory(container: AppContainer) = viewModelFactory {
            initializer { SettingsViewModel(container) }
        }
    }
}
