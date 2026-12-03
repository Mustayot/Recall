package com.mustayot.recall.pronunciation

import com.mustayot.recall.pronunciation.net.AudioTooLargeException
import com.mustayot.recall.pronunciation.net.HttpFetcher
import com.mustayot.recall.pronunciation.net.HttpFetcherConfig
import com.mustayot.recall.pronunciation.net.HttpPolicyViolationException
import com.mustayot.recall.pronunciation.net.HttpStatusException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

/**
 * R1-A 第 3 节网络策略的逐条覆盖：https-only、重定向白名单、8 MiB 上限、404、429 + Retry-After、
 * 超时、请求合并、同主机限流。
 *
 * 全部用 [ScriptedHttpEngine] 驱动，不发真网络请求（真实网络在
 * [AudioCoverageRealNetworkTest] 里单独跑）。
 */
class HttpFetcherTest {

    private val sleeps = mutableListOf<Long>()

    private fun fetcher(
        engine: ScriptedHttpEngine,
        config: HttpFetcherConfig = HttpFetcherConfig(maxAttempts = 3, baseBackoffMs = 100, minHostIntervalMs = 0),
        clock: () -> Long = { 0L },
    ): HttpFetcher = HttpFetcher(
        engine = engine,
        allowedHosts = setOf("commons.wikimedia.org", "upload.wikimedia.org"),
        config = config,
        clock = clock,
        sleeper = { ms -> sleeps += ms },
        random = Random(7),
    )

    private val commons = "https://commons.wikimedia.org/w/api.php?action=query"
    private val upload = "https://upload.wikimedia.org/wikipedia/commons/5/50/En-us-read.ogg"

    @Test
    fun `http链接一律拒绝且不发起任何请求`() {
        val engine = ScriptedHttpEngine()
        val fetcher = fetcher(engine)
        try {
            runBlocking { fetcher.fetchBytes("http://commons.wikimedia.org/w/api.php") }
            fail("http 必须被拒绝")
        } catch (e: HttpPolicyViolationException) {
            assertTrue("原因要说明只允许 https", e.message!!.contains("https"))
        }
        assertTrue("不应该真的发出请求", engine.requests.isEmpty())
    }

    @Test
    fun `白名单外主机拒绝`() {
        val engine = ScriptedHttpEngine()
        val fetcher = fetcher(engine)
        try {
            runBlocking { fetcher.fetchBytes("https://evil.example.com/audio.ogg") }
            fail("白名单外主机必须被拒绝")
        } catch (e: HttpPolicyViolationException) {
            assertTrue(e.message!!.contains("白名单"))
        }
        assertTrue(engine.requests.isEmpty())
    }

    @Test
    fun `重定向到http被拒绝`() {
        val engine = ScriptedHttpEngine()
        engine.always(commons, ScriptedHttpEngine.ScriptedResponse(302).withHeader("Location", "http://upload.wikimedia.org/x.ogg"))
        try {
            runBlocking { fetcher(engine).fetchBytes(commons) }
            fail("重定向到 http 必须被拒绝")
        } catch (e: HttpPolicyViolationException) {
            assertTrue(e.message!!.contains("https"))
        }
        assertEquals("只应请求原始 URL，不能先去请求 http", 1, engine.requests.size)
    }

    @Test
    fun `重定向到未知主机被拒绝`() {
        val engine = ScriptedHttpEngine()
        engine.always(commons, ScriptedHttpEngine.ScriptedResponse(301).withHeader("Location", "https://tracker.example.com/x.ogg"))
        try {
            runBlocking { fetcher(engine).fetchBytes(commons) }
            fail("重定向到未知主机必须被拒绝")
        } catch (e: HttpPolicyViolationException) {
            assertTrue(e.message!!.contains("白名单"))
        }
        assertEquals(1, engine.requests.size)
    }

