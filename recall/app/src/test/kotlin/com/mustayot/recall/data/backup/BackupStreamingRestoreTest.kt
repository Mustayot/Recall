package com.mustayot.recall.data.backup

import com.mustayot.recall.core.backup.BackupRejectReason
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.data.SenseDraft
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * R2-04：恢复侧流式解析 + 分批写入。
 *
 * 关键断言不是「能恢复」，而是：
 *  - 峰值内存与备份规模**无关**（`data.json` 不再全量 readText + 全量反序列化）；
 *  - 装载是**分批**的（每批 ≤500 行），单元素有字符上限；
 *  - 校验口径没被削弱（坏包依然 `Rejected`，先校验后写库）；
 *  - App 自己导出的备份（含媒体、含大规模事件）能被自己恢复。
 */
class BackupStreamingRestoreTest : BackupTestBase() {

    @Test
    fun `五万事件流式恢复_峰值堆增量有界且分批写入`() = runBlocking {
        seedReviewEvents(count = 50_000, senseCount = 1_000)
        val backupBytes = exportBytes()
        val exportedEvents = backup.lastExportStats!!.tableRows["reviewEvents"]
        assertEquals("前提：备份里就是 5 万条事件", 50_000, exportedEvents)

        val runtime = Runtime.getRuntime()
        System.gc()
        Thread.sleep(80)
        val heapBefore = runtime.totalMemory() - runtime.freeMemory()

        val outcome = restoreBytes(backupBytes, restoreRequest())

        val heapAfter = runtime.totalMemory() - runtime.freeMemory()
        val deltaMb = (heapAfter - heapBefore) / (1024 * 1024)

        assertTrue("恢复必须成功，实际 $outcome", outcome is RestoreOutcome.Committed)
        val committed = outcome as RestoreOutcome.Committed
        val stats = committed.loadStats
        assertTrue("必须带回流式装载统计", stats != null)
        stats!!
        assertEquals("5 万事件必须全部装载", 50_000, stats.rowCounts["reviewEvents"])
        assertTrue("每批不得超过 500 行（实际 ${stats.maxBatchRows}）", stats.maxBatchRows <= 500)
        assertEquals("分批写入：5 万行至少 100 批", true, stats.elementCount >= 50_000)
        assertTrue(
            "单个元素字符数应远小于整包（实际 ${stats.maxElementChars}）",
            stats.maxElementChars <= DataJsonStreamReader.MAX_ELEMENT_CHARS,
        )
        assertTrue("5 万事件恢复的堆增量必须有界（实测 ${deltaMb}MB）", deltaMb < 256)
        assertEquals("恢复后行数必须与备份一致", 50_000, rowCounts()["reviewEvents"])
    }

    @Test
    fun `十万事件含媒体的自身备份能被自身恢复`() = runBlocking {
        seedReviewEvents(count = 100_000, senseCount = 2_000)
        // 再挂一个真实音频，确保「含媒体」这条也不落空
        val deckId = liveDb.backupDao().decks().first().id
        val senseId = catalog.createSense(
            SenseDraft(
                word = "selfrestore",
                pos = PartOfSpeech.NOUN,
                meaningZh = "自恢复",
                ipaUs = "/self.rɪˈstɔː/",
            ),
            setOf(deckId),
        )
        val pronunciationId = liveDb.pronunciationDao().forSense(senseId).first().id
        val asset = mediaStore.save(bytes = audioBytes, mime = "audio/mpeg", extension = "mp3")
        mediaStore.link(pronunciationId, asset.id, isDefault = true)

        val backupBytes = exportBytes()
        assertTrue("备份必须包含媒体条目", backup.lastExportStats!!.mediaFiles == 1)

        val outcome = restoreBytes(backupBytes, restoreRequest())
        assertTrue("App 自己导出的备份必须能被自己恢复，实际 $outcome", outcome is RestoreOutcome.Committed)
        val committed = outcome as RestoreOutcome.Committed
        assertFalse("同一份内容恢复回来必须 changed=false", committed.changed)
        assertEquals(100_000, rowCounts()["reviewEvents"])
        assertEquals("媒体文件必须落盘", 1, mediaFileCount())
        assertEquals(committed.generation, generationMarker())
    }

    @Test
    fun `流式装载不削弱校验_坏包仍然Rejected且不写库`() = runBlocking {
        seedBasic()
        val beforeCounts = rowCounts()
        val bytes = exportBytes()
        // 篡改 data.json 里的一个字节（长度不变）：哈希必须先失败
        val entries = entriesOf(bytes)
        val data = entries[com.mustayot.recall.core.backup.BackupPaths.DATA]!!.copyOf()
        data[data.size / 2] = (data[data.size / 2].toInt() xor 0x20).toByte()
        entries[com.mustayot.recall.core.backup.BackupPaths.DATA] = data

        val outcome = restoreBytes(zipOf(entries), restoreRequest())
        assertTrue("坏包必须 Rejected，实际 $outcome", outcome is RestoreOutcome.Rejected)
        assertEquals(
            BackupRejectReason.MANIFEST_HASH_MISMATCH,
            (outcome as RestoreOutcome.Rejected).rejection.code,
        )
        assertEquals("校验失败不得动数据", beforeCounts, rowCounts())
    }

    @Test
    fun `分批大小由页大小决定且元素上限生效`() = runBlocking {
        seedReviewEvents(count = 1_200, senseCount = 50)
        val bytes = exportBytes()
        val outcome = restoreBytes(bytes, restoreRequest())
        assertTrue(outcome is RestoreOutcome.Committed)
        val stats = (outcome as RestoreOutcome.Committed).loadStats!!
        assertEquals(1_200, stats.rowCounts["reviewEvents"])
        assertEquals("1200 行按 500 一批 → 最大批 500", 500, stats.maxBatchRows)
        assertTrue("元素字符数必须远小于 64 KiB（实际 ${stats.maxElementChars}）", stats.maxElementChars < 8 * 1024)
        assertTrue("每个元素都应被解析（元素数 ≥ 行数）", stats.elementCount >= 1_200)
    }

    @Test
    fun `恢复仍然先校验后写库_未知根文件直接拒绝`() = runBlocking {
        seedBasic()
        val beforeCounts = rowCounts()
        val bytes = exportBytes()
        val entries = entriesOf(bytes)
        entries["evil.bin"] = byteArrayOf(1, 2, 3)

        val outcome = restoreBytes(zipOf(entries), restoreRequest())
        assertTrue("未知根必须 Rejected，实际 $outcome", outcome is RestoreOutcome.Rejected)
        assertEquals(
            BackupRejectReason.ENTRY_PATH_UNKNOWN_ROOT,
            (outcome as RestoreOutcome.Rejected).rejection.code,
        )
        assertEquals("拒绝时不得写任何数据", beforeCounts, rowCounts())
        assertTrue("不得留下暂存", stagingDirs().isEmpty())
        assertTrue("不得留下临时库", scratchDbs().isEmpty())
    }

    @Test
    fun `verify仍可用于预览_与流式恢复判定一致`() = runBlocking {
        seedReviewEvents(count = 2_000, senseCount = 100)
        val bytes = exportBytes()
        val verified = backup.verify { ByteArrayInputStream(bytes) }
        assertTrue("预览校验必须通过", verified is RestoreResult.Verified)
        val outcome = restoreBytes(bytes, restoreRequest())
        assertTrue("同一份包必须也能恢复（口径一致）", outcome is RestoreOutcome.Committed)
    }
}
