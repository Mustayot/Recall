package com.mustayot.recall.data.backup

import com.mustayot.recall.core.backup.BackupLimits
import com.mustayot.recall.core.backup.BackupPaths
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.data.SenseDraft
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * 「自己刚做的备份，App 说它是坏的」回归（R01/R02 判错方向）。
 *
 * 真实现场：`PerfScaleTest` 用 5k 词义 / 15k 卡片 / **10 万条**复习事件导出一份合法备份，
 * 紧接着对同一个文件调 `verify`，返回 `Corrupt`。
 *
 * 根因：导出的 `data.json` 在大库上会超过校验端给 `data.json` 设的条目上限（旧值 64 MiB，
 * 而 10 万条事件的 JSON 实测约 70 MB）——**导出端不检查、校验端死守上限**，两边口径不一致，
 * 于是 App 把自己产出的合法备份判成坏的。
 *
 * 修法：
 *  1. 上限按实测放大到 `BackupLimits.MAX_DATA_ENTRY_BYTES`（256 MiB），并且导出端与校验端
 *     **共用同一个** `BackupLimits.limitForEntry()`；
 *  2. 导出端写入时自查：一旦超过该上限就直接失败（带明确原因），绝不产出一个「自己判坏」的包。
 *
 * 这组用例锁死三件事：媒体为空 / 非空两种形态都必须能往返；十万事件规模不能退化；
 * `verify` 与 `restore` 用同一套校验（能恢复的包绝不能被 verify 说坏）。
 */
class BackupSelfRoundTripTest : BackupTestBase() {

    /**
     * 给当前库造一条「带音频」的词义（走真实仓储路径：lexeme + sense + pronunciation + media_assets）。
     *
     * 用于「媒体非空」形态；`seedReviewEvents` 造的 lexeme 没有 pronunciation，不能直接挂音频。
     */
    private suspend fun seedSenseWithMedia(): String {
        val deckId = liveDb.backupDao().decks().first().id
        val senseId = catalog.createSense(
            SenseDraft(
                word = "mediaword",
                pos = PartOfSpeech.NOUN,
                meaningZh = "带音频的词",
                ipaUs = "/ˈmiː.di.ə.wɜːd/",
            ),
            setOf(deckId),
        )
        val pronunciationId = liveDb.pronunciationDao().forSense(senseId).first().id
        val asset = mediaStore.save(bytes = audioBytes, mime = "audio/mpeg", extension = "mp3")
        mediaStore.link(pronunciationId, asset.id, isDefault = true)
        return asset.relativePath
    }

    @Test
    fun `大规模备份_媒体为空时导出后校验必须通过`() = runBlocking {
        seedReviewEvents(count = 6_000, senseCount = 200)
        assertEquals("命中现场前提：媒体目录为空", 0, mediaFileCount())

        val bytes = exportBytes()
        val stats = backup.lastExportStats!!
        assertEquals("空媒体也必须有 2 个条目（data.json + manifest.json）", 2, stats.entryCount)
        assertEquals(0, stats.mediaFiles)

        val verified = backup.verify { ByteArrayInputStream(bytes) }
        assertTrue("媒体为空的合法备份必须校验通过，实际 $verified", verified is RestoreResult.Verified)
        assertEquals(6_000, (verified as RestoreResult.Verified).data.reviewEvents.size)
    }

    @Test
    fun `大规模备份_媒体非空时导出后校验必须通过`() = runBlocking {
        seedReviewEvents(count = 6_000, senseCount = 200)
        seedSenseWithMedia()

        val bytes = exportBytes()
        val stats = backup.lastExportStats!!
        assertEquals("data.json + 1 个媒体 + manifest.json", 3, stats.entryCount)

        val verified = backup.verify { ByteArrayInputStream(bytes) }
        assertTrue("媒体非空的合法备份必须校验通过，实际 $verified", verified is RestoreResult.Verified)
        verified as RestoreResult.Verified
        assertEquals(6_000, verified.data.reviewEvents.size)
        assertEquals(1, verified.media.size)
    }

    @Test
    fun `十万事件规模导出后必须仍然通过校验_防止自查判坏`() = runBlocking {
        seedReviewEvents(count = 100_000, senseCount = 5_000)

        val bytes = exportBytes()
        val stats = backup.lastExportStats!!
        val limit = BackupLimits.limitForEntry(BackupPaths.DATA)
        assertTrue(
            "10 万事件的 data.json 实测 ${stats.dataBytes} 字节，上限 $limit",
            stats.dataBytes in 1..limit,
        )
        assertTrue("十万事件的 data.json 应该远大于 1 MiB（确认真的写进去了）", stats.dataBytes > 1024 * 1024)

        val verified = backup.verify { ByteArrayInputStream(bytes) }
        assertTrue(
            "十万事件的大库备份也必须校验通过（这正是当初被判 Corrupt 的场景），实际 $verified",
            verified is RestoreResult.Verified,
        )
        assertEquals(100_000, (verified as RestoreResult.Verified).data.reviewEvents.size)
    }

    @Test
    fun `verify与restore用同一套校验_能恢复的包绝不能被verify说坏`() = runBlocking {
        // 形态一：媒体为空
        seedReviewEvents(count = 5_000, senseCount = 100)
        val emptyMediaBytes = exportBytes()
        val verifyEmpty = backup.verify { ByteArrayInputStream(emptyMediaBytes) }
        assertTrue("媒体为空：verify 必须通过，实际 $verifyEmpty", verifyEmpty is RestoreResult.Verified)
        val restoreEmpty = restoreBytes(emptyMediaBytes, restoreRequest())
        assertTrue("媒体为空：verify 通过就必须能恢复，实际 $restoreEmpty", restoreEmpty is RestoreOutcome.Committed)

        // 形态二：媒体非空
        seedSenseWithMedia()
        val withMediaBytes = exportBytes()
        val verifyWithMedia = backup.verify { ByteArrayInputStream(withMediaBytes) }
        assertTrue("媒体非空：verify 必须通过，实际 $verifyWithMedia", verifyWithMedia is RestoreResult.Verified)
        val restoreWithMedia = restoreBytes(withMediaBytes, restoreRequest())
        assertTrue(
            "媒体非空：verify 通过就必须能恢复，实际 $restoreWithMedia",
            restoreWithMedia is RestoreOutcome.Committed,
        )
        assertEquals("恢复后媒体文件必须在位", 1, mediaFileCount())
    }

    @Test
    fun `小库往返仍然只写两个条目`() = runBlocking {
        val deck = catalog.createDeck("小库")
        catalog.createSense(
            SenseDraft(word = "single", pos = PartOfSpeech.NOUN, meaningZh = "单个", ipaUs = "/ˈsɪŋ.ɡəl/"),
            setOf(deck.id),
        )
        val bytes = exportBytes()
        assertEquals(2, backup.lastExportStats!!.entryCount)
        assertTrue(backup.verify { ByteArrayInputStream(bytes) } is RestoreResult.Verified)
    }
}
