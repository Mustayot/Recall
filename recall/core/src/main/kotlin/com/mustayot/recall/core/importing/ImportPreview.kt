package com.mustayot.recall.core.importing

import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.text.TextNormalization

/** A sense that already exists in the library, reduced to what conflict detection needs. */
data class ExistingSense(
    val senseId: String,
    val lexemeId: String,
    val normalizedWord: String,
    val pos: PartOfSpeech,
    val normalizedMeaningZh: String,
    val contentFingerprint: String,
)

/** What the importer intends to do with one entry. */
sealed interface PreviewDecision {
    /** Brand new sense, will be created with a fresh UUID (or the supplied stable one). */
    data class CreateNew(val senseId: String?, val word: String) : PreviewDecision

    /** Exactly the same sense already exists; nothing is written, the deck link is reused. */
    data class ExactDuplicate(val existingSenseId: String, val reason: String) : PreviewDecision

    /** Same stable ID exists but the content changed: a human must choose correction or new sense. */
    data class IdConflict(
        val existingSenseId: String,
        val changedFields: List<String>,
    ) : PreviewDecision

    /** Same word + POS but a different meaning: never merged automatically. */
    data class SuspectDuplicate(
        val existingSenseId: String,
        val reason: String,
    ) : PreviewDecision
}

data class PreviewEntry(
    val index: Int,
    val word: String,
    val meaningZh: String,
    val decision: PreviewDecision,
)

data class ImportPreview(
    val deckName: String,
    val entries: List<PreviewEntry>,
    val newSenseCount: Int,
    val exactDuplicateCount: Int,
    val idConflictCount: Int,
    val suspectCount: Int,
) {
    val needsHumanReview: Boolean get() = idConflictCount > 0 || suspectCount > 0
}

/** Human decision for a conflict, applied at commit time. */
enum class ConflictResolution {
    /** Keep existing content, only add the deck membership. */
    LINK_EXISTING,

    /** Create an additional sense (different meaning, same surface form). */
    CREATE_NEW_SENSE,

    /** Treat the imported content as a correction of the existing sense (progress kept only when the
     *  test target is unchanged; callers must re-check that). */
    APPLY_CORRECTION,
}

object ImportPreviewBuilder {

    fun build(document: ImportDocument, existing: List<ExistingSense>): ImportPreview {
        val byId = existing.associateBy { it.senseId.lowercase() }
        val byWordPos = existing.groupBy { it.normalizedWord to it.pos }

        val previews = document.entries.mapIndexed { index, entry ->
            val pos = PartOfSpeech.fromCode(entry.pos)
            val normalizedWord = TextNormalization.normalizedKey(entry.word)
            val normalizedMeaning = TextNormalization.normalizedKey(entry.meaningZh)
            val decision: PreviewDecision = when {
                entry.senseId != null && byId.containsKey(entry.senseId.lowercase()) -> {
                    val match = byId.getValue(entry.senseId.lowercase())
                    if (match.contentFingerprint == fingerprint(entry)) {
                        PreviewDecision.ExactDuplicate(match.senseId, "稳定 ID 与内容完全一致")
                    } else {
                        PreviewDecision.IdConflict(
                            existingSenseId = match.senseId,
                            changedFields = changedFields(match, normalizedWord, pos, normalizedMeaning),
                        )
                    }
                }

                else -> {
                    val candidates = byWordPos[normalizedWord to pos].orEmpty()
                    val exact = candidates.firstOrNull { it.normalizedMeaningZh == normalizedMeaning }
                    when {
                        exact != null -> PreviewDecision.ExactDuplicate(
                            exact.senseId,
                            "原始词形、词性与释义规范化后完全一致",
                        )

                        candidates.isNotEmpty() -> PreviewDecision.SuspectDuplicate(
                            candidates.first().senseId,
                            "同一词形与词性已存在不同释义，需人工确认是新增词义还是修正",
                        )

                        else -> PreviewDecision.CreateNew(entry.senseId, entry.word)
                    }
                }
            }

            PreviewEntry(index = index, word = entry.word, meaningZh = entry.meaningZh, decision = decision)
        }

        return ImportPreview(
            deckName = document.deck.name,
            entries = previews,
            newSenseCount = previews.count { it.decision is PreviewDecision.CreateNew },
            exactDuplicateCount = previews.count { it.decision is PreviewDecision.ExactDuplicate },
            idConflictCount = previews.count { it.decision is PreviewDecision.IdConflict },
            suspectCount = previews.count { it.decision is PreviewDecision.SuspectDuplicate },
        )
    }

    /** Content fingerprint used to decide "same sense" versus "changed sense". */
    fun fingerprint(entry: ImportEntry): String = fingerprint(
        TextNormalization.normalizedKey(entry.word),
        entry.pos,
        TextNormalization.normalizedKey(entry.meaningZh),
        entry.definitionEn,
        entry.pronunciations.joinToString("|") { "${it.ipaUs}@${it.dialect}" },
    )

    fun fingerprint(
        normalizedWord: String,
        pos: String,
        normalizedMeaning: String,
        definitionEn: String?,
        readings: String,
    ): String = listOf(
        normalizedWord, pos, normalizedMeaning, definitionEn?.let(TextNormalization::normalizedKey).orEmpty(), readings,
    ).joinToString("\\u0001")

    private fun changedFields(
        existing: ExistingSense,
        normalizedWord: String,
        pos: PartOfSpeech,
        normalizedMeaning: String,
    ): List<String> {
        val changes = mutableListOf<String>()
        if (existing.normalizedWord != normalizedWord) changes += "word"
        if (existing.pos != pos) changes += "pos"
        if (existing.normalizedMeaningZh != normalizedMeaning) changes += "meaningZh"
        if (changes.isEmpty()) changes += "examplesOrPronunciation"
        return changes
    }
}
