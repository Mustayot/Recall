package com.mustayot.recall.pronunciation

import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.AudioDownloadTaskEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SenseEntity
import com.mustayot.recall.data.db.SensePronunciationEntity
import com.mustayot.recall.pronunciation.cache.AudioCacheRepository
import com.mustayot.recall.pronunciation.media.UnavailableAudioDecoder
import com.mustayot.recall.pronunciation.net.HttpFetcher
import com.mustayot.recall.pronunciation.net.HttpFetcherConfig
import com.mustayot.recall.pronunciation.remote.AccentTag
import com.mustayot.recall.pronunciation.remote.AudioCandidate
import com.mustayot.recall.pronunciation.remote.AudioQuery
import com.mustayot.recall.pronunciation.remote.AudioSourceDiscovery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.UUID
import kotlin.random.Random

/**
 * F4：`AudioCacheRepository.onNetworkAvailable()` 的网络恢复语义。
 *
 * 锁两点：网络恢复只跑一趟（重复触发去重/单飞）；永不恢复 CANCELLED。
 * WorkManager 外壳（NetworkResumeWorker）只做闸门 + 转发，不在这里测——这里测它调用的同一逻辑。
 */
@RunWith(RobolectricTestRunner::class)
class AudioCacheNetworkResumeTest {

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
        dbName = "audio-net-resume-${UUID.randomUUID()}.db"
        db = RecallDatabase.build(context, dbName)
        rootDir = File(context.filesDir, "audio-net-resume-${UUID.randomUUID()}").also { it.mkdirs() }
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

    private suspend fun seed(word: String): String {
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
                spokenForm = word,
                verificationStatus = "source_checked",
            ),
        )
        db.pronunciationDao().linkSense(SensePronunciationEntity(senseId, pid, isDefault = true))
        return pid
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
        private val provider: (AudioQuery) -> List<AudioCandidate>,
    ) : AudioSourceDiscovery {
        override val apiSource: String = "commons"
        override suspend fun discover(query: AudioQuery): List<AudioCandidate> = provider(query)
    }

    private class CountingGateSource : AudioSourceDiscovery {
        override val apiSource: String = "commons"
        val started = CompletableDeferred<Unit>()
        private val gates = ArrayDeque<CompletableDeferred<Unit>>()
        var discoverCount = 0
            private set

        fun enqueueGate(): CompletableDeferred<Unit> {
            val gate = CompletableDeferred<Unit>()
            gates.addLast(gate)
            return gate
        }

        override suspend fun discover(query: AudioQuery): List<AudioCandidate> {
            discoverCount++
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

    private fun buildCache(source: AudioSourceDiscovery): AudioCacheRepository = AudioCacheRepository(
        db = db,
        mediaStore = mediaStore,
        fetcher = fetcher,
        sources = listOf(source),
        decoder = UnavailableAudioDecoder,
        nowUtcMillis = { FIXED_NOW },
        maxBytes = 8L * 1024 * 1024,
    )

    @Test
    fun `重复触发onNetworkAvailable只跑一趟`() = runBlocking {
        val pid = seed("read")
        insertTask(pid, "read", "PENDING")
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val source = CountingGateSource()
        val cache = buildCache(source)

        val gate = source.enqueueGate()
        val first = async { cache.onNetworkAvailable() }
        source.started.await()

        val second = async { cache.onNetworkAvailable() }
        val secondResult = second.await()
        assertTrue("运行中重复触发应直接返回空结果：$secondResult", secondResult.isEmpty())
        assertFalse("第一趟还在跑", first.isCompleted)
        assertEquals("只发现一次候选，证明只跑了一趟", 1, source.discoverCount)

        gate.complete(Unit)
        val firstResult = first.await()
        assertEquals(1, firstResult.size)
        assertEquals("DONE", db.audioDao().taskFor(pid)?.state)
        assertEquals("去重后仍只发现一次", 1, source.discoverCount)
    }

    @Test
    fun `onNetworkAvailable不复活CANCELLED`() = runBlocking {
        val pid = seed("read")
        insertTask(pid, "read", "CANCELLED")
        val cache = buildCache(FixedSource { query -> listOf(candidate(urlA, query.spokenForm)) })

        val outcomes = cache.onNetworkAvailable()

        assertTrue("CANCELLED 绝不复活：$outcomes", outcomes.isEmpty())
        assertEquals("CANCELLED", db.audioDao().taskFor(pid)?.state)
    }

    companion object {
        private const val FIXED_NOW = 1_700_000_000_000L
    }
}
