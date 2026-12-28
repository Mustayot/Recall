package com.mustayot.recall.data.study

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.mustayot.recall.data.BuiltinCatalog
import com.mustayot.recall.data.db.ImportBatchEntity
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.data.SenseDraft
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BuiltinCatalogTest : StudyTestSupport() {
    private fun catalogInstaller() = BuiltinCatalog(ApplicationProvider.getApplicationContext(), db)

    @Test
    fun freshInstallIsOfflineAndIdempotent() = runBlocking {
        val installer = catalogInstaller()
        installer.prepare()
        installer.prepare()
        assertEquals(listOf("CET-4", "CET-6"), db.deckDao().active().map { it.name })
        assertEquals(listOf(5053, 2104), db.deckDao().active().map { db.deckDao().membershipCount(it.id) })
        assertEquals(7157, db.senseDao().countActive())
        assertEquals(21471, db.cardDao().count())
        assertEquals(4509, db.lexemeDao().countActive())
        assertTrue(study.pendingPromptFixes().isEmpty())
        val decks = db.deckDao().active()
        val ids = decks.map { it.id }.toSet()
        val byDeck = decks.map { db.deckDao().senseIds(it.id).toSet() }
        val session = study.startSession(StudyMode.FORMAL, ids)
        val senses = queueIds(session.sessionId).map { db.cardDao().byId(it)!!.senseId }
        assertEquals(20, senses.size)
        assertEquals(20, senses.distinct().size)
        for (deck in byDeck) assertEquals(10, senses.count { it in deck })
    }

    @Test
    fun upgradePreservesEditedAndDeletedSenses() = runBlocking {
        val deck = newDeck("自定义名称")
        val originalDeck = db.deckDao().active().single()
        val edited = catalog.createSense(SenseDraft(word = "halfway", meaningZh = "用户释义",
            pos = PartOfSpeech.ADVERB, promptEnToZh = "stop halfway", ipaUs = "/ˈhæfˈweɪ/"), setOf(deck.id))
        val deleted = catalog.createSense(SenseDraft(word = "engineer", meaningZh = "设计",
            pos = PartOfSpeech.VERB, promptEnToZh = "engineer a solution", ipaUs = "/ˈɛndʒəˈnɪr/"), setOf(deck.id))
        val saved = requireNotNull(db.senseDao().byId(edited))
        db.senseDao().update(saved.copy(updatedAtUtcMillis = t0 + 1, exampleEn = "We stopped halfway."))
        catalog.moveSenseToTrash(deleted)
        db.importBatchDao().insert(ImportBatchEntity("r4", BuiltinCatalog.legacy.getValue("CET-4"),
            t0, deck.id, null, 2, 2, 0, 0, "{}"))
        val before = db.backupDao().senses().toSet()
        catalogInstaller().prepare()
        assertEquals(before, db.backupDao().senses().toSet())
        assertEquals("用户释义", db.senseDao().byId(edited)?.meaningZh)
        assertEquals(1, db.senseDao().countTrash())
        assertEquals(originalDeck, db.deckDao().active().single())
        assertEquals("/ˌhæfˈweɪ/", db.pronunciationDao().forSense(edited).single().ipaUs)
        assertEquals("/ˈɛndʒəˈnɪr/", db.pronunciationDao().forSense(deleted).single().ipaUs)
    }

    @Test
    fun installedV1GetsMissingExamplesWithoutOverwritingEdits() = runBlocking {
        val deck = newDeck("改过名的内置库")
        val sense = newSense(deck.id, "abandon", "我的解释", "abandon the original plan", pos = PartOfSpeech.VERB)
        val saved = requireNotNull(db.senseDao().byId(sense))
        db.senseDao().update(saved.copy(exampleEn = "My sentence."))
        val other = newSense(deck.id, "abandon", "放纵；无拘无束", "dance with reckless abandon")
        db.importBatchDao().insert(ImportBatchEntity("v1", "recall.builtin.CET-4.v1",
            t0, deck.id, null, 2, 2, 0, 0, "{}"))
        catalogInstaller().prepare()
        assertEquals("My sentence.", db.senseDao().byId(sense)?.exampleEn)
        assertEquals("我的解释", db.senseDao().byId(sense)?.meaningZh)
        assertNotNull(db.senseDao().byId(other)?.exampleEn)
    }

    @Test
    fun skippedVersionsAppendOnceAndKeepSchedulingAndPersonalFields() = runBlocking {
        val deck = newDeck("My deck")
        val sense = newSense(deck.id, "apple", "苹果", "an apple")
        val session = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        rate(session.sessionId, session.presentation!!)
        val dao = db.backupDao()
        val history = dao.reviewEvents()
        val memory = dao.memoryStates()
        val ledger = dao.dailyLedger()
        db.importBatchDao().insert(ImportBatchEntity("v1", "recall.builtin.CET-4.v1",
            t0, deck.id, null, 1, 1, 0, 0, "{}"))
        val installer = BuiltinCatalog(ApplicationProvider.getApplicationContext(), db) {
            """[
                {"version":2,"corrections":[{"word":"apple","pos":"noun","promptEnToZh":"an apple",
                    "before":{"meaningZh":"苹果","ipaUs":"/old/"},"after":{"meaningZh":"苹果（水果）","ipaUs":"/new/"}}]},
                {"version":3,"additions":[{"word":"pear","pos":"noun","meaningZh":"梨","ipaUs":"/per/",
                    "promptEnToZh":"a pear","promptZhToEn":"梨","collocationsJson":"[]"}]}
            ]"""
        }
        installer.prepare()
        installer.prepare()
        assertEquals(2, db.deckDao().membershipCount(deck.id))
        assertEquals(6, db.cardDao().count())
        assertEquals("苹果（水果）", db.senseDao().byId(sense)?.meaningZh)
        assertEquals("/apple/", db.pronunciationDao().forSense(sense).single().ipaUs)
        assertEquals(history, dao.reviewEvents())
        assertEquals(memory, dao.memoryStates())
        assertEquals(ledger, dao.dailyLedger())
        val pear = db.deckDao().senseIds(deck.id).single { it != sense }
        catalog.moveSenseToTrash(pear)
        installer.prepare()
        assertEquals(1, db.senseDao().countActive())
        assertEquals(1, db.senseDao().countTrash())
    }

    @Test
    fun matchingNameDoesNotAuthorizeReplacement() = runBlocking {
        val custom = newDeck("CET-4")
        newSense(custom.id, "personal", "个人的")
        val installer = catalogInstaller()
        installer.prepare()
        assertEquals(1, db.deckDao().active().size)
        installer.enable("CET-4")
        installer.enable("CET-4")
        assertEquals(1, db.deckDao().membershipCount(custom.id))
        assertEquals(2, db.deckDao().active().size)
        assertEquals(2, db.deckDao().active().map { it.name }.distinct().size)
    }

}
