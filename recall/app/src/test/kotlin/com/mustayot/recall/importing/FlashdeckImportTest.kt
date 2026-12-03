package com.mustayot.recall.importing

import android.app.Application
import com.mustayot.recall.core.flashdeck.FlashdeckFileEntry
import com.mustayot.recall.core.flashdeck.FlashdeckLimits
import com.mustayot.recall.core.flashdeck.FlashdeckManifest
import com.mustayot.recall.core.flashdeck.FlashdeckPronunciationLink
import com.mustayot.recall.core.importing.ImportEntry as CoreImportEntry
import com.mustayot.recall.core.importing.ImportErrorCode
import com.mustayot.recall.core.importing.ImportLimits
import com.mustayot.recall.core.importing.ImportProtocol
import com.mustayot.recall.core.importing.ImportPronunciation
import com.mustayot.recall.core.importing.PromptIssueAction
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.AudioBinding
import com.mustayot.recall.data.AudioPayload
import com.mustayot.recall.data.CatalogRepository
import com.mustayot.recall.data.ImportRepository
import com.mustayot.recall.data.ImportResult
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.TestDatabase
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 覆盖契约：R05（多读音导入、音频与 `pronunciations.id` 逐一绑定、授权元数据往返）与
 * R03 在导入链路上的落地（HTML 冒充音频被拒、事务失败不留媒体文件、流式预览限额）。
 *
 * 验证方式：真实 Room3 库 + 真实 `MediaStore` 目录 + 真实 `.flashdeck` 包（内存 zip），
 * 断言 `pronunciation_media` 的行数、逐行字段，以及「导出 → 新库再导入」后的字段一致性。
 *
 * 已知局限：
 *  - 音频是**最小合法 OggS 头 + 填充字节**，只用于验证容器识别与绑定关系，不代表可听内容
 *    （真实可播放素材与人工试听属于发音单元 R08/R1-A）。
 *  - `.flashdeck` 包在内存里组装，因此本用例不验证"超大包不 OOM"；那条覆盖在 core 的
 *    `FlashdeckSecurityTest`（真实临时文件 + 堆增长断言）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FlashdeckImportTest {

    private lateinit var dbt: TestDatabase
    private lateinit var db: RecallDatabase
    private lateinit var time: MutableTimeProvider
    private lateinit var catalog: CatalogRepository
    private lateinit var mediaStore: MediaStore
    private lateinit var imports: ImportRepository
    private lateinit var mediaDir: File

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val t0: Long = ZonedDateTime.of(2026, 3, 10, 9, 0, 0, 0, zone).toInstant().toEpochMilli()

    private val readPresent: ByteArray = ogg("read-present")
    private val readPast: ByteArray = ogg("read-past")

    @Before
    fun setUp() {
        dbt = TestDatabase.create()
        db = dbt.db
        time = MutableTimeProvider(t0)
        catalog = CatalogRepository(db, time)
        mediaDir = TestDatabase.tempDir("import-flashdeck-media")
        mediaStore = MediaStore(mediaDir, db, time)
        imports = ImportRepository(db, catalog, mediaStore, time)
    }

    @After
    fun tearDown() {
        dbt.closeAndDelete()
        mediaDir.deleteRecursively()
    }

    // ------------------------------------------------------------------ 造包工具

    private data class AudioSpec(
        val entryIndex: Int,
        val pronunciationIndex: Int,
        val bytes: ByteArray,
        val spokenForm: String,
        val author: String = "Dvortygirl",
        val license: String = "public domain",
        val sourcePage: String = "https://commons.wikimedia.org/wiki/File:En-us-read.ogg",
        val apiSource: String = "commons",
    )

    private fun ogg(tag: String): ByteArray {
        val body = ("OggS" + tag + "\u0000").toByteArray(Charsets.ISO_8859_1)
        val out = ByteArray(128)
        System.arraycopy(body, 0, out, 0, body.size)
        return out
    }

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun entryJson(
        word: String,
        meaningZh: String,
        pronunciations: List<Pair<String, String?>>,
        promptEnToZh: String? = null,
        promptZhToEn: String? = null,
    ): String {
        val prons = pronunciations.joinToString(",") { (ipa, spokenForm) ->
            if (spokenForm == null) {
                """{"ipaUs":"$ipa","dialect":"en-US"}"""
            } else {
                """{"ipaUs":"$ipa","dialect":"en-US","spokenForm":"$spokenForm"}"""
            }
        }
        val prompts = buildString {
            if (promptEnToZh != null) append(""","promptEnToZh":"$promptEnToZh"""")
            if (promptZhToEn != null) append(""","promptZhToEn":"$promptZhToEn"""")
        }
        return """{"word":"$word","kind":"word","pos":"verb","meaningZh":"$meaningZh",""" +
            """"pronunciations":[$prons]$prompts}"""
    }

    private fun pack(deckName: String, entries: List<String>, audios: List<AudioSpec>): ByteArray {
        val deckJson = """{"format":"${ImportProtocol.FORMAT}","schemaVersion":1,"deck":{"name":"$deckName"},""" +
            """"entries":[${entries.joinToString(",")}]}"""
        val deckBytes = deckJson.toByteArray(Charsets.UTF_8)

        val files = linkedMapOf(
            FlashdeckLimits.DECK_PATH to FlashdeckFileEntry(
                path = FlashdeckLimits.DECK_PATH,
                sha256 = sha(deckBytes),
                bytes = deckBytes.size.toLong(),
            ),
        )
        val uniqueAudio = LinkedHashMap<String, ByteArray>()
        val links = mutableListOf<FlashdeckPronunciationLink>()
        audios.forEach { spec ->
            val path = "${FlashdeckLimits.AUDIO_PREFIX}${sha(spec.bytes)}.ogg"
            uniqueAudio[path] = spec.bytes
            files[path] = FlashdeckFileEntry(path = path, sha256 = sha(spec.bytes), bytes = spec.bytes.size.toLong())
            links += FlashdeckPronunciationLink(
                entryIndex = spec.entryIndex,
                pronunciationIndex = spec.pronunciationIndex,
                audioPath = path,
                sourcePage = spec.sourcePage,
                author = spec.author,
                license = spec.license,
                licenseUrl = "https://creativecommons.org/publicdomain/mark/1.0/",
                spokenForm = spec.spokenForm,
                matchReason = "manifest.pronunciations",
                apiSource = spec.apiSource,
            )
        }
        val manifest = FlashdeckManifest(
            schemaVersion = 1,
            generatedBy = "FlashdeckImportTest",
            files = files.values.toList(),
            pronunciations = links,
        )
        val manifestBytes = ImportProtocol.prettyJson
            .encodeToString(FlashdeckManifest.serializer(), manifest)
            .toByteArray(Charsets.UTF_8)

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(FlashdeckLimits.MANIFEST_PATH))
            zip.write(manifestBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(FlashdeckLimits.DECK_PATH))
            zip.write(deckBytes)
            zip.closeEntry()
            for ((path, bytes) in uniqueAudio) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun importPack(bytes: ByteArray, promptMode: PromptIssueAction = PromptIssueAction.REJECT): ImportResult =
        runBlocking { imports.importFlashdeck({ ByteArrayInputStream(bytes) }, promptMode = promptMode) }

    private fun mediaFileCount(): Int =
        mediaStore.fileFor("media").walkTopDown().filter { it.isFile }.count()


    // ------------------------------------------------------------------ R05 多读音

    @Test
    fun `同一词条两个读音两段音频各自绑定到各自的pronunciationId`() = runBlocking {
        val bytes = pack(
            deckName = "异音同形词",
            entries = listOf(
                entryJson(
                    word = "read",
                    meaningZh = "阅读",
                    pronunciations = listOf("/riːd/" to "read", "/rɛd/" to "read-past"),
                ),
            ),
            audios = listOf(
                AudioSpec(0, 0, readPresent, spokenForm = "read"),
                AudioSpec(0, 1, readPast, spokenForm = "read-past"),
            ),
        )
        val result = importPack(bytes)
        assertTrue("导入应成功，实际 $result", result is ImportResult.Committed)
        val report = (result as ImportResult.Committed).report
        assertEquals(1, report.createdSenses)
        assertEquals("两个读音各有一条音频关联", 2, report.audioLinks)
        assertEquals(2, report.mediaImported)

        val sense = db.senseDao().allActive().single()
        val pronunciations = db.pronunciationDao().forSense(sense.id)
        assertEquals("词义下必须有两个读音", 2, pronunciations.size)
        val present = pronunciations.first { it.ipaUs == "/riːd/" }
        val past = pronunciations.first { it.ipaUs == "/rɛd/" }
        assertNotEquals("两个读音必须是两个不同的 pronunciationId", present.id, past.id)

        val links = db.importDao().mediaLinksForEntry(0)
        assertEquals("必须是两行 pronunciation_media，而不是被压成一行/一个 Map", 2, links.size)
        val presentLink = links.first { it.pronunciationId == present.id }
        val pastLink = links.first { it.pronunciationId == past.id }

        assertEquals(0, presentLink.entryIndex)
        assertEquals("两个读音属于同一个条目，entryIndex 都是 0", 0, pastLink.entryIndex)
        assertEquals(0, presentLink.pronunciationIndex)
        assertEquals(1, pastLink.pronunciationIndex)
        assertEquals("read", presentLink.matchedSpokenForm)
        assertEquals("read-past", pastLink.matchedSpokenForm)
        assertNotEquals("两个读音的音频必须是不同的媒体资产", presentLink.mediaAssetId, pastLink.mediaAssetId)

        val presentAsset = db.pronunciationDao().mediaById(presentLink.mediaAssetId)!!
        val pastAsset = db.pronunciationDao().mediaById(pastLink.mediaAssetId)!!
        assertEquals(sha(readPresent), presentAsset.sha256)
        assertEquals(sha(readPast), pastAsset.sha256)
        assertEquals("audio/ogg", presentAsset.mime)
        assertTrue("两个音频文件内容必须不同", !mediaStore.fileFor(presentAsset.relativePath).readBytes()
            .contentEquals(mediaStore.fileFor(pastAsset.relativePath).readBytes()))

        // 读音确认：只有带 spokenForm 的关联才置 readingConfirmed=true
        assertTrue("present 读音已被来源确认", present.readingConfirmed)
        assertTrue("past 读音已被来源确认", past.readingConfirmed)
        assertEquals("read-past", past.spokenForm)
    }

    @Test
    fun `音频的作者许可证来源与核验状态全部落库`() = runBlocking {
        val bytes = pack(
            deckName = "授权字段",
            entries = listOf(entryJson("read", "阅读", listOf("/riːd/" to "read"))),
            audios = listOf(
                AudioSpec(
                    entryIndex = 0,
                    pronunciationIndex = 0,
                    bytes = readPresent,
                    spokenForm = "read",
                    author = "Dvortygirl",
                    license = "public domain",
                    sourcePage = "https://commons.wikimedia.org/wiki/File:En-us-read.ogg",
                    apiSource = "commons",
                ),
            ),
        )
        val result = importPack(bytes)
        assertTrue("实际 $result", result is ImportResult.Committed)

        val link = db.importDao().mediaLinksForEntry(0).single()
        val asset = db.pronunciationDao().mediaById(link.mediaAssetId)!!
        assertEquals("Dvortygirl", asset.author)
        assertEquals("public domain", asset.license)
        assertEquals("https://creativecommons.org/publicdomain/mark/1.0/", asset.licenseUrl)
        assertEquals("https://commons.wikimedia.org/wiki/File:En-us-read.ogg", asset.sourcePage)
        assertEquals("commons", asset.apiSource)
        assertEquals("en-US", asset.accent)
        assertTrue("格式已实测通过", asset.formatVerified)
        assertEquals("source_checked", asset.verificationStatus)
        assertEquals("imported", asset.cacheOrigin)
        assertTrue("自动校验永远不许写成人工审听", !asset.humanAudited)
        assertEquals("manifest.pronunciations", link.matchReason)
    }

    // ------------------------------------------------------------------ 往返

    @Test
    fun `导出再导入后授权与关联字段保持一致`() = runBlocking {
        val bytes = pack(
            deckName = "往返词库",
            entries = listOf(
                entryJson("read", "阅读", listOf("/riːd/" to "read", "/rɛd/" to "read-past")),
            ),
            audios = listOf(
                AudioSpec(0, 0, readPresent, spokenForm = "read"),
                AudioSpec(
                    0, 1, readPast, spokenForm = "read-past",
                    sourcePage = "https://commons.wikimedia.org/wiki/File:En-us-read-past.ogg",
                ),
            ),
        )
        assertTrue(importPack(bytes) is ImportResult.Committed)
        val firstLinks = db.importDao().mediaLinksForEntry(0)
        assertEquals(2, firstLinks.size)

        val exported = imports.exportFlashdeck()
        assertTrue("导出的包不能为空", exported.size > 0)

        // 全新库 + 全新媒体目录，模拟"换设备再导入"。
        val second = TestDatabase.create()
        val secondMediaDir = TestDatabase.tempDir("import-flashdeck-roundtrip")
        try {
            val secondImport = ImportRepository(
                second.db,
                CatalogRepository(second.db, time),
                MediaStore(secondMediaDir, second.db, time),
                time,
            )
            val result = secondImport.importFlashdeck({ ByteArrayInputStream(exported) })
            assertTrue("再导入应成功，实际 $result", result is ImportResult.Committed)

            val links = secondImport.let { second.db.importDao().mediaLinksForEntry(0) }
            assertEquals("两个读音的关联必须原样保留", 2, links.size)
            val byIndex = links.associateBy { it.pronunciationIndex }
            val originalByIndex = firstLinks.associateBy { it.pronunciationIndex }

            listOf(0, 1).forEach { index ->
                val after = byIndex.getValue(index)
                val before = originalByIndex.getValue(index)
                assertEquals("entryIndex 必须一致", before.entryIndex, after.entryIndex)
                assertEquals("pronunciationIndex 必须一致", before.pronunciationIndex, after.pronunciationIndex)
                assertEquals("matchedSpokenForm 必须一致", before.matchedSpokenForm, after.matchedSpokenForm)

                val beforeAsset = db.pronunciationDao().mediaById(before.mediaAssetId)!!
                val afterAsset = second.db.pronunciationDao().mediaById(after.mediaAssetId)!!
                assertEquals("作者必须一致", beforeAsset.author, afterAsset.author)
                assertEquals("许可证必须一致", beforeAsset.license, afterAsset.license)
                assertEquals("许可证 URL 必须一致", beforeAsset.licenseUrl, afterAsset.licenseUrl)
                assertEquals("来源页必须一致", beforeAsset.sourcePage, afterAsset.sourcePage)
                assertEquals("元数据来源必须一致", beforeAsset.apiSource, afterAsset.apiSource)
                assertEquals("内容哈希必须一致", beforeAsset.sha256, afterAsset.sha256)
            }
            assertNotEquals(
                "两个读音的媒体资产 id 不能相同",
                byIndex.getValue(0).mediaAssetId,
                byIndex.getValue(1).mediaAssetId,
            )
            assertEquals("再导入后读音数量不变", 2, second.db.senseDao().allActive().single().let {
                second.db.pronunciationDao().forSense(it.id).size
            })
        } finally {
            second.closeAndDelete()
            secondMediaDir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ R03 在导入链路上的落地

    @Test
    fun `HTML冒充音频被拒绝且不写库`() = runBlocking {
        val html = "<!DOCTYPE html><html><body>404</body></html>".toByteArray(Charsets.UTF_8)
        val bytes = pack(
            deckName = "坏包",
            entries = listOf(entryJson("read", "阅读", listOf("/riːd/" to null))),
            audios = listOf(AudioSpec(0, 0, html, spokenForm = "read")),
        )
        val result = importPack(bytes)
        assertTrue("必须拒绝，实际 $result", result is ImportResult.Rejected)
        val codes = (result as ImportResult.Rejected).errors.map { it.code }
        assertEquals(listOf(ImportErrorCode.BAD_PACKAGE), codes)
        assertEquals("不得写库", 0, db.senseDao().countAll())
        assertEquals("不得留下媒体文件", 0, mediaFileCount())
    }

    @Test
    fun `提交中途失败不留数据库行也不留媒体文件`() = runBlocking {
        val text = """{"format":"${ImportProtocol.FORMAT}","schemaVersion":1,"deck":{"name":"回滚"},"entries":[""" +
            entryJson("read", "阅读", listOf("/riːd/" to null)) + "," +
            entryJson("walk", "走", listOf("/wɔːk/" to null)) + "]}"
        val previewResult = imports.previewJson(text)
        assertTrue("预览应成功，实际 $previewResult", previewResult is ImportResult.NeedsPreview)
        val preview = previewResult as ImportResult.NeedsPreview

        // 故障注入：第二条词性非法 → 走到第 2 条时 toDraft 抛错，事务回滚。
        val doctored = preview.document.copy(
            entries = listOf(
                preview.document.entries[0],
                preview.document.entries[1].copy(pos = "not-a-pos"),
            ),
        )
        val binding = AudioBinding(
            entryIndex = 0,
            pronunciationIndex = 0,
            payload = AudioPayload.Bytes(readPresent),
            matchedSpokenForm = "read",
        )
        val thrown = runCatching {
            imports.commit(
                document = doctored,
                preview = preview.preview,
                fingerprint = preview.fingerprint,
                bindings = listOf(binding),
            )
        }.exceptionOrNull()
        assertNotNull("非法词性必须在提交时抛错", thrown)

        assertEquals("事务回滚后不得留下词义", 0, db.senseDao().countAll())
        assertEquals("事务回滚后不得留下媒体行", 0, db.pronunciationDao().allMedia().size)
        assertEquals("事务回滚后不得留下媒体文件", 0, mediaFileCount())
        assertEquals("事务回滚后不得留下导入批次", 0, db.importBatchDao().count())
    }

    @Test
    fun `流式预览对超长字段返回TEXT_TOO_LONG`() = runBlocking {
        val big = "苹".repeat(ImportLimits.MAX_TEXT_BYTES + 1)
        val text = """{"format":"${ImportProtocol.FORMAT}","schemaVersion":1,"deck":{"name":"超长"},"entries":[""" +
            entryJson("apple", big, listOf("/ˈæp.əl/" to null)) + "]}"
        val result = imports.previewStream({ ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)) })
        assertTrue("必须拒绝，实际 $result", result is ImportResult.Rejected)
        assertEquals(
            listOf(ImportErrorCode.TEXT_TOO_LONG),
            (result as ImportResult.Rejected).errors.map { it.code },
        )
    }

    @Test
    fun `流式预览合法文档返回NeedsPreview`() = runBlocking {
        val text = """{"format":"${ImportProtocol.FORMAT}","schemaVersion":1,"deck":{"name":"流式"},"entries":[""" +
            entryJson("apple", "苹果", listOf("/ˈæp.əl/" to null)) + "]}"
        val result = imports.previewStream({ ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)) })
        assertTrue("应成功，实际 $result", result is ImportResult.NeedsPreview)
        assertEquals(1, (result as ImportResult.NeedsPreview).preview.newSenseCount)
    }

    // ------------------------------------------------------------------ R06 导入侧动作

    private fun leakingPack(): ByteArray = pack(
        deckName = "泄露提示",
        entries = listOf(
            entryJson("abandon", "放弃；抛弃", listOf("/əˈbændən/" to null), promptEnToZh = "动词：放弃、抛弃"),
        ),
        audios = emptyList(),
    )

    @Test
    fun `默认REJECT时泄露答案的词条被拒绝且不写库`() = runBlocking {
        val result = importPack(leakingPack())
        assertTrue("默认必须拒绝，实际 $result", result is ImportResult.Rejected)
        val codes = (result as ImportResult.Rejected).errors.map { it.code }
        assertEquals(listOf(ImportErrorCode.PROMPT_LEAKS_ANSWER), codes)
        assertEquals(0, db.senseDao().countAll())
        assertEquals(0, db.importBatchDao().count())
    }

    @Test
    fun `MARK_NEEDS_FIX时导入成功但卡片暂停且进待修正清单`() = runBlocking {
        val result = importPack(leakingPack(), promptMode = PromptIssueAction.MARK_NEEDS_FIX)
        assertTrue("应导入成功，实际 $result", result is ImportResult.Committed)
        val report = (result as ImportResult.Committed).report
        assertEquals(1, report.needsFixSenses)
        assertTrue("报告里必须带提示问题明细", report.promptIssues.isNotEmpty())

        val sense = db.senseDao().allActive().single()
        val cards = db.cardDao().forSense(sense.id)
        assertEquals("每词义三张卡", 3, cards.size)
        assertTrue("待修正词义的卡片必须全部暂停（不进正式队列）", cards.all { it.pausedAtUtcMillis != null })

        val pending = imports.pendingFixSenseIds()
        assertTrue("必须进待修正清单，实际 $pending", sense.id in pending)
        assertTrue(
            "待修正标记必须落在 sourcesJson 里",
            sense.sourcesJson.contains(ImportRepository.PENDING_FIX_SOURCE),
        )
    }

    @Test
    fun `多义词无消歧语境在MARK_NEEDS_FIX下也被标记`() = runBlocking {
        val bytes = pack(
            deckName = "多义无语境",
            entries = listOf(
                entryJson("read", "阅读（现在式）", listOf("/riːd/" to null)),
                entryJson("read", "阅读（过去式）", listOf("/rɛd/" to null)),
            ),
            audios = emptyList(),
        )
        val result = importPack(bytes, promptMode = PromptIssueAction.MARK_NEEDS_FIX)
        assertTrue("实际 $result", result is ImportResult.Committed)
        val report = (result as ImportResult.Committed).report
        assertEquals("两个多义词义都必须被标记", 2, report.needsFixSenses)
        assertEquals(2, imports.pendingFixSenseIds().size)
    }
}
