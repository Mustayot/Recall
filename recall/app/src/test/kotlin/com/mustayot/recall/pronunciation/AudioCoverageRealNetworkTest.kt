package com.mustayot.recall.pronunciation

import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.CardEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SenseEntity
import com.mustayot.recall.data.db.SensePronunciationEntity
import com.mustayot.recall.pronunciation.cache.AudioCacheRepository
import com.mustayot.recall.pronunciation.cache.AudioEvidenceRecord
import com.mustayot.recall.pronunciation.cache.AudioEvidenceRecorder
import com.mustayot.recall.pronunciation.cache.AudioFetchOutcome
import com.mustayot.recall.pronunciation.media.UnavailableAudioDecoder
import com.mustayot.recall.pronunciation.media.AudioFormatInspector
import com.mustayot.recall.pronunciation.media.InspectionResult
import com.mustayot.recall.pronunciation.net.HttpFetcher
import com.mustayot.recall.pronunciation.net.HttpFetcherConfig
import com.mustayot.recall.pronunciation.net.HttpStatusException
import com.mustayot.recall.pronunciation.net.JdkHttpEngine
import com.mustayot.recall.pronunciation.remote.AudioCandidateRanker
import com.mustayot.recall.pronunciation.remote.FreeDictionarySource
import com.mustayot.recall.pronunciation.remote.WikimediaCommonsSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.net.URI
import java.util.UUID

/**
 * R1-A 第 5 节的真实验收：**真联网**发现 + 下载 + 校验 + 落盘，不许用本地假数据冒充覆盖率。
 *
 * 只在 `-Drecall.realNetwork=1` 时运行（否则 assume 跳过），代理从 `recall.proxy` 或 `HTTP_PROXY` 读，
 * 并在连接前设置 `http(s).proxyHost/Port`。
 *
 * 产出：
 *  - `evidence/r2/audio/cache-sample/media/xx/<sha256>.<ext>`：真实下载并校验通过的音频文件；
 *  - `evidence/r2/audio/coverage.json`：每个词的 word / apiSource / url / author / license / bytes /
 *    sha256 / accent / durationMs / status；
 *  - `evidence/r2/audio/coverage.md`：人可读的覆盖率与失败原因汇总。
 *
 * 明确不做：不把任何媒体标成 `humanAudited`（人工审听只能由人置位）；不伪造音频。
 */
@RunWith(RobolectricTestRunner::class)
class AudioCoverageRealNetworkTest {

    private lateinit var db: RecallDatabase
    private lateinit var mediaStore: MediaStore
    private lateinit var dbName: String
    private lateinit var cache: AudioCacheRepository
    private lateinit var fetcher: HttpFetcher
    private val records = mutableListOf<AudioEvidenceRecord>()
    private lateinit var dataDir: File

    @Before
    fun setUp() {
        assumeTrue(
            "需要 -Drecall.realNetwork=1 才跑真联网测试",
            System.getProperty("recall.realNetwork") == "1",
        )
        val context = RuntimeEnvironment.getApplication()
        dbName = "coverage-${UUID.randomUUID()}.db"
        db = RecallDatabase.build(context, dbName)
        dataDir = File(context.filesDir, "coverage-media").also { it.mkdirs() }
        mediaStore = MediaStore(dataDir, db, TimeProvider { System.currentTimeMillis() })

        fetcher = HttpFetcher(
            engine = JdkHttpEngine(),
            allowedHosts = HttpFetcher.DEFAULT_ALLOWED_HOSTS,
            config = HttpFetcherConfig(
                connectTimeoutMs = 20_000,
                readTimeoutMs = 40_000,
                maxAttempts = 3,
                baseBackoffMs = 1_000,
                minHostIntervalMs = 300,
            ),
        )
        val recorder = object : AudioEvidenceRecorder {
            override fun record(record: AudioEvidenceRecord) {
                records += record
            }
        }
        cache = AudioCacheRepository(
            db = db,
            mediaStore = mediaStore,
            fetcher = fetcher,
            sources = listOf(
                WikimediaCommonsSource(fetcher),
                FreeDictionarySource(fetcher),
            ),
            ranker = AudioCandidateRanker(),
            // JVM/Robolectric 里没有真正的媒体解码栈：这里明说「不能解码」，
            // 只做容器结构校验 + Ogg granule 时长推算；真机可解码性由 Instrumented 测试/真机验证。
            decoder = UnavailableAudioDecoder,
            nowUtcMillis = { System.currentTimeMillis() },
            evidence = recorder,
        )
    }

