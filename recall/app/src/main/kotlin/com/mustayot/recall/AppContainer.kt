package com.mustayot.recall

import android.content.Context
import com.mustayot.recall.core.time.SystemTimeProvider
import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.CatalogRepository
import com.mustayot.recall.data.ImportRepository
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.SettingsRepository
import com.mustayot.recall.data.StatsRepository
import com.mustayot.recall.data.StudyRepository
import com.mustayot.recall.data.backup.BackupRepository
import com.mustayot.recall.data.backup.RecoveryOutcome
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.notification.NetworkResumeScheduler
import com.mustayot.recall.notification.ReminderScheduler
import com.mustayot.recall.pronunciation.AudioPlayer
import com.mustayot.recall.pronunciation.PronunciationFactsProvider
import com.mustayot.recall.pronunciation.PronunciationResolver
import com.mustayot.recall.pronunciation.TtsManager
import com.mustayot.recall.pronunciation.cache.AudioCacheRepository
import com.mustayot.recall.pronunciation.service.DbPronunciationFactsProvider
import com.mustayot.recall.pronunciation.service.PronunciationService
import java.io.File

/**
 * Manual dependency container (no DI framework: the contract forbids new frameworks).
 *
 * Every repository holds a reference to one database instance. A restore replaces the database file,
 * so [rebuildAfterRestore] closes the old instance and recreates the whole graph (含发音事实来源与
 * 发音服务——R1 整改后发音判定也依赖 `MediaStore` 与数据库，漏重建就会拿到已经失效的旧实例）。
 * The UI must either be recreated (process restart) or re-read the container afterwards.
 *
 * R1 整改补充：
 *  - [recoverOnStart] 是启动时的恢复入口（R01），必须在**第一次数据库访问之前**调用，幂等；
 *  - [pronunciationFacts] 是 R04 要求的唯一发音事实来源，队列、评分事务与 UI 共用。
 */
class AppContainer(val context: Context) {
    val timeProvider: TimeProvider = SystemTimeProvider
    val baseDir: File = context.filesDir
    val tts = TtsManager(context)
    internal val autoBackups = com.mustayot.recall.data.backup.AutoBackups(context)
    val reminders = ReminderScheduler(context)
    val networkResume = NetworkResumeScheduler(context)

    @Volatile
    var database: RecallDatabase = RecallDatabase.build(context)
        private set

    @Volatile
    var settings: SettingsRepository = SettingsRepository(database, timeProvider)
        private set

    @Volatile
    var catalog: CatalogRepository = CatalogRepository(database, timeProvider)
        private set

    @Volatile
    var media: MediaStore = MediaStore(baseDir, database, timeProvider)
        private set

    /** R04：唯一的发音事实来源（队列/评分/UI 共用）；实现见发音单元。 */
    @Volatile
    var pronunciationFacts: PronunciationFactsProvider = buildFactsProvider()
        private set

    @Volatile
    var study: StudyRepository = StudyRepository(
        database,
        settings,
        timeProvider,
        pronunciationFacts = pronunciationFacts,
    )
        private set

    @Volatile
    var stats: StatsRepository = StatsRepository(database, settings, timeProvider)
        private set

    @Volatile
    var imports: ImportRepository = ImportRepository(database, catalog, media, timeProvider)
        private set

    @Volatile
    var audioPlayer: AudioPlayer = AudioPlayer(media, tts)
        private set

    /** 旧接口，保留给尚未迁移的调用点；新代码请用 [pronunciationService]。 */
    @Volatile
    var pronunciation: PronunciationResolver = PronunciationResolver(media)
        private set

    /** R1-A：在线获取 + 本地持久缓存（生产装配：Commons + Free Dictionary + Android 解码探针）。 */
    @Volatile
    var audioCache: AudioCacheRepository = AudioCacheRepository.production(database, media)
        private set

    @Volatile
    var pronunciationService: PronunciationService = PronunciationService(
        database,
        media,
        pronunciationFacts,
        audioCache,
        audioPlayer,
        tts,
    )
        private set

    @Volatile
    var backup: BackupRepository = buildBackupRepository()
        private set

    private fun buildFactsProvider(): PronunciationFactsProvider =
        DbPronunciationFactsProvider(database, media) { tts.verifiedVoice() }

    private fun buildBackupRepository(): BackupRepository = BackupRepository(
        databaseProvider = { database },
        mediaStore = media,
        timeProvider = timeProvider,
        dbFile = databaseFile(),
        baseDir = baseDir,
        appVersionName = BuildConfig.VERSION_NAME,
        appVersionCode = BuildConfig.VERSION_CODE,
    )

    /** Closes the current database instance and opens a fresh one. */
    @Synchronized
    fun reopenDatabase() {
        runCatching { database.close() }
        database = RecallDatabase.build(context)
    }

