package com.mustayot.recall.core.backup

import java.io.File
import java.io.IOException

/** 归档条目的白名单种类。 */
enum class ArchiveEntryKind { MANIFEST, DATA, MEDIA, UNKNOWN }

/**
 * 归档内路径策略（R02，全部按**白名单根**判定）。
 *
 * 合法条目只有三类：
 *  - `manifest.json`
 *  - `data.json`
 *  - `media/<相对路径>`（相对路径本身还要过一遍段级检查）
 *
 * 任何不是这三类的名字直接拒绝，而不是「先解压再看情况」。白名单比黑名单可靠：
 * 黑名单永远漏（`..\\`、`....//`、UTF-8 变体、`%2e%2e`、设备名 …），白名单只放行已知形状。
 */
object ArchivePathPolicy {

    private val DRIVE_LETTER = Regex("^[A-Za-z]:")

    fun kindOf(name: String): ArchiveEntryKind = when {
        name == BackupPaths.MANIFEST -> ArchiveEntryKind.MANIFEST
        name == BackupPaths.DATA -> ArchiveEntryKind.DATA
        name.startsWith(BackupPaths.MEDIA_PREFIX) -> ArchiveEntryKind.MEDIA
        else -> ArchiveEntryKind.UNKNOWN
    }

    /**
     * 段级 + 根级检查。返回 null 表示合法，否则返回带专属原因码的拒绝。
     *
     * 检查顺序刻意从「最像攻击」的排在前面，这样测试与日志一眼能看出是哪一类：
     * NUL → UNC/盘符 → 绝对路径 → 反斜杠 → 长度 → `.`/`..` 段 → 控制字符 → 白名单根 → 扩展名。
     */
    fun validate(name: String): BackupRejection? {
        if (name.isEmpty()) {
            return BackupRejection(BackupRejectReason.ENTRY_PATH_EMPTY, "归档内存在空路径条目")
        }
        if (name.any { it == '\u0000' }) {
            return BackupRejection(BackupRejectReason.ENTRY_PATH_NUL, "路径包含 NUL：${name.escapeForLog()}")
        }
        if (name.startsWith("\\\\") || name.startsWith("//")) {
            return BackupRejection(BackupRejectReason.ENTRY_PATH_UNC, "UNC 路径：${name.escapeForLog()}")
        }
        if (DRIVE_LETTER.containsMatchIn(name)) {
            return BackupRejection(BackupRejectReason.ENTRY_PATH_DRIVE_LETTER, "盘符路径：${name.escapeForLog()}")
        }
        if (name.startsWith("/")) {
            return BackupRejection(BackupRejectReason.ENTRY_PATH_LEADING_SLASH, "以 / 开头的绝对路径：${name.escapeForLog()}")
        }
        if (name.contains('\\')) {
            return BackupRejection(BackupRejectReason.ENTRY_PATH_BACKSLASH, "路径包含反斜杠：${name.escapeForLog()}")
        }
        if (runCatching { File(name).isAbsolute }.getOrDefault(false)) {
            return BackupRejection(BackupRejectReason.ENTRY_PATH_ABSOLUTE, "绝对路径：${name.escapeForLog()}")
        }
        if (name.length > BackupLimits.MAX_PATH_LENGTH) {
            return BackupRejection(
                BackupRejectReason.ENTRY_PATH_TOO_LONG,
                "路径长度 ${name.length} 超过上限 ${BackupLimits.MAX_PATH_LENGTH}",
            )
        }
        val segments = name.split('/')
        if (segments.any { it == ".." }) {
            return BackupRejection(BackupRejectReason.ENTRY_PATH_TRAVERSAL, "路径穿越（..）：${name.escapeForLog()}")
        }
        if (segments.any { it == "." }) {
            return BackupRejection(BackupRejectReason.ENTRY_PATH_DOT_SEGMENT, "路径含 . 段：${name.escapeForLog()}")
        }
        if (name.any { it.code < 0x20 || it.code == 0x7F }) {
            return BackupRejection(BackupRejectReason.ENTRY_PATH_CONTROL_CHAR, "路径含控制字符：${name.escapeForLog()}")
        }
        if (name.endsWith("/")) {
            return BackupRejection(BackupRejectReason.ENTRY_IS_DIRECTORY, "归档不允许目录条目：${name.escapeForLog()}")
        }
        return when (kindOf(name)) {
            ArchiveEntryKind.UNKNOWN -> BackupRejection(
                BackupRejectReason.ENTRY_PATH_UNKNOWN_ROOT,
                "白名单外的条目：${name.escapeForLog()}（只允许 ${BackupPaths.MANIFEST}、" +
                    "${BackupPaths.DATA}、${BackupPaths.MEDIA_PREFIX}…）",
            )

            ArchiveEntryKind.MEDIA -> {
                val relative = name.removePrefix(BackupPaths.MEDIA_PREFIX)
                when {
                    relative.isEmpty() -> BackupRejection(
                        BackupRejectReason.ENTRY_PATH_EMPTY,
                        "media/ 下存在空路径条目",
                    )

                    relative.split('/').any { it.isEmpty() } -> BackupRejection(
                        BackupRejectReason.ENTRY_PATH_EMPTY,
                        "media/ 下存在空段：${name.escapeForLog()}",
                    )

                    else -> {
                        val extension = relative.substringAfterLast('.', "").lowercase()
                        if (extension !in BackupLimits.MEDIA_EXTENSIONS) {
                            BackupRejection(
                                BackupRejectReason.MEDIA_EXTENSION_UNSUPPORTED,
                                "媒体扩展名 .$extension 不在白名单 ${BackupLimits.MEDIA_EXTENSIONS}：${name.escapeForLog()}",
                            )
                        } else {
                            null
                        }
                    }
                }
            }

            else -> null
        }
    }

