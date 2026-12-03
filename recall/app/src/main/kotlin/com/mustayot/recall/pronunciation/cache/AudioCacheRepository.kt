package com.mustayot.recall.pronunciation.cache

import com.mustayot.recall.AudioFeatureGate
import com.mustayot.recall.core.domain.VerificationStatus
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.AudioDownloadTaskEntity
import com.mustayot.recall.data.db.DeckPronunciationRow
import com.mustayot.recall.data.db.MediaAssetEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.pronunciation.media.AudioDecodeInfo
import com.mustayot.recall.pronunciation.media.AudioDecoder
import com.mustayot.recall.pronunciation.media.AudioFormat
import com.mustayot.recall.pronunciation.media.AudioFormatInspector
import com.mustayot.recall.pronunciation.media.InspectionResult
import com.mustayot.recall.pronunciation.media.UndecodableAudioException
import com.mustayot.recall.pronunciation.media.UnavailableAudioDecoder
import com.mustayot.recall.pronunciation.net.AudioTooLargeException
import com.mustayot.recall.pronunciation.net.HttpFetcher
import com.mustayot.recall.pronunciation.net.HttpFetcherConfig
import com.mustayot.recall.pronunciation.net.HttpPolicyViolationException
import com.mustayot.recall.pronunciation.net.HttpStatusException
import com.mustayot.recall.pronunciation.remote.AccentTag
import com.mustayot.recall.pronunciation.remote.AudioCandidate
import com.mustayot.recall.pronunciation.remote.AudioCandidateRanker
import com.mustayot.recall.pronunciation.remote.AudioQuery
import com.mustayot.recall.pronunciation.remote.AudioSourceDiscovery
import com.mustayot.recall.pronunciation.remote.RejectedCandidate
import com.mustayot.recall.pronunciation.remote.SpokenFormNormalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/** 批量下载状态机。 */
enum class DownloadState { IDLE, RUNNING, CANCELLED, COMPLETED }

/**
 * 批量下载进度。`bytes` 是**本次实际写入磁盘**的字节数（命中缓存的不计）。
 */
data class DownloadProgress(
    val total: Int = 0,
    val done: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
    val bytes: Long = 0,
    val currentWord: String? = null,
    val state: DownloadState = DownloadState.IDLE,
) {
    val finished: Int get() = done + failed
}

/** 一次批量下载的句柄：进度可观察、可取消、可只重试失败的。 */
class DownloadHandle(
    val progress: StateFlow<DownloadProgress>,
    private val job: Job,
    private val retry: suspend () -> Unit,
    private val markCancelled: suspend () -> Unit,
    private val scope: CoroutineScope,
) {
    private var cancelMarkJob: Job? = null

    /**
     * 取消批量下载（R2-03）：先中断协程，再把尚未完成的任务标记为 CANCELLED 落库。
     * 不能只 `job.cancel()`——那样重启后残留任务会被当成意外中断而复活。
     */
    fun cancel() {
        job.cancel()
        cancelMarkJob = scope.launch {
            runCatching { markCancelled() }
        }
    }

    suspend fun join() {
        job.join()
        cancelMarkJob?.join()
    }

    /** 只重跑失败项（已成功的跳过）。 */
    suspend fun retryFailures() = retry()
}

/** 单个读音的获取结果。 */
sealed interface AudioFetchOutcome {
    data class Cached(
        val pronunciationId: String,
        val assetId: String,
        val relativePath: String,
        val sha256: String,
        val bytes: Long,
        val accent: String?,
        val apiSource: String?,
        val remoteUrl: String?,
        val matchedSpokenForm: String?,
        val durationMs: Long?,
        /** true = 直接命中已有缓存，没有发生网络下载。 */
        val reused: Boolean,
    ) : AudioFetchOutcome

    /** 拿不到可信音频（没有候选 / 读音无法确认）。这是「结论」，不是「故障」。 */
    data class Unavailable(
        val reason: String,
        val rejected: List<RejectedCandidate> = emptyList(),
    ) : AudioFetchOutcome

    /** 拿到了但失败（网络、超限、格式非法、无法解码）。 */
    data class Failed(val reason: String) : AudioFetchOutcome
}

/** 证据记录（真实联网测试用它产出 coverage.json，生产环境是 No-op）。 */
data class AudioEvidenceRecord(
    val word: String,
    val pronunciationId: String,
    val spokenForm: String,
    val ipaUs: String?,
    val status: String,
    val apiSource: String?,
    val url: String?,
    val sourcePage: String?,
    val author: String?,
    val license: String?,
    val licenseUrl: String?,
    val bytes: Long?,
    val sha256: String?,
    val accent: String?,
    val durationMs: Long?,
    val localFile: String?,
    val detail: String?,
    val rejected: List<String>,
)