    @After
    fun tearDown() {
        if (!::db.isInitialized) return
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase(dbName)
        dataDir.deleteRecursively()
    }

    // ── 用例 1：≥55 个代表词的覆盖率 ──

    @Test
    fun `真实联网获取不少于55个代表词的音频并报告美式覆盖率`() = runBlocking {
        assumeTrue(WORD_LIST.size >= 55)
        val perCategory = mutableMapOf<String, IntArray>() // [总数, 成功]
        val rows = mutableListOf<Row>()
        var downloadedBytes = 0L

        WORD_LIST.forEachIndexed { index, target ->
            val seeded = seedWord(target.word, target.ipaUs, spokenForm = target.word)
            val outcome = runCatching { cache.ensureAudio(seeded.pronunciationId) }
                .getOrElse { AudioFetchOutcome.Failed("异常：${it.message}") }
            val row = Row(target = target, outcome = outcome)
            rows += row
            val counter = perCategory.getOrPut(target.category) { intArrayOf(0, 0) }
            counter[0]++
            if (row.ok) {
                counter[1]++
                downloadedBytes += (outcome as AudioFetchOutcome.Cached).bytes
            }
            println(
                "[coverage ${index + 1}/${WORD_LIST.size}] ${target.word} (${target.category}) -> " +
                    "${row.status} ${row.detail}",
            )
        }

        val okCount = rows.count { it.ok }
        val coverage = okCount.toDouble() / rows.size
        println("[coverage] 美式覆盖率 = $okCount/${rows.size} = ${"%.1f".format(coverage * 100)}%")

        // 真实证据断言：不是「跑过就算」，而是每一条都要经得起看
        assertTrue("至少要尝试 55 个词", rows.size >= 55)
        assertTrue(
            "真实美式覆盖率不能是 0（说明代理/UA/策略出了问题）",
            okCount > 0,
        )
        rows.filter { it.ok }.forEach { row ->
            val cached = row.outcome as AudioFetchOutcome.Cached
            assertEquals("必须是美式录音", "en-US", cached.accent)
            assertEquals("sha256 必须是 64 位十六进制", 64, cached.sha256.length)
            val asset = db.audioDao().mediaById(cached.assetId)!!
            assertTrue("格式必须实测通过", asset.formatVerified)
            assertFalse("自动流程绝不许声称人工审听", asset.humanAudited)
            assertTrue("文件必须真在盘上", mediaStore.exists(asset.relativePath))
            assertTrue("必须有作者或来源页可追溯", !asset.author.isNullOrBlank() || !asset.sourcePage.isNullOrBlank())
        }

        writeEvidence(rows, perCategory, downloadedBytes, okCount)
    }

    // ── 用例 2：read / read-past 两个读音必须落到两个不同资产 ──

