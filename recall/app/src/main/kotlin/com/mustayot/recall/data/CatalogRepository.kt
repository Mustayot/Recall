package com.mustayot.recall.data

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.Deck
import com.mustayot.recall.core.domain.LexemeKind
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.Sense
import com.mustayot.recall.core.domain.SourceRef
import com.mustayot.recall.core.domain.SynonymNote
import com.mustayot.recall.core.domain.VerificationStatus
import com.mustayot.recall.core.text.TextNormalization
import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.db.CardEntity
import com.mustayot.recall.data.db.DeckEntity
import com.mustayot.recall.data.db.DeckMembershipEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SenseEntity
import com.mustayot.recall.data.db.SensePronunciationEntity
import java.util.UUID

/** A lexeme with its senses, as the library screen needs it. */
data class LexemeWithSenses(
    val lexeme: com.mustayot.recall.core.domain.Lexeme,
    val senses: List<SenseView>,
)

data class SenseView(
    val sense: Sense,
    val deckIds: List<String>,
    val pronunciations: List<com.mustayot.recall.core.domain.Pronunciation>,
    val cardIds: List<String>,
    val hasAudio: Boolean,
)

/** Draft used by the "new sense" / "edit sense" form. */
data class SenseDraft(
    val word: String,
    val kind: LexemeKind = LexemeKind.WORD,
    val pos: PartOfSpeech = PartOfSpeech.NOUN,
    val meaningZh: String = "",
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
    val ipaUs: String = "",
    val ipaVerification: VerificationStatus = VerificationStatus.UNVERIFIED,
)

/** What an edit means for the stored identity (contract §4). */
enum class EditIntent {
    /** Correcting a typo/example without changing the tested target: progress is kept. */
    CORRECTION,

    /** Substantive change of meaning or tested target: a new sense, no inherited progress. */
    NEW_SENSE,
}

