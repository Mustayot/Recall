package com.mustayot.recall.data.backup

import com.mustayot.recall.core.backup.BackupRejectReason
import com.mustayot.recall.core.backup.BackupRejection
import com.mustayot.recall.core.backup.RestoreJournalHistory
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.data.SenseDraft
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

/**
 * R01 第 3~6 条 + R2-01：媒体/临时库暂存、磁盘空间检查、可恢复提交协议、启动恢复、真实差异报告。
 *
 * R2-01 起 journal 从数据库表搬到 `files/restore-journal/active.json`（文件），
 * 所以「模拟进程被杀」的现场也改成**写文件 journal**；断言口径不变，只是证据来源换了地方。
 */
class BackupRestoreProtocolTest : BackupTestBase() {

    private suspend fun addExtraSenses(count: Int, deckId: String) {
        repeat(count) { index ->
            catalog.createSense(
                SenseDraft(
                    word = "extra-$index",
                    pos = PartOfSpeech.NOUN,
                    meaningZh = "额外词义 $index",
                    ipaUs = "/ˈek.strə/",
                ),
                setOf(deckId),
            )
        }
    }

    // ---------------------------------------------------------------- 差异报告

    @Test
    fun `恢复内容不同的备份_报告changed为true且行数确实变了`() = runBlocking {
        val seed = seedBasic()
        val backupBytes = exportBytes()
        addExtraSenses(3, seed.deckId)
        val beforeCounts = rowCounts()
        assertEquals("应先有 5 条词义", 5, beforeCounts["senses"])

        val outcome = restoreBytes(backupBytes, restoreRequest())
        assertTrue("恢复应成功，实际 $outcome", outcome is RestoreOutcome.Committed)
        val committed = outcome as RestoreOutcome.Committed

        assertTrue("内容不同必须报 changed=true（不许谎报没变）", committed.changed)
        assertEquals("恢复前 5 条词义", 5, committed.diff.tableDeltas.getValue("senses").first)
        assertEquals("恢复后 2 条词义", 2, committed.diff.tableDeltas.getValue("senses").second)
        assertTrue("senses 必须出现在变化表清单里", "senses" in committed.diff.changedTables)

        val afterCounts = rowCounts()
        assertEquals("恢复后活库词义数必须等于备份里的 2", 2, afterCounts["senses"])
        assertEquals("媒体实体必须恢复到备份里的 1 条", 1, afterCounts["mediaAssets"])
        assertEquals("媒体文件必须真的落盘", 1, mediaFileCount())
    }

    @Test
    fun `恢复相同内容的备份_不谎报changed且世代仍然推进`() = runBlocking {
        val seed = seedBasic()
        val backupBytes = exportBytes()

        val first = restoreBytes(backupBytes, restoreRequest())
        assertTrue(first is RestoreOutcome.Committed)
        assertFalse("内容一模一样的备份必须报 changed=false", (first as RestoreOutcome.Committed).changed)
        val firstGeneration = first.generation
        assertEquals("数据库世代必须与媒体世代一致", firstGeneration, dbGeneration())
        assertEquals(firstGeneration, generationMarker())

        addExtraSenses(2, seed.deckId)
        val second = restoreBytes(backupBytes, restoreRequest())
        assertTrue(second is RestoreOutcome.Committed)
        assertTrue("恢复不同内容必须 changed=true", (second as RestoreOutcome.Committed).changed)
        assertTrue("世代必须单调递增", second.generation > firstGeneration)

        val third = restoreBytes(backupBytes, restoreRequest())
        assertTrue(third is RestoreOutcome.Committed)
        assertFalse("内容相同必须 changed=false", (third as RestoreOutcome.Committed).changed)
    }

    @Test
    fun `恢复成功后_不留暂存且pre_restore被清理`() = runBlocking {
        seedBasic()
        val backupBytes = exportBytes()
        val outcome = restoreBytes(backupBytes, restoreRequest())
        assertTrue(outcome is RestoreOutcome.Committed)

        assertTrue("暂存目录必须清理干净：${stagingDirs()}", stagingDirs().isEmpty())
        assertTrue("临时库必须清理干净：${scratchDbs()}", scratchDbs().isEmpty())
        assertTrue("成功时 pre-restore 副本应删除：${preRestoreDbFiles()}", preRestoreDbFiles().isEmpty())
        assertFalse("成功收尾后 active journal 必须清掉", hasActiveJournal())
        val history = readCommittedHistory()
        assertNotNull("必须留下 last-committed.json 供交叉核对", history)
        assertEquals(RestoreJournalHistory.OUTCOME_COMMITTED, history!!.outcome)
        assertEquals((outcome as RestoreOutcome.Committed).generation, history.generation)
    }

