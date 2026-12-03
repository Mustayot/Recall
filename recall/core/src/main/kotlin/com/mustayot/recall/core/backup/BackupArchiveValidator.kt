package com.mustayot.recall.core.backup

import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** 校验通过后落到暂存目录的一个媒体文件。 */
data class StagedMediaEntry(
    val archivePath: String,
    /** 归档内相对路径去掉 `media/` 前缀后的部分，等于 `media_assets.relativePath` 去掉 `media/`。 */
    val relativePath: String,
    val file: File,
    val sha256: String,
    val bytes: Long,
)

/** 归档校验结果。 */
sealed interface ArchiveValidation {
    data class Ok(
        val manifest: BackupManifest,
        val dataFile: File,
        val dataSha256: String,
        val dataBytes: Long,
        val media: List<StagedMediaEntry>,
        val entryCount: Int,
        val totalBytes: Long,
    ) : ArchiveValidation

    data class Rejected(val rejection: BackupRejection) : ArchiveValidation
}

/**
 * 备份包静态校验器（R02）。
 *
 * 执行顺序（任何一步失败都抛带专属原因码的 [BackupRejection]）：
 *  1. **元数据级**：读中央目录 → 路径白名单/段级检查、条目数、声明大小、解压比、加密位、符号链接位、
 *     压缩方法、重复条目（原名 / 规范化后同名）。这一步**不解压任何正文**就能挡掉绝大部分攻击。
 *  2. **流式解压**：边读边计数边算 sha256；超过单条目上限或总量上限立刻中止；
 *     落盘前先写 `.incoming`，算完哈希再决定是否落位——目标已存在且内容不同则
 *     [BackupRejectReason.ILLEGAL_OVERWRITE]，绝不覆盖。
 *  3. **manifest 完整性**：条目集合双向对齐、sha256、字节数、条目数、总大小逐项核对。
 *
 * 全程不把条目正文读进内存：`data.json` 与音频都直接落暂存文件，内存里只留哈希与计数。
 */
