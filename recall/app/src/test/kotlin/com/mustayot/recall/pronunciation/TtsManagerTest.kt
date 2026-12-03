package com.mustayot.recall.pronunciation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * R08 的 TTS 严格校验（Robolectric 环境，引擎用 [FakeTtsEngine] 注入）。
 *
 * 覆盖：逐个 voice 回读校验、`setVoice` 成功但回读不一致必须判不可用、备用 voice 必须都验、
 * 回调 id 不匹配忽略、超时、`onError(-6)` 离线原因、并发播放串行化、refresh 检测 voice 消失、初始化失败。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class TtsManagerTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.manager(
        fake: FakeTtsEngine,
        synthTimeoutMs: Long = 5_000L,
        cancelGraceMs: Long = 0L,
    ): TtsManager = TtsManager(
        engineFactory = { fake },
        clock = { 0L },
        initTimeoutMs = 1_000L,
        synthTimeoutMs = synthTimeoutMs,
        cancelGraceMs = cancelGraceMs,
    )

    @Test
    fun `setVoice成功但回读不一致的voice判不可用并继续验证备用voice`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val bad = FakeTtsEngine.usVoice("en-us-bad", quality = 500)
        val good = FakeTtsEngine.usVoice("en-us-good", quality = 400)
        val fake = FakeTtsEngine(voicesList = listOf(bad, good)).apply {
            readBack = { name -> if (name == "en-us-bad") FakeTtsEngine.usVoice("en-us-engine-default") else good }
        }
        val manager = manager(fake)

        val availability = manager.availability()
        assertTrue("备用 voice 应顶上：$availability", availability is TtsManager.Availability.Ready)
        assertEquals("en-us-good", (availability as TtsManager.Availability.Ready).voice.name)

        val verdicts = manager.voiceVerdicts()
        assertEquals("两个候选都必须被逐个验证", 2, verdicts.size)
        val badVerdict = verdicts.first { it.snapshot.name == "en-us-bad" }
        assertFalse(badVerdict.verified)
        assertTrue(
            "必须写明回读不一致：${badVerdict.failureReason}",
            badVerdict.failureReason!!.contains("回读不一致"),
        )
        assertEquals("en-us-engine-default", badVerdict.readBackName)
        assertTrue(verdicts.first { it.snapshot.name == "en-us-good" }.verified)
    }

    @Test
    fun `所有voice回读都不一致时整体不可用`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fake = FakeTtsEngine(
            voicesList = listOf(
                FakeTtsEngine.usVoice("en-us-a", quality = 500),
                FakeTtsEngine.usVoice("en-us-b", quality = 400),
            ),
        ).apply {
            readBack = { FakeTtsEngine.usVoice("en-us-something-else") }
        }
        val manager = manager(fake)
        val availability = manager.availability()
        assertTrue(availability is TtsManager.Availability.NoOfflineUsVoice)
        assertEquals("两个都得验过并判掉", 2, manager.voiceVerdicts().size)
        assertTrue(manager.voiceVerdicts().none { it.verified })
        assertNull("没有验证通过的 voice 时，事实查询必须拿到 null", manager.verifiedVoice())
    }

    @Test
    fun `非enUS的voice不参与候选`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fake = FakeTtsEngine(
            voicesList = listOf(FakeTtsEngine.gbVoice(), FakeTtsEngine.usVoice("en-us-only")),
        )
        val manager = manager(fake)
        assertTrue(manager.availability() is TtsManager.Availability.Ready)
        assertEquals("只允许 setVoice 到 en-US 候选", listOf("en-us-only"), fake.setVoiceCalls)
        assertEquals(listOf("en-us-only"), manager.offlineUsVoices().map { it.name })
    }

    @Test
    fun `回调id不匹配必须忽略并最终超时`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fake = FakeTtsEngine().apply {
            speakBehaviour = { _ ->
                // 故意用别的 utterance id 回调：这是「假成功」的经典来源
                emitDone("some-other-player-utterance")
            }
        }
        val manager = manager(fake, synthTimeoutMs = 500L)
        val result = manager.speak("read")
        assertTrue("不能把别人的回调当自己的成功：$result", result is TtsManager.UtteranceResult.Failed)
        assertTrue((result as TtsManager.UtteranceResult.Failed).reason.contains("超时"))
    }

    @Test
    fun `id匹配的回调才算成功并报告实际voice`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fake = FakeTtsEngine().apply {
            speakBehaviour = { id -> emitDone(id) }
        }
        val manager = manager(fake)
        val result = manager.speak("read")
        assertTrue("应成功：$result", result is TtsManager.UtteranceResult.Spoken)
        assertEquals(
            "en-us-x-sfg#male_2",
            (result as TtsManager.UtteranceResult.Spoken).voiceName,
        )
        assertEquals(1, fake.speakCalls.size)
    }

    @Test
    fun `网络类错误码给出可读的离线原因`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fake = FakeTtsEngine().apply {
            speakBehaviour = { id -> emitError(id, -6) }
        }
        val manager = manager(fake)
        val result = manager.speak("read")
        assertTrue(result is TtsManager.UtteranceResult.Failed)
        assertTrue(
            "要说明是网络问题：${(result as TtsManager.UtteranceResult.Failed).reason}",
            result.reason.contains("网络"),
        )
        assertEquals(
            "网络超时要能和普通网络失败区分开",
            "网络超时（ERROR_NETWORK_TIMEOUT）",
            TtsManager.describeError(-7, null),
        )
    }

    @Test
    fun `并发播放串行化_新请求取消旧请求`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fake = FakeTtsEngine().apply {
            // 第一次不回调（模拟正在播），第二次立刻完成
            speakBehaviour = { id -> if (speakCalls.size >= 2) emitDone(id) }
        }
        val manager = manager(fake)

        val first = async { manager.speak("read") }
        // 只推进「当前时刻」的任务，别把虚拟时间推到合成超时
        runCurrent()
        assertEquals("第一次必须已经入队", 1, fake.speakCalls.size)

        val second = async { manager.speak("read again") }
        runCurrent()
        advanceUntilIdle()

        val firstResult = first.await()
        val secondResult = second.await()
        assertTrue("旧请求必须被判取消而不是成功：$firstResult", firstResult is TtsManager.UtteranceResult.Failed)
        assertTrue((firstResult as TtsManager.UtteranceResult.Failed).reason.contains("取消"))
        assertTrue("新请求应成功：$secondResult", secondResult is TtsManager.UtteranceResult.Spoken)
        assertEquals("一次只播一个：第二次前必须先 stop", 2, fake.speakCalls.size)
        assertTrue("必须调用过 stop", fake.stopCount >= 1)
    }

    @Test
    fun `refresh能发现voice消失`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fake = FakeTtsEngine()
        val manager = manager(fake)
        assertTrue(manager.availability() is TtsManager.Availability.Ready)
        assertEquals("en-us-x-sfg#male_2", manager.verifiedVoice()?.name)

        fake.voicesList = emptyList()
        val afterRefresh = manager.refresh()
        assertTrue("voice 消失必须反映到 availability：$afterRefresh", afterRefresh is TtsManager.Availability.NoOfflineUsVoice)
        assertNull("事实查询也必须拿到 null", manager.verifiedVoice())
    }

    @Test
    fun `初始化失败保留具体原因`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fake = FakeTtsEngine(initResult = TtsInitResult.Failure("设备上没有可用的 TTS 引擎"))
        val manager = manager(fake)
        val availability = manager.availability()
        assertTrue(availability is TtsManager.Availability.InitFailed)
        assertEquals("设备上没有可用的 TTS 引擎", (availability as TtsManager.Availability.InitFailed).reason)
        val spoken = manager.speak("read")
        assertTrue(spoken is TtsManager.UtteranceResult.Failed)
        assertTrue((spoken as TtsManager.UtteranceResult.Failed).reason.contains("TTS"))
        assertEquals("初始化失败就别再枚举 voice", 0, fake.setVoiceCalls.size)
    }

    @Test
    fun `切到指定voice后回读校验并记录实际生效voice`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fake = FakeTtsEngine(
            voicesList = listOf(
                FakeTtsEngine.usVoice("en-us-a", quality = 500),
                FakeTtsEngine.usVoice("en-us-b", quality = 300),
            ),
        )
        val manager = manager(fake)
        manager.availability()
        assertEquals("en-us-a", manager.verifiedVoice()?.name)

        val switched = manager.selectVoice("en-us-b")
        assertTrue(switched is TtsManager.Availability.Ready)
        assertEquals("en-us-b", (switched as TtsManager.Availability.Ready).voice.name)
        assertEquals("实际生效 voice 要跟着变", "en-us-b", manager.activeVoiceName())
    }
}