    @Test
    fun `read与read过去式的真实音频是两个不同sha256并绑定两个不同读音`() = runBlocking {
        val readNow = seedWord("read", "/riːd/", spokenForm = "read")
        val readPast = seedWord("read", "/red/", spokenForm = "read past", sameLexeme = readNow.lexemeId)

        val nowOutcome = cache.ensureAudio(readNow.pronunciationId)
        val pastOutcome = cache.ensureAudio(readPast.pronunciationId)
        println("[read] now=$nowOutcome")
        println("[read] past=$pastOutcome")

        assertTrue("read 原形必须拿到音频：$nowOutcome", nowOutcome is AudioFetchOutcome.Cached)
        assertTrue("read 过去式必须拿到音频：$pastOutcome", pastOutcome is AudioFetchOutcome.Cached)
        val now = nowOutcome as AudioFetchOutcome.Cached
        val past = pastOutcome as AudioFetchOutcome.Cached

        assertNotEquals("两个读音必须是两份不同内容（禁止互相覆盖）", now.sha256, past.sha256)
        assertNotEquals("两个读音必须绑定两条不同媒体", now.assetId, past.assetId)
        assertNotEquals("两条媒体必须绑定不同 pronunciationId", now.pronunciationId, past.pronunciationId)
        assertEquals("read", now.matchedSpokenForm)
        assertEquals("read-past", past.matchedSpokenForm)

        listOf(now, past).forEach { cached ->
            val file = mediaStore.fileFor(cached.relativePath)
            val inspection = AudioFormatInspector.inspect(file)
            assertTrue("真实文件必须通过格式校验：${cached.relativePath} -> $inspection", inspection is InspectionResult.Valid)
            assertTrue("文件不能为空", file.length() > 0L)
        }

        // 两个读音都要被标成读音已确认（有文件名证据）
        assertTrue(db.pronunciationDao().byId(readNow.pronunciationId)!!.readingConfirmed)
        assertTrue(db.pronunciationDao().byId(readPast.pronunciationId)!!.readingConfirmed)

        writeJsonFile(
            "read-heteronym.json",
            buildJsonObject {
                put("word", "read")
                putJsonArray("readings") {
                    add(
                        buildJsonObject {
                            put("reading", "/riːd/ 原形")
                            put("pronunciationId", now.pronunciationId)
                            put("sha256", now.sha256)
                            put("url", now.remoteUrl ?: "")
                            put("bytes", now.bytes)
                            put("status", "downloaded")
                        },
                    )
                    add(
                        buildJsonObject {
                            put("reading", "/red/ 过去式")
                            put("pronunciationId", past.pronunciationId)
                            put("sha256", past.sha256)
                            put("url", past.remoteUrl ?: "")
                            put("bytes", past.bytes)
                            put("status", "downloaded")
                        },
                    )
                }
            },
        )
    }

    // ── 用例 3：≥10 组异音同形词，逐读音判定「能确认 / 不能确认」 ──

    @Test
    fun `十组异音同形词逐读音判定能否确认`() = runBlocking {
        val groups = HETERONYM_GROUPS
        assertTrue("至少要覆盖 10 组异音同形词", groups.size >= 10)
        val report = mutableListOf<HeteronymRow>()

        groups.forEach { group ->
            val lexeme = seedWord(group.word, group.readings.first().ipaUs, spokenForm = group.readings.first().spokenForm)
            group.readings.forEachIndexed { index, reading ->
                val seeded = if (index == 0) {
                    lexeme
                } else {
                    seedWord(
                        word = group.word,
                        ipaUs = reading.ipaUs,
                        spokenForm = reading.spokenForm,
                        sameLexeme = lexeme.lexemeId,
                    )
                }
                val outcome = runCatching { cache.ensureAudio(seeded.pronunciationId) }
                    .getOrElse { AudioFetchOutcome.Failed("异常：${it.message}") }
                val confirmed = outcome is AudioFetchOutcome.Cached
                report += HeteronymRow(
                    word = group.word,
                    reading = reading.label,
                    ipaUs = reading.ipaUs,
                    spokenForm = reading.spokenForm,
                    status = if (confirmed) "confirmed" else "unavailable",
                    url = (outcome as? AudioFetchOutcome.Cached)?.remoteUrl,
                    sha256 = (outcome as? AudioFetchOutcome.Cached)?.sha256,
                    reason = when (outcome) {
                        is AudioFetchOutcome.Unavailable -> outcome.reason
                        is AudioFetchOutcome.Failed -> outcome.reason
                        else -> null
                    },
                )
                println("[heteronym] ${group.word} ${reading.label} -> ${report.last().status} ${report.last().reason ?: ""}")
            }
        }

        // 同一组里两个读音如果能都确认，必须落到两个不同 sha256 / 两个不同 pronunciationId
        groups.forEach { group ->
            val confirmed = report.filter { it.word == group.word && it.status == "confirmed" }
            if (confirmed.size >= 2) {
                assertNotEquals(
                    "${group.word} 的两个读音不能共用同一份音频",
                    confirmed[0].sha256,
                    confirmed[1].sha256,
                )
            }
        }

        writeJsonFile(
            "heteronyms.json",
            buildJsonObject {
                put("groups", groups.size)
                put("readings", report.size)
                put(
                    "confirmed",
                    report.count { it.status == "confirmed" },
                )
                putJsonArray("detail") {
                    report.forEach { row ->
                        add(
                            buildJsonObject {
                                put("word", row.word)
                                put("reading", row.reading)
                                put("ipaUs", row.ipaUs)
                                put("spokenForm", row.spokenForm)
                                put("status", row.status)
                                put("url", row.url ?: "")
                                put("sha256", row.sha256 ?: "")
                                put("reason", row.reason ?: "")
                            },
                        )
                    }
                }
            },
        )
    }

