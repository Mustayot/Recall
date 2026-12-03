package com.mustayot.recall.pronunciation

import com.mustayot.recall.pronunciation.remote.AccentDetector
import com.mustayot.recall.pronunciation.remote.AccentTag
import com.mustayot.recall.pronunciation.remote.AudioCandidate
import com.mustayot.recall.pronunciation.remote.AudioCandidateRanker
import com.mustayot.recall.pronunciation.remote.AudioQuery
import com.mustayot.recall.pronunciation.remote.SpokenFormNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 来源发现里的「口音判定 + 读音判定 + 排序」规则（R1-A 第 1 节）。
 *
 * 重点：英式/澳式/加式/Lingua Libre 一律排除；异音同形词只认朗读词形匹配的文件；
 * 缺授权字段的候选不要；排序按「口音确定性 > 读音匹配 > 授权完整 > 大小」。
 */
class AudioCandidateRankerTest {

    private val ranker = AudioCandidateRanker()

    private fun candidate(
        url: String,
        spokenForm: String,
        accent: AccentTag = AccentTag.EN_US,
        accentConfidence: Int = 2,
        readingConfidence: Int = 2,
        author: String? = "Dvortygirl",
        license: String? = "CC BY-SA 3.0",
        licenseUrl: String? = "https://creativecommons.org/licenses/by-sa/3.0",
        bytes: Long? = 20_000,
    ) = AudioCandidate(
        url = url,
        spokenForm = spokenForm,
        accent = accent,
        author = author,
        license = license,
        licenseUrl = licenseUrl,
        sourcePage = "https://commons.wikimedia.org/wiki/File:${url.substringAfterLast('/')}",
        apiSource = "commons",
        mime = "audio/ogg",
        bytes = bytes,
        accentEvidence = "文件名命中美式标记 en-us",
        accentConfidence = accentConfidence,
        readingEvidence = "文件名解析",
        readingConfidence = readingConfidence,
    )

    private fun query(word: String, spokenForm: String, ambiguous: Boolean = false) =
        AudioQuery(word = word, spokenForm = spokenForm, ipaUs = null, readingAmbiguous = ambiguous)

    @Test
    fun `文件名能解析出读音词形`() {
        assertEquals("read-past", SpokenFormNormalizer.fromFileName("En-us-read-past.ogg"))
        assertEquals("read", SpokenFormNormalizer.fromFileName("En-us-read.ogg"))
        assertEquals("address", SpokenFormNormalizer.fromFileName("en-us-address.ogg"))
        assertEquals("thank-you", SpokenFormNormalizer.fromFileName("En-us-thank_you.ogg"))
        assertEquals("all-right", SpokenFormNormalizer.fromFileName("en-us-all_right1.ogg"))
        assertEquals("read", SpokenFormNormalizer.fromFileName("read-us.mp3"))
    }

    @Test
    fun `空格与连字符视为同一个读音词形`() {
        assertTrue(SpokenFormNormalizer.matches("read-past", "read past"))
        assertTrue(SpokenFormNormalizer.matches("thank-you", "thank you"))
        assertFalse("read 与 read past 必须区分", SpokenFormNormalizer.matches("read", "read past"))
        assertFalse(SpokenFormNormalizer.matches(null, "read"))
    }

    @Test
    fun `英式与澳式加式口音一律排除`() {
        val uk = AccentDetector.detect("En-uk-cheap.ogg", "Pronunciation of cheap in British English")
        assertEquals(AccentTag.EN_UK, uk.tag)
        val au = AccentDetector.detect("En-au-cop.ogg", null)
        assertEquals(AccentTag.EN_AU, au.tag)
        val ca = AccentDetector.detect("En-ca-jeep.oga", null)
        assertEquals(AccentTag.EN_CA, ca.tag)

        val result = ranker.rank(
            listOf(
                candidate("https://upload.wikimedia.org/a/En-uk-cheap.ogg", "cheap", accent = AccentTag.EN_UK),
                candidate("https://upload.wikimedia.org/a/En-au-cheap.ogg", "cheap", accent = AccentTag.EN_AU),
            ),
            query("cheap", "cheap"),
        )
        assertTrue("英式/澳式都不能用", result.ranked.isEmpty())
        assertEquals(2, result.rejected.size)
        assertTrue(result.rejected.all { it.reason.contains("口音") })
    }

