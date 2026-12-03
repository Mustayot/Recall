package com.mustayot.recall.core.pronunciation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R04：统一发音可用性判定的单元测试。
 *
 * 这些断言是队列、评分事务、UI 三处共用判定的行为契约：任何一处实现走偏，都应该先在这里红灯。
 */
class PronunciationPolicyTest {

    private fun facts(
        ambiguous: Boolean = false,
        present: Boolean = true,
        formatVerified: Boolean = true,
        sourceVerified: Boolean = true,
        audited: Boolean = false,
        american: Boolean = true,
        readingConfirmed: Boolean = true,
        ttsVerified: Boolean = false,
        homophone: Boolean = false,
    ) = PronunciationFacts(
        isAmbiguousReading = ambiguous,
        recordingPresent = present,
        recordingFormatVerified = formatVerified,
        recordingSourceVerified = sourceVerified,
        recordingHumanAudited = audited,
        recordingAccentAmerican = american,
        recordingReadingConfirmed = readingConfirmed,
        ttsEngineVerified = ttsVerified,
        ttsVoiceName = if (ttsVerified) "en-us-x-sfg#female_1-local" else null,
        homophoneGrouped = homophone,
    )

    @Test
    fun `来源可信且可解码的美式录音不用人工审听就能用于普通词`() {
        val result = PronunciationPolicy.evaluate(facts(audited = false))
        assertTrue("普通词录音可用", result.playable)
        assertTrue("普通词听音卡准入", result.listeningCardAllowed)
        assertEquals(AudioSourceKind.RECORDING, result.kind)
        assertNull(result.reason)
    }

    @Test
    fun `人工审听不是可用的前提条件`() {
        val unaudited = PronunciationPolicy.evaluate(facts(audited = false))
        val audited = PronunciationPolicy.evaluate(facts(audited = true))
        assertEquals(unaudited.playable, audited.playable)
        assertEquals(unaudited.listeningCardAllowed, audited.listeningCardAllowed)
    }

    @Test
    fun `格式未验证的录音不可用并给出原因`() {
        val result = PronunciationPolicy.evaluate(facts(formatVerified = false))
        assertFalse(result.playable)
        assertEquals(AudioSourceKind.NONE, result.kind)
        assertNotNull(result.reason)
        assertTrue("原因要说明格式问题：${result.reason}", result.reason!!.contains("格式"))
    }

    @Test
    fun `来源或许可未核验的录音不可用`() {
        val result = PronunciationPolicy.evaluate(facts(sourceVerified = false))
        assertFalse(result.playable)
        assertTrue(result.reason!!.contains("来源") || result.reason!!.contains("许可"))
    }

    @Test
    fun `非美式口音的录音绝不使用且不静默改放英式`() {
        val withTts = PronunciationPolicy.evaluate(facts(american = false, ttsVerified = true))
        assertTrue("有实测通过的 en-US TTS 时可以改走 TTS", withTts.playable)
        assertEquals("绝不能播英式录音", AudioSourceKind.TTS, withTts.kind)
        assertTrue("必须说明录音不是美式：" + withTts.reason, withTts.reason!!.contains("美式"))

        val withoutTts = PronunciationPolicy.evaluate(facts(american = false, ttsVerified = false))
        assertFalse("没有 TTS 时不可用", withoutTts.playable)
        assertEquals(AudioSourceKind.NONE, withoutTts.kind)
        assertTrue(withoutTts.reason!!.contains("美式"))
    }

    @Test
    fun `异音同形词读音未确认时不可用且不能用TTS顶替`() {
        val result = PronunciationPolicy.evaluate(
            facts(ambiguous = true, readingConfirmed = false, ttsVerified = true),
        )
        assertFalse(result.playable)
        assertFalse(result.listeningCardAllowed)
        assertEquals(AudioSourceKind.NONE, result.kind)
        assertTrue("必须说明不能替代：${result.reason}", result.reason!!.contains("合成语音") ||
            result.reason!!.contains("歧义"))
    }

    @Test
    fun `异音同形词读音已确认时可用`() {
        val result = PronunciationPolicy.evaluate(facts(ambiguous = true, readingConfirmed = true))
        assertTrue(result.playable)
        assertTrue(result.listeningCardAllowed)
        assertEquals(AudioSourceKind.RECORDING, result.kind)
    }

    @Test
    fun `同音词组能放音但听音卡禁用`() {
        val result = PronunciationPolicy.evaluate(facts(homophone = true))
        assertTrue("能放音", result.playable)
        assertFalse("听音卡不可用", result.listeningCardAllowed)
        assertTrue(result.reason!!.contains("同音"))
    }

    @Test
    fun `没有录音但TTS引擎实测通过时普通词走TTS`() {
        val result = PronunciationPolicy.evaluate(facts(present = false, ttsVerified = true))
        assertTrue(result.playable)
        assertTrue(result.listeningCardAllowed)
        assertEquals(AudioSourceKind.TTS, result.kind)
    }

    @Test
    fun `没有录音也没有验证过的TTS时明确不可用`() {
        val result = PronunciationPolicy.evaluate(facts(present = false, ttsVerified = false))
        assertFalse(result.playable)
        assertFalse(result.listeningCardAllowed)
        assertEquals(AudioSourceKind.NONE, result.kind)
        assertNotNull(result.reason)
    }

    @Test
    fun `录音存在但TTS也未验证时普通词仍不可用`() {
        val result = PronunciationPolicy.evaluate(
            facts(present = true, formatVerified = false, ttsVerified = false),
        )
        assertFalse(result.playable)
        assertFalse(result.listeningCardAllowed)
    }

    @Test
    fun `listeningCardAllowed快捷方法与evaluate一致`() {
        val samples = listOf(
            facts(),
            facts(ambiguous = true, readingConfirmed = false),
            facts(homophone = true),
            facts(present = false, ttsVerified = true),
            facts(american = false),
        )
        samples.forEach { sample ->
            assertEquals(
                PronunciationPolicy.evaluate(sample).listeningCardAllowed,
                PronunciationPolicy.listeningCardAllowed(sample),
            )
        }
    }

    @Test
    fun `录音可用的判定包含全部五项事实`() {
        val base = facts()
        assertTrue(base.recordingUsable)
        assertFalse(facts(present = false).recordingUsable)
        assertFalse(facts(formatVerified = false).recordingUsable)
        assertFalse(facts(sourceVerified = false).recordingUsable)
        assertFalse(facts(american = false).recordingUsable)
        assertFalse(facts(readingConfirmed = false).recordingUsable)
    }
}