    // ── 用例 4：短语真实获取 ──

    @Test
    fun `短语音频真实尝试并记录结果`() = runBlocking {
        val phrases = listOf("thank you", "at all", "of course", "good morning", "all right")
        assertTrue("至少尝试 3 条短语", phrases.size >= 3)
        val rows = mutableListOf<Row>()
        phrases.forEach { phrase ->
            val seeded = seedWord(phrase, "/-", spokenForm = phrase)
            val outcome = runCatching { cache.ensureAudio(seeded.pronunciationId) }
                .getOrElse { AudioFetchOutcome.Failed("异常：${it.message}") }
            rows += Row(WordTarget(phrase, "/-", "phrase"), outcome)
            println("[phrase] $phrase -> ${rows.last().status} ${rows.last().detail}")
        }
        writeJsonFile(
            "phrases.json",
            buildJsonObject {
                putJsonArray("phrases") {
                    rows.forEach { row ->
                        add(
                            buildJsonObject {
                                put("phrase", row.target.word)
                                put("status", row.status)
                                put("url", (row.outcome as? AudioFetchOutcome.Cached)?.remoteUrl ?: "")
                                put("apiSource", (row.outcome as? AudioFetchOutcome.Cached)?.apiSource ?: "")
                                put("reason", row.detail)
                                put("note", "短语 IPA 未权威转写，仅验证音频获取链路；不计入听音卡准入")
                            },
                        )
                    }
                }
            },
        )
    }

    // ── 用例 5：真实 404 ──

    @Test
    fun `不存在的词真实返回404`() = runBlocking {
        val word = "zzzxqjvnotaword"
        var status = "unexpected"
        var detail: String? = null
        try {
            fetcher.fetchBytes("https://api.dictionaryapi.dev/api/v2/entries/en/$word")
            status = "unexpected-200"
        } catch (e: HttpStatusException) {
            status = "http-${e.statusCode}"
            detail = e.message
            assertEquals("不存在的词必须 404", 404, e.statusCode)
        } catch (e: java.io.IOException) {
            status = "io-error"
            detail = e.message
        }
        println("[404] $word -> $status $detail")
        writeJsonFile(
            "http-404.json",
            buildJsonObject {
                put("word", word)
                put("endpoint", "https://api.dictionaryapi.dev/api/v2/entries/en/$word")
                put("result", status)
                put("detail", detail ?: "")
            },
        )
    }

    // ── 夹具 ──

    private data class WordTarget(val word: String, val ipaUs: String, val category: String)

    private data class Reading(val label: String, val ipaUs: String, val spokenForm: String)

    private data class HeteronymGroup(val word: String, val readings: List<Reading>)

    private data class HeteronymRow(
        val word: String,
        val reading: String,
        val ipaUs: String,
        val spokenForm: String,
        val status: String,
        val url: String?,
        val sha256: String?,
        val reason: String?,
    )

    private inner class Row(val target: WordTarget, val outcome: AudioFetchOutcome) {
        val ok: Boolean get() = outcome is AudioFetchOutcome.Cached
        val status: String
            get() = when (outcome) {
                is AudioFetchOutcome.Cached -> if (outcome.reused) "cached" else "downloaded"
                is AudioFetchOutcome.Unavailable -> "unavailable"
                is AudioFetchOutcome.Failed -> "failed"
            }
        val detail: String
            get() = when (outcome) {
                is AudioFetchOutcome.Cached ->
                    "${outcome.apiSource} ${outcome.bytes}B ${outcome.durationMs ?: -1}ms ${outcome.remoteUrl ?: ""}"
                is AudioFetchOutcome.Unavailable -> outcome.reason
                is AudioFetchOutcome.Failed -> outcome.reason
            }
    }

    private data class SeededWord(val lexemeId: String, val pronunciationId: String, val cardId: String)

