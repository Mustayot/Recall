package com.mustayot.recall.pronunciation

import java.io.ByteArrayOutputStream

/**
 * 测试用的「结构完整」的 Ogg/Opus 字节。
 *
 * 注意：这不是从网上下载的音频，只用于验证格式判定与入库流程的结构正确性；
 * 真实音频覆盖率证据只由 `AudioCoverageRealNetworkTest` 产生（真实联网下载）。
 * 任何把这里的字节当成「真音频证据」的用法都是错的。
 */
object TestAudioBytes {

    private fun littleEndianInt(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte(),
    )

    private fun littleEndianLong(value: Long): ByteArray = ByteArray(8) { i ->
        ((value shr (8 * i)) and 0xFF).toByte()
    }

    fun oggPage(headerType: Int, granule: Long, sequence: Int, packet: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OggS".toByteArray(Charsets.ISO_8859_1))
        out.write(0)
        out.write(headerType)
        out.write(littleEndianLong(granule))
        out.write(littleEndianInt(0x1234))
        out.write(littleEndianInt(sequence))
        out.write(ByteArray(4))
        out.write(1)
        out.write(packet.size and 0xFF)
        out.write(packet)
        return out.toByteArray()
    }

    private val opusHead: ByteArray = ByteArray(19).also { bytes ->
        "OpusHead".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 0)
        bytes[8] = 1
        bytes[9] = 2
        littleEndianInt(48_000).copyInto(bytes, 12)
        bytes[18] = 0
    }

    /** 一份合法 Ogg/Opus；[lastGranule] 决定 Ogg 尾页 granule（48000 = 1000ms）。 */
    fun validOpus(lastGranule: Long = 48_000L, filler: Byte = 0x11): ByteArray {
        val head = oggPage(0x02, 0L, 0, opusHead)
        val tail = oggPage(0x04, lastGranule, 1, byteArrayOf(filler, filler))
        val raw = head + tail
        return if (raw.size >= 200) raw else raw + ByteArray(200 - raw.size) { filler }
    }

    /** 合法但内容不同的两份（用于「异音同形词两个 sha256 不同」）。 */
    fun validOpusA(): ByteArray = validOpus(lastGranule = 48_000L, filler = 0x11)

    fun validOpusB(): ByteArray = validOpus(lastGranule = 24_000L, filler = 0x22)

    /** 合法 WAV（手动替换测试用）。 */
    fun validWav(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.ISO_8859_1))
        out.write(littleEndianInt(1000))
        out.write("WAVE".toByteArray(Charsets.ISO_8859_1))
        out.write("fmt ".toByteArray(Charsets.ISO_8859_1))
        out.write(littleEndianInt(16))
        out.write(byteArrayOf(1, 0))
        out.write(byteArrayOf(1, 0))
        out.write(littleEndianInt(16_000))
        out.write(ByteArray(12))
        out.write(ByteArray(400))
        return out.toByteArray()
    }

    val html: ByteArray =
        "<!DOCTYPE html><html><body>404 Not Found</body></html>".toByteArray(Charsets.UTF_8) + ByteArray(200)

    val corruptOgg: ByteArray = "OggS".toByteArray(Charsets.ISO_8859_1) + ByteArray(300) { 0x7F }
}
