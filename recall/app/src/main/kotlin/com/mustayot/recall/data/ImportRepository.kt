package com.mustayot.recall.data

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import com.mustayot.recall.core.domain.LexemeKind
import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.domain.SourceRef
import com.mustayot.recall.core.domain.SynonymNote
import com.mustayot.recall.core.domain.VerificationStatus
import com.mustayot.recall.core.flashdeck.FlashdeckException
import com.mustayot.recall.core.flashdeck.FlashdeckFileEntry
import com.mustayot.recall.core.flashdeck.FlashdeckLimits
import com.mustayot.recall.core.flashdeck.FlashdeckManifest
import com.mustayot.recall.core.flashdeck.FlashdeckPronunciationLink
import com.mustayot.recall.core.flashdeck.FlashdeckReader
import com.mustayot.recall.core.flashdeck.MediaFormat
import com.mustayot.recall.core.importing.ConflictResolution
import com.mustayot.recall.core.importing.EntryTooLarge
import com.mustayot.recall.core.importing.ExistingSense
import com.mustayot.recall.core.importing.ImportDocument
import com.mustayot.recall.core.importing.ImportEntry
import com.mustayot.recall.core.importing.ImportError
import com.mustayot.recall.core.importing.ImportErrorCode
import com.mustayot.recall.core.importing.ImportLimits
import com.mustayot.recall.core.importing.ImportPreview
import com.mustayot.recall.core.importing.ImportPreviewBuilder
import com.mustayot.recall.core.importing.ImportProtocol
import com.mustayot.recall.core.importing.ImportPromptGuard
import com.mustayot.recall.core.importing.ImportPronunciation
import com.mustayot.recall.core.importing.ImportSourceRef
import com.mustayot.recall.core.importing.ImportSynonymNote
import com.mustayot.recall.core.importing.ImportValidator
import com.mustayot.recall.core.importing.PreviewDecision
import com.mustayot.recall.core.importing.PromptIssue
import com.mustayot.recall.core.importing.PromptIssueAction
import com.mustayot.recall.core.importing.ValidationOutcome
import com.mustayot.recall.core.importing.toImportError
import com.mustayot.recall.core.text.TextNormalization
import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.db.ExportMedia
import com.mustayot.recall.data.db.ExportSense
import com.mustayot.recall.data.db.ImportBatchEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SensePronunciationEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 报告里的一条提示问题（可直接序列化进 `import_batches.reportJson`）。 */
@Serializable
data class PromptIssueReport(
    val entryIndex: Int,
    val word: String,
    val field: String,
    val verdict: String,
    val reason: String,
    val action: String,
)

@Serializable
data class ImportReport(
    val deckId: String,
    val deckName: String,
    val createdSenses: Int,
    val linkedExisting: Int,
    val skippedDuplicates: Int,
    val corrected: Int,
    val mediaImported: Int,
    val conflictsResolved: Int,
    val messages: List<String>,
    /** R05：本次落库的 (pronunciationId, mediaAssetId) 关联行数（不是"条目的音频数"）。 */
    val audioLinks: Int = 0,
    /** R06：被标记为待修正（卡片已暂停、不进正式队列）的词义数。 */
    val needsFixSenses: Int = 0,
    /** R06：提示问题的逐条明细（拒绝时也会带出来）。 */
    val promptIssues: List<PromptIssueReport> = emptyList(),
)

sealed interface ImportResult {
    data class NeedsPreview(
        val document: ImportDocument,
        val preview: ImportPreview,
        val fingerprint: String,
        /** 提示问题明细；`MARK_NEEDS_FIX` 模式下这些词义进待修正清单。 */
        val promptIssues: List<PromptIssueReport> = emptyList(),
        /** 包里实际可用的音频条数（`.flashdeck` 才有）。 */
        val audioCount: Int = 0,
    ) : ImportResult

    data class Rejected(val errors: List<ImportError>) : ImportResult

    data class DuplicateFile(val previousReportJson: String) : ImportResult

    data class Committed(val report: ImportReport) : ImportResult
}

/** 音频字节的来源：内存或临时文件（临时文件让"200 个 4 MiB 条目"不会同时驻留）。 */
sealed interface AudioPayload {
    fun read(): ByteArray

    class Bytes(private val bytes: ByteArray) : AudioPayload {
        override fun read(): ByteArray = bytes
    }

    class FileRef(private val file: File) : AudioPayload {
        override fun read(): ByteArray = file.readBytes()
    }
}

/**
 * 一条音频与「某个条目的某个读音」的绑定（R05）。
 *
 * 注意这是 **(entryIndex, pronunciationIndex) → 一条音频** 的明细行，
 * **不是** `Map<entryIndex, audio>`：同一个词条的两个读音各有一条绑定，
 * 落库后是两行 `pronunciation_media(pronunciationId, mediaAssetId)`。
 */
class AudioBinding(
    val entryIndex: Int,
    val pronunciationIndex: Int,
    val payload: AudioPayload,
    /** 实测音频容器（由 Reader 嗅探得到；为空时提交阶段再嗅一次）。 */
    val format: MediaFormat.AudioKind? = null,
    val sourcePage: String? = null,
    val author: String? = null,
    val license: String? = null,
    val licenseUrl: String? = null,
    /** 该音频实际朗读的词形（`read` / `read-past`），用于确认异音同形词的读音。 */
    val matchedSpokenForm: String? = null,
    val matchReason: String? = null,
    val apiSource: String = "import",
    val accent: String? = "en-US",
    val durationMs: Long? = null,
    val sampleRateHz: Int? = null,
    val channels: Int? = null,
    val remoteUrl: String? = null,
)

