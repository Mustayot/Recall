package com.mustayot.recall.core.backup

import kotlinx.serialization.Serializable

/**
 * Manifest of a full Recall backup ZIP (contract §7 P2).
 *
 * R01 起 `data.json` 是**边读边写**的流式产物，manifest 里因此必须自带足够的信息让恢复端能在
 * 不解压任何正文的前提下判断归档是否完整：
 *  - [files]：除 `manifest.json` 自身以外的每个条目的 sha256 + 字节数（manifest 无法自哈希，
 *    因此不许把自己列进去，见 [BackupRejectReason.MANIFEST_SELF_REFERENCE]）；
 *  - [entryCount]：条目总数（**含** manifest.json 自身），用于交叉核对中央目录条目数；
 *  - [totalBytes]：`files` 的字节总和，用于交叉核对总大小。
 */
@Serializable
data class BackupManifest(
    val format: String = FORMAT,
    val schemaVersion: Int = SCHEMA_VERSION,
    val appVersionName: String,
    val appVersionCode: Int,
    val databaseSchemaVersion: Int,
    val createdAtUtcMillis: Long,
    val deviceTimezone: String,
    val files: List<BackupFileEntry>,
    val counts: BackupCounts,
    /** 归档条目总数（含 manifest.json 自身）。0 表示旧格式备份，此时跳过该一致性检查。 */
    val entryCount: Int = 0,
    /** manifest.files 声明的字节总和（不含 manifest.json 自身）。0 表示旧格式，跳过检查。 */
    val totalBytes: Long = 0L,
    /** 导出时数据库内容世代（恢复时用于判断是否需要推进世代并留痕）。 */
    val dbGeneration: Long = 0L,
    /** 导出时媒体目录世代（必须与 [dbGeneration] 相同）。 */
    val mediaGeneration: Long = 0L,
) {
    companion object {
        const val FORMAT: String = "recall.backup"
        const val SCHEMA_VERSION: Int = 1
    }
}

@Serializable
data class BackupFileEntry(
    val path: String,
    val sha256: String,
    val bytes: Long,
)

@Serializable
data class BackupCounts(
    val lexemes: Int = 0,
    val senses: Int = 0,
    val pronunciations: Int = 0,
    val mediaAssets: Int = 0,
    val decks: Int = 0,
    val cards: Int = 0,
    val memoryStates: Int = 0,
    val reviewEvents: Int = 0,
    val undoEvents: Int = 0,
    val practiceEvents: Int = 0,
    val dailyLedger: Int = 0,
    val siblingExposures: Int = 0,
    val importBatches: Int = 0,
    val sessions: Int = 0,
)

/**
 * 归档内固定路径。
 *
 * 白名单根只有三个：`manifest.json`、`data.json`、`media/…`（R02）。
 */
object BackupPaths {
    const val MANIFEST = "manifest.json"
    const val DATA = "data.json"
    const val MEDIA_PREFIX = "media/"
    const val ALLOWED_EXTENSIONS = "mp3,ogg,wav,m4a"

    /** `media_assets.relativePath`（形如 `media/ab/<sha>.mp3`）→ 归档内路径。 */
    fun mediaArchivePath(relativePath: String): String {
        val stripped = when {
            relativePath.startsWith(MEDIA_PREFIX) -> relativePath.removePrefix(MEDIA_PREFIX)
            else -> relativePath
        }
        return MEDIA_PREFIX + stripped
    }
}