    @Test
    fun `超过3跳重定向被拒绝`() {
        val engine = ScriptedHttpEngine()
        engine.always(commons, ScriptedHttpEngine.ScriptedResponse(302).withHeader("Location", commons))
        try {
            runBlocking { fetcher(engine).fetchBytes(commons) }
            fail("自循环重定向必须被拒绝")
        } catch (e: HttpPolicyViolationException) {
            assertTrue("原因要提到跳数上限", e.message!!.contains("跳"))
        }
        assertTrue("最多 4 次请求（1 次原始 + 3 跳）", engine.requests.size <= 4)
    }

    @Test
    fun `相对Location按当前URL解析后跟随`() {
        val engine = ScriptedHttpEngine()
        engine.always(commons, ScriptedHttpEngine.ScriptedResponse(302).withHeader("Location", "/wiki/File:x.ogg"))
        val target = "https://commons.wikimedia.org/wiki/File:x.ogg"
        engine.always(target, ScriptedHttpEngine.ScriptedResponse(200, body = "ok".toByteArray()))
        val result = runBlocking { fetcher(engine).fetchBytes(commons) }
        assertEquals(target, result.finalUrl)
        assertEquals("ok", result.bytes.decodeToString())
        assertEquals(2, engine.requests.size)
    }

    @Test
    fun `声明大小超过8MiB时在读body前就拒绝`() {
        val engine = ScriptedHttpEngine()
        engine.always(
            upload,
            ScriptedHttpEngine.ScriptedResponse(200, body = ByteArray(16))
                .withHeader("Content-Length", (9L * 1024 * 1024).toString()),
        )
        try {
            runBlocking { fetcher(engine).fetchBytes(upload) }
            fail("超过 8 MiB 必须拒绝")
        } catch (e: AudioTooLargeException) {
            assertTrue(e.message!!.contains("上限"))
        }
        assertEquals("不许打开 body 流", 0, engine.streamsOpened)
    }

    @Test
    fun `分块传输超限时边读边抛`() {
        val engine = ScriptedHttpEngine()
        engine.always(upload, ScriptedHttpEngine.ScriptedResponse(200, body = ByteArray(4096) { 7 }))
        val config = HttpFetcherConfig(maxBytes = 1024, maxAttempts = 1)
        try {
            runBlocking { fetcher(engine, config).fetchBytes(upload) }
            fail("流式读取超限必须立即抛")
        } catch (e: AudioTooLargeException) {
            assertTrue(e.message!!.contains("上限"))
        }
        assertEquals("超限不是可重试错误，只请求一次", 1, engine.requests.size)
    }

    @Test
    fun `404立即失败且不重试`() {
        val engine = ScriptedHttpEngine()
        engine.always(commons, ScriptedHttpEngine.ScriptedResponse(404))
        try {
            runBlocking { fetcher(engine).fetchBytes(commons) }
            fail("404 必须失败")
        } catch (e: HttpStatusException) {
            assertEquals(404, e.statusCode)
        }
        assertEquals("404 不该重试", 1, engine.requests.size)
        assertTrue("404 不该退避等待", sleeps.isEmpty())
    }

    @Test
    fun `429遵守RetryAfter并重试`() {
        val engine = ScriptedHttpEngine()
        engine.enqueue(
            commons,
            ScriptedHttpEngine.ScriptedResponse(429).withHeader("Retry-After", "2"),
            ScriptedHttpEngine.ScriptedResponse(200, body = "pdf".toByteArray()),
        )
        val result = runBlocking { fetcher(engine).fetchBytes(commons) }
        assertEquals("pdf", result.bytes.decodeToString())
        assertEquals(2, result.attempts)
        assertTrue("必须按 Retry-After 睡 2000ms，实际：$sleeps", sleeps.contains(2000L))
    }

