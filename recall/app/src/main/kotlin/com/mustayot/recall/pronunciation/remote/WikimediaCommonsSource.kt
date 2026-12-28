package com.mustayot.recall.pronunciation.remote

import com.mustayot.recall.pronunciation.net.HttpFetcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * Wikimedia Commons 真人录音来源（R1-A 第 1 节首选）。
 *
 * 走 MediaWiki 的 `action=query&prop=imageinfo&iiprop=url|size|mime|extmetadata`，
 * 拿到的是**文件页自己声明**的 URL / 作者 / 许可证 / 描述，不是我们猜的。
 *
 * 两步走：
 *  1. 直接按 Commons 的 en-US 命名约定猜标题（`File:En-us-read-past.ogg` 这种）；
 *     Commons 上英文发音文件绝大多数叫 `En-us-<词>.ogg` / `en-us-<词>.ogg`，猜标题比全站搜索省流量也稳；
 *  2. 猜不到才用 `list=search`（namespace 6 = File）兜底。
 *
 * 刻意**不**做的事：不下载整站索引、不按拼音/拼写猜读音、不把 `En-us-read.ogg` 同时喂给两个读音。
 */
class WikimediaCommonsSource(
    private val fetcher: HttpFetcher,
    private val maxTitlesPerQuery: Int = 40,
) : AudioSourceDiscovery {

    override val apiSource: String = "commons"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override suspend fun discover(query: AudioQuery): List<AudioCandidate> {
        val direct = fetchImageInfo(guessTitles(query))
        if (direct.isNotEmpty()) return direct
        return fetchImageInfo(searchTitles(query))
    }

    // ── 标题生成 / 搜索 ──

    /** 按 Commons 命名约定猜标题。只猜「词形 + 口音前缀 + 常见扩展名」，不猜读音。 */
    fun guessTitles(query: AudioQuery): List<String> {
        val normalized = SpokenFormNormalizer.normalize(query.spokenForm)
        if (normalized.isBlank()) return emptyList()
        val forms = linkedSetOf(normalized, normalized.replace('-', '_'), normalized.replace('-', ' '))
        val titles = linkedSetOf<String>()
        forms.forEach { form ->
            listOf("En-us-", "en-us-").forEach { prefix ->
                listOf("ogg", "oga", "wav").forEach { ext -> titles += "File:$prefix$form.$ext" }
            }
        }
        // 带序号的变体（Commons 上真实存在 all_right1.ogg / thank_you_1.ogg / thank you 1.ogg 这种）
        forms.filter { it.contains('_') || it.contains(' ') }.forEach { form ->
            listOf("_1", "1", "_2", " 1").forEach { suffix ->
                titles += "File:En-us-$form$suffix.ogg"
                titles += "File:en-us-$form$suffix.ogg"
            }
        }
        return titles.take(maxTitlesPerQuery)
    }

    private suspend fun searchTitles(query: AudioQuery): List<String> {
        val keyword = URLEncoder.encode("${query.word} pronunciation", "UTF-8")
        val url = "$API?action=query&format=json&formatversion=2&list=search" +
            "&srnamespace=6&srlimit=20&srsearch=$keyword"
        val body = runCatching { fetcher.fetchBytes(url, JSON_LIMIT) }.getOrNull() ?: return emptyList()
        val root = runCatching { json.parseToJsonElement(body.bytes.decodeToString()).jsonObject }.getOrNull()
            ?: return emptyList()
        val hits = root["query"]?.jsonObject?.get("search")?.jsonArray ?: return emptyList()
        val word = SpokenFormNormalizer.normalize(query.word)
        return hits.mapNotNull { element ->
            val title = element.jsonObject["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val normalizedTitle = SpokenFormNormalizer.normalize(title)
            if (!normalizedTitle.contains(word)) return@mapNotNull null
            title
        }.take(maxTitlesPerQuery)
    }

    // ── imageinfo ──

    private suspend fun fetchImageInfo(titles: List<String>): List<AudioCandidate> {
        if (titles.isEmpty()) return emptyList()
        val collected = mutableListOf<AudioCandidate>()
        titles.chunked(maxTitlesPerQuery).forEach { chunk ->
            val encodedTitles = chunk.joinToString("%7C") { URLEncoder.encode(it, "UTF-8") }
            val url = "$API?action=query&format=json&formatversion=2" +
                "&prop=imageinfo&iiprop=url%7Csize%7Cmime%7Cextmetadata&titles=$encodedTitles"
            val body = runCatching { fetcher.fetchBytes(url, JSON_LIMIT) }.getOrNull() ?: return@forEach
            collected += parse(body.bytes.decodeToString())
        }
        return collected
    }

    fun parse(body: String): List<AudioCandidate> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val pages = root["query"]?.jsonObject?.get("pages")?.let { element ->
            when (element) {
                is JsonArray -> element
                is JsonObject -> JsonArray(element.values.toList())
                else -> null
            }
        } ?: return emptyList()

        return pages.mapNotNull { pageElement ->
            val page = pageElement.jsonObject
            if (page["missing"]?.jsonPrimitive?.content?.isNotEmpty() == true) return@mapNotNull null
            val title = page["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val info = page["imageinfo"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@mapNotNull null
            toCandidate(title, info)
        }
    }

    private fun toCandidate(title: String, info: JsonObject): AudioCandidate? {
        val url = info["url"]?.jsonPrimitive?.contentOrNull ?: return null
        val fileName = title.removePrefix("File:").replace('_', ' ')
        val meta = info["extmetadata"]?.jsonObject
        val description = stripHtml(meta?.metaString("ImageDescription"))
        val accent = AccentDetector.detect(fileName, description)
        val spokenForm = SpokenFormNormalizer.fromFileName(fileName)
            ?: SpokenFormNormalizer.normalize(fileName.substringBeforeLast('.'))
                .ifBlank { return null }
        val mime = info["mime"]?.jsonPrimitive?.contentOrNull ?: guessMime(fileName)
        return AudioCandidate(
            url = url,
            spokenForm = spokenForm,
            accent = accent.tag,
            author = stripHtml(meta?.metaString("Artist")) ?: stripHtml(meta?.metaString("Credit")),
            license = meta?.metaString("LicenseShortName")?.let { stripHtml(it) }
                ?: meta?.metaString("UsageTerms")?.let { stripHtml(it) },
            licenseUrl = meta?.metaString("LicenseUrl")?.let { stripHtml(it) },
            sourcePage = sourcePageFor(title),
            apiSource = apiSource,
            mime = mime,
            bytes = info["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull(),
            accentEvidence = accent.evidence,
            accentConfidence = accent.confidence,
            readingEvidence = "文件名 `$fileName` 解析出读音词形 `$spokenForm`",
            readingConfidence = 2,
        )
    }

    private fun JsonObject.metaString(key: String): String? =
        (this[key] as? JsonObject)?.get("value")?.jsonPrimitive?.contentOrNull

    companion object {
        const val API: String = "https://commons.wikimedia.org/w/api.php"

        /** 元数据 JSON 很小，给 1 MiB 上限足够（防止被塞一个巨型响应）。 */
        private const val JSON_LIMIT = 1L * 1024L * 1024L

        fun sourcePageFor(title: String): String {
            val path = title.replace(' ', '_')
            val encoded = URLEncoder.encode(path, "UTF-8")
                .replace("+", "%20")
                .replace("%3A", ":")
            return "https://commons.wikimedia.org/wiki/$encoded"
        }

        fun guessMime(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
            "ogg", "oga" -> "audio/ogg"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            else -> "application/octet-stream"
        }

        /** extmetadata 里的 HTML 片段（`<a href=...>Dvortygirl</a>`）要清成纯文本再入库。 */
        fun stripHtml(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val noTags = raw.replace(Regex("<[^>]*>"), " ")
            val decoded = noTags
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ")
            return decoded.replace(Regex("\\s+"), " ").trim().ifBlank { null }
        }
    }
}
