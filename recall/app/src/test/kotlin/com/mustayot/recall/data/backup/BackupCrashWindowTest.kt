package com.mustayot.recall.data.backup

import com.mustayot.recall.core.backup.RestoreJournalStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R2-01(4)：文件级崩溃窗口。
 *
 * 每条用例都**真的动文件**（删库、写半截副本、让 rename 失败、把 journal 目录占成文件），
 * 不是靠改 generation 蒙混。断言口径是同一句话：**要么完整地回到 pre-restore，要么保留现场并阻断写入**。
 */
class BackupCrashWindowTest : BackupTestBase() {

    private fun deleteLiveDbFamily() {
        val db = dbFile()
        liveDb.close()
        db.delete()
        File(db.path + "-wal").delete()
        File(db.path + "-shm").delete()
        File(db.path + "-journal").delete()
        File(db.path + ".lck").delete()
    }

    @Test
    fun `旧库已删除新库未就位_启动恢复从pre_restore回滚`() = runBlocking {
        seedBasic()
        val before = rowCounts()
        val preDb = File(dbFile().parentFile, "${dbFile().name}.pre-restore-1001")
        snapshotLiveDbTo(preDb)

        // 崩溃窗口：旧库已删、新库还没 rename 过来 → databases 目录里根本没有 recall.db
        deleteLiveDbFamily()
        assertFalse("现场前提：活库文件已经不存在", dbFile().exists())

        writeActiveJournal(
            journalRecord(
                id = "win-old-db-gone",
                phase = RestorePhase.SWAPPING,
                preRestoreDbPath = preDb,
                preRestoreMediaPath = File(baseDir, "media.pre-restore-1001"),
            ),
        )

        val outcome = backup.awaitRecovery { reopenLive() }
        assertTrue("必须回滚而不是放弃，实际 $outcome", outcome is RecoveryOutcome.RolledBack)
        assertTrue("库文件必须回到原位", dbFile().isFile)
        assertEquals("数据必须完整回到 pre-restore 那一份", before, rowCounts())
        assertFalse("journal 必须收尾", hasActiveJournal())
    }

    @Test
    fun `pre_restore副本写了一半_必须Indeterminate并保留现场`() = runBlocking {
        seedBasic()
        val before = rowCounts()
        val preDb = File(dbFile().parentFile, "${dbFile().name}.pre-restore-1002")
        // 复制中断：只有前 8 KiB（SQLite 头 + 几页），不是一个可用的库
        preDb.writeBytes(dbFile().readBytes().copyOf(8 * 1024))

        writeActiveJournal(
            journalRecord(
                id = "win-half-copy",
                phase = RestorePhase.SWAPPING,
                preRestoreDbPath = preDb,
                preRestoreMediaPath = File(baseDir, "media.pre-restore-1002"),
            ),
        )

        val outcome = backup.awaitRecovery { reopenLive() }
        assertTrue("半截副本不可用于回滚，必须 Indeterminate，实际 $outcome", outcome is RecoveryOutcome.Indeterminate)
        assertTrue("现场必须保留（半截副本不能删）", preDb.isFile)
        assertTrue("journal 必须保留", hasActiveJournal())
        assertEquals("现有数据不得被这一半副本覆盖", before, rowCounts())
        assertTrue("必须阻断写入", backup.recoveryState() is RecoveryState.Blocked)
    }

    @Test
    fun `新库rename失败_回滚到pre_restore且数据不丢`() = runBlocking {
        val seed = seedBasic()
        val backupBytes = exportBytes()
        // 让活库与备份不同，这样「数据没丢」才有意义
        catalog.createSense(
            com.mustayot.recall.data.SenseDraft(
                word = "keep-me",
                pos = com.mustayot.recall.core.domain.PartOfSpeech.NOUN,
                meaningZh = "恢复前必须还在",
                ipaUs = "/kiːp/",
            ),
            setOf(seed.deckId),
        )
        val before = rowCounts()

        // rename 失败：只让「新库就位」这一步失败（暂存库文件名以 recall-staging- 开头）
        val failingOps = object : RestoreFileOps {
            override fun move(source: File, target: File): Boolean {
                if (source.name.startsWith("recall-staging-")) return false
                return DefaultRestoreFileOps.move(source, target)
            }

            override fun copyFile(source: File, target: File) =
                DefaultRestoreFileOps.copyFile(source, target)
        }

        val outcome = restoreBytes(backupBytes, restoreRequest(fileOps = failingOps))
        assertTrue("rename 失败必须回滚，实际 $outcome", outcome is RestoreOutcome.RolledBack)
        assertEquals("旧库被删掉的窗口里也必须能把数据还回来", before, rowCounts())
        assertTrue("库文件必须在位", dbFile().isFile)
        assertTrue("不得留下暂存残留", stagingDirs().isEmpty())
    }