    @Test
    fun `LinguaLibre文件不算美式`() {
        val detection = AccentDetector.detect("LL-Q1860 (eng)-Vealhurl-fool.wav", null)
        assertEquals(AccentTag.UNKNOWN, detection.tag)
        assertTrue(detection.evidence.contains("Lingua Libre"))
    }

    @Test
    fun `描述里的美式标记确定性低于文件名`() {
        val fromFile = AccentDetector.detect("En-us-address.ogg", null)
        val fromDescription = AccentDetector.detect("address.ogg", "Audio pronunciation of the term in United States English")
        assertEquals(AccentTag.EN_US, fromFile.tag)
        assertEquals(AccentTag.EN_US, fromDescription.tag)
        assertTrue("文件名证据更硬", fromFile.confidence > fromDescription.confidence)
    }

    @Test
    fun `没有口音标记的候选被排除而不是降级采用`() {
        val detection = AccentDetector.detect("address.ogg", "Pronunciation of the term")
        assertEquals(AccentTag.UNKNOWN, detection.tag)
        val result = ranker.rank(
            listOf(candidate("https://upload.wikimedia.org/a/address.ogg", "address", accent = AccentTag.UNKNOWN)),
            query("address", "address"),
        )
        assertTrue(result.ranked.isEmpty())
        assertTrue(result.rejected.first().reason.contains("口音"))
    }

    @Test
    fun `异音同形词只留朗读词形匹配的文件`() {
        val result = ranker.rank(
            listOf(
                candidate("https://upload.wikimedia.org/a/En-us-read.ogg", "read"),
                candidate("https://upload.wikimedia.org/a/En-us-read-past.ogg", "read-past"),
            ),
            query("read", "read past", ambiguous = true),
        )
        assertEquals("过去式读音只能绑定 read-past 文件", 1, result.ranked.size)
        assertEquals("read-past", result.ranked.first().spokenForm)
        assertTrue(result.rejected.first().reason.contains("读音不匹配"))
        assertTrue(result.rejected.first().reason.contains("异音同形词"))
    }

    @Test
    fun `缺授权的候选被排除`() {
        val result = ranker.rank(
            listOf(
                candidate(
                    "https://upload.wikimedia.org/a/En-us-read.ogg",
                    "read",
                    author = null,
                    license = null,
                    licenseUrl = null,
                ),
            ),
            query("read", "read"),
        )
        assertTrue(result.ranked.isEmpty())
        assertTrue(result.rejected.first().reason.contains("许可证"))
    }

    @Test
    fun `http候选被排除`() {
        val result = ranker.rank(
            listOf(candidate("http://upload.wikimedia.org/a/En-us-read.ogg", "read")),
            query("read", "read"),
        )
        assertTrue(result.ranked.isEmpty())
        assertTrue(result.rejected.first().reason.contains("https"))
    }

    @Test
    fun `超过8MiB的候选被排除`() {
        val result = ranker.rank(
            listOf(candidate("https://upload.wikimedia.org/a/En-us-read.ogg", "read", bytes = 9L * 1024 * 1024)),
            query("read", "read"),
        )
        assertTrue(result.ranked.isEmpty())
        assertTrue(result.rejected.first().reason.contains("上限"))
    }

    @Test
    fun `排序先看口音确定性再看读音和授权最后看体积`() {
        val result = ranker.rank(
            listOf(
                // 描述级口音 + 授权齐全 + 体积小
                candidate(
                    "https://upload.wikimedia.org/a/desc.ogg", "read",
                    accentConfidence = 1, bytes = 5_000,
                ),
                // 文件名级口音 + 授权齐全 + 体积大
                candidate(
                    "https://upload.wikimedia.org/a/name-big.ogg", "read",
                    accentConfidence = 2, bytes = 900_000,
                ),
                // 文件名级口音 + 授权缺一项 + 体积最小
                candidate(
                    "https://upload.wikimedia.org/a/name-small.ogg", "read",
                    accentConfidence = 2, licenseUrl = null, bytes = 1_000,
                ),
            ),
            query("read", "read"),
        )
        assertEquals(3, result.ranked.size)
        assertEquals("口音确定性最高优先", "name-big.ogg", result.ranked[0].url.substringAfterLast('/'))
        assertEquals("同样文件名级口音时授权更全的优先", "name-small.ogg", result.ranked[1].url.substringAfterLast('/'))
        assertEquals("描述级口音排最后", "desc.ogg", result.ranked[2].url.substringAfterLast('/'))
        assertNotNull(result.bestOrNull())
    }
}