    /**
     * 解析到解压根内并做边界复核。
     *
     * 双保险：先在字符串层面禁掉 `..`/绝对路径，再用 `canonicalPath` 复核一次解析结果是否仍在根内。
     * 只有字符串检查会漏符号链接式的逃逸，只有 canonical 检查在 Windows 上有大小写/短名等歧义，
     * 两者都过才算安全。
     */
    @Throws(IOException::class, BackupRejection::class)
    fun resolveInside(root: File, archivePath: String): File {
        validate(archivePath)?.let { throw it }
        val rootCanonical = root.canonicalFile
        val target = File(rootCanonical, archivePath).canonicalFile
        val rootPrefix = rootCanonical.path + File.separator
        if (target.path != rootCanonical.path && !target.path.startsWith(rootPrefix)) {
            throw BackupRejection(
                BackupRejectReason.ENTRY_PATH_ESCAPES_ROOT,
                "条目解析后越出解压根：${archivePath.escapeForLog()} -> ${target.path}",
            )
        }
        return target
    }

    /**
     * 重复检测用的规范化形式：大小写折叠 + 统一分隔符 + 去掉 `.` 段。
     * 归档在 Windows/APK 里可能大小写不敏感，`media/A.mp3` 与 `media/a.mp3` 落到同一个目标文件，
     * 属于必须拒绝的重复。
     */
    fun normalizeForDuplicateCheck(name: String): String =
        name.replace('\\', '/')
            .split('/')
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("/")
            .lowercase()
}

/** 日志里安全地打印恶意路径（去掉控制字符，避免日志注入）。 */
internal fun String.escapeForLog(): String =
    buildString {
        this@escapeForLog.forEach { ch ->
            when {
                ch == '\u0000' -> append("\\0")
                ch.code < 0x20 || ch.code == 0x7F -> append("\\x").append(ch.code.toString(16).padStart(2, '0'))
                else -> append(ch)
            }
        }
    }
