package com.mustayot.recall.data

import android.content.Context
import androidx.room3.withWriteTransaction
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.text.TextNormalization
import com.mustayot.recall.data.db.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

/** The revision travels with the database (including backups), never with device preferences. */
internal class BuiltinCatalog(
    private val context: Context,
    private val db: RecallDatabase,
    private val updates: (String) -> String = { name ->
        context.assets.open("cet/$name.updates.json").bufferedReader().use { it.readText() }
    },
) {
    private val batches get() = db.importBatchDao()

    suspend fun prepare() = withContext(Dispatchers.IO) {
        db.withWriteTransaction {
            val fresh = db.backupDao().countDecks() == 0 && db.lexemeDao().countAll() == 0 &&
                batches.count() == 0 && db.settingsDao().current() == null
            for ((name, fingerprint) in legacy) {
                val installed = batches.byFingerprint(marker(name))
                if (installed != null) {
                    installed.deckId?.let { db.deckDao().byId(it) }
                        ?.takeIf { it.deletedAtUtcMillis == null }?.let { upgrade(it.id, name) }
                    continue
                }
                val existing = batches.byFingerprint(fingerprint)?.deckId?.let { db.deckDao().byId(it) }
                when {
                    existing != null && existing.deletedAtUtcMillis == null -> {
                        revise(existing.id, name)
                        mark(existing.id, name, 0)
                        upgrade(existing.id, name)
                    }
                    fresh -> install(name)
                }
            }
        }
    }

    suspend fun installed(): Map<String, String> = legacy.mapNotNull { (name, fingerprint) ->
        val batch = batches.byFingerprint(marker(name)) ?: batches.byFingerprint(fingerprint)
        batch?.deckId?.let { it to name }
    }.toMap()

    suspend fun enable(name: String) = withContext(Dispatchers.IO) {
        require(name in legacy)
        db.withWriteTransaction {
            if (name !in installed().values) install(name)
        }
    }

    private suspend fun mark(deck: String, name: String, created: Int, version: Int = 1) {
        batches.insert(ImportBatchEntity(id(), marker(name, version), System.currentTimeMillis(), deck,
            name, created, created, 0, 0, "{}"))
    }

    private suspend fun install(name: String) {
        val now = System.currentTimeMillis()
        val deck = id()
        val taken = db.deckDao().active().map { it.name }.toSet()
        val label = if (name !in taken) name else generateSequence(1) { it + 1 }
            .map { if (it == 1) "$name（内置）" else "$name（内置 $it）" }.first { it !in taken }
        db.deckDao().insert(DeckEntity(deck, label, now, now))
        val count = context.assets.open("cet/$name.jsonl").bufferedReader().use { reader ->
            append(deck, reader.lineSequence().map { Json.decodeFromString<Entry>(it) })
        }
        check(count == if (name == "CET-4") 5053 else 2104)
        mark(deck, name, count)
        upgrade(deck, name)
    }

    private suspend fun append(deck: String, rows: Sequence<Entry>): Int {
        val now = System.currentTimeMillis()
        val dao = db.backupDao()
        val words = db.lexemeDao().allActiveList().associateBy { it.normalizedKey to it.kind }.toMutableMap()
        var count = 0
        for (chunk in rows.chunked(250)) {
            val lexemes = mutableListOf<LexemeEntity>()
            val senses = mutableListOf<SenseEntity>()
            val readings = mutableListOf<PronunciationEntity>()
            val links = mutableListOf<SensePronunciationEntity>()
            val cards = mutableListOf<CardEntity>()
            for (row in chunk) {
                val key = TextNormalization.normalizedKey(row.word)
                val kind = if (' ' in row.word) "phrase" else "word"
                val word = words.getOrPut(key to kind) {
                    LexemeEntity(id(), row.word, key, kind, now, now).also { lexemes.add(it) }
                }
                val sense = id()
                val reading = id()
                senses += SenseEntity(sense, word.id, row.pos, row.meaningZh,
                    definitionEn = row.definitionEn, exampleEn = row.exampleEn, exampleZh = row.exampleZh,
                    collocationsJson = row.collocationsJson, synonymNotesJson = row.synonymNotesJson,
                    antonymsJson = row.antonymsJson, commonErrorsJson = row.commonErrorsJson,
                    register = row.register, promptEnToZh = row.promptEnToZh, promptZhToEn = row.promptZhToEn,
                    createdAtUtcMillis = now, updatedAtUtcMillis = now)
                readings += PronunciationEntity(reading, word.id, row.ipaUs)
                links += SensePronunciationEntity(sense, reading, true)
                for (direction in CardDirection.entries) {
                    val audio = reading.takeIf { direction == CardDirection.AUDIO_TO_MEANING }
                    cards += CardEntity(id(), sense, direction.code, audio, audio.orEmpty(), now)
                }
            }
            // These batches contain only new IDs. Existing rows must never be replaced.
            dao.insertLexemes(lexemes)
            dao.insertSenses(senses)
            dao.insertPronunciations(readings)
            dao.insertSensePronunciations(links)
            dao.insertDeckMemberships(senses.map { DeckMembershipEntity(deck, it.id, now) })
            dao.insertCards(cards)
            count += senses.size
        }
        return count
    }

    private suspend fun revise(deck: String, name: String) {
        val dao = db.importDao()
        context.assets.open("cet/$name.jsonl").bufferedReader().use { reader ->
            for (line in reader.lineSequence()) {
                val row = Json.decodeFromString<Entry>(line)
                val old = row.previous
                if (old.isEmpty()) continue
                val sense = dao.originalSense(deck, row.word, row.pos, row.promptEnToZh)
                    .singleOrNull() ?: continue
                val meaning = if (sense.meaningZh == old["meaningZh"]) row.meaningZh else sense.meaningZh
                val prompt = if ("promptZhToEn" in old && sense.promptZhToEn == old["promptZhToEn"] &&
                    meaning == row.meaningZh) row.promptZhToEn else sense.promptZhToEn
                if (meaning != sense.meaningZh || prompt != sense.promptZhToEn) {
                    db.senseDao().update(sense.copy(meaningZh = meaning, promptZhToEn = prompt))
                }
                old["ipaUs"]?.let { ipa -> dao.reviseDefaultReading(sense.id, ipa, row.ipaUs) }
            }
        }
    }

    // Versions are append-only. Never infer additions from missing rows: the user may have
    // removed a membership, trashed a sense, or permanently deleted it.
    private suspend fun upgrade(deck: String, name: String) {
        val revisions = Json.decodeFromString<List<Revision>>(updates(name))
        revisions.forEachIndexed { index, revision ->
            require(revision.version == index + 2)
            if (batches.byFingerprint(marker(name, revision.version)) != null) return@forEachIndexed
            for (change in revision.corrections) correct(deck, change)
            val additions = revision.additions.filter { row ->
                val words = db.lexemeDao().byNormalizedKey(TextNormalization.normalizedKey(row.word))
                words.none { word ->
                    db.senseDao().allForLexeme(word.id).any {
                        it.pos == row.pos && (it.meaningZh == row.meaningZh || it.promptEnToZh == row.promptEnToZh)
                    }
                }
            }
            val count = if (additions.isEmpty()) 0 else append(deck, additions.asSequence())
            mark(deck, name, count, revision.version)
        }
    }

    private suspend fun correct(deck: String, change: Correction) {
        val dao = db.importDao()
        val saved = dao.originalSense(deck, change.word, change.pos, change.promptEnToZh)
            .singleOrNull() ?: return
        val old = change.before
        val new = change.after
        require(old.keys == new.keys && old.keys.all { it in editableFields })
        fun field(key: String, current: String?): String? =
            if (key in old && old[key] == current) new[key] else current

        // An example and its translation belong together. Never pair a personal sentence
        // with the catalog's translation (or vice versa).
        val exampleMatches = saved.exampleEn == old["exampleEn"] && saved.exampleZh == old["exampleZh"]
        val meaning = requireNotNull(field("meaningZh", saved.meaningZh))
        val updated = saved.copy(
            meaningZh = meaning,
            definitionEn = field("definitionEn", saved.definitionEn),
            exampleEn = if (exampleMatches) field("exampleEn", saved.exampleEn) else saved.exampleEn,
            exampleZh = if (exampleMatches) field("exampleZh", saved.exampleZh) else saved.exampleZh,
            promptEnToZh = field("promptEnToZh", saved.promptEnToZh),
            promptZhToEn = if ("meaningZh" !in new || meaning == new["meaningZh"])
                field("promptZhToEn", saved.promptZhToEn) else saved.promptZhToEn,
            collocationsJson = requireNotNull(field("collocationsJson", saved.collocationsJson)),
            synonymNotesJson = requireNotNull(field("synonymNotesJson", saved.synonymNotesJson)),
            antonymsJson = requireNotNull(field("antonymsJson", saved.antonymsJson)),
            commonErrorsJson = requireNotNull(field("commonErrorsJson", saved.commonErrorsJson)),
            register = field("register", saved.register),
        )
        if (updated != saved) db.senseDao().update(updated)
        old["ipaUs"]?.let { dao.reviseDefaultReading(saved.id, it, requireNotNull(new["ipaUs"])) }
    }

    @Serializable
    private data class Revision(
        val version: Int,
        val additions: List<Entry> = emptyList(),
        val corrections: List<Correction> = emptyList(),
    )

    @Serializable
    private data class Correction(
        val word: String, val pos: String, val promptEnToZh: String,
        val before: Map<String, String?>, val after: Map<String, String?>,
    )

    @Serializable
    private data class Entry(
        val word: String, val pos: String, val ipaUs: String, val meaningZh: String,
        val promptEnToZh: String, val promptZhToEn: String, val collocationsJson: String,
        val synonymNotesJson: String = "[]", val antonymsJson: String = "[]",
        val commonErrorsJson: String = "[]", val register: String? = null,
        val definitionEn: String? = null, val exampleEn: String? = null, val exampleZh: String? = null,
        val previous: Map<String, String> = emptyMap(),
    )

    companion object {
        val legacy = mapOf(
            "CET-4" to "174101a9e4c709196001f28f8038e55fdf97aaa0b25a32bfd7c5724f1097b314",
            "CET-6" to "ec25dc3ccb79c772a90236447b1c979d4e32b0dc823da6ef32667b6a6c7a0865",
        )
        private val editableFields = setOf("meaningZh", "definitionEn", "exampleEn", "exampleZh",
            "promptEnToZh", "promptZhToEn", "collocationsJson", "synonymNotesJson", "antonymsJson",
            "commonErrorsJson", "register", "ipaUs")
        private fun marker(name: String, version: Int = 1) = "recall.builtin.$name.v$version"
        private fun id() = UUID.randomUUID().toString()
    }
}
