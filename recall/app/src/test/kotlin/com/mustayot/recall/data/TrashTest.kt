package com.mustayot.recall.data

import android.app.Application
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 覆盖契约：§1（词义回收站、恢复、二次确认永久删除；永久删除必须清理关联历史及媒体引用）、
 * §14 P2-01（删除/恢复/永久删除）、P2-02（删除后不得残留在队列里）。
 *
 * 验证方式：真实 Room3 库；用 DAO 的聚合计数（SQL COUNT）证明软删只影响可见性、永久删除级联清空
 * cards / review_events / memory_states，并且被删词义不会进入正式队列。
 *
 * 已知局限：
 *  - 「二次确认」是 UI 层职责，数据层没有对应 API，本测试只验证数据层语义。
 *  - 媒体引用的清理只在 deleteSensePermanently 的返回值里体现，没有真实音轨时无法断言文件被删；
 *    这里只断言"无媒体时返回空列表"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TrashTest {

    private lateinit var dbt: TestDatabase
    private lateinit var db: RecallDatabase
    private lateinit var time: MutableTimeProvider
    private lateinit var settings: SettingsRepository
    private lateinit var catalog: CatalogRepository
    private lateinit var study: StudyRepository

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val t0: Long = ZonedDateTime.of(2026, 3, 10, 9, 0, 0, 0, zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        dbt = TestDatabase.create()
        db = dbt.db
        time = MutableTimeProvider(t0)
        settings = SettingsRepository(db, time, systemZoneProvider = { zone })
        catalog = CatalogRepository(db, time)
        study = StudyRepository(db, settings, time)
    }

    @After
    fun tearDown() {
        dbt.closeAndDelete()
    }

    private suspend fun seedRatedSense(): Pair<String, String> {
        val deck = catalog.createDeck("回收站库")
        val senseId = catalog.createSense(
            SenseDraft(word = "apple", pos = PartOfSpeech.NOUN, meaningZh = "苹果", ipaUs = "/ˈæp.əl/"),
            setOf(deck.id),
        )
        val session = study.startSession(StudyMode.FORMAL, setOf(deck.id))
        val first = session.presentation!!
        val revealed = study.reveal(session.sessionId, first.sessionVersion)!!
        val result = study.rate(
            sessionId = session.sessionId,
            presentationId = revealed.presentationId,
            cardId = revealed.cardId,
            rating = Rating.GOOD,
            expectedVersion = revealed.sessionVersion,
        )
        assertTrue("种子评分应成功，实际 $result", result is RateResult.Applied)
        return senseId to first.cardId
    }

    @Test
    fun `移入回收站后不可见并可恢复`() = runBlocking {
        val (senseId, _) = seedRatedSense()
        assertEquals(1, catalog.countVisibleSenses())

        catalog.moveSenseToTrash(senseId)
        assertEquals("回收站里应能看到该词义", 1, catalog.trashSenses().size)
        assertEquals("可见词义数应减少", 0, catalog.countVisibleSenses())
        assertTrue(
            "回收站里的词义详情必须带 deletedAt 标记",
            catalog.senseView(senseId)?.sense?.deletedAtUtcMillis != null,
        )
        assertEquals("软删除不得删除卡片", 3, db.cardDao().count())
        assertEquals("软删除不得删除复习历史", 1, db.reviewEventDao().count())

        catalog.restoreSense(senseId)
        assertEquals("恢复后应重新可见", 1, catalog.countVisibleSenses())
        assertEquals("回收站应清空", 0, catalog.trashSenses().size)
    }

    @Test
    fun `回收站中的词义不进入正式队列`() = runBlocking {
        val (senseId, _) = seedRatedSense()
        catalog.moveSenseToTrash(senseId)

        val session = study.startSession(StudyMode.FORMAL, emptySet())
        assertNull("回收站里的词义不得进入队列", session.presentation)
        assertEquals(0, session.queueSize)
    }

    @Test
    fun `永久删除级联清空卡片与复习历史`() = runBlocking {
        val (senseId, cardId) = seedRatedSense()
        assertEquals(1, db.reviewEventDao().count())
        assertEquals(1, db.memoryStateDao().count())
        assertEquals(3, db.cardDao().count())

        catalog.moveSenseToTrash(senseId)
        val orphanMedia = catalog.deleteSensePermanently(senseId)

        assertEquals("没有媒体时应返回空列表", 0, orphanMedia.size)
        assertEquals("词义行必须被删除", 0, db.senseDao().countAll())
        assertEquals("卡片必须被级联删除", 0, db.cardDao().count())
        assertEquals("复习事件必须被级联删除", 0, db.reviewEventDao().count())
        assertEquals("记忆状态必须被级联删除", 0, db.memoryStateDao().count())
        assertEquals("回收站应为空", 0, catalog.trashSenses().size)
        assertNull("卡片确实不存在了", db.cardDao().byId(cardId))
        assertEquals("可见词义为 0", 0, catalog.countVisibleSenses())
    }

    @Test
    fun `永久删除必须同时清理每日账本`() = runBlocking {
        val (senseId, _) = seedRatedSense()
        assertEquals("种子数据必须写了账本", 1, db.ledgerDao().count())

        catalog.moveSenseToTrash(senseId)
        catalog.deleteSensePermanently(senseId)

        val staleLedger = db.ledgerDao().all().count { it.senseId == senseId }
        val staleSibling = db.siblingDao().all().size
        println("AFTER_PERMANENT_DELETE stale_ledger=$staleLedger stale_sibling_rows=$staleSibling")
        assertEquals(
            "永久删除后该词义的每日账本必须被清理，否则会永久占用当日新词配额",
            0,
            staleLedger,
        )
    }

    @Test
    fun `暂停卡片后队列不再给出该卡`() = runBlocking {
        val (senseId, _) = seedRatedSense()
        val enCard = catalog.senseCards(senseId).first { it.direction == "en_to_zh" }
        catalog.pauseCard(enCard.id, true)
        time.set(t0 + 24L * 3_600_000L)

        val session = study.startSession(StudyMode.FORMAL, emptySet())
        assertTrue(
            "暂停的卡不得出现在队列首卡",
            session.presentation?.cardId != enCard.id,
        )
        catalog.pauseCard(enCard.id, false)
        val resumed = study.startSession(StudyMode.FORMAL, emptySet())
        assertTrue(
            "恢复后该卡重新可用（可能不是首卡，但不能为空队列）",
            resumed.queueSize >= 1,
        )
    }
}
