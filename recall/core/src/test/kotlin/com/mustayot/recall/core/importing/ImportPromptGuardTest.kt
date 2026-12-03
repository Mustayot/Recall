package com.mustayot.recall.core.importing

import com.mustayot.recall.core.recall.PromptSafetyVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖契约：R06 导入半边（提示泄露答案 / 多义词缺消歧语境必须在导入阶段采取**明确动作**）。
 *
 * 验证方式：直接调用 [ImportPromptGuard.inspect]，断言每个词条命中的 [PromptIssueField] 与
 * [PromptSafetyVerdict]，以及 [PromptIssueAction] → [ImportErrorCode] 的映射。
 *
 * 已知局限：
 *  - 判定规则本身（片段匹配、词边界匹配）由 [PromptPolicy] 负责，其单元测试属于学习单元；
 *    这里只验证"导入侧有没有把结论变成动作/报告字段"。
 *  - 不覆盖 UI 展示（预览页渲染 promptIssues 属于 UI 单元）。
 */
class ImportPromptGuardTest {

    private fun entry(
        word: String,
        meaningZh: String,
        promptEnToZh: String? = null,
        promptZhToEn: String? = null,
    ): ImportEntry = ImportEntry(
        word = word,
        kind = "word",
        pos = "verb",
        meaningZh = meaningZh,
        pronunciations = listOf(ImportPronunciation(ipaUs = "/x/")),
        promptEnToZh = promptEnToZh,
        promptZhToEn = promptZhToEn,
    )

    private fun document(vararg entries: ImportEntry): ImportDocument = ImportDocument(
        format = ImportProtocol.FORMAT,
        schemaVersion = ImportProtocol.SCHEMA_VERSION,
        deck = ImportDeck(name = "提示测试"),
        entries = entries.toList(),
    )

    @Test
    fun `英译中提示含中文目标答案被判为泄露`() {
        val issues = ImportPromptGuard.inspect(
            document(entry("abandon", "放弃；抛弃", promptEnToZh = "动词：放弃、抛弃")),
        )
        assertEquals(1, issues.size)
        val issue = issues.single()
        assertEquals(PromptIssueField.EN_TO_ZH_PROMPT, issue.field)
        assertEquals(PromptSafetyVerdict.LEAKS_ZH_ANSWER, issue.verdict)
        assertTrue("reason 必须说明泄露了哪个片段，实际 ${issue.reason}", issue.reason.contains("放弃"))
        assertEquals(ImportErrorCode.PROMPT_LEAKS_ANSWER, issue.errorCode)
    }

    @Test
    fun `中译英提示含目标英文被判为泄露`() {
        val issues = ImportPromptGuard.inspect(
            document(entry("abandon", "放弃；抛弃", promptZhToEn = "放弃、抛弃（abandon）")),
        )
        assertEquals(1, issues.size)
        val issue = issues.single()
        assertEquals(PromptIssueField.ZH_TO_EN_PROMPT, issue.field)
        assertEquals(PromptSafetyVerdict.LEAKS_EN_ANSWER, issue.verdict)
        assertEquals(ImportErrorCode.PROMPT_LEAKS_ANSWER, issue.errorCode)
    }

    @Test
    fun `多义词没有提示被判为缺少消歧语境`() {
        val issues = ImportPromptGuard.inspect(
            document(
                entry("read", "阅读（现在式 /riːd/）"),
                entry("read", "阅读（过去式 /rɛd/）"),
            ),
        )
        assertEquals("两个词条都应被标记", 2, issues.size)
        issues.forEach { issue ->
            assertEquals(PromptIssueField.AMBIGUOUS_WITHOUT_CONTEXT, issue.field)
            assertEquals(PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS, issue.verdict)
            assertEquals(ImportErrorCode.PROMPT_MISSING_CONTEXT, issue.errorCode)
        }
    }

    @Test
    fun `词库里已有同形词义时单个词条也算多义`() {
        val existing = listOf(
            ExistingSense(
                senseId = "3f2504e0-4f89-11d3-9a0c-0305e82c3301",
                lexemeId = "lexeme-1",
                normalizedWord = "read",
                pos = com.mustayot.recall.core.domain.PartOfSpeech.VERB,
                normalizedMeaningZh = "阅读（现在式）",
                contentFingerprint = "x",
            ),
        )
        val issues = ImportPromptGuard.inspect(document(entry("read", "阅读（过去式）")), existing)
        assertEquals(1, issues.size)
        assertEquals(PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS, issues.single().verdict)
    }

    @Test
    fun `单义词没有提示不算问题`() {
        val issues = ImportPromptGuard.inspect(document(entry("apple", "苹果")))
        assertTrue("单义词空提示不构成歧义，实际 $issues", issues.isEmpty())
    }

    @Test
    fun `占位提示被判为语境过于笼统`() {
        val issues = ImportPromptGuard.inspect(
            document(entry("abandon", "放弃；抛弃", promptEnToZh = "根据语境选择")),
        )
        assertEquals(1, issues.size)
        assertEquals(PromptSafetyVerdict.CONTEXT_TOO_GENERIC, issues.single().verdict)
        assertEquals(ImportErrorCode.PROMPT_MISSING_CONTEXT, issues.single().errorCode)
    }

    @Test
    fun `MARK_NEEDS_FIX动作被原样记录在issue上`() {
        val issues = ImportPromptGuard.inspect(
            document(entry("abandon", "放弃；抛弃", promptEnToZh = "动词：放弃")),
            action = PromptIssueAction.MARK_NEEDS_FIX,
        )
        assertEquals(PromptIssueAction.MARK_NEEDS_FIX, issues.single().action)
        assertEquals(PromptIssueAction.REJECT, ImportPromptGuard.inspect(
            document(entry("abandon", "放弃；抛弃", promptEnToZh = "动词：放弃")),
        ).single().action)
    }

    @Test
    fun `toError带上词条序号与面向用户的原因`() {
        val error = ImportPromptGuard
            .inspect(document(entry("abandon", "放弃；抛弃", promptEnToZh = "动词：放弃")))
            .single()
            .toError()
        assertEquals(ImportErrorCode.PROMPT_LEAKS_ANSWER, error.code)
        assertEquals("entries[0]", error.path)
        assertTrue("必须能定位到具体词条，实际 ${error.message}", error.message.contains("abandon"))
    }

    @Test
    fun `合法提示不产生任何问题`() {
        val issues = ImportPromptGuard.inspect(
            document(
                entry("abandon", "放弃；抛弃", promptEnToZh = "动词：把计划或物品丢下不管", promptZhToEn = "动词：丢下不管"),
            ),
        )
        assertTrue("既没泄露也没歧义，实际 $issues", issues.isEmpty())
    }
}
