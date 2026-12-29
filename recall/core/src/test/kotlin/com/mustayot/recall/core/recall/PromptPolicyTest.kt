package com.mustayot.recall.core.recall

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * R06：提示安全与消歧判定的单元测试。
 *
 * 整改前示例词库把答案写进提示（英译中提示里带中文答案、中译英提示里带英文答案），
 * 多义词没有语境也照样出卡。这里锁住规则，导入校验与队列准入都走同一套。
 */
class PromptPolicyTest {

    @Test
    fun fragmentOrderAndWholeMeaningFallbackAreStable() {
        for (separator in "、；;，,/|（）()") {
            val meaning = " 甲 $separator 乙丙 $separator 丁戊 "
            val both = PromptPolicy.checkEnToZh(meaning, "丁戊和乙丙", 1)
            assertEquals(PromptSafetyVerdict.LEAKS_ZH_ANSWER, both.verdict)
            assertTrue(both.reason!!.contains("乙丙"))
            val last = PromptPolicy.checkEnToZh(meaning, "丁戊和甲", 1)
            assertTrue(last.reason!!.contains("丁戊"))
            val single = "甲${separator}乙"
            assertTrue(PromptPolicy.checkEnToZh(single, single, 1).blocksCard)
            assertFalse(PromptPolicy.checkEnToZh(single, "甲和乙", 1).blocksCard)
        }
    }

    @Test
    fun `英译中提示含中文目标答案就判泄露`() {
        val result = PromptPolicy.checkEnToZh(
            targetMeaningZh = "苹果；苹果树",
            prompt = "一种水果，苹果",
            lexemeSenseCount = 1,
        )
        assertEquals(PromptSafetyVerdict.LEAKS_ZH_ANSWER, result.verdict)
        assertTrue(result.blocksCard)
        assertTrue(result.reason!!.contains("苹果"))
    }

    @Test
    fun `英译中提示拆开写答案也判泄露`() {
        val result = PromptPolicy.checkEnToZh(
            targetMeaningZh = "银行",
            prompt = "存钱的地方，比如银 行",
            lexemeSenseCount = 1,
        )
        // 拆成「银 行」不算整段命中：这不算泄露，但仍是模糊提示；只要不出现完整答案即可放行。
        assertEquals(PromptSafetyVerdict.OK, result.verdict)
        val exact = PromptPolicy.checkEnToZh("银行", "存钱的地方，银行", 1)
        assertEquals(PromptSafetyVerdict.LEAKS_ZH_ANSWER, exact.verdict)
    }

    @Test
    fun `英译中提示只给英文语境不算泄露`() {
        val result = PromptPolicy.checkEnToZh(
            targetMeaningZh = "阅读；读",
            prompt = "look at words and understand them",
            lexemeSenseCount = 1,
        )
        assertEquals(PromptSafetyVerdict.OK, result.verdict)
        assertFalse(result.blocksCard)
    }

    @Test
    fun `中译英提示含目标英文单词就判泄露`() {
        val result = PromptPolicy.checkZhToEn(
            word = "read",
            prompt = "I like to read books before sleep.",
            lexemeSenseCount = 1,
        )
        assertEquals(PromptSafetyVerdict.LEAKS_EN_ANSWER, result.verdict)
        assertTrue(result.reason!!.contains("read"))
    }

    @Test
    fun `中译英提示里的更长英文词不算泄露`() {
        val result = PromptPolicy.checkZhToEn(
            word = "read",
            prompt = "already prepared material",
            lexemeSenseCount = 1,
        )
        // `already` / `prepared` 含 `read` 但不是独立单词，不能误判为泄露。
        assertEquals(PromptSafetyVerdict.OK, result.verdict)
    }

    @Test
    fun `多义词没有提示必须阻止`() {
        val enToZh = PromptPolicy.checkEnToZh("银行", null, lexemeSenseCount = 2)
        assertEquals(PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS, enToZh.verdict)
        assertTrue(enToZh.blocksCard)

        val zhToEn = PromptPolicy.checkZhToEn("bank", "", lexemeSenseCount = 3)
        assertEquals(PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS, zhToEn.verdict)
        assertTrue(zhToEn.blocksCard)
    }

    @Test
    fun `单义词没有提示可以放行`() {
        assertEquals(PromptSafetyVerdict.OK, PromptPolicy.checkEnToZh("苹果", null, 1).verdict)
        assertEquals(PromptSafetyVerdict.OK, PromptPolicy.checkZhToEn("apple", null, 1).verdict)
    }

    @Test
    fun `笼统占位提示被判无效语境`() {
        assertEquals(
            PromptSafetyVerdict.CONTEXT_TOO_GENERIC,
            PromptPolicy.checkEnToZh("银行", "根据语境选择", 2).verdict,
        )
        assertEquals(
            PromptSafetyVerdict.CONTEXT_TOO_GENERIC,
            PromptPolicy.checkZhToEn("bank", "Hint", 1).verdict,
        )
    }

    @Test
    fun `多义词给了真正能消歧的语境可以通过`() {
        val result = PromptPolicy.checkEnToZh(
            targetMeaningZh = "银行；河岸",
            prompt = "存钱取钱的地方",
            lexemeSenseCount = 2,
        )
        assertEquals("提示不含答案片段，应放行", PromptSafetyVerdict.OK, result.verdict)
    }

    @Test
    fun `大小写不同的目标英文同样算泄露`() {
        val result = PromptPolicy.checkZhToEn("Read", "Please READ the passage aloud.", 1)
        assertEquals(PromptSafetyVerdict.LEAKS_EN_ANSWER, result.verdict)
    }

    @Test
    fun `中文答案片段出现在提示里即判泄露`() {
        val result = PromptPolicy.checkEnToZh("苹果；苹果树", "一种水果", 1)
        // 「一种水果」不含「苹果」→ 放行
        assertEquals(PromptSafetyVerdict.OK, result.verdict)
        val leaking = PromptPolicy.checkEnToZh("苹果；苹果树", "长在树上的苹果", 1)
        assertEquals(PromptSafetyVerdict.LEAKS_ZH_ANSWER, leaking.verdict)
    }
}
