package com.mustayot.recall.data.backup

import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.data.SenseDraft
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * F3：回滚动作本身失败时，必须保留现场（active journal、pre-restore 副本）并阻断写入，
 * 不得清 journal、不得 reopen 活库、不得把状态放行成 Ready。
 *
 * 用 [BackupRestoreProtocol.rollbackFaultInjector] 注入「回滚抛异常」，分别覆盖：
 *  1. 启动恢复路径（`awaitRecovery` → `rollbackSwapping`）；
 *  2. 提交阶段路径（`restore` 异常 → `rollback`）。
 */
class RollbackFailureTest : BackupTestBase() {

    @Test
    fun `启动恢复_回滚抛异常_保留现场并阻断写入`() = runBlocking {
        seedBasic()
        val preDb = File(dbFile().parentFile, "${dbFile().name}.pre-restore-f3-startup")
        snapshotLiveDbTo(preDb)
        writeActiveJournal(
            journalRecord(
                id = "f3-startup-rollback",
                phase = RestorePhase.SWAPPING,
                preRestoreDbPath = preDb,
                preRestoreMediaPath = File(baseDir, "media.pre-restore-f3-startup"),
            ),
        )

        backup.protocol.rollbackFaultInjector = { throw IllegalStateException("注入：启动回滚失败") }
        val outcome = backup.awaitRecovery { reopenLive() }

        assertTrue("回滚失败必须 Indeterminate，实际 $outcome", outcome is RecoveryOutcome.Indeterminate)
        assertTrue("状态必须 Blocked", backup.recoveryState() is RecoveryState.Blocked)
        assertTrue("active journal 必须保留现场", hasActiveJournal())
        assertTrue("pre-restore 副本必须保留", preDb.isFile)
        val error = runCatching { backup.requireWritable { reopenLive() } }.exceptionOrNull()
        assertTrue("阻断态写库必须被拒绝，实际 $error", error is DatabaseBlockedException)
    }

    @Test
    fun `提交阶段_回滚抛异常_保留journal与pre_restore并阻断`() = runBlocking {
        val seed = seedBasic()
        val backupBytes = exportBytes()
        // 让活库与备份不同，确保「回滚失败后现场仍在」的断言有意义
        catalog.createSense(
            SenseDraft(
                word = "keep-me-f3",
                pos = PartOfSpeech.NOUN,
                meaningZh = "回滚失败也必须留着",
                ipaUs = "/kiːp/",
            ),
            setOf(seed.deckId),
        )

        backup.protocol.rollbackFaultInjector = { throw IllegalStateException("注入：提交阶段回滚失败") }
        val outcome = restoreBytes(
            backupBytes,
            restoreRequest(faultAt = RestoreFaultPoint.AFTER_DB_SWAP),
        )

        assertTrue("提交阶段回滚失败必须 Failed，实际 $outcome", outcome is RestoreOutcome.Failed)
        val failed = outcome as RestoreOutcome.Failed
        assertTrue("失败原因要写明回滚失败：${failed.cause}", failed.cause.contains("回滚失败"))
        assertTrue("状态必须 Blocked", backup.recoveryState() is RecoveryState.Blocked)
        assertTrue("active journal 必须保留现场", hasActiveJournal())
        assertTrue("pre-restore 副本必须保留：${preRestoreDbFiles()}", preRestoreDbFiles().isNotEmpty())
        val error = runCatching { backup.requireWritable { reopenLive() } }.exceptionOrNull()
        assertTrue("阻断态写库必须被拒绝，实际 $error", error is DatabaseBlockedException)
    }
}
