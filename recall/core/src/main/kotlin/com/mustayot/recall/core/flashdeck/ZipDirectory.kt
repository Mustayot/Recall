package com.mustayot.recall.core.flashdeck

import com.mustayot.recall.core.importing.EntryTooLarge
import com.mustayot.recall.core.importing.ImportLimits
import com.mustayot.recall.core.importing.LimitScope
import com.mustayot.recall.core.importing.LimitedInputStream

/**
 * 最小 ZIP 中央目录解析（R03）。
 *
 * 为什么不用 `java.util.zip.ZipEntry` 就够了：JDK / Android 的 `ZipEntry` **不暴露外部属性**
 * （`external_attr`），因此无法判断某个条目是不是符号链接；而"拒绝符号链接"是整改硬要求。
 * 中央目录还在末尾，可以只保留包尾有限字节（[ImportLimits.MAX_CENTRAL_DIRECTORY_BYTES]）先做结构校验，
 * 再顺序流式读取条目内容——两遍都不需要把包读进内存。
 *
 * 只支持 ZIP32：ZIP64（0xFFFFFFFF / 0xFFFF 哨兵）直接拒绝，因为本协议的所有上限都远小于 4 GiB。
 */
internal object ZipDirectory {

    private const val EOCD_SIGNATURE = 0x06054b50L
    private const val CENTRAL_SIGNATURE = 0x02014b50L

    data class Record(
        val name: String,
        val flags: Int,
        val method: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val createSystem: Int,
        val externalAttributes: Long,
    ) {
        /** bit0 = 传统加密；出现即拒绝（本协议不加密，装成加密的包一律视为可疑）。 */
        val isEncrypted: Boolean get() = flags and 0x1 != 0

        /** Unix 模式高位 0xA000 = 符号链接。 */
        val isSymlink: Boolean get() = createSystem == 3 && ((externalAttributes ushr 16) and 0xF000) == 0xA000L

        /** 目录条目：名字以 `/` 结尾，或 DOS 目录位。 */
        val isDirectory: Boolean get() = name.endsWith("/") || (createSystem == 0 && (externalAttributes and 0x10L) != 0L)
    }

    data class Package(val records: List<Record>, val totalBytes: Long)

    /**
     * 顺序读完 [input]（累计字节受 [ImportLimits.MAX_PACKAGE_BYTES] 约束），只保留包尾
     * [ImportLimits.MAX_CENTRAL_DIRECTORY_BYTES] 字节用于解析中央目录。
     */
    fun inspect(input: LimitedInputStream): Package {
        val maxTail = ImportLimits.MAX_CENTRAL_DIRECTORY_BYTES
        val ring = ByteArray(maxTail)
        var writePos = 0
        var filled = 0
        val buffer = ByteArray(ImportLimits.READ_CHUNK_BYTES)
        while (true) {
            val n = input.read(buffer, 0, buffer.size)
            if (n <= 0) break
            var offset = 0
            var remaining = n
            while (remaining > 0) {
                val take = minOf(remaining, maxTail - writePos)
                System.arraycopy(buffer, offset, ring, writePos, take)
                writePos = (writePos + take) % maxTail
                offset += take
                remaining -= take
                filled = minOf(maxTail, filled + take)
            }
        }
        val tail = materialize(ring, writePos, filled, maxTail)
        val totalBytes = input.bytesRead
        val records = parseCentralDirectory(tail, totalBytes)
        return Package(records, totalBytes)
    }

    private fun materialize(ring: ByteArray, writePos: Int, filled: Int, maxTail: Int): ByteArray {
        val out = ByteArray(filled)
        if (filled < maxTail) {
            System.arraycopy(ring, 0, out, 0, filled)
        } else {
            val firstPart = maxTail - writePos
            System.arraycopy(ring, writePos, out, 0, firstPart)
            System.arraycopy(ring, 0, out, firstPart, writePos)
        }
        return out
    }

