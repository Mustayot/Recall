package com.mustayot.recall.core.importing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖契约：§5（导入协议 v1：根对象 format/schemaVersion/deck/entries，拒绝未知版本、重复 JSON 键、
 * 非法 ID、空必填、过大输入；上限固定 JSON 64 MiB、单次 10,000 词义、单文本 UTF-8 16 KiB）、
 * §14 P2-02（畸形 JSON、未知字段/版本、超限必须拒绝且不自行修改上限）。
 *
 * 验证方式：直接调用 [ImportValidator.parse]，对每种非法输入断言**具体错误码**（不是"有错就行"），
 * 合法样例断言能够解析出完整文档。
 *
 * 已知局限：
 *  - 只验证 core 层的可执行校验器；JSON Schema 文件（docs/import_v1.schema.json）与校验器的一致性
 *    不在本测试范围（本测试只能证明校验器行为，schema 文本需人工对照）。
 *  - 64 MiB 上限用伪造的 byteSize 参数验证，避免真的构造 64 MiB 字符串。
 */
class ImportValidatorTest {

    private fun validEntry(
        word: String = "apple",
        senseId: String? = null,
        pos: String = "noun",
        kind: String = "word",
        meaningZh: String = "苹果",
        ipaUs: String = "/ˈæp.əl/",
        dialect: String = "en-US",
        extraEntryField: String = "",
    ): String = buildString {
        append("{")
        if (senseId != null) append("\"senseId\":\"$senseId\",")
        append("\"word\":\"$word\",\"kind\":\"$kind\",\"pos\":\"$pos\",\"meaningZh\":\"$meaningZh\",")
        append("\"pronunciations\":[{\"ipaUs\":\"$ipaUs\",\"dialect\":\"$dialect\"}]")
        if (extraEntryField.isNotEmpty()) append(",$extraEntryField")
        append("}")
    }

    private fun document(
        entries: List<String> = listOf(validEntry()),
        format: String = "recall.deck",
        schemaVersion: Int = 1,
        deckJson: String = "{\"name\":\"Test Deck\"}",
    ): String = "{\"format\":\"$format\",\"schemaVersion\":$schemaVersion,\"deck\":$deckJson,\"entries\":[${entries.joinToString(",")}]}"

    private fun codes(outcome: ValidationOutcome): List<ImportErrorCode> =
        (outcome as ValidationOutcome.Failure).errors.map { it.code }

    // ------------------------------------------------------------------ 合法输入

    @Test
    fun `合法样例通过并解析出完整文档`() {
        val outcome = ImportValidator.parse(document())
        assertTrue("应通过，实际: $outcome", outcome is ValidationOutcome.Success)
        val doc = (outcome as ValidationOutcome.Success).document
        assertEquals(ImportProtocol.FORMAT, doc.format)
        assertEquals(1, doc.schemaVersion)
        assertEquals("Test Deck", doc.deck.name)
        assertEquals(1, doc.entries.size)
        assertEquals("apple", doc.entries[0].word)
        assertEquals("en-US", doc.entries[0].pronunciations[0].dialect)
    }

    @Test
    fun `可选字段与稳定ID被接受`() {
        val entry = validEntry(
            senseId = "3f2504e0-4f89-11d3-9a0c-0305e82c3301",
            extraEntryField = "\"definitionEn\":\"a fruit\",\"collocations\":[\"apple pie\"]," +
                "\"synonymNotes\":[{\"term\":\"pome\",\"distinction\":\"更书面\"}],\"tags\":[\"food\"]",
        )
        val outcome = ImportValidator.parse(document(listOf(entry)))
        assertTrue("应通过，实际: $outcome", outcome is ValidationOutcome.Success)
    }

    // ------------------------------------------------------------------ 结构类错误

    @Test
    fun `未知字段报UNKNOWN_FIELD`() {
        val outcome = ImportValidator.parse(document(listOf(validEntry(extraEntryField = "\"usageNote\":\"这是禁用字段\""))))
        assertEquals(listOf(ImportErrorCode.UNKNOWN_FIELD), codes(outcome))
    }

    @Test
    fun `未知schemaVersion报UNSUPPORTED_VERSION`() {
        val outcome = ImportValidator.parse(document(schemaVersion = 2))
        assertEquals(listOf(ImportErrorCode.UNSUPPORTED_VERSION), codes(outcome))
    }

