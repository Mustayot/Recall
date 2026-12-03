package com.mustayot.recall.core.importing

import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.text.TextNormalization
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖契约：§5（同 ID 且目标内容变更需人工确认是修正还是新增；不同 ID 或无 ID 时以原始词形规范化、
 * 词性和精确规范化释义辅助发现相同/疑似项，**疑似禁止自动合并**）、§14 P2-01（精确重复、ID 冲突、
 * 修正与实质改变）、P2-02（重复导入的确定行为）。
 *
 * 验证方式：直接构造 [ImportDocument] 与 [ExistingSense]，断言每条 entry 得到的 [PreviewDecision] 类型
 * 与字段（含 changedFields 的具体内容）。
 *
 * 已知局限：
 *  - 指纹算法是 core 与 app 两层共同约定（app 的 `ImportRepository.existingSenses()` 自己拼了一份）。
 *    本测试用**app 层同样的拼接规则**手工构造 contentFingerprint，因此"内容相同 → ExactDuplicate"这条
 *    用例同时是两个实现一致性的回归测试；若两层拼接规则漂移，这里会先亮红灯。
 */
class ImportPreviewTest {

    private val existingId = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"

    private fun entry(
        word: String = "apple",
        pos: String = "noun",
        meaningZh: String = "苹果",
        senseId: String? = null,
        ipaUs: String = "/ˈæp.əl/",
        definitionEn: String? = null,
    ): ImportEntry = ImportEntry(
        senseId = senseId,
        word = word,
        kind = "word",
        pos = pos,
        meaningZh = meaningZh,
        pronunciations = listOf(ImportPronunciation(ipaUs = ipaUs)),
        definitionEn = definitionEn,
    )

    private fun document(vararg entries: ImportEntry): ImportDocument = ImportDocument(
        format = ImportProtocol.FORMAT,
        schemaVersion = ImportProtocol.SCHEMA_VERSION,
        deck = ImportDeck(name = "Test Deck"),
        entries = entries.toList(),
    )

    /** 与 `app/.../ImportRepository.existingSenses()` 完全相同的指纹拼接规则。 */
    private fun repositoryFingerprint(
        word: String,
        pos: String,
        meaningZh: String,
        definitionEn: String?,
        pronunciations: List<Pair<String, String>>,
    ): String = listOf(
        TextNormalization.normalizedKey(word),
        pos,
        TextNormalization.normalizedKey(meaningZh),
        definitionEn?.let { TextNormalization.normalizedKey(it) } ?: "",
        pronunciations.joinToString("|") { "${it.first}@${it.second}" },
    ).joinToString("\\u0001")

    private fun existing(
        word: String = "apple",
        pos: PartOfSpeech = PartOfSpeech.NOUN,
        meaningZh: String = "苹果",
        definitionEn: String? = null,
        ipa: String = "/ˈæp.əl/",
    ): ExistingSense = ExistingSense(
        senseId = existingId,
        lexemeId = "lexeme-1",
        normalizedWord = TextNormalization.normalizedKey(word),
        pos = pos,
        normalizedMeaningZh = TextNormalization.normalizedKey(meaningZh),
        contentFingerprint = repositoryFingerprint(word, pos.code, meaningZh, definitionEn, listOf(ipa to "en-US")),
    )

    // ------------------------------------------------------------------ 用例

    @Test
    fun `稳定ID且内容完全相同判为精确重复`() {
        val preview = ImportPreviewBuilder.build(
            document(entry(senseId = existingId)),
            listOf(existing()),
        )
        val decision = preview.entries.single().decision
        assertTrue("期望 ExactDuplicate，实际 $decision", decision is PreviewDecision.ExactDuplicate)
        assertEquals(existingId, (decision as PreviewDecision.ExactDuplicate).existingSenseId)
        assertEquals(1, preview.exactDuplicateCount)
        assertEquals(0, preview.newSenseCount)
        assertFalse(preview.needsHumanReview)
    }

