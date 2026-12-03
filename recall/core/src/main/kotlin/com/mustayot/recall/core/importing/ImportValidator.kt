package com.mustayot.recall.core.importing

import com.mustayot.recall.core.domain.PartOfSpeech
import com.mustayot.recall.core.text.TextNormalization
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.decodeFromStream
import java.io.InputStream

enum class ImportErrorCode {
    TOO_LARGE,
    TOO_MANY_ENTRIES,
    TEXT_TOO_LONG,
    MALFORMED_JSON,
    DUPLICATE_JSON_KEY,
    UNKNOWN_FIELD,
    UNSUPPORTED_VERSION,
    INVALID_FORMAT,
    INVALID_ID,
    EMPTY_REQUIRED_FIELD,
    INVALID_ENUM_VALUE,
    MISSING_PRONUNCIATION,
    TOO_MANY_PRONUNCIATIONS,
    TOO_MANY_LIST_ITEMS,
    INVALID_DIALECT,

    /** 嵌套深度等结构类上限被突破（R03）。 */
    STRUCTURE_LIMIT,

    /** 提示泄露答案：英译中提示含中文答案，或中译英提示含目标英文（R06）。 */
    PROMPT_LEAKS_ANSWER,

    /** 多义词缺少有效消歧语境，或提示是占位文本（R06）。 */
    PROMPT_MISSING_CONTEXT,

    /** `.flashdeck` 包本身不合法（符号链接 / 加密 / 重复路径 / 大小不符 / 非音频 / HTML 冒充）。 */
    BAD_PACKAGE,
}

data class ImportError(
    val code: ImportErrorCode,
    val message: String,
    val path: String? = null,
)

sealed interface ValidationOutcome {
    data class Success(val document: ImportDocument) : ValidationOutcome
    data class Failure(val errors: List<ImportError>) : ValidationOutcome
}

private val UUID_LOOSE = Regex(
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
)

/**
 * Executable version of `docs/import_v1.schema.json`. Validation never mutates anything, and nothing
 * in this protocol can express a formal learning state (memory state, due time, stability, ledger).
 */
object ImportValidator {

    fun parse(rawText: String, byteSize: Long = rawText.toByteArray(Charsets.UTF_8).size.toLong()): ValidationOutcome {
        val errors = mutableListOf<ImportError>()
        if (byteSize > ImportProtocol.MAX_JSON_BYTES) {
            return ValidationOutcome.Failure(
                listOf(
                    ImportError(
                        ImportErrorCode.TOO_LARGE,
                        "导入文件为 $byteSize 字节，超过 64 MiB 上限",
                    ),
                ),
            )
        }

        val duplicates = DuplicateKeyDetector.find(rawText)
        if (duplicates.isNotEmpty()) {
            return ValidationOutcome.Failure(
                duplicates.map {
                    ImportError(
                        ImportErrorCode.DUPLICATE_JSON_KEY,
                        "JSON 对象中出现重复键 \"${it.key}\"",
                        it.path,
                    )
                },
            )
        }

        val document = try {
            ImportProtocol.json.decodeFromString(ImportDocument.serializer(), rawText)
        } catch (e: SerializationException) {
            val message = e.message ?: "无法解析"
            val code = when {
                message.contains("Unknown key", ignoreCase = true) -> ImportErrorCode.UNKNOWN_FIELD
                message.contains("Field", ignoreCase = true) && message.contains("required") -> ImportErrorCode.EMPTY_REQUIRED_FIELD
                else -> ImportErrorCode.MALFORMED_JSON
            }
            return ValidationOutcome.Failure(listOf(ImportError(code, message)))
        } catch (e: IllegalArgumentException) {
            return ValidationOutcome.Failure(
                listOf(ImportError(ImportErrorCode.MALFORMED_JSON, e.message ?: "无法解析")),
            )
        }

        validate(document, errors)
        return if (errors.isEmpty()) ValidationOutcome.Success(document)
        else ValidationOutcome.Failure(errors)
    }

