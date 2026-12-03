package com.mustayot.recall.pronunciation

import com.mustayot.recall.pronunciation.media.AudioFormat
import com.mustayot.recall.pronunciation.media.AudioFormatInspector
import com.mustayot.recall.pronunciation.media.InspectionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 真实媒体格式判定的测试（R1-A 第 3 节「校验真实媒体格式」）。
 *
 * 覆盖：合法 Ogg/Opus（含 OpusHead 结构）、Ogg 版本/segment 非法、首包非 Opus、
 * HTML 错误页冒充音频、JSON 错误响应、MP3（ID3 与同步字）、WAV(RIFF/WAVE)、过短文件。
 * 时长用 Ogg 页尾 granule 推算（JVM 侧也能给出真实 durationMs 证据）。
 */
class AudioFormatInspectorTest {

    private fun littleEndianInt(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte(),
    )

    private fun littleEndianLong(value: Long): ByteArray = ByteArray(8) { i ->
        ((value shr (8 * i)) and 0xFF).toByte()
    }

    /** 造一个结构完整的 Ogg 页（crc 故意留 0：我们不做 crc 校验，只做结构校验）。 */
    private fun oggPage(
        headerType: Int,
        granule: Long,
        sequence: Int,
        packet: ByteArray,
        segmentCountOverride: Int? = null,
        versionOverride: Int? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OggS".toByteArray(Charsets.ISO_8859_1))
        out.write(versionOverride ?: 0)
        out.write(headerType)
        out.write(littleEndianLong(granule))
        out.write(littleEndianInt(0x1234))
        out.write(littleEndianInt(sequence))
        out.write(ByteArray(4))
        out.write(segmentCountOverride ?: 1)
        if (segmentCountOverride != 0) out.write(packet.size and 0xFF)
        out.write(packet)
        return out.toByteArray()
    }

