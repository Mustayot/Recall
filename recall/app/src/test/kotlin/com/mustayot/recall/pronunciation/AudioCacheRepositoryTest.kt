package com.mustayot.recall.pronunciation

import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.AudioDownloadTaskEntity
import com.mustayot.recall.data.db.CardEntity
import com.mustayot.recall.data.db.DeckEntity
import com.mustayot.recall.data.db.DeckMembershipEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SenseEntity
import com.mustayot.recall.data.db.SensePronunciationEntity
import com.mustayot.recall.pronunciation.cache.AudioCacheRepository
import com.mustayot.recall.pronunciation.cache.AudioEvidenceRecord
import com.mustayot.recall.pronunciation.cache.AudioEvidenceRecorder
import com.mustayot.recall.pronunciation.cache.AudioFetchOutcome
import com.mustayot.recall.pronunciation.cache.DownloadState
import com.mustayot.recall.pronunciation.media.UnavailableAudioDecoder
import com.mustayot.recall.pronunciation.net.HttpFetcher
import com.mustayot.recall.pronunciation.net.HttpFetcherConfig
import com.mustayot.recall.pronunciation.remote.AccentTag
import com.mustayot.recall.pronunciation.remote.AudioCandidate
import com.mustayot.recall.pronunciation.remote.AudioQuery
import com.mustayot.recall.pronunciation.remote.AudioSourceDiscovery
import com.mustayot.recall.pronunciation.service.DbPronunciationFactsProvider
import com.mustayot.recall.pronunciation.service.PlaybackPlan
import com.mustayot.recall.pronunciation.service.PronunciationService
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * 缓存与下载全流程（R1-A 第 3 节），真库真盘真流程，只有 HTTP 传输是脚本化的。
 *
 * 覆盖：下载→校验→原子入库→关联、重复下载复用、失败不留残file、HTML 冒充、8 MiB 上限、404、
 * 异音同形词两个读音绑定不同资产互不覆盖、离线只用缓存、清理缓存、手动替换、断点恢复、批量进度。
 */
@RunWith(RobolectricTestRunner::class)
class AudioCacheRepositoryTest {

    private lateinit var db: RecallDatabase
    private lateinit var mediaStore: MediaStore
    private lateinit var rootDir: File
    private lateinit var dbName: String
    private lateinit var engine: ScriptedHttpEngine
    private lateinit var fetcher: HttpFetcher
    private val evidenceRecords = mutableListOf<AudioEvidenceRecord>()

    private val urlA = "https://upload.wikimedia.org/wikipedia/commons/5/50/En-us-read.ogg"
    private val urlB = "https://upload.wikimedia.org/wikipedia/commons/8/84/En-us-read-past.ogg"

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        dbName = "audio-test-${UUID.randomUUID()}.db"
        db = RecallDatabase.build(context, dbName)
        rootDir = File(context.filesDir, "audio-${UUID.randomUUID()}").also { it.mkdirs() }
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

    private class FixedSource(
        override val apiSource: String = "commons",
        private val provider: (AudioQuery) -> List<AudioCandidate>,
    ) : AudioSourceDiscovery {
        override suspend fun discover(query: AudioQuery): List<AudioCandidate> = provider(query)
    }

    private fun candidate(url: String, spokenForm: String, bytes: Long = 20_000) = AudioCandidate(
        url = url,
        spokenForm = spokenForm,
        accent = AccentTag.EN_US,
        author = "Dvortygirl",
        license = "CC BY-SA 3.0",
        licenseUrl = "https://creativecommons.org/licenses/by-sa/3.0",
        sourcePage = "https://commons.wikimedia.org/wiki/File:${url.substringAfterLast('/')}",
        apiSource = "commons",
        mime = "audio/ogg",
        bytes = bytes,
        accentEvidence = "文件名命中美式标记 en-us",
        accentConfidence = 2,
        readingEvidence = "文件名解析",
        readingConfidence = 2,
    )

    private fun buildCache(
        source: AudioSourceDiscovery,
        maxBytes: Long = 8L * 1024 * 1024,
    ): AudioCacheRepository = AudioCacheRepository(
        db = db,
        mediaStore = mediaStore,
        fetcher = fetcher,
        sources = listOf(source),
        decoder = UnavailableAudioDecoder,
        nowUtcMillis = { FIXED_NOW },
        evidence = object : AudioEvidenceRecorder {
            override fun record(record: AudioEvidenceRecord) {
                evidenceRecords += record
            }
        },
        maxBytes = maxBytes,
    )

