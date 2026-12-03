package com.mustayot.recall.pronunciation.remote

/**
 * 口音判定结果。**不允许**「未知」被当成美式用（R1-A 第 4 节：不得静默降级到英式或未知口音）。
 */
enum class AccentTag(val code: String) {
    EN_US("en-US"),
    EN_UK("en-GB"),
    EN_AU("en-AU"),
    EN_CA("en-CA"),
    UNKNOWN("unknown"),
    ;

    companion object {
        fun fromCode(code: String?): AccentTag = entries.firstOrNull { it.code.equals(code, ignoreCase = true) }
            ?: UNKNOWN
    }
}

/**
 * 口音判定结果 + 依据。
 *
 * @param confidence 0=没有任何标记；1=只从描述里看出来；2=文件名里就写明（最可靠）。排序时口音确定性优先。
 * @param evidence 命中/排除的具体片段，写进证据给人复核。
 */
data class AccentDetection(
    val tag: AccentTag,
    val evidence: String,
    val confidence: Int = 0,
)

/**
 * 一个候选音频（R1-A 第 1 节）。字段全部来自 API 实际返回值，不许补默认值假装齐全。
 */
data class AudioCandidate(
    val url: String,
    /** 该音频实际朗读的词形，如 `read`、`read-past`（来自文件名或 API 元数据）。 */
    val spokenForm: String,
    val accent: AccentTag,
    val author: String?,
    val license: String?,
    val licenseUrl: String?,
    val sourcePage: String?,
    /** `commons` / `freedictionary` / `wiktionary` / `kaikki`。 */
    val apiSource: String,
    val mime: String,
    val bytes: Long?,
    /** 口音判定依据。 */
    val accentEvidence: String = "",
    /** 口音确定性 0/1/2（见 [AccentDetection.confidence]）。 */
    val accentConfidence: Int = 0,
    /** 读音判定依据（文件名规则 / API 字段）。 */
    val readingEvidence: String = "",
    /** 读音确定性 2=文件名精确命中；1=API 元数据声明。 */
    val readingConfidence: Int = 0,
)

/** 被排除的候选 + 原因（写进证据，证明「不是随手丢的」）。 */
data class RejectedCandidate(
    val candidate: AudioCandidate,
    val reason: String,
)

data class RankingResult(
    /** 排序后的可用候选（空 = 这个读音拿不到可用音频）。 */
    val ranked: List<AudioCandidate>,
    val rejected: List<RejectedCandidate>,
) {
    fun bestOrNull(): AudioCandidate? = ranked.firstOrNull()
}

/**
 * 查询一个具体读音需要哪些音频。
 *
 * @param spokenForm 该读音实际朗读的词形（原形 `read`、过去式 `read-past`）；由调用方从
 *        `pronunciations.spokenForm` 或词条推导，**不能**用拼写猜读音。
 * @param readingAmbiguous 是否为异音同形词（同拼写多读音）。为 true 时，文件名匹配不上读音就必须报
 *        「读音无法确认」，绝不能退而求其次选个同名文件。
 */
data class AudioQuery(
    val word: String,
    val spokenForm: String,
    val ipaUs: String?,
    val readingAmbiguous: Boolean,
)

/** 一个音频来源（Commons / FreeDictionary / …）。 */
interface AudioSourceDiscovery {
    /** `commons` / `freedictionary` / `wiktionary` / `kaikki`。 */
    val apiSource: String

    suspend fun discover(query: AudioQuery): List<AudioCandidate>
}

/**
 * 词形归一：文件名里的 `En-us-read-past.ogg` 与 API 里的 `read past` 必须能对上。
 *
 * 规则：小写 → 所有 `_`、`.`、`-`、空白折叠成单个 `-` → 去掉首尾 `-`。
 */
object SpokenFormNormalizer {

    fun normalize(raw: String): String = raw.trim()
        .lowercase()
        .replace(Regex("[_\\-.\\s]+"), "-")
        .trim('-')

    /** 从 Commons 文件名取读音词形：`En-us-read-past.ogg` → `read-past`，`En-us-read.ogg` → `read`。 */
    fun fromFileName(fileName: String): String? {
        val stem = fileName.substringBeforeLast('.', fileName)
        if (stem.isBlank()) return null
        var body = stem
        // 去掉语言/口音前缀（En-us- / en-us- / En-uk- / En-us 空格 ...）
        body = body.replace(
            Regex("^en[-_ ]?(us|uk|gb|au|ca|nz)[-_ ]?", RegexOption.IGNORE_CASE),
            "",
        )
        // Lingua Libre 命名：LL-Q1860 (eng)-Speaker-word
        body = body.replace(
            Regex("^ll-[^-]*-\\s*\\([^)]*\\)-", RegexOption.IGNORE_CASE),
            "",
        )
        // Commons 上还有 `En-us-thank you 1.ogg` 这种带序号的
        body = body.replace(Regex("[\\s_]+\\d+$"), "")
        // 尾部口音标记：`read-us.mp3` → `read`（Free Dictionary 的命名法）
        body = body.replace(
            Regex("[-_ ](us|uk|gb|au|ca|nz)([-_ ]?\\d+)?$", RegexOption.IGNORE_CASE),
            "",
        )
        // 中间的 accent 记号（Free Dictionary 命名：`the-us-stressed.mp3`）
        var cleaned = normalize(body).replace(Regex("(^|-)(us|uk|gb|au|ca|nz)(?=-|$)"), "")
        // 弱读/重读/语速等变体限定：同一个读音词形，具体变体记在证据 detail 里
        cleaned = cleaned.replace(
            Regex("-(stressed|unstressed|formal|casual|reduced|strong|weak|fast|slow)$"),
            "",
        )
        // 尾部序号（`all_right1` / `thank_you_1` 里的 1）只是消歧编号，不是读音的一部分
        cleaned = cleaned.replace(Regex("\\d{1,2}$"), "").trim('-').trim('-')
        return cleaned.ifBlank { null }
    }