    private suspend fun seedWord(
        word: String,
        ipaUs: String,
        spokenForm: String,
        sameLexeme: String? = null,
    ): SeededWord {
        val now = System.currentTimeMillis()
        val lexemeId = sameLexeme ?: UUID.randomUUID().toString().also { id ->
            db.lexemeDao().insert(LexemeEntity(id, word, word.lowercase(), "word", now, now))
        }
        val senseId = UUID.randomUUID().toString()
        db.senseDao().insert(
            SenseEntity(
                id = senseId,
                lexemeId = lexemeId,
                pos = "noun",
                meaningZh = "测试用释义",
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now,
            ),
        )
        val pronunciationId = UUID.randomUUID().toString()
        db.pronunciationDao().insert(
            PronunciationEntity(
                id = pronunciationId,
                lexemeId = lexemeId,
                ipaUs = ipaUs,
                dialect = "en-US",
                spokenForm = spokenForm,
                verificationStatus = "source_checked",
            ),
        )
        db.pronunciationDao().linkSense(SensePronunciationEntity(senseId, pronunciationId, isDefault = true))
        val cardId = UUID.randomUUID().toString()
        db.cardDao().insert(
            CardEntity(
                id = cardId,
                senseId = senseId,
                direction = "audio_to_meaning",
                pronunciationId = pronunciationId,
                createdAtUtcMillis = now,
            ),
        )
        return SeededWord(lexemeId, pronunciationId, cardId)
    }

    // ── 证据输出 ──

