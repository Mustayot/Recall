package com.mustayot.recall.core.domain

/** Card test direction. Three independent memory states per sense. */
enum class CardDirection(val code: String) {
    EN_TO_ZH("en_to_zh"),
    ZH_TO_EN("zh_to_en"),
    AUDIO_TO_MEANING("audio_to_meaning"),
    ;

    companion object {
        fun fromCode(code: String): CardDirection = entries.firstOrNull { it.code == code }
            ?: throw IllegalArgumentException("unknown direction: $code")
    }
}

enum class LexemeKind(val code: String) {
    WORD("word"),
    PHRASE("phrase"),
    COLLOCATION("collocation"),
    ;

    companion object {
        fun fromCode(code: String): LexemeKind = entries.firstOrNull { it.code == code }
            ?: throw IllegalArgumentException("unknown lexeme kind: $code")
    }
}

/** Readable canonical part-of-speech enum shared with the import protocol. */
enum class PartOfSpeech(val code: String) {
    NOUN("noun"),
    VERB("verb"),
    ADJECTIVE("adjective"),
    ADVERB("adverb"),
    PRONOUN("pronoun"),
    PREPOSITION("preposition"),
    CONJUNCTION("conjunction"),
    DETERMINER("determiner"),
    INTERJECTION("interjection"),
    NUMERAL("numeral"),
    PHRASE("phrase"),
    OTHER("other"),
    ;

    companion object {
        fun fromCode(code: String): PartOfSpeech = entries.firstOrNull { it.code == code }
            ?: throw IllegalArgumentException("unknown part of speech: $code")
    }
}

/** Pronunciation / media verification ladder. Nothing may jump straight to AUDIO_AUDITED. */
enum class VerificationStatus(val code: String) {
    UNVERIFIED("unverified"),
    SOURCE_CHECKED("source_checked"),
    AUDIO_AUDITED("audio_audited"),
    ;

    companion object {
        fun fromCode(code: String): VerificationStatus = entries.firstOrNull { it.code == code }
            ?: throw IllegalArgumentException("unknown verification status: $code")
    }
}

data class Lexeme(
    val id: String,
    val displayText: String,
    val normalizedKey: String,
    val kind: LexemeKind,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long,
    val deletedAtUtcMillis: Long? = null,
)

/** Structured synonym/antonym style note: a term plus the distinction explanation. */
data class SynonymNote(
    val term: String,
    val distinction: String,
)

/** Provenance of an IPA or media item. */
data class SourceRef(
    val type: String,
    val url: String? = null,
    val note: String? = null,
)

data class Sense(
    val id: String,
    val lexemeId: String,
    val pos: PartOfSpeech,
    val meaningZh: String,
    val definitionEn: String? = null,
    val exampleEn: String? = null,
    val exampleZh: String? = null,
    val collocations: List<String> = emptyList(),
    val synonymNotes: List<SynonymNote> = emptyList(),
    val antonyms: List<String> = emptyList(),
    val commonErrors: List<String> = emptyList(),
    val register: String? = null,
    val sources: List<SourceRef> = emptyList(),
    val promptEnToZh: String? = null,
    val promptZhToEn: String? = null,
    val createdAtUtcMillis: Long = 0L,
    val updatedAtUtcMillis: Long = 0L,
    val deletedAtUtcMillis: Long? = null,
)

data class Pronunciation(
    val id: String,
    val lexemeId: String,
    val ipaUs: String,
    val dialect: String = "en-US",
    val spokenForm: String? = null,
    val sourceRefs: List<SourceRef> = emptyList(),
    val verificationStatus: VerificationStatus = VerificationStatus.UNVERIFIED,
    /** R1/R05：异音同形词的具体读音是否已被来源确认（靠拼写猜不算）。 */
    val readingConfirmed: Boolean = false,
    val readingSource: String? = null,
)

data class MediaAsset(
    val id: String,
    val sha256: String,
    val relativePath: String,
    val mime: String,
    val bytes: Long,
    val sourcePage: String? = null,
    val author: String? = null,
    val license: String? = null,
    val licenseUrl: String? = null,
    val modifications: String? = null,
    val provenance: String? = null,
    val verificationStatus: VerificationStatus = VerificationStatus.UNVERIFIED,
)

data class Deck(
    val id: String,
    val name: String,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long,
    val deletedAtUtcMillis: Long? = null,
)

/** A card is unique per (senseId, direction, optional pronunciation variant). */
data class Card(
    val id: String,
    val senseId: String,
    val direction: CardDirection,
    val pronunciationId: String? = null,
    val createdAtUtcMillis: Long = 0L,
    val pausedAtUtcMillis: Long? = null,
)