/**
 * Import pipeline: validate → preview (conflict detection only, no writes) → commit in one transaction.
 * A cancelled or failing commit leaves no half-written deck behind (contract P2-02).
 *
 * R1 整改（导入单元 R03/R05/R06）：
 *  - 预览可以走字符串（粘贴）或流（文件），流式路径全程按字节限额读取，**不整体缓冲**；
 *  - `.flashdeck` 的音频通过 [FlashdeckReader.readStreaming] 逐条落到临时文件，提交时逐条入库，
 *    每个 (entryIndex, pronunciationIndex) 各自的音频与授权字段分别绑定到各自 `pronunciations.id`；
 *  - 提示泄露答案 / 无消歧语境由 [ImportPromptGuard] 判定，处置可选 `REJECT`（默认）或 `MARK_NEEDS_FIX`；
 *  - 提交失败时数据库回滚，同时删掉本次新写入的媒体文件，不留半成品。
 */
class ImportRepository(
    private val db: RecallDatabase,
    private val catalog: CatalogRepository,
    private val mediaStore: MediaStore,
    private val timeProvider: TimeProvider,
    private val idFactory: () -> String = { UUID.randomUUID().toString() },
) {
    private val reportJson = Json { prettyPrint = true; encodeDefaults = true }

    /** 待修正标记：写进 `senses.sourcesJson` 的保留来源类型。 */
    val pendingFixMarker: String get() = PENDING_FIX_SOURCE

    // ------------------------------------------------------------------ 预览

    /** Validates and previews a JSON document（粘贴/文本路径）。Nothing is written. */
    suspend fun previewJson(
        rawText: String,
        byteSize: Long = rawText.toByteArray(Charsets.UTF_8).size.toLong(),
        promptMode: PromptIssueAction = PromptIssueAction.REJECT,
    ): ImportResult {
        return when (val outcome = ImportValidator.parse(rawText, byteSize)) {
            is ValidationOutcome.Failure -> ImportResult.Rejected(outcome.errors)
            is ValidationOutcome.Success ->
                finishPreview(outcome.document, sha256Hex(rawText.toByteArray(Charsets.UTF_8)), promptMode, 0)
        }
    }

    /**
     * 流式预览（R03）：文档从流里分块读取并校验，绝不 `readBytes()` 后判断大小。
     * [openStream] 会被多次调用，必须每次返回从头开始的新流。
     */
    suspend fun previewStream(
        openStream: () -> InputStream,
        declaredBytes: Long? = null,
        promptMode: PromptIssueAction = PromptIssueAction.REJECT,
    ): ImportResult {
        val outcome = try {
            ImportValidator.parseStream(openStream, declaredBytes)
        } catch (e: EntryTooLarge) {
            return ImportResult.Rejected(listOf(e.toImportError()))
        }
        return when (outcome) {
            is ValidationOutcome.Failure -> ImportResult.Rejected(outcome.errors)
            is ValidationOutcome.Success -> {
                val fingerprint = hashStream(openStream)
                finishPreview(outcome.document, fingerprint, promptMode, 0)
            }
        }
    }

    /** Reads a `.flashdeck` package, returning the embedded deck document and audio payloads（兼容旧调用点）。 */
    fun readFlashdeck(openStream: () -> InputStream): FlashdeckReader.Result = FlashdeckReader().read(openStream)

    /**
     * 预览一个 `.flashdeck` 包：**不写库、不落媒体**，只做校验 + 冲突检测 + 提示判定。
     *
     * 音频在读取过程中被逐条校验（大小 / 哈希 / 真实魔数）后**直接丢弃**，不落临时文件——
     * 预览只需要知道"有几条可用音频"，不需要字节。
     * 用户确认后由调用方再调 [importFlashdeck]（同一个 [openStream] 工厂会被再次调用）。
     *
     * @param promptMode 提示问题的处置口径。`REJECT`（默认）下只要有词条泄露答案或缺消歧语境就整份拒绝；
     *        `MARK_NEEDS_FIX` 下返回 `NeedsPreview`，并在 `promptIssues` 里标出将被标记待修正的词条。
     */
    suspend fun previewFlashdeck(
        openStream: () -> InputStream,
        promptMode: PromptIssueAction = PromptIssueAction.REJECT,
    ): ImportResult {
        val streamed = try {
            FlashdeckReader().readStreaming(openStream)
        } catch (e: FlashdeckException) {
            return ImportResult.Rejected(listOf(ImportError(ImportErrorCode.BAD_PACKAGE, e.message ?: "包不合法")))
        } catch (e: EntryTooLarge) {
            return ImportResult.Rejected(listOf(e.toImportError()))
        }

        val outcome = ImportValidator.parseStream(open = { streamed.deckBytes.inputStream() })
        val document = when (outcome) {
            is ValidationOutcome.Failure -> return ImportResult.Rejected(outcome.errors)
            is ValidationOutcome.Success -> outcome.document
        }
        return finishPreview(
            document = document,
            fingerprint = sha256Hex(streamed.deckBytes),
            promptMode = promptMode,
            audioCount = streamed.audio.size,
        )
    }

    private suspend fun finishPreview(
        document: ImportDocument,
        fingerprint: String,
        promptMode: PromptIssueAction,
        audioCount: Int,
    ): ImportResult {
        val previous = db.importBatchDao().byFingerprint(fingerprint)
        if (previous != null) return ImportResult.DuplicateFile(previous.reportJson)

        val existing = existingSenses(document)
        val preview = ImportPreviewBuilder.build(document, existing)
        val issues = promptIssuesFor(document, preview, existing, promptMode)
        if (promptMode == PromptIssueAction.REJECT && issues.isNotEmpty()) {
            return ImportResult.Rejected(issues.map { it.toError() })
        }
        return ImportResult.NeedsPreview(
            document = document,
            preview = preview,
            fingerprint = fingerprint,
            promptIssues = issues.map { it.toReport() },
            audioCount = audioCount,
        )
    }

    /**
     * 提示安全判定（R06 导入侧）。
     *
     * 精确重复（`ExactDuplicate`）的条目不会新建任何卡片，因此不参与提示判定——
     * 否则「同一个文件导入两次」会因为词库里已经有该词形而误报"多义词缺语境"。
     */
    private fun promptIssuesFor(
        document: ImportDocument,
        preview: ImportPreview,
        existing: List<ExistingSense>,
        mode: PromptIssueAction,
    ): List<PromptIssue> {
        val exactDuplicateIndexes = preview.entries
            .filter { it.decision is PreviewDecision.ExactDuplicate }
            .map { it.index }
            .toSet()
        return ImportPromptGuard.inspect(document, existing, mode).filterNot { it.entryIndex in exactDuplicateIndexes }
    }

    suspend fun existingSenses(): List<ExistingSense> = existingSenses(null)

    private suspend fun existingSenses(document: ImportDocument?): List<ExistingSense> {
        val words = document?.entries?.mapTo(hashSetOf()) { TextNormalization.normalizedKey(it.word) }
        val ids = document?.entries?.mapNotNullTo(hashSetOf()) { it.senseId?.lowercase() }.orEmpty()
        return db.withReadTransaction {
            val dao = db.importDao()
            // Normalize the original spelling, including legacy/restored data. All parts of
            // speech count for ambiguity, and a stable ID can match even after a rename.
            val matches = linkedMapOf<String, String>()
            for (key in dao.activeSenseKeys()) {
                val word = TextNormalization.normalizedKey(key.word)
                if (words == null || word in words || (ids.isNotEmpty() && key.senseId.lowercase() in ids)) {
                    matches[key.senseId] = word
                }
            }
            matches.keys.chunked(QUERY_BATCH_SIZE).flatMap { batch ->
                dao.senseDetails(batch).map { sense ->
                    val word = matches.getValue(sense.senseId)
                    val meaning = TextNormalization.normalizedKey(sense.meaningZh)
                    ExistingSense(
                        senseId = sense.senseId,
                        lexemeId = sense.lexemeId,
                        normalizedWord = word,
                        pos = PartOfSpeech.fromCode(sense.pos),
                        normalizedMeaningZh = meaning,
                        contentFingerprint = ImportPreviewBuilder.fingerprint(
                            word, sense.pos, meaning, sense.definitionEn, sense.readings.orEmpty(),
                        ),
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------------ .flashdeck 一步导入

    /**
     * 流式导入一个 `.flashdeck` 包（R03 + R05）。
     *
     * 音频字节在读取过程中**逐条落到临时文件**，Reader 自己不保留字节；提交阶段再逐条读回入库，
     * 因此无论包里有多少条音频，堆上同时只有一条（≤ 8 MiB）。事务结束（无论成败）都会删掉临时文件。
     *
     * @param resolutions 每条冲突条目的人工决策（缺省按「新建词义」的保守默认）。
     * @param promptMode 提示问题（泄露答案 / 多义词缺消歧语境）的处置口径：
     *  - [PromptIssueAction.REJECT]（**默认**）：只要命中就整份拒绝，返回 `Rejected`，
     *    错误码为 `PROMPT_LEAKS_ANSWER` / `PROMPT_MISSING_CONTEXT`，一个字都不写库；
     *  - [PromptIssueAction.MARK_NEEDS_FIX]：照常导入，但命中的词义被打上待修正标记
     *    （`senses.sourcesJson` 追加 `recall.import.pendingFix`），**并暂停它名下所有卡片**
     *    （`cards.pausedAtUtcMillis` 非空即被正式队列过滤），同时计入报告 `needsFixSenses`
     *    与 [pendingFixSenseIds]。
     * @param sourceName 来源文件名，写进导入批次用于追溯。
     */
    suspend fun importFlashdeck(
        openStream: () -> InputStream,
        resolutions: Map<Int, ConflictResolution> = emptyMap(),
        promptMode: PromptIssueAction = PromptIssueAction.REJECT,
        sourceName: String? = null,
    ): ImportResult {
        val tempFiles = mutableListOf<File>()
        try {
            val staged = LinkedHashMap<String, File>()
            val streamed = try {
                FlashdeckReader().readStreaming(openStream) { blob, stream ->
                    val temp = mediaStore.tempFile("flashdeck")
                    temp.outputStream().use { out -> stream.copyTo(out, ImportLimits.READ_CHUNK_BYTES) }
                    staged[blob.path] = temp
                    tempFiles += temp
                }
            } catch (e: FlashdeckException) {
                return ImportResult.Rejected(listOf(ImportError(ImportErrorCode.BAD_PACKAGE, e.message ?: "包不合法")))
            } catch (e: EntryTooLarge) {
                return ImportResult.Rejected(listOf(e.toImportError()))
            }

            val outcome = ImportValidator.parseStream(open = { streamed.deckBytes.inputStream() })
            val document = when (outcome) {
                is ValidationOutcome.Failure -> return ImportResult.Rejected(outcome.errors)
                is ValidationOutcome.Success -> outcome.document
            }

            val fingerprint = sha256Hex(streamed.deckBytes)
            val previous = db.importBatchDao().byFingerprint(fingerprint)
            if (previous != null) return ImportResult.DuplicateFile(previous.reportJson)

            val existing = existingSenses(document)
            val preview = ImportPreviewBuilder.build(document, existing)
            val issues = promptIssuesFor(document, preview, existing, promptMode)
            if (promptMode == PromptIssueAction.REJECT && issues.isNotEmpty()) {
                return ImportResult.Rejected(issues.map { it.toError() })
            }

            val bindings = buildBindings(streamed, staged)
            return commit(
                document = document,
                preview = preview,
                fingerprint = fingerprint,
                resolutions = resolutions,
                sourceName = sourceName,
                bindings = bindings,
                promptMode = promptMode,
                promptIssues = issues,
            )
        } finally {
            tempFiles.forEach { it.delete() }
        }
    }

    /**
     * 把 manifest 的 `pronunciations` 明细转成「一条音频 = 一个 (entryIndex, pronunciationIndex)」的绑定列表。
     *
     * 没有登记关联的音频**不会被猜着绑**：直接报错（R05 要求关联可追溯，不允许按拼写/顺序猜读音）。
     */
    private fun buildBindings(
        streamed: FlashdeckReader.Streamed,
        staged: Map<String, File>,
    ): List<AudioBinding> {
        val linksByPath = streamed.manifest.pronunciations.groupBy { it.audioPath }
        val bindings = mutableListOf<AudioBinding>()
        for (blob in streamed.audio) {
            val file = staged[blob.path]
                ?: throw FlashdeckException(
                    com.mustayot.recall.core.flashdeck.FlashdeckProblem.MissingFile(blob.path),
                )
            val links = linksByPath[blob.path]
                ?: throw FlashdeckException(
                    com.mustayot.recall.core.flashdeck.FlashdeckProblem.BadManifest(
                        "音频 ${blob.path} 没有在 manifest.pronunciations 里登记关联词条/读音",
                    ),
                )
            for (link in links) {
                bindings += AudioBinding(
                    entryIndex = link.entryIndex,
                    pronunciationIndex = link.pronunciationIndex,
                    payload = AudioPayload.FileRef(file),
                    format = blob.format,
                    sourcePage = link.sourcePage,
                    author = link.author,
                    license = link.license,
                    licenseUrl = link.licenseUrl,
                    matchedSpokenForm = link.spokenForm,
                    matchReason = link.matchReason ?: "manifest.pronunciations",
                    apiSource = link.apiSource ?: "import",
                    accent = "en-US",
                    durationMs = link.durationMs,
                    sampleRateHz = link.sampleRateHz,
                    channels = link.channels,
                )
            }
        }
        return bindings
    }

    // ------------------------------------------------------------------ 提交

    /**
     * Commits a previewed import. [resolutions] holds a human decision per conflicting entry index;
     * entries without an explicit resolution keep the safe default (link existing / create new sense).
     *
     * @param audio 旧调用点（UI）传来的 `Map<条目下标, 音频>`：只能表达「每个条目一条音频」，
     *        会被当成该条目 **第 0 个读音** 的绑定。多读音必须走 [AudioBinding] 列表（R05）。
     */
    suspend fun commit(
        document: ImportDocument,
        preview: ImportPreview,
        fingerprint: String,
        resolutions: Map<Int, ConflictResolution> = emptyMap(),
        sourceName: String? = null,
        audio: Map<Int, ByteArray> = emptyMap(),
        bindings: List<AudioBinding> = emptyList(),
        promptMode: PromptIssueAction = PromptIssueAction.REJECT,
        promptIssues: List<PromptIssue>? = null,
    ): ImportResult {
        val allBindings = bindings.toMutableList()
        audio.forEach { (entryIndex, bytes) ->
            allBindings += AudioBinding(
                entryIndex = entryIndex,
                pronunciationIndex = 0,
                payload = AudioPayload.Bytes(bytes),
                matchReason = "legacy-single-audio",
            )
        }
        val bindingsByEntry = allBindings.groupBy { it.entryIndex }

        val issues = promptIssues ?: promptIssuesFor(document, preview, existingSenses(document), promptMode)
        val needsFixIndexes = if (promptMode == PromptIssueAction.MARK_NEEDS_FIX) {
            issues.map { it.entryIndex }.toSet()
        } else {
            emptySet()
        }

        val writtenFiles = mutableListOf<String>()
        var committed = false
        try {
            val result = db.withWriteTransaction {
                commitInTransaction(
                    document = document,
                    preview = preview,
                    fingerprint = fingerprint,
                    resolutions = resolutions,
                    sourceName = sourceName,
                    bindingsByEntry = bindingsByEntry,
                    needsFixIndexes = needsFixIndexes,
                    issues = issues,
                    writtenFiles = writtenFiles,
                )
            }
            committed = true
            return result
        } finally {
            if (!committed) rollbackMediaFiles(writtenFiles)
        }
    }

    private suspend fun commitInTransaction(
        document: ImportDocument,
        preview: ImportPreview,
        fingerprint: String,
        resolutions: Map<Int, ConflictResolution>,
        sourceName: String?,
        bindingsByEntry: Map<Int, List<AudioBinding>>,
        needsFixIndexes: Set<Int>,
        issues: List<PromptIssue>,
        writtenFiles: MutableList<String>,
    ): ImportResult {
        val previous = db.importBatchDao().byFingerprint(fingerprint)
        if (previous != null) {
            return ImportResult.DuplicateFile(previous.reportJson)
        }

        val deckId = resolveDeckId(document)
        // O(1) decision lookup instead of scanning the preview list for every entry.
        val previewByIndex = preview.entries.associateBy { it.index }
        val issuesByIndex = issues.groupBy { it.entryIndex }
        var created = 0
        var linked = 0
        var skipped = 0
        var corrected = 0
        var mediaImported = 0
        var audioLinks = 0
        var needsFix = 0
        var conflicts = 0
        val messages = mutableListOf<String>()

        // A single US reading without a media binding is already fully handled by
        // catalog creation. Flush before other decisions so corrections, stable IDs
        // and multi-reading entries see exactly the preceding rows in this transaction.
        val pending = ArrayList<CatalogRepository.NewSense>()
        suspend fun flushNewSenses() {
            if (pending.isEmpty()) return
            catalog.createSenses(pending, setOf(deckId))
            created += pending.size
            pending.clear()
        }
        document.entries.forEachIndexed { index, entry ->
            val decision = previewByIndex.getValue(index).decision
            val entryBindings = bindingsByEntry[index].orEmpty()
            val reading = entry.pronunciations.singleOrNull()
            if (decision is PreviewDecision.CreateNew && entryBindings.isEmpty() && index !in needsFixIndexes &&
                reading?.dialect == "en-US" && reading.ipaUs.isNotBlank()
            ) {
                pending += CatalogRepository.NewSense(entry.toDraft(), entry.senseId)
                if (pending.size == CREATE_BATCH_SIZE) flushNewSenses()
                return@forEachIndexed
            }
            flushNewSenses()
            when (decision) {
                is PreviewDecision.ExactDuplicate -> {
                    catalog.addSenseToDeck(deckId, decision.existingSenseId)
                    linked++
                    skipped++
                }

                is PreviewDecision.CreateNew -> {
                    val senseId = createSenseWithReadings(entry, deckId, index, entryBindings)
                    created++
                    val bound = bindAudioBindings(senseId, entry, index, entryBindings, writtenFiles)
                    mediaImported += bound.first
                    audioLinks += bound.second
                    if (index in needsFixIndexes) {
                        needsFix++
                        markNeedsFix(senseId, issuesByIndex[index].orEmpty(), messages)
                    }
                }

                is PreviewDecision.IdConflict -> {
                    conflicts++
                    when (resolutions[index] ?: ConflictResolution.CREATE_NEW_SENSE) {
                        ConflictResolution.LINK_EXISTING -> {
                            catalog.addSenseToDeck(deckId, decision.existingSenseId)
                            linked++
                        }

                        ConflictResolution.CREATE_NEW_SENSE -> {
                            val senseId = createSenseWithReadings(entry, deckId, index, entryBindings)
                            created++
                            val bound = bindAudioBindings(senseId, entry, index, entryBindings, writtenFiles)
                            mediaImported += bound.first
                            audioLinks += bound.second
                            if (index in needsFixIndexes) {
                                needsFix++
                                markNeedsFix(senseId, issuesByIndex[index].orEmpty(), messages)
                            }
                        }

                        ConflictResolution.APPLY_CORRECTION -> {
                            catalog.updateSense(decision.existingSenseId, entry.toDraft(), EditIntent.CORRECTION)
                            catalog.addSenseToDeck(deckId, decision.existingSenseId)
                            corrected++
                        }
                    }
                    messages += "第 ${index + 1} 条（${entry.word}）与已有词义 ID 相同但内容有变化，变更字段：${
                        decision.changedFields.joinToString(",")
                    }"
                }

                is PreviewDecision.SuspectDuplicate -> {
                    conflicts++
                    when (resolutions[index] ?: ConflictResolution.CREATE_NEW_SENSE) {
                        ConflictResolution.LINK_EXISTING -> {
                            catalog.addSenseToDeck(deckId, decision.existingSenseId)
                            linked++
                        }

                        ConflictResolution.APPLY_CORRECTION -> {
                            catalog.updateSense(decision.existingSenseId, entry.toDraft(), EditIntent.CORRECTION)
                            corrected++
                        }

                        ConflictResolution.CREATE_NEW_SENSE -> {
                            val senseId = createSenseWithReadings(entry, deckId, index, entryBindings)
                            created++
                            val bound = bindAudioBindings(senseId, entry, index, entryBindings, writtenFiles)
                            mediaImported += bound.first
                            audioLinks += bound.second
                            if (index in needsFixIndexes) {
                                needsFix++
                                markNeedsFix(senseId, issuesByIndex[index].orEmpty(), messages)
                            }
                        }
                    }
                    messages += "第 ${index + 1} 条（${entry.word}）疑似重复：${decision.reason}"
                }
            }
        }

        flushNewSenses()
        val report = ImportReport(
            deckId = deckId,
            deckName = document.deck.name,
            createdSenses = created,
            linkedExisting = linked,
            skippedDuplicates = skipped,
            corrected = corrected,
            mediaImported = mediaImported,
            conflictsResolved = conflicts,
            messages = messages,
            audioLinks = audioLinks,
            needsFixSenses = needsFix,
            promptIssues = issues.map { it.toReport() },
        )

        db.importBatchDao().insert(
            ImportBatchEntity(
                id = idFactory(),
                fingerprint = fingerprint,
                importedAtUtcMillis = timeProvider.nowUtcMillis(),
                deckId = deckId,
                sourceName = sourceName,
                entriesCount = document.entries.size,
                newSenses = created,
                exactDuplicates = skipped,
                conflicts = conflicts,
                reportJson = reportJson.encodeToString(ImportReport.serializer(), report),
            ),
        )
        return ImportResult.Committed(report)
    }

    suspend fun batches(): List<ImportBatchEntity> = db.importBatchDao().all()

    /** R06：待修正清单（导入时被标记的词义 id）。 */
    suspend fun pendingFixSenseIds(): List<String> = db.importDao().senseIdsWithSourceMarker(PENDING_FIX_SOURCE)

    /**
     * 建词义 + 词义下的**全部读音**。
     *
     * `CatalogRepository.createSense` 只处理草稿里的第一个读音（UI 一次只填一个），
     * 多读音条目（异音同形词：read /riːd/ 与 /rɛd/）剩下的读音在这里补，并且逐个 `sense_pronunciations` 关联。
     * 每个读音的 `readingConfirmed` 只在「有一条音频关联并且该关联声明了读音词形」时为 true——
     * 靠拼写猜出来的读音永远不置 true（R1-A §4）。
     */
    private suspend fun createSenseWithReadings(
        entry: ImportEntry,
        deckId: String,
        entryIndex: Int,
        bindings: List<AudioBinding>,
    ): String {
        val senseId = catalog.createSense(entry.toDraft(), setOf(deckId), stableSenseId = entry.senseId)
        val sense = db.senseDao().byId(senseId) ?: return senseId

        val known = db.pronunciationDao().forSense(senseId).toMutableList()
        entry.pronunciations.forEachIndexed { pronunciationIndex, pronunciation ->
            val ipa = pronunciation.ipaUs.trim()
            val dialect = pronunciation.dialect
            val link = bindings.firstOrNull { it.pronunciationIndex == pronunciationIndex }
            val existing = known.firstOrNull { it.ipaUs == ipa && it.dialect == dialect }
            if (existing != null) {
                // 已存在（通常是 `createSense` 建的第 0 个读音）：只补「读音确认」这类元数据，
                // 而且必须用 UPDATE —— 用 REPLACE 会级联删掉它的 sense_pronunciations / pronunciation_media。
                if (link != null &&
                    (!existing.readingConfirmed || existing.readingSource == null || existing.spokenForm == null)
                ) {
                    db.importDao().updateReading(
                        pronunciationId = existing.id,
                        readingConfirmed = existing.readingConfirmed || link.matchedSpokenForm != null,
                        readingSource = existing.readingSource ?: link.sourcePage,
                        spokenForm = existing.spokenForm ?: pronunciation.spokenForm ?: link.matchedSpokenForm,
                        verificationStatus = if (existing.verificationStatus == VerificationStatus.UNVERIFIED.code &&
                            (link.sourcePage != null || link.license != null)
                        ) {
                            VerificationStatus.SOURCE_CHECKED.code
                        } else {
                            existing.verificationStatus
                        },
                    )
                }
                return@forEachIndexed
            }

            val entity = PronunciationEntity(
                id = idFactory(),
                lexemeId = sense.lexemeId,
                ipaUs = ipa,
                dialect = dialect,
                spokenForm = pronunciation.spokenForm ?: link?.matchedSpokenForm,
                sourceRefsJson = JsonCodec.encodeSources(
                    pronunciation.sources.map { SourceRef(it.type, it.url, it.note) },
                ),
                verificationStatus = if (link?.sourcePage != null || link?.license != null) {
                    VerificationStatus.SOURCE_CHECKED.code
                } else {
                    VerificationStatus.UNVERIFIED.code
                },
                readingConfirmed = link?.matchedSpokenForm != null,
                readingSource = link?.sourcePage,
            )
            db.pronunciationDao().insert(entity)
            db.pronunciationDao().linkSense(
                SensePronunciationEntity(senseId = senseId, pronunciationId = entity.id, isDefault = pronunciationIndex == 0),
            )
            known += entity
        }

        return senseId
    }

    /**
     * 把绑定逐条落库：**每一条 (pronunciationId, mediaAssetId) 一行**，并带上
     * entryIndex / pronunciationIndex / matchedSpokenForm / matchReason 与完整的授权字段。
     *
     * @return (入库媒体数, 关联行数)
     */
    private suspend fun bindAudioBindings(
        senseId: String,
        entry: ImportEntry,
        entryIndex: Int,
        bindings: List<AudioBinding>,
        writtenFiles: MutableList<String>,
    ): Pair<Int, Int> {
        if (bindings.isEmpty()) return 0 to 0
        val readings = db.pronunciationDao().forSense(senseId)
        var media = 0
        var links = 0
        for (binding in bindings) {
            val ipa = entry.pronunciations.getOrNull(binding.pronunciationIndex)?.ipaUs?.trim()
            val pronunciationId = readings.firstOrNull { it.ipaUs == ipa }?.id
                ?: readings.getOrNull(binding.pronunciationIndex)?.id
                ?: continue

            val bytes = binding.payload.read()
            val kind = binding.format ?: (MediaFormat.sniff(bytes, minOf(bytes.size, MediaFormat.HEAD_BYTES)) as? MediaFormat.Sniff.Audio)?.kind
            if (kind == null) continue

            val asset = mediaStore.save(
                bytes = bytes,
                mime = kind.mime,
                extension = kind.extension,
                sourcePage = binding.sourcePage,
                author = binding.author,
                license = binding.license,
                licenseUrl = binding.licenseUrl,
                provenance = binding.apiSource,
                verificationStatus = if (binding.license != null || binding.sourcePage != null) {
                    VerificationStatus.SOURCE_CHECKED
                } else {
                    VerificationStatus.UNVERIFIED
                },
                apiSource = binding.apiSource,
                accent = binding.accent,
                formatVerified = true,
                durationMs = binding.durationMs,
                sampleRateHz = binding.sampleRateHz,
                channels = binding.channels,
                remoteUrl = binding.remoteUrl,
                cacheOrigin = "imported",
            )
            writtenFiles += asset.relativePath
            mediaStore.link(
                pronunciationId = pronunciationId,
                assetId = asset.id,
                isDefault = binding.pronunciationIndex == 0,
                entryIndex = entryIndex,
                pronunciationIndex = binding.pronunciationIndex,
                matchedSpokenForm = binding.matchedSpokenForm ?: entry.pronunciations.getOrNull(binding.pronunciationIndex)?.spokenForm,
                matchReason = binding.matchReason,
            )
            links++
            media++
        }
        return media to links
    }

    /** R06：标记待修正（卡片暂停 → 不进正式队列）+ 往 sourcesJson 追加保留来源。 */
    private suspend fun markNeedsFix(senseId: String, issues: List<PromptIssue>, messages: MutableList<String>) {
        val now = timeProvider.nowUtcMillis()
        val reason = issues.firstOrNull()?.reason ?: "提示需要修正"
        val sense = db.senseDao().byId(senseId) ?: return
        val marker = JsonCodec.encodeSources(listOf(SourceRef(type = PENDING_FIX_SOURCE, note = reason)))
        db.senseDao().update(
            sense.copy(sourcesJson = mergeJsonArrays(sense.sourcesJson, marker), updatedAtUtcMillis = now),
        )
        db.importDao().pauseCardsForSense(senseId, now)
        messages += "第 ${issues.firstOrNull()?.entryIndex?.plus(1) ?: "?"} 条（${issues.firstOrNull()?.word ?: ""}）标记待修正：$reason"
    }

    private fun mergeJsonArrays(first: String, second: String): String {
        val a = first.trim().removePrefix("[").removeSuffix("]").trim()
        val b = second.trim().removePrefix("[").removeSuffix("]").trim()
        return when {
            a.isEmpty() -> "[$b]"
            b.isEmpty() -> "[$a]"
            else -> "[$a,$b]"
        }
    }

    // ------------------------------------------------------------------ 导出（往返用）

    /**
     * 把一个词库（或全部词义）导出成 `.flashdeck` 包。
     *
     * 与导入严格对称：`entryIndex` 是 `entries` 数组下标，`pronunciationIndex` 是条目内读音下标，
     * `manifest.pronunciations` 逐条记录 (entryIndex, pronunciationIndex, audioPath, 授权字段)，
     * 因此「导出 → 再导入」能把这些字段原样落回 `pronunciation_media` / `media_assets`。
     *
     * 局限：整个包在内存里组装（导出是显式用户动作，且音频逐条写入 zip，不额外驻留）。
     */
    suspend fun exportFlashdeck(deckId: String? = null): ByteArray {
        val deckName = deckId?.let { db.deckDao().byId(it)?.name } ?: "导出词库"

        val entries = mutableListOf<ImportEntry>()
        val links = mutableListOf<FlashdeckPronunciationLink>()
        val files = mutableListOf<FlashdeckFileEntry>()
        val audioByName = LinkedHashMap<String, File>()

        forEachExportSense(deckId) { row, orderedPronunciations ->
            val sense = row.sense
            val entryIndex = entries.size
            entries += ImportEntry(
                senseId = sense.id,
                word = row.word,
                kind = row.kind,
                pos = sense.pos,
                meaningZh = sense.meaningZh,
                pronunciations = orderedPronunciations.map { (reading, _) ->
                    ImportPronunciation(ipaUs = reading.ipaUs, dialect = reading.dialect, spokenForm = reading.spokenForm)
                },
                definitionEn = sense.definitionEn,
                exampleEn = sense.exampleEn,
                exampleZh = sense.exampleZh,
                collocations = JsonCodec.decodeStrings(sense.collocationsJson),
                synonymNotes = JsonCodec.decodeSynonymNotes(sense.synonymNotesJson)
                    .map { ImportSynonymNote(it.term, it.distinction) },
                antonyms = JsonCodec.decodeStrings(sense.antonymsJson),
                commonErrors = JsonCodec.decodeStrings(sense.commonErrorsJson),
                register = sense.register,
                promptEnToZh = sense.promptEnToZh,
                promptZhToEn = sense.promptZhToEn,
                sources = JsonCodec.decodeSources(sense.sourcesJson)
                    .filterNot { it.type == PENDING_FIX_SOURCE }
                    .map { ImportSourceRef(it.type, it.url, it.note) },
                tags = emptyList(),
            )

            orderedPronunciations.forEachIndexed { pronunciationIndex, (pronunciation, mediaLinks) ->
                mediaLinks.forEach { (mediaLink, asset) ->
                    val file = mediaStore.fileFor(asset.relativePath)
                    if (!file.isFile) return@forEach
                    val extension = asset.relativePath.substringAfterLast('.')
                    val audioPath = "${FlashdeckLimits.AUDIO_PREFIX}${asset.sha256}.$extension"
                    audioByName[audioPath] = file
                    links += FlashdeckPronunciationLink(
                        entryIndex = entryIndex,
                        pronunciationIndex = pronunciationIndex,
                        audioPath = audioPath,
                        sourcePage = asset.sourcePage,
                        author = asset.author,
                        license = asset.license,
                        licenseUrl = asset.licenseUrl,
                        spokenForm = mediaLink.matchedSpokenForm ?: pronunciation.spokenForm,
                        matchReason = mediaLink.matchReason,
                        apiSource = asset.apiSource,
                        durationMs = asset.durationMs,
                        sampleRateHz = asset.sampleRateHz,
                        channels = asset.channels,
                    )
                }
            }
        }

        val document = ImportDocument(
            format = ImportProtocol.FORMAT,
            schemaVersion = ImportProtocol.SCHEMA_VERSION,
            deck = com.mustayot.recall.core.importing.ImportDeck(id = deckId, name = deckName),
            entries = entries,
        )
        val deckBytes = ImportProtocol.json.encodeToString(ImportDocument.serializer(), document).toByteArray(Charsets.UTF_8)
        files += FlashdeckFileEntry(
            path = FlashdeckLimits.DECK_PATH,
            sha256 = sha256Hex(deckBytes),
            bytes = deckBytes.size.toLong(),
        )
        audioByName.forEach { (path, file) ->
            files += FlashdeckFileEntry(path = path, sha256 = mediaStore.sha256Of(file), bytes = file.length())
        }

        val manifest = FlashdeckManifest(
            schemaVersion = 1,
            generatedBy = "Recall ImportRepository.exportFlashdeck",
            files = files,
            pronunciations = links,
        )
        val manifestBytes = ImportProtocol.prettyJson.encodeToString(FlashdeckManifest.serializer(), manifest)
            .toByteArray(Charsets.UTF_8)

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(FlashdeckLimits.MANIFEST_PATH))
            zip.write(manifestBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(FlashdeckLimits.DECK_PATH))
            zip.write(deckBytes)
            zip.closeEntry()
            for ((path, file) in audioByName) {
                zip.putNextEntry(ZipEntry(path))
                file.inputStream().use { it.copyTo(zip, ImportLimits.READ_CHUNK_BYTES) }
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private data class ExportReading(val reading: PronunciationEntity, val media: List<ExportMedia>)

    /** Iterate in the original sense order. Both the entry and pronunciation index
     * are used by the audio manifest and must survive a round trip. */
    private suspend fun forEachExportSense(
        deckId: String?,
        emit: (ExportSense, List<ExportReading>) -> Unit,
    ) = db.withReadTransaction {
        val dao = db.importDao()
        val ids = if (deckId == null) dao.activeSenseIds() else db.deckDao().senseIds(deckId)
        val order = compareBy<ExportReading>(
            { row -> row.media.minOfOrNull { it.link.pronunciationIndex ?: Int.MAX_VALUE } ?: Int.MAX_VALUE },
            { it.reading.ipaUs },
        )
        for (page in ids.chunked(QUERY_BATCH_SIZE)) {
            val senses = dao.exportSenses(page).associateBy { it.sense.id }
            val readings = db.pronunciationDao().readingsForSenses(senses.keys.toList())
            val bySense = readings.groupBy { it.senseId }
            val media = readings.filter { it.hasMedia }.map { it.reading.id }.distinct()
                .chunked(QUERY_BATCH_SIZE).flatMap { dao.exportMedia(it) }.groupBy { it.link.pronunciationId }
            for (id in page) {
                val sense = senses[id] ?: continue
                val pronunciations = bySense[id] ?: continue
                emit(sense, pronunciations.map {
                    ExportReading(it.reading, media[it.reading.id].orEmpty())
                }.sortedWith(order))
            }
        }
    }

    // ------------------------------------------------------------------ 内部工具

    private suspend fun resolveDeckId(document: ImportDocument): String {
        val requestedId = document.deck.id
        if (requestedId != null) {
            val existing = db.deckDao().byId(requestedId)
            if (existing != null) return existing.id
        }
        val byName = db.deckDao().active().firstOrNull { it.name == document.deck.name }
        if (byName != null) return byName.id
        return catalog.createDeck(document.deck.name).id
    }

    /**
     * 事务失败后清理本次新写入的媒体文件。
     *
     * 数据库已经回滚，但 [MediaStore] 是文件系统写入、不参与事务；不清理就会留下"库没有、盘上有"的孤儿文件。
     * 只删「本次新写、且现在没有任何 media_assets 行引用」的文件（同 sha 的既有资产不会被误删）。
     */
    private suspend fun rollbackMediaFiles(paths: List<String>) {
        if (paths.isEmpty()) return
        val referenced = runCatching { db.pronunciationDao().allMedia().map { it.relativePath }.toSet() }
            .getOrDefault(emptySet())
        paths.distinct().filterNot { it in referenced }.forEach { relative ->
            runCatching { mediaStore.fileFor(relative).delete() }
        }
    }

    private fun hashStream(openStream: () -> InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        openStream().use { input ->
            val buffer = ByteArray(ImportLimits.READ_CHUNK_BYTES)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun PromptIssue.toReport(): PromptIssueReport = PromptIssueReport(
        entryIndex = entryIndex,
        word = word,
        field = field.name,
        verdict = verdict.name,
        reason = reason,
        action = action.name,
    )

    private fun ImportEntry.toDraft(): SenseDraft = SenseDraft(
        word = word,
        kind = LexemeKind.fromCode(kind),
        pos = PartOfSpeech.fromCode(pos),
        meaningZh = meaningZh,
        definitionEn = definitionEn,
        exampleEn = exampleEn,
        exampleZh = exampleZh,
        collocations = collocations,
        synonymNotes = synonymNotes.map { SynonymNote(it.term, it.distinction) },
        antonyms = antonyms,
        commonErrors = commonErrors,
        register = register,
        sources = sources.map { SourceRef(it.type, it.url, it.note) },
        promptEnToZh = promptEnToZh,
        promptZhToEn = promptZhToEn,
        ipaUs = pronunciations.firstOrNull()?.ipaUs ?: "",
        ipaVerification = VerificationStatus.UNVERIFIED,
    )

    companion object {
        private const val CREATE_BATCH_SIZE = 250
        private const val QUERY_BATCH_SIZE = 900

        val LIMITS: ImportProtocol = ImportProtocol

        /** R06 待修正标记（写进 `senses.sourcesJson` 的保留来源类型）。 */
        const val PENDING_FIX_SOURCE: String = "recall.import.pendingFix"
    }
}
