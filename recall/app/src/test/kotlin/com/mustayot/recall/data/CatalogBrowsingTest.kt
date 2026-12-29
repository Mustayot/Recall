package com.mustayot.recall.data

import android.app.Application
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.MediaAssetEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.PronunciationMediaEntity
import com.mustayot.recall.data.db.SenseEntity
import com.mustayot.recall.data.db.SensePronunciationEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CatalogBrowsingTest {
    private val database = TestDatabase.create()
    private val db = database.db
    private val catalog = CatalogRepository(db, MutableTimeProvider(1_000))

    @After
    fun close() = database.closeAndDelete()

    @Test
    fun catalogReadsKeepEachRelationshipAndItsOrder() = runBlocking {
        val b = catalog.createDeck("B").id
        val a = catalog.createDeck("A").id
        val deleted = catalog.createDeck("deleted").id
        val first = catalog.createSense(draft("read", "读书").copy(ipaUs = "/ri:d/"), setOf(b, a, deleted))
        val other = catalog.createSense(draft("read", "理解"), setOf(a))
        val last = catalog.createSense(draft("ready", "准备"), setOf(b))
        catalog.deleteDeck(deleted)
        val lexeme = db.senseDao().byId(first)!!.lexemeId
        val pron = db.pronunciationDao()
        pron.insert(PronunciationEntity("past", lexeme, "/red/"))
        pron.linkSense(SensePronunciationEntity(first, "past"))
        pron.insertMedia(MediaAssetEntity("asset", "a".repeat(64), "sample.ogg", "audio/ogg", 42))
        pron.linkMedia(PronunciationMediaEntity("past", "asset"))

        val reference = db.senseDao().search("%read%").map { s ->
            val readings = pron.forSense(s.id)
            val cards = db.cardDao().forSense(s.id)
            SenseView(s.toDomain(), catalog.decksForSense(s.id), readings.map { it.toDomain() },
                cards.map { it.id }, cards.isNotEmpty() && readings.any { pron.mediaForPronunciation(it.id) != null })
        }
        assertEquals(reference, catalog.sensesMatching(" read "))
        val shared = reference.single { it.sense.id == first }
        assertEquals(listOf(a, b), shared.deckIds)
        assertTrue(shared.hasAudio)
        assertFalse(reference.single { it.sense.id == other }.hasAudio)
        assertEquals(shared, catalog.senseView(first))
        val group = catalog.lexemes(limit = 1).single()
        assertEquals(db.senseDao().activeForLexeme(lexeme).map { it.id }, group.senses.map { it.sense.id })
        assertEquals(reference.filter { it.sense.lexemeId == lexeme }.toSet(), group.senses.toSet())
        val bPage = reference.filter { b in it.deckIds }.sortedBy { it.sense.meaningZh }
        assertEquals(bPage, catalog.sensesInDeck(b))
        assertEquals(bPage.drop(1), catalog.sensesInDeck(b, 1, 1))
        catalog.moveSenseToTrash(last)
        assertEquals(listOf(shared), catalog.sensesInDeck(b))
        assertEquals(listOf(last), catalog.trashSenses().map { it.sense.id })
    }

    @Test
    fun equalDeckNamesRetainEachSensesMembershipOrder() = runBlocking {
        val first = catalog.createDeck("same").id
        val second = catalog.createDeck("same").id
        val apple = catalog.createSense(draft("apple", "苹果"), linkedSetOf(second, first))
        val pear = catalog.createSense(draft("pear", "梨子"), linkedSetOf(first, second))
        val expected = listOf(catalog.decksForSense(apple), catalog.decksForSense(pear))
        assertEquals(listOf(listOf(second, first), listOf(first, second)), expected)
        assertEquals(expected, catalog.sensesMatching("").map { it.deckIds })
        assertEquals(expected, catalog.lexemes().flatMap { it.senses }.map { it.deckIds })
    }

    @Test
    fun catalogPagingRespectsTheSqliteBindLimitAndEmptyRelationships() = runBlocking {
        val indices = 0..1000
        db.backupDao().insertLexemes(indices.map { LexemeEntity("l$it", "word-$it", "word-$it", "word", 1, 1) })
        db.backupDao().insertSenses(indices.map {
            SenseEntity("s$it", "l$it", "noun", "释义", createdAtUtcMillis = 1, updatedAtUtcMillis = 1)
        })
        val expected = indices.sortedBy { "word-$it" }.map { "s$it" }
        val rows = catalog.sensesMatching("word", 1001)
        assertEquals(expected, rows.map { it.sense.id })
        assertTrue(rows.all { it.cardIds.isEmpty() && it.deckIds.isEmpty() && it.pronunciations.isEmpty() && !it.hasAudio })
        assertEquals(rows, catalog.lexemes("word", 1001).flatMap { it.senses })
        assertTrue(catalog.sensesMatching("nonexistent").isEmpty())
    }

    @Test
    fun trashProjectionKeepsDeletedOrderAndOnlyTheRequestedFields() = runBlocking {
        val first = catalog.createSense(draft("pear", "梨子"))
        val second = catalog.createSense(draft("pear", "梨树"))
        catalog.createSense(draft("plum", "李子"))
        db.senseDao().softDelete(first, 3_000)
        db.senseDao().softDelete(second, 4_000)
        val rows = db.senseDao().trashRows()
        assertEquals(listOf(second, first), rows.map { it.senseId })
        assertEquals(listOf("梨树", "梨子"), rows.map { it.meaningZh })
        assertTrue(rows.all { it.word == "pear" && it.pos == PartOfSpeech.NOUN.code })
        catalog.restoreSense(second)
        assertEquals(first, db.senseDao().trashRows().single().senseId)
    }

    @Test
    fun `重命名词库保留原有词义与跨词库关联`() = runBlocking {
        val deck = catalog.createDeck("旧词库")
        val other = catalog.createDeck("其他词库")
        val single = catalog.createSense(draft("apple", "苹果"), setOf(deck.id))
        val shared = catalog.createSense(draft("pear", "梨"), setOf(deck.id, other.id))

        catalog.renameDeck(deck.id, " 新词库 ")

        assertEquals("新词库", db.deckDao().byId(deck.id)?.name)
        assertEquals(setOf(single, shared), db.deckDao().senseIds(deck.id).toSet())
        assertEquals(setOf(deck.id, other.id), catalog.decksForSense(shared).toSet())
        assertEquals(0, db.senseDao().countUncategorized())
    }

    @Test
    fun `搜索和未分类清单区分有效词库与已删除词库`() = runBlocking {
        val activeDeck = catalog.createDeck("A")
        val deletedDeck = catalog.createDeck("B")
        val assigned = catalog.createSense(draft("peach", "桃子"), setOf(activeDeck.id, deletedDeck.id))
        val unassigned = catalog.createSense(draft("pear", "梨子"), setOf(deletedDeck.id))
        val trashed = catalog.createSense(draft("pineapple", "菠萝"))
        catalog.deleteDeck(deletedDeck.id)
        catalog.moveSenseToTrash(trashed)

        val matches = db.senseDao().searchRows("%子%", 100)
        assertEquals(listOf(assigned, unassigned), matches.map { it.senseId })
        assertEquals(listOf("peach", "pear"), matches.map { it.word })
        val memberships = db.deckDao().activeDeckNamesForSenses(matches.map { it.senseId })
        assertEquals(listOf(assigned to "A"), memberships.map { it.senseId to it.deckName })
        assertEquals(listOf(activeDeck.id), catalog.decksForSense(assigned))
        assertEquals(listOf(unassigned), db.senseDao().uncategorizedRows(100).map { it.senseId })
        assertEquals(1, db.senseDao().countUncategorized())
        assertEquals(1, db.senseDao().countTrash())
    }

    @Test
    fun `分页同序词义可逐页遍历且卡片状态来自真实记录`() = runBlocking {
        val deck = catalog.createDeck("词库")
        val ids = listOf("b", "a", "c").map { id ->
            catalog.createSense(draft("word-$id", "同一释义"), setOf(deck.id), stableSenseId = id)
        }
        catalog.senseCards("b").forEach { catalog.pauseCard(it.id, true) }
        catalog.moveSenseToTrash("c")
        val audio = CardDirection.AUDIO_TO_MEANING.code

        val first = db.deckDao().senseRows(deck.id, 1, 0, audio).single()
        val second = db.deckDao().senseRows(deck.id, 1, 1, audio).single()
        assertEquals(ids.take(2).sorted(), listOf(first.sense.senseId, second.sense.senseId))
        assertEquals(3, first.cardCount)
        assertEquals(3, first.activeCardCount)
        assertTrue(first.audioEnabled)
        assertEquals(3, second.cardCount)
        assertEquals(0, second.activeCardCount)
        assertFalse(second.audioEnabled)
        assertTrue(db.deckDao().senseRows(deck.id, 1, 2, audio).isEmpty())
    }

    @Test
    fun `编辑保存的词形释义和关联在失败时一起回滚`() = runBlocking {
        val deck = catalog.createDeck("词库")
        val id = catalog.createSense(draft("peach", "桃子"), setOf(deck.id))

        val result = runCatching {
            catalog.saveEditedSense(id, draft("apple", "苹果"), EditIntent.CORRECTION, setOf("missing-deck"))
        }
        assertTrue(result.isFailure)
        assertEquals(listOf(deck.id), catalog.decksForSense(id))
        assertEquals(id, db.senseDao().searchRows("%peach%", 100).single().senseId)
        assertEquals("桃子", db.senseDao().byId(id)?.meaningZh)
        assertTrue(db.senseDao().searchRows("%apple%", 100).isEmpty())
    }

    private fun draft(word: String, meaning: String) =
        SenseDraft(word = word, pos = PartOfSpeech.NOUN, meaningZh = meaning)
}
