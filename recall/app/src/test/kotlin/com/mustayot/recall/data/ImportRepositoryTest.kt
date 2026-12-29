package com.mustayot.recall.data

import android.app.Application
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.importing.ImportProtocol
import com.mustayot.recall.core.importing.PreviewDecision
import com.mustayot.recall.core.importing.PromptIssueAction
import com.mustayot.recall.core.text.TextNormalization
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SenseEntity
import com.mustayot.recall.data.db.SensePronunciationEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 覆盖契约：§5（导入协议 v1 的预览/冲突/原子提交；重复导入的确定行为；导入确认后数据库原子提交）、
 * §14 P2-02（文件与粘贴、10k 词义、重复文件、畸形 JSON、事务失败不留半成品）。
 *
 * 验证方式：真实 Room3 库 + [ImportRepository]；断言提交后的行数、每词义三张卡的方向，
 * 以及故障注入后事务回滚到零行；10,000 条导入记录真实耗时。
 *
 * 已知局限：
 *  - "取消导入"没有对应 API（提交是单个挂起函数），只能用异常中断代理"中途失败"。
 *  - 10,000 条用例在 Robolectric + 本机磁盘下测量，不能代表真机性能（P4-01 另有门槛）。
 *  - `.flashdeck` 的读取在 core 的 FlashdeckReaderTest 覆盖，这里只覆盖 CSV/JSON 主链路。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImportRepositoryTest {

    private lateinit var dbt: TestDatabase
    private lateinit var db: RecallDatabase
    private lateinit var time: MutableTimeProvider
    private lateinit var settings: SettingsRepository
    private lateinit var catalog: CatalogRepository
    private lateinit var mediaStore: MediaStore
    private lateinit var imports: ImportRepository
    private lateinit var mediaDir: File

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val t0: Long = ZonedDateTime.of(2026, 3, 10, 9, 0, 0, 0, zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        dbt = TestDatabase.create()
        db = dbt.db
        time = MutableTimeProvider(t0)
        settings = SettingsRepository(db, time, systemZoneProvider = { zone })
        catalog = CatalogRepository(db, time)
        mediaDir = TestDatabase.tempDir("import-media")
        mediaStore = MediaStore(mediaDir, db, time)
        imports = ImportRepository(db, catalog, mediaStore, time)
    }

    @After
    fun tearDown() {
        dbt.closeAndDelete()
        mediaDir.deleteRecursively()
    }

    // ------------------------------------------------------------------ helpers

    private fun entryJson(
        word: String,
        meaningZh: String = "释义-$word",
        pos: String = "noun",
        kind: String = "word",
        ipa: String = "/$word/",
    ): String = """{"word":"$word","kind":"$kind","pos":"$pos","meaningZh":"$meaningZh",""" +
        """"pronunciations":[{"ipaUs":"$ipa"}]}"""

    private fun docJson(entries: List<String>, deckName: String = "导入词库"): String =
        """{"format":"${ImportProtocol.FORMAT}","schemaVersion":1,"deck":{"name":"$deckName"},""" +
            """"entries":[${entries.joinToString(",")}]}"""

    private suspend fun membershipCount(senseId: String): Int =
        db.deckDao().active().count { senseId in db.deckDao().senseIds(it.id) }

    private suspend fun preview(text: String): ImportResult.NeedsPreview {
        val result = imports.previewJson(text)
        assertTrue("预览应成功，实际 $result", result is ImportResult.NeedsPreview)
        return result as ImportResult.NeedsPreview
    }

    private suspend fun commit(preview: ImportResult.NeedsPreview, text: String? = null): ImportResult =
        imports.commit(
            document = preview.document,
            preview = preview.preview,
            fingerprint = preview.fingerprint,
            sourceName = "test.json",
        )

    // ------------------------------------------------------------------ 预览

    @Test
    fun `合法JSON预览返回文档与预览且不写库`() = runBlocking {
        val text = docJson(listOf(entryJson("apple"), entryJson("banana")))
        val p = preview(text)

        assertEquals(2, p.preview.entries.size)
        assertEquals("全新词库应全部为新建", 2, p.preview.newSenseCount)
        assertEquals("导入词库", p.preview.deckName)
        assertEquals(64, p.fingerprint.length)
        assertEquals("预览不得写库", 0, db.senseDao().countAll())
        assertEquals("预览不得建词库", 0, db.deckDao().active().size)
    }

    @Test
    fun `非法JSON预览被拒绝且不写库`() = runBlocking {
        val result = imports.previewJson("""{"format":"recall.deck","schemaVersion":1}""")
        assertTrue("缺字段必须被拒绝，实际 $result", result is ImportResult.Rejected)
        assertEquals(0, db.senseDao().countAll())
    }

    @Test
    fun `未知字段与超限内容被拒绝`() = runBlocking {
        val unknownField = docJson(
            listOf("""{"word":"apple","kind":"word","pos":"noun","meaningZh":"苹果",""" +
                """"pronunciations":[{"ipaUs":"/x/"}],"usageNote":"禁用"}"""),
        )
        assertTrue(imports.previewJson(unknownField) is ImportResult.Rejected)

        val tooLarge = imports.previewJson(docJson(listOf(entryJson("apple"))), byteSize = ImportProtocol.MAX_JSON_BYTES + 1)
        assertTrue("超过 64 MiB 必须拒绝，实际 $tooLarge", tooLarge is ImportResult.Rejected)
    }

    // ------------------------------------------------------------------ 提交

    @Test
    fun `提交后词库词义卡片数量正确且每词义三张卡`() = runBlocking {
        val text = docJson(listOf(entryJson("apple", "苹果"), entryJson("banana", "香蕉"), entryJson("cherry", "樱桃")))
        val result = commit(preview(text))

        assertTrue("提交应成功，实际 $result", result is ImportResult.Committed)
        val report = (result as ImportResult.Committed).report
        assertEquals(3, report.createdSenses)

        assertEquals("只应有一个词库", 1, db.deckDao().active().size)
        assertEquals("三个词义", 3, db.senseDao().countVisible())
        assertEquals("三个词形", 3, db.lexemeDao().countActive())
        assertEquals("每词义三张卡", 9, db.cardDao().count())

        val senses = db.senseDao().allActive()
        for (sense in senses) {
            val directions = db.cardDao().forSense(sense.id).map { it.direction }.sorted()
            assertEquals(
                "词义 ${sense.meaningZh} 必须恰好有 en/zh/audio 三张卡",
                listOf(
                    CardDirection.AUDIO_TO_MEANING.code,
                    CardDirection.EN_TO_ZH.code,
                    CardDirection.ZH_TO_EN.code,
                ).sorted(),
                directions,
            )
            assertEquals("词义必须挂在导入的词库上", 1, membershipCount(sense.id))
        }
        assertEquals("必须记录导入批次", 1, db.importBatchDao().count())
        assertEquals("每个词义写入一条默认读音", 1, db.pronunciationDao().forSense(senses.first().id).size)
    }

    @Test
    fun `重复导入同一文件返回DuplicateFile`() = runBlocking {
        val text = docJson(listOf(entryJson("apple")))
        val p = preview(text)
        assertTrue(commit(p) is ImportResult.Committed)

        val again = imports.previewJson(text)
        assertTrue("同一指纹必须判为重复文件，实际 $again", again is ImportResult.DuplicateFile)
        assertEquals("重复导入不得新增词义", 1, db.senseDao().countVisible())

        val committedAgain = commit(p)
        assertTrue("重复提交也必须判为重复文件，实际 $committedAgain", committedAgain is ImportResult.DuplicateFile)
        assertEquals("重复提交不得新增词义", 1, db.senseDao().countVisible())
    }

    @Test
    fun `稳定ID重复导入判为精确重复并只建立词库关联`() = runBlocking {
        val senseId = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"
        val firstText = docJson(
            listOf("""{"senseId":"$senseId","word":"apple","kind":"word","pos":"noun","meaningZh":"苹果",""" +
                """"pronunciations":[{"ipaUs":"/ˈæp.əl/"}]}"""),
            deckName = "第一册",
        )
        commit(preview(firstText))

        // 第二个文件用相同稳定 ID、相同内容、不同词库名。
        val secondText = docJson(
            listOf("""{"senseId":"$senseId","word":"apple","kind":"word","pos":"noun","meaningZh":"苹果",""" +
                """"pronunciations":[{"ipaUs":"/ˈæp.əl/"}]}"""),
            deckName = "第二册",
        )
        val second = preview(secondText)
        assertEquals("稳定 ID 且内容一致必须判为精确重复", 1, second.preview.exactDuplicateCount)

        val result = commit(second)
        assertTrue(result is ImportResult.Committed)
        assertEquals("不得新增词义", 1, db.senseDao().countVisible())
        assertEquals("必须建出第二个词库", 2, db.deckDao().active().size)
        assertEquals("同一词义挂在两个词库上", 2, db.deckDao().totalMemberships())
    }

    @Test
    fun batchedMatchingRetainsLibraryOrderAndReadingFingerprints() = runBlocking {
        val dao = db.backupDao()
        val indices = (0..1001).toList()
        dao.insertLexemes(indices.map { LexemeEntity("l$it", "word-$it", "word-$it", "word", t0, t0) })
        dao.insertSenses(indices.map {
            SenseEntity("s$it", "l$it", "noun", "释义-$it", createdAtUtcMillis = t0, updatedAtUtcMillis = t0)
        })
        for (id in listOf("z", "a", "m")) {
            db.pronunciationDao().insert(PronunciationEntity(id, "l901", "/$id/"))
            db.pronunciationDao().linkSense(SensePronunciationEntity("s901", id, id == "z"))
        }
        val readings = db.pronunciationDao().forSense("s901").joinToString("|") { "${it.ipaUs}@${it.dialect}" }
        val snapshot = imports.existingSenses()
        assertEquals(indices.map { "s$it" }, snapshot.map { it.senseId })
        assertEquals(
            listOf("word-901", "noun", "释义-901", "", readings).joinToString("\\u0001"),
            snapshot[901].contentFingerprint,
        )
        val entries = indices.map { entryJson("word-$it", "释义-$it") }
        val result = preview(docJson(entries))
        assertEquals(indices.size, result.preview.exactDuplicateCount)
        assertEquals("s1001", (result.preview.entries.last().decision as PreviewDecision.ExactDuplicate).existingSenseId)
    }

    @Test
    fun previewMatchesOriginalSpellingAndRenamedIdsAndCountsOtherPartsOfSpeech() = runBlocking {
        val stableId = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"
        val oldWord = "Café\u00a0Table"
        catalog.createSense(SenseDraft(oldWord, meaningZh = "桌子"), stableSenseId = stableId)
        val lexeme = db.lexemeDao().byNormalizedKey(TextNormalization.normalizedKey(oldWord)).single()
        db.lexemeDao().update(lexeme.copy(normalizedKey = "legacy-key"))
        val renamed = entryJson("counter", "柜台").replaceFirst("{", """{"senseId":"${stableId.uppercase()}",""")
        val idConflict = preview(docJson(listOf(renamed))).preview.entries.single().decision as PreviewDecision.IdConflict
        assertEquals(stableId, idConflict.existingSenseId)
        assertTrue("word" in idConflict.changedFields)

        val sameSpelling = "CAFE\u0301  table"
        assertEquals(1, preview(docJson(listOf(entryJson(sameSpelling, "桌子")))).preview.exactDuplicateCount)
        val otherPos = docJson(listOf(entryJson(sameSpelling, "搁置", pos = "verb")))
        val flagged = imports.previewJson(otherPos, promptMode = PromptIssueAction.MARK_NEEDS_FIX)
            as ImportResult.NeedsPreview
        assertEquals(1, flagged.promptIssues.size)
        catalog.moveSenseToTrash(stableId)
        assertTrue(preview(otherPos).promptIssues.isEmpty())
    }

    @Test
    fun failuresAfterTheFirstBatchRollBackWithoutReplacingExistingRows() = runBlocking {
        val stableId = "aaaabbbb-0000-4000-8000-000000000000"
        catalog.createSense(SenseDraft("kept", meaningZh = "保留", ipaUs = "/kept/"), stableSenseId = stableId)
        val original = catalog.senseView(stableId)
        val p = preview(docJson((0..256).map { entryJson("word-$it") }))
        // Simulate a concurrent insert of the last ID after the preview was created.
        val conflict = p.document.copy(entries = p.document.entries.dropLast(1) +
            p.document.entries.last().copy(senseId = stableId))
        val error = runCatching { imports.commit(conflict, p.preview, p.fingerprint) }.exceptionOrNull()
        assertNotNull(error)
        assertEquals(original, catalog.senseView(stableId))
        assertEquals(0, db.deckDao().active().size)
        assertEquals(1, db.senseDao().countAll())
        assertEquals(1, db.lexemeDao().countAll())
        assertEquals(3, db.cardDao().count())
        assertEquals(1, db.backupDao().pronunciations().size)
        assertEquals(0, db.importBatchDao().count())
        assertTrue(commit(p) is ImportResult.Committed)
        assertEquals(258, db.senseDao().countAll())
    }

    @Test
    fun mixedReadingImportsKeepIdentityOrderAndSharedSpellings() = runBlocking {
        fun word(value: String, meaning: String, readings: String) =
            """{"word":"$value","kind":"word","pos":"noun","meaningZh":"$meaning",""" +
                """"promptEnToZh":"Used in a sentence","promptZhToEn":"根据上下文作答","pronunciations":[$readings]}"""
        val a = """{"ipaUs":"/a/"}"""
        val b = """{"ipaUs":"/b/"}"""
        val p = preview(docJson(listOf(
            word("Read", "读书", a), word("READ", "理解", b),
            word("read", "读物", "$a,$b"), word("read", "阅读", b),
        )))
        val report = (commit(p) as ImportResult.Committed).report
        assertEquals(4, report.createdSenses)
        assertEquals("Read", db.backupDao().lexemes().single().displayText)
        val senses = db.backupDao().senses()
        assertEquals(listOf("读书", "理解", "读物", "阅读"), senses.map { it.meaningZh })
        assertEquals(listOf(1, 1, 2, 1), senses.map { db.pronunciationDao().forSense(it.id).size })
        for (s in senses) {
            val reading = db.pronunciationDao().defaultLink(s.id)!!.pronunciationId
            val audio = catalog.senseCards(s.id).single { it.direction == CardDirection.AUDIO_TO_MEANING.code }
            assertEquals(reading, audio.pronunciationId)
            assertEquals(reading, audio.pronunciationVariantKey)
            assertEquals(listOf(report.deckId), catalog.decksForSense(s.id))
        }
    }

    @Test
    fun `提交中途失败必须整体回滚不留半成品`() = runBlocking {
        val text = docJson(listOf(entryJson("apple"), entryJson("banana")))
        val good = preview(text)

        // 故障注入：预览仍基于合法文档，但提交的文档第二条 pos 非法 → 第 2 条在 toDraft 抛错。
        val doctored = good.document.copy(
            entries = listOf(
                good.document.entries[0],
                good.document.entries[1].copy(pos = "not-a-pos"),
            ),
        )
        val thrown = try {
            imports.commit(doctored, good.preview, good.fingerprint)
            null
        } catch (t: Throwable) {
            t
        }
        assertNotNull("非法 pos 必须在提交时抛错", thrown)

        assertEquals("事务回滚后不得留下词库", 0, db.deckDao().active().size)
        assertEquals("事务回滚后不得留下词义", 0, db.senseDao().countAll())
        assertEquals("事务回滚后不得留下词形", 0, db.lexemeDao().countAll())
        assertEquals("事务回滚后不得留下卡片", 0, db.cardDao().count())
        assertEquals("事务回滚后不得留下导入批次", 0, db.importBatchDao().count())
        assertEquals("事务回滚后不得留下读音", 0, db.backupDao().pronunciations().size)
        assertEquals("事务回滚后不得留下媒体", 0, db.pronunciationDao().allMedia().size)
    }

    @Test
    fun `一万条词义导入能在合理时间完成`() = runBlocking {
        val count = ImportProtocol.MAX_SENSES_PER_IMPORT
        val entries = (0 until count).map { i -> entryJson("word$i", "释义$i") }
        val text = docJson(entries)

        val startedAt = System.currentTimeMillis()
        val p = preview(text)
        assertEquals(count, p.preview.newSenseCount)
        val committed = commit(p)
        val elapsed = System.currentTimeMillis() - startedAt

        assertTrue("10,000 条导入应成功，实际 $committed", committed is ImportResult.Committed)
        assertEquals(count, db.senseDao().countVisible())
        assertEquals("每词义三张卡", count * 3, db.cardDao().count())
        println("IMPORT_10K_ELAPSED_MS=$elapsed")
        assertTrue("10,000 条导入耗时 ${elapsed}ms，超过 10 分钟视为不可接受", elapsed < 600_000)
    }

    @Test
    fun `导入可解析词性枚举与短语类型`() = runBlocking {
        val text = docJson(
            listOf(
                entryJson("give up", "放弃", pos = "verb", kind = "phrase"),
                entryJson("take off", "起飞", pos = "phrase", kind = "collocation"),
                entryJson("run", "跑", pos = "verb"),
            ),
        )
        val result = commit(preview(text))
        assertTrue(result is ImportResult.Committed)
        assertEquals(3, db.senseDao().countVisible())
        val pos = db.senseDao().allActive().map { it.pos }.toSet()
        assertTrue("短语与搭配词性应被接受，实际 $pos", PartOfSpeech.PHRASE.code in pos && PartOfSpeech.VERB.code in pos)
    }
}