interface AudioEvidenceRecorder {
    fun record(record: AudioEvidenceRecord)
}

object NoopEvidenceRecorder : AudioEvidenceRecorder {
    override fun record(record: AudioEvidenceRecord) = Unit
}

/** 校验失败（格式/可解码性）。与网络失败区分开，便于把原因写进 `audio_download_tasks.lastError`。 */
class AudioValidationException(message: String) : IOException(message)

/**
 * 发音本地持久缓存（R1-A 第 3 节）。
 *
 * 全流程固定顺序，任何一步失败都不留半截东西：
 * ```
 * 发现候选 → 排序过滤 → 下载到 MediaStore.tempFile() → 魔数/结构校验 → 解码实测
 *   → commitDownloadedFile（原子 rename + sha256 去重） → link（写入读音下标/读音词形/匹配依据）
 * ```
 * 失败时：临时文件删掉、库里没有任何记录、`audio_download_tasks.lastError` 写原因、状态 FAILED。
 *
 * 明确不做的事：
 *  - 不下载整站/整词典数据，只为「当前这个读音」查一次；
 *  - 不按拼写猜读音（异音同形词必须有文件名/元数据级别的读音证据，否则报「读音无法确认」）；
 *  - 不自动改 `humanAudited`（人工审听只能由人置位）。
 */
