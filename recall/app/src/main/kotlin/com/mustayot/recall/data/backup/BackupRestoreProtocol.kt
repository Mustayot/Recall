package com.mustayot.recall.data.backup

import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import com.mustayot.recall.core.backup.ArchiveValidation
import com.mustayot.recall.core.backup.BackupArchiveValidator
import com.mustayot.recall.core.backup.BackupLimits
import com.mustayot.recall.core.backup.BackupRejectReason
import com.mustayot.recall.core.backup.BackupRejection
import com.mustayot.recall.core.backup.JournalWriteException
import com.mustayot.recall.core.backup.RestoreJournalHistory
import com.mustayot.recall.core.backup.RestoreJournalRecord
import com.mustayot.recall.core.backup.RestoreJournalStore
import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.DataGenerationEntity
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 恢复日志阶段（与契约 R2-01 一致，字符串值与 core 的 RestoreJournalPhase 相同）。 */
object RestorePhase {
    const val STAGING = "STAGING"
    const val STAGED = "STAGED"
    const val SWAPPING = "SWAPPING"
    const val SWAPPED = "SWAPPED"
    const val FAILED = "FAILED"
}

/** 故障注入点（测试用；生产传 null）。 */
object RestoreFaultPoint {
    const val BEFORE_SWAP = "before-swap"
    const val AFTER_DB_SWAP = "after-db-swap"
    const val AFTER_SWAP = "after-swap"
}

/**
 * 文件系统操作接缝（R2-01 的「rename 失败」崩溃窗口要能被真实触发）。
 *
 * 默认实现就是真实现（rename 失败退化为复制+删除）；测试可以传入一个 `move` 恒返回 false
 * 的实现来模拟「目标被占 / 跨盘 / 同名已存在」。
 */
interface RestoreFileOps {
    /** 把 [source] 移到 [target]（覆盖）。返回 false 表示失败且**没有**改动目标。 */
    fun move(source: File, target: File): Boolean

    /** 复制单个文件。 */
    fun copyFile(source: File, target: File)
}