    private data class Seeded(
        val lexemeId: String,
        val senseId: String,
        val pronunciationIds: List<String>,
        val cardIds: List<String>,
    )

    private suspend fun seed(word: String, readings: List<Pair<String, String?>>): Seeded {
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
        val pids = mutableListOf<String>()
        val cardIds = mutableListOf<String>()
        readings.forEachIndexed { index, (ipa, spokenForm) ->
            val pid = UUID.randomUUID().toString()
            db.pronunciationDao().insert(
                PronunciationEntity(
                    id = pid,
                    lexemeId = lexemeId,
                    ipaUs = ipa,
                    dialect = "en-US",
                    spokenForm = spokenForm,
                    verificationStatus = "source_checked",
                ),
            )
            db.pronunciationDao().linkSense(SensePronunciationEntity(senseId, pid, isDefault = index == 0))
            val cardId = UUID.randomUUID().toString()
            db.cardDao().insert(
                CardEntity(
                    id = cardId,
                    senseId = senseId,
                    direction = "en_to_zh",
                    pronunciationId = pid,
                    // 一张 sense + direction 下多读音卡片必须用读音做 variantKey，否则撞唯一索引
                    pronunciationVariantKey = pid,
                    createdAtUtcMillis = FIXED_NOW,
                ),
            )
            pids += pid
            cardIds += cardId
        }
        return Seeded(lexemeId, senseId, pids, cardIds)
    }

    private fun tempFiles(): List<File> = File(rootDir, "media-tmp").listFiles()?.toList().orEmpty()

    private fun mediaFiles(): List<File> =
        File(rootDir, "media").walkTopDown().filter { it.isFile }.toList()

    // ── 用例 ──