    // ---------------------------------------------------------------- 空间检查

    @Test
    fun `磁盘空间不足_返回InsufficientSpace且不动任何数据`() = runBlocking {
        val seed = seedBasic()
        val backupBytes = exportBytes()
        addExtraSenses(2, seed.deckId)
        val beforeCounts = rowCounts()
        val beforeGeneration = dbGeneration()
        val beforeMarker = generationMarker()

        val outcome = restoreBytes(backupBytes, restoreRequest(availableBytes = 1024))
        assertTrue("空间不足必须返回 InsufficientSpace，实际 $outcome", outcome is RestoreOutcome.InsufficientSpace)
        val insufficient = outcome as RestoreOutcome.InsufficientSpace
        assertTrue("需求字节应大于 0", insufficient.requiredBytes > 0)
        assertEquals(1024L, insufficient.availableBytes)

        assertEquals("现有数据必须一点没动", beforeCounts, rowCounts())
        assertEquals(beforeGeneration, dbGeneration())
        assertEquals(beforeMarker, generationMarker())
        assertTrue("不得留下暂存残留：${stagingDirs()}", stagingDirs().isEmpty())
        assertTrue("不得留下临时库残留：${scratchDbs()}", scratchDbs().isEmpty())
        assertEquals(
            "失败要留痕（文件 journal 的历史里记 FAILED）",
            RestoreJournalHistory.OUTCOME_FAILED,
            readCommittedHistory()?.outcome,
        )
        assertFalse("失败收尾后不应留下 active journal", hasActiveJournal())
    }

    // ---------------------------------------------------------------- 故障注入（同进程）

    @Test
    fun `SWAPPING前抛异常_回滚且世代不变`() = runBlocking {
        val seed = seedBasic()
        val backupBytes = exportBytes()
        addExtraSenses(2, seed.deckId)
        val beforeCounts = rowCounts()
        val beforeGeneration = dbGeneration()
        val beforeMarker = generationMarker()
        val points = mutableListOf<String>()

        val outcome = restoreBytes(
            backupBytes,
            restoreRequest(faultAt = RestoreFaultPoint.BEFORE_SWAP, onFault = { points += it }),
        )
        assertTrue("交换前失败必须显式 Failed（数据未动，不冒充已回滚），实际 $outcome", outcome is RestoreOutcome.Failed)
        assertTrue("故障点必须被触发：$points", points.contains(RestoreFaultPoint.BEFORE_SWAP))

        assertEquals("回滚后数据必须与恢复前完全一致", beforeCounts, rowCounts())
        assertEquals(beforeGeneration, dbGeneration())
        assertEquals(beforeMarker, generationMarker())
        assertTrue(stagingDirs().isEmpty())
        assertTrue(preRestoreDbFiles().isEmpty())
        assertEquals(RestoreJournalHistory.OUTCOME_FAILED, readCommittedHistory()?.outcome)
    }

    @Test
    fun `SWAPPING后抛异常_库与媒体一起回滚且世代一致`() = runBlocking {
        val seed = seedBasic()
        val backupBytes = exportBytes()
        addExtraSenses(2, seed.deckId)
        val beforeCounts = rowCounts()
        val beforeGeneration = dbGeneration()
        val beforeMarker = generationMarker()
        val beforeMediaFiles = mediaFileCount()

        val outcome = restoreBytes(
            backupBytes,
            restoreRequest(faultAt = RestoreFaultPoint.AFTER_SWAP),
        )
        assertTrue("最危险窗口的异常也必须回滚，实际 $outcome", outcome is RestoreOutcome.RolledBack)

        assertEquals("库内容必须回到恢复前", beforeCounts, rowCounts())
        assertEquals("媒体文件数必须回到恢复前", beforeMediaFiles, mediaFileCount())
        assertEquals("世代不得推进", beforeGeneration, dbGeneration())
        assertEquals("媒体世代标记不得变", beforeMarker, generationMarker())
        assertEquals(
            "库世代与媒体世代必须一致（不能一个回滚了另一个没回滚）",
            dbGeneration(),
            generationMarker(),
        )
        assertTrue(stagingDirs().isEmpty())
        assertEquals(RestoreJournalHistory.OUTCOME_FAILED, readCommittedHistory()?.outcome)
    }