object DefaultRestoreFileOps : RestoreFileOps {
    override fun move(source: File, target: File): Boolean {
        if (!source.exists()) return true
        target.parentFile?.mkdirs()
        if (target.exists()) target.deleteRecursively()
        if (source.renameTo(target)) return true
        return try {
            if (source.isDirectory) {
                source.copyRecursively(target, overwrite = true)
            } else {
                source.copyTo(target, overwrite = true)
            }
            source.deleteRecursively()
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun copyFile(source: File, target: File) {
        target.parentFile?.mkdirs()
        source.copyTo(target, overwrite = true)
    }
}

/**
 * 一次恢复请求。
 *
 * [openScratchDatabase] / [openLiveDatabase] 必须由持有 `Context` 的层提供（`AppContainer`、UI）：
 * 临时库要建在应用的 databases 目录里（与活库同一文件系统，才能原子 rename），活库在换文件前后
 * 需要关闭 / 重新打开。
 */
class RestoreRequest(
    /** 按库文件名打开一个**新的**临时库（会被创建在应用 databases 目录下）。 */
    val openScratchDatabase: (String) -> RecallDatabase,
    /** 交换完成后重新打开活库（例如 `{ container.rebuildAfterRestore(); container.database }`）。 */
    val openLiveDatabase: () -> RecallDatabase,
    /** 测试钩子：在指定阶段抛异常，用于验证回滚。生产传 null。 */
    val faultInjector: ((String) -> Unit)? = null,
    /** 目标磁盘可用字节（生产用 `File.usableSpace`）。 */
    val availableBytes: (File) -> Long = { it.usableSpace },
    /** 空间余量比例：需求 = (媒体总字节 + 库字节) × (1 + 比例)。 */
    val freeSpaceMarginRatio: Double = 0.10,
    /** 成功时是否保留 pre-restore 副本（默认删；测试可留着断言内容）。 */
    val keepPreRestore: Boolean = false,
    /** 测试钩子：固定暂存目录（默认 `files/restore-staging-<uuid>/`）。 */
    val stagingDirOverride: File? = null,
    /** 文件操作接缝（R2-01：rename 失败窗口）。 */
    val fileOps: RestoreFileOps = DefaultRestoreFileOps,
)

/** 恢复时流式装载 `data.json` 的实测统计（R2-04 证据）。 */
data class RestoreLoadStats(
    val rowCounts: Map<String, Int>,
    val maxBatchRows: Int,
    val maxElementChars: Int,
    val elementCount: Int,
    val settingsLoaded: Boolean,
) {
    val totalRows: Int get() = rowCounts.values.sum()
}

/** 恢复结果。 */
sealed interface RestoreOutcome {
    data class Committed(
        val journalId: String,
        val diff: RestoreDiff,
        val generation: Long,
        val preRestoreDbPath: String?,
        val loadStats: RestoreLoadStats? = null,
    ) : RestoreOutcome {
        /** 恢复前后是否真的不一样（`false` 只可能在内容确实相同时出现）。 */
        val changed: Boolean get() = diff.changed
    }

    /** 校验阶段就失败：**没有动过任何现有数据**。 */
    data class Rejected(val rejection: BackupRejection) : RestoreOutcome

    /** 空间不足：**没有动过任何现有数据**，也未留下暂存残留。 */
    data class InsufficientSpace(val requiredBytes: Long, val availableBytes: Long) : RestoreOutcome

    /**
     * journal 写不进去（磁盘满 / 目录被占 / 权限）：恢复**根本没有开始**，一个文件都没动。
     *
     * 刻意继承 [Failed] 而不是与它并列：已有调用方的 `when` 里 `is Failed` 已经覆盖它，
     * 不需要为了这个新增分支去改 UI；同时调用方仍可用 `is JournalUnavailable` 精确识别。
     */
    class JournalUnavailable(
        val detail: String,
        journalId: String?,
    ) : Failed(journalId ?: "", "journal 写入失败：$detail")

    /** 提交阶段异常但已成功回滚到 pre-restore 状态。 */
    data class RolledBack(
        val journalId: String,
        val cause: String,
        val diff: RestoreDiff?,
    ) : RestoreOutcome

    /**
     * 尚未进入提交阶段就遇到未预期异常（例如磁盘 IO 失败）。
     *
     * 声明为 `open class` 是为了允许更具体的失败（见 [JournalUnavailable]）继承它，
     * 这样调用方已有的 `is Failed` 分支足够，不会因为新增子类型而编译失败。
     */
    open class Failed(val journalId: String, val cause: String) : RestoreOutcome
}

/** 启动恢复结果（幂等）。 */
sealed interface RecoveryOutcome {
    /** 没有待处理的 journal，世代也一致。 */
    data object None : RecoveryOutcome

    /** 清理暂存、或从 pre-restore 回滚成功。 */
    data class RolledBack(val journalId: String, val phase: String, val detail: String) : RecoveryOutcome

    /** SWAPPED 阶段崩溃：补齐世代标记并清理 pre-restore。 */
    data class Resumed(val journalId: String, val detail: String) : RecoveryOutcome

    /** 无法安全判断（例如 SWAPPING 却找不到可用的 pre-restore 副本）：**保留现场**，不假装成功。 */
    data class Indeterminate(val journalId: String, val detail: String) : RecoveryOutcome
}

/**
 * 数据库访问状态（R2-01 启动屏障）。
 *
 * 只有两个状态，刻意不设 Pending：未跑恢复之前由 [requireWritable] 自己 await，
 * 这样调用方（UI）的 `when` 只需要处理 Ready / Blocked 两种，不会因为新增状态而编译失败。
 * 查询式的 [BackupRepository.recoveryState] 在未跑恢复时返回
 * `Blocked(null, "启动恢复尚未执行")`，如实表达「现在不能写」。
 */
sealed interface RecoveryState {
    /** 恢复已完成 / 无待处理 journal 且世代一致：允许正常读写。 */
    data object Ready : RecoveryState

    /** 现场不可判、或启动恢复尚未执行：**禁止正常写入**，保留现场等待人工处理。 */
    data class Blocked(val journalId: String?, val reason: String) : RecoveryState
}

/** 在 [RecoveryState.Blocked] 状态下尝试写库时抛出。 */
class DatabaseBlockedException(
    val journalId: String?,
    val reason: String,
) : IllegalStateException("数据库被启动恢复屏障阻断（禁止正常写入）：$reason")

/** 内部信号：磁盘空间不足。 */
private class InsufficientSpaceSignal(
    val required: Long,
    val available: Long,
) : Exception("磁盘空间不足：需要 $required 字节，可用 $available 字节")

/** 启动恢复留下的痕迹（日志与测试用）。 */
internal object RestoreEvidence {
    private val notes = ConcurrentHashMap<String, String>()

    fun put(key: String, value: String) {
        notes[key] = value
    }

    fun snapshot(): Map<String, String> = notes.toMap()
}

/**
 * 可恢复的提交协议（R2-01 重写版）。
 *
 * ## journal 的位置
 * `files/restore-journal/active.json`（原子写 + 读回校验），**既不在 databases/ 也不在 files/media/ 里**。
 * 它记录的那件事恰好是「这两个位置的东西正在被替换」——把状态存在被替换物里面，崩溃窗口里就
 * 没有任何中立证据了。
 *
 * ## 阶段与顺序
 * `STAGING → STAGED → SWAPPING → SWAPPED`，**每一步先落 journal 再动作**；
 * journal 写不进去 → 立即中止（[RestoreOutcome.JournalUnavailable]），不许带着不可判的现场继续。
 *
 * ## 交换顺序（每步都可回滚）
 *  1. 现库 `db + -wal + -shm` 复制成 `recall.db.pre-restore-<ts>`，立刻自检（integrity + FK）；
 *  2. 媒体目录整体改名 `media.pre-restore-<ts>`；
 *  3. 旧库删除 → 新库 rename 就位；
 *  4. 新媒体目录 rename 就位；
 *  5. 写 `data_generation` 与 `files/media/generation.txt`（同世代）→ journal SWAPPED；
 *  6. 写 `last-committed.json`、删 pre-restore、删 active journal。
 *
 * ## 启动屏障
 * [awaitRecovery] 单飞 + 幂等：恢复完成前任何调用方都在这里等；判不出来时状态是
 * [RecoveryState.Blocked]，[requireWritable] 抛 [DatabaseBlockedException]，**绝不静默放行**。
 *
 * ## 不许用世代标记掩盖不一致
 * 世代号只表达「已提交的同一世代」。库世代与媒体标记不一致、又没有可用 pre-restore 副本时，
 * 一律 [RecoveryOutcome.Indeterminate] + 保留现场 + 阻断写入，**不改写任何标记**。
 */
internal class BackupRestoreProtocol(
    private val databaseProvider: () -> RecallDatabase,
    private val mediaStore: MediaStore,
    private val timeProvider: TimeProvider,
    private val dbFile: File,
    private val baseDir: File,
    private val json: Json,
    private val pageSize: Int,
    private val validator: BackupArchiveValidator = BackupArchiveValidator(),
    /** journal 存储根目录（生产 = filesDir；测试可指向别处）。 */
    journalRoot: File = baseDir,
) {
    private val mediaDir: File get() = mediaStore.fileFor("media")

    val journal: RestoreJournalStore = RestoreJournalStore(journalRoot)

    private val recoveryMutex = Mutex()

    @Volatile
    private var recoveryOutcome: RecoveryOutcome? = null

    @Volatile
    private var recoveryStateValue: RecoveryState =
        RecoveryState.Blocked(null, "启动恢复尚未执行")

    @Volatile
    private var recoveryRan: Boolean = false

    /** 回滚故障注入（测试用；生产恒为 null）。抛出即视为「回滚动作本身失败」。 */
    @Volatile
    internal var rollbackFaultInjector: (() -> Unit)? = null

    private fun now(): Long = timeProvider.nowUtcMillis()

    private fun scratchDatabaseName(journalId: String): String = "recall-staging-$journalId.db"

    private fun scratchDatabaseFile(journalId: String): File =
        File(dbFile.parentFile, scratchDatabaseName(journalId))

    // ────────────────────────────────────────────────────────────────────────────
    // 恢复主流程
    // ────────────────────────────────────────────────────────────────────────────

    suspend fun restore(input: InputStream, request: RestoreRequest): RestoreOutcome {
        val startedAt = now()
        val journalId = UUID.randomUUID().toString()
        val stagingDir = request.stagingDirOverride ?: File(baseDir, "restore-staging-$journalId")
        val scratchFile = scratchDatabaseFile(journalId)
        val archive = File(stagingDir, ARCHIVE_NAME)
        val stagedRoot = File(stagingDir, "staged")
        val stagedMediaRoot = File(stagedRoot, "media")
        val preDb = File(dbFile.parentFile, "${dbFile.name}.pre-restore-$startedAt")
        val preMedia = File(mediaDir.parentFile, "${mediaDir.name}.pre-restore-$startedAt")
        val ops = request.fileOps

        val currentGeneration = runCatching { databaseProvider().restoreJournalDao().generation() }.getOrNull()
        val targetGeneration = maxOf(
            currentGeneration?.generation ?: 1L,
            currentGeneration?.mediaGeneration ?: 1L,
        ) + 1

        var record = RestoreJournalRecord(
            id = journalId,
            phase = RestorePhase.STAGING,
            stagingDir = stagingDir.absolutePath,
            archivePath = archive.absolutePath,
            scratchDbPath = scratchFile.absolutePath,
            dbFile = dbFile.absolutePath,
            mediaDir = mediaDir.absolutePath,
            startedAtUtcMillis = startedAt,
            updatedAtUtcMillis = startedAt,
            targetGeneration = targetGeneration,
        )

        // R2-01(2)：journal 先落盘。写不进去 → 什么都不做，直接返回可检测的错误。
        try {
            journal.writeActive(record)
        } catch (e: JournalWriteException) {
            return RestoreOutcome.JournalUnavailable("恢复无法开始：${e.detail}", journalId)
        }

        fun persist(next: RestoreJournalRecord) {
            record = next.copy(updatedAtUtcMillis = now())
            journal.writeActive(record)
        }

        var scratch: RecallDatabase? = null
        var commitStarted = false
        var dbSwapped = false
        var oldDbRemoved = false
        var mediaSwapped = false
        var diff: RestoreDiff? = null
        var loadStats: RestoreLoadStats? = null

        try {
            if (!stagingDir.isDirectory && !stagingDir.mkdirs()) {
                throw IllegalStateException("无法创建暂存目录 ${stagingDir.path}")
            }
            copyBounded(input, archive)

            // ── 校验 + 暂存：先校验，绝不先写库 ──
            val validated = when (val validation = validator.validate(archive, stagedRoot)) {
                is ArchiveValidation.Rejected -> throw validation.rejection
                is ArchiveValidation.Ok -> validation
            }

            // ── STAGED：临时库 + 流式装载（R2-04） ──
            persist(record.copy(phase = RestorePhase.STAGED))
            val scratchDb = request.openScratchDatabase(scratchDatabaseName(journalId))
            scratch = scratchDb
            val afterFingerprint = try {
                val loaded = scratchDb.withWriteTransaction {
                    StreamingDataLoader(scratchDb.backupDao(), json, pageSize).load(validated.dataFile)
                }
                loadStats = RestoreLoadStats(
                    rowCounts = loaded.rowCounts,
                    maxBatchRows = loaded.maxBatchRows,
                    maxElementChars = loaded.maxElementChars,
                    elementCount = loaded.elementCount,
                    settingsLoaded = loaded.settingsLoaded,
                )
                BackupConsistency.checkLoadedCounts(validated.manifest, loaded.rowCounts)?.let { throw it }
                BackupConsistency.checkDatabaseCounts(scratchDb.backupDao(), validated.manifest)?.let { throw it }
                BackupConsistency.checkLoadedIntegrity(scratchDb.backupDao(), validated)?.let { throw it }
                fingerprintOf(scratchDb, json, pageSize)
            } catch (t: Throwable) {
                runCatching { scratchDb.close() }
                scratch = null
                throw t
            }

            // ── 磁盘空间检查 ──
            val scratchBytes = scratchFile.length() + databaseSidecarBytes(scratchFile)
            val requiredBytes = ((validated.media.sumOf { it.bytes } + scratchBytes) *
                (1.0 + request.freeSpaceMarginRatio)).toLong()
            val availableBytes = minOf(
                request.availableBytes(dbFile.parentFile ?: baseDir),
                request.availableBytes(mediaDir.parentFile ?: baseDir),
            )
            if (availableBytes < requiredBytes) {
                throw InsufficientSpaceSignal(requiredBytes, availableBytes)
            }

            val beforeFingerprint = fingerprintOf(databaseProvider(), json, pageSize)
            val diskBefore = mediaDirStats()
            diff = RestoreDiff(
                before = beforeFingerprint,
                after = afterFingerprint,
                mediaFilesBefore = diskBefore.first,
                mediaFilesAfter = validated.media.size,
                mediaBytesBefore = diskBefore.second,
                mediaBytesAfter = validated.media.sumOf { it.bytes },
            )

            // ── SWAPPING：先把 pre-restore 路径落进文件 journal，再动文件 ──
            persist(
                record.copy(
                    phase = RestorePhase.SWAPPING,
                    preRestoreDbPath = preDb.absolutePath,
                    preRestoreMediaPath = preMedia.absolutePath,
                ),
            )
            checkpoint(scratchDb)
            scratchDb.close()
            scratch = null

            request.faultInjector?.invoke(RestoreFaultPoint.BEFORE_SWAP)
            commitStarted = true
            runCatching { databaseProvider().close() }

            // 1) 现库家族复制成 pre-restore 并自检
            copyDatabaseFamily(dbFile, preDb, ops)
            verifySnapshot(preDb)
            // 2) 媒体目录整体改名
            if (mediaDir.isDirectory) {
                if (!ops.move(mediaDir, preMedia)) {
                    throw IllegalStateException("媒体目录改名失败：${mediaDir.path} -> ${preMedia.path}")
                }
            } else {
                preMedia.mkdirs()
            }
            mediaSwapped = true
            // 3) 旧库删除 → 新库就位（「旧库已删、新库未就位」窗口就在这里）
            deleteDatabaseFamily(dbFile)
            oldDbRemoved = true
            if (!ops.move(scratchFile, dbFile)) {
                throw IllegalStateException("新库 rename 失败：${scratchFile.path} -> ${dbFile.path}")
            }
            deleteDatabaseFamily(scratchFile)
            request.faultInjector?.invoke(RestoreFaultPoint.AFTER_DB_SWAP)
            dbSwapped = true
            // 4) 新媒体目录就位
            if (stagedMediaRoot.isDirectory) {
                if (!ops.move(stagedMediaRoot, mediaDir)) {
                    throw IllegalStateException("媒体目录 rename 失败：${stagedMediaRoot.path} -> ${mediaDir.path}")
                }
            } else {
                mediaDir.mkdirs()
            }
            request.faultInjector?.invoke(RestoreFaultPoint.AFTER_SWAP)

            // ── SWAPPED：世代 + 收尾 ──
            val newLive = request.openLiveDatabase()
            newLive.restoreJournalDao().upsertGeneration(
                DataGenerationEntity(
                    id = 1,
                    generation = targetGeneration,
                    mediaGeneration = targetGeneration,
                    committedAtUtcMillis = now(),
                ),
            )
            mediaStore.writeMediaGeneration(targetGeneration)
            persist(record.copy(phase = RestorePhase.SWAPPED, committedGeneration = targetGeneration))
            journal.writeCommitted(
                RestoreJournalHistory(
                    id = journalId,
                    outcome = RestoreJournalHistory.OUTCOME_COMMITTED,
                    generation = targetGeneration,
                    mediaGeneration = targetGeneration,
                    atUtcMillis = now(),
                ),
            )
            journal.clearActive()
            if (!request.keepPreRestore) {
                deleteDatabaseFamily(preDb)
                preMedia.deleteRecursively()
            }
            RestoreEvidence.put(
                "restore.last",
                "committed journal=$journalId gen=$targetGeneration changed=${diff.changed} ${diff.summary()}",
            )
            return RestoreOutcome.Committed(
                journalId = journalId,
                diff = diff,
                generation = targetGeneration,
                preRestoreDbPath = if (request.keepPreRestore) preDb.absolutePath else null,
                loadStats = loadStats,
            )
        } catch (space: InsufficientSpaceSignal) {
            finishFailure(journalId, "磁盘空间不足：需要 ${space.required} 字节，可用 ${space.available} 字节")
            return RestoreOutcome.InsufficientSpace(space.required, space.available)
        } catch (journalFailure: JournalWriteException) {
            if (!commitStarted) {
                finishFailure(journalId, "journal 写入失败：${journalFailure.detail}")
                return RestoreOutcome.JournalUnavailable(journalFailure.detail, journalId)
            }
            // 提交阶段 journal 写失败：现场不可判 → 按异常回滚
            val rolledBack = runCatching { rollback(preDb, preMedia, dbSwapped || oldDbRemoved, mediaSwapped, ops) }
            if (rolledBack.isFailure) {
                // F3：回滚本身失败 → 保留 journal 与 pre-restore，阻断写入，不得 reopen。
                val reason = "journal 写失败且回滚失败：${journalFailure.detail}；" +
                    "回滚错误：${rolledBack.exceptionOrNull()?.message}"
                blockAfterRollbackFailure(journalId, reason)
                return RestoreOutcome.Failed(journalId, reason)
            }
            runCatching { request.openLiveDatabase() }
            finishFailure(journalId, "提交阶段 journal 写入失败，已回滚：${journalFailure.detail}")
            return RestoreOutcome.RolledBack(journalId, "journal-write-failed: ${journalFailure.detail}", diff)
        } catch (rejection: BackupRejection) {
            finishFailure(journalId, rejection.detail)
            return RestoreOutcome.Rejected(rejection)
        } catch (t: Throwable) {
            val cause = "${t::class.simpleName}: ${t.message}"
            if (!commitStarted) {
                finishFailure(journalId, cause)
                return RestoreOutcome.Failed(journalId, cause)
            }
            val rolledBack = runCatching { rollback(preDb, preMedia, dbSwapped || oldDbRemoved, mediaSwapped, ops) }
            if (rolledBack.isFailure) {
                // F3：回滚本身失败 → 保留 journal 与 pre-restore，阻断写入，不得 reopen。
                val reason = "提交阶段异常且回滚失败：$cause；回滚错误：${rolledBack.exceptionOrNull()?.message}"
                blockAfterRollbackFailure(journalId, reason)
                return RestoreOutcome.Failed(journalId, reason)
            }
            runCatching { request.openLiveDatabase() }
            finishFailure(journalId, "提交阶段异常，已回滚到 pre-restore：$cause")
            return RestoreOutcome.RolledBack(journalId, cause, diff)
        } finally {
            runCatching { scratch?.close() }
            deleteDatabaseFamily(scratchFile)
            stagingDir.deleteRecursively()
        }
    }

    // ────────────────────────────────────────────────────────────────────────────
    // 启动屏障 + 恢复
    // ────────────────────────────────────────────────────────────────────────────

    /**
     * 启动恢复屏障：**单飞**（并发调用只会真正执行一次，其余在 mutex 上等）、幂等、可被任意多个
     * 调用方 await。语义是「恢复完成前，任何数据库访问都在这里等」。
     *
     * 阻断态（[RecoveryState.Blocked]）是**粘性**的：一旦判不出来就一直返回 Indeterminate，
     * 直到人工处理后进程重启；就绪态同样粘性：已经跑过之后，重复调用（含并发方）都直接返回
     * **首次记下的同一结论**，不再重复执行恢复、也不再次改动数据。
     */
    suspend fun awaitRecovery(openLiveDatabase: (() -> RecallDatabase)? = null): RecoveryOutcome =
        recoveryMutex.withLock {
            // R2-01 关键：只有「恢复已经真正跑过」之后的 Blocked 才是粘性阻断。
            // 初始状态 `Blocked(null, "启动恢复尚未执行")` 是"还没跑"，必须继续往下真正执行恢复，
            // 否则任何一次启动都会在第一次调用时直接被"尚未执行"拦死（回归用例锁住）。
            if (recoveryRan) {
                val state = recoveryStateValue
                if (state is RecoveryState.Blocked) {
                    return@withLock RecoveryOutcome.Indeterminate(state.journalId ?: "", state.reason)
                }
                // Ready：粘性返回首次结论（None / RolledBack / Resumed），不重新 runRecovery。
                return@withLock recoveryOutcome ?: RecoveryOutcome.None
            }
            runRecovery(openLiveDatabase).also { outcome ->
                recoveryRan = true
                recoveryOutcome = outcome
                recoveryStateValue = when (outcome) {
                    is RecoveryOutcome.None,
                    is RecoveryOutcome.RolledBack,
                    is RecoveryOutcome.Resumed,
                    -> RecoveryState.Ready

                    is RecoveryOutcome.Indeterminate -> RecoveryState.Blocked(outcome.journalId, outcome.detail)
                }
                RestoreEvidence.put("recover.last", "state=$recoveryStateValue outcome=$outcome")
            }
        }

    /** 当前屏障状态（不阻塞）。 */
    fun currentState(): RecoveryState = recoveryStateValue

    /**
     * 允许写库的前置条件：阻断状态下抛 [DatabaseBlockedException]；尚未跑恢复时**先 await**。
     */
    suspend fun requireWritable(openLiveDatabase: (() -> RecallDatabase)? = null) {
        if (!recoveryRan) {
            awaitRecovery(openLiveDatabase)
        }
        val state = recoveryStateValue
        if (state is RecoveryState.Blocked) {
            throw DatabaseBlockedException(state.journalId, state.reason)
        }
    }

    private suspend fun runRecovery(openLiveDatabase: (() -> RecallDatabase)?): RecoveryOutcome {
        val active = try {
            journal.readActive()
        } catch (e: JournalWriteException) {
            return RecoveryOutcome.Indeterminate(
                "",
                "journal 文件不可信（${e.detail}）：保留现场，禁止正常写入",
            )
        }

        if (active == null) {
            return checkGenerationConsistency()
        }

        val outcome = try {
            when (active.phase) {
                RestorePhase.FAILED -> {
                    // 约定：FAILED 只在「回滚动作已经完成」之后写入，所以这里只需清场并留痕
                    journal.writeCommitted(
                        RestoreJournalHistory(
                            id = active.id,
                            outcome = RestoreJournalHistory.OUTCOME_FAILED,
                            generation = 0,
                            mediaGeneration = 0,
                            atUtcMillis = now(),
                        ),
                    )
                    journal.clearActive()
                    cleanupStaging(active)
                    RecoveryOutcome.RolledBack(active.id, active.phase, "上次恢复已失败并回滚，清理 journal")
                }

                RestorePhase.STAGING, RestorePhase.STAGED -> {
                    cleanupStaging(active)
                    journal.writeCommitted(
                        RestoreJournalHistory(
                            id = active.id,
                            outcome = RestoreJournalHistory.OUTCOME_ROLLED_BACK,
                            generation = 0,
                            mediaGeneration = 0,
                            atUtcMillis = now(),
                        ),
                    )
                    journal.clearActive()
                    RecoveryOutcome.RolledBack(
                        active.id,
                        active.phase,
                        "已清理暂存与临时库；现有数据未改动",
                    )
                }

                RestorePhase.SWAPPING -> rollbackSwapping(active, openLiveDatabase)
                RestorePhase.SWAPPED -> finalizeSwapped(active, openLiveDatabase)
                else -> RecoveryOutcome.Indeterminate(active.id, "未知阶段 ${active.phase}：保留现场")
            }
        } catch (t: Throwable) {
            RecoveryOutcome.Indeterminate(active.id, "启动恢复失败：${t::class.simpleName}: ${t.message}")
        }
        RestoreEvidence.put("recover.active", "journal=${active.id} phase=${active.phase} outcome=$outcome")
        return outcome
    }

    /**
     * SWAPPING 现场：先看 pre-restore 副本是否**真的可用**（能打开 + integrity + FK）。
     * 可用 → 回滚到它；不可用/不存在 → [RecoveryOutcome.Indeterminate]（保留现场，不许猜）。
     */
    private suspend fun rollbackSwapping(
        active: RestoreJournalRecord,
        openLiveDatabase: (() -> RecallDatabase)?,
    ): RecoveryOutcome {
        val preDb = active.preRestoreDbPath?.let(::File)
        val preMedia = active.preRestoreMediaPath?.let(::File)
        if (preDb == null || !preDb.isFile) {
            return RecoveryOutcome.Indeterminate(
                active.id,
                "SWAPPING 阶段崩溃但找不到 pre-restore 数据库副本：保留现场（不猜、不假装成功）",
            )
        }
        if (!isRollbackableSnapshot(preDb)) {
            return RecoveryOutcome.Indeterminate(
                active.id,
                "pre-restore 副本不完整（复制中断）或已损坏：保留现场，需人工介入",
            )
        }
        rollbackFaultInjector?.invoke()
        runCatching { databaseProvider().close() }
        deleteDatabaseFamily(dbFile)
        copyDatabaseFamily(preDb, dbFile, DefaultRestoreFileOps)
        if (preMedia != null && preMedia.isDirectory) {
            mediaDir.deleteRecursively()
            if (!DefaultRestoreFileOps.move(preMedia, mediaDir)) {
                return RecoveryOutcome.Indeterminate(active.id, "pre-restore 媒体目录无法就位：保留现场")
            }
        }
        cleanupStaging(active)
        journal.writeCommitted(
            RestoreJournalHistory(
                id = active.id,
                outcome = RestoreJournalHistory.OUTCOME_ROLLED_BACK,
                generation = 0,
                mediaGeneration = 0,
                atUtcMillis = now(),
            ),
        )
        journal.clearActive()
        reopenLive(openLiveDatabase)
        RestoreEvidence.put("recover.rollback", "journal=${active.id} preDb=${preDb.path}")
        return RecoveryOutcome.RolledBack(
            active.id,
            active.phase,
            "已用 pre-restore 副本回滚数据库与媒体目录",
        )
    }

    private suspend fun finalizeSwapped(
        active: RestoreJournalRecord,
        openLiveDatabase: (() -> RecallDatabase)?,
    ): RecoveryOutcome {
        val live = reopenLive(openLiveDatabase)
            ?: return RecoveryOutcome.Indeterminate(
                active.id,
                "SWAPPED 阶段崩溃但无法打开恢复后的数据库实例：保留现场",
            )
        val generation = active.targetGeneration.takeIf { it > 0 }
            ?: ((runCatching { live.restoreJournalDao().generation() }.getOrNull()?.generation ?: 1L) + 1)
        live.restoreJournalDao().upsertGeneration(
            DataGenerationEntity(
                id = 1,
                generation = generation,
                mediaGeneration = generation,
                committedAtUtcMillis = now(),
            ),
        )
        mediaStore.writeMediaGeneration(generation)
        journal.writeCommitted(
            RestoreJournalHistory(
                id = active.id,
                outcome = RestoreJournalHistory.OUTCOME_COMMITTED,
                generation = generation,
                mediaGeneration = generation,
                atUtcMillis = now(),
            ),
        )
        journal.clearActive()
        active.preRestoreDbPath?.let { deleteDatabaseFamily(File(it)) }
        active.preRestoreMediaPath?.let { File(it).deleteRecursively() }
        cleanupStaging(active)
        RestoreEvidence.put("recover.resume", "journal=${active.id} gen=$generation")
        return RecoveryOutcome.Resumed(active.id, "已补齐世代标记（generation=$generation）并清理 pre-restore")
    }

    /**
     * 没有 active journal 时只做**交叉核对**：库世代与媒体标记必须一致。
     * 不一致 → [RecoveryOutcome.Indeterminate]（**绝不改写标记**，那是用世代号掩盖不一致）。
     */
    private suspend fun checkGenerationConsistency(): RecoveryOutcome {
        val row = runCatching { databaseProvider().restoreJournalDao().generation() }.getOrNull()
        val marker = mediaStore.readMediaGeneration()
        val dbGeneration = row?.generation
        val rowMediaGeneration = row?.mediaGeneration
        if (row != null && rowMediaGeneration != null && rowMediaGeneration != dbGeneration) {
            return RecoveryOutcome.Indeterminate(
                "",
                "data_generation 行内世代不一致（generation=$dbGeneration mediaGeneration=$rowMediaGeneration）：保留现场",
            )
        }
        if (dbGeneration == null && marker == null) {
            return RecoveryOutcome.None
        }
        if (dbGeneration != null && marker != null && dbGeneration == marker) {
            val history = runCatching { journal.readCommitted() }.getOrNull()
            if (history != null &&
                history.outcome == RestoreJournalHistory.OUTCOME_COMMITTED &&
                history.generation != dbGeneration
            ) {
                return RecoveryOutcome.Indeterminate(
                    "",
                    "库世代 $dbGeneration 与最近一次已提交恢复记录的世代 ${history.generation} 不符：保留现场",
                )
            }
            return RecoveryOutcome.None
        }
        return RecoveryOutcome.Indeterminate(
            "",
            "数据库世代（$dbGeneration）与媒体目录世代（$marker）不一致，且没有可用的恢复记录：" +
                "保留现场，需人工介入（禁止改写标记来掩盖）",
        )
    }

    private fun cleanupStaging(active: RestoreJournalRecord) {
        active.stagingDir?.let { File(it).deleteRecursively() }
        deleteDatabaseFamily(File(dbFile.parentFile, scratchDatabaseName(active.id)))
    }

    private fun reopenLive(openLiveDatabase: (() -> RecallDatabase)?): RecallDatabase? {
        val opener = openLiveDatabase ?: return runCatching { databaseProvider() }.getOrNull()
        return runCatching { opener() }.getOrNull()
    }

    /** 失败收尾：写 FAILED → 写历史 → 清 active（全部 best-effort，写不进去也不能再抛）。 */
    private fun finishFailure(journalId: String, message: String) {
        runCatching {
            journal.writeActive(
                RestoreJournalRecord(
                    id = journalId,
                    phase = RestorePhase.FAILED,
                    startedAtUtcMillis = now(),
                    updatedAtUtcMillis = now(),
                    errorMessage = message.take(MAX_ERROR_LENGTH),
                ),
            )
            journal.writeCommitted(
                RestoreJournalHistory(
                    id = journalId,
                    outcome = RestoreJournalHistory.OUTCOME_FAILED,
                    generation = 0,
                    mediaGeneration = 0,
                    atUtcMillis = now(),
                ),
            )
            journal.clearActive()
        }
        RestoreEvidence.put("restore.failed", "journal=$journalId cause=${message.take(200)}")
    }

    /**
     * F3：回滚本身失败 → **保留现场并阻断写入**。
     *
     * 与 [finishFailure] 相反：不清 active journal、不删 pre-restore、不写 FAILED 收尾、
     * 不 [reopenLive]——现场留给下一次进程启动的恢复屏障（或人工）处理；本进程内粘性 Blocked。
     */
    private fun blockAfterRollbackFailure(journalId: String, reason: String) {
        recoveryOutcome = RecoveryOutcome.Indeterminate(journalId, reason)
        recoveryStateValue = RecoveryState.Blocked(journalId, reason)
        recoveryRan = true
        RestoreEvidence.put("restore.rollback-failed", "journal=$journalId cause=${reason.take(200)}")
    }

    // ────────────────────────────────────────────────────────────────────────────
    // 文件操作
    // ────────────────────────────────────────────────────────────────────────────

    private fun copyBounded(input: InputStream, target: File) {
        var total = 0L
        target.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > BackupLimits.MAX_ARCHIVE_BYTES) {
                    throw BackupRejection(
                        BackupRejectReason.ARCHIVE_TOO_LARGE,
                        "备份包超过 ${BackupLimits.MAX_ARCHIVE_BYTES} 字节上限",
                    )
                }
                out.write(buffer, 0, read)
            }
        }
    }

    /** 数据库家族（db + `-wal` + `-shm`）整体复制：三者必须成套，否则副本不自洽。 */
    private fun copyDatabaseFamily(source: File, target: File, ops: RestoreFileOps) {
        target.parentFile?.mkdirs()
        if (source.isFile) ops.copyFile(source, target)
        for (suffix in DATABASE_SUFFIXES) {
            val from = File(source.path + suffix)
            if (from.isFile) ops.copyFile(from, File(target.path + suffix))
        }
    }

    private fun deleteDatabaseFamily(file: File) {
        file.delete()
        for (suffix in DATABASE_SUFFIXES) File(file.path + suffix).delete()
    }

    private fun databaseSidecarBytes(file: File): Long =
        DATABASE_SUFFIXES.sumOf { suffix ->
            File(file.path + suffix).let { if (it.isFile) it.length() else 0L }
        }

    /**
     * 回滚源自检：把 pre-restore 副本当成真实数据库打开，跑 `integrity_check` 与 `foreign_key_check`。
     * 不通过就当作「复制中途被打断」，不许拿它回滚。
     */
    private fun verifySnapshot(file: File) {
        if (!isUsableSnapshot(file)) {
            throw BackupRejection(
                BackupRejectReason.SNAPSHOT_INCONSISTENT,
                "pre-restore 副本自检未通过（integrity_check / foreign_key_check）",
            )
        }
    }

    private fun isUsableSnapshot(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        return try {
            val sqlite = android.database.sqlite.SQLiteDatabase.openDatabase(
                file.path,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
            )
            try {
                val integrity = sqlite.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else "empty"
                }
                if (!integrity.equals("ok", ignoreCase = true)) return false
                var violations = 0
                sqlite.rawQuery("PRAGMA foreign_key_check", null).use { cursor ->
                    while (cursor.moveToNext()) violations++
                }
                violations == 0
            } finally {
                runCatching { sqlite.close() }
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 回滚快照校验（崩溃窗口专用）：**只读**打开 + `PRAGMA quick_check` 必须返回 `ok`。
     *
     * 与 [isUsableSnapshot] 的区别：回滚现场里的 pre-restore 可能是复制中断的半截文件。
     * 半截文件用读写方式打开时 SQLite 会“顺手”把它当成可恢复的库（`quick_check` 返回 ok），
     * 而只读打开会如实报 `SQLITE_CORRUPT`——这正是覆盖「复制中断」崩溃窗口需要的严格口径。
     */
    private fun isRollbackableSnapshot(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        return try {
            val sqlite = android.database.sqlite.SQLiteDatabase.openDatabase(
                file.path,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            )
            try {
                val quick = sqlite.rawQuery("PRAGMA quick_check", null).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else "empty"
                }
                quick.equals("ok", ignoreCase = true)
            } finally {
                runCatching { sqlite.close() }
            }
        } catch (e: Exception) {
            false
        }
    }

    /** 按「实际已经动过哪些文件」精确回滚。 */
    private fun rollback(
        preDb: File,
        preMedia: File,
        needRestoreDb: Boolean,
        mediaSwapped: Boolean,
        ops: RestoreFileOps,
    ) {
        rollbackFaultInjector?.invoke()
        runCatching { databaseProvider().close() }
        // needRestoreDb = 「新库是否曾经试图就位」：旧库可能已经被删掉，必须从 pre-restore 复制回来
        if (needRestoreDb) {
            deleteDatabaseFamily(dbFile)
            if (preDb.isFile) copyDatabaseFamily(preDb, dbFile, ops)
        }
        if (mediaSwapped) {
            mediaDir.deleteRecursively()
            if (preMedia.isDirectory) {
                ops.move(preMedia, mediaDir)
            } else {
                mediaDir.mkdirs()
            }
        }
    }

    private fun mediaDirStats(): Pair<Int, Long> {
        val dir = mediaDir
        if (!dir.isDirectory) return 0 to 0L
        var count = 0
        var bytes = 0L
        dir.walkTopDown().forEach { file ->
            if (file.isFile && file.name != GENERATION_MARKER) {
                count++
                bytes += file.length()
            }
        }
        return count to bytes
    }

    /**
     * WAL checkpoint（必须在事务外：SQLite 在事务内执行 `wal_checkpoint` 会返回 SQLITE_LOCKED，
     * 实测证据见 `evidence/r1/backup/probe.txt`）。
     */
    private suspend fun checkpoint(db: RecallDatabase) {
        runCatching {
            db.useWriterConnection { connection ->
                connection.usePrepared("PRAGMA wal_checkpoint(TRUNCATE)") { statement ->
                    if (statement.step()) {
                        runCatching { statement.getInt(0) }
                        runCatching { statement.getInt(1) }
                        runCatching { statement.getInt(2) }
                    }
                }
            }
        }
    }

    companion object {
        const val ARCHIVE_NAME = "archive.zip"
        const val GENERATION_MARKER = "generation.txt"
        private const val MAX_ERROR_LENGTH = 2000

        private val DATABASE_SUFFIXES = listOf("-wal", "-shm", "-journal", ".lck")
    }
}
