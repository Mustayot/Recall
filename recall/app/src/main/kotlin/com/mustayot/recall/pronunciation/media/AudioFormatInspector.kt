package com.mustayot.recall.pronunciation.media

import java.io.File
import java.io.RandomAccessFile

/**
 * 真实容器/编码判定（R1-A 第 3 节：校验真实媒体格式；HTML 错误页不许冒充音频）。
 *
 * 只看魔数与关键头部结构，**不看扩展名、不看 Content-Type** —— 这两样服务端都可能骗人。
 * 「能不能解码」在 Android 侧由 [AudioDecoder] 用 MediaMetadataRetriever 实测；JVM 测试里
 * 至少校验魔数 + Ogg 页头/OpusHead/Vorbis 头结构 + 文件头尾非空。
 *
 * 关于「尾部截断检查」的口径（写清楚，避免误判）：
 * Commons 上真实的 Ogg 文件最后一个页可能距离文件尾好几 KB（实测 `En-us-read.ogg` 尾页在
 * 距末尾 2494 字节处），所以**不能**用小窗口判断。这里改用「末尾 [TAIL_SCAN] 窗口内必须还能找到
 * Ogg 页签名，且整文件至少有 2 个页」，配合 Android 侧真实解码共同兜底。
 */
sealed interface AudioFormat {
    val mime: String
    val extension: String

    data class OggOpus(val channels: Int, val inputSampleRateHz: Int) : AudioFormat {
        override val mime: String get() = "audio/ogg"
        override val extension: String get() = "ogg"
    }

    data class OggVorbis(val channels: Int, val sampleRateHz: Int) : AudioFormat {
        override val mime: String get() = "audio/ogg"
        override val extension: String get() = "ogg"
    }

    /** 合法 Ogg 容器但首包不是 Opus/Vorbis（例如 Speex、FLAC-in-Ogg），不予采用。 */
    data class OggOther(val codec: String) : AudioFormat {
        override val mime: String get() = "audio/ogg"
        override val extension: String get() = "ogg"
    }

    data class Mp3(val hasId3: Boolean) : AudioFormat {
        override val mime: String get() = "audio/mpeg"
        override val extension: String get() = "mp3"
    }

    data class Wav(val channels: Int, val sampleRateHz: Int) : AudioFormat {
        override val mime: String get() = "audio/wav"
        override val extension: String get() = "wav"
    }
}

sealed interface InspectionResult {
    data class Valid(val format: AudioFormat, val detail: String) : InspectionResult
    data class Invalid(val reason: String) : InspectionResult
}

object AudioFormatInspector {

    /** 读文件头 + 文件尾，判断容器与编码。 */
    fun inspect(file: File): InspectionResult {
        if (!file.isFile) return InspectionResult.Invalid("文件不存在：${file.name}")
        val length = file.length()
        if (length < MIN_BYTES) return InspectionResult.Invalid("文件太小（$length 字节），不可能是有效音频")
        val reader = { offset: Long, size: Int -> readRange(file, offset, size) }
        val headSize = minOf(length, HEAD_BYTES.toLong()).toInt()
        val head = reader(0L, headSize)
        val tailNonEmpty = reader((length - minOf(length, TAIL_BYTES.toLong())), minOf(length, TAIL_BYTES.toLong()).toInt())
            .any { it != 0.toByte() }
        if (!tailNonEmpty) return InspectionResult.Invalid("文件尾部全为 0，疑似截断/占位文件")
        return inspectHead(head, length, reader)
    }

    /** 纯字节版本（单测用）。 */
    fun inspect(bytes: ByteArray): InspectionResult {
        if (bytes.size < MIN_BYTES) return InspectionResult.Invalid("文件太小（${bytes.size} 字节），不可能是有效音频")
        val reader = { offset: Long, size: Int ->
            val start = offset.toInt().coerceIn(0, bytes.size)
            val end = (start + size).coerceAtMost(bytes.size)
            bytes.copyOfRange(start, end)
        }
        return inspectHead(bytes.copyOfRange(0, minOf(bytes.size, HEAD_BYTES)), bytes.size.toLong(), reader)
    }

