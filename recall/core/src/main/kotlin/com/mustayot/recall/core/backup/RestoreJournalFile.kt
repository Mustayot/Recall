package com.mustayot.recall.core.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 恢复 journal 的**文件**记录（R2-01）。
 *
 * 为什么必须离开数据库：恢复要替换的正是那个数据库文件本身。journal 一旦存在库里，
 * 「旧库已删、新库未就位」这个窗口里 journal 就跟着库一起消失了，于是最关键的现场反而没有线索。
 * 所以 journal 存在 `files/restore-journal/` —— 既不在 databases/，也不在 files/media/。
 */
@Serializable
data class RestoreJournalRecord(
    val format: String = FORMAT,
    val schemaVersion: Int = SCHEMA_VERSION,
    val id: String,
    /** STAGING / STAGED / SWAPPING / SWAPPED / FAILED */
    val phase: String,
    val stagingDir: String? = null,
    val archivePath: String? = null,
    val scratchDbPath: String? = null,
    val dbFile: String? = null,
    val mediaDir: String? = null,
    val preRestoreDbPath: String? = null,
    val preRestoreMediaPath: String? = null,
    val startedAtUtcMillis: Long,
    val updatedAtUtcMillis: Long,
    val errorMessage: String? = null,
    /** 本次恢复要落到的目标世代（成功后库与媒体都写这个值）。 */
    val targetGeneration: Long = 0L,
    /** 已经提交时记录实际提交的世代；0 表示尚未提交。 */
    val committedGeneration: Long = 0L,
) {
    companion object {
        const val FORMAT: String = "recall.restore-journal"
        const val SCHEMA_VERSION: Int = 1
    }
}

/** 上一次「已提交」的短历史，用来和数据库里的世代交叉核对（不用于回滚）。 */
@Serializable
data class RestoreJournalHistory(
    val format: String = RestoreJournalRecord.FORMAT,
    val schemaVersion: Int = RestoreJournalRecord.SCHEMA_VERSION,
    val id: String,
    /** COMMITTED / ROLLED_BACK / FAILED */
    val outcome: String,
    val generation: Long,
    val mediaGeneration: Long,
    val atUtcMillis: Long,
) {
    companion object {
        const val OUTCOME_COMMITTED = "COMMITTED"
        const val OUTCOME_ROLLED_BACK = "ROLLED_BACK"
        const val OUTCOME_FAILED = "FAILED"
    }
}

/**
 * journal 写不进去（磁盘满 / 目录被占 / 权限不足）。
 *
 * 这是**必须能被检测到**的错误路径：写不进 journal 就不许继续往下做恢复，
 * 否则崩溃后现场不可判。
 */
class JournalWriteException(
    val detail: String,
    cause: Throwable? = null,
) : Exception("恢复 journal 写入失败：$detail", cause)

/**
 * 文件 journal 存储：`active.json` + `last-committed.json`。
 *
 * 写入是原子的：先写 `active.json.tmp` → `flush + fd.sync()` → `move(REPLACE_EXISTING)`，
 * 写完后**读回解析校验**（写一半 / 磁盘满留下的截断文件必须当场暴露，而不是等崩溃后再猜）。
 */
class RestoreJournalStore(rootDir: File) {

    val dir: File = File(rootDir, DIRECTORY_NAME)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun activeFile(): File = File(dir, ACTIVE_FILE)

    fun committedFile(): File = File(dir, COMMITTED_FILE)

    /** 目录存在且 active.json 存在 → 上一次恢复没有收尾。 */
    fun hasActive(): Boolean = activeFile().isFile

    fun readActive(): RestoreJournalRecord? {
        val file = activeFile()
        if (!file.isFile) return null
        return try {
            json.decodeFromString(RestoreJournalRecord.serializer(), file.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            // 文件存在但解析不了：这本身就是「journal 不可信」，交给调用方按 Indeterminate 处理
            throw JournalWriteException("active.json 无法解析（可能被截断）：${e.message}", e)
        }
    }

    fun writeActive(record: RestoreJournalRecord) {
        writeAtomically(activeFile(), json.encodeToString(RestoreJournalRecord.serializer(), record))
    }

    fun clearActive() {
        val file = activeFile()
        if (file.exists() && !file.delete()) {
            throw JournalWriteException("无法删除 ${file.path}")
        }
        File(file.path + TMP_SUFFIX).delete()
    }

    fun readCommitted(): RestoreJournalHistory? {
        val file = committedFile()
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString(RestoreJournalHistory.serializer(), file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    fun writeCommitted(history: RestoreJournalHistory) {
        writeAtomically(committedFile(), json.encodeToString(RestoreJournalHistory.serializer(), history))
    }

    /**
     * 原子写 + 读回校验。
     *
     * Windows 上 `File.renameTo` 在目标已存在时会失败，所以这里用
     * `Files.move(REPLACE_EXISTING)`；仍失败再退到「删目标 + rename」并复核内容。
     */
    private fun writeAtomically(target: File, text: String) {
        try {
            if (!dir.isDirectory && !dir.mkdirs()) {
                throw JournalWriteException("无法创建 journal 目录 ${dir.path}")
            }
        } catch (e: JournalWriteException) {
            throw e
        } catch (e: Exception) {
            throw JournalWriteException("无法创建 journal 目录 ${dir.path}：${e.message}", e)
        }
        if (dir.isFile) {
            throw JournalWriteException("journal 目录位置被文件占用：${dir.path}")
        }

        val tmp = File(target.path + TMP_SUFFIX)
        val bytes = text.toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (first: Exception) {
                runCatching { Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
                    .getOrElse {
                        target.delete()
                        if (!tmp.renameTo(target)) {
                            throw JournalWriteException(
                                "rename 失败（${target.name}）：${first.message} / ${it.message}",
                                it,
                            )
                        }
                    }
            }
        } catch (e: JournalWriteException) {
            throw e
        } catch (e: Exception) {
            tmp.delete()
            throw JournalWriteException("写入 ${target.path} 失败：${e.message}", e)
        }

        // 读回校验：写一半/磁盘满留下的截断内容必须当场暴露
        val readBack = try {
            target.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            throw JournalWriteException("写入后无法读回 ${target.path}：${e.message}", e)
        }
        if (readBack != text) {
            throw JournalWriteException(
                "写入后内容不一致（期望 ${bytes.size} 字节，实际 ${readBack.toByteArray(Charsets.UTF_8).size} 字节）",
            )
        }
    }

    companion object {
        const val DIRECTORY_NAME = "restore-journal"
        const val ACTIVE_FILE = "active.json"
        const val COMMITTED_FILE = "last-committed.json"
        const val TMP_SUFFIX = ".tmp"
    }
}

/** 恢复阶段常量（与契约 R2-01 一致）。 */
object RestoreJournalPhase {
    const val STAGING = "STAGING"
    const val STAGED = "STAGED"
    const val SWAPPING = "SWAPPING"
    const val SWAPPED = "SWAPPED"
    const val FAILED = "FAILED"
}
