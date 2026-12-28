package com.mustayot.recall.data.backup

import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import com.mustayot.recall.core.backup.ArchiveValidation
import com.mustayot.recall.core.backup.BackupArchiveValidator
import com.mustayot.recall.core.backup.BackupCounts
import com.mustayot.recall.core.backup.BackupFileEntry
import com.mustayot.recall.core.backup.BackupLimits
import com.mustayot.recall.core.backup.BackupManifest
import com.mustayot.recall.core.backup.BackupPaths
import com.mustayot.recall.core.backup.BackupRejectReason
import com.mustayot.recall.core.backup.BackupRejection
import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 完整备份 / 恢复（契约 §7 P2、P2-03；R1 整改 R01/R02）。
 *
 * ## 备份
 * 一个 ZIP：`manifest.json`（哈希/计数/条目数/总大小）+ `data.json`（逻辑转储）+ `media/<path>`。
 *
 *  - **一致性快照**：先 `PRAGMA wal_checkpoint(TRUNCATE)` 把 WAL 全部合并回主库，然后**在一个
 *    `withWriteTransaction` 里完成整份导出**。SQLite 的写事务在 WAL 模式下持有写锁，任何其它连接
 *    都无法在窗口内提交，因此这份导出只可能对应磁盘上唯一一个已提交状态，不可能出现
 *    「A 表是新值、B 表还是旧值」的半状态。checkpoint 放在事务外是有实测依据的：SQLite 在事务内
 *    执行 `wal_checkpoint` 会直接返回 SQLITE_LOCKED（`database table is locked`），
 *    证据见 `evidence/r1/backup/probe.txt`。
 *  - **流式**：`data.json` 与每个音频都是边分页读边写进 `ZipOutputStream`，内存里最多只有一页
 *    （`pageSize` 行）。10 万条 `review_events` 与 1000 条的峰值内存一样。
 *
 * ## 恢复
 * 严格顺序：暂存 → 校验（R02）→ 临时库重建并核对行数 → 磁盘空间检查 → 提交协议
 * （`STAGING → STAGED → SWAPPING → SWAPPED`，每步先写 journal 再动作）→ 回滚或生成新世代。
 * 详见 [BackupRestoreProtocol]。
 *
 * 老的 `verify` / `restoreIntoScratch` / `swapDatabases` / `writeMedia` 保留原语义（有单测依赖），
 * 新的完整恢复请用 [restore]（带 journal、空间检查、世代与真实差异报告）。
 */
