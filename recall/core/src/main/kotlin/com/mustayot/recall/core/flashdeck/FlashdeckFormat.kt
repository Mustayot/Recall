package com.mustayot.recall.core.flashdeck

import com.mustayot.recall.core.importing.ImportLimits
import kotlinx.serialization.Serializable

/**
 * `.flashdeck` enhanced package (contract §5 / §13.3). Fixed ZIP layout, nothing else is allowed:
 *
 *   manifest.json
 *   deck.json          (import protocol v1 document)
 *   audio/<sha256>.<ext>
 *
 * Hard limits: 512 MiB total extracted, 8 MiB per audio file, 10,000 media files. Unknown files,
 * duplicate paths, traversal, symlinks, encrypted entries and checksum mismatches are rejected.
 *
 * R03：所有数字改为引用 [ImportLimits]（单文件、带取值理由），不再在这里另起一套。
 */
@Serializable
data class FlashdeckManifest(
    val schemaVersion: Int = 1,
    val generatedBy: String? = null,
    val files: List<FlashdeckFileEntry>,
    /**
     * 「同一词条多个读音、每个读音各自音频与授权字段」的落点（R05）。
     * 每个元素把 (entryIndex, pronunciationIndex) 精确绑定到一条音频与一套授权元数据；
     * **禁止**把它压成 `Map<entryIndex, audio>`——同一个词条的第二个读音会被覆盖掉。
     */
    val pronunciations: List<FlashdeckPronunciationLink> = emptyList(),
)

@Serializable
data class FlashdeckFileEntry(
    val path: String,
    val sha256: String,
    val bytes: Long,
)

@Serializable
data class FlashdeckPronunciationLink(
    val entryIndex: Int,
    val pronunciationIndex: Int,
    val audioPath: String,
    val sourcePage: String? = null,
    val author: String? = null,
    val license: String? = null,
    val licenseUrl: String? = null,
    val spokenForm: String? = null,
    /** 关联依据（文件名 / 来源元数据 / 手工指定），落库到 `pronunciation_media.matchReason`。 */
    val matchReason: String? = null,
    /** 元数据来源：`commons` / `freedictionary` / `wiktionary` / `kaikki` / `import`。 */
    val apiSource: String? = null,
    /** 音频实际时长/采样率/声道（可选，实测值；没测就留空，不许编）。 */
    val durationMs: Long? = null,
    val sampleRateHz: Int? = null,
    val channels: Int? = null,
)

object FlashdeckLimits {
    const val MAX_TOTAL_EXTRACTED_BYTES: Long = ImportLimits.MAX_TOTAL_EXTRACTED_BYTES
    const val MAX_AUDIO_BYTES: Long = ImportLimits.MAX_ENTRY_BYTES
    const val MAX_MEDIA_FILES: Int = ImportLimits.MAX_SENSES
    const val MAX_PACKAGE_ENTRIES: Int = ImportLimits.MAX_PACKAGE_ENTRIES
    const val MAX_PACKAGE_BYTES: Long = ImportLimits.MAX_PACKAGE_BYTES
    const val MAX_ENTRY_NAME_BYTES: Int = ImportLimits.MAX_ENTRY_NAME_BYTES
    const val MAX_MANIFEST_BYTES: Long = ImportLimits.MAX_MANIFEST_BYTES
    const val MAX_DECK_BYTES: Long = ImportLimits.MAX_DOCUMENT_BYTES
    const val MANIFEST_PATH: String = "manifest.json"
    const val DECK_PATH: String = "deck.json"
    const val AUDIO_PREFIX: String = "audio/"
    val ALLOWED_AUDIO_EXTENSIONS: Set<String> = setOf("mp3", "ogg", "wav", "m4a")
}

sealed interface FlashdeckProblem {
    data class UnknownEntry(val path: String) : FlashdeckProblem
    data class DuplicatePath(val path: String) : FlashdeckProblem

    /** 归一（大小写/分隔符/`./`）之后重复的路径：`A.mp3` 与 `a.mp3` 在大小写不敏感文件系统上是同一个文件。 */
    data class DuplicateNormalizedPath(val path: String, val normalized: String) : FlashdeckProblem

    data class PathTraversal(val path: String) : FlashdeckProblem
    data class DirectoryEntry(val path: String) : FlashdeckProblem

    /** 条目是符号链接（Unix 外部属性 0xA000）：只允许普通文件。 */
    data class SymlinkEntry(val path: String) : FlashdeckProblem

    /** 条目被标记为加密：本协议不支持加密条目。 */
    data class EncryptedEntry(val path: String) : FlashdeckProblem

    /** 条目名含 NUL 或超长。 */
    data class InvalidEntryName(val path: String, val reason: String) : FlashdeckProblem

    /** 中央目录声明的大小与实际读出字节数不符。 */
    data class SizeMismatch(val path: String, val declared: Long, val actual: Long) : FlashdeckProblem

    data class EncryptedOrUnreadable(val path: String, val reason: String) : FlashdeckProblem
    data class SizeLimitExceeded(val path: String, val bytes: Long, val limit: Long) : FlashdeckProblem
    data class TooManyMedia(val count: Int) : FlashdeckProblem
    data class TooManyEntries(val count: Int) : FlashdeckProblem
    data class ChecksumMismatch(val path: String, val expected: String, val actual: String) : FlashdeckProblem
    data class MissingFile(val path: String) : FlashdeckProblem
    data class InvalidAudioExtension(val path: String) : FlashdeckProblem