    /**
     * 流式版本（R03）：**不把整个文档读成 String**。
     *
     * 第一遍用 [JsonScanner] 分块扫描（累计字节 / 单字段 token / 嵌套深度 / 重复键 / 条目数），
     * 第二遍用 `kotlinx.serialization` 的 `decodeFromStream` 从流里解码。
     * [open] 会被调用两次，因此必须每次返回一条**从头开始**的新流
     * （文件用 `{ file.inputStream() }`；内存里的字节用 `{ bytes.inputStream() }`）。
     *
     * 超限时不会"读完再判断"：[LimitedInputStream] 在累计字节超过上限的那一刻抛 [EntryTooLarge]，
     * 这里把它翻译成对应的 [ImportErrorCode]。
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun parseStream(open: () -> InputStream, declaredBytes: Long? = null): ValidationOutcome {
        if (declaredBytes != null && declaredBytes > ImportLimits.MAX_DOCUMENT_BYTES) {
            return ValidationOutcome.Failure(
                listOf(
                    ImportError(
                        ImportErrorCode.TOO_LARGE,
                        "导入文件为 $declaredBytes 字节，超过 ${ImportLimits.MAX_DOCUMENT_BYTES} 字节上限",
                    ),
                ),
            )
        }

        val scan = try {
            open().use { raw ->
                JsonScanner.scan(
                    LimitedInputStream(raw, ImportLimits.MAX_DOCUMENT_BYTES, "deck.json", LimitScope.DOCUMENT),
                )
            }
        } catch (e: EntryTooLarge) {
            return ValidationOutcome.Failure(listOf(e.toImportError()))
        }

        if (scan.duplicateKeys.isNotEmpty()) {
            return ValidationOutcome.Failure(
                scan.duplicateKeys.map { ImportError(ImportErrorCode.DUPLICATE_JSON_KEY, "JSON 对象中出现重复键 \"$it\"") },
            )
        }

        val document = try {
            open().use { raw ->
                ImportProtocol.json.decodeFromStream(
                    ImportDocument.serializer(),
                    LimitedInputStream(raw, ImportLimits.MAX_DOCUMENT_BYTES, "deck.json", LimitScope.DOCUMENT),
                )
            }
        } catch (e: EntryTooLarge) {
            return ValidationOutcome.Failure(listOf(e.toImportError()))
        } catch (e: SerializationException) {
            return ValidationOutcome.Failure(listOf(ImportError(classifySerializationFailure(e.message), e.message ?: "无法解析")))
        } catch (e: IllegalArgumentException) {
            return ValidationOutcome.Failure(listOf(ImportError(ImportErrorCode.MALFORMED_JSON, e.message ?: "无法解析")))
        }

        val errors = mutableListOf<ImportError>()
        if (scan.entryCount > ImportLimits.MAX_SENSES) {
            // 与 validate() 里的重复计数不同：这里用的是流式扫到的真实元素数，
            // 用来保证「10,001 条」在解码前就被拒掉。
            return ValidationOutcome.Failure(
                listOf(
                    ImportError(
                        ImportErrorCode.TOO_MANY_ENTRIES,
                        "单次导入 ${scan.entryCount} 个词义，超过 ${ImportLimits.MAX_SENSES} 上限",
                        "entries",
                    ),
                ),
            )
        }
        validate(document, errors)
        return if (errors.isEmpty()) ValidationOutcome.Success(document) else ValidationOutcome.Failure(errors)
    }

    private fun classifySerializationFailure(message: String?): ImportErrorCode {
        val text = message ?: return ImportErrorCode.MALFORMED_JSON
        return when {
            text.contains("Unknown key", ignoreCase = true) -> ImportErrorCode.UNKNOWN_FIELD
            text.contains("Field", ignoreCase = true) && text.contains("required") -> ImportErrorCode.EMPTY_REQUIRED_FIELD
            else -> ImportErrorCode.MALFORMED_JSON
        }
    }

    fun validate(document: ImportDocument, errors: MutableList<ImportError> = mutableListOf()): List<ImportError> {
        if (document.format != ImportProtocol.FORMAT) {
            errors += ImportError(
                ImportErrorCode.INVALID_FORMAT,
                "format 必须为 \"${ImportProtocol.FORMAT}\"，收到 \"${document.format}\"",
                "format",
            )
        }
        if (document.schemaVersion != ImportProtocol.SCHEMA_VERSION) {
            errors += ImportError(
                ImportErrorCode.UNSUPPORTED_VERSION,
                "不支持的 schemaVersion=${document.schemaVersion}，只接受 1",
                "schemaVersion",
            )
        }
        if (document.deck.name.isBlank()) {
            errors += ImportError(ImportErrorCode.EMPTY_REQUIRED_FIELD, "deck.name 不能为空", "deck.name")
        }
        document.deck.id?.let {
            if (!UUID_LOOSE.matches(it)) {
                errors += ImportError(ImportErrorCode.INVALID_ID, "deck.id 不是合法 UUID", "deck.id")
            }
        }
        if (document.entries.size > ImportProtocol.MAX_SENSES_PER_IMPORT) {
            errors += ImportError(
                ImportErrorCode.TOO_MANY_ENTRIES,
                "单次导入 ${document.entries.size} 个词义，超过 10,000 上限",
                "entries",
            )
        }
        val seenIds = mutableSetOf<String>()
        document.entries.forEachIndexed { index, entry -> validateEntry(entry, "entries[$index]", errors, seenIds) }
        return errors
    }

    private fun validateEntry(
        entry: ImportEntry,
        path: String,
        errors: MutableList<ImportError>,
        seenIds: MutableSet<String>,
    ) {
        entry.senseId?.let { id ->
            if (!UUID_LOOSE.matches(id)) {
                errors += ImportError(ImportErrorCode.INVALID_ID, "senseId 不是合法 UUID: $id", "$path.senseId")
            } else if (!seenIds.add(id.lowercase())) {
                errors += ImportError(ImportErrorCode.INVALID_ID, "同一文件内 senseId 重复: $id", "$path.senseId")
            }
        }

        checkText(entry.word, "$path.word", errors) { it.isBlank() }
        checkText(entry.meaningZh, "$path.meaningZh", errors) { it.isBlank() }
        entry.definitionEn?.let { checkText(it, "$path.definitionEn", errors) { false } }
        entry.exampleEn?.let { checkText(it, "$path.exampleEn", errors) { false } }
        entry.exampleZh?.let { checkText(it, "$path.exampleZh", errors) { false } }
        entry.register?.let { checkText(it, "$path.register", errors) { false } }
        entry.promptEnToZh?.let { checkText(it, "$path.promptEnToZh", errors) { false } }
        entry.promptZhToEn?.let { checkText(it, "$path.promptZhToEn", errors) { false } }

        try {
            com.mustayot.recall.core.domain.LexemeKind.fromCode(entry.kind)
        } catch (e: IllegalArgumentException) {
            errors += ImportError(ImportErrorCode.INVALID_ENUM_VALUE, "未知 kind: ${entry.kind}", "$path.kind")
        }
        try {
            PartOfSpeech.fromCode(entry.pos)
        } catch (e: IllegalArgumentException) {
            errors += ImportError(ImportErrorCode.INVALID_ENUM_VALUE, "未知 pos: ${entry.pos}", "$path.pos")
        }

        if (entry.pronunciations.isEmpty()) {
            errors += ImportError(
                ImportErrorCode.MISSING_PRONUNCIATION,
                "每个词义至少需要一个读音（pronunciations）",
                "$path.pronunciations",
            )
        }
        if (entry.pronunciations.size > ImportProtocol.MAX_PRONUNCIATIONS_PER_ENTRY) {
            errors += ImportError(
                ImportErrorCode.TOO_MANY_PRONUNCIATIONS,
                "单个词义最多 ${ImportProtocol.MAX_PRONUNCIATIONS_PER_ENTRY} 个读音",
                "$path.pronunciations",
            )
        }
        entry.pronunciations.forEachIndexed { index, pron ->
            val p = "$path.pronunciations[$index]"
            checkText(pron.ipaUs, "$p.ipaUs", errors) { it.isBlank() }
            if (pron.dialect != "en-US") {
                errors += ImportError(
                    ImportErrorCode.INVALID_DIALECT,
                    "dialect 只接受 \"en-US\"，收到 \"${pron.dialect}\"",
                    "$p.dialect",
                )
            }
            pron.spokenForm?.let { checkText(it, "$p.spokenForm", errors) { false } }
            pron.sources.forEachIndexed { s, src ->
                checkText(src.type, "$p.sources[$s].type", errors) { it.isBlank() }
                src.url?.let { checkText(it, "$p.sources[$s].url", errors) { false } }
            }
        }

        if (entry.collocations.size > ImportProtocol.MAX_LIST_ITEMS) {
            errors += ImportError(ImportErrorCode.TOO_MANY_LIST_ITEMS, "collocations 最多 50 项", "$path.collocations")
        }
        if (entry.synonymNotes.size > ImportProtocol.MAX_LIST_ITEMS) {
            errors += ImportError(ImportErrorCode.TOO_MANY_LIST_ITEMS, "synonymNotes 最多 50 项", "$path.synonymNotes")
        }
        entry.synonymNotes.forEachIndexed { index, note ->
            checkText(note.term, "$path.synonymNotes[$index].term", errors) { it.isBlank() }
            checkText(note.distinction, "$path.synonymNotes[$index].distinction", errors) { it.isBlank() }
        }
        if (entry.antonyms.size > ImportProtocol.MAX_LIST_ITEMS) {
            errors += ImportError(ImportErrorCode.TOO_MANY_LIST_ITEMS, "antonyms 最多 50 项", "$path.antonyms")
        }
        if (entry.commonErrors.size > ImportProtocol.MAX_LIST_ITEMS) {
            errors += ImportError(ImportErrorCode.TOO_MANY_LIST_ITEMS, "commonErrors 最多 50 项", "$path.commonErrors")
        }
        if (entry.tags.size > ImportProtocol.MAX_LIST_ITEMS) {
            errors += ImportError(ImportErrorCode.TOO_MANY_LIST_ITEMS, "tags 最多 50 项", "$path.tags")
        }
    }

    private fun checkText(
        value: String,
        path: String,
        errors: MutableList<ImportError>,
        mustBeBlank: (String) -> Boolean,
    ) {
        if (mustBeBlank(value)) {
            errors += ImportError(ImportErrorCode.EMPTY_REQUIRED_FIELD, "必填字段为空", path)
            return
        }
        val bytes = TextNormalization.utf8ByteLength(value)
        if (bytes > ImportProtocol.MAX_TEXT_BYTES) {
            errors += ImportError(
                ImportErrorCode.TEXT_TOO_LONG,
                "字段为 $bytes 字节，超过 16 KiB 上限",
                path,
            )
        }
    }
}

/** 把流式读取阶段的超限异常翻译成导入错误（core 与 app 共用）。 */
fun EntryTooLarge.toImportError(): ImportError = ImportError(
    code = when (scope) {
        LimitScope.FIELD -> ImportErrorCode.TEXT_TOO_LONG
        LimitScope.STRUCTURE -> ImportErrorCode.STRUCTURE_LIMIT
        else -> ImportErrorCode.TOO_LARGE
    },
    message = message ?: "输入超过资源上限",
    path = if (path.isBlank()) null else path,
)
