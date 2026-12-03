package com.mustayot.recall.data.backup

import androidx.room3.withReadTransaction
import com.mustayot.recall.core.backup.BackupLimits
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SettingsEntity
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * 数据库内容指纹：每表行数 + 每表内容哈希 + 媒体清单哈希。
 *
 * 存在的理由（R01 第 6 条）：恢复不能「数据变了却说没变」。只比行数不够——恢复一个
 * 「行数相同但内容不同」的备份时行数完全一样，必须比内容哈希才能发现差异。
 * 相反只比哈希也不够——用户关心的是「到底变了多少行」，所以两者都留。
 */
data class DbFingerprint(
    val rowCounts: Map<String, Int>,
    val tableHashes: Map<String, String>,
    val mediaInventoryHash: String,
) {
    val totalRows: Int get() = rowCounts.values.sum()

    fun summary(): String = buildString {
        append("rows=").append(totalRows)
        append(" tables=").append(rowCounts.size)
        append(" mediaHash=").append(mediaInventoryHash)
    }
}

/** 一次恢复的真实差异（恢复前 vs 恢复后）。 */
data class RestoreDiff(
    val before: DbFingerprint,
    val after: DbFingerprint,
    val mediaFilesBefore: Int,
    val mediaFilesAfter: Int,
    val mediaBytesBefore: Long,
    val mediaBytesAfter: Long,
) {
    /**
     * 只有「真的什么都没变」才是 false。
     * 行数、内容哈希、媒体清单哈希、磁盘媒体文件数任何一项不同都算变化。
     */
    val changed: Boolean
        get() = before.rowCounts != after.rowCounts ||
            before.tableHashes != after.tableHashes ||
            before.mediaInventoryHash != after.mediaInventoryHash ||
            mediaFilesBefore != mediaFilesAfter

    /** 每表 before→after 行数。 */
    val tableDeltas: Map<String, Pair<Int, Int>>
        get() {
            val keys = LinkedHashSet<String>()
            keys += before.rowCounts.keys
            keys += after.rowCounts.keys
            return keys.associateWith { key ->
                (before.rowCounts[key] ?: 0) to (after.rowCounts[key] ?: 0)
            }
        }

    /** 有变化的表（行数变了或内容哈希变了）。 */
    val changedTables: Set<String>
        get() = tableDeltas.filterKeys { key ->
            val (b, a) = tableDeltas.getValue(key)
            b != a || before.tableHashes[key] != after.tableHashes[key]
        }.keys

    fun summary(): String = buildString {
        append("changed=").append(changed)
        if (!changed) {
            append("（恢复前后行数与内容哈希完全一致）")
            return@buildString
        }
        append(" tables=")
        append(
            changedTables.joinToString(",") { name ->
                val (b, a) = tableDeltas.getValue(name)
                "$name:$b->$a"
            }.ifEmpty { "none" },
        )
        append(" media=").append(mediaFilesBefore).append("->").append(mediaFilesAfter)
    }
}

/**
 * 计算一个数据库实例的内容指纹。
 *
 * 用的是与导出完全相同的一套分页查询与排序（[tableDumps]），所以「导出时的内容」与
 * 「恢复后的内容」可以逐字节比较，不会因为查询顺序不同而误报变化。
 */
internal suspend fun fingerprintOf(
    db: RecallDatabase,
    json: Json,
    pageSize: Int = BackupLimits.PAGE_ROWS,
): DbFingerprint = db.withReadTransaction {
    val dao = db.backupDao()
    val tables = tableDumps(dao)
    val counts = LinkedHashMap<String, Int>(32)
    val hashes = LinkedHashMap<String, String>(32)
    for (table in tables) {
        counts[table.field] = table.count()
        val digest = MessageDigest.getInstance("SHA-256")
        table.hashInto(json, digest, pageSize)
        hashes[table.field] = digest.digest().hexLower()
    }
    val settings = dao.settings()
    counts[BackupData.FIELD_SETTINGS] = if (settings == null) 0 else 1
    val settingsDigest = MessageDigest.getInstance("SHA-256")
    settingsDigest.update((settings?.let { json.encodeToString(SettingsEntity.serializer(), it) } ?: "null").toByteArray(Charsets.UTF_8))
    hashes[BackupData.FIELD_SETTINGS] = settingsDigest.digest().hexLower()

    DbFingerprint(
        rowCounts = counts,
        tableHashes = hashes,
        mediaInventoryHash = mediaInventoryHash(dao, pageSize),
    )
}

/** 媒体清单哈希：内容寻址路径 + sha256 + 字节数，逐条喂进摘要。 */
internal suspend fun mediaInventoryHash(dao: com.mustayot.recall.data.db.BackupDao, pageSize: Int): String {
    val digest = MessageDigest.getInstance("SHA-256")
    var cursor = ""
    var total = 0
    while (true) {
        val page = dao.pageMediaAssets(cursor, pageSize)
        if (page.isEmpty()) break
        for (asset in page) {
            digest.update("${asset.relativePath}|${asset.sha256}|${asset.bytes}\n".toByteArray(Charsets.UTF_8))
            total++
        }
        cursor = page.last().id
        if (page.size < pageSize) break
    }
    return digest.digest().hexLower() + ":n=$total"
}
