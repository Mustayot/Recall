package com.mustayot.recall.data

import com.mustayot.recall.core.fsrs.FsrsScheduler
import com.mustayot.recall.core.time.LearningCalendar
import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SettingsEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.ZoneId

/**
 * Versioned settings.
 *
 * The device IANA zone is captured once on first install and only changes when the user edits it; a
 * trip must not silently move the learning day (contract §1).
 */
class SettingsRepository(
    private val db: RecallDatabase,
    private val timeProvider: TimeProvider,
    private val systemZoneProvider: () -> ZoneId = { ZoneId.systemDefault() },
) {
    private val dao get() = db.settingsDao()

    fun observe(): Flow<SettingsEntity> = dao.observe().map { it ?: DEFAULT }

    suspend fun current(): SettingsEntity {
        val stored = dao.current()
        if (stored != null) return stored
        val fresh = DEFAULT.copy(
            zoneId = systemZoneProvider().id,
            zoneCaptured = true,
            updatedAtUtcMillis = timeProvider.nowUtcMillis(),
        )
        dao.upsert(fresh)
        return fresh
    }

    suspend fun update(transform: (SettingsEntity) -> SettingsEntity): SettingsEntity {
        val current = current()
        val next = transform(current).copy(
            id = 1,
            updatedAtUtcMillis = timeProvider.nowUtcMillis(),
        )
        require(next.desiredRetention in MIN_RETENTION..MAX_RETENTION) {
            "目标保留率必须在 $MIN_RETENTION–$MAX_RETENTION 之间"
        }
        require(next.dailyNewSenseQuota in 0..MAX_DAILY_NEW) { "每日新词义额度必须在 0–$MAX_DAILY_NEW 之间" }
        dao.upsert(next)
        return next
    }

    suspend fun scheduler(): FsrsScheduler {
        val settings = current()
        return FsrsScheduler(desiredRetention = settings.desiredRetention.coerceIn(MIN_RETENTION, MAX_RETENTION))
    }

    suspend fun calendar(): LearningCalendar = calendar(current())

    internal fun calendar(settings: SettingsEntity): LearningCalendar {
        val zone = runCatching { ZoneId.of(settings.zoneId) }.getOrElse { ZoneId.systemDefault() }
        return LearningCalendar(zone, settings.dayBoundaryHour)
    }

    suspend fun addActiveStudyMillis(delta: Long) {
        if (delta <= 0) return
        val current = current()
        dao.upsert(current.copy(activeStudyMillis = current.activeStudyMillis + delta))
    }

    companion object {
        const val MIN_RETENTION = 0.70
        const val MAX_RETENTION = 0.99
        const val MAX_DAILY_NEW = 200

        val DEFAULT = SettingsEntity(
            id = 1,
            desiredRetention = 0.90,
            dailyNewSenseQuota = 20,
            dayBoundaryHour = 4,
            zoneId = "Asia/Shanghai",
            zoneCaptured = false,
            themeMode = "system",
            ttsAutoPlay = false,
            reminderEnabled = false,
            reminderMinuteOfDay = 20 * 60,
            audioCardsEnabled = false,
        )
    }
}
