package com.mustayot.recall.pronunciation.remote

import com.mustayot.recall.pronunciation.net.HttpFetcherConfig

/**
 * 候选排序与排除（R1-A 第 1 节）。
 *
 * 排除（硬性，不给「差不多」留口子）：
 *  1. 口音不是明确美式 → 排除。绝不静默降级到英式/未知口音；
 *  2. URL 不是 https → 排除（传输层还会再拦一次，双保险）；
 *  3. 读音词形与目标读音不匹配 → 排除。异音同形词（read 原形 / 过去式）因此只有正确那个文件能活下来；
 *  4. 授权字段全缺（license 与 licenseUrl 都空）→ 排除。宁可用 TTS，也不留没授权的录音；
 *  5. 体积超过 8 MiB → 排除（下载层还有一道上限）。
 *
 * 排序：口音确定性 > 读音匹配确定性 > 授权完整度 > 体积（小优先）。
 * 体积小优先的理由：同样可信的录音里，小文件省流量、加载快。
 */
class AudioCandidateRanker(
    private val maxBytes: Long = HttpFetcherConfig.MAX_AUDIO_BYTES,
) {

    fun rank(candidates: List<AudioCandidate>, query: AudioQuery): RankingResult {
        val rejected = mutableListOf<RejectedCandidate>()
        val accepted = mutableListOf<AudioCandidate>()

        candidates.forEach { candidate ->
            val reason = rejectionReason(candidate, query)
            if (reason != null) rejected += RejectedCandidate(candidate, reason) else accepted += candidate
        }

        val sorted = accepted.sortedWith(
            compareByDescending<AudioCandidate> { it.accentConfidence }
                .thenByDescending { it.readingConfidence }
                .thenByDescending { licenseScore(it) }
                .thenBy { it.bytes ?: Long.MAX_VALUE }
                .thenBy { it.url },
        )
        return RankingResult(ranked = sorted, rejected = rejected)
    }

    /** 返回 null 表示可用。 */
    fun rejectionReason(candidate: AudioCandidate, query: AudioQuery): String? = when {
        candidate.accent != AccentTag.EN_US ->
            "口音不是明确美式（${candidate.accent.code}，${candidate.accentEvidence}），已拒绝使用"
        !candidate.url.startsWith("https://", ignoreCase = true) ->
            "候选 URL 不是 https：${candidate.url}"
        !SpokenFormNormalizer.matches(candidate.spokenForm, query.spokenForm) ->
            "读音不匹配：文件朗读 `$candidate.spokenForm`，目标读音 `${query.spokenForm}`" +
                if (query.readingAmbiguous) "（异音同形词不允许按拼写硬配）" else ""
        candidate.license.isNullOrBlank() && candidate.licenseUrl.isNullOrBlank() ->
            "缺少许可证信息（license 与 licenseUrl 都为空）"
        candidate.bytes != null && candidate.bytes > maxBytes ->
            "文件 ${candidate.bytes} 字节超过上限 $maxBytes"
        else -> null
    }

    private fun licenseScore(candidate: AudioCandidate): Int {
        var score = 0
        if (!candidate.author.isNullOrBlank()) score++
        if (!candidate.license.isNullOrBlank()) score++
        if (!candidate.licenseUrl.isNullOrBlank()) score++
        return score
    }
}
