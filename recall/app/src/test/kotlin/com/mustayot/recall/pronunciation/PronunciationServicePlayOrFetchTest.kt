package com.mustayot.recall.pronunciation

import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.AudioDownloadTaskEntity
import com.mustayot.recall.data.db.DeckEntity
import com.mustayot.recall.data.db.DeckMembershipEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SenseEntity
import com.mustayot.recall.data.db.SensePronunciationEntity
import com.mustayot.recall.pronunciation.cache.AudioCacheRepository
import com.mustayot.recall.pronunciation.cache.AudioFetchOutcome
import com.mustayot.recall.pronunciation.media.UnavailableAudioDecoder
import com.mustayot.recall.pronunciation.net.HttpFetcher
import com.mustayot.recall.pronunciation.net.HttpFetcherConfig
import com.mustayot.recall.pronunciation.remote.AccentTag
import com.mustayot.recall.pronunciation.remote.AudioCandidate
import com.mustayot.recall.pronunciation.remote.AudioQuery
import com.mustayot.recall.pronunciation.remote.AudioSourceDiscovery
import com.mustayot.recall.pronunciation.service.DbPronunciationFactsProvider
import com.mustayot.recall.pronunciation.service.PlaybackOutcome
import com.mustayot.recall.pronunciation.service.PronunciationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.UUID
import kotlin.random.Random

/**
 * R2-02 / R2-05 发音服务回归：缓存优先 → 自动获取 → 播放「返回的那一份 asset」→ TTS 兜底；
 * 并发单飞、迟到回调丢弃、assetId 一致性。
 */
@RunWith(RobolectricTestRunner::class)
class PronunciationServicePlayOrFetchTest {

    private lateinit var db: RecallDatabase
    private lateinit var mediaStore: MediaStore
    private lateinit var rootDir: File
    private lateinit var dbName: String
    private lateinit var engine: ScriptedHttpEngine
    private lateinit var fetcher: HttpFetcher

