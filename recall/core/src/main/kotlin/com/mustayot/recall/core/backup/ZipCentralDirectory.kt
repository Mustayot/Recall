package com.mustayot.recall.core.backup

import java.io.File
import java.io.RandomAccessFile

/**
 * 中央目录里的一个条目的元数据（未解压前就能拿到的全部事实）。
 */
data class ZipEntryMeta(
    val name: String,
    val flags: Int,
    val method: Int,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val crc32: Long,
    val unixMode: Int,
    val localHeaderOffset: Long,
    /** 中央目录里该记录相对文件头的偏移（测试用来定点篡改标志位/权限位，生产不用）。 */
    val centralHeaderOffset: Long = -1L,
) {
    /** 通用标志位 bit0：传统 ZipCrypto 加密。 */
    val isEncrypted: Boolean get() = flags and 0x0001 != 0

    /** Unix 权限位的文件类型位：0xA000 = 符号链接（zip-slip 的经典外挂）。 */
    val isSymlink: Boolean get() = unixMode and 0xF000 == 0xA000

    val isDirectory: Boolean get() = unixMode and 0xF000 == 0x4000 || name.endsWith("/")

    /** 声明解压比；compressedSize 为 0 时视为无穷大（空压缩却声明大解压必然是伪造）。 */
    val declaredRatio: Double
        get() = if (compressedSize <= 0L) Double.POSITIVE_INFINITY
        else uncompressedSize.toDouble() / compressedSize.toDouble()
}

/**
 * 自己解析 ZIP 中央目录。
 *
 * 为什么不用 `ZipFile`：`java.util.zip` 不暴露通用标志位（加密位）、压缩方法、Unix 权限位，
 * 而这些恰恰是「加密条目 / 符号链接条目 / zip bomb 声明大小」判定的依据；`ZipInputStream`
 * 甚至会在解到一半时才发现条目有问题。先读中央目录 → 元数据级先把危险条目挡掉 → 再流式解压，
 * 才能做到「不读一个字节的正文就拒绝」。
 */
object ZipCentralDirectory {

    private const val EOCD_SIGNATURE = 0x06054b50L
    private const val CD_SIGNATURE = 0x02014b50L
    private const val EOCD_MIN_SIZE = 22
    private const val MAX_COMMENT_SIZE = 0xFFFF

    /** 解析失败时抛 [BackupRejection]（不返回半成品，避免调用方误用）。 */
    @Throws(BackupRejection::class)
    fun read(archive: File): List<ZipEntryMeta> {
        if (!archive.isFile) {
            throw BackupRejection(BackupRejectReason.ARCHIVE_NOT_ZIP, "归档文件不存在：${archive.name}")
        }
        val length = archive.length()
        if (length < EOCD_MIN_SIZE) {
            throw BackupRejection(BackupRejectReason.ARCHIVE_NOT_ZIP, "文件太小，不是 ZIP：${length} 字节")
        }
        if (length > BackupLimits.MAX_ARCHIVE_BYTES) {
            throw BackupRejection(
                BackupRejectReason.ARCHIVE_TOO_LARGE,
                "归档 ${length} 字节超过上限 ${BackupLimits.MAX_ARCHIVE_BYTES}",
            )
        }

        RandomAccessFile(archive, "r").use { raf ->
            val eocdOffset = findEocd(raf, length)
                ?: throw BackupRejection(BackupRejectReason.ARCHIVE_NOT_ZIP, "找不到 ZIP 中央目录结束记录（不是 ZIP 或被截断）")

            raf.seek(eocdOffset)
            val eocd = ByteArray(EOCD_MIN_SIZE)
            raf.readFully(eocd)
            if (le32(eocd, 0) != EOCD_SIGNATURE) {
                throw BackupRejection(BackupRejectReason.ARCHIVE_NOT_ZIP, "EOCD 签名不符")
            }
            val totalEntries = le16(eocd, 10)
            val cdSize = le32(eocd, 12)
            val cdOffset = le32(eocd, 16)
            if (totalEntries == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
                throw BackupRejection(
                    BackupRejectReason.ARCHIVE_ZIP64_UNSUPPORTED,
                    "不支持 ZIP64 归档（条目数或偏移越界）",
                )
            }
            if (cdOffset + cdSize > length) {
                throw BackupRejection(
                    BackupRejectReason.ARCHIVE_TRUNCATED,
                    "中央目录越界：offset=$cdOffset size=$cdSize 文件=$length",
                )
            }
            if (totalEntries > BackupLimits.MAX_ENTRIES) {
                throw BackupRejection(
                    BackupRejectReason.ENTRY_COUNT_EXCEEDED,
                    "条目数 $totalEntries 超过上限 ${BackupLimits.MAX_ENTRIES}",
                )
            }

            raf.seek(cdOffset)
            val cd = ByteArray(cdSize.toInt())
            raf.readFully(cd)

            val entries = ArrayList<ZipEntryMeta>(totalEntries)
            var cursor = 0
            repeat(totalEntries) {
                if (cursor + 46 > cd.size || le32(cd, cursor) != CD_SIGNATURE) {
                    throw BackupRejection(
                        BackupRejectReason.ARCHIVE_TRUNCATED,
                        "中央目录第 ${entries.size + 1} 条记录损坏",
                    )
                }
                val flags = le16(cd, cursor + 8)
                val method = le16(cd, cursor + 10)
                val crc = le32(cd, cursor + 16)
                val compressedSize = le32(cd, cursor + 20)
                val uncompressedSize = le32(cd, cursor + 24)
                val nameLength = le16(cd, cursor + 28)
                val extraLength = le16(cd, cursor + 30)
                val commentLength = le16(cd, cursor + 32)
                val externalAttributes = le32(cd, cursor + 38)
                val localHeaderOffset = le32(cd, cursor + 42)
                val nameStart = cursor + 46
                if (nameStart + nameLength > cd.size) {
                    throw BackupRejection(BackupRejectReason.ARCHIVE_TRUNCATED, "中央目录文件名越界")
                }
                val name = String(cd, nameStart, nameLength, Charsets.UTF_8)
                entries += ZipEntryMeta(
                    name = name,
                    flags = flags,
                    method = method,
                    compressedSize = compressedSize,
                    uncompressedSize = uncompressedSize,
                    crc32 = crc,
                    unixMode = ((externalAttributes ushr 16) and 0xFFFF).toInt(),
                    localHeaderOffset = localHeaderOffset,
                    centralHeaderOffset = cdOffset + cursor,
                )
                cursor = nameStart + nameLength + extraLength + commentLength
            }
            return entries
        }
    }

    private fun findEocd(raf: RandomAccessFile, fileLength: Long): Long? {
        val window = minOf(fileLength, (EOCD_MIN_SIZE + MAX_COMMENT_SIZE).toLong()).toInt()
        val buffer = ByteArray(window)
        raf.seek(fileLength - window)
        raf.readFully(buffer)
        var i = window - EOCD_MIN_SIZE
        while (i >= 0) {
            if (le32(buffer, i) == EOCD_SIGNATURE) {
                val commentLength = le16(buffer, i + 20)
                if (i + EOCD_MIN_SIZE + commentLength == window) return fileLength - window + i
            }
            i--
        }
        return null
    }

    private fun le16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun le32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
}

/** 十六进制字符串（sha256 用）。 */
internal fun ByteArray.toHexLower(): String {
    val digits = "0123456789abcdef"
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = digits[v ushr 4]
        out[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(out)
}
