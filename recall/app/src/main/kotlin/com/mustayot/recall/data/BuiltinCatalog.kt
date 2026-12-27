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
internal class BuiltinCatalog(private val context: Context, private val db: RecallDatabase) {
    private val batches get() = db.importBatchDao()

    suspend fun prepare() = withContext(Dispatchers.IO) {
        db.withWriteTransaction {
            val fresh = db.backupDao().countDecks() == 0 && db.lexemeDao().countAll() == 0 &&
                batches.count() == 0 && db.settingsDao().current() == null
            for ((name, fingerprint) in legacy) {
                if (batches.byFingerprint(marker(name)) != null) continue
                val existing = batches.byFingerprint(fingerprint)?.deckId?.let { db.deckDao().byId(it) }
                when {
                    existing != null && existing.deletedAtUtcMillis == null -> {
                        revise(existing.id, name)
                        mark(existing.id, name, 0)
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

    private suspend fun mark(deck: String, name: String, created: Int) {
        batches.insert(ImportBatchEntity(id(), marker(name), System.currentTimeMillis(), deck,
            name, created, created, 0, 0, "{}"))
    }

    private suspend fun install(name: String) {
        val now = System.currentTimeMillis()
        val deck = id()
        val taken = db.deckDao().active().map { it.name }.toSet()
        val label = if (name !in taken) name else generateSequence(1) { it + 1 }
            .map { if (it == 1) "$name（内置）" else "$name（内置 $it）" }.first { it !in taken }
        db.deckDao().insert(DeckEntity(deck, label, now, now))
        val dao = db.backupDao()
        val words = db.lexemeDao().allActiveList().associateBy { it.normalizedKey to it.kind }.toMutableMap()
        var count = 0
        context.assets.open("cet/$name.jsonl").bufferedReader().use { reader ->
            for (lines in reader.lineSequence().chunked(250)) {
                val lexemes = mutableListOf<LexemeEntity>()
                val senses = mutableListOf<SenseEntity>()
                val readings = mutableListOf<PronunciationEntity>()
                val links = mutableListOf<SensePronunciationEntity>()
                val cards = mutableListOf<CardEntity>()
                for (line in lines) {
                    val row = Json.decodeFromString<Entry>(line)
                    val key = TextNormalization.normalizedKey(row.word)
                    val kind = if (' ' in row.word) "phrase" else "word"
                    val word = words.getOrPut(key to kind) {
                        LexemeEntity(id(), row.word, key, kind, now, now).also { lexemes.add(it) }
                    }
                    val sense = id()
                    val reading = id()
                    senses += SenseEntity(sense, word.id, row.pos, row.meaningZh,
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
        }
        check(count == if (name == "CET-4") 5053 else 2104)
        mark(deck, name, count)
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

    @Serializable
    private data class Entry(
        val word: String, val pos: String, val ipaUs: String, val meaningZh: String,
        val promptEnToZh: String, val promptZhToEn: String, val collocationsJson: String,
        val synonymNotesJson: String = "[]", val antonymsJson: String = "[]",
        val commonErrorsJson: String = "[]", val register: String? = null,
        val previous: Map<String, String> = emptyMap(),
    )

    companion object {
        val legacy = mapOf(
            "CET-4" to "174101a9e4c709196001f28f8038e55fdf97aaa0b25a32bfd7c5724f1097b314",
            "CET-6" to "ec25dc3ccb79c772a90236447b1c979d4e32b0dc823da6ef32667b6a6c7a0865",
        )
        private fun marker(name: String) = "recall.builtin.$name.v1"
        private fun id() = UUID.randomUUID().toString()
    }
}