    @Test
    fun `format不正确报INVALID_FORMAT`() {
        val outcome = ImportValidator.parse(document(format = "anki.deck"))
        assertEquals(listOf(ImportErrorCode.INVALID_FORMAT), codes(outcome))
    }

    @Test
    fun `重复JSON键报DUPLICATE_JSON_KEY`() {
        val broken = "{\"format\":\"recall.deck\",\"format\":\"recall.deck\",\"schemaVersion\":1," +
            "\"deck\":{\"name\":\"D\"},\"entries\":[${validEntry()}]}"
        val outcome = ImportValidator.parse(broken)
        assertEquals(listOf(ImportErrorCode.DUPLICATE_JSON_KEY), codes(outcome))
    }

    @Test
    fun `重复的嵌套JSON键也能被发现`() {
        val broken = document(listOf(validEntry(extraEntryField = "\"register\":\"formal\",\"register\":\"informal\"")))
        assertEquals(listOf(ImportErrorCode.DUPLICATE_JSON_KEY), codes(outcomeOf(broken)))
    }

    private fun outcomeOf(raw: String): ValidationOutcome = ImportValidator.parse(raw)

    @Test
    fun `畸形JSON报MALFORMED_JSON`() {
        val outcome = ImportValidator.parse("{\"format\":\"recall.deck\", ")
        assertEquals(listOf(ImportErrorCode.MALFORMED_JSON), codes(outcome))
    }

    // ------------------------------------------------------------------ 字段类错误

    @Test
    fun `非法UUID报INVALID_ID`() {
        assertEquals(
            listOf(ImportErrorCode.INVALID_ID),
            codes(ImportValidator.parse(document(listOf(validEntry(senseId = "not-a-uuid"))))),
        )
        val badDeck = ImportValidator.parse(document(deckJson = "{\"id\":\"12345\",\"name\":\"D\"}"))
        assertEquals(listOf(ImportErrorCode.INVALID_ID), codes(badDeck))
    }

    @Test
    fun `同一文件内重复senseId报INVALID_ID`() {
        val id = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"
        val outcome = ImportValidator.parse(
            document(listOf(validEntry(word = "apple", senseId = id), validEntry(word = "pear", senseId = id))),
        )
        assertEquals(listOf(ImportErrorCode.INVALID_ID), codes(outcome))
    }

    @Test
    fun `空必填字段报EMPTY_REQUIRED_FIELD`() {
        assertEquals(
            listOf(ImportErrorCode.EMPTY_REQUIRED_FIELD),
            codes(ImportValidator.parse(document(listOf(validEntry(word = "  "))))),
        )
        assertEquals(
            listOf(ImportErrorCode.EMPTY_REQUIRED_FIELD),
            codes(ImportValidator.parse(document(listOf(validEntry(meaningZh = ""))))),
        )
        assertEquals(
            listOf(ImportErrorCode.EMPTY_REQUIRED_FIELD),
            codes(ImportValidator.parse(document(deckJson = "{\"name\":\"   \"}"))),
        )
    }

    @Test
    fun `缺少必填字段同样被拒绝`() {
        val missingPos = "{\"format\":\"recall.deck\",\"schemaVersion\":1,\"deck\":{\"name\":\"D\"},\"entries\":[" +
            "{\"word\":\"apple\",\"kind\":\"word\",\"meaningZh\":\"苹果\",\"pronunciations\":[{\"ipaUs\":\"/x/\"}]}]}"
        val outcome = ImportValidator.parse(missingPos)
        assertTrue("缺少必填字段必须被拒绝，实际: $outcome", outcome is ValidationOutcome.Failure)
    }

    @Test
    fun `dialect不是en-US报INVALID_DIALECT`() {
        val outcome = ImportValidator.parse(document(listOf(validEntry(dialect = "en-GB"))))
        assertEquals(listOf(ImportErrorCode.INVALID_DIALECT), codes(outcome))
    }

    @Test
    fun `非法枚举值报INVALID_ENUM_VALUE`() {
        assertEquals(
            listOf(ImportErrorCode.INVALID_ENUM_VALUE),
            codes(ImportValidator.parse(document(listOf(validEntry(pos = "verb-noun"))))),
        )
        assertEquals(
            listOf(ImportErrorCode.INVALID_ENUM_VALUE),
            codes(ImportValidator.parse(document(listOf(validEntry(kind = "sentence"))))),
        )
    }