class AudioCacheRepository(
    private val db: RecallDatabase,
    private val mediaStore: MediaStore,
    private val fetcher: HttpFetcher,
    private val sources: List<AudioSourceDiscovery>,
    private val ranker: AudioCandidateRanker = AudioCandidateRanker(),
    private val decoder: AudioDecoder = UnavailableAudioDecoder,
    private val nowUtcMillis: () -> Long = { System.currentTimeMillis() },
    private val evidence: AudioEvidenceRecorder = NoopEvidenceRecorder,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxBytes: Long = HttpFetcherConfig.MAX_AUDIO_BYTES,
    private val resumeBatchSize: Int = 100,
) {

    /** 一次获取最多试几个候选（防止候选列表异常长时反复重试）。 */
    private val maxCandidateAttempts: Int = 3

    /** F4：网络恢复入口单飞。 */
    private val networkResumeMutex = Mutex()

    @Volatile
    private var networkResumeRunning = false

    // ── 单条获取 ──

    /**
     * 保证某读音有可用本地录音：有缓存就复用，没有就按需查询+下载+校验+入库。
     *
     * @param force true 时忽略已有缓存重新获取（旧绑定保留为非默认，可回退）。
     */
    suspend fun ensureAudio(pronunciationId: String, force: Boolean = false): AudioFetchOutcome =
        withContext(Dispatchers.IO) {
            val dao = db.audioDao()
            val pronunciation = db.pronunciationDao().byId(pronunciationId)
                ?: return@withContext AudioFetchOutcome.Failed("读音记录不存在：$pronunciationId")
            val lexeme = db.lexemeDao().byId(pronunciation.lexemeId)
                ?: return@withContext AudioFetchOutcome.Failed("词条记录不存在：${pronunciation.lexemeId}")
            val word = lexeme.displayText
            val ambiguous = isAmbiguousReading(pronunciation.lexemeId)
            val spokenForm = pronunciation.spokenForm?.takeIf { it.isNotBlank() } ?: word
            val query = AudioQuery(
                word = word,
                spokenForm = spokenForm,
                ipaUs = pronunciation.ipaUs,
                readingAmbiguous = ambiguous,
            )

            if (!force) {
                existingUsableAsset(pronunciationId)?.let { asset ->
                    markTask(pronunciationId, word, state = "DONE", error = null)
                    record(query, pronunciationId, "cached", "命中本地缓存，未联网", asset = asset)
                    return@withContext AudioFetchOutcome.Cached(
                        pronunciationId = pronunciationId,
                        assetId = asset.id,
                        relativePath = asset.relativePath,
                        sha256 = asset.sha256,
                        bytes = asset.bytes,
                        accent = asset.accent,
                        apiSource = asset.apiSource,
                        remoteUrl = asset.remoteUrl,
                        matchedSpokenForm = spokenForm,
                        durationMs = asset.durationMs,
                        reused = true,
                    )
                }
            }

            markTask(pronunciationId, word, state = "DOWNLOADING", error = null)

            // 1) 发现 + 排序。拿到「文件名口音 + 文件名读音」双确定的候选就不再问下一个来源。
            val ranked = mutableListOf<AudioCandidate>()
            val rejected = mutableListOf<RejectedCandidate>()
            val sourceNotes = mutableListOf<String>()
            for (source in sources) {
                val candidates = try {
                    source.discover(query)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: HttpStatusException) {
                    sourceNotes += "${source.apiSource}: HTTP ${e.statusCode}"
                    continue
                } catch (e: AudioTooLargeException) {
                    sourceNotes += "${source.apiSource}: 响应超过大小上限"
                    continue
                } catch (e: HttpPolicyViolationException) {
                    sourceNotes += "${source.apiSource}: ${e.message}"
                    continue
                } catch (e: IOException) {
                    sourceNotes += "${source.apiSource}: ${e.message}"
                    continue
                }
                if (candidates.isEmpty()) {
                    sourceNotes += "${source.apiSource}: 无候选"
                    continue
                }
                val ranking = ranker.rank(candidates, query)
                ranked += ranking.ranked
                rejected += ranking.rejected
                val strong = ranking.ranked.firstOrNull {
                    it.accentConfidence >= 2 && it.readingConfidence >= 2
                }
                if (strong != null) break
            }

            val sorted = ranked.sortedWith(
                compareByDescending<AudioCandidate> { it.accentConfidence }
                    .thenByDescending { it.readingConfidence }
                    .thenBy { it.bytes ?: Long.MAX_VALUE },
            )

            if (sorted.isEmpty()) {
                val reason = when {
                    rejected.any { it.reason.contains("读音不匹配") } ->
                        "读音无法确认：没有与目标读音 `$spokenForm` 匹配的美式录音" +
                            if (ambiguous) "（异音同形词必须逐读音确认，不允许按拼写硬配）" else ""
                    rejected.any { it.reason.contains("口音") } ->
                        "没有明确美式口音的录音（已拒绝英式/未知口音，不静默降级）"
                    else -> "没有可用的美式录音候选"
                }
                markTask(pronunciationId, word, state = "FAILED", error = reason)
                record(
                    query, pronunciationId, "unavailable", sourceNotes.joinToString("；"),
                    rejectedCandidates = rejected,
                )
                return@withContext AudioFetchOutcome.Unavailable(reason, rejected)
            }

            // 2) 逐个候选尝试：Commons 上同一个词可能同时有 .ogg/.oga/.wav 多个候选，
            //    最靠前的候选也可能 404（实测 Free Dictionary 给出的 media 链接全部 404）。
            //    失败就换下一个候选，全部失败才记 FAILED，并保留每次的具体原因。
            val failures = mutableListOf<String>()
            for (candidate in sorted.take(maxCandidateAttempts)) {
                when (
                    val outcome = downloadCandidate(
                        pronunciationId = pronunciationId,
                        word = word,
                        ambiguous = ambiguous,
                        query = query,
                        spokenForm = spokenForm,
                        lexemeId = lexeme.id,
                        best = candidate,
                        sourceNotes = sourceNotes,
                    )
                ) {
                    is AudioFetchOutcome.Cached -> return@withContext outcome
                    is AudioFetchOutcome.Failed -> failures += outcome.reason
                    else -> Unit
                }
            }
            val summary = failures.distinct().joinToString("；").ifBlank { "没有可用的美式录音候选" }
            markTask(pronunciationId, word, state = "FAILED", error = summary)
            record(query, pronunciationId, "failed", summary)
            AudioFetchOutcome.Failed(summary)
        }

    /**
     * 下载并入库**一个**候选。
     *
     * 失败时：删自己的临时文件、库里不留任何记录、不标任务状态（由调用方决定是否换下一个候选），
     * 并把具体原因（HTTP 状态码 / 超限 / 格式非法 / 无法解码）返回给调用方。
     */
    private suspend fun downloadCandidate(
        pronunciationId: String,
        word: String,
        ambiguous: Boolean,
        query: AudioQuery,
        spokenForm: String,
        lexemeId: String,
        best: AudioCandidate,
        sourceNotes: List<String>,
    ): AudioFetchOutcome {
        val temp = mediaStore.tempFile("audio")
        try {
            val downloaded = fetcher.downloadTo(best.url, temp, maxBytes)
            if (!temp.isFile || temp.length() <= 0L) {
                throw AudioValidationException("下载得到空文件：${best.url}")
            }

            val inspection = AudioFormatInspector.inspect(temp)
            if (inspection !is InspectionResult.Valid) {
                val why = (inspection as InspectionResult.Invalid).reason
                throw AudioValidationException("格式校验失败：$why")
            }
            val format = inspection.format
            if (format !is AudioFormat.OggOpus && format !is AudioFormat.OggVorbis &&
                format !is AudioFormat.Mp3 && format !is AudioFormat.Wav
            ) {
                throw AudioValidationException("容器不受支持：${format.javaClass.simpleName}")
            }

            // 可解码性：有解码栈就实测；没有（JVM 测试）就只认容器结构，绝不冒充解码通过。
            var decodeInfo: AudioDecodeInfo? = null
            if (decoder.canDecode) {
                decodeInfo = try {
                    decoder.probe(temp)
                } catch (e: UndecodableAudioException) {
                    throw AudioValidationException("无法解码：${e.message}")
                }
            }
            val durationMs = decodeInfo?.durationMs ?: AudioFormatInspector.oggDurationMs(temp)
            val sampleRateHz = decodeInfo?.sampleRateHz ?: when (format) {
                is AudioFormat.OggOpus -> format.inputSampleRateHz.takeIf { it > 0 } ?: 48_000
                is AudioFormat.OggVorbis -> format.sampleRateHz.takeIf { it > 0 }
                is AudioFormat.Wav -> format.sampleRateHz.takeIf { it > 0 }
                else -> null
            }
            val channels = decodeInfo?.channels ?: when (format) {
                is AudioFormat.OggOpus -> format.channels
                is AudioFormat.OggVorbis -> format.channels
                is AudioFormat.Wav -> format.channels
                else -> null
            }

            val asset = mediaStore.commitDownloadedFile(
                temp = temp,
                extension = format.extension,
                mime = format.mime,
                author = best.author,
                license = best.license,
                licenseUrl = best.licenseUrl,
                sourcePage = best.sourcePage,
                remoteUrl = downloaded.finalUrl,
                apiSource = best.apiSource,
                accent = AccentTag.EN_US.code,
                formatVerified = true,
                durationMs = durationMs,
                sampleRateHz = sampleRateHz,
                channels = channels,
                provenance = "download:${best.apiSource}:${inspection.detail}",
            )

            val pronunciationIndex = db.pronunciationDao().forLexeme(lexemeId)
                .sortedBy { it.ipaUs }
                .indexOfFirst { it.id == pronunciationId }
                .takeIf { it >= 0 }
            db.audioDao().clearDefaultLinks(pronunciationId)
            mediaStore.link(
                pronunciationId = pronunciationId,
                assetId = asset.id,
                isDefault = true,
                entryIndex = null,
                pronunciationIndex = pronunciationIndex,
                matchedSpokenForm = best.spokenForm,
                matchReason = "下载匹配：${best.readingEvidence}；口音依据：${best.accentEvidence}",
            )
            // 异音同形词：读音已由文件名证据确认，才允许置 readingConfirmed。
            if (ambiguous && SpokenFormNormalizer.matches(best.spokenForm, spokenForm)) {
                db.audioDao().markReadingConfirmed(pronunciationId, best.sourcePage ?: best.url)
            }
            markTask(pronunciationId, word, state = "DONE", error = null)

            record(
                query = query,
                pronunciationId = pronunciationId,
                status = "downloaded",
                detail = listOfNotNull(
                    inspection.detail,
                    durationMs?.let { "duration=${it}ms" },
                    "attempts=${downloaded.attempts}",
                    sourceNotes.takeIf { it.isNotEmpty() }?.joinToString("；"),
                ).joinToString("；"),
                candidate = best.copy(url = downloaded.finalUrl),
                asset = asset,
            )
            return AudioFetchOutcome.Cached(
                pronunciationId = pronunciationId,
                assetId = asset.id,
                relativePath = asset.relativePath,
                sha256 = asset.sha256,
                bytes = asset.bytes,
                accent = asset.accent,
                apiSource = asset.apiSource,
                remoteUrl = asset.remoteUrl,
                matchedSpokenForm = best.spokenForm,
                durationMs = asset.durationMs,
                reused = false,
            )
        } catch (e: CancellationException) {
            temp.delete()
            throw e
        } catch (e: AudioValidationException) {
            temp.delete()
            val reason = e.message ?: "音频校验失败"
            record(query, pronunciationId, "failed", reason, candidate = best)
            return AudioFetchOutcome.Failed(reason)
        } catch (e: AudioTooLargeException) {
            temp.delete()
            val reason = "音频超过 ${maxBytes / 1024 / 1024} MiB 上限：${e.message}"
            record(query, pronunciationId, "failed", reason, candidate = best)
            return AudioFetchOutcome.Failed(reason)
        } catch (e: HttpStatusException) {
            temp.delete()
            val reason = "HTTP ${e.statusCode}：${best.url}"
            record(query, pronunciationId, "failed", reason, candidate = best)
            return AudioFetchOutcome.Failed(reason)
        } catch (e: IOException) {
            temp.delete()
            val reason = "下载失败：${e.message}"
            record(query, pronunciationId, "failed", reason, candidate = best)
            return AudioFetchOutcome.Failed(reason)
        } catch (e: Exception) {
            temp.delete()
            val reason = "下载/入库异常：${e.message}"
            record(query, pronunciationId, "failed", reason, candidate = best)
            return AudioFetchOutcome.Failed(reason)
        }
    }

    /** 按需下载（`PronunciationService.downloadFor` 的底层）。发音暂停时不发起网络查询。 */
    suspend fun downloadFor(pronunciationId: String): AudioFetchOutcome =
        if (AudioFeatureGate.pronunciationEnabled) {
            ensureAudio(pronunciationId)
        } else {
            AudioFetchOutcome.Failed("发音功能已暂停")
        }

    // ── 离线播放 ──

    /**
     * 离线可播放的本地文件。**只查磁盘，不发任何网络请求**；缓存缺失就返回 null。
     */
    suspend fun localRecordingFile(pronunciationId: String): File? = withContext(Dispatchers.IO) {
        db.audioDao().assetsForPronunciation(pronunciationId)
            .asSequence()
            .filter { it.accent == AccentTag.EN_US.code && it.formatVerified }
            .map { mediaStore.fileFor(it.relativePath) }
            .firstOrNull { it.isFile && it.length() > 0L }
    }

    // ── 批量下载 ──

    /**
     * 按词库批量下载。返回句柄：`progress` 可观察、`cancel()` 可中断、`retryFailures()` 只重跑失败项。
     */
    suspend fun downloadDeck(
        deckId: String,
        onProgress: ((DownloadProgress) -> Unit)? = null,
    ): DownloadHandle {
        if (!AudioFeatureGate.pronunciationEnabled) {
            val progress = MutableStateFlow(DownloadProgress(total = 0, state = DownloadState.IDLE))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            return DownloadHandle(
                progress = progress,
                job = Job().apply { complete() },
                retry = {},
                markCancelled = {},
                scope = scope,
            )
        }
        val rows = withContext(Dispatchers.IO) { db.audioDao().deckPronunciationRows(deckId) }
        val pronunciationIds = rows.map { it.pronunciationId }.distinct()
        val progress = MutableStateFlow(
            DownloadProgress(total = rows.size, state = DownloadState.RUNNING),
        )
        val job = scope.launch {
            runDeck(rows) { update ->
                progress.update(update)
                onProgress?.invoke(progress.value)
            }
            progress.update { it.copy(state = DownloadState.COMPLETED, currentWord = null) }
            onProgress?.invoke(progress.value)
        }
        return DownloadHandle(
            progress = progress.asStateFlow(),
            job = job,
            retry = { retryFailures(deckId, onProgress) },
            markCancelled = { markDeckCancelled(pronunciationIds) },
            scope = scope,
        )
    }

    private suspend fun runDeck(
        rows: List<DeckPronunciationRow>,
        publish: ((DownloadProgress) -> DownloadProgress) -> Unit,
    ) {
        rows.forEach { row ->
            publish { it.copy(currentWord = row.word) }
            val outcome = try {
                ensureAudio(row.pronunciationId)
            } catch (e: CancellationException) {
                // 用户取消必须真的停：不能把取消吞成「失败」，继续跑后面的行。
                throw e
            } catch (e: Exception) {
                AudioFetchOutcome.Failed("下载异常：${e.message}")
            }
            publish { current ->
                when (outcome) {
                    is AudioFetchOutcome.Cached -> if (outcome.reused) {
                        current.copy(done = current.done + 1, skipped = current.skipped + 1)
                    } else {
                        current.copy(done = current.done + 1, bytes = current.bytes + outcome.bytes)
                    }
                    is AudioFetchOutcome.Unavailable -> current.copy(failed = current.failed + 1)
                    is AudioFetchOutcome.Failed -> current.copy(failed = current.failed + 1)
                }
            }
        }
    }

    /** 重跑当前词库里失败的项（R2-03：只重试 FAILED，CANCELLED/DONE 都不碰）。 */
    suspend fun retryFailures(deckId: String, onProgress: ((DownloadProgress) -> Unit)? = null): Int {
        val failedRows = withContext(Dispatchers.IO) {
            val failedIds = db.audioDao().failedTasks().map { it.pronunciationId }.toSet()
            db.audioDao().deckPronunciationRows(deckId).filter { it.pronunciationId in failedIds }
        }
        failedRows.forEach { row ->
            try {
                ensureAudio(row.pronunciationId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 失败项保留 FAILED 状态，等下次重试。
            }
            onProgress?.invoke(DownloadProgress(total = failedRows.size, state = DownloadState.RUNNING))
        }
        return failedRows.size
    }

    /** 断点恢复：进程重启后把残留任务（PENDING / 残留 DOWNLOADING）继续跑完；永不恢复 CANCELLED。 */
    suspend fun resumePendingDownloads(): List<AudioFetchOutcome> {
        if (!AudioFeatureGate.pronunciationEnabled) return emptyList()
        return resumeResumableTasks()
    }

    /**
     * R2-03 / F4：网络恢复时的受限恢复。等于一次 resume，只跑 PENDING/DOWNLOADING 且非 CANCELLED。
     *
     * 单飞：重复触发时若上一趟还在跑，直接返回空结果、不叠加第二趟；跑完才允许下一次触发。
     * WorkManager 的 `NetworkType.CONNECTED` 约束 + 唯一工作名（KEEP）负责在调度层去重，
     * 这里负责进程内的并发去重。
     */
    suspend fun onNetworkAvailable(): List<AudioFetchOutcome> {
        if (!AudioFeatureGate.pronunciationEnabled) return emptyList()
        val skip = networkResumeMutex.withLock {
            if (networkResumeRunning) {
                true
            } else {
                networkResumeRunning = true
                false
            }
        }
        if (skip) return emptyList()
        try {
            return resumeResumableTasks()
        } finally {
            networkResumeMutex.withLock { networkResumeRunning = false }
        }
    }

    private suspend fun resumeResumableTasks(): List<AudioFetchOutcome> = withContext(Dispatchers.IO) {
        val dao = db.audioDao()
        val results = mutableListOf<AudioFetchOutcome>()

        // 分块读取任务快照（避免一次性把超大任务表装进内存，也避免整批 id IN 超 999 上限），
        // 再逐条恢复：每条 ensureAudio 只按 pronunciationId 精确落库，不拼大 IN。
        val pendingIds = mutableListOf<String>()
        var offset = 0
        while (true) {
            val batch = dao.resumableTasksPage(limit = resumeBatchSize, offset = offset)
            if (batch.isEmpty()) break
            pendingIds += batch.map { it.pronunciationId }
            if (batch.size < resumeBatchSize) break
            offset += batch.size
        }

        pendingIds.distinct().forEach { pronunciationId ->
            val task = dao.taskFor(pronunciationId) ?: return@forEach
            if (task.state == "DOWNLOADING") {
                dao.updateTask(task.copy(state = "PENDING", updatedAtUtcMillis = nowUtcMillis()))
            }
            results += try {
                ensureAudio(pronunciationId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AudioFetchOutcome.Failed("恢复失败：${e.message}")
            }
        }
        results
    }

    // ── 清理 ──

    /**
     * 清空所有「在线下载」的缓存：先删关联，再删媒体记录，再删文件，最后清任务表。
     * 导入的媒体与用户手动替换的音频（`cacheOrigin='imported'`）不受影响。
     *
     * @return 释放的字节数。
     */
    suspend fun clearDownloadedCache(): Long = withContext(Dispatchers.IO) {
        val dao = db.audioDao()
        var freed = 0L
        dao.downloadedAssets().forEach { asset ->
            dao.deleteLinksForAsset(asset.id)
            val file = mediaStore.fileFor(asset.relativePath)
            freed += file.length().takeIf { it > 0L } ?: asset.bytes
            dao.deleteAssetRow(asset.id)
            file.delete()
        }
        dao.clearTasks()
        mediaStore.clearTempFiles()
        freed
    }

    // ── 手动替换 ──

    /**
     * 用户手动替换某读音的音频。
     *
     * 策略（写清楚，避免以后含糊）：
     *  - 用户文件按 `cacheOrigin='imported'`、`provenance='manual-replace'` 入库，
     *    因此「清理下载缓存」不会删掉用户自己的文件；
     *  - 口音必须由用户显式声明（默认美式）。声明成非美式/未知时**不切换默认绑定**并返回原因，
     *    绝不偷偷把英式文件挂到美式读音上；
     *  - 替换前的旧音频保留为**非默认**绑定，方便回退；清缓存时才一起清掉。
     */
    suspend fun replaceAudio(
        pronunciationId: String,
        source: File,
        declaredAccent: AccentTag = AccentTag.EN_US,
    ): AudioFetchOutcome = withContext(Dispatchers.IO) {
        if (!source.isFile) {
            return@withContext AudioFetchOutcome.Failed("文件不存在：${source.absolutePath}")
        }
        source.inputStream().use { stream -> replaceAudio(pronunciationId, stream, declaredAccent) }
    }

    suspend fun replaceAudio(
        pronunciationId: String,
        input: InputStream,
        declaredAccent: AccentTag = AccentTag.EN_US,
    ): AudioFetchOutcome = withContext(Dispatchers.IO) {
        val pronunciation = db.pronunciationDao().byId(pronunciationId)
            ?: return@withContext AudioFetchOutcome.Failed("读音记录不存在：$pronunciationId")
        val lexeme = db.lexemeDao().byId(pronunciation.lexemeId)
            ?: return@withContext AudioFetchOutcome.Failed("词条记录不存在：${pronunciation.lexemeId}")
        if (declaredAccent != AccentTag.EN_US) {
            return@withContext AudioFetchOutcome.Unavailable(
                "用户声明的口音是 ${declaredAccent.code}，不是美式，未切换默认绑定",
            )
        }
        val temp = mediaStore.tempFile("manual")
        try {
            temp.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) {
                        throw AudioTooLargeException("手动替换的音频超过 ${maxBytes / 1024 / 1024} MiB 上限")
                    }
                    out.write(buffer, 0, read)
                }
            }
            val inspection = AudioFormatInspector.inspect(temp)
            if (inspection !is InspectionResult.Valid) {
                val why = (inspection as InspectionResult.Invalid).reason
                throw AudioValidationException("手动替换的音频格式非法：$why")
            }
            val format = inspection.format
            var decodeInfo: AudioDecodeInfo? = null
            if (decoder.canDecode) {
                decodeInfo = try {
                    decoder.probe(temp)
                } catch (e: UndecodableAudioException) {
                    throw AudioValidationException("手动替换的音频无法解码：${e.message}")
                }
            }
            val asset = mediaStore.save(
                bytes = temp.readBytes(),
                mime = format.mime,
                extension = format.extension,
                sourcePage = null,
                author = "用户本地文件（手动替换）",
                license = "未声明（用户自备）",
                licenseUrl = null,
                modifications = null,
                provenance = "manual-replace:${inspection.detail}",
                verificationStatus = VerificationStatus.SOURCE_CHECKED,
                apiSource = "manual",
                accent = AccentTag.EN_US.code,
                formatVerified = true,
                durationMs = decodeInfo?.durationMs ?: AudioFormatInspector.oggDurationMs(temp),
                sampleRateHz = decodeInfo?.sampleRateHz,
                channels = decodeInfo?.channels,
                remoteUrl = null,
                cacheOrigin = "imported",
            )
            val pronunciationIndex = db.pronunciationDao().forLexeme(lexeme.id)
                .sortedBy { it.ipaUs }
                .indexOfFirst { it.id == pronunciationId }
                .takeIf { it >= 0 }
            db.audioDao().clearDefaultLinks(pronunciationId)
            mediaStore.link(
                pronunciationId = pronunciationId,
                assetId = asset.id,
                isDefault = true,
                entryIndex = null,
                pronunciationIndex = pronunciationIndex,
                matchedSpokenForm = pronunciation.spokenForm ?: lexeme.displayText,
                matchReason = "manual-replace：用户手动替换（口音由用户声明确认为 en-US）",
            )
            AudioFetchOutcome.Cached(
                pronunciationId = pronunciationId,
                assetId = asset.id,
                relativePath = asset.relativePath,
                sha256 = asset.sha256,
                bytes = asset.bytes,
                accent = asset.accent,
                apiSource = asset.apiSource,
                remoteUrl = null,
                matchedSpokenForm = pronunciation.spokenForm ?: lexeme.displayText,
                durationMs = asset.durationMs,
                reused = false,
            )
        } catch (e: AudioValidationException) {
            AudioFetchOutcome.Failed(e.message ?: "手动替换失败")
        } catch (e: AudioTooLargeException) {
            AudioFetchOutcome.Failed(e.message ?: "手动替换的文件过大")
        } catch (e: Exception) {
            AudioFetchOutcome.Failed("手动替换失败：${e.message}")
        } finally {
            temp.delete()
        }
    }

    // ── 内部工具 ──

    /** 该词条是否有多个不同 IPA（>1 → 歧义读音，异音同形词）。 */
    suspend fun isAmbiguousReading(lexemeId: String): Boolean {
        val counts = db.audioDao().ipaCountsForLexemes(listOf(lexemeId))
        return (counts.firstOrNull { it.lexemeId == lexemeId }?.ipaCount ?: 0) > 1
    }

    /** 可用缓存：文件在磁盘上 + 格式已校验 + 明确美式。 */
    suspend fun existingUsableAsset(pronunciationId: String): MediaAssetEntity? =
        withContext(Dispatchers.IO) {
            db.audioDao().assetsForPronunciation(pronunciationId).firstOrNull { asset ->
                asset.accent == AccentTag.EN_US.code &&
                    asset.formatVerified &&
                    mediaStore.exists(asset.relativePath)
            }
        }

    /** R2-03：把词库批量下载里尚未完成的任务标记为 CANCELLED（只改 PENDING/DOWNLOADING）。 */
    private suspend fun markDeckCancelled(pronunciationIds: List<String>) {
        if (pronunciationIds.isEmpty()) return
        val dao = db.audioDao()
        val now = nowUtcMillis()
        pronunciationIds.distinct().chunked(500).forEach { chunk ->
            dao.cancelTasksForPronunciations(chunk, "用户取消批量下载", now)
        }
    }

    private suspend fun markTask(
        pronunciationId: String,
        word: String,
        state: String,
        error: String?,
    ) {
        val dao = db.audioDao()
        val now = nowUtcMillis()
        val existing = dao.taskFor(pronunciationId)
        dao.upsertTask(
            AudioDownloadTaskEntity(
                id = existing?.id ?: UUID.randomUUID().toString(),
                pronunciationId = pronunciationId,
                word = word,
                remoteUrl = existing?.remoteUrl,
                apiSource = existing?.apiSource,
                state = state,
                attempts = if (state == "DOWNLOADING") {
                    (existing?.attempts ?: 0) + 1
                } else {
                    existing?.attempts ?: 0
                },
                lastError = error,
                createdAtUtcMillis = existing?.createdAtUtcMillis ?: now,
                updatedAtUtcMillis = now,
            ),
        )
    }

    private fun record(
        query: AudioQuery,
        pronunciationId: String,
        status: String,
        detail: String?,
        candidate: AudioCandidate? = null,
        asset: MediaAssetEntity? = null,
        rejectedCandidates: List<RejectedCandidate> = emptyList(),
    ) {
        evidence.record(
            AudioEvidenceRecord(
                word = query.word,
                pronunciationId = pronunciationId,
                spokenForm = query.spokenForm,
                ipaUs = query.ipaUs,
                status = status,
                apiSource = asset?.apiSource ?: candidate?.apiSource,
                url = asset?.remoteUrl ?: candidate?.url,
                sourcePage = asset?.sourcePage ?: candidate?.sourcePage,
                author = asset?.author ?: candidate?.author,
                license = asset?.license ?: candidate?.license,
                licenseUrl = asset?.licenseUrl ?: candidate?.licenseUrl,
                bytes = asset?.bytes ?: candidate?.bytes,
                sha256 = asset?.sha256,
                accent = asset?.accent ?: candidate?.accent?.code,
                durationMs = asset?.durationMs,
                localFile = asset?.relativePath,
                detail = detail,
                rejected = rejectedCandidates.map { "${it.candidate.url} → ${it.reason}" },
            ),
        )
    }

    companion object {
        /**
         * 生产装配入口（给 `AppContainer` 用，省得它拼一堆参数）。
         *
         * 白名单、UA、8 MiB 上限、来源顺序（Commons 优先，Free Dictionary 兜底）都在这里定死；
         * 解码探针用 Android 实现，因此 `durationMs` 是真实解码结果。
         */
        fun production(
            db: RecallDatabase,
            mediaStore: MediaStore,
            evidence: AudioEvidenceRecorder = NoopEvidenceRecorder,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            fetcherFactory: () -> HttpFetcher = {
                HttpFetcher(
                    engine = com.mustayot.recall.pronunciation.net.JdkHttpEngine(),
                    allowedHosts = HttpFetcher.DEFAULT_ALLOWED_HOSTS,
                )
            },
        ): AudioCacheRepository {
            val fetcher = fetcherFactory()
            return AudioCacheRepository(
                db = db,
                mediaStore = mediaStore,
                fetcher = fetcher,
                sources = listOf(
                    com.mustayot.recall.pronunciation.remote.WikimediaCommonsSource(fetcher),
                    com.mustayot.recall.pronunciation.remote.FreeDictionarySource(fetcher),
                ),
                decoder = com.mustayot.recall.pronunciation.media.AndroidMediaDecoderProbe(),
                evidence = evidence,
                scope = scope,
            )
        }
    }
}
