package com.mustayot.recall.data

import com.mustayot.recall.core.domain.SourceRef
import com.mustayot.recall.core.domain.SynonymNote
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** JSON codec for the structured list columns. Unknown shapes degrade to an empty list, never crash. */
object JsonCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = false
        encodeDefaults = true
    }

    private val stringList = ListSerializer(String.serializer())

    @Serializable
    private data class SynonymNoteDto(val term: String, val distinction: String)

    @Serializable
    private data class SourceRefDto(val type: String, val url: String? = null, val note: String? = null)

    private val synonymList = ListSerializer(SynonymNoteDto.serializer())
    private val sourceList = ListSerializer(SourceRefDto.serializer())

    fun encodeStrings(values: List<String>): String = json.encodeToString(stringList, values)

    fun decodeStrings(raw: String?): List<String> {
        if (raw.isNullOrBlank() || raw == "[]") return emptyList()
        return runCatching { json.decodeFromString(stringList, raw) }.getOrDefault(emptyList())
    }

    fun encodeSynonymNotes(values: List<SynonymNote>): String =
        json.encodeToString(synonymList, values.map { SynonymNoteDto(it.term, it.distinction) })

    fun decodeSynonymNotes(raw: String?): List<SynonymNote> {
        if (raw.isNullOrBlank() || raw == "[]") return emptyList()
        return runCatching {
            json.decodeFromString(synonymList, raw).map { SynonymNote(it.term, it.distinction) }
        }.getOrDefault(emptyList())
    }

    fun encodeSources(values: List<SourceRef>): String =
        json.encodeToString(sourceList, values.map { SourceRefDto(it.type, it.url, it.note) })

    fun decodeSources(raw: String?): List<SourceRef> {
        if (raw.isNullOrBlank() || raw == "[]") return emptyList()
        return runCatching {
            json.decodeFromString(sourceList, raw).map { SourceRef(it.type, it.url, it.note) }
        }.getOrDefault(emptyList())
    }
}
