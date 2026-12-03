package com.mustayot.recall.data.db

import android.content.Context
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.AndroidSQLiteDriver
import kotlinx.coroutines.Dispatchers

/**
 * Recall database, version 3.
 *
 * Destructive migration is never enabled (contract §4): an unknown schema must fail loudly instead of
 * wiping the user's library.
 *
 * v3 是 R1 整改新增（发音缓存事实位、音频↔读音完整关联、恢复协议日志、下载任务队列）。
 */
@Database(
    entities = [
        LexemeEntity::class,
        SenseEntity::class,
        PronunciationEntity::class,
        SensePronunciationEntity::class,
        MediaAssetEntity::class,
        PronunciationMediaEntity::class,
        TagEntity::class,
        SenseTagEntity::class,
        DeckEntity::class,
        DeckMembershipEntity::class,
        CardEntity::class,
        MemoryStateEntity::class,
        ReviewEventEntity::class,
        UndoEventEntity::class,
        PracticeEventEntity::class,
        SessionEntity::class,
        DailyLedgerEntity::class,
        SiblingExposureEntity::class,
        ImportBatchEntity::class,
        SettingsEntity::class,
        DataGenerationEntity::class,
        RestoreJournalEntity::class,
        AudioDownloadTaskEntity::class,
    ],
    version = RecallDatabase.VERSION,
    exportSchema = true,
)
abstract class RecallDatabase : RoomDatabase() {
    abstract fun lexemeDao(): LexemeDao
    abstract fun senseDao(): SenseDao
    abstract fun pronunciationDao(): PronunciationDao
    abstract fun deckDao(): DeckDao
    abstract fun cardDao(): CardDao
    abstract fun memoryStateDao(): MemoryStateDao
    abstract fun reviewEventDao(): ReviewEventDao
    abstract fun undoEventDao(): UndoEventDao
    abstract fun practiceEventDao(): PracticeEventDao
    abstract fun sessionDao(): SessionDao
    abstract fun ledgerDao(): LedgerDao
    abstract fun siblingDao(): SiblingDao
    abstract fun importBatchDao(): ImportBatchDao
    abstract fun settingsDao(): SettingsDao
    abstract fun studyDao(): StudyDao
    abstract fun backupDao(): BackupDao
    abstract fun audioDao(): AudioDao
    abstract fun restoreJournalDao(): RestoreJournalDao
    abstract fun importDao(): ImportDao

    companion object {
        /**
         * 1 → 2: `review_events(senseId)` 索引。队列/首页查询按 sense 聚合事件，缺索引会退化成
         * O(卡数 × 事件数)（实测冷启动 191 秒 → 加索引并改写查询后 296 毫秒）。
         * 迁移只加索引，不改任何数据。
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override suspend fun migrate(connection: SQLiteConnection) {
                connection.prepare(
                    "CREATE INDEX IF NOT EXISTS index_review_events_senseId ON review_events(senseId)",
                ).step()
            }
        }

        /**
         * 2 → 3（R1 整改）：
         *  - `pronunciations.readingConfirmed/readingSource`：异音同形词的具体读音是否已确认；
         *  - `media_assets` 的缓存/来源/格式/审听事实位（R1-A 要求「来源核验 / 格式验证 / 人工审听」分离）；
         *  - `pronunciation_media.entryIndex/pronunciationIndex/matchedSpokenForm/matchReason`（R05：
         *    多读音音频不许压成以条目下标为唯一键的 Map）；
         *  - 新表 `data_generation`（库与媒体同世代）、`restore_journal`（可恢复提交协议）、
         *    `audio_download_tasks`（批量下载断点恢复）。
         *
         * 全部是加列/加表，不删除、不重写既有数据；默认值保证旧数据继续可读。
         */
        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override suspend fun migrate(connection: SQLiteConnection) {
                val statements = listOf(
                    "ALTER TABLE pronunciations ADD COLUMN readingConfirmed INTEGER NOT NULL DEFAULT 0",
                    "ALTER TABLE pronunciations ADD COLUMN readingSource TEXT",
                    "ALTER TABLE media_assets ADD COLUMN remoteUrl TEXT",
                    "ALTER TABLE media_assets ADD COLUMN cacheOrigin TEXT NOT NULL DEFAULT 'imported'",
                    "ALTER TABLE media_assets ADD COLUMN fetchedAtUtcMillis INTEGER",
                    "ALTER TABLE media_assets ADD COLUMN formatVerified INTEGER NOT NULL DEFAULT 0",
                    "ALTER TABLE media_assets ADD COLUMN formatVerifiedAtUtcMillis INTEGER",
                    "ALTER TABLE media_assets ADD COLUMN durationMs INTEGER",
                    "ALTER TABLE media_assets ADD COLUMN sampleRateHz INTEGER",
                    "ALTER TABLE media_assets ADD COLUMN channels INTEGER",
                    "ALTER TABLE media_assets ADD COLUMN accent TEXT",
                    "ALTER TABLE media_assets ADD COLUMN humanAudited INTEGER NOT NULL DEFAULT 0",
                    "ALTER TABLE media_assets ADD COLUMN auditedAtUtcMillis INTEGER",
                    "ALTER TABLE media_assets ADD COLUMN apiSource TEXT",
                    "ALTER TABLE pronunciation_media ADD COLUMN entryIndex INTEGER",
                    "ALTER TABLE pronunciation_media ADD COLUMN pronunciationIndex INTEGER",
                    "ALTER TABLE pronunciation_media ADD COLUMN matchedSpokenForm TEXT",
                    "ALTER TABLE pronunciation_media ADD COLUMN matchReason TEXT",
                    "CREATE TABLE IF NOT EXISTS `data_generation` (`id` INTEGER NOT NULL, " +
                        "`generation` INTEGER NOT NULL, `mediaGeneration` INTEGER NOT NULL, " +
                        "`committedAtUtcMillis` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                    "CREATE TABLE IF NOT EXISTS `restore_journal` (`id` TEXT NOT NULL, " +
                        "`phase` TEXT NOT NULL, `stagingDir` TEXT, `preRestoreDbPath` TEXT, " +
                        "`preRestoreMediaPath` TEXT, `startedAtUtcMillis` INTEGER NOT NULL, " +
                        "`updatedAtUtcMillis` INTEGER NOT NULL, `errorMessage` TEXT, " +
                        "`dbGeneration` INTEGER NOT NULL, `mediaGeneration` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                    "CREATE TABLE IF NOT EXISTS `audio_download_tasks` (`id` TEXT NOT NULL, " +
                        "`pronunciationId` TEXT NOT NULL, `word` TEXT NOT NULL, `remoteUrl` TEXT, " +
                        "`apiSource` TEXT, `state` TEXT NOT NULL, `attempts` INTEGER NOT NULL, " +
                        "`lastError` TEXT, `createdAtUtcMillis` INTEGER NOT NULL, " +
                        "`updatedAtUtcMillis` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                    "CREATE INDEX IF NOT EXISTS `index_audio_download_tasks_pronunciationId` " +
                        "ON `audio_download_tasks` (`pronunciationId`)",
                    "CREATE INDEX IF NOT EXISTS `index_audio_download_tasks_state` " +
                        "ON `audio_download_tasks` (`state`)",
                )
                statements.forEach { connection.prepare(it).step() }
            }
        }

        const val VERSION: Int = 3
        const val DATABASE_NAME: String = "recall.db"

        fun build(context: Context, name: String = DATABASE_NAME): RecallDatabase =
            Room.databaseBuilder<RecallDatabase>(context.applicationContext, name)
                .setDriver(AndroidSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()
    }
}
