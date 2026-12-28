package com.mustayot.recall.data

import com.mustayot.recall.core.domain.Card
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.Deck
import com.mustayot.recall.core.domain.Lexeme
import com.mustayot.recall.core.domain.LexemeKind
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.Pronunciation
import com.mustayot.recall.core.domain.Sense
import com.mustayot.recall.core.domain.VerificationStatus
import com.mustayot.recall.data.db.CardEntity
import com.mustayot.recall.data.db.DeckEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.SenseEntity

// Entity ↔ domain mapping. Kept explicit so no persistence detail leaks into `:core`.

fun LexemeEntity.toDomain(): Lexeme = Lexeme(
    id = id,
    displayText = displayText,
    normalizedKey = normalizedKey,
    kind = LexemeKind.fromCode(kind),
    createdAtUtcMillis = createdAtUtcMillis,
    updatedAtUtcMillis = updatedAtUtcMillis,
    deletedAtUtcMillis = deletedAtUtcMillis,
)

fun Lexeme.toEntity(): LexemeEntity = LexemeEntity(
    id = id,
    displayText = displayText,
    normalizedKey = normalizedKey,
    kind = kind.code,
    createdAtUtcMillis = createdAtUtcMillis,
    updatedAtUtcMillis = updatedAtUtcMillis,
    deletedAtUtcMillis = deletedAtUtcMillis,
)

fun SenseEntity.toDomain(): Sense = Sense(
    id = id,
    lexemeId = lexemeId,
    pos = PartOfSpeech.fromCode(pos),
    meaningZh = meaningZh,
    definitionEn = definitionEn,
    exampleEn = exampleEn,
    exampleZh = exampleZh,
    collocations = JsonCodec.decodeStrings(collocationsJson),
    synonymNotes = JsonCodec.decodeSynonymNotes(synonymNotesJson),
    antonyms = JsonCodec.decodeStrings(antonymsJson),
    commonErrors = JsonCodec.decodeStrings(commonErrorsJson),
    register = register,
    sources = JsonCodec.decodeSources(sourcesJson),
    promptEnToZh = promptEnToZh,
    promptZhToEn = promptZhToEn,
    createdAtUtcMillis = createdAtUtcMillis,
    updatedAtUtcMillis = updatedAtUtcMillis,
    deletedAtUtcMillis = deletedAtUtcMillis,
)

fun Sense.toEntity(): SenseEntity = SenseEntity(
    id = id,
    lexemeId = lexemeId,
    pos = pos.code,
    meaningZh = meaningZh,
    definitionEn = definitionEn,
    exampleEn = exampleEn,
    exampleZh = exampleZh,
    collocationsJson = JsonCodec.encodeStrings(collocations),
    synonymNotesJson = JsonCodec.encodeSynonymNotes(synonymNotes),
    antonymsJson = JsonCodec.encodeStrings(antonyms),
    commonErrorsJson = JsonCodec.encodeStrings(commonErrors),
    register = register,
    sourcesJson = JsonCodec.encodeSources(sources),
    promptEnToZh = promptEnToZh,
    promptZhToEn = promptZhToEn,
    createdAtUtcMillis = createdAtUtcMillis,
    updatedAtUtcMillis = updatedAtUtcMillis,
    deletedAtUtcMillis = deletedAtUtcMillis,
)

fun PronunciationEntity.toDomain(): Pronunciation = Pronunciation(
    id = id,
    lexemeId = lexemeId,
    ipaUs = ipaUs,
    dialect = dialect,
    spokenForm = spokenForm,
    sourceRefs = JsonCodec.decodeSources(sourceRefsJson),
    verificationStatus = VerificationStatus.fromCode(verificationStatus),
    readingConfirmed = readingConfirmed,
    readingSource = readingSource,
)

fun Pronunciation.toEntity(): PronunciationEntity = PronunciationEntity(
    id = id,
    lexemeId = lexemeId,
    ipaUs = ipaUs,
    dialect = dialect,
    spokenForm = spokenForm,
    sourceRefsJson = JsonCodec.encodeSources(sourceRefs),
    verificationStatus = verificationStatus.code,
    readingConfirmed = readingConfirmed,
    readingSource = readingSource,
)

fun DeckEntity.toDomain(): Deck = Deck(
    id = id,
    name = name,
    createdAtUtcMillis = createdAtUtcMillis,
    updatedAtUtcMillis = updatedAtUtcMillis,
    deletedAtUtcMillis = deletedAtUtcMillis,
)

fun CardEntity.toDomain(): Card = Card(
    id = id,
    senseId = senseId,
    direction = CardDirection.fromCode(direction),
    pronunciationId = pronunciationId,
    createdAtUtcMillis = createdAtUtcMillis,
    pausedAtUtcMillis = pausedAtUtcMillis,
)
