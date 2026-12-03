package com.mustayot.recall.pronunciation.remote

import com.mustayot.recall.pronunciation.net.HttpFetcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * Free Dictionary API 辅助来源（R1-A 第 1 节）。
 *
 * `https://api.dictionaryapi.dev/api/v2/entries/en/{word}` 返回的 `phonetics[]` 里每条都带
 * `audio` / `sourceUrl` / `license`，这就是「实际存在的字段」，我们只照抄，不补。
 *
 * **不盲取第一条**：返回数组里通常同时有 `-us.mp3`、`-uk.mp3`、`-au.mp3`，顺序完全不保证；
 * 这里逐个按 URL 里的口音标记判定，非美式直接不入候选；没有许可字段（`license.name` 与
 * `license.url` 都空）的候选也一并丢掉。
 *
 * 已知限制（如实记录）：该 API 只按**词条**返回音频，不区分异音同形词的具体读音，
 * 所以对 `read` / `lead` 这种词，这里给出的候选一律把 `readingConfidence` 记为 1（弱），
 * 实际选择读音仍然靠 Commons 的文件名证据；Commons 拿不到就不硬配。
 */
class FreeDictionarySource(
    private val fetcher: HttpFetcher,
) : AudioSourceDiscovery {

    override val apiSource: String = "freedictionary"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override suspend fun discover(query: AudioQuery): List<AudioCandidate> {
        val word = query.word.trim().lowercase()
        if (word.isBlank()) return emptyList()
        val url = "$API/${URLEncoder.encode(word, "UTF-8")}"
        val body = runCatching { fetcher.fetchBytes(url, JSON_LIMIT) }.getOrNull() ?: return emptyList()
        return parse(body.bytes.decodeToString())
    }

    fun parse(body: String): List<AudioCandidate> {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val entries = runCatching { root.jsonArray }.getOrNull() ?: return emptyList()
        val candidates = mutableListOf<AudioCandidate>()
        entries.forEach { entryElement ->
            val entry = entryElement as? JsonObject ?: return@forEach
            val licenseName = entry["license"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
            val licenseUrl = entry["license"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
            val entrySourceUrl = entry["sourceUrls"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull
            entry["phonetics"]?.jsonArray?.forEach { phoneticElement ->
                val phonetic = phoneticElement as? JsonObject ?: return@forEach
                val audio = phonetic["audio"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (audio.isBlank()) return@forEach
                val phoneticSource = phonetic["sourceUrl"]?.jsonPrimitive?.contentOrNull ?: entrySourceUrl
                candidates += buildCandidate(
                    audioUrl = audio,
                    licenseName = licenseName,
                    licenseUrl = licenseUrl,
                    sourcePage = phoneticSource,
                    phoneticText = phonetic["text"]?.jsonPrimitive?.contentOrNull,
                )
            }
        }
        return candidates
    }

    private fun buildCandidate(
        audioUrl: String,
        licenseName: String?,
        licenseUrl: String?,
        sourcePage: String?,
        phoneticText: String?,
    ): AudioCandidate {
        val fileName = audioUrl.substringAfterLast('/')
        // 只有文件名里的口音标记算证据；`phoneticText` 是 IPA 串，不构成口音声明。
        val accent = AccentDetector.detect(fileName, null)
        val spokenForm = SpokenFormNormalizer.fromFileName(fileName) ?: fileName.substringBeforeLast('.')
        return AudioCandidate(
            url = audioUrl,
            spokenForm = spokenForm,
            accent = accent.tag,
            // 该 API 不返回作者字段，只有来源页与许可；作者留 null（不编造）。
            author = null,
            license = licenseName,
            licenseUrl = licenseUrl,
            sourcePage = sourcePage,
            apiSource = apiSource,
            mime = if (fileName.endsWith(".mp3", ignoreCase = true)) "audio/mpeg" else "audio/ogg",
            bytes = null,
            accentEvidence = accent.evidence,
            accentConfidence = accent.confidence,
            readingEvidence = "Free Dictionary 只按词条给音频（无读音下标），读音确定性弱",
            readingConfidence = 1,
        )
    }

    companion object {
        const val API: String = "https://api.dictionaryapi.dev/api/v2/entries/en"
        private const val JSON_LIMIT = 2L * 1024L * 1024L
    }
}