    /**
     * 「用于比对」的归一化：在 [normalize] 之上再去掉 accent 记号、弱读/重读限定与尾部序号。
     * 两侧都必须走这一条，否则 `present-verb1` 与 `present verb1` 会假不匹配。
     */
    fun normalizeForMatch(raw: String): String {
        var value = normalize(raw)
        value = value.replace(Regex("(^|-)(us|uk|gb|au|ca|nz)(?=-|$)"), "")
        value = value.replace(
            Regex("-(stressed|unstressed|formal|casual|reduced|strong|weak|fast|slow)$"),
            "",
        )
        value = value.replace(Regex("\\d{1,2}$"), "")
        return value.trim('-')
    }

    /** 是否能匹配目标读音（`read` 与 `read-past` 不匹配；`thank you` 与 `thank-you` 匹配）。 */
    fun matches(fileNameSpokenForm: String?, target: String): Boolean {
        if (fileNameSpokenForm.isNullOrBlank()) return false
        return normalizeForMatch(fileNameSpokenForm) == normalizeForMatch(target)
    }
}

/**
 * 口音判定（R1-A 第 1 节）。
 *
 * 允许判为美式的标记：文件名或描述含 `en-us` / `en_us` / `United States English` / `American English`。
 * 一律排除的标记：`en-uk` / `en-gb` / `en-au` / `en-ca` / `LL-`（Lingua Libre，无口音声明）/ `British`。
 * 两套标记同时出现时，**排除优先**（宁可判 UNKNOWN 让上层报不可用，也不许误标美式）。
 */
object AccentDetector {

    private val usSubstringMarkers = listOf(
        "en-us", "en_us", "enus",
        "united states english", "american english", "general american",
    )

    private val exclusionSubstringMarkers = listOf(
        "en-uk", "en_uk", "en-gb", "en_gb", "en-au", "en_au", "en-ca", "en_ca", "en-nz", "en_nz",
        "british", "australian", "canadian",
    )

    /** 文件名里的独立 token 记号（`the-us-stressed.mp3` / `cop-au.mp3` / `En-us-read.ogg`）。 */
    private fun tokens(fileName: String): Set<String> =
        fileName.substringBeforeLast('.', fileName)
            .lowercase()
            .split(Regex("[-_.\\s()]+"))
            .filter { it.isNotBlank() }
            .toSet()

    fun detect(fileName: String, description: String?): AccentDetection {
        val name = fileName.lowercase()
        val desc = (description ?: "").lowercase()
        val haystack = "$name $desc"

        // Lingua Libre 文件没有任何口音声明（说话人遍布全球），一律不当美式。
        if (haystack.contains("ll-q") || Regex("(^|[\\s(])ll-").containsMatchIn(haystack)) {
            return AccentDetection(AccentTag.UNKNOWN, "Lingua Libre 文件无口音声明，不作美式使用", 0)
        }

        // 1) 排除优先：宁可判 UNKNOWN 让上层报不可用，也不许把英式/澳式误标成美式。
        val nameTokens = tokens(fileName)
        val excludedToken = listOf("uk", "gb", "british", "au", "australian", "ca", "canadian", "nz")
            .firstOrNull { it in nameTokens }
        if (excludedToken != null) {
            val tag = when (excludedToken) {
                "uk", "gb", "british" -> AccentTag.EN_UK
                "au", "australian" -> AccentTag.EN_AU
                "ca", "canadian" -> AccentTag.EN_CA
                else -> AccentTag.UNKNOWN
            }
            return AccentDetection(tag, "文件名 token `$excludedToken` 命中排除标记", 2)
        }
        exclusionSubstringMarkers.firstOrNull { haystack.contains(it) }?.let { marker ->
            val tag = when {
                marker.contains("uk") || marker.contains("gb") || marker.contains("british") -> AccentTag.EN_UK
                marker.contains("au") || marker.contains("australian") -> AccentTag.EN_AU
                marker.contains("ca") || marker.contains("canadian") -> AccentTag.EN_CA
                else -> AccentTag.UNKNOWN
            }
            val where = if (name.contains(marker)) "文件名" else "描述"
            return AccentDetection(tag, "$where 命中排除标记 `$marker`", 2)
        }

        // 2) 美式：文件名 token（最硬）→ 文件名子串 → 描述子串（最弱）。
        if ("us" in nameTokens || "american" in nameTokens) {
            return AccentDetection(AccentTag.EN_US, "文件名 token `us` 命中美式标记", 2)
        }
        usSubstringMarkers.firstOrNull { name.contains(it) }?.let { marker ->
            return AccentDetection(AccentTag.EN_US, "文件名命中美式标记 `$marker`", 2)
        }
        usSubstringMarkers.firstOrNull { desc.contains(it) }?.let { marker ->
            return AccentDetection(AccentTag.EN_US, "描述命中美式标记 `$marker`", 1)
        }
        val isolatedUs = listOf("(us)", "_us_", "-us.", "/us/", " us ")
        isolatedUs.firstOrNull { name.contains(it) }?.let { marker ->
            return AccentDetection(AccentTag.EN_US, "文件名命中美式标记 `$marker`", 2)
        }
        isolatedUs.firstOrNull { desc.contains(it) }?.let { marker ->
            return AccentDetection(AccentTag.EN_US, "描述命中美式标记 `$marker`", 1)
        }
        return AccentDetection(AccentTag.UNKNOWN, "文件名与描述都没有口音标记", 0)
    }
}