    private fun inspectHead(
        head: ByteArray,
        length: Long,
        readRange: (Long, Int) -> ByteArray,
    ): InspectionResult {
        // 1) HTML / 纯文本错误页（最常见的「冒充音频」）
        val prefix = String(head, Charsets.ISO_8859_1).trimStart().lowercase()
        if (prefix.startsWith("<!doctype") || prefix.startsWith("<html") || prefix.startsWith("<?xml")) {
            return InspectionResult.Invalid("内容是 HTML/XML 错误页面，不是音频")
        }
        if (prefix.startsWith("{") || prefix.startsWith("[")) {
            return InspectionResult.Invalid("内容是 JSON，不是音频（可能是 API 错误信息）")
        }

        // 2) Ogg
        if (head.size >= 4 && tagEquals(head, 0, "OggS")) return inspectOgg(head, length, readRange)

        // 3) MP3（ID3 头，或 0xFF 0xFB/0xF3/0xF2/0xE3 同步字）
        if (head.size >= 3 && tagEquals(head, 0, "ID3")) {
            val versionMajor = head[3].toInt() and 0xFF
            if (versionMajor !in 2..4) return InspectionResult.Invalid("ID3 版本非法（$versionMajor）")
            return InspectionResult.Valid(AudioFormat.Mp3(hasId3 = true), "ID3v2.$versionMajor 帧头")
        }
        if (head.size >= 2 && (head[0].toInt() and 0xFF) == 0xFF && (head[1].toInt() and 0xE0) == 0xE0) {
            return InspectionResult.Valid(AudioFormat.Mp3(hasId3 = false), "MPEG 音频同步字")
        }

        // 4) WAV
        if (head.size >= 12 && tagEquals(head, 0, "RIFF") && tagEquals(head, 8, "WAVE")) {
            val format = parseWavFormat(head)
            return InspectionResult.Valid(
                AudioFormat.Wav(channels = format?.first ?: 0, sampleRateHz = format?.second ?: 0),
                "RIFF/WAVE 容器",
            )
        }

        return InspectionResult.Invalid("无法识别的容器魔数（前 4 字节：${hex(head, 4)}）")
    }

    private fun inspectOgg(
        head: ByteArray,
        length: Long,
        readRange: (Long, Int) -> ByteArray,
    ): InspectionResult {
        if (head.size < 27) return InspectionResult.Invalid("Ogg 页头被截断（不足 27 字节）")
        val version = head[4].toInt() and 0xFF
        if (version != 0) return InspectionResult.Invalid("Ogg 版本非法（$version）")
        val headerType = head[5].toInt() and 0xFF
        if (headerType and 0x02 == 0) {
            return InspectionResult.Invalid("Ogg 首页缺少 BOS 标志（不是合法流的开头）")
        }
        val segmentCount = head[26].toInt() and 0xFF
        if (segmentCount == 0) return InspectionResult.Invalid("Ogg 首页 segment 数为 0")
        val segmentTableEnd = 27 + segmentCount
        if (head.size < segmentTableEnd) return InspectionResult.Invalid("Ogg segment 表被截断")
        val packetLength = (0 until segmentCount).sumOf { head[27 + it].toInt() and 0xFF }
        if (packetLength <= 0) return InspectionResult.Invalid("Ogg 首页首包长度为 0")
        if (head.size < segmentTableEnd + minOf(packetLength, 8)) {
            return InspectionResult.Invalid("Ogg 首页首包被截断")
        }
        val packetStart = segmentTableEnd
        val signature = String(head, packetStart, minOf(8, packetLength), Charsets.ISO_8859_1)

        // 尾部：末尾 TAIL_SCAN 窗口里必须至少还能找到 2 个 Ogg 页，否则视为下载中断的残文件。
        // （只找到 1 个 = 只有开头那个页，说明 body 传到一半就断了）
        val scanStart = (length - TAIL_SCAN).coerceAtLeast(0L)
        val tail = readRange(scanStart, (length - scanStart).toInt().coerceAtMost(TAIL_SCAN.toInt()))
        val pageCount = countOccurrences(tail, "OggS")
        if (pageCount < 2) {
            return InspectionResult.Invalid(
                "文件末尾 ${TAIL_SCAN / 1024} KiB 内只找到 $pageCount 个 Ogg 页签名，疑似截断",
            )
        }

        return when {
            signature.startsWith("OpusHead") -> {
                if (segmentTableEnd + 19 > head.size) return InspectionResult.Invalid("OpusHead 被截断")
                val channels = head[packetStart + 9].toInt() and 0xFF
                val sampleRate = readIntLe(head, packetStart + 12)
                if (channels <= 0) return InspectionResult.Invalid("OpusHead 声道数为 0")
                InspectionResult.Valid(
                    AudioFormat.OggOpus(channels = channels, inputSampleRateHz = sampleRate),
                    "Ogg 容器 + Opus 编码（OpusHead v${head[packetStart + 8].toInt() and 0xFF}，" +
                        "channels=$channels，inputRate=$sampleRate）",
                )
            }

            packetLength >= 7 && head[packetStart].toInt() == 0x01 &&
                String(head, packetStart + 1, 6, Charsets.ISO_8859_1) == "vorbis" -> {
                if (segmentTableEnd + 16 > head.size) return InspectionResult.Invalid("Vorbis 头被截断")
                val channels = head[packetStart + 11].toInt() and 0xFF
                val sampleRate = readIntLe(head, packetStart + 12)
                if (channels <= 0) return InspectionResult.Invalid("Vorbis 声道数为 0")
                InspectionResult.Valid(
                    AudioFormat.OggVorbis(channels = channels, sampleRateHz = sampleRate),
                    "Ogg 容器 + Vorbis 编码（channels=$channels，rate=$sampleRate）",
                )
            }

            else -> InspectionResult.Invalid("Ogg 容器内首包不是 Opus/Vorbis（签名：${signature.trim()}）")
        }
    }