class BackupArchiveValidator(
    private val maxEntries: Int = BackupLimits.MAX_ENTRIES,
    private val maxTotalBytes: Long = BackupLimits.MAX_TOTAL_UNCOMPRESSED_BYTES,
    private val maxCompressionRatio: Int = BackupLimits.MAX_COMPRESSION_RATIO,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    fun validate(archive: File, stagingRoot: File): ArchiveValidation = try {
        validateOrThrow(archive, stagingRoot)
    } catch (rejection: BackupRejection) {
        ArchiveValidation.Rejected(rejection)
    } catch (io: IOException) {
        ArchiveValidation.Rejected(
            BackupRejection(BackupRejectReason.ARCHIVE_TRUNCATED, "读取归档失败：${io.message}"),
        )
    }

    private fun validateOrThrow(archive: File, stagingRoot: File): ArchiveValidation.Ok {
        // ── 1. 元数据级：不读正文就先挡掉危险条目 ──
        val central = ZipCentralDirectory.read(archive)
        if (central.isEmpty()) {
            throw BackupRejection(BackupRejectReason.ARCHIVE_NOT_ZIP, "归档为空")
        }
        if (central.size > maxEntries) {
            throw BackupRejection(
                BackupRejectReason.ENTRY_COUNT_EXCEEDED,
                "条目数 ${central.size} 超过上限 $maxEntries",
            )
        }
        val seenNames = HashSet<String>(central.size * 2)
        val seenNormalized = HashMap<String, String>(central.size * 2)
        var declaredTotal = 0L
        for (meta in central) {
            ArchivePathPolicy.validate(meta.name)?.let { throw it }
            if (meta.isEncrypted) {
                throw BackupRejection(BackupRejectReason.ENTRY_ENCRYPTED, "条目被加密：${meta.name.escapeForLog()}")
            }
            if (meta.isSymlink) {
                throw BackupRejection(BackupRejectReason.ENTRY_SYMLINK, "条目是符号链接：${meta.name.escapeForLog()}")
            }
            if (meta.method != 0 && meta.method != 8) {
                throw BackupRejection(
                    BackupRejectReason.ENTRY_UNSUPPORTED_COMPRESSION,
                    "不支持的压缩方法 ${meta.method}：${meta.name.escapeForLog()}",
                )
            }
            val limit = BackupLimits.limitForEntry(meta.name)
            if (meta.uncompressedSize < 0 || meta.uncompressedSize > limit) {
                throw BackupRejection(
                    BackupRejectReason.ENTRY_TOO_LARGE,
                    "条目声明解压后 ${meta.uncompressedSize} 字节，超过上限 $limit：${meta.name.escapeForLog()}",
                )
            }
            if (meta.uncompressedSize >= BackupLimits.COMPRESSION_RATIO_CHECK_MIN_BYTES &&
                meta.declaredRatio > maxCompressionRatio
            ) {
                throw BackupRejection(
                    BackupRejectReason.COMPRESSION_RATIO_EXCEEDED,
                    "解压比 ${"%.1f".format(meta.declaredRatio)} 超过上限 $maxCompressionRatio" +
                        "（声明 ${meta.uncompressedSize}/${meta.compressedSize} 字节）：${meta.name.escapeForLog()}",
                )
            }
            declaredTotal += meta.uncompressedSize
            if (declaredTotal > maxTotalBytes) {
                throw BackupRejection(
                    BackupRejectReason.TOTAL_SIZE_EXCEEDED,
                    "声明解压总量超过上限 $maxTotalBytes 字节（已累计 $declaredTotal）",
                )
            }
            if (!seenNames.add(meta.name)) {
                throw BackupRejection(BackupRejectReason.ENTRY_DUPLICATE, "同名条目重复：${meta.name.escapeForLog()}")
            }
            val normalized = ArchivePathPolicy.normalizeForDuplicateCheck(meta.name)
            val previous = seenNormalized.put(normalized, meta.name)
            if (previous != null) {
                throw BackupRejection(
                    BackupRejectReason.ENTRY_DUPLICATE_NORMALIZED,
                    "规范化后同名条目重复：${meta.name.escapeForLog()} 与 ${previous.escapeForLog()}",
                )
            }
        }

        // ── 2. 流式解压 ──
        stagingRoot.deleteRecursively()
        if (!stagingRoot.mkdirs() && !stagingRoot.isDirectory) {
            throw BackupRejection(BackupRejectReason.UNKNOWN, "无法创建暂存目录 ${stagingRoot.path}")
        }
        val declaredByArchivePath = central.associateBy { it.name }
        val seenSha = HashMap<String, String>()
        val media = ArrayList<StagedMediaEntry>()
        var entryCount = 0
        var actualTotal = 0L

        // 三个已知根各自的落盘位置（其余根已在路径检查里被拒）
        var dataStaged: File? = null
        var dataSha: String? = null
        var dataBytes = 0L
        var manifestStaged: File? = null

        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                ArchivePathPolicy.validate(name)?.let { throw it }
                val declared = declaredByArchivePath[name]
                    ?: throw BackupRejection(
                        BackupRejectReason.ARCHIVE_TRUNCATED,
                        "条目不在中央目录中：${name.escapeForLog()}",
                    )
                val target = ArchivePathPolicy.resolveInside(stagingRoot, name)
                target.parentFile?.mkdirs()
                val incoming = File(target.parentFile, target.name + ".incoming")
                incoming.delete()
                val limit = BackupLimits.limitForEntry(name)
                val digest = MessageDigest.getInstance("SHA-256")
                var bytes = 0L
                var out: OutputStream? = null
                try {
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = try {
                            zip.read(buffer)
                        } catch (io: IOException) {
                            throw BackupRejection(
                                BackupRejectReason.ARCHIVE_TRUNCATED,
                                "解压条目失败（可能被截断或 CRC 不符）：${name.escapeForLog()}：${io.message}",
                            )
                        }
                        if (read <= 0) break
                        bytes += read
                        if (bytes > limit) {
                            throw BackupRejection(
                                BackupRejectReason.ENTRY_TOO_LARGE,
                                "条目实际解压超过上限 $limit 字节：${name.escapeForLog()}",
                            )
                        }
                        actualTotal += read
                        if (actualTotal > maxTotalBytes) {
                            throw BackupRejection(
                                BackupRejectReason.TOTAL_SIZE_EXCEEDED,
                                "实际解压总量超过上限 $maxTotalBytes 字节",
                            )
                        }
                        digest.update(buffer, 0, read)
                        val stream = out ?: incoming.outputStream().also { out = it }
                        stream.write(buffer, 0, read)
                    }
                    out?.flush()
                    out?.close()
                    out = null
                    if (bytes == 0L) incoming.createNewFile()
                } finally {
                    runCatching { out?.close() }
                }
                if (bytes != declared.uncompressedSize) {
                    incoming.delete()
                    throw BackupRejection(
                        BackupRejectReason.ARCHIVE_TRUNCATED,
                        "条目实际 $bytes 字节与中央目录声明 ${declared.uncompressedSize} 不一致：${name.escapeForLog()}",
                    )
                }
                val sha = digest.digest().toHexLower()
                val previousName = seenSha.put(sha, name)
                if (previousName != null) {
                    incoming.delete()
                    throw BackupRejection(
                        BackupRejectReason.ENTRY_DUPLICATE_CONTENT,
                        "两个条目内容相同（sha256=$sha）：${name.escapeForLog()} 与 ${previousName.escapeForLog()}",
                    )
                }
                // 拒绝非法覆盖：目标已存在且内容不同 → 不落位
                if (target.isFile) {
                    if (!canWriteWithoutOverwrite(target, sha)) {
                        incoming.delete()
                        throw BackupRejection(
                            BackupRejectReason.ILLEGAL_OVERWRITE,
                            "目标位置已存在同名但内容不同的文件，拒绝覆盖：${name.escapeForLog()}",
                        )
                    }
                    target.delete()
                }
                if (!incoming.renameTo(target)) {
                    incoming.copyTo(target, overwrite = true)
                    incoming.delete()
                }
                entryCount++
                when (ArchivePathPolicy.kindOf(name)) {
                    ArchiveEntryKind.MANIFEST -> manifestStaged = target
                    ArchiveEntryKind.DATA -> {
                        dataStaged = target
                        dataSha = sha
                        dataBytes = bytes
                    }

                    ArchiveEntryKind.MEDIA -> media += StagedMediaEntry(
                        archivePath = name,
                        relativePath = name.removePrefix(BackupPaths.MEDIA_PREFIX),
                        file = target,
                        sha256 = sha,
                        bytes = bytes,
                    )

                    ArchiveEntryKind.UNKNOWN -> throw BackupRejection(
                        BackupRejectReason.ENTRY_PATH_UNKNOWN_ROOT,
                        "白名单外的条目：${name.escapeForLog()}",
                    )
                }
                zip.closeEntry()
            }
        }

        val manifestFile = manifestStaged
            ?: throw BackupRejection(BackupRejectReason.MANIFEST_MISSING, "备份包缺少 ${BackupPaths.MANIFEST}")
        val stagedData = dataStaged
            ?: throw BackupRejection(BackupRejectReason.DATA_MISSING, "备份包缺少 ${BackupPaths.DATA}")

        val manifest = try {
            json.decodeFromString(BackupManifest.serializer(), manifestFile.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            throw BackupRejection(
                BackupRejectReason.MANIFEST_INVALID,
                "${BackupPaths.MANIFEST} 不是合法 JSON：${e.message}",
            )
        }
        if (manifest.format != BackupManifest.FORMAT) {
            throw BackupRejection(
                BackupRejectReason.MANIFEST_FORMAT,
                "不是 Recall 备份（format=${manifest.format.escapeForLog()}）",
            )
        }
        if (manifest.schemaVersion != BackupManifest.SCHEMA_VERSION) {
            throw BackupRejection(
                BackupRejectReason.MANIFEST_SCHEMA,
                "不支持的备份版本 ${manifest.schemaVersion}（本机支持 ${BackupManifest.SCHEMA_VERSION}）",
            )
        }

        // ── 3. manifest 完整性 ──
        val declaredByPath = LinkedHashMap<String, BackupFileEntry>(manifest.files.size * 2)
        for (file in manifest.files) {
            ArchivePathPolicy.validate(file.path)?.let { throw it }
            if (file.path == BackupPaths.MANIFEST) {
                throw BackupRejection(
                    BackupRejectReason.MANIFEST_SELF_REFERENCE,
                    "${BackupPaths.MANIFEST} 不能在 manifest.files 里列出自己（无法自哈希）",
                )
            }
            if (declaredByPath.put(file.path, file) != null) {
                throw BackupRejection(
                    BackupRejectReason.ENTRY_DUPLICATE,
                    "manifest.files 里重复列出：${file.path.escapeForLog()}",
                )
            }
        }

        val actualByPath = LinkedHashMap<String, Pair<String, Long>>(entryCount * 2)
        actualByPath[BackupPaths.DATA] = dataSha!! to dataBytes
        for (staged in media) {
            actualByPath[staged.archivePath] = staged.sha256 to staged.bytes
        }

        for ((path, entry) in declaredByPath) {
            val actual = actualByPath[path]
                ?: throw BackupRejection(
                    BackupRejectReason.MANIFEST_ENTRY_MISSING,
                    "备份缺少文件 $path（manifest 声明但归档内不存在）",
                )
            if (actual.second != entry.bytes) {
                throw BackupRejection(
                    BackupRejectReason.MANIFEST_SIZE_MISMATCH,
                    "文件字节数不符 $path：manifest=${entry.bytes} 实际=${actual.second}",
                )
            }
            if (!actual.first.equals(entry.sha256, ignoreCase = true)) {
                throw BackupRejection(
                    BackupRejectReason.MANIFEST_HASH_MISMATCH,
                    "校验和不符 $path：manifest=${entry.sha256} 实际=${actual.first}",
                )
            }
        }
        for (path in actualByPath.keys) {
            if (!declaredByPath.containsKey(path)) {
                throw BackupRejection(
                    BackupRejectReason.MANIFEST_ENTRY_EXTRA,
                    "归档里有 manifest 未声明的文件：$path",
                )
            }
        }
        if (manifest.entryCount != 0 && manifest.entryCount != actualByPath.size + 1) {
            throw BackupRejection(
                BackupRejectReason.MANIFEST_COUNT_MISMATCH,
                "条目数不符：manifest=${manifest.entryCount} 实际=${actualByPath.size + 1}",
            )
        }
        val declaredSum = declaredByPath.values.sumOf { it.bytes }
        if (manifest.totalBytes != 0L && manifest.totalBytes != declaredSum) {
            throw BackupRejection(
                BackupRejectReason.MANIFEST_TOTAL_SIZE_MISMATCH,
                "总大小不符：manifest=${manifest.totalBytes} 实际（不含 manifest 自身）=$declaredSum",
            )
        }

        return ArchiveValidation.Ok(
            manifest = manifest,
            dataFile = stagedData,
            dataSha256 = dataSha!!,
            dataBytes = dataBytes,
            media = media,
            entryCount = entryCount,
            totalBytes = actualTotal,
        )
    }

    companion object {
        internal const val BUFFER_SIZE = 64 * 1024

        /**
         * 写入前检查「目标已存在时内容是否相同」。相同时返回 true（幂等，可覆盖或跳过），
         * 不同时返回 false（调用方必须拒绝，不许覆盖）。
         */
        fun canWriteWithoutOverwrite(target: File, incomingSha256: String): Boolean {
            if (!target.isFile) return true
            return sha256Of(target).equals(incomingSha256, ignoreCase = true)
        }

        /** 流式算文件 sha256（不整读进内存）。 */
        fun sha256Of(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input: InputStream ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().toHexLower()
        }
    }
}
