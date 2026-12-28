package com.mustayot.recall.data.backup

import com.mustayot.recall.data.BuiltinCatalog
import com.mustayot.recall.data.db.SessionEntity
import com.mustayot.recall.data.TestDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

class ReleaseMigrationTest : BackupTestBase() {
    // Only an explicitly supplied local archive is opened. Never print its contents.
    @Test fun localArchivePreservesEveryLearningRecord() = runBlocking {
        val file = System.getenv("RECALL_TEST_ARCHIVE")?.let(::File)
        assumeTrue(file?.isFile == true)
        val verified = requireNotNull(file).inputStream().use { input -> backup.verify { input } }
        assertTrue(verified is RestoreResult.Verified)
        val original = (verified as RestoreResult.Verified).data
        seedBasic(withMedia = false)
        val result = restoreBytes(requireNotNull(file).readBytes(), restoreRequest())
        if (result is RestoreOutcome.Rejected) fail("rejected: ${result.rejection.code} ${result.rejection.detail}")
        assertTrue("restore: ${result.javaClass.simpleName}", result is RestoreOutcome.Committed)
        val installer = BuiltinCatalog(TestDatabase.context(), liveDb)
        installer.prepare()
        installer.prepare()
        val dao = liveDb.backupDao()
        assertTrue(original.decks.toSet() == dao.decks().toSet())
        assertTrue(dao.deckMemberships().toSet().containsAll(original.deckMemberships))
        assertTrue(dao.cards().toSet().containsAll(original.cards))
        assertTrue(original.memoryStates.toSet() == dao.memoryStates().toSet())
        assertTrue(original.reviewEvents.toSet() == dao.reviewEvents().toSet())
        assertTrue(original.undoEvents.toSet() == dao.undoEvents().toSet())
        assertTrue(original.sessions.toSet() == dao.sessions().toSet())
        assertTrue(original.dailyLedger.toSet() == dao.dailyLedger().toSet())
        assertTrue(original.siblingExposure.toSet() == dao.siblingExposure().toSet())
        assertTrue(original.settings == dao.settings())
        assertTrue(original.practiceEvents.toSet() == dao.practiceEvents().toSet())
        assertTrue(dao.sensePronunciations().toSet().containsAll(original.sensePronunciations))
        assertTrue(dao.lexemes().toSet().containsAll(original.lexemes))
        assertTrue(dao.senses().map { it.id }.toSet().containsAll(original.senses.map { it.id }))
        assertTrue(dao.pronunciations().map { it.id }.toSet().containsAll(original.pronunciations.map { it.id }))
        if (original.importBatches.any { it.fingerprint == "recall.builtin.CET-4.v1" }) {
            assertTrue(dao.pronunciations().toSet().containsAll(original.pronunciations))
        }
    }

    @Test fun largePracticeQueueRoundTripsWithoutTruncation() = runBlocking {
        val queue = List(15_000) { java.util.UUID.randomUUID().toString() }
        val session = SessionEntity(
            id = "practice", mode = "free_practice", deckIdsJson = "[]", startedAtUtcMillis = t0,
            learningDay = "2026-03-10", queueCardIdsJson = com.mustayot.recall.data.JsonCodec.encodeStrings(queue),
        )
        liveDb.sessionDao().insert(session)
        val bytes = exportBytes()
        assertTrue(restoreBytes(bytes, restoreRequest()) is RestoreOutcome.Committed)
        assertTrue(session == liveDb.sessionDao().byId(session.id))
    }

    @Test fun automaticArchiveRestoresThroughNormalProtocol() = runBlocking {
        seedBasic()
        val store = AutoBackupStore(baseDir.resolve("daily"))
        val before = rowCounts()
        store.publish(LocalDate.now()) { file ->
            file.outputStream().use { backup.export(it, zone.id) }
            file.inputStream().use { input -> assertTrue(backup.verify { input } is RestoreResult.Verified) }
        }
        catalog.createDeck("After backup")
        assertTrue(restoreBytes(store.list().single().readBytes(), restoreRequest()) is RestoreOutcome.Committed)
        assertEquals(before, rowCounts())
    }
}