    @Test
    fun `下载成功则入库并把读音下标与匹配依据写进关联`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })

        val outcome = cache.ensureAudio(pid)
        assertTrue("应成功：$outcome", outcome is AudioFetchOutcome.Cached)
        val cached = outcome as AudioFetchOutcome.Cached
        assertFalse("本次是真实下载", cached.reused)
        assertEquals("en-US", cached.accent)
        assertEquals(1000L, cached.durationMs)
        assertTrue("文件必须真在盘上", mediaStore.exists(cached.relativePath))

        val asset = db.audioDao().mediaById(cached.assetId)!!
        assertTrue("格式已实测", asset.formatVerified)
        assertEquals("downloaded", asset.cacheOrigin)
        assertEquals("en-US", asset.accent)
        assertEquals(urlA, asset.remoteUrl)
        assertEquals("Dvortygirl", asset.author)
        assertFalse("自动校验绝不许把 humanAudited 置 true", asset.humanAudited)

        val link = db.audioDao().mediaLinksFor(pid).single()
        assertTrue(link.isDefault)
        assertEquals("read", link.matchedSpokenForm)
        assertEquals(0, link.pronunciationIndex)
        assertTrue("关联依据要写清", link.matchReason!!.contains("下载匹配"))

        assertEquals("DONE", db.audioDao().taskFor(pid)?.state)
        assertTrue("临时文件要清干净", tempFiles().isEmpty())
        assertEquals("证据里要能查到 sha256", 64, cached.sha256.length)
    }

    @Test
    fun `重复获取直接复用缓存且不再发请求`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })

        val first = cache.ensureAudio(pid) as AudioFetchOutcome.Cached
        val requestsAfterFirst = engine.requests.size
        val second = cache.ensureAudio(pid) as AudioFetchOutcome.Cached

        assertTrue("第二次必须命中缓存", second.reused)
        assertEquals("媒体记录要复用同一条", first.assetId, second.assetId)
        assertEquals("不该再发任何请求", requestsAfterFirst, engine.requests.size)
        assertEquals("库里只有一条下载媒体", 1, db.audioDao().downloadedCount())
    }

    @Test
    fun `损坏Ogg不留残file且任务记录失败原因`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.corruptOgg))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })

        val outcome = cache.ensureAudio(pid)
        assertTrue("应失败：$outcome", outcome is AudioFetchOutcome.Failed)
        assertTrue((outcome as AudioFetchOutcome.Failed).reason.contains("格式校验失败"))
        assertTrue("临时文件必须删掉", tempFiles().isEmpty())
        assertTrue("不能留下任何媒体文件", mediaFiles().isEmpty())
        assertEquals("库里不许有记录", 0, db.audioDao().downloadedCount())
        assertEquals("不能留下关联", 0, db.audioDao().mediaLinksFor(pid).size)
        val task = db.audioDao().taskFor(pid)
        assertEquals("FAILED", task?.state)
        assertTrue("要写原因", task!!.lastError!!.contains("格式"))
    }

    @Test
    fun `HTML错误页冒充音频被拒`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.html))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })
        val outcome = cache.ensureAudio(seeded.pronunciationIds.single())
        assertTrue(outcome is AudioFetchOutcome.Failed)
        assertTrue((outcome as AudioFetchOutcome.Failed).reason.contains("HTML"))
        assertEquals(0, db.audioDao().downloadedCount())
    }

    @Test
    fun `超过8MiB上限时失败且不落盘`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = ByteArray(8192) { 1 }))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) }, maxBytes = 4096)
        val outcome = cache.ensureAudio(seeded.pronunciationIds.single())
        assertTrue(outcome is AudioFetchOutcome.Failed)
        assertTrue((outcome as AudioFetchOutcome.Failed).reason.contains("上限"))
        assertTrue(tempFiles().isEmpty())
        assertEquals(0, db.audioDao().downloadedCount())
    }

    @Test
    fun `真实404时任务FAILED并写明状态码`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(404))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })
        val outcome = cache.ensureAudio(pid)
        assertTrue(outcome is AudioFetchOutcome.Failed)
        assertTrue((outcome as AudioFetchOutcome.Failed).reason.contains("404"))
        assertEquals("FAILED", db.audioDao().taskFor(pid)?.state)
    }

    @Test
    fun `异音同形词两个读音绑定不同资产且不互相覆盖`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read", "/red/" to "read past"))
        val present = seeded.pronunciationIds[0]
        val past = seeded.pronunciationIds[1]
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        engine.always(urlB, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusB()))
        // 故意两个候选都返回：靠排序器按读音词形挑，不靠来源顺序
        val cache = buildCache(
            FixedSource {
                listOf(
                    candidate(urlA, "read"),
                    candidate(urlB, "read-past"),
                )
            },
        )

        val first = cache.ensureAudio(present) as AudioFetchOutcome.Cached
        val second = cache.ensureAudio(past) as AudioFetchOutcome.Cached

        assertTrue("两个读音必须是两份不同内容", first.sha256 != second.sha256)
        assertTrue("两个读音必须挂两条不同资产", first.assetId != second.assetId)
        assertEquals(urlA, first.remoteUrl)
        assertEquals(urlB, second.remoteUrl)
        assertEquals(
            "现在时的绑定只能指向 now 那份",
            first.assetId,
            db.audioDao().mediaLinksFor(present).single().mediaAssetId,
        )
        assertEquals(
            "过去式的绑定只能指向 past 那份",
            second.assetId,
            db.audioDao().mediaLinksFor(past).single().mediaAssetId,
        )
        assertEquals("read-past", db.audioDao().mediaLinksFor(past).single().matchedSpokenForm)
        // 两个读音的卡片必须用不同的变体键，否则会撞 cards 唯一索引（也证明没有把两个读音混成一张卡）
        val cards = db.cardDao().forSense(seeded.senseId)
        assertEquals(2, cards.size)
        assertEquals("两张卡片的变体键必须不同", 2, cards.map { it.pronunciationVariantKey }.toSet().size)
        assertTrue("异音同形词的读音必须被来源确认", db.pronunciationDao().byId(present)!!.readingConfirmed)
        assertTrue("异音同形词的读音必须被来源确认", db.pronunciationDao().byId(past)!!.readingConfirmed)
        assertEquals("两份文件都在盘上", 2, mediaFiles().count { it.isFile })
    }

    @Test
    fun `读音无法确认时报unavailable而不是硬配`() = runBlocking {
        val seeded = seed("read", listOf("/red/" to "read past"))
        // 只给一个读 `read` 的文件，过去式读音拿不到证据
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })
        val outcome = cache.ensureAudio(seeded.pronunciationIds.single())
        assertTrue("应判不可用：$outcome", outcome is AudioFetchOutcome.Unavailable)
        assertTrue((outcome as AudioFetchOutcome.Unavailable).reason.contains("读音无法确认"))
        assertFalse("不许写 readingConfirmed", db.pronunciationDao().byId(seeded.pronunciationIds.single())!!.readingConfirmed)
        assertEquals("不该有任何媒体", 0, db.audioDao().downloadedCount())
    }

    @Test
    fun `英式音频不会挂到美式读音上`() = runBlocking {
        val seeded = seed("cheap", listOf("/tʃiːp/" to "cheap"))
        val ukUrl = "https://upload.wikimedia.org/wikipedia/commons/1/10/En-uk-cheap.ogg"
        engine.always(ukUrl, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(
            FixedSource { listOf(candidate(ukUrl, "cheap").copy(accent = AccentTag.EN_UK, accentEvidence = "文件名命中排除标记 en-uk")) },
        )
        val outcome = cache.ensureAudio(seeded.pronunciationIds.single())
        assertTrue(outcome is AudioFetchOutcome.Unavailable)
        assertTrue((outcome as AudioFetchOutcome.Unavailable).reason.contains("美式"))
        assertEquals("一次请求都不该发", 0, engine.requests.size)
    }

    @Test
    fun `离线播放计划只认本地缓存不发网络请求`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })
        val facts = DbPronunciationFactsProvider(db, mediaStore)
        val tts = TtsManager({ FakeTtsEngine() }, { FIXED_NOW })
        val player = AudioPlayer(mediaStore, tts)
        val service = PronunciationService(db, mediaStore, facts, cache, player, tts)

        val before = service.preparePlayback(pid)
        assertTrue("还没缓存时必须明确不可用", before is PlaybackPlan.Unavailable)
        assertEquals("准备播放不许联网", 0, engine.requests.size)

        cache.ensureAudio(pid)
        val after = service.preparePlayback(pid)
        assertTrue("缓存后应给本地计划：$after", after is PlaybackPlan.LocalRecording)
        assertTrue((after as PlaybackPlan.LocalRecording).file.isFile)
        assertEquals("缓存后也不该联网", 1, engine.requests.size)
    }

    @Test
    fun `清理下载缓存释放字节并重置任务`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })
        val cached = cache.ensureAudio(pid) as AudioFetchOutcome.Cached
        assertTrue(mediaStore.exists(cached.relativePath))
        assertTrue(mediaStore.totalBytes() > 0)

        val freed = cache.clearDownloadedCache()
        assertTrue("要报告释放字节，实际 $freed", freed > 0)
        assertEquals(0, db.audioDao().downloadedCount())
        assertEquals("任务表要重置", 0, db.audioDao().allTasks().size)
        assertEquals("关联要删掉", 0, db.audioDao().mediaLinksFor(pid).size)
        assertTrue("文件要删掉", mediaFiles().isEmpty())
        assertFalse("清缓存后本地文件不存在", mediaStore.exists(cached.relativePath))
    }

    @Test
    fun `手动替换成功则切换默认绑定并且旧音频留作非默认`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })
        val downloaded = cache.ensureAudio(pid) as AudioFetchOutcome.Cached

        val manualFile = File(rootDir, "manual.wav").also { it.writeBytes(TestAudioBytes.validWav()) }
        val replaced = cache.replaceAudio(pid, manualFile)
        assertTrue("手动替换应成功：$replaced", replaced is AudioFetchOutcome.Cached)
        val newAsset = (replaced as AudioFetchOutcome.Cached).assetId
        assertTrue("必须换了一条资产", newAsset != downloaded.assetId)
        assertEquals("imported", db.audioDao().mediaById(newAsset)!!.cacheOrigin)

        val links = db.audioDao().mediaLinksFor(pid)
        assertEquals("旧音频保留为非默认，便于回退", 2, links.size)
        assertEquals("新的应为默认", newAsset, links.single { it.isDefault }.mediaAssetId)
        assertEquals("旧的应被摘掉默认", downloaded.assetId, links.single { !it.isDefault }.mediaAssetId)
    }

    @Test
    fun `手动替换成非美式或坏文件时不动现有绑定`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })
        val downloaded = cache.ensureAudio(pid) as AudioFetchOutcome.Cached

        val ukFile = File(rootDir, "uk.wav").also { it.writeBytes(TestAudioBytes.validWav()) }
        val ukOutcome = cache.replaceAudio(pid, ukFile, declaredAccent = AccentTag.EN_UK)
        assertTrue(ukOutcome is AudioFetchOutcome.Unavailable)
        assertEquals(
            "声明非美式时不许改动默认绑定",
            downloaded.assetId,
            db.audioDao().mediaLinksFor(pid).single { it.isDefault }.mediaAssetId,
        )

        val broken = File(rootDir, "broken.bin").also { it.writeBytes(ByteArray(400) { 0x2A }) }
        val brokenOutcome = cache.replaceAudio(pid, broken)
        assertTrue(brokenOutcome is AudioFetchOutcome.Failed)
        assertEquals(
            "坏文件也不许改动默认绑定",
            downloaded.assetId,
            db.audioDao().mediaLinksFor(pid).single { it.isDefault }.mediaAssetId,
        )
    }

    @Test
    fun `进程重启后残留的DOWNLOADING任务能被继续跑完`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        db.audioDao().upsertTask(
            AudioDownloadTaskEntity(
                id = UUID.randomUUID().toString(),
                pronunciationId = pid,
                word = "read",
                state = "DOWNLOADING",
                attempts = 1,
                createdAtUtcMillis = FIXED_NOW,
                updatedAtUtcMillis = FIXED_NOW,
            ),
        )
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })

        val outcomes = cache.resumePendingDownloads()
        assertEquals(1, outcomes.size)
        assertTrue("恢复后应成功：${outcomes.first()}", outcomes.first() is AudioFetchOutcome.Cached)
        assertEquals("DONE", db.audioDao().taskFor(pid)?.state)
        assertEquals("残留任务数归零", 0, db.audioDao().pendingTasks().size)
    }

    @Test
    fun `按词库批量下载报告进度`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val deckId = UUID.randomUUID().toString()
        db.deckDao().insert(DeckEntity(deckId, "测试词库", FIXED_NOW, FIXED_NOW))
        db.deckDao().addMembership(DeckMembershipEntity(deckId, seeded.senseId, FIXED_NOW))
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })

        val handle = cache.downloadDeck(deckId)
        handle.join()
        val progress = handle.progress.value
        assertEquals(1, progress.total)
        assertEquals(1, progress.done)
        assertEquals(0, progress.failed)
        assertEquals(DownloadState.COMPLETED, progress.state)
        assertTrue("要统计写入字节", progress.bytes > 0)
        assertNull("跑完要清掉 currentWord", progress.currentWord)
    }

    @Test
    fun `没有候选时给出可读的不可用原因并记录被排除项`() = runBlocking {
        val seeded = seed("read", listOf("/red/" to "read past"))
        val cache = buildCache(FixedSource { emptyList() })
        val outcome = cache.ensureAudio(seeded.pronunciationIds.single())
        assertTrue(outcome is AudioFetchOutcome.Unavailable)
        assertTrue((outcome as AudioFetchOutcome.Unavailable).reason.isNotBlank())
        assertTrue(evidenceRecords.isNotEmpty())
        assertEquals("unavailable", evidenceRecords.first().status)
    }

    @Test
    fun `协议违规的网络错误被翻译成失败原因`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        engine.always(urlA, ScriptedHttpEngine.timeout())
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })
        val outcome = cache.ensureAudio(seeded.pronunciationIds.single())
        assertTrue(outcome is AudioFetchOutcome.Failed)
        assertTrue((outcome as AudioFetchOutcome.Failed).reason.contains("超时"))
    }

    @Test
    fun `媒体内容相同的两个读音不会重复写文件`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        // 两次都返回同一份字节：sha256 相同 → 复用同一条媒体记录、同一条文件
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })
        cache.ensureAudio(pid)
        val filesAfterFirst = mediaFiles().size
        cache.ensureAudio(pid, force = true)
        assertEquals("内容相同不该产生第二个文件", filesAfterFirst, mediaFiles().size)
        assertEquals(1, db.audioDao().downloadedCount())
    }

    @Test
    fun `读取单条事实时格式与来源字段来自实测`() = runBlocking {
        val seeded = seed("read", listOf("/riːd/" to "read"))
        val pid = seeded.pronunciationIds.single()
        engine.always(urlA, ScriptedHttpEngine.ScriptedResponse(200, body = TestAudioBytes.validOpusA()))
        val cache = buildCache(FixedSource { listOf(candidate(urlA, "read")) })
        cache.ensureAudio(pid)
        val facts = DbPronunciationFactsProvider(db, mediaStore).factsForPronunciation(pid)
        assertNotNull(facts)
        assertTrue(facts!!.recordingPresent)
        assertTrue(facts.recordingFormatVerified)
        assertTrue(facts.recordingSourceVerified)
        assertTrue(facts.recordingAccentAmerican)
        assertTrue(facts.recordingReadingConfirmed)
        assertFalse("自动流程不许声称已人工审听", facts.recordingHumanAudited)
    }

    companion object {
        private const val FIXED_NOW = 1_700_000_000_000L
    }
}