    @Test
    fun `媒体已换库未换_启动恢复同时回滚两边`() = runBlocking {
        seedBasic()
        val beforeCounts = rowCounts()
        val beforeMedia = mediaFileCount()
        assertTrue("前提：至少有一个媒体文件", beforeMedia > 0)

        // 现场：媒体目录已经被挪到 pre-restore，新目录还没就位（media 目录不存在）
        val preDb = File(dbFile().parentFile, "${dbFile().name}.pre-restore-1003")
        snapshotLiveDbTo(preDb)
        val preMedia = File(baseDir, "media.pre-restore-1003")
        assertTrue(DefaultRestoreFileOps.move(mediaDir(), preMedia))
        assertFalse("media 目录此刻不存在", mediaDir().isDirectory)

        writeActiveJournal(
            journalRecord(
                id = "win-media-moved",
                phase = RestorePhase.SWAPPING,
                preRestoreDbPath = preDb,
                preRestoreMediaPath = preMedia,
            ),
        )

        val outcome = backup.awaitRecovery { reopenLive() }
        assertTrue("必须回滚，实际 $outcome", outcome is RecoveryOutcome.RolledBack)
        assertEquals(beforeCounts, rowCounts())
        assertEquals("媒体文件必须回到原位", beforeMedia, mediaFileCount())
        assertTrue("媒体目录必须存在", mediaDir().isDirectory)
    }

    @Test
    fun `媒体换了一半_启动恢复整目录回滚不留下半套`() = runBlocking {
        seedBasic()
        val beforeCounts = rowCounts()
        val beforeMedia = mediaFileCount()

        val preDb = File(dbFile().parentFile, "${dbFile().name}.pre-restore-1004")
        snapshotLiveDbTo(preDb)
        val preMedia = File(baseDir, "media.pre-restore-1004")
        assertTrue(DefaultRestoreFileOps.move(mediaDir(), preMedia))
        // 只搬回一半：模拟「媒体换到一半」
        mediaDir().mkdirs()
        File(mediaDir(), "half-swapped.mp3").writeBytes(byteArrayOf(1, 2, 3))

        writeActiveJournal(
            journalRecord(
                id = "win-media-half",
                phase = RestorePhase.SWAPPING,
                preRestoreDbPath = preDb,
                preRestoreMediaPath = preMedia,
            ),
        )

        val outcome = backup.awaitRecovery { reopenLive() }
        assertTrue("必须回滚，实际 $outcome", outcome is RecoveryOutcome.RolledBack)
        assertEquals(beforeCounts, rowCounts())
        assertEquals("媒体必须回到换之前那一整套", beforeMedia, mediaFileCount())
        assertFalse(
            "半套文件必须被整目录替换掉",
            File(mediaDir(), "half-swapped.mp3").exists(),
        )
    }

    @Test
    fun `journal写入失败_恢复直接JournalUnavailable且一个文件都不动`() = runBlocking {
        seedBasic()
        val before = rowCounts()
        val backupBytes = exportBytes()

        // 把 journal 目录这个位置占成普通文件 → 写 journal 必然失败
        File(baseDir, RestoreJournalStore.DIRECTORY_NAME).apply { parentFile.mkdirs() }.writeText("occupied")

        val outcome = restoreBytes(backupBytes, restoreRequest())
        assertTrue("journal 写不进去必须直接返回 JournalUnavailable，实际 $outcome", outcome is RestoreOutcome.JournalUnavailable)
        assertEquals("数据一点不能动", before, rowCounts())
        assertTrue("不得留下暂存残留", stagingDirs().isEmpty())
        assertTrue("不得留下临时库残留", scratchDbs().isEmpty())
        assertTrue("不得创建 pre-restore 副本", preRestoreDbFiles().isEmpty())
    }

    @Test
    fun `并发awaitRecovery_单飞且所有调用方拿到同一结论`() = runBlocking {
        seedBasic()
        val before = rowCounts()
        val preDb = File(dbFile().parentFile, "${dbFile().name}.pre-restore-1005")
        snapshotLiveDbTo(preDb)
        writeActiveJournal(
            journalRecord(
                id = "win-concurrent",
                phase = RestorePhase.SWAPPING,
                preRestoreDbPath = preDb,
                preRestoreMediaPath = File(baseDir, "media.pre-restore-1005"),
            ),
        )

        // 先捕获屏障实例再并发调用：`reopenLive()` 会重建 BackupRepository（等价于生产容器重建），
        // 不捕获的话后面的协程会读到新实例、各自再跑一遍恢复，违背「单飞 + 同一结论」的测试意图。
        val barrier = backup
        val results = (1..4).map {
            async { barrier.awaitRecovery { reopenLive() } }
        }.awaitAll()

        assertTrue(
            "每个调用方都必须拿到「已回滚」，实际 $results",
            results.all { it is RecoveryOutcome.RolledBack },
        )
        assertEquals("数据必须回到 pre-restore", before, rowCounts())
        assertFalse("journal 只需收尾一次", hasActiveJournal())
        backup.requireWritable { reopenLive() }
        assertEquals(RecoveryState.Ready, backup.recoveryState())
    }
}