class CatalogRepository(
    private val db: RecallDatabase,
    private val timeProvider: TimeProvider,
    private val idFactory: () -> String = { UUID.randomUUID().toString() },
) {
    // ------------------------------------------------------------------ decks

    suspend fun decks(): List<Deck> = db.deckDao().active().map { it.toDomain() }

    suspend fun deckBreakdown(): List<Pair<Deck, Int>> =
        db.deckDao().activeMembershipCounts().map { it.deck.toDomain() to it.membershipTotal }

    suspend fun createDeck(name: String): Deck {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "词库名称不能为空" }
        require(TextNormalization.utf8ByteLength(trimmed) <= 256) { "词库名称过长" }
        val now = timeProvider.nowUtcMillis()
        val deck = DeckEntity(
            id = idFactory(),
            name = trimmed,
            createdAtUtcMillis = now,
            updatedAtUtcMillis = now,
        )
        db.deckDao().insert(deck)
        return deck.toDomain()
    }

    suspend fun renameDeck(deckId: String, name: String) {
        db.deckDao().rename(deckId, name.trim(), timeProvider.nowUtcMillis())
    }

    /** Deleting a deck only removes the membership; senses stay in the library (contract §1). */
    suspend fun deleteDeck(deckId: String) {
        db.deckDao().softDelete(deckId, timeProvider.nowUtcMillis())
    }

    suspend fun addSenseToDeck(deckId: String, senseId: String) {
        db.deckDao().addMembership(
            DeckMembershipEntity(deckId = deckId, senseId = senseId, addedAtUtcMillis = timeProvider.nowUtcMillis()),
        )
    }

    suspend fun removeSenseFromDeck(deckId: String, senseId: String) = db.deckDao().removeMembership(deckId, senseId)

    suspend fun decksForSense(senseId: String): List<String> = db.deckDao().activeDeckIdsForSense(senseId)

    // ------------------------------------------------------------------ library browsing

    suspend fun lexemes(query: String = "", limit: Int = 200): List<LexemeWithSenses> = db.withReadTransaction {
        require(limit >= 0)
        val lexemes = if (query.isBlank()) {
            db.lexemeDao().allActiveList(limit)
        } else {
            db.lexemeDao().search("%${query.trim()}%", limit)
        }
        lexemes.chunked(BROWSE_BATCH).flatMap { page ->
            val senses = db.senseDao().activeForLexemes(page.map { it.id })
            val views = senseViews(senses).groupBy { it.sense.lexemeId }
            page.map { LexemeWithSenses(it.toDomain(), views[it.id].orEmpty()) }
        }
    }

    suspend fun sensesMatching(query: String, limit: Int = 100): List<SenseView> = db.withReadTransaction {
        senseViews(db.senseDao().search("%${query.trim()}%", limit))
    }

    suspend fun senseView(senseId: String): SenseView? = db.withReadTransaction {
        db.senseDao().byId(senseId)?.let { senseViews(listOf(it)).single() }
    }

    suspend fun sensesInDeck(deckId: String, limit: Int = 200, offset: Int = 0): List<SenseView> = db.withReadTransaction {
        // Keep the original UTF-16 sort for supplementary characters and equal meanings.
        val senses = db.senseDao().activeInDeck(deckId)
            .sortedWith(compareBy({ it.pos }, { it.meaningZh }))
            .drop(offset)
            .take(limit)
        senseViews(senses)
    }

    // Read each relationship once per page. Joining all three at once would multiply
    // rows for words with several readings, cards and deck memberships.
    private suspend fun senseViews(senses: List<SenseEntity>): List<SenseView> =
        senses.chunked(BROWSE_BATCH).flatMap { page ->
            val ids = page.map { it.id }
            val readings = db.pronunciationDao().readingsForSenses(ids).groupBy { it.senseId }
            val cards = db.cardDao().cardIdsForSenses(ids).groupBy({ it.senseId }, { it.id })
            val decks = db.deckDao().activeDeckNamesForSenses(ids).groupBy({ it.senseId }, { it.deckId })
            page.map { sense ->
                val pronunciations = readings[sense.id].orEmpty()
                val cardIds = cards[sense.id].orEmpty()
                SenseView(
                    sense = sense.toDomain(),
                    deckIds = decks[sense.id].orEmpty(),
                    pronunciations = pronunciations.map { it.reading.toDomain() },
                    cardIds = cardIds,
                    hasAudio = cardIds.isNotEmpty() && pronunciations.any { it.hasMedia },
                )
            }
        }

    private companion object {
        const val BROWSE_BATCH = 900
    }

    // ------------------------------------------------------------------ sense CRUD

    /**
     * @param stableSenseId when the import protocol supplies a stable `senseId`, it is preserved so a
     *        future merge/sync can match the same sense across devices (contract §5).
     */
    suspend fun createSense(
        draft: SenseDraft,
        deckIds: Set<String> = emptySet(),
        stableSenseId: String? = null,
    ): String = createSenses(listOf(NewSense(draft, stableSenseId)), deckIds).single()

    internal data class NewSense(val draft: SenseDraft, val stableSenseId: String?)

    /** Import supplies a bounded batch inside its transaction. Keep the same ID and
     * timestamp order as individual creates, including the first spelling of a word. */
    internal suspend fun createSenses(inputs: List<NewSense>, deckIds: Set<String>): List<String> {
        val keys = inputs.map { TextNormalization.normalizedKey(it.draft.word) }
        val existing = mutableMapOf<Pair<String, String>, String>()
        for (word in db.lexemeDao().byNormalizedKeys(keys.distinct())) {
            existing.getOrPut(word.normalizedKey to word.kind) { word.id }
        }
        val words = mutableListOf<LexemeEntity>()
        val senses = mutableListOf<SenseEntity>()
        val readings = mutableListOf<PronunciationEntity>()
        val links = mutableListOf<SensePronunciationEntity>()
        val cards = mutableListOf<CardEntity>()
        val memberships = mutableListOf<DeckMembershipEntity>()
        inputs.forEachIndexed { index, (draft, stableId) ->
            require(draft.word.isNotBlank()) { "词形不能为空" }
            require(draft.meaningZh.isNotBlank()) { "中文释义不能为空" }
            val now = timeProvider.nowUtcMillis()
            val normalized = keys[index]
            val lexemeId = existing.getOrPut(normalized to draft.kind.code) {
                val id = idFactory()
                words += LexemeEntity(id, draft.word.trim(), normalized, draft.kind.code, now, now)
                id
            }
            val senseId = stableId?.takeIf { it.isNotBlank() } ?: idFactory()
            senses += SenseEntity(
                id = senseId,
                lexemeId = lexemeId,
                pos = draft.pos.code,
                meaningZh = draft.meaningZh.trim(),
                definitionEn = draft.definitionEn?.trim()?.ifBlank { null },
                exampleEn = draft.exampleEn?.trim()?.ifBlank { null },
                exampleZh = draft.exampleZh?.trim()?.ifBlank { null },
                collocationsJson = JsonCodec.encodeStrings(draft.collocations),
                synonymNotesJson = JsonCodec.encodeSynonymNotes(draft.synonymNotes),
                antonymsJson = JsonCodec.encodeStrings(draft.antonyms),
                commonErrorsJson = JsonCodec.encodeStrings(draft.commonErrors),
                register = draft.register?.trim()?.ifBlank { null },
                sourcesJson = JsonCodec.encodeSources(draft.sources),
                promptEnToZh = draft.promptEnToZh?.trim()?.ifBlank { null },
                promptZhToEn = draft.promptZhToEn?.trim()?.ifBlank { null },
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now,
            )
            val readingId = if (draft.ipaUs.isBlank()) null else {
                val reading = newReading(lexemeId, draft)
                readings += reading
                links += SensePronunciationEntity(senseId, reading.id, isDefault = true)
                reading.id
            }
            // The sense insert aborts on conflict. A new sense cannot have prior cards.
            val createdAt = timeProvider.nowUtcMillis()
            for (direction in CardDirection.entries) cards += newCard(senseId, direction, readingId, createdAt)
            for (deckId in deckIds) memberships += DeckMembershipEntity(deckId, senseId, timeProvider.nowUtcMillis())
        }
        if (words.isNotEmpty()) db.lexemeDao().insertAll(words)
        db.senseDao().insertAll(senses)
        if (readings.isNotEmpty()) {
            db.pronunciationDao().insertAll(readings)
            db.pronunciationDao().linkSenses(links)
        }
        db.cardDao().insertAll(cards)
        if (memberships.isNotEmpty()) db.deckDao().addMemberships(memberships)
        return senses.map { it.id }
    }

    suspend fun updateSense(senseId: String, draft: SenseDraft, intent: EditIntent): String {
        val existing = db.senseDao().byId(senseId) ?: throw IllegalArgumentException("词义不存在")
        return when (intent) {
            EditIntent.NEW_SENSE -> createSense(draft, decksForSense(senseId).toSet())
            EditIntent.CORRECTION -> {
                val now = timeProvider.nowUtcMillis()
                val lexeme = db.lexemeDao().byId(existing.lexemeId)
                if (lexeme != null && lexeme.displayText != draft.word.trim()) {
                    db.lexemeDao().update(
                        lexeme.copy(
                            displayText = draft.word.trim(),
                            normalizedKey = TextNormalization.normalizedKey(draft.word),
                            updatedAtUtcMillis = now,
                        ),
                    )
                }
                db.senseDao().update(
                    existing.copy(
                        pos = draft.pos.code,
                        meaningZh = draft.meaningZh.trim(),
                        definitionEn = draft.definitionEn?.trim()?.ifBlank { null },
                        exampleEn = draft.exampleEn?.trim()?.ifBlank { null },
                        exampleZh = draft.exampleZh?.trim()?.ifBlank { null },
                        collocationsJson = JsonCodec.encodeStrings(draft.collocations),
                        synonymNotesJson = JsonCodec.encodeSynonymNotes(draft.synonymNotes),
                        antonymsJson = JsonCodec.encodeStrings(draft.antonyms),
                        commonErrorsJson = JsonCodec.encodeStrings(draft.commonErrors),
                        register = draft.register?.trim()?.ifBlank { null },
                        sourcesJson = JsonCodec.encodeSources(draft.sources),
                        promptEnToZh = draft.promptEnToZh?.trim()?.ifBlank { null },
                        promptZhToEn = draft.promptZhToEn?.trim()?.ifBlank { null },
                        updatedAtUtcMillis = now,
                    ),
                )
                attachPronunciation(senseId, existing.lexemeId, draft)
                ensureCards(senseId)
                senseId
            }
        }
    }

    suspend fun saveEditedSense(senseId: String?, draft: SenseDraft, intent: EditIntent, deckIds: Set<String>) =
        db.withWriteTransaction {
            if (senseId == null) {
                createSense(draft, deckIds)
            } else {
                val targetId = updateSense(senseId, draft, intent)
                val existing = decksForSense(targetId).toSet()
                (deckIds - existing).forEach { addSenseToDeck(it, targetId) }
                (existing - deckIds).forEach { removeSenseFromDeck(it, targetId) }
                targetId
            }
        }

    private fun newReading(lexemeId: String, draft: SenseDraft) = PronunciationEntity(
        id = idFactory(),
        lexemeId = lexemeId,
        ipaUs = draft.ipaUs.trim(),
        dialect = "en-US",
        sourceRefsJson = JsonCodec.encodeSources(draft.sources),
        verificationStatus = draft.ipaVerification.code,
    )

    private suspend fun attachPronunciation(senseId: String, lexemeId: String, draft: SenseDraft) {
        if (draft.ipaUs.isBlank()) return
        val existing = db.pronunciationDao().forSense(senseId)
            .firstOrNull { it.ipaUs == draft.ipaUs.trim() && it.dialect == "en-US" }
        val pronunciationId = existing?.id ?: newReading(lexemeId, draft).also { db.pronunciationDao().insert(it) }.id
        db.pronunciationDao().linkSense(
            SensePronunciationEntity(senseId = senseId, pronunciationId = pronunciationId, isDefault = true),
        )
    }

    /**
     * One card per direction. The audio card exists from the start but the queue only offers it when a
     * playable pronunciation exists or verified offline TTS is enabled (never silently).
     */
    suspend fun ensureCards(senseId: String) {
        val now = timeProvider.nowUtcMillis()
        val defaultPronunciation = db.pronunciationDao().defaultLink(senseId)?.pronunciationId
        for (direction in CardDirection.entries) {
            val variantKey = if (direction == CardDirection.AUDIO_TO_MEANING) {
                defaultPronunciation ?: ""
            } else {
                ""
            }
            val existing = db.cardDao().find(senseId, direction.code, variantKey)
            if (existing == null) db.cardDao().insert(newCard(senseId, direction, defaultPronunciation, now))
        }
    }

    private fun newCard(senseId: String, direction: CardDirection, readingId: String?, now: Long): CardEntity {
        val pronunciationId = readingId.takeIf { direction == CardDirection.AUDIO_TO_MEANING }
        return CardEntity(idFactory(), senseId, direction.code, pronunciationId, pronunciationId.orEmpty(), now)
    }

    suspend fun moveSenseToTrash(senseId: String) {
        db.senseDao().softDelete(senseId, timeProvider.nowUtcMillis())
    }

    suspend fun restoreSense(senseId: String) {
        db.senseDao().restore(senseId, timeProvider.nowUtcMillis())
    }

    /**
     * Permanent deletion. Removes the sense plus its cards, events and media links (cascades),
     * clears its daily-ledger entries, and drops sibling-isolation rows for a lexeme that no longer
     * has any card. Media rows that are no longer referenced anywhere are deleted too.
     */
    suspend fun deleteSensePermanently(senseId: String): List<String> {
        val sense = db.senseDao().byId(senseId) ?: return emptyList()
        val pronunciations = db.pronunciationDao().forSense(senseId)
        db.senseDao().hardDelete(senseId)
        db.ledgerDao().deleteForSense(senseId)
        val remainingCards = db.senseDao().allForLexeme(sense.lexemeId).flatMap { db.cardDao().forSense(it.id) }
        if (remainingCards.isEmpty()) {
            db.siblingDao().deleteForLexeme(sense.lexemeId)
        }
        val orphanMedia = mutableListOf<String>()
        for (pron in pronunciations) {
            val media = db.pronunciationDao().mediaForPronunciation(pron.id)
            if (media != null) {
                val stillUsed = db.pronunciationDao().allMedia().count { it.id == media.id } > 1
                if (!stillUsed) {
                    db.pronunciationDao().deleteMedia(media.id)
                    orphanMedia += media.relativePath
                }
            }
        }
        return orphanMedia
    }

    suspend fun trashSenses(): List<SenseView> = db.withReadTransaction { senseViews(db.senseDao().trash()) }

    suspend fun pauseCard(cardId: String, paused: Boolean) {
        db.cardDao().pause(cardId, if (paused) timeProvider.nowUtcMillis() else null)
    }

    suspend fun senseCards(senseId: String): List<CardEntity> = db.cardDao().forSense(senseId)

    suspend fun countVisibleSenses(): Int = db.senseDao().countVisible()
}
