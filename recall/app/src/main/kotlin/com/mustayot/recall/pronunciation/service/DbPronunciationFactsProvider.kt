package com.mustayot.recall.pronunciation.service

import com.mustayot.recall.core.pronunciation.PronunciationFacts
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.AudioFactsRow
import com.mustayot.recall.data.db.CardAudioFactsRow
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.pronunciation.PronunciationFactsProvider
import com.mustayot.recall.pronunciation.TtsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [PronunciationFactsProvider] 的生产实现（R04 / R1-A）。
 *
 * 三条硬要求，都在这里落地：
 *  1. **批量**：一批卡片永远只跑 3 条 SQL（卡片事实 + 词条 IPA 数 + IPA 共享词条数），
 *     与卡片数量无关，禁止 N+1；文件存在性是 `File.isFile` 实测，不是「库里有记录就算有文件」；
 *  2. **字段来源必须是实测**：`recordingFormatVerified` 读 `media_assets.formatVerified`
 *     （只由真实格式/解码校验写 true），`recordingHumanAudited` 读 `humanAudited`
 *     （只允许人工流程置位，本类永远不会写它），`recordingAccentAmerican` 要求 `accent == "en-US"`；
 *  3. **判定交给 [com.mustayot.recall.core.pronunciation.PronunciationPolicy]**，本类只产出事实。
 *
 * 两个自定义口径（写清楚，免得以后各说各话）：
 *  - `recordingSourceVerified`（来源/授权核验）= `verificationStatus != "unverified"`
 *    **且**（author、license、licenseUrl 至少一项非空）。理由：只有「谁录的 / 什么许可」可追溯，
 *    才谈得上授权明确；自动下载的 Commons 文件会带上这三项，缺了就当未核验（宁可用 TTS）。
 *  - `recordingReadingConfirmed` = `pronunciations.readingConfirmed == true`，**非异音同形词**时
 *    视为已确认（拼写唯一映射读音，不存在「念错读音」的问题）；异音同形词必须由来源证据置位。
 */