    @Test
    fun `数据库已换但媒体没换时崩溃_回滚能同时恢复两边`() = runBlocking {
        val seed = seedBasic()
        val backupBytes = exportBytes()
        addExtraSenses(2, seed.deckId)
        val beforeCounts = rowCounts()
        val beforeMediaFiles = mediaFileCount()

        val outcome = restoreBytes(
            backupBytes,
            restoreRequest(faultAt = RestoreFaultPoint.AFTER_DB_SWAP),
        )
        assertTrue("db 已换、媒体未换的中间态也必须能回滚，实际 $outcome", outcome is RestoreOutcome.RolledBack)
        assertEquals(beforeCounts, rowCounts())
        assertEquals(beforeMediaFiles, mediaFileCount())
        assertEquals(dbGeneration(), generationMarker())
    }

    // ---------------------------------------------------------------- 启动恢复（文件 journal 现场）

    @Test
    fun `启动恢复_STAGING阶段_清理暂存并留痕且幂等`() = runBlocking {
        seedBasic()
        val beforeCounts = rowCounts()
        val staging = File(baseDir, "restore-staging-crash-staging").also { it.mkdirs() }
        File(staging, "archive.zip").writeBytes(byteArrayOf(1, 2, 3))
        writeActiveJournal(
            journalRecord(id = "crash-staging", phase = RestorePhase.STAGING, stagingDir = staging),
        )

        val outcome = backup.awaitRecovery { reopenLive() }
        assertTrue("应回滚，实际 $outcome", outcome is RecoveryOutcome.RolledBack)
        assertFalse("暂存目录必须删掉", staging.exists())
        assertEquals("现有数据不得被改", beforeCounts, rowCounts())
        assertFalse("active journal 必须清掉", hasActiveJournal())
        assertEquals(
            "清理也要留痕",
            RestoreJournalHistory.OUTCOME_ROLLED_BACK,
            readCommittedHistory()?.outcome,
        )

        val again = backup.awaitRecovery { reopenLive() }
        assertEquals("幂等：重复调用拿到与第一次相同的结论", outcome, again)
        assertEquals("重复调用后状态仍是可写", RecoveryState.Ready, backup.recoveryState())
    }

    @Test
    fun `启动恢复_SWAPPING阶段_按pre_restore副本回滚`() = runBlocking {
        val seed = seedBasic()
        val originalCounts = rowCounts()
        val preDb = File(dbFile().parentFile, "${dbFile().name}.pre-restore-12345")
        snapshotLiveDbTo(preDb)

        // 把活库改成不同内容，模拟「新库已经换上去一半」
        addExtraSenses(3, seed.deckId)
        assertEquals("模拟现场：活库已是另一份数据", 5, rowCounts()["senses"])

        val staging = File(baseDir, "restore-staging-crash-swapping").also { it.mkdirs() }
        writeActiveJournal(
            journalRecord(
                id = "crash-swapping",
                phase = RestorePhase.SWAPPING,
                stagingDir = staging,
                preRestoreDbPath = preDb,
                preRestoreMediaPath = File(baseDir, "media.pre-restore-12345"),
            ),
        )

        val outcome = backup.awaitRecovery { reopenLive() }
        assertTrue("SWAPPING 必须回滚，实际 $outcome", outcome is RecoveryOutcome.RolledBack)
        assertEquals("数据必须回到 pre-restore 那一份", originalCounts, rowCounts())
        assertEquals("恢复后世代与媒体标记仍一致", dbGeneration(), generationMarker())
        assertFalse("暂存目录必须清理", staging.exists())
        assertFalse("active journal 必须清掉", hasActiveJournal())
        // 恢复触发了 reopenLive()（重建含 BackupRepository 在内的全部仓储），所以要在新实例上
        // 走一次 requireWritable：它会把"已清场"的现场收敛成 Ready（等价于生产里容器的 gate）。
        backup.requireWritable { reopenLive() }
        assertEquals(RecoveryState.Ready, backup.recoveryState())
    }