    private fun parseCentralDirectory(tail: ByteArray, totalBytes: Long): List<Record> {
        if (tail.size < 22) throw FlashdeckException(FlashdeckProblem.BadManifest("包尾不足，不是合法 ZIP"))

        var eocd = -1
        var i = tail.size - 22
        while (i >= 0) {
            if (le32(tail, i) == EOCD_SIGNATURE) {
                val commentLength = le16(tail, i + 20)
                if (i + 22 + commentLength == tail.size) {
                    eocd = i
                    break
                }
            }
            i--
        }
        if (eocd < 0) throw FlashdeckException(FlashdeckProblem.BadManifest("找不到 ZIP 中央目录（EOCD）"))

        val declaredCount = le16(tail, eocd + 10)
        val cdSize = le32(tail, eocd + 12)
        val cdOffset = le32(tail, eocd + 16)
        if (declaredCount == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
            throw FlashdeckException(FlashdeckProblem.BadManifest("不支持 ZIP64"))
        }
        if (declaredCount > ImportLimits.MAX_PACKAGE_ENTRIES) {
            throw FlashdeckException(FlashdeckProblem.TooManyEntries(declaredCount))
        }

        val tailStartInStream = totalBytes - tail.size
        // 中央目录正好结束在 EOCD 之前：用它自己的位置反推起点，而不是相信 EOCD 里的 cdOffset
        // （恶意包可以把 cdOffset 写成任意值；流式读取时我们本来就精确知道 EOCD 在哪里）。
        val cdEndInTail = eocd.toLong()
        val cdStartInTail = cdEndInTail - cdSize
        val declaredCdStartInTail = cdOffset - tailStartInStream
        if (declaredCdStartInTail != cdStartInTail) {
            // 声明偏移与实际不符：要么是伪造的包，要么是被截断的包。两者都拒绝。
            throw FlashdeckException(
                FlashdeckProblem.BadManifest(
                    "中央目录偏移与实际不符（声明 $declaredCdStartInTail，实际 $cdStartInTail）",
                ),
            )
        }
        if (cdStartInTail < 0) {
            throw EntryTooLarge(
                path = "中央目录",
                scope = LimitScope.STRUCTURE,
                limit = ImportLimits.MAX_CENTRAL_DIRECTORY_BYTES.toLong(),
                bytesRead = cdSize,
                detail = "中央目录超出可缓存的包尾范围",
            )
        }
        val cdEnd = cdStartInTail + cdSize
        if (cdEnd > tail.size) {
            throw FlashdeckException(FlashdeckProblem.BadManifest("中央目录被截断"))
        }

        val records = ArrayList<Record>(declaredCount)
        var p = cdStartInTail.toInt()
        val end = cdEnd.toInt()
        var index = 0
        while (p + 46 <= end) {
            if (le32(tail, p) != CENTRAL_SIGNATURE) {
                throw FlashdeckException(FlashdeckProblem.BadManifest("中央目录记录 #$index 签名不合法"))
            }
            val createSystem = le16(tail, p + 4) ushr 8
            val flags = le16(tail, p + 8)
            val method = le16(tail, p + 10)
            val compressedSize = le32(tail, p + 20)
            val uncompressedSize = le32(tail, p + 24)
            val nameLength = le16(tail, p + 28)
            val extraLength = le16(tail, p + 30)
            val commentLength = le16(tail, p + 32)
            val external = le32(tail, p + 38)
            if (p + 46 + nameLength > end) {
                throw FlashdeckException(FlashdeckProblem.BadManifest("中央目录记录 #$index 名称越界"))
            }
            val name = String(tail, p + 46, nameLength, Charsets.UTF_8)
            records += Record(
                name = name,
                flags = flags,
                method = method,
                compressedSize = compressedSize,
                uncompressedSize = uncompressedSize,
                createSystem = createSystem,
                externalAttributes = external,
            )
            p += 46 + nameLength + extraLength + commentLength
            index++
            if (index > ImportLimits.MAX_PACKAGE_ENTRIES) {
                throw FlashdeckException(FlashdeckProblem.TooManyEntries(index))
            }
        }
        return records
    }

    private fun le16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun le32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
}