    @Test
    fun `稳定ID但释义变化判为ID冲突并给出变更字段`() {
        val preview = ImportPreviewBuilder.build(
            document(entry(senseId = existingId, meaningZh = "苹果（果实）")),
            listOf(existing()),
        )
        val decision = preview.entries.single().decision
        assertTrue("期望 IdConflict，实际 $decision", decision is PreviewDecision.IdConflict)
        val conflict = decision as PreviewDecision.IdConflict
        assertEquals(existingId, conflict.existingSenseId)
        assertTrue("changedFields 应包含 meaningZh，实际 ${conflict.changedFields}", "meaningZh" in conflict.changedFields)
        assertEquals(1, preview.idConflictCount)
        assertTrue("ID 冲突必须要求人工介入", preview.needsHumanReview)
    }

    @Test
    fun `稳定ID且只有 IPA 变化时仍判为ID冲突`() {
        val preview = ImportPreviewBuilder.build(
            document(entry(senseId = existingId, ipaUs = "/ˈæpl/")),
            listOf(existing()),
        )
        val decision = preview.entries.single().decision
        assertTrue("期望 IdConflict，实际 $decision", decision is PreviewDecision.IdConflict)
        val conflict = decision as PreviewDecision.IdConflict
        assertTrue("仅非目标字段变化时应标记为 examplesOrPronunciation，实际 ${conflict.changedFields}",
            conflict.changedFields.contains("examplesOrPronunciation"))
    }

    @Test
    fun `同词形同词性不同释义判为疑似重复且不自动合并`() {
        val preview = ImportPreviewBuilder.build(
            document(entry(meaningZh = "苹果公司")),
            listOf(existing()),
        )
        val decision = preview.entries.single().decision
        assertTrue("期望 SuspectDuplicate，实际 $decision", decision is PreviewDecision.SuspectDuplicate)
        assertEquals(existingId, (decision as PreviewDecision.SuspectDuplicate).existingSenseId)
        assertEquals(1, preview.suspectCount)
        assertEquals("疑似重复不得被算作可自动创建的新词义", 0, preview.newSenseCount)
        assertTrue(preview.needsHumanReview)
    }

    @Test
    fun `无ID但规范化词形与释义完全一致判为精确重复`() {
        val preview = ImportPreviewBuilder.build(
            document(entry(word = "  APPLE  ", meaningZh = "苹果")),
            listOf(existing()),
        )
        val decision = preview.entries.single().decision
        assertTrue("大小写/空白差异应视为同一词形，实际 $decision", decision is PreviewDecision.ExactDuplicate)
    }

    @Test
    fun `全新词形的词义判为新建`() {
        val preview = ImportPreviewBuilder.build(
            document(entry(word = "banana", meaningZh = "香蕉")),
            listOf(existing()),
        )
        val decision = preview.entries.single().decision
        assertTrue("期望 CreateNew，实际 $decision", decision is PreviewDecision.CreateNew)
        assertEquals("banana", (decision as PreviewDecision.CreateNew).word)
        assertEquals(1, preview.newSenseCount)
        assertFalse(preview.needsHumanReview)
    }

    @Test
    fun `同词形不同词性不算冲突`() {
        val preview = ImportPreviewBuilder.build(
            document(entry(word = "record", pos = "verb", meaningZh = "记录")),
            listOf(existing(word = "record", pos = PartOfSpeech.NOUN, meaningZh = "记录")),
        )
        assertTrue(preview.entries.single().decision is PreviewDecision.CreateNew)
    }

    @Test
    fun `多条词义的计数与决策逐条正确`() {
        val preview = ImportPreviewBuilder.build(
            document(
                entry(senseId = existingId),                       // 0 精确重复
                entry(senseId = existingId, meaningZh = "苹果公司"), // 1 ID 冲突
                entry(meaningZh = "苹果树"),                        // 2 疑似重复
                entry(word = "banana", meaningZh = "香蕉"),         // 3 新建
            ),
            listOf(existing()),
        )
        assertEquals(4, preview.entries.size)
        assertEquals(1, preview.exactDuplicateCount)
        assertEquals(1, preview.idConflictCount)
        assertEquals(1, preview.suspectCount)
        assertEquals(1, preview.newSenseCount)
        assertEquals("Test Deck", preview.deckName)
        assertEquals(
            listOf(0, 1, 2, 3),
            preview.entries.map { it.index },
        )
    }
}