class DbPronunciationFactsProvider(
    private val db: RecallDatabase,
    private val mediaStore: MediaStore,
    /** 同步读取「TTS 引擎 + voice 是否已实测校验通过」，来自 [TtsManager.verifiedVoice]。 */
    private val ttsVerifiedVoice: () -> TtsManager.VoiceInfo? = { null },
) : PronunciationFactsProvider {

    override suspend fun factsForCards(cardIds: List<String>): Map<String, PronunciationFacts> =
        withContext(Dispatchers.IO) {
            val ids = cardIds.distinct()
            if (ids.isEmpty()) return@withContext emptyMap()
            val dao = db.audioDao()
            val rows = dao.cardAudioFactsRows(ids)
            // 一张卡片可能有多条默认关联（历史数据），优先取真正带媒体的那条。
            val byCard = rows.groupBy { it.cardId }
                .mapValues { (_, group) -> group.firstOrNull { it.mediaId != null } ?: group.first() }

            val lexemeIds = byCard.values.mapNotNull { it.lexemeId }.distinct()
            val ipas = byCard.values.mapNotNull { it.ipaUs }.distinct()
            val ipaCounts = if (lexemeIds.isEmpty()) {
                emptyMap()
            } else {
                dao.ipaCountsForLexemes(lexemeIds).associate { it.lexemeId to it.ipaCount }
            }
            val ipaLexemeCounts = if (ipas.isEmpty()) {
                emptyMap()
            } else {
                dao.lexemeCountsForIpa(ipas).associate { it.ipaUs to it.lexemeCount }
            }

            val voice = runCatching { ttsVerifiedVoice() }.getOrNull()
            byCard.mapNotNull { (cardId, row) ->
                val facts = buildFacts(
                    pronunciationId = row.pronunciationId,
                    lexemeId = row.lexemeId,
                    ipaUs = row.ipaUs,
                    verificationStatus = row.mediaVerificationStatus ?: row.verificationStatus,
                    readingConfirmed = row.readingConfirmed,
                    relativePath = row.relativePath,
                    accent = row.accent,
                    formatVerified = row.formatVerified,
                    humanAudited = row.humanAudited,
                    author = row.author,
                    license = row.license,
                    licenseUrl = row.licenseUrl,
                    ipaCount = row.lexemeId?.let { ipaCounts[it] } ?: 0,
                    ipaLexemeCount = row.ipaUs?.let { ipaLexemeCounts[it] } ?: 0,
                    voice = voice,
                )
                if (facts == null) null else cardId to facts
            }.toMap()
        }

    override suspend fun factsForPronunciation(pronunciationId: String): PronunciationFacts? =
        withContext(Dispatchers.IO) {
            val dao = db.audioDao()
            val row: AudioFactsRow = dao.audioFactsRow(pronunciationId) ?: return@withContext null
            val lexemeId = db.pronunciationDao().byId(pronunciationId)?.lexemeId
            val ipaCount = lexemeId
                ?.let { dao.ipaCountsForLexemes(listOf(it)).firstOrNull { count -> count.lexemeId == it }?.ipaCount }
                ?: 0
            val ipaLexemeCount = dao.lexemeCountsForIpa(listOf(row.ipaUs))
                .firstOrNull { it.ipaUs == row.ipaUs }?.lexemeCount ?: 0
            buildFacts(
                pronunciationId = row.pronunciationId,
                lexemeId = lexemeId,
                ipaUs = row.ipaUs,
                verificationStatus = row.mediaVerificationStatus ?: row.verificationStatus,
                readingConfirmed = row.readingConfirmed,
                relativePath = row.relativePath,
                accent = row.accent,
                formatVerified = row.formatVerified,
                humanAudited = row.humanAudited,
                author = row.author,
                license = row.license,
                licenseUrl = null,
                ipaCount = ipaCount,
                ipaLexemeCount = ipaLexemeCount,
                voice = runCatching { ttsVerifiedVoice() }.getOrNull(),
            )
        }

    private fun buildFacts(
        pronunciationId: String?,
        lexemeId: String?,
        ipaUs: String?,
        verificationStatus: String?,
        readingConfirmed: Boolean?,
        relativePath: String?,
        accent: String?,
        formatVerified: Boolean?,
        humanAudited: Boolean?,
        author: String?,
        license: String?,
        licenseUrl: String?,
        ipaCount: Int,
        ipaLexemeCount: Int,
        voice: TtsManager.VoiceInfo?,
    ): PronunciationFacts? {
        // 没有读音的卡片无法判定发音，按「找不到」处理，调用方必须自己当不可用。
        if (pronunciationId == null) return null
        val present = !relativePath.isNullOrBlank() && mediaStore.exists(relativePath)
        val ambiguous = ipaCount > 1
        return PronunciationFacts(
            isAmbiguousReading = ambiguous,
            recordingPresent = present,
            recordingFormatVerified = formatVerified == true,
            recordingSourceVerified = sourceVerified(verificationStatus, author, license, licenseUrl),
            recordingHumanAudited = humanAudited == true,
            recordingAccentAmerican = accent.equals("en-US", ignoreCase = true),
            recordingReadingConfirmed = readingConfirmed == true || !ambiguous,
            ttsEngineVerified = voice != null,
            ttsVoiceName = voice?.name,
            homophoneGrouped = ipaLexemeCount > 1,
        )
    }

    private fun sourceVerified(
        verificationStatus: String?,
        author: String?,
        license: String?,
        licenseUrl: String?,
    ): Boolean {
        val statusOk = !verificationStatus.isNullOrBlank() &&
            !verificationStatus.equals("unverified", ignoreCase = true)
        val attributionOk = !author.isNullOrBlank() || !license.isNullOrBlank() || !licenseUrl.isNullOrBlank()
        return statusOk && attributionOk
    }

    /** 仅供测试/证据查看：一次批量查询实际抓到的原始行。 */
    suspend fun rawRowsForCards(cardIds: List<String>): List<CardAudioFactsRow> =
        withContext(Dispatchers.IO) { db.audioDao().cardAudioFactsRows(cardIds.distinct()) }
}