    /** Full rebuild after a restore: new database instance plus every repository bound to it. */
    @Synchronized
    fun rebuildAfterRestore() {
        runCatching { database.close() }
        database = RecallDatabase.build(context)
        settings = SettingsRepository(database, timeProvider)
        catalog = CatalogRepository(database, timeProvider)
        media = MediaStore(baseDir, database, timeProvider)
        pronunciationFacts = buildFactsProvider()
        study = StudyRepository(
            database,
            settings,
            timeProvider,
            pronunciationFacts = pronunciationFacts,
        )
        stats = StatsRepository(database, settings, timeProvider)
        imports = ImportRepository(database, catalog, media, timeProvider)
        audioPlayer = AudioPlayer(media, tts)
        pronunciation = PronunciationResolver(media)
        audioCache = AudioCacheRepository.production(database, media)
        pronunciationService = PronunciationService(
            database,
            media,
            pronunciationFacts,
            audioCache,
            audioPlayer,
            tts,
        )
        backup = buildBackupRepository()
    }

    /**
     * R01/R2-01：启动恢复屏障。
     *
     * 恢复完成前，UI、通知、下载任务都**不得**访问数据库。在互斥锁内更新启动状态：
     *  - `Pending`：恢复尚未跑完（任何数据库访问都该 await）；
     *  - `Ready`：恢复已结束且可以正常读写；
     *  - `Blocked`：恢复无法安全完成（例如 `Indeterminate`/`Failed`），此时**保留现场并禁止正常写入**，
     *    只允许用户在界面上看到明确提示，不许静默放行。
     */
    sealed interface RecoveryGate {
        data object Pending : RecoveryGate
        data class Ready(val outcome: RecoveryOutcome) : RecoveryGate
        data class Blocked(val outcome: RecoveryOutcome, val reason: String, val retryCatalog: Boolean = false) : RecoveryGate
    }

    private val recoveryMutex = kotlinx.coroutines.sync.Mutex()

    @Volatile
    var gate: RecoveryGate = RecoveryGate.Pending
        private set

    private suspend fun prepareCatalog(outcome: RecoveryOutcome): RecoveryGate = try {
        com.mustayot.recall.data.BuiltinCatalog(context, database).prepare()
        RecoveryGate.Ready(outcome)
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (error: Exception) {
        android.util.Log.e("Recall", "词库初始化失败", error)
        RecoveryGate.Blocked(outcome, "请检查设备剩余空间，然后重试。已有学习记录已保留。", retryCatalog = true)
    }

    /** 是否禁止写入（恢复无法安全完成时为 true；UI 应据此阻断评分/导入/恢复等写操作）。 */
    val writesBlocked: Boolean
        get() = gate is RecoveryGate.Blocked

    /**
     * 跑一次启动恢复并把结果落到闸门上（幂等、单飞）。必须在第一次数据库访问之前调用。
     */
    suspend fun ensureRecovered(retryCatalog: Boolean = false): RecoveryGate {
        recoveryMutex.lock()
        try {
            val current = gate
            if (current is RecoveryGate.Blocked && current.retryCatalog && retryCatalog) {
                return prepareCatalog(current.outcome).also { gate = it }
            }
            if (current !is RecoveryGate.Pending) return current
            val resolved: RecoveryGate = try {
                // R2-01：走备份单元的单飞恢复入口。判据来自**返回值**，而不是 `backup.recoveryState()`：
                // 恢复过程中 `openLiveDatabase` 会 `rebuildAfterRestore()` 重建容器（含新的 BackupRepository），
                // 事后读 `backup.recoveryState()` 读到的会是新实例的"尚未执行"初始态。
                val outcome = backup.awaitRecovery {
                    rebuildAfterRestore()
                    database
                }
                when (outcome) {
                    is com.mustayot.recall.data.backup.RecoveryOutcome.Indeterminate ->
                        RecoveryGate.Blocked(outcome, outcome.detail)
                    else -> prepareCatalog(outcome)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                RecoveryGate.Blocked(
                    RecoveryOutcome.None,
                    "启动恢复异常：${error.message ?: error::class.simpleName}",
                )
            }
            gate = resolved
            return resolved
        } finally {
            recoveryMutex.unlock()
        }
    }

    /**
     * 等待恢复闸门放行。返回当前容器实例；`Blocked` 时抛出 [DatabaseBlockedException]，
     * 调用方必须把它当成「不可写」处理，而不是吞掉。
     */
    suspend fun awaitDatabaseReady(): RecallDatabase {
        val resolved = if (gate is RecoveryGate.Pending) {
            ensureRecovered()
        } else {
            gate
        }
        return when (resolved) {
            is RecoveryGate.Ready -> database
            is RecoveryGate.Blocked -> throw DatabaseBlockedException(resolved.reason, resolved.outcome)
            RecoveryGate.Pending -> throw DatabaseBlockedException("恢复尚未完成", null)
        }
    }

    /** 恢复被阻断时抛出的异常（UI/通知/下载都必须显式处理）。 */
    class DatabaseBlockedException(
        override val message: String,
        val outcome: RecoveryOutcome?,
    ) : IllegalStateException(message)

    /**
     * R01：启动时的恢复入口。必须在第一次数据库访问之前调用；重复调用安全。
     *
     * @return 恢复结论。`Indeterminate` 表示无法安全判断（例如 SWAPPING 却找不到 pre-restore 副本），
     *         此时**保留现场**由 UI 明确告知用户，不许假装成功。
     */
    suspend fun recoverOnStart(): RecoveryOutcome =
        backup.recoverIfNeeded {
            rebuildAfterRestore()
            database
        }

    fun databaseFile(): File = context.getDatabasePath(RecallDatabase.DATABASE_NAME)
}