    private val urlA = "https://upload.wikimedia.org/wikipedia/commons/5/50/En-us-read.ogg"

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        dbName = "audio-play-test-${UUID.randomUUID()}.db"
        db = RecallDatabase.build(context, dbName)
        rootDir = File(context.filesDir, "audio-play-${UUID.randomUUID()}").also { it.mkdirs() }
        mediaStore = MediaStore(rootDir, db, TimeProvider { FIXED_NOW })
        engine = ScriptedHttpEngine()
        fetcher = HttpFetcher(
            engine = engine,
            allowedHosts = HttpFetcher.DEFAULT_ALLOWED_HOSTS,
            config = HttpFetcherConfig(maxAttempts = 2, baseBackoffMs = 1, minHostIntervalMs = 0),
            clock = { FIXED_NOW },
            sleeper = { },
            random = Random(5),
        )
    }

    @After
    fun tearDown() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase(dbName)
        rootDir.deleteRecursively()
    }

    // ── 夹具 ──

    private data class Seeded(val lexemeId: String, val senseId: String, val pronunciationId: String)

    private suspend fun seed(word: String, ipaUs: String = "/riːd/", spokenForm: String = word): Seeded {
        val lexemeId = UUID.randomUUID().toString()
        db.lexemeDao().insert(LexemeEntity(lexemeId, word, word.lowercase(), "word", FIXED_NOW, FIXED_NOW))
        val senseId = UUID.randomUUID().toString()
        db.senseDao().insert(
            SenseEntity(
                id = senseId,
                lexemeId = lexemeId,
                pos = "verb",
                meaningZh = "测试释义",
                createdAtUtcMillis = FIXED_NOW,
                updatedAtUtcMillis = FIXED_NOW,
            ),
        )
        val pid = UUID.randomUUID().toString()
        db.pronunciationDao().insert(
            PronunciationEntity(
                id = pid,
                lexemeId = lexemeId,
                ipaUs = ipaUs,
                dialect = "en-US",
                spokenForm = spokenForm,
                verificationStatus = "source_checked",
            ),
        )
        db.pronunciationDao().linkSense(SensePronunciationEntity(senseId, pid, isDefault = true))
        return Seeded(lexemeId, senseId, pid)
    }

    /** 异音同形词：同一个词条挂两个读音，触发 policy 的歧义分支。 */
    private suspend fun seedAmbiguous(word: String): Seeded {
        val lexemeId = UUID.randomUUID().toString()
        db.lexemeDao().insert(LexemeEntity(lexemeId, word, word.lowercase(), "word", FIXED_NOW, FIXED_NOW))
        val senseId = UUID.randomUUID().toString()
        db.senseDao().insert(
            SenseEntity(
                id = senseId,
                lexemeId = lexemeId,
                pos = "verb",
                meaningZh = "测试释义",
                createdAtUtcMillis = FIXED_NOW,
                updatedAtUtcMillis = FIXED_NOW,
            ),
        )
        val pid = UUID.randomUUID().toString()
        db.pronunciationDao().insert(
            PronunciationEntity(
                id = pid,
                lexemeId = lexemeId,
                ipaUs = "/riːd/",
                dialect = "en-US",
                spokenForm = "read",
                verificationStatus = "source_checked",
            ),
        )
        db.pronunciationDao().linkSense(SensePronunciationEntity(senseId, pid, isDefault = true))
        val pid2 = UUID.randomUUID().toString()
        db.pronunciationDao().insert(
            PronunciationEntity(
                id = pid2,
                lexemeId = lexemeId,
                ipaUs = "/red/",
                dialect = "en-US",
                spokenForm = "read past",
                verificationStatus = "source_checked",
            ),
        )
        db.pronunciationDao().linkSense(SensePronunciationEntity(senseId, pid2, isDefault = false))
        return Seeded(lexemeId, senseId, pid)
    }

    private suspend fun insertTask(pronunciationId: String, word: String, state: String) {
        db.audioDao().upsertTask(
            AudioDownloadTaskEntity(
                id = UUID.randomUUID().toString(),
                pronunciationId = pronunciationId,
                word = word,
                state = state,
                attempts = 0,
                createdAtUtcMillis = FIXED_NOW,
                updatedAtUtcMillis = FIXED_NOW,
            ),
        )
    }

    private fun candidate(url: String, spokenForm: String) = AudioCandidate(
        url = url,
        spokenForm = spokenForm,
        accent = AccentTag.EN_US,
        author = "Dvortygirl",
        license = "CC BY-SA 3.0",
        licenseUrl = "https://creativecommons.org/licenses/by-sa/3.0",
        sourcePage = "https://commons.wikimedia.org/wiki/File:${url.substringAfterLast('/')}",
        apiSource = "commons",
        mime = "audio/ogg",
        bytes = 20_000,
        accentEvidence = "文件名命中美式标记 en-us",
        accentConfidence = 2,
        readingEvidence = "文件名解析",
        readingConfidence = 2,
    )

    private class FixedSource(
        override val apiSource: String = "commons",
        private val provider: (AudioQuery) -> List<AudioCandidate>,
    ) : AudioSourceDiscovery {
        override suspend fun discover(query: AudioQuery): List<AudioCandidate> = provider(query)
    }

    private fun buildCache(
        source: AudioSourceDiscovery,
        resumeBatchSize: Int = 100,
    ): AudioCacheRepository = AudioCacheRepository(
        db = db,
        mediaStore = mediaStore,
        fetcher = fetcher,
        sources = listOf(source),
        decoder = UnavailableAudioDecoder,
        nowUtcMillis = { FIXED_NOW },
        maxBytes = 8L * 1024 * 1024,
        resumeBatchSize = resumeBatchSize,
    )

    private fun service(
        cache: AudioCacheRepository,
        playback: AudioPlaybackEngine,
        ttsVoice: TtsManager.VoiceInfo? = null,
    ): PronunciationService {
        val facts = DbPronunciationFactsProvider(db, mediaStore) { ttsVoice }
        return PronunciationService(
            db = db,
            mediaStore = mediaStore,
            factsProvider = facts,
            cache = cache,
            player = playback,
            tts = TtsManager({ FakeTtsEngine() }, { FIXED_NOW }),
        )
    }

    private class FakePlaybackEngine : AudioPlaybackEngine {
        val playedFiles = mutableListOf<String>()
        val spokenTexts = mutableListOf<String>()
        var fileResult: (String) -> AudioPlayer.PlaybackResult =
            { path -> AudioPlayer.PlaybackResult.RecordingPlayed(path) }
        var speakResult: (String) -> AudioPlayer.PlaybackResult =
            { _ -> AudioPlayer.PlaybackResult.Unavailable("fake has no voice") }

        override suspend fun playFile(relativePath: String): AudioPlayer.PlaybackResult {
            playedFiles += relativePath
            return fileResult(relativePath)
        }

        override suspend fun speakWord(text: String): AudioPlayer.PlaybackResult {
            spokenTexts += text
            return speakResult(text)
        }
    }

    /** 第一次播放会被门闩挡住，后续播放直接通过；用来精确复现并发窗口。 */
    private class GatedPlaybackEngine : AudioPlaybackEngine {
        val playedFiles = mutableListOf<String>()
        val firstPlayStarted = CompletableDeferred<Unit>()
        private val releaseFirst = CompletableDeferred<Unit>()
        private var gated = true

        override suspend fun playFile(relativePath: String): AudioPlayer.PlaybackResult {
            playedFiles += relativePath
            if (gated) {
                gated = false
                firstPlayStarted.complete(Unit)
                releaseFirst.await()
            }
            return AudioPlayer.PlaybackResult.RecordingPlayed(relativePath)
        }

        fun releaseFirstPlay() {
            releaseFirst.complete(Unit)
        }

        override suspend fun speakWord(text: String): AudioPlayer.PlaybackResult =
            AudioPlayer.PlaybackResult.Unavailable("gated engine has no voice")
    }

    /** 下载源阻塞在 discover，用来稳定复现「批量下载还在进行时取消」。 */
    private class GateSource : AudioSourceDiscovery {
        override val apiSource: String = "commons"
        val started = CompletableDeferred<Unit>()
        private val release = CompletableDeferred<Unit>()

        override suspend fun discover(query: AudioQuery): List<AudioCandidate> {
            started.complete(Unit)
            release.await()
            return emptyList()
        }
    }

    /** 按需门闩：每次 discover 消费一个门闩；没有门闩就正常返回候选（F5 取消/恢复用）。 */
    private class QueuedGateSource : AudioSourceDiscovery {
        override val apiSource: String = "commons"
        val started = CompletableDeferred<Unit>()
        private val gates = ArrayDeque<CompletableDeferred<Unit>>()

        fun enqueueGate(): CompletableDeferred<Unit> {
            val gate = CompletableDeferred<Unit>()
            gates.addLast(gate)
            return gate
        }

        override suspend fun discover(query: AudioQuery): List<AudioCandidate> {
            if (!started.isCompleted) started.complete(Unit)
            gates.removeFirstOrNull()?.await()
            return listOf(
                AudioCandidate(
                    url = "https://upload.wikimedia.org/wikipedia/commons/5/50/En-us-read.ogg",
                    spokenForm = query.spokenForm,
                    accent = AccentTag.EN_US,
                    author = "Dvortygirl",
                    license = "CC BY-SA 3.0",
                    licenseUrl = "https://creativecommons.org/licenses/by-sa/3.0",
                    sourcePage = "https://commons.wikimedia.org/wiki/File:En-us-read.ogg",
                    apiSource = "commons",
                    mime = "audio/ogg",
                    bytes = 20_000,
                    accentEvidence = "文件名命中美式标记 en-us",
                    accentConfidence = 2,
                    readingEvidence = "文件名解析",
                    readingConfidence = 2,
                ),
            )
        }
    }

    // ── R2-02 / R2-05 用例 ──

    @Test
    fun `缓存命中时返回PlayingCache且零网络请求`() = runBlocking {
        val seeded = seed("read")
        val pid = seeded.pronunciationId
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })
        val downloaded = cache.ensureAudio(pid) as AudioFetchOutcome.Cached
        val playback = FakePlaybackEngine()
        val svc = service(cache, playback)

        val requestsBefore = engine.requests.size
        val outcome = svc.playOrFetch(pid)

        assertTrue("应命中缓存：$outcome", outcome is PlaybackOutcome.PlayingCache)
        assertEquals(downloaded.assetId, (outcome as PlaybackOutcome.PlayingCache).assetId)
        assertEquals(downloaded.relativePath, outcome.relativePath)
        assertEquals("不该发任何网络请求", requestsBefore, engine.requests.size)
        assertEquals("播放的就是缓存那份文件", listOf(downloaded.relativePath), playback.playedFiles)
    }

    @Test
    fun `缓存缺失时自动下载并播放返回的同一assetId`() = runBlocking {
        val seeded = seed("read")
        val pid = seeded.pronunciationId
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })
        val playback = FakePlaybackEngine()
        val svc = service(cache, playback)

        val outcome = svc.playOrFetch(pid, "p1")

        assertTrue("应自动下载并播放：$outcome", outcome is PlaybackOutcome.PlayingRecording)
        val played = outcome as PlaybackOutcome.PlayingRecording
        val linked = db.audioDao().mediaLinksFor(pid).single()
        assertEquals("播放的 assetId 必须是入库绑定的那一条", linked.mediaAssetId, played.assetId)
        assertEquals("relativePath 必须与资产一致", db.audioDao().mediaById(played.assetId)!!.relativePath, played.relativePath)
        assertEquals("播放的就是下载返回的 relativePath，不许重查默认媒体", listOf(played.relativePath), playback.playedFiles)
        assertEquals(1, engine.requests.size)
    }

    @Test
    fun `下载失败且无TTS时返回Unavailable`() = runBlocking {
        val seeded = seed("read")
        val cache = buildCache(FixedSource { emptyList() })
        val svc = service(cache, FakePlaybackEngine(), ttsVoice = null)

        val outcome = svc.playOrFetch(seeded.pronunciationId)

        assertTrue(outcome is PlaybackOutcome.Unavailable)
        assertTrue((outcome as PlaybackOutcome.Unavailable).reason.isNotBlank())
    }

    @Test
    fun `下载失败走已验证TTS兜底并返回合成标注`() = runBlocking {
        val seeded = seed("read")
        val cache = buildCache(FixedSource { emptyList() })
        val playback = FakePlaybackEngine().apply {
            speakResult = { _ -> AudioPlayer.PlaybackResult.TtsPlayed(US_VOICE.name) }
        }
        val svc = service(cache, playback, ttsVoice = US_VOICE)

        val outcome = svc.playOrFetch(seeded.pronunciationId)

        assertTrue("应退到 TTS：$outcome", outcome is PlaybackOutcome.PlayingFallbackTts)
        assertEquals(US_VOICE.name, (outcome as PlaybackOutcome.PlayingFallbackTts).voiceName)
        assertEquals(listOf("read"), playback.spokenTexts)
        assertTrue("TTS 兜底不许动录音播放路径", playback.playedFiles.isEmpty())
    }

    @Test
    fun `异音同形词拿不到录音时不允许TTS兜底`() = runBlocking {
        val seeded = seedAmbiguous("read")
        val cache = buildCache(FixedSource { emptyList() })
        val playback = FakePlaybackEngine().apply {
            speakResult = { _ -> AudioPlayer.PlaybackResult.TtsPlayed(US_VOICE.name) }
        }
        val svc = service(cache, playback, ttsVoice = US_VOICE)

        val outcome = svc.playOrFetch(seeded.pronunciationId)

        assertTrue("异音同形词禁止合成替代：$outcome", outcome is PlaybackOutcome.Unavailable)
        assertTrue("不许真的去合成", playback.spokenTexts.isEmpty())
    }

    @Test
    fun `二次点击命中缓存且零网络请求`() = runBlocking {
        val seeded = seed("read")
        val pid = seeded.pronunciationId
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })
        val playback = FakePlaybackEngine()
        val svc = service(cache, playback)

        val first = svc.playOrFetch(pid) as PlaybackOutcome.PlayingRecording
        val requestsAfterFirst = engine.requests.size
        val second = svc.playOrFetch(pid)

        assertTrue("二次点击必须命中缓存：$second", second is PlaybackOutcome.PlayingCache)
        assertEquals("同一条资产", first.assetId, (second as PlaybackOutcome.PlayingCache).assetId)
        assertEquals("零网络请求", requestsAfterFirst, engine.requests.size)
        assertEquals("两次点击各播一次，都是同一文件", 2, playback.playedFiles.size)
    }

    @Test
    fun `playAsset播放的就是传入的relativePath`() = runBlocking {
        val seeded = seed("read")
        val cache = buildCache(FixedSource { emptyList() })
        val playback = FakePlaybackEngine()
        val svc = service(cache, playback)

        val result = svc.playAsset("media/aa/bb.ogg", "p9")

        assertTrue(result is AudioPlayer.PlaybackResult.RecordingPlayed)
        assertEquals(listOf("media/aa/bb.ogg"), playback.playedFiles)
    }

    @Test
    fun `并发同presentationId点击只下载一次只播一次`() = runBlocking {
        val seeded = seed("read")
        val pid = seeded.pronunciationId
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })
        val playback = GatedPlaybackEngine()
        val svc = service(cache, playback)

        val first = async { svc.playOrFetch(pid, "p1") }
        playback.firstPlayStarted.await()
        val second = async { svc.playOrFetch(pid, "p1") }
        yield()
        playback.releaseFirstPlay()

        val firstOutcome = first.await()
        val secondOutcome = second.await()

        assertTrue(firstOutcome is PlaybackOutcome.PlayingRecording)
        assertTrue(secondOutcome is PlaybackOutcome.PlayingRecording)
        assertEquals(
            "两个并发请求必须共享同一次播放",
            (firstOutcome as PlaybackOutcome.PlayingRecording).assetId,
            (secondOutcome as PlaybackOutcome.PlayingRecording).assetId,
        )
        assertEquals("只播一次", 1, playback.playedFiles.size)
        assertEquals("只下载一次", 1, engine.requests.size)
    }

    @Test
    fun `不同presentationId的迟到回调被丢弃不污染当前卡`() = runBlocking {
        val seeded = seed("read")
        val pid = seeded.pronunciationId
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })
        val playback = GatedPlaybackEngine()
        val svc = service(cache, playback)

        val first = async { svc.playOrFetch(pid, "p1") }
        playback.firstPlayStarted.await()
        val second = async { svc.playOrFetch(pid, "p2") }
        val secondOutcome = second.await()

        assertTrue("第二个请求应命中缓存而不是吃第一个卡的结果", secondOutcome is PlaybackOutcome.PlayingCache)
        assertTrue(
            "presentationId 不匹配必须丢弃",
            svc.droppedCallbacks.any { it.contains("同读音被新的播放请求取代") },
        )
        assertEquals(1, engine.requests.size)

        playback.releaseFirstPlay()
        val firstOutcome = first.await()
        assertTrue("被取代的请求完成时必须丢弃：$firstOutcome", firstOutcome is PlaybackOutcome.Unavailable)
        assertTrue((firstOutcome as PlaybackOutcome.Unavailable).reason.contains("取代"))
    }

    @Test
    fun `被取代请求的完成回调按requestId不匹配丢弃`() = runBlocking {
        val seeded = seed("read")
        val pid = seeded.pronunciationId
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })
        val playback = GatedPlaybackEngine()
        val svc = service(cache, playback)

        val first = async { svc.playOrFetch(pid, "p1") }
        playback.firstPlayStarted.await()
        val second = async { svc.playOrFetch(pid, "p2") }
        val secondOutcome = second.await()
        playback.releaseFirstPlay()
        val firstOutcome = first.await()

        val dropped = svc.droppedCallbacks.firstOrNull { it.contains("完成时已被更新的请求取代") }
        assertNotNull("必须记录 requestId 不匹配的丢弃", dropped)
        assertTrue("丢弃记录里必须带旧的 requestId", dropped!!.contains("requestId=play-1"))
        assertTrue("丢弃记录里必须带旧的 presentationId", dropped.contains("presentationId=p1"))
        assertTrue(firstOutcome is PlaybackOutcome.Unavailable)
        assertTrue(secondOutcome is PlaybackOutcome.PlayingCache)
    }

    // ── R2-03 任务生命周期用例 ──

    @Test
    fun `CANCELLED任务不被resumePendingDownloads恢复`() = runBlocking {
        val seeded = seed("read")
        insertTask(seeded.pronunciationId, "read", "CANCELLED")
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })

        val outcomes = cache.resumePendingDownloads()

        assertTrue("CANCELLED 绝不复活：$outcomes", outcomes.isEmpty())
        assertEquals("CANCELLED", db.audioDao().taskFor(seeded.pronunciationId)?.state)
    }

    @Test
    fun `DOWNLOADING残留任务被resumePendingDownloads续跑`() = runBlocking {
        val seeded = seed("read")
        insertTask(seeded.pronunciationId, "read", "DOWNLOADING")
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })

        val outcomes = cache.resumePendingDownloads()

        assertEquals(1, outcomes.size)
        assertTrue("恢复后应成功：${outcomes.first()}", outcomes.first() is AudioFetchOutcome.Cached)
        assertEquals("DONE", db.audioDao().taskFor(seeded.pronunciationId)?.state)
    }

    @Test
    fun `onNetworkAvailable只跑PENDING与DOWNLOADING且跳过CANCELLED`() = runBlocking {
        val a = seed("read", "/riːd/", "read")
        val b = seed("lead", "/liːd/", "lead")
        val c = seed("cheap", "/tʃiːp/", "cheap")
        insertTask(a.pronunciationId, "read", "PENDING")
        insertTask(b.pronunciationId, "lead", "CANCELLED")
        insertTask(c.pronunciationId, "cheap", "DOWNLOADING")
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })

        val outcomes = cache.onNetworkAvailable()

        assertEquals(2, outcomes.size)
        assertEquals("DONE", db.audioDao().taskFor(a.pronunciationId)?.state)
        assertEquals("CANCELLED", db.audioDao().taskFor(b.pronunciationId)?.state)
        assertEquals("DONE", db.audioDao().taskFor(c.pronunciationId)?.state)
    }

    @Test
    fun `onNetworkAvailable不恢复FAILED`() = runBlocking {
        val seeded = seed("read")
        insertTask(seeded.pronunciationId, "read", "FAILED")
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })

        val outcomes = cache.onNetworkAvailable()

        assertTrue("FAILED 不该被网络恢复拉起", outcomes.isEmpty())
        assertEquals("FAILED", db.audioDao().taskFor(seeded.pronunciationId)?.state)
    }

    @Test
    fun `resumePendingDownloads分块读取任务`() = runBlocking {
        val words = listOf("sheep", "ship", "bad", "bed", "cut")
        words.forEachIndexed { index, word ->
            val seeded = seed(word, "/x/", word)
            insertTask(seeded.pronunciationId, word, "PENDING")
        }
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(
            FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) },
            resumeBatchSize = 2,
        )

        val outcomes = cache.resumePendingDownloads()

        assertEquals(words.size, outcomes.size)
        assertEquals(0, db.audioDao().resumableTaskCount())
        words.forEach { word ->
            val task = db.audioDao().allTasks().first { it.word == word }
            assertEquals("DONE", task.state)
        }
    }

    @Test
    fun `DownloadHandle取消后任务落库为CANCELLED且不被恢复`() = runBlocking {
        val seeded = seed("read")
        val deckId = UUID.randomUUID().toString()
        db.deckDao().insert(DeckEntity(deckId, "测试词库", FIXED_NOW, FIXED_NOW))
        db.deckDao().addMembership(DeckMembershipEntity(deckId, seeded.senseId, FIXED_NOW))
        val source = GateSource()
        val cache = buildCache(source)

        val handle = cache.downloadDeck(deckId)
        source.started.await()
        handle.cancel()
        handle.join()

        assertEquals("CANCELLED", db.audioDao().taskFor(seeded.pronunciationId)?.state)
        assertTrue(cache.onNetworkAvailable().isEmpty())
        assertEquals("CANCELLED", db.audioDao().taskFor(seeded.pronunciationId)?.state)
    }

    @Test
    fun `retryFailures只重试FAILED不重试CANCELLED`() = runBlocking {
        val read = seed("read", "/riːd/", "read")
        val lead = seed("lead", "/liːd/", "lead")
        val deckId = UUID.randomUUID().toString()
        db.deckDao().insert(DeckEntity(deckId, "测试词库", FIXED_NOW, FIXED_NOW))
        db.deckDao().addMembership(DeckMembershipEntity(deckId, read.senseId, FIXED_NOW))
        db.deckDao().addMembership(DeckMembershipEntity(deckId, lead.senseId, FIXED_NOW))
        insertTask(read.pronunciationId, "read", "FAILED")
        insertTask(lead.pronunciationId, "lead", "CANCELLED")
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })

        val retried = cache.retryFailures(deckId)

        assertEquals(1, retried)
        assertEquals("DONE", db.audioDao().taskFor(read.pronunciationId)?.state)
        assertEquals("CANCELLED", db.audioDao().taskFor(lead.pronunciationId)?.state)
    }

    @Test
    fun `playOrFetch保持缓存命中时不联网`() = runBlocking {
        val seeded = seed("read")
        val pid = seeded.pronunciationId
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })
        cache.ensureAudio(pid)
        val playback = FakePlaybackEngine()
        val svc = service(cache, playback)

        val outcome = svc.playOrFetch(pid)

        assertTrue(outcome is PlaybackOutcome.PlayingCache)
        assertTrue("缓存命中时不得有新增请求", engine.requests.size == 1)
    }

    // ── F5：取消后 inFlight 清理 + 原子注册 ──

    @Test
    fun `取消后清理inFlight且旧请求不播放新请求正常`() = runBlocking {
        val seeded = seed("read")
        val pid = seeded.pronunciationId
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val source = QueuedGateSource()
        val cache = buildCache(source)
        val playback = FakePlaybackEngine()
        val svc = service(cache, playback)

        source.enqueueGate()
        val first = async { svc.playOrFetch(pid, "p1") }
        source.started.await()

        first.cancel()
        try {
            first.await()
            fail("旧请求应被取消")
        } catch (expected: CancellationException) {
            // 期望取消。
        }

        assertEquals("取消后 inFlight 必须清理干净", 0, svc.inFlightCount)
        assertTrue("旧请求不得真的播放音频", playback.playedFiles.isEmpty())

        val second = svc.playOrFetch(pid, "p1")
        assertTrue("新请求应正常播放：$second", second is PlaybackOutcome.PlayingRecording)
        assertEquals(
            "新请求播的就是下载返回的那一份",
            (second as PlaybackOutcome.PlayingRecording).relativePath,
            playback.playedFiles.single(),
        )
        assertEquals(0, svc.inFlightCount)
    }

    @Test
    fun `正常播放完成后inFlight无残留`() = runBlocking {
        val seeded = seed("read")
        val pid = seeded.pronunciationId
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })
        val playback = FakePlaybackEngine()
        val svc = service(cache, playback)

        val outcome = svc.playOrFetch(pid, "p1")

        assertTrue(outcome is PlaybackOutcome.PlayingRecording)
        assertEquals("正常完成后 inFlight 必须归零", 0, svc.inFlightCount)
        assertEquals(1, playback.playedFiles.size)
    }

    companion object {
        private const val FIXED_NOW = 1_700_000_000_000L
        private val US_VOICE = TtsManager.VoiceInfo(
            name = "en-us-x-sfg#male_2",
            localeTag = "en-US",
            requiresNetwork = false,
            quality = 400,
            latency = 300,
        )
    }
}