    @Test
    fun `启动恢复_SWAPPING但缺pre_restore_保留现场不假装成功`() = runBlocking {
        seedBasic()
        val missing = File(dbFile().parentFile, "${dbFile().name}.pre-restore-404")
        val beforeCounts = rowCounts()
        writeActiveJournal(
            journalRecord(
                id = "crash-swapping-missing",
                phase = RestorePhase.SWAPPING,
                preRestoreDbPath = missing,
            ),
        )

        val outcome = backup.awaitRecovery { reopenLive() }
        assertTrue("不可判断时必须明确报出来，实际 $outcome", outcome is RecoveryOutcome.Indeterminate)
        assertEquals("不得动现有数据", beforeCounts, rowCounts())
        assertTrue("journal 必须保留现场", hasActiveJournal())
        val state = backup.recoveryState()
        assertTrue("必须阻断写入而不是静默放行，实际 $state", state is RecoveryState.Blocked)

        val error = runCatching { backup.requireWritable { reopenLive() } }.exceptionOrNull()
        assertTrue("阻断态下写库必须被拒绝，实际 $error", error is DatabaseBlockedException)
    }

    @Test
    fun `启动恢复_SWAPPED阶段_补齐世代标记并清理pre_restore`() = runBlocking {
        seedBasic()
        val preDb = File(dbFile().parentFile, "${dbFile().name}.pre-restore-777")
        preDb.writeText("old")
        val preMedia = File(baseDir, "media.pre-restore-777").also { it.mkdirs() }
        File(preMedia, "leftover.mp3").writeBytes(byteArrayOf(1))
        // 故意让媒体标记落后，模拟「库与媒体世代不一致」的收尾阶段
        File(mediaDir(), "generation.txt").writeText("1")

        writeActiveJournal(
            journalRecord(
                id = "crash-swapped",
                phase = RestorePhase.SWAPPED,
                preRestoreDbPath = preDb,
                preRestoreMediaPath = preMedia,
                targetGeneration = 9,
            ),
        )

        val outcome = backup.awaitRecovery { reopenLive() }
        assertTrue("SWAPPED 应续做收尾，实际 $outcome", outcome is RecoveryOutcome.Resumed)
        assertEquals(9L, dbGeneration())
        assertEquals("媒体世代标记必须补齐到与库一致", 9L, generationMarker())
        assertFalse("pre-restore 库副本必须清理", preDb.exists())
        assertFalse("pre-restore 媒体目录必须清理", preMedia.exists())
        assertFalse("active journal 必须清掉", hasActiveJournal())
        backup.requireWritable { reopenLive() }
        assertEquals(RecoveryState.Ready, backup.recoveryState())
    }

    @Test
    fun `世代不一致且无journal_必须Indeterminate并阻断且不改写标记`() = runBlocking {
        seedBasic()
        liveDb.restoreJournalDao().upsertGeneration(
            com.mustayot.recall.data.db.DataGenerationEntity(1, 4L, 4L, t0),
        )
        // 媒体标记故意落后（R1 那版会「自动修齐」，R2-01 §5 明令禁止）
        File(mediaDir(), "generation.txt").writeText("2")

        val outcome = backup.awaitRecovery { reopenLive() }
        assertTrue("世代不一致必须 Indeterminate，实际 $outcome", outcome is RecoveryOutcome.Indeterminate)
        assertEquals("禁止改写媒体标记来掩盖不一致", "2", File(mediaDir(), "generation.txt").readText().trim())
        assertEquals(4L, dbGeneration())
        assertTrue("状态必须阻断", backup.recoveryState() is RecoveryState.Blocked)
        val error = runCatching { backup.requireWritable { reopenLive() } }.exceptionOrNull()
        assertTrue(error is DatabaseBlockedException)
    }

    // ---------------------------------------------------------------- 非法覆盖

    @Test
    fun `非法覆盖_同路径内容不同时拒绝写入媒体`() = runBlocking {
        seedBasic()
        val backupBytes = exportBytes()
        val verified = backup.verify { ByteArrayInputStream(backupBytes) }
        assertTrue(verified is RestoreResult.Verified)
        val asset = (verified as RestoreResult.Verified).data.mediaAssets.single()

        val target = mediaStore.fileFor(asset.relativePath)
        target.parentFile?.mkdirs()
        target.writeBytes(byteArrayOf(9, 9, 9, 9))

        val error = runCatching { backup.writeMedia(verified) }.exceptionOrNull()
        assertTrue("必须抛 BackupRejection，实际 $error", error is BackupRejection)
        assertEquals(
            BackupRejectReason.ILLEGAL_OVERWRITE,
            (error as BackupRejection).code,
        )
        assertTrue(
            "被拒绝时原文件不得被覆盖",
            target.readBytes().contentEquals(byteArrayOf(9, 9, 9, 9)),
        )
    }
}
