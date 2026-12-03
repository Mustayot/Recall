package com.mustayot.recall.data

import android.app.Application
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.core.time.MutableTimeProvider
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

/** Robolectric + Room3 基础设施冒烟：库文件可建、DAO 可写、仓储能跑通一次评分。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class InfrastructureSmokeTest {

    private lateinit var dbt: TestDatabase
    private lateinit var db: RecallDatabase
    private lateinit var time: MutableTimeProvider

    private val t0: Long = ZonedDateTime.of(2026, 3, 10, 9, 0, 0, 0, ZoneId.of("Asia/Shanghai"))
        .toInstant().toEpochMilli()

    @Before
    fun setUp() {
        dbt = TestDatabase.create()
        db = dbt.db
        time = MutableTimeProvider(t0)
    }

    @After
    fun tearDown() {
        dbt.closeAndDelete()
    }

    @Test
    fun `数据库可写并读回`() = runBlocking {
        val catalog = CatalogRepository(db, time)
        val senseId = catalog.createSense(
            SenseDraft(word = "apple", pos = PartOfSpeech.NOUN, meaningZh = "苹果", ipaUs = "/ˈæp.əl/"),
        )
        assertEquals(1, catalog.countVisibleSenses())
        assertEquals(3, catalog.senseCards(senseId).size)
    }

    @Test
    fun `正式会话能建队列并写入一次评分`() = runBlocking {
        val settings = SettingsRepository(db, time, systemZoneProvider = { ZoneId.of("Asia/Shanghai") })
        val catalog = CatalogRepository(db, time)
        val study = StudyRepository(db, settings, time)
        val deck = catalog.createDeck("冒烟")
        val senseId = catalog.createSense(
            SenseDraft(word = "pear", pos = PartOfSpeech.NOUN, meaningZh = "梨", ipaUs = "/peə/"),
            setOf(deck.id),
        )
        val start = study.startSession(com.mustayot.recall.core.domain.StudyMode.FORMAL, setOf(deck.id))
        val first = start.presentation
        assertTrue("会话应给出第一张卡", first != null)
        val revealed = study.reveal(start.sessionId, first!!.sessionVersion)!!
        val result = study.rate(
            sessionId = start.sessionId,
            presentationId = revealed.presentationId,
            cardId = revealed.cardId,
            rating = Rating.GOOD,
            expectedVersion = revealed.sessionVersion,
        )
        assertTrue("首次评分应成功: $result", result is RateResult.Applied)
        assertEquals(1, db.reviewEventDao().count())
        assertEquals(1, db.ledgerDao().count())
        assertEquals(senseId, db.ledgerDao().all().single().senseId)
    }
}
