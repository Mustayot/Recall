package com.mustayot.recall.data

import android.app.Application
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.time.MutableTimeProvider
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