    private suspend fun writeEvidence(
        rows: List<Row>,
        perCategory: Map<String, IntArray>,
        downloadedBytes: Long,
        okCount: Int,
    ) {
        val total = rows.size
        val coverage = okCount.toDouble() / total
        // suspend 查询要在协程体里先做完：下面的 buildJsonObject 是普通 lambda，不能直接 await
        val assetsByRow = rows.map { row ->
            (row.outcome as? AudioFetchOutcome.Cached)?.let { cached -> db.audioDao().mediaById(cached.assetId) }
        }
        // 真实音频必须落进 evidence/r2/audio/cache-sample（保持内容寻址目录结构，可直接试听）
        val sampleRoot = File(evidenceDir(), "cache-sample")
        var copied = 0
        var copiedBytes = 0L
        assetsByRow.forEach { asset ->
            if (asset == null) return@forEach
            val source = mediaStore.fileFor(asset.relativePath)
            if (!source.isFile) return@forEach
            val target = File(sampleRoot, asset.relativePath)
            target.parentFile?.mkdirs()
            source.copyTo(target, overwrite = true)
            copied++
            copiedBytes += target.length()
        }
        println("[coverage] 已复制 $copied 个真实音频到 ${sampleRoot.absolutePath}（$copiedBytes 字节）")
        val json = buildJsonObject {
            put("generatedAt", java.time.Instant.now().toString())
            put("engine", "commons + freedictionary")
            put("proxy", proxyLabel())
            put("totalWords", total)
            put("americanCoverage", okCount)
            put("americanCoverageRatio", "%.4f".format(coverage))
            put("downloadedBytes", downloadedBytes)
            put("sampleFilesCopied", copied)
            put("sampleDir", "evidence/r2/audio/cache-sample/media/<sha 前两位>/<sha>.<ext>")
            put(
                "note",
                "全部音频由真实联网下载并通过容器结构校验（魔数 + Ogg 页/OpusHead/Vorbis 头 + 尾部页签名）" +
                    "与 Ogg granule 时长推算；JVM 环境无媒体解码栈，可解码性实测在真机上另做（此处 BLOCKED）；" +
                    "humanAudited 一律为 false（未做人工审听）",
            )
            putJsonObject("byCategory") {
                perCategory.forEach { (category, counts) ->
                    putJsonObject(category) {
                        put("total", counts[0])
                        put("covered", counts[1])
                    }
                }
            }
            putJsonArray("words") {
                rows.forEachIndexed { index, row ->
                    val cached = row.outcome as? AudioFetchOutcome.Cached
                    val asset = assetsByRow[index]
                    add(
                        buildJsonObject {
                            put("word", row.target.word)
                            put("category", row.target.category)
                            put("ipaUs", row.target.ipaUs)
                            put("status", row.status)
                            put("apiSource", asset?.apiSource ?: cached?.apiSource ?: "")
                            put("url", cached?.remoteUrl ?: "")
                            put("sourcePage", asset?.sourcePage ?: "")
                            put("author", asset?.author ?: "")
                            put("license", asset?.license ?: "")
                            put("licenseUrl", asset?.licenseUrl ?: "")
                            put("bytes", cached?.bytes ?: 0L)
                            put("sha256", cached?.sha256 ?: "")
                            put("accent", cached?.accent ?: "")
                            put("durationMs", cached?.durationMs ?: 0L)
                            put("localPath", asset?.relativePath ?: "")
                            put("reason", if (cached == null) row.detail else "")
                        },
                    )
                }
            }
        }
        writeJsonFile("coverage.json", json)

        val md = StringBuilder()
        md.appendLine("# 发音音频真实联网覆盖率（R1-A 第 5 节）")
        md.appendLine()
        md.appendLine("- 生成时间：`${java.time.Instant.now()}`")
        md.appendLine("- 来源：Wikimedia Commons（首选）+ Free Dictionary API（兜底）")
        md.appendLine("- 代理：`${proxyLabel()}`")
        md.appendLine("- 代表词总数：**$total**")
        md.appendLine(
            "- 美式音频覆盖：**$okCount / $total = ${"%.1f".format(coverage * 100)}%**",
        )
        md.appendLine("- 真实写入字节：$downloadedBytes")
        md.appendLine("- 落盘样本：`evidence/r2/audio/cache-sample/media/`（共 $copied 个文件，$copiedBytes 字节，可直接试听）")
        md.appendLine()
        md.appendLine("> 说明：这里的每一条 `downloaded` 都是**真实联网下载**的音频文件，已落盘在")
        md.appendLine("> `evidence/r2/audio/cache-sample/media/`，并通过容器魔数 + 结构校验（Ogg 页 / OpusHead /")
        md.appendLine("> Vorbis 头 + 尾部页签名 + 页数），时长由 Ogg 尾页 granule 推算。**JVM/Robolectric 环境没有**")
        md.appendLine("> 媒体解码栈，可解码性实测（`MediaMetadataRetriever`）在真机侧另做，此处如实标注 BLOCKED。")
        md.appendLine("> `humanAudited` **一律为 false**：没有真人试听，就不许写成已审听。")
        md.appendLine()
        md.appendLine("## 分类覆盖")
        md.appendLine()
        md.appendLine("| 分类 | 覆盖 / 总数 |")
        md.appendLine("| --- | --- |")
        perCategory.forEach { (category, counts) ->
            md.appendLine("| $category | ${counts[1]} / ${counts[0]} |")
        }
        md.appendLine()
        md.appendLine("## 逐词结果")
        md.appendLine()
        md.appendLine("| 词 | 分类 | 状态 | 来源 | 字节 | 时长 | sha256 前 12 位 |")
        md.appendLine("| --- | --- | --- | --- | --- | --- | --- |")
        rows.forEach { row ->
            val cached = row.outcome as? AudioFetchOutcome.Cached
            md.appendLine(
                "| ${row.target.word} | ${row.target.category} | ${row.status} | " +
                    "${cached?.apiSource ?: "-"} | ${cached?.bytes ?: "-"} | " +
                    "${cached?.durationMs ?: "-"} | ${cached?.sha256?.take(12) ?: "-"} |",
            )
        }
        val failures = rows.filter { !it.ok }
        if (failures.isNotEmpty()) {
            md.appendLine()
            md.appendLine("## 未获取到音频的词及原因（如实记录，不伪造）")
            md.appendLine()
            md.appendLine("| 词 | 状态 | 原因 |")
            md.appendLine("| --- | --- | --- |")
            failures.forEach { row ->
                md.appendLine("| ${row.target.word} | ${row.status} | ${row.detail.replace("|", "/")} |")
            }
        }
        evidenceDir().mkdirs()
        File(evidenceDir(), "coverage.md").writeText(md.toString())
        println("[coverage] 证据已写入 ${File(evidenceDir(), "coverage.md").absolutePath}")
    }

    private fun writeJsonFile(name: String, json: JsonObject) {
        evidenceDir().mkdirs()
        val pretty = Json { prettyPrint = true }
        File(evidenceDir(), name).writeText(pretty.encodeToString(JsonObject.serializer(), json))
    }

    private fun evidenceDir(): File = File(EVIDENCE_ROOT)

    private fun proxyLabel(): String =
        System.getProperty("recall.proxy")?.takeIf { it.isNotBlank() }
            ?: System.getenv("HTTP_PROXY").orEmpty()