    /**
     * 用 Ogg 尾页 granule 推算时长（JVM 里没有解码栈时，这是唯一的真实时长来源）。
     *
     * Opus 的 granule 以 48 kHz 计；Vorbis 以文件采样率计。其它容器此处返回 null（不猜）。
     */
    fun oggDurationMs(file: File): Long? {
        if (!file.isFile) return null
        val length = file.length()
        if (length < MIN_BYTES) return null
        val head = readRange(file, 0L, minOf(length, HEAD_BYTES.toLong()).toInt())
        if (head.size < 28 || !tagEquals(head, 0, "OggS")) return null
        val packetStart = 27 + (head[26].toInt() and 0xFF)
        if (packetStart + 8 > head.size) return null
        val signature = String(head, packetStart, 8, Charsets.ISO_8859_1)

        val sampleRate = when {
            signature.startsWith("OpusHead") -> 48_000L
            head[packetStart].toInt() == 0x01 &&
                String(head, packetStart + 1, 6, Charsets.ISO_8859_1) == "vorbis" -> {
                val rate = readIntLe(head, packetStart + 12)
                if (rate <= 0) return null else rate.toLong()
            }

            else -> return null
        }

        val scanStart = (length - TAIL_SCAN).coerceAtLeast(0L)
        val tail = readRange(file, scanStart, (length - scanStart).toInt().coerceAtMost(TAIL_SCAN.toInt()))
        val lastPage = lastIndexOf(tail, "OggS")
        if (lastPage < 0 || lastPage + 14 > tail.size) return null
        val granule = readLongLe(tail, lastPage + 6)
        if (granule <= 0) return null
        return granule * 1000L / sampleRate
    }

    private fun readRange(file: File, offset: Long, size: Int): ByteArray {
        if (size <= 0) return ByteArray(0)
        return RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset.coerceAtLeast(0L))
            val buffer = ByteArray(size)
            var read = 0
            while (read < size) {
                val n = raf.read(buffer, read, size - read)
                if (n <= 0) break
                read += n
            }
            if (read == size) buffer else buffer.copyOf(read)
        }
    }

    private fun parseWavFormat(head: ByteArray): Pair<Int, Int>? {
        val index = indexOf(head, "fmt ", start = 12)
        if (index < 0 || index + 16 > head.size) return null
        val channels = readShortLe(head, index + 10)
        val sampleRate = readIntLe(head, index + 12)
        return channels to sampleRate
    }

    private fun tagEquals(bytes: ByteArray, offset: Int, tag: String): Boolean {
        if (offset + tag.length > bytes.size) return false
        for (i in tag.indices) {
            if (bytes[offset + i].toInt() != tag[i].code) return false
        }
        return true
    }

    private fun indexOf(haystack: ByteArray, needle: String, start: Int = 0): Int {
        val target = needle.toByteArray(Charsets.ISO_8859_1)
        if (target.isEmpty()) return -1
        outer@ for (i in start..haystack.size - target.size) {
            for (j in target.indices) {
                if (haystack[i + j] != target[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun countOccurrences(haystack: ByteArray, needle: String): Int {
        var count = 0
        var from = 0
        while (true) {
            val index = indexOf(haystack, needle, from)
            if (index < 0) return count
            count++
            from = index + 1
        }
    }

    private fun lastIndexOf(haystack: ByteArray, needle: String): Int {
        var found = -1
        var from = 0
        while (true) {
            val index = indexOf(haystack, needle, from)
            if (index < 0) return found
            found = index
            from = index + 1
        }
    }

    private fun readIntLe(bytes: ByteArray, offset: Int): Int {
        if (offset + 4 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readShortLe(bytes: ByteArray, offset: Int): Int {
        if (offset + 2 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readLongLe(bytes: ByteArray, offset: Int): Long {
        if (offset + 8 > bytes.size) return 0
        var value = 0L
        for (i in 7 downTo 0) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private fun hex(bytes: ByteArray, count: Int): String =
        bytes.take(count).joinToString(" ") { "%02X".format(it) }

    private const val MIN_BYTES = 128
    private const val HEAD_BYTES = 4 * 1024
    private const val TAIL_BYTES = 1024

    /** 尾部扫描窗口：Commons 上真实 Ogg 的最后一页可能距文件尾好几 KB。 */
    private const val TAIL_SCAN = 64L * 1024L
}
