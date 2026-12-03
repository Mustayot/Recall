package com.mustayot.recall.pronunciation

import com.mustayot.recall.pronunciation.net.HttpFetcher
import com.mustayot.recall.pronunciation.remote.AccentTag
import com.mustayot.recall.pronunciation.remote.AudioQuery
import com.mustayot.recall.pronunciation.remote.WikimediaCommonsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Wikimedia Commons 来源的解析与标题猜测（R1-A 第 1 节首选来源）。
 *
 * 用真实 API 的 `formatversion=2` 响应结构做夹具（离线解析，不发网络请求）；
 * 真实联网发现在 `AudioCoverageRealNetworkTest` 里跑。
 */
class WikimediaCommonsSourceTest {

    private fun source(): WikimediaCommonsSource {
        val engine = ScriptedHttpEngine()
        val fetcher = HttpFetcher(
            engine = engine,
            allowedHosts = HttpFetcher.DEFAULT_ALLOWED_HOSTS,
            sleeper = { },
            random = Random(1),
        )
        return WikimediaCommonsSource(fetcher)
    }

    private fun imageInfoJson(
        title: String,
        url: String,
        mime: String = "audio/ogg",
        size: Long = 12_345,
        artist: String? = "<a href=\"//commons.wikimedia.org/wiki/User:Dvortygirl\">Dvortygirl</a>",
        license: String? = "CC BY-SA 3.0",
        licenseUrl: String? = "https://creativecommons.org/licenses/by-sa/3.0",
        description: String? = "Pronunciation of the term in US English, recorded by Dvortygirl",
    ): String {
        // 用显式转义的普通字符串拼 JSON：比「裸字符串拼接」少一个踩坑的地方
        fun esc(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")
        val metaParts = mutableListOf<String>()
        if (artist != null) metaParts += "\"Artist\":{\"value\":\"" + esc(artist) + "\"}"
        if (license != null) metaParts += "\"LicenseShortName\":{\"value\":\"" + esc(license) + "\"}"
        if (licenseUrl != null) metaParts += "\"LicenseUrl\":{\"value\":\"" + esc(licenseUrl) + "\"}"
        if (description != null) metaParts += "\"ImageDescription\":{\"value\":\"" + esc(description) + "\"}"
        val meta = "{" + metaParts.joinToString(",") + "}"
        return "{"
            .plus("\"batchcomplete\":true,")
            .plus("\"query\":{\"pages\":[{")
            .plus("\"title\":\"" + esc(title) + "\",")
            .plus("\"pageid\":42,")
            .plus("\"imageinfo\":[{")
            .plus("\"size\":" + size + ",")
            .plus("\"mime\":\"" + esc(mime) + "\",")
            .plus("\"url\":\"" + esc(url) + "\",")
            .plus("\"descriptionurl\":\"https://commons.wikimedia.org/wiki/" + esc(title) + "\",")
            .plus("\"extmetadata\":" + meta)
            .plus("}]}]}}")
    }

    @Test
    fun `解析出URL作者许可与美式口音`() {
        val json = imageInfoJson(
            title = "File:En-us-read.ogg",
            url = "https://upload.wikimedia.org/wikipedia/commons/5/50/En-us-read.ogg",
        )
        val candidates = source().parse(json)
        assertEquals(1, candidates.size)
        val candidate = candidates.first()
        assertEquals("https://upload.wikimedia.org/wikipedia/commons/5/50/En-us-read.ogg", candidate.url)
        assertEquals("Dvortygirl", candidate.author)
        assertEquals("CC BY-SA 3.0", candidate.license)
        assertEquals("https://creativecommons.org/licenses/by-sa/3.0", candidate.licenseUrl)
        assertEquals(AccentTag.EN_US, candidate.accent)
        assertEquals("read", candidate.spokenForm)
        assertEquals("commons", candidate.apiSource)
        assertEquals("audio/ogg", candidate.mime)
        assertEquals(12_345L, candidate.bytes)
        assertTrue("来源页要能点回 Commons", candidate.sourcePage!!.startsWith("https://commons.wikimedia.org/wiki/File:"))
    }

    @Test
    fun `过去式文件名解析成read-past`() {
        val json = imageInfoJson(
            title = "File:En-us-read-past.ogg",
            url = "https://upload.wikimedia.org/wikipedia/commons/8/84/En-us-read-past.ogg",
        )
        val candidates = source().parse(json)
        assertTrue("必须解析出候选，json=$json", candidates.isNotEmpty())
        assertEquals("read-past", candidates.first().spokenForm)
    }

    @Test
    fun `英式文件被标成英式而不是硬当美式`() {
        val json = imageInfoJson(
            title = "File:En-uk-cheap.ogg",
            url = "https://upload.wikimedia.org/wikipedia/commons/1/10/En-uk-cheap.ogg",
            description = "Pronunciation of cheap in British English",
        )
        val ukCandidates = source().parse(json)
        assertTrue("必须解析出候选，json=$json", ukCandidates.isNotEmpty())
        val candidate = ukCandidates.first()
        assertEquals(AccentTag.EN_UK, candidate.accent)
        assertTrue(candidate.accentEvidence.contains("排除"))
    }

    @Test
    fun `缺少页面的返回被跳过`() {
        val json = """{"batchcomplete":true,"query":{"pages":[{"title":"File:En-us-nope.ogg","missing":true}]}}"""
        assertTrue(source().parse(json).isEmpty())
    }

    @Test
    fun `没有许可证字段时保持null不去编造`() {
        val json = imageInfoJson(
            title = "File:En-us-sin.ogg",
            url = "https://upload.wikimedia.org/wikipedia/commons/2/20/En-us-sin.ogg",
            artist = null,
            license = null,
            licenseUrl = null,
        )
        val sinCandidates = source().parse(json)
        assertTrue("必须解析出候选，json=$json", sinCandidates.isNotEmpty())
        val candidate = sinCandidates.first()
        assertNull(candidate.author)
        assertNull(candidate.license)
        assertNull("没有许可就留空，交给排序器排除", candidate.licenseUrl)
    }

    @Test
    fun `标题猜测覆盖大小写与扩展名变体`() {
        val titles = source().guessTitles(
            AudioQuery(word = "read", spokenForm = "read past", ipaUs = null, readingAmbiguous = true),
        )
        assertTrue(titles.contains("File:En-us-read-past.ogg"))
        assertTrue(titles.contains("File:en-us-read-past.ogg"))
        assertTrue(titles.contains("File:En-us-read_past.ogg"))
        assertTrue(titles.contains("File:En-us-read past.ogg"))
        assertTrue("不能把词形 read 也塞进来搞混读音", !titles.contains("File:En-us-read.ogg"))
    }

    @Test
    fun `HTML清理后作者是纯文本`() {
        assertEquals(
            "Dvortygirl",
            WikimediaCommonsSource.stripHtml("<a href=\"//x\">Dvortygirl</a>"),
        )
        assertEquals(
            "Joe & Jane",
            WikimediaCommonsSource.stripHtml("Joe &amp; Jane"),
        )
        assertNull(WikimediaCommonsSource.stripHtml("   "))
    }
}