    /** 扩展名像音频但字节不是音频（HTML 错误页 / 随机垃圾）。 */
    data class InvalidMediaFormat(val path: String, val reason: String) : FlashdeckProblem

    /** 条目出现在包里但没有在中央目录登记（伪造的局部头）。 */
    data class UnregisteredEntry(val path: String) : FlashdeckProblem
    data class BadManifest(val reason: String) : FlashdeckProblem
}

class FlashdeckException(val problem: FlashdeckProblem) : Exception(
    when (problem) {
        is FlashdeckProblem.UnknownEntry -> "包内出现未许可的文件: ${problem.path}"
        is FlashdeckProblem.DuplicatePath -> "包内路径重复: ${problem.path}"
        is FlashdeckProblem.DuplicateNormalizedPath -> "包内路径归一后重复: ${problem.path} → ${problem.normalized}"
        is FlashdeckProblem.PathTraversal -> "包内路径越权: ${problem.path}"
        is FlashdeckProblem.DirectoryEntry -> "包内出现目录项: ${problem.path}"
        is FlashdeckProblem.SymlinkEntry -> "包内出现符号链接: ${problem.path}"
        is FlashdeckProblem.EncryptedEntry -> "包内出现加密条目: ${problem.path}"
        is FlashdeckProblem.InvalidEntryName -> "条目名不合法: ${problem.path}（${problem.reason}）"
        is FlashdeckProblem.SizeMismatch ->
            "条目 ${problem.path} 声明 ${problem.declared} 字节，实际 ${problem.actual} 字节"

        is FlashdeckProblem.EncryptedOrUnreadable -> "无法读取条目 ${problem.path}: ${problem.reason}"
        is FlashdeckProblem.SizeLimitExceeded -> "条目 ${problem.path} 大小 ${problem.bytes} 字节超过上限 ${problem.limit}"
        is FlashdeckProblem.TooManyMedia -> "媒体文件数量 ${problem.count} 超过 ${FlashdeckLimits.MAX_MEDIA_FILES} 上限"
        is FlashdeckProblem.TooManyEntries -> "包内条目数量 ${problem.count} 超过 ${FlashdeckLimits.MAX_PACKAGE_ENTRIES} 上限"
        is FlashdeckProblem.ChecksumMismatch -> "校验和不符: ${problem.path}"
        is FlashdeckProblem.MissingFile -> "缺少文件: ${problem.path}"
        is FlashdeckProblem.InvalidAudioExtension -> "音频扩展名不受支持: ${problem.path}"
        is FlashdeckProblem.InvalidMediaFormat -> "媒体格式不合法: ${problem.path}（${problem.reason}）"
        is FlashdeckProblem.UnregisteredEntry -> "条目不在中央目录中: ${problem.path}"
        is FlashdeckProblem.BadManifest -> "manifest 不合法: ${problem.reason}"
    },
)

object FlashdeckPaths {
    enum class PathKind { Manifest, Deck, Audio, Unknown, Illegal, IllegalAudioExtension }

    private val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")

    /**
     * 路径归一（用于"重复路径"判定）：统一分隔符、去掉 `./` 前缀与尾部 `/`、转小写。
     * 这样 `audio/AB.mp3`、`audio\\AB.mp3`、`./audio/ab.mp3` 会被视为同一个目标。
     */
    fun normalized(path: String): String {
        var p = path.replace('\\', '/')
        while (p.startsWith("./")) p = p.substring(2)
        while (p.endsWith("/") && p.isNotEmpty()) p = p.dropLast(1)
        return p.lowercase()
    }

    /** Classifies [path] against the fixed layout. Anything not listed exactly is rejected. */
    fun classify(path: String): PathKind {
        if (path.isEmpty()) return PathKind.Illegal
        if (path.startsWith("/") || path.startsWith("\\") || path.contains("..") ||
            path.contains(":") || path.startsWith("~") || path.contains('\\') || path.contains('\u0000')
        ) {
            return PathKind.Illegal
        }
        if (path == FlashdeckLimits.MANIFEST_PATH) return PathKind.Manifest
        if (path == FlashdeckLimits.DECK_PATH) return PathKind.Deck
        if (path.startsWith(FlashdeckLimits.AUDIO_PREFIX)) {
            val rest = path.removePrefix(FlashdeckLimits.AUDIO_PREFIX)
            if (rest.isEmpty() || rest.contains('/')) return PathKind.Illegal
            val dot = rest.lastIndexOf('.')
            if (dot <= 0 || dot == rest.length - 1) return PathKind.Illegal
            val extension = rest.substring(dot + 1).lowercase()
            val hashPart = rest.substring(0, dot)
            if (!SHA256_PATTERN.matches(hashPart)) return PathKind.Illegal
            if (extension !in FlashdeckLimits.ALLOWED_AUDIO_EXTENSIONS) return PathKind.IllegalAudioExtension
            return PathKind.Audio
        }
        return PathKind.Unknown
    }
}