    @Test
    fun `没有读音报MISSING_PRONUNCIATION`() {
        val noPron = "{\"format\":\"recall.deck\",\"schemaVersion\":1,\"deck\":{\"name\":\"D\"},\"entries\":[" +
            "{\"word\":\"apple\",\"kind\":\"word\",\"pos\":\"noun\",\"meaningZh\":\"苹果\",\"pronunciations\":[]}]}"
        assertEquals(listOf(ImportErrorCode.MISSING_PRONUNCIATION), codes(ImportValidator.parse(noPron)))
    }

    @Test
    fun `读音超过上限报TOO_MANY_PRONUNCIATIONS`() {
        val pron = (1..5).joinToString(",") { "{\"ipaUs\":\"/p$it/\"}" }
        val entry = "{\"word\":\"apple\",\"kind\":\"word\",\"pos\":\"noun\",\"meaningZh\":\"苹果\",\"pronunciations\":[$pron]}"
        assertEquals(
            listOf(ImportErrorCode.TOO_MANY_PRONUNCIATIONS),
            codes(ImportValidator.parse(document(listOf(entry)))),
        )
    }

    @Test
    fun `列表超过50项报TOO_MANY_LIST_ITEMS`() {
        val tags = (1..51).joinToString(",") { "\"t$it\"" }
        val outcome = ImportValidator.parse(document(listOf(validEntry(extraEntryField = "\"tags\":[$tags]"))))
        assertEquals(listOf(ImportErrorCode.TOO_MANY_LIST_ITEMS), codes(outcome))
    }

    // ------------------------------------------------------------------ 大小上限

    @Test
    fun `单字段超过16KiB报TEXT_TOO_LONG`() {
        val big = "a".repeat(ImportProtocol.MAX_TEXT_BYTES + 1)
        val outcome = ImportValidator.parse(document(listOf(validEntry(meaningZh = big))))
        assertEquals(listOf(ImportErrorCode.TEXT_TOO_LONG), codes(outcome))
    }

    @Test
    fun `正好16KiB的字段被接受`() {
        val exact = "a".repeat(ImportProtocol.MAX_TEXT_BYTES)
        val outcome = ImportValidator.parse(document(listOf(validEntry(meaningZh = exact))))
        assertTrue("16 KiB 边界值应通过，实际: $outcome", outcome is ValidationOutcome.Success)
    }

    @Test
    fun `总字节超过64MiB报TOO_LARGE`() {
        val outcome = ImportValidator.parse(document(), byteSize = ImportProtocol.MAX_JSON_BYTES + 1)
        assertEquals(listOf(ImportErrorCode.TOO_LARGE), codes(outcome))
    }

    @Test
    fun `10_001条词义报TOO_MANY_ENTRIES`() {
        val entries = (0 until ImportProtocol.MAX_SENSES_PER_IMPORT + 1).map { i ->
            validEntry(word = "word$i", meaningZh = "释义$i")
        }
        val outcome = ImportValidator.parse(document(entries))
        assertEquals(listOf(ImportErrorCode.TOO_MANY_ENTRIES), codes(outcome))
    }

    @Test
    fun `10_000条词义正好通过上限`() {
        val entries = (0 until ImportProtocol.MAX_SENSES_PER_IMPORT).map { i ->
            validEntry(word = "word$i", meaningZh = "释义$i")
        }
        val outcome = ImportValidator.parse(document(entries))
        assertTrue("10,000 条应通过，实际: ${runCatching { codes(outcome) }.getOrNull()}", outcome is ValidationOutcome.Success)
    }

    @Test
    fun `多个错误会一次全部报告`() {
        val outcome = ImportValidator.parse(
            document(listOf(validEntry(pos = "bad", dialect = "en-GB")), schemaVersion = 3),
        )
        val found = codes(outcome)
        assertTrue("应同时报版本错误，实际: $found", ImportErrorCode.UNSUPPORTED_VERSION in found)
        assertTrue("应同时报枚举错误，实际: $found", ImportErrorCode.INVALID_ENUM_VALUE in found)
        assertTrue("应同时报方言错误，实际: $found", ImportErrorCode.INVALID_DIALECT in found)
    }
}