    @Test
    fun `503指数退避重试到上限后失败`() {
        val engine = ScriptedHttpEngine()
        engine.always(commons, ScriptedHttpEngine.ScriptedResponse(503))
        try {
            runBlocking { fetcher(engine).fetchBytes(commons) }
            fail("503 三次仍失败必须抛")
        } catch (e: HttpStatusException) {
            assertEquals(503, e.statusCode)
        }
        assertEquals("最多 3 次尝试", 3, engine.requests.size)
        assertEquals("两次退避", 2, sleeps.size)
        assertTrue("退避要有基础间隔，实际：$sleeps", sleeps.all { it >= 100L })
        assertTrue("退避要递增（含抖动也不小于前一次的基准）", sleeps[1] >= 200L)
    }

    @Test
    fun `超时重试后给出具体超时原因`() {
        val engine = ScriptedHttpEngine()
        engine.always(upload, ScriptedHttpEngine.timeout())
        try {
            runBlocking { fetcher(engine).fetchBytes(upload) }
            fail("一直超时必须失败")
        } catch (e: IOException) {
            assertTrue("原因必须写明超时：${e.message}", e.message!!.contains("超时"))
        }
        assertEquals(3, engine.requests.size)
    }

    @Test
    fun `同URL并发请求合并成一次`() {
        val engine = ScriptedHttpEngine()
        engine.always(commons, ScriptedHttpEngine.ScriptedResponse(200, body = "shared".toByteArray()))
        // 第一次 execute 阻塞 300ms，给跟随者留出注册窗口（否则单线程下根本不会并发）
        engine.blockFirstExecuteMs = 300
        val fetcher = fetcher(engine)
        val results = runBlocking {
            val first = async(Dispatchers.Default) { fetcher.fetchBytes(commons) }
            Thread.sleep(80)
            val second = async(Dispatchers.Default) { fetcher.fetchBytes(commons) }
            listOf(first.await(), second.await())
        }
        assertEquals("同一 URL 只允许一次真实请求", 1, engine.requests.size)
        assertTrue(results.all { it.bytes.decodeToString() == "shared" })
        assertTrue("至少有一个是被合并的", results.any { it.deduped })
    }

    @Test
    fun `同一主机两次请求间隔不小于200ms`() {
        val engine = ScriptedHttpEngine()
        engine.always(commons, ScriptedHttpEngine.ScriptedResponse(200, body = "x".toByteArray()))
        // 假时钟不前进：第二次请求必须主动等满最小间隔
        val fetcher = fetcher(
            engine,
            config = HttpFetcherConfig(maxAttempts = 3, baseBackoffMs = 100, minHostIntervalMs = 200),
            clock = { 0L },
        )
        runBlocking {
            fetcher.fetchBytes(commons)
            fetcher.fetchBytes(commons)
        }
        assertTrue("必须等到最小间隔，实际：$sleeps", sleeps.any { it >= 200L })
    }

    @Test
    fun `请求携带User-Agent与联系方式`() {
        val engine = ScriptedHttpEngine()
        engine.always(commons, ScriptedHttpEngine.ScriptedResponse(200, body = "x".toByteArray()))
        runBlocking { fetcher(engine).fetchBytes(commons) }
        val ua = engine.requests.first().headers["User-Agent"].orEmpty()
        assertTrue("UA 要带应用名：$ua", ua.contains("Recall"))
        assertTrue("UA 要带联系方式（Wikimedia 政策）：$ua", ua.contains("contact") || ua.contains("@"))
    }

    @Test
    fun `重定向到http的中间跳即使最后是https也拒绝`() {
        val engine = ScriptedHttpEngine()
        engine.always(commons, ScriptedHttpEngine.ScriptedResponse(307).withHeader("Location", "http://upload.wikimedia.org/a.ogg"))
        engine.always(upload, ScriptedHttpEngine.ScriptedResponse(200, body = "x".toByteArray()))
        try {
            runBlocking { fetcher(engine).fetchBytes(commons) }
            fail("中间跳是 http 也必须拒绝")
        } catch (e: HttpPolicyViolationException) {
            assertFalse("不能悄悄请求到 upload 主机", engine.requests.any { it.url == upload })
        }
    }
}