    private val opusHead: ByteArray = ByteArray(19).also { bytes ->
        "OpusHead".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 0)
        bytes[8] = 1 // version
        bytes[9] = 2 // channels
        littleEndianInt(48_000).copyInto(bytes, 12)
        bytes[18] = 0 // mapping family
    }

    private fun validOpusFile(lastGranule: Long = 48_000L): ByteArray {
        val head = oggPage(0x02, 0L, 0, opusHead)
        val tail = oggPage(0x04, lastGranule, 1, byteArrayOf(0x11, 0x22))
        val raw = head + tail
        return if (raw.size >= 200) raw else raw + ByteArray(200 - raw.size)
    }

    @Test
    fun `合法OggOpus被识别且能推出时长`() {
        val bytes = validOpusFile(lastGranule = 48_000L)
        val result = AudioFormatInspector.inspect(bytes)
        assertTrue("应判为合法：$result", result is InspectionResult.Valid)
        val format = (result as InspectionResult.Valid).format
        assertTrue(format is AudioFormat.OggOpus)
        assertEquals(2, (format as AudioFormat.OggOpus).channels)
        assertEquals(48_000, format.inputSampleRateHz)

        val file = File.createTempFile("opus", ".ogg")
        try {
            file.writeBytes(bytes)
            assertEquals("48000 个 48kHz 采样 = 1000ms", 1000L, AudioFormatInspector.oggDurationMs(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `Ogg版本非法被拒`() {
        val bytes = oggPage(0x02, 0L, 0, opusHead, versionOverride = 5) + ByteArray(200)
        val result = AudioFormatInspector.inspect(bytes)
        assertTrue(result is InspectionResult.Invalid)
        assertTrue((result as InspectionResult.Invalid).reason.contains("版本"))
    }

    @Test
    fun `Ogg首页没有BOS标志被拒`() {
        val bytes = oggPage(0x00, 0L, 0, opusHead) + ByteArray(200)
        val result = AudioFormatInspector.inspect(bytes)
        assertTrue(result is InspectionResult.Invalid)
        assertTrue((result as InspectionResult.Invalid).reason.contains("BOS"))
    }

    @Test
    fun `Ogg首页segment数为0被拒`() {
        val bytes = oggPage(0x02, 0L, 0, opusHead, segmentCountOverride = 0) + ByteArray(200)
        val result = AudioFormatInspector.inspect(bytes)
        assertTrue(result is InspectionResult.Invalid)
        assertTrue((result as InspectionResult.Invalid).reason.contains("segment"))
    }

    @Test
    fun `Ogg容器里首包不是Opus或Vorbis被拒`() {
        val packet = "SpeexHead".toByteArray(Charsets.ISO_8859_1) + ByteArray(8)
        // 给一个合法的第二页：否则会先被「页数不足 = 截断」拦下，测不到编解码判定
        val bytes = oggPage(0x02, 0L, 0, packet) +
            oggPage(0x04, 48_000L, 1, byteArrayOf(0x01, 0x02)) +
            ByteArray(200)
        val result = AudioFormatInspector.inspect(bytes)
        assertTrue(result is InspectionResult.Invalid)
        assertTrue((result as InspectionResult.Invalid).reason.contains("首包"))
    }

    @Test
    fun `HTML错误页冒充音频被拒`() {
        val html = "<!DOCTYPE html><html><head><title>404</title></head><body>Not Found</body></html>"
            .toByteArray(Charsets.UTF_8)
        val result = AudioFormatInspector.inspect(html + ByteArray(200))
        assertTrue(result is InspectionResult.Invalid)
        assertTrue((result as InspectionResult.Invalid).reason.contains("HTML"))
    }

    @Test
    fun `JSON错误响应被拒`() {
        val json = """{"error":"no such word"}""".toByteArray(Charsets.UTF_8)
        val result = AudioFormatInspector.inspect(json + ByteArray(200))
        assertTrue(result is InspectionResult.Invalid)
        assertTrue((result as InspectionResult.Invalid).reason.contains("JSON"))
    }

    @Test
    fun `MP3两种头都能识别`() {
        val id3 = "ID3".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(3, 0, 0, 0, 0, 0, 0) + ByteArray(200)
        assertTrue(AudioFormatInspector.inspect(id3) is InspectionResult.Valid)

        val sync = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00) + ByteArray(200)
        val result = AudioFormatInspector.inspect(sync)
        assertTrue(result is InspectionResult.Valid)
        assertTrue((result as InspectionResult.Valid).format is AudioFormat.Mp3)
    }

    @Test
    fun `WAV按RIFF与WAVE并读出声道采样率`() {
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.ISO_8859_1))
        out.write(littleEndianInt(1000))
        out.write("WAVE".toByteArray(Charsets.ISO_8859_1))
        out.write("fmt ".toByteArray(Charsets.ISO_8859_1))
        out.write(littleEndianInt(16))
        out.write(byteArrayOf(1, 0)) // PCM
        out.write(byteArrayOf(2, 0)) // channels = 2
        out.write(littleEndianInt(44_100))
        out.write(ByteArray(12))
        out.write(ByteArray(200))
        val result = AudioFormatInspector.inspect(out.toByteArray())
        assertTrue(result is InspectionResult.Valid)
        val format = (result as InspectionResult.Valid).format
        assertTrue(format is AudioFormat.Wav)
        assertEquals(2, (format as AudioFormat.Wav).channels)
        assertEquals(44_100, format.sampleRateHz)
    }

    @Test
    fun `合法OggVorbis被识别`() {
        // Vorbis 识别头：0x01 "vorbis" + version(4) + channels(1) + sampleRate(4)
        val vorbisHead = ByteArray(16).also { bytes ->
            bytes[0] = 0x01
            "vorbis".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 1)
            littleEndianInt(0).copyInto(bytes, 7)
            bytes[11] = 2
            littleEndianInt(44_100).copyInto(bytes, 12)
        }
        val head = oggPage(0x02, 0L, 0, vorbisHead)
        val tail = oggPage(0x04, 66_560L, 1, byteArrayOf(0x33, 0x44))
        val bytes = head + tail + ByteArray(200)
        val result = AudioFormatInspector.inspect(bytes)
        assertTrue("应判为合法：$result", result is InspectionResult.Valid)
        val format = (result as InspectionResult.Valid).format
        assertTrue(format is AudioFormat.OggVorbis)
        assertEquals(2, (format as AudioFormat.OggVorbis).channels)
        assertEquals(44_100, format.sampleRateHz)

        val file = File.createTempFile("vorbis", ".ogg")
        try {
            file.writeBytes(bytes)
            assertEquals("66560 采样 / 44100Hz ≈ 1509ms", 1509L, AudioFormatInspector.oggDurationMs(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `最后一页距离文件尾超过1KiB时仍然判合法`() {
        // 真机上踩到的坑：Commons 的 En-us-read.ogg 最后一页在距末尾 2494 字节处，
        // 用 1 KiB 窗口会误判成「截断」。这里固化正确行为。
        val head = oggPage(0x02, 0L, 0, opusHead)
        val filler = oggPage(0x00, 0L, 1, ByteArray(2000) { 0x55 })
        val last = oggPage(0x04, 48_000L, 2, byteArrayOf(0x66, 0x77))
        val bytes = head + filler + last + ByteArray(3000) { 0x00 }
        val result = AudioFormatInspector.inspect(bytes)
        assertTrue("尾页远离文件尾也必须判合法：$result", result is InspectionResult.Valid)
    }

    @Test
    fun `末尾找不到页签名时判为截断`() {
        val head = oggPage(0x02, 0L, 0, opusHead)
        // 尾部全是垃圾，没有任何 OggS
        val bytes = head + ByteArray(400) { 0x7F }
        val result = AudioFormatInspector.inspect(bytes)
        assertTrue(result is InspectionResult.Invalid)
        assertTrue((result as InspectionResult.Invalid).reason.contains("截断"))
    }

    @Test
    fun `过短文件直接判非法`() {
        val result = AudioFormatInspector.inspect(byteArrayOf(1, 2, 3))
        assertTrue(result is InspectionResult.Invalid)
        assertTrue((result as InspectionResult.Invalid).reason.contains("太小"))
    }

    @Test
    fun `未知魔数报出前四字节便于排查`() {
        val bytes = "XXXXYYYYZZZZ".toByteArray(Charsets.ISO_8859_1) + ByteArray(200)
        val result = AudioFormatInspector.inspect(bytes)
        assertTrue(result is InspectionResult.Invalid)
        assertTrue((result as InspectionResult.Invalid).reason.contains("58 58 58 58"))
    }
}
