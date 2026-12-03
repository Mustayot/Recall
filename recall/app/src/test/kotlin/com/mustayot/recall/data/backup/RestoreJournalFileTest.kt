package com.mustayot.recall.data.backup

import com.mustayot.recall.core.backup.JournalWriteException
import com.mustayot.recall.core.backup.RestoreJournalHistory
import com.mustayot.recall.core.backup.RestoreJournalRecord
import com.mustayot.recall.core.backup.RestoreJournalStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * R2-01(1)(2)：journal 独立持久化 + 原子写 + 写入失败可检测。
 *
 * 这些是纯文件系统行为，不需要数据库，所以不套 Robolectric 脚手架。
 */
class RestoreJournalFileTest {

    private lateinit var root: File
    private lateinit var store: RestoreJournalStore

    @Before
    fun setUp() {
        root = File(System.getProperty("java.io.tmpdir"), "journal-${UUID.randomUUID()}")
        root.mkdirs()
        store = RestoreJournalStore(root)
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun record(id: String = "j-1", phase: String = "SWAPPING") = RestoreJournalRecord(
        id = id,
        phase = phase,
        stagingDir = File(root, "staging").absolutePath,
        dbFile = File(root, "recall.db").absolutePath,
        mediaDir = File(root, "media").absolutePath,
        startedAtUtcMillis = 1_000L,
        updatedAtUtcMillis = 2_000L,
        targetGeneration = 7,
    )

    @Test
    fun `原子写与读回一致且不留临时文件`() {
        val original = record()
        store.writeActive(original)

        val read = store.readActive()
        assertNotNull("写进去必须能读回来", read)
        assertEquals(original, read)
        assertTrue("active.json 必须落在 files/restore-journal/ 下", store.activeFile().isFile)
        assertEquals(
            "restore-journal",
            store.activeFile().parentFile.name,
        )
        val leftovers = store.dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("原子写不得残留 .tmp：$leftovers", leftovers.isEmpty())
    }

    @Test
    fun `重复写入同一份journal会被整体替换而不是追加`() {
        store.writeActive(record(phase = "STAGING"))
        store.writeActive(record(phase = "SWAPPING"))
        assertEquals("SWAPPING", store.readActive()?.phase)
        assertTrue("必须始终只有一个 active journal", store.dir.listFiles().orEmpty().count { it.name.endsWith(".json") } <= 2)
    }

    @Test
    fun `journal目录被文件占用时写入抛JournalWriteException`() {
        val blocked = File(root, "blocked-${UUID.randomUUID()}")
        blocked.parentFile.mkdirs()
        // 把「journal 目录」这个位置先占成一个普通文件
        File(blocked, RestoreJournalStore.DIRECTORY_NAME).apply { parentFile.mkdirs() }.writeText("occupied")
        val broken = RestoreJournalStore(blocked)

        val error = runCatching { broken.writeActive(record()) }.exceptionOrNull()
        assertTrue("必须抛 JournalWriteException，实际 $error", error is JournalWriteException)
        assertFalse("写失败时不得留下半截 active.json", broken.activeFile().isFile)
    }

    @Test
    fun `损坏的active_json被判定为不可信`() {
        store.dir.mkdirs()
        store.activeFile().writeText("{ 这不是 json", Charsets.UTF_8)
        val error = runCatching { store.readActive() }.exceptionOrNull()
        assertTrue("截断/损坏的 journal 必须当场暴露，实际 $error", error is JournalWriteException)
    }

    @Test
    fun `clearActive删除文件且可重复调用`() {
        store.writeActive(record())
        assertTrue(store.hasActive())
        store.clearActive()
        assertFalse(store.hasActive())
        assertNull(store.readActive())
        store.clearActive() // 幂等
    }

    @Test
    fun `last_committed只保留最近一次已提交`() {
        store.writeCommitted(
            RestoreJournalHistory(
                id = "a",
                outcome = RestoreJournalHistory.OUTCOME_COMMITTED,
                generation = 3,
                mediaGeneration = 3,
                atUtcMillis = 10,
            ),
        )
        store.writeCommitted(
            RestoreJournalHistory(
                id = "b",
                outcome = RestoreJournalHistory.OUTCOME_COMMITTED,
                generation = 4,
                mediaGeneration = 4,
                atUtcMillis = 20,
            ),
        )
        val history = store.readCommitted()
        assertNotNull(history)
        assertEquals("b", history!!.id)
        assertEquals(4L, history.generation)
        assertEquals(RestoreJournalHistory.OUTCOME_COMMITTED, history.outcome)
    }

    @Test
    fun `journal目录不在数据库目录也不在媒体目录`() {
        // 结构断言：R2-01 明确要求 journal 独立于被替换的两处
        val journalDir = store.dir.absolutePath.replace('\\', '/')
        assertFalse("journal 不得放在 databases/ 下", journalDir.contains("/databases/"))
        assertFalse("journal 不得放在 media/ 下", journalDir.contains("/media/"))
        assertTrue(journalDir.endsWith("/restore-journal"))
    }
}
