package com.mustayot.recall.core.backup

/**
 * 备份包被拒绝的**具体原因**（R02：每一项失败都要有专属错误类型）。
 *
 * 为什么不用一句 `Corrupt("格式错误")` 了事：恢复是破坏性操作，出问题时必须能一眼定位是哪一类
 * 攻击/损坏（路径穿越？哈希不符？媒体引用不一致？），否则既排不了障，也没法在测试里断言。
 */
enum class BackupRejectReason {
    // ── 归档路径（zip-slip 家族） ──
    ENTRY_PATH_EMPTY,
    ENTRY_PATH_ABSOLUTE,
    ENTRY_PATH_LEADING_SLASH,
    ENTRY_PATH_TRAVERSAL,
    ENTRY_PATH_BACKSLASH,
    ENTRY_PATH_NUL,
    ENTRY_PATH_CONTROL_CHAR,
    ENTRY_PATH_TOO_LONG,
    ENTRY_PATH_DRIVE_LETTER,
    ENTRY_PATH_UNC,
    ENTRY_PATH_DOT_SEGMENT,
    ENTRY_PATH_UNKNOWN_ROOT,
    ENTRY_PATH_ESCAPES_ROOT,
    ENTRY_IS_DIRECTORY,

    // ── 重复条目 ──
    ENTRY_DUPLICATE,
    ENTRY_DUPLICATE_NORMALIZED,
    ENTRY_DUPLICATE_CONTENT,

    // ── 归档结构与 zip bomb ──
    ARCHIVE_NOT_ZIP,
    ARCHIVE_TRUNCATED,
    ARCHIVE_TOO_LARGE,
    ARCHIVE_ZIP64_UNSUPPORTED,
    ENTRY_ENCRYPTED,
    ENTRY_SYMLINK,
    ENTRY_UNSUPPORTED_COMPRESSION,
    ENTRY_TOO_LARGE,
    ENTRY_COUNT_EXCEEDED,
    TOTAL_SIZE_EXCEEDED,
    COMPRESSION_RATIO_EXCEEDED,

    // ── manifest 完整性 ──
    MANIFEST_MISSING,
    MANIFEST_INVALID,
    MANIFEST_FORMAT,
    MANIFEST_SCHEMA,
    MANIFEST_SELF_REFERENCE,
    MANIFEST_ENTRY_MISSING,
    MANIFEST_ENTRY_EXTRA,
    MANIFEST_HASH_MISMATCH,
    MANIFEST_SIZE_MISMATCH,
    MANIFEST_COUNT_MISMATCH,
    MANIFEST_TOTAL_SIZE_MISMATCH,

    // ── data.json 与实体一致性 ──
    DATA_MISSING,
    DATA_INVALID,
    DATA_COUNT_MISMATCH,
    MEDIA_REF_MISSING,
    MEDIA_ORPHAN,
    MEDIA_EXTENSION_UNSUPPORTED,
    MEDIA_HASH_MISMATCH,
    DB_REF_MISSING,

    // ── 落地阶段 ──
    ILLEGAL_OVERWRITE,
    INSUFFICIENT_SPACE,
    SNAPSHOT_INCONSISTENT,
    UNKNOWN,
}

/**
 * 校验失败的结构化异常。[detail] 写给人看（可能包含归档内路径），[code] 给测试与日志断言。
 */
class BackupRejection(
    val code: BackupRejectReason,
    val detail: String,
) : Exception("${code.name}: $detail") {
    override fun toString(): String = "BackupRejection(${code.name}, $detail)"
}
