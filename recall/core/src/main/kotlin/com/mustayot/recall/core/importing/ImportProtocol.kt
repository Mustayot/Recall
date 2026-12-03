package com.mustayot.recall.core.importing

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Recall import protocol v1 (`recall.deck`). Field names, limits and the "nothing here may modify
 * formal learning state" rule are frozen by the contract (§5). The JSON Schema that matches these
 * classes lives in `docs/import_v1.schema.json`; the validator in
 * [com.mustayot.recall.core.importing.ImportValidator] is the executable version of the same rules.
 */
object ImportProtocol {
    const val FORMAT: String = "recall.deck"
    const val SCHEMA_VERSION: Int = 1

    /**
     * Hard input limits. They are rejected, never silently truncated.
     *
     * R03：数值本身集中在 [ImportLimits]（单文件、带取值理由），这里只做协议层别名，
     * 避免「协议里一套、闪卡包里一套」漂移成两套阈值。
     */
    const val MAX_JSON_BYTES: Long = ImportLimits.MAX_DOCUMENT_BYTES
    const val MAX_SENSES_PER_IMPORT: Int = ImportLimits.MAX_SENSES
    const val MAX_TEXT_BYTES: Int = ImportLimits.MAX_TEXT_BYTES
    const val MAX_PRONUNCIATIONS_PER_ENTRY: Int = ImportLimits.MAX_PRONUNCIATIONS_PER_ENTRY
    const val MAX_LIST_ITEMS: Int = ImportLimits.MAX_LIST_ITEMS
    const val MAX_DECK_NAME_BYTES: Int = ImportLimits.MAX_DECK_NAME_BYTES

    val json: Json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        allowStructuredMapKeys = false
        explicitNulls = true
        allowSpecialFloatingPointValues = false
        prettyPrint = false
    }

    val prettyJson: Json = Json(from = json) { prettyPrint = true }
}

@Serializable
data class ImportDocument(
    val format: String,
    val schemaVersion: Int,
    val deck: ImportDeck,
    val entries: List<ImportEntry>,
)

@Serializable
data class ImportDeck(
    val id: String? = null,
    val name: String,
)

@Serializable
data class ImportEntry(
    val senseId: String? = null,
    val word: String,
    val kind: String,
    val pos: String,
    val meaningZh: String,
    val pronunciations: List<ImportPronunciation>,
    val definitionEn: String? = null,
    val exampleEn: String? = null,
    val exampleZh: String? = null,
    val collocations: List<String> = emptyList(),
    val synonymNotes: List<ImportSynonymNote> = emptyList(),
    val antonyms: List<String> = emptyList(),
    val commonErrors: List<String> = emptyList(),
    val register: String? = null,
    val promptEnToZh: String? = null,
    val promptZhToEn: String? = null,
    val sources: List<ImportSourceRef> = emptyList(),
    val tags: List<String> = emptyList(),
)

@Serializable
data class ImportPronunciation(
    val ipaUs: String,
    val dialect: String = "en-US",
    @SerialName("spokenForm") val spokenForm: String? = null,
    val sources: List<ImportSourceRef> = emptyList(),
)

/** Structured synonym note: a lexical item plus the distinction explanation. */
@Serializable
data class ImportSynonymNote(
    val term: String,
    val distinction: String,
)

@Serializable
data class ImportSourceRef(
    val type: String,
    val url: String? = null,
    val note: String? = null,
)