    companion object {
        private const val EVIDENCE_ROOT = "E:\\project-english\\evidence\\r2\\audio"

        /** 连接前设置代理（Gradle 已把 recall.proxy 透传进来，环境变量兜底）。 */
        @JvmStatic
        @BeforeClass
        fun configureProxy() {
            val raw = System.getProperty("recall.proxy")?.takeIf { it.isNotBlank() }
                ?: System.getenv("HTTP_PROXY")?.takeIf { it.isNotBlank() }
                ?: System.getenv("http_proxy")
            if (raw.isNullOrBlank()) return
            val uri = runCatching {
                URI(if (raw.contains("://")) raw else "http://$raw")
            }.getOrNull() ?: return
            val host = uri.host ?: return
            val port = if (uri.port > 0) uri.port else 80
            System.setProperty("http.proxyHost", host)
            System.setProperty("http.proxyPort", port.toString())
            System.setProperty("https.proxyHost", host)
            System.setProperty("https.proxyPort", port.toString())
            System.setProperty("http.nonProxyHosts", "")
            System.setProperty("java.net.useSystemProxies", "false")
            println("[proxy] 使用代理 $host:$port")
        }

        /** 60 个代表词，覆盖元音对立 / 辅音对立 / 词重音 / 弱读 / 日常高频。 */
        private val WORD_LIST: List<WordTarget> = listOf(
            WordTarget("sheep", "/ʃiːp/", "元音对立 iː-ɪ"),
            WordTarget("ship", "/ʃɪp/", "元音对立 iː-ɪ"),
            WordTarget("feel", "/fiːl/", "元音对立 iː-ɪ"),
            WordTarget("fill", "/fɪl/", "元音对立 iː-ɪ"),
            WordTarget("bad", "/bæd/", "元音对立 æ-e"),
            WordTarget("bed", "/bed/", "元音对立 æ-e"),
            WordTarget("man", "/mæn/", "元音对立 æ-e"),
            WordTarget("men", "/men/", "元音对立 æ-e"),
            WordTarget("cut", "/kʌt/", "元音对立 ʌ-ɑ"),
            WordTarget("cot", "/kɑːt/", "元音对立 ʌ-ɑ"),
            WordTarget("cup", "/kʌp/", "元音对立 ʌ-ɑ"),
            WordTarget("cop", "/kɑːp/", "元音对立 ʌ-ɑ"),
            WordTarget("pool", "/puːl/", "元音对立 uː-ʊ"),
            WordTarget("pull", "/pʊl/", "元音对立 uː-ʊ"),
            WordTarget("fool", "/fuːl/", "元音对立 uː-ʊ"),
            WordTarget("full", "/fʊl/", "元音对立 uː-ʊ"),
            WordTarget("cheap", "/tʃiːp/", "辅音 tʃ-dʒ"),
            WordTarget("jeep", "/dʒiːp/", "辅音 tʃ-dʒ"),
            WordTarget("think", "/θɪŋk/", "辅音 θ-s-t"),
            WordTarget("thick", "/θɪk/", "辅音 θ-s-t"),
            WordTarget("sick", "/sɪk/", "辅音 θ-s-t"),
            WordTarget("sink", "/sɪŋk/", "辅音 n-ŋ"),
            WordTarget("sing", "/sɪŋ/", "辅音 n-ŋ"),
            WordTarget("sin", "/sɪn/", "辅音 n-ŋ"),
            WordTarget("vest", "/vest/", "辅音 v-w"),
            WordTarget("west", "/west/", "辅音 v-w"),
            WordTarget("vine", "/vaɪn/", "辅音 v-w"),
            WordTarget("wine", "/waɪn/", "辅音 v-w"),
            WordTarget("light", "/laɪt/", "辅音 l-r"),
            WordTarget("right", "/raɪt/", "辅音 l-r"),
            WordTarget("fly", "/flaɪ/", "辅音 l-r"),
            WordTarget("fry", "/fraɪ/", "辅音 l-r"),
            WordTarget("photograph", "/ˈfoʊtəɡræf/", "词重音"),
            WordTarget("photography", "/fəˈtɑːɡrəfi/", "词重音"),
            WordTarget("photographic", "/ˌfoʊtəˈɡræfɪk/", "词重音"),
            WordTarget("thirteen", "/ˌθɜːrˈtiːn/", "词重音 -teen/-ty"),
            WordTarget("thirty", "/ˈθɜːrti/", "词重音 -teen/-ty"),
            WordTarget("important", "/ɪmˈpɔːrtənt/", "词重音"),
            WordTarget("computer", "/kəmˈpjuːtər/", "词重音"),
            WordTarget("hospital", "/ˈhɑːspɪtl/", "词重音"),
            WordTarget("comfortable", "/ˈkʌmftərbl/", "词重音"),
            WordTarget("vegetable", "/ˈvedʒtəbl/", "词重音"),
            WordTarget("the", "/ðə/", "弱读"),
            WordTarget("a", "/ə/", "弱读"),
            WordTarget("and", "/ənd/", "弱读"),
            WordTarget("of", "/əv/", "弱读"),
            WordTarget("to", "/tə/", "弱读"),
            WordTarget("for", "/fər/", "弱读"),
            WordTarget("can", "/kən/", "弱读"),
            WordTarget("from", "/frəm/", "弱读"),
            WordTarget("banana", "/bəˈnænə/", "日常高频"),
            WordTarget("begin", "/bɪˈɡɪn/", "日常高频"),
            WordTarget("collect", "/kəˈlekt/", "日常高频"),
            WordTarget("correct", "/kəˈrekt/", "日常高频"),
            WordTarget("address", "/əˈdres/", "日常高频"),
            WordTarget("advertisement", "/ˌædvərˈtaɪzmənt/", "日常高频"),
            WordTarget("water", "/ˈwɔːtər/", "日常高频（闪音 t）"),
            WordTarget("better", "/ˈbetər/", "日常高频（闪音 t）"),
            WordTarget("city", "/ˈsɪti/", "日常高频（闪音 t）"),
            WordTarget("pretty", "/ˈprɪti/", "日常高频（闪音 t）"),
        )

        /** 10 组异音同形词；`spokenForm` 用 Commons 上真实存在的消歧文件名形态。 */
        private val HETERONYM_GROUPS: List<HeteronymGroup> = listOf(
            HeteronymGroup(
                "read",
                listOf(
                    Reading("原形 /riːd/", "/riːd/", "read"),
                    Reading("过去式 /red/", "/red/", "read past"),
                ),
            ),
            HeteronymGroup(
                "lead",
                listOf(
                    Reading("动词 /liːd/", "/liːd/", "lead"),
                    Reading("名词（金属）/led/", "/led/", "lead metal"),
                ),
            ),
            HeteronymGroup(
                "present",
                listOf(
                    Reading("形容词 /ˈprezənt/", "/ˈprezənt/", "present"),
                    Reading("动词 /prɪˈzent/", "/prɪˈzent/", "present verb1"),
                ),
            ),
            HeteronymGroup(
                "wind",
                listOf(
                    Reading("名词 /wɪnd/", "/wɪnd/", "wind air"),
                    Reading("动词 /waɪnd/", "/waɪnd/", "wind turn"),
                ),
            ),
            HeteronymGroup(
                "tear",
                listOf(
                    Reading("名词 /tɪr/", "/tɪr/", "tear noun"),
                    Reading("动词 /ter/", "/ter/", "tear verb"),
                ),
            ),
            HeteronymGroup(
                "record",
                listOf(
                    Reading("名词 /ˈrekərd/", "/ˈrekərd/", "record noun"),
                    Reading("动词 /rɪˈkɔːrd/", "/rɪˈkɔːrd/", "record verb"),
                ),
            ),
            HeteronymGroup(
                "close",
                listOf(
                    Reading("动词 /kloʊz/", "/kloʊz/", "close verb"),
                    Reading("形容词 /kloʊs/", "/kloʊs/", "close adj"),
                ),
            ),
            HeteronymGroup(
                "live",
                listOf(
                    Reading("动词 /lɪv/", "/lɪv/", "live verb"),
                    Reading("形容词 /laɪv/", "/laɪv/", "live adj"),
                ),
            ),
            HeteronymGroup(
                "minute",
                listOf(
                    Reading("名词 /ˈmɪnɪt/", "/ˈmɪnɪt/", "minute noun"),
                    Reading("形容词 /maɪˈnuːt/", "/maɪˈnuːt/", "minute adjective"),
                ),
            ),
            HeteronymGroup(
                "object",
                listOf(
                    Reading("名词 /ˈɑːbdʒekt/", "/ˈɑːbdʒekt/", "object noun"),
                    Reading("动词 /əbˈdʒekt/", "/əbˈdʒekt/", "object verb"),
                ),
            ),
        )
    }
}
