package com.mustayot.recall.data.study

import android.app.Application
import androidx.room3.withWriteTransaction
import androidx.test.core.app.ApplicationProvider
import com.mustayot.recall.data.BuiltinCatalog
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.TestDatabase
import com.mustayot.recall.data.backup.BackupRepository
import com.mustayot.recall.data.backup.RestoreResult
import com.mustayot.recall.data.db.ImportBatchEntity
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.data.SenseDraft
import com.mustayot.recall.data.backup.insertInto
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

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

    // Opt-in only. The archive stays outside the checkout and is read into an isolated test DB.
    @Test
    fun localArchivePreservesEveryLearningRecord() = runBlocking {
        val file = System.getenv("RECALL_TEST_ARCHIVE")?.let(::File)
        assumeTrue(file?.isFile == true)
        val context = TestDatabase.context()
        val root = TestDatabase.tempDir("local-validation")
        val repository = BackupRepository({ db }, MediaStore(root, db, time), time,
            context.getDatabasePath(dbt.name), root, "1.1.0", 2)
        val verified = repository.verify { requireNotNull(file).inputStream() }
        assertTrue(verified is RestoreResult.Verified)
        val original = (verified as RestoreResult.Verified).data
        val dao = db.backupDao()
        db.withWriteTransaction { insertInto(dao, original) }
        val installer = catalogInstaller()
        installer.prepare()
        installer.prepare()
        assertTrue(original.decks.toSet() == dao.decks().toSet())
        assertTrue(original.deckMemberships.toSet() == dao.deckMemberships().toSet())
        assertTrue(original.cards.toSet() == dao.cards().toSet())
        assertTrue(original.memoryStates.toSet() == dao.memoryStates().toSet())
        assertTrue(original.reviewEvents.toSet() == dao.reviewEvents().toSet())
        assertTrue(original.undoEvents.toSet() == dao.undoEvents().toSet())
        assertTrue(original.sessions.toSet() == dao.sessions().toSet())
        assertTrue(original.dailyLedger.toSet() == dao.dailyLedger().toSet())
        assertTrue(original.siblingExposure.toSet() == dao.siblingExposure().toSet())
        assertTrue(original.settings == dao.settings())
        assertTrue(original.practiceEvents.toSet() == dao.practiceEvents().toSet())
        assertTrue(original.sensePronunciations.toSet() == dao.sensePronunciations().toSet())
        assertTrue(original.lexemes.toSet() == dao.lexemes().toSet())
        assertTrue(original.senses.map { it.id }.toSet() == dao.senses().map { it.id }.toSet())
        assertTrue(original.pronunciations.toSet() != dao.pronunciations().toSet())
    }
}