class BackupRepository(
    private val databaseProvider: () -> RecallDatabase,
    private val mediaStore: MediaStore,
    private val timeProvider: TimeProvider,
    private val dbFile: File,
    private val baseDir: File,
    private val appVersionName: String,
    private val appVersionCode: Int,
    private val pageSize: Int = BackupLimits.PAGE_ROWS,
) {
    private val json = Json {
        prettyPrint = false
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val validator = BackupArchiveValidator()

    /** 内部协议实例（测试故障注入用；生产不触碰）。 */
    internal val protocol = BackupRestoreProtocol(
        databaseProvider = databaseProvider,
        mediaStore = mediaStore,
        timeProvider = timeProvider,
        dbFile = dbFile,
        baseDir = baseDir,
        json = json,
        pageSize = pageSize,
        validator = validator,
    )

    /** 最近一次导出的实测统计（分页批次数、条目数、checkpoint 结果、库文件哈希是否稳定）。 */
    @Volatile
    var lastExportStats: BackupExportStats? = null
        private set

    // ────────────────────────────────────────────────────────────────────────────
    // 导出
    // ────────────────────────────────────────────────────────────────────────────

    suspend fun export(
        output: OutputStream,
        deviceTimezone: String,
        observer: BackupExportObserver = BackupExportObserver.NONE,
    ): BackupManifest {
        val db = databaseProvider()
        val dao = db.backupDao()
        val startedAtMillis = System.currentTimeMillis()

        observer.onPhase("checkpoint")
        val checkpointResult = checkpointForExport(db)
        // checkpoint 之后主库文件就是「所有已提交数据」的完整镜像；记下它的长度与哈希，
        // 导出结束后再算一次，两次相同即证明整个导出窗口内没有事务插进来改动过库文件。
        val dbBytesBefore = dbFile.length()
        val dbShaBefore = if (dbFile.isFile) BackupArchiveValidator.sha256Of(dbFile) else ""

        val tablePages = LinkedHashMap<String, Int>()
        val tableRows = LinkedHashMap<String, Int>()
        var totalPages = 0
        var maxPageRows = 0
        var mediaFiles = 0
        var entryCount = 0
        var dataBytes = 0L
        var foreignKeyViolations = 0

        fun notePage(table: String, pageIndex: Int, rows: Int) {
            tablePages[table] = pageIndex + 1
            totalPages++
            maxPageRows = maxOf(maxPageRows, rows)
            observer.onPage(table, pageIndex, rows)
        }

        observer.onPhase("snapshot")
        val manifest = db.withWriteTransaction {
            // ── 一致性快照窗口：整份导出的所有读都在这个写事务里 ──
            usePrepared("PRAGMA foreign_key_check") { statement ->
                while (statement.step()) foreignKeyViolations++
            }
            if (foreignKeyViolations > 0) {
                throw IllegalStateException(
                    "数据库存在 $foreignKeyViolations 处外键违规，拒绝导出（先修数据再备份）",
                )
            }

            val files = ArrayList<BackupFileEntry>(64)
            ZipOutputStream(output, Charsets.UTF_8).use { zip ->
                // data.json：逐表分页流式写入
                observer.onPhase("data")
                zip.putNextEntry(ZipEntry(BackupPaths.DATA))
                val dataSink = CountingDigestOutputStream(zip)
                dumpDataJson(
                    json = json,
                    out = dataSink,
                    tables = tableDumps(dao),
                    settings = dao.settings(),
                    pageSize = pageSize,
                    onTableComplete = { table, rows ->
                        tableRows[table] = rows
                        observer.onTableComplete(table, rows)
                    },
                    onPage = ::notePage,
                )
                dataSink.flush()
                dataBytes = dataSink.count
                // 自查：绝不产出一个「自己都判坏」的备份。
                // 上限与导入端共用 BackupLimits.limitForEntry()，两边不可能各说各话。
                val dataLimit = BackupLimits.limitForEntry(BackupPaths.DATA)
                if (dataBytes > dataLimit) {
                    throw IllegalStateException(
                        "data.json 已达 $dataBytes 字节，超过上限 $dataLimit：这份导出写出去后导入端会判为损坏。" +
                            "请先清理历史复习事件或分批导出。",
                    )
                }
                files += BackupFileEntry(BackupPaths.DATA, dataSink.sha256Hex(), dataBytes)
                entryCount++
                zip.closeEntry()

                // 媒体：同样分页取 media_assets，一个一个流式写（不整表读成 List）
                observer.onPhase("media")
                var cursor = ""
                while (true) {
                    val page = dao.pageMediaAssets(cursor, pageSize)
                    if (page.isEmpty()) break
                    for (asset in page) {
                        val file = mediaStore.fileFor(asset.relativePath)
                        if (!file.isFile) {
                            throw IllegalStateException(
                                "媒体文件缺失，拒绝导出不一致的备份：${asset.relativePath}",
                            )
                        }
                        val archivePath = BackupPaths.mediaArchivePath(asset.relativePath)
                        zip.putNextEntry(ZipEntry(archivePath))
                        val sink = CountingDigestOutputStream(zip)
                        file.inputStream().use { input -> input.copyTo(sink, 64 * 1024) }
                        sink.flush()
                        zip.closeEntry()
                        files += BackupFileEntry(archivePath, sink.sha256Hex(), sink.count)
                        entryCount++
                        mediaFiles++
                        observer.onMedia(archivePath, sink.count)
                        if (entryCount > BackupLimits.MAX_ENTRIES) {
                            throw IllegalStateException(
                                "条目数超过上限 ${BackupLimits.MAX_ENTRIES}，请先清理媒体缓存再备份",
                            )
                        }
                    }
                    cursor = page.last().id
                    if (page.size < pageSize) break
                }

                // manifest 最后写：此时才知道每个条目的哈希与字节数
                observer.onPhase("manifest")
                val generation = runCatching { db.restoreJournalDao().generation() }.getOrNull()
                val manifest = BackupManifest(
                    appVersionName = appVersionName,
                    appVersionCode = appVersionCode,
                    databaseSchemaVersion = RecallDatabase.VERSION,
                    createdAtUtcMillis = timeProvider.nowUtcMillis(),
                    deviceTimezone = deviceTimezone,
                    files = files,
                    counts = BackupCounts(
                        lexemes = tableRows[BackupData.FIELD_LEXEMES] ?: 0,
                        senses = tableRows[BackupData.FIELD_SENSES] ?: 0,
                        pronunciations = tableRows[BackupData.FIELD_PRONUNCIATIONS] ?: 0,
                        mediaAssets = tableRows[BackupData.FIELD_MEDIA_ASSETS] ?: 0,
                        decks = tableRows[BackupData.FIELD_DECKS] ?: 0,
                        cards = tableRows[BackupData.FIELD_CARDS] ?: 0,
                        memoryStates = tableRows[BackupData.FIELD_MEMORY_STATES] ?: 0,
                        reviewEvents = tableRows[BackupData.FIELD_REVIEW_EVENTS] ?: 0,
                        undoEvents = tableRows[BackupData.FIELD_UNDO_EVENTS] ?: 0,
                        practiceEvents = tableRows[BackupData.FIELD_PRACTICE_EVENTS] ?: 0,
                        dailyLedger = tableRows[BackupData.FIELD_DAILY_LEDGER] ?: 0,
                        siblingExposures = tableRows[BackupData.FIELD_SIBLING_EXPOSURE] ?: 0,
                        importBatches = tableRows[BackupData.FIELD_IMPORT_BATCHES] ?: 0,
                        sessions = tableRows[BackupData.FIELD_SESSIONS] ?: 0,
                    ),
                    entryCount = entryCount + 1,
                    totalBytes = files.sumOf { it.bytes },
                    dbGeneration = generation?.generation ?: 0L,
                    mediaGeneration = mediaStore.readMediaGeneration()
                        ?: generation?.mediaGeneration
                        ?: 0L,
                )
                zip.putNextEntry(ZipEntry(BackupPaths.MANIFEST))
                zip.write(json.encodeToString(BackupManifest.serializer(), manifest).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                manifest
            }
        }
        observer.onPhase("done")

        val dbShaAfter = if (dbFile.isFile) BackupArchiveValidator.sha256Of(dbFile) else ""
        lastExportStats = BackupExportStats(
            tableRows = tableRows.toMap(),
            tablePages = tablePages.toMap(),
            totalPages = totalPages,
            maxPageRows = maxPageRows,
            mediaFiles = mediaFiles,
            entryCount = entryCount + 1,
            dataBytes = dataBytes,
            walCheckpointResult = checkpointResult,
            foreignKeyViolations = foreignKeyViolations,
            dbFileBytesBefore = dbBytesBefore,
            dbFileBytesAfter = dbFile.length(),
            dbFileShaBefore = dbShaBefore,
            dbFileShaAfter = dbShaAfter,
            transactionMillis = System.currentTimeMillis() - startedAtMillis,
        )
        return manifest
    }

    /**
     * WAL checkpoint。必须在事务**外**执行：SQLite 在事务内跑 `wal_checkpoint` 直接返回
     * SQLITE_LOCKED（实测见 evidence/r1/backup/probe.txt），所以顺序是
     * 「先 checkpoint → 再进写事务读库」，而不是反过来。
     */
    private suspend fun checkpointForExport(db: RecallDatabase): String = try {
        var detail = "unknown"
        db.useWriterConnection { connection ->
            connection.usePrepared("PRAGMA wal_checkpoint(TRUNCATE)") { statement ->
                if (statement.step()) {
                    val busy = runCatching { statement.getInt(0) }.getOrDefault(-1)
                    val logFrames = runCatching { statement.getInt(1) }.getOrDefault(-1)
                    val checkpointed = runCatching { statement.getInt(2) }.getOrDefault(-1)
                    detail = "ok busy=$busy log=$logFrames checkpointed=$checkpointed"
                } else {
                    detail = "ok(no-row)"
                }
            }
        }
        detail
    } catch (t: Throwable) {
        "failed:${t::class.simpleName}:${t.message}"
    }

    // ────────────────────────────────────────────────────────────────────────────
    // 校验（内存版，保留向后兼容；大包恢复请用 restore()）
    // ────────────────────────────────────────────────────────────────────────────

    /**
     * 读取并校验备份，**不碰**活库。
     *
     * 这个重载会把媒体读进内存（`Map<String, ByteArray>`），只为兼容既有调用点；
     * 真正的恢复入口 [restore] 全程落磁盘、不整包进内存。
     */
    fun verify(openInput: () -> InputStream): RestoreResult {
        val work = File(baseDir, "verify-${UUID.randomUUID()}")
        try {
            work.mkdirs()
            val archive = File(work, "archive.zip")
            openInput().use { copyArchive(it, archive, work) }
            val staged = File(work, "staged")
            return when (val validation = validator.validate(archive, staged)) {
                is ArchiveValidation.Rejected -> RestoreResult.Corrupt(
                    validation.rejection.detail,
                    validation.rejection.code,
                )

                is ArchiveValidation.Ok -> {
                    val data = try {
                        json.decodeFromString(
                            BackupData.serializer(),
                            validation.dataFile.readText(Charsets.UTF_8),
                        )
                    } catch (e: Exception) {
                        return RestoreResult.Corrupt(
                            "data.json 无法解析：${e.message}",
                            BackupRejectReason.DATA_INVALID,
                        )
                    }
                    BackupConsistency.checkEntities(data, validation)?.let {
                        return RestoreResult.Corrupt(it.detail, it.code)
                    }
                    BackupConsistency.checkManifestCounts(validation.manifest, data)?.let {
                        return RestoreResult.Corrupt(it.detail, it.code)
                    }
                    val media = LinkedHashMap<String, ByteArray>(validation.media.size * 2)
                    for (entry in validation.media) {
                        media[entry.archivePath] = entry.file.readBytes()
                    }
                    RestoreResult.Verified(data, media)
                }
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun copyArchive(input: InputStream, target: File, workDir: File) {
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
        if (workDir.exists().not()) workDir.mkdirs()
    }

    // ────────────────────────────────────────────────────────────────────────────
    // 兼容老 API：临时库重建 / 换文件 / 写媒体
    // ────────────────────────────────────────────────────────────────────────────

    /**
     * 把已校验的负载重建进一个临时库，核对行数后返回统计。
     *
     * 这是 R1 之前的入口，**不含** journal 提交协议与世代；完整恢复请用 [restore]。
     */
    suspend fun restoreIntoScratch(
        verified: RestoreResult.Verified,
        scratchDbProvider: (File) -> RecallDatabase,
        scratchFile: File,
    ): RestoreReport {
        val db = scratchDbProvider(scratchFile)
        try {
            db.withWriteTransaction {
                insertInto(db.backupDao(), verified.data, pageSize)
            }
            val dao = db.backupDao()
            val counts = RestoreReport(
                lexemes = dao.countLexemes(),
                senses = dao.countSenses(),
                cards = dao.countCards(),
                reviewEvents = dao.countReviewEvents(),
                mediaFiles = verified.media.size,
                preRestoreBackup = null,
            )
            if (counts.lexemes != verified.data.lexemes.size ||
                counts.senses != verified.data.senses.size ||
                counts.reviewEvents != verified.data.reviewEvents.size
            ) {
                throw IllegalStateException("恢复后的行数与备份不一致，已中止")
            }
            return counts
        } finally {
            db.close()
        }
    }

    /** 复制活库为安全副本，再用临时库替换它（R1 之前的简易实现，保留以兼容老用例）。 */
    fun swapDatabases(scratchFile: File): String? {
        val stamp = timeProvider.nowUtcMillis()
        val safety = File(dbFile.parentFile, "${dbFile.name}.pre-restore-$stamp")
        if (dbFile.exists()) {
            dbFile.copyTo(safety, overwrite = true)
        }
        File(dbFile.path + "-wal").let { if (it.exists()) it.delete() }
        File(dbFile.path + "-shm").let { if (it.exists()) it.delete() }
        if (!scratchFile.renameTo(dbFile)) {
            scratchFile.copyTo(dbFile, overwrite = true)
            scratchFile.delete()
        }
        return safety.takeIf { it.exists() }?.absolutePath
    }

    /**
     * 把校验过的媒体字节写进媒体目录（内容寻址路径）。
     *
     * 目标已存在且内容不同 → 抛 [BackupRejectReason.ILLEGAL_OVERWRITE]，绝不静默覆盖。
     */
    fun writeMedia(verified: RestoreResult.Verified) {
        for ((path, bytes) in verified.media) {
            val relative = BackupPaths.MEDIA_PREFIX + path.removePrefix(BackupPaths.MEDIA_PREFIX)
            val target = mediaStore.fileFor(relative)
            target.parentFile?.mkdirs()
            val sha = mediaStore.sha256Hex(bytes)
            if (target.isFile && !BackupArchiveValidator.canWriteWithoutOverwrite(target, sha)) {
                throw BackupRejection(
                    BackupRejectReason.ILLEGAL_OVERWRITE,
                    "目标位置已存在同路径但内容不同的文件，拒绝覆盖：$relative",
                )
            }
            val tmp = mediaStore.tempFile("restore")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    fun scratchFile(): File = File(baseDir, "restore-scratch.db")

    // ────────────────────────────────────────────────────────────────────────────
    // R01 完整恢复入口
    // ────────────────────────────────────────────────────────────────────────────

    /**
     * 完整恢复：暂存 → 校验 → 临时库 → 空间检查 → 提交协议 → 世代。
     *
     * 返回的 [RestoreOutcome.Committed.diff] 是**真实差异**（前后行数与内容哈希），
     * 因此不会出现「数据变了却说没变」。
     */
    suspend fun restore(input: InputStream, request: RestoreRequest): RestoreOutcome =
        protocol.restore(input, request)

    /**
     * **启动恢复屏障**（R2-01）：单飞 + 幂等 + 可被多个调用方 await。
     *
     * App 必须在第一次数据库访问之前调用它（或调用 [requireWritable]），否则「进程被杀」留下的
     * 半交换现场没人处理。判不出来时返回 [RecoveryOutcome.Indeterminate]，状态为
     * [RecoveryState.Blocked]，此时 [requireWritable] 会抛 [DatabaseBlockedException]。
     */
    suspend fun awaitRecovery(openLiveDatabase: (() -> RecallDatabase)? = null): RecoveryOutcome =
        protocol.awaitRecovery(openLiveDatabase)

    /** 兼容旧名字：等价于 [awaitRecovery]。 */
    suspend fun recoverIfNeeded(openLiveDatabase: (() -> RecallDatabase)? = null): RecoveryOutcome =
        protocol.awaitRecovery(openLiveDatabase)

    /** 当前屏障状态（非阻塞）。 */
    fun recoveryState(): RecoveryState = protocol.currentState()

    /** 写库前的闸门：未跑恢复则先 await；阻断态抛 [DatabaseBlockedException]。 */
    suspend fun requireWritable(openLiveDatabase: (() -> RecallDatabase)? = null) {
        protocol.requireWritable(openLiveDatabase)
    }

    /** journal 文件位置（供 UI/日志展示与人工排障）。 */
    fun journalDirectory(): File = protocol.journal.dir

    /** 当前活库的内容指纹（测试与「恢复是否真的改变了数据」的自检用）。 */
    suspend fun fingerprint(): DbFingerprint = fingerprintOf(databaseProvider(), json, pageSize)
}
