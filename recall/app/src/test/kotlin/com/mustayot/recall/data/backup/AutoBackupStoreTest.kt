package com.mustayot.recall.data.backup

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate

class AutoBackupStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun rotatesOnlyCompleteDailyFilesAndKeepsManualArchives() = runBlocking {
        val root = temp.newFolder()
        val store = AutoBackupStore(root)
        val first = LocalDate.of(2026, 1, 1)
        root.resolve("manual.zip").writeText("manual")
        repeat(9) { n -> store.publish(first.plusDays(n.toLong())) { it.writeText("day$n") } }
        store.publish(first.plusDays(8)) { it.writeText("latest") }
        assertEquals(7, store.list().size)
        assertEquals("latest", store.list().first().readText())
        assertEquals("day2", store.list().last().readText())
        assertTrue(runCatching {
            store.publish(first.plusDays(8)) { it.writeText("partial"); error("invalid") }
        }.isFailure)
        assertEquals("latest", store.list().first().readText())
        assertEquals("manual", root.resolve("manual.zip").readText())
        assertEquals(8, root.listFiles()!!.size)
    }
}
