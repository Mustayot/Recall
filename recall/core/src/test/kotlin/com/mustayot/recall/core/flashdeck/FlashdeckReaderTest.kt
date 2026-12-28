package com.mustayot.recall.core.flashdeck

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 覆盖契约：§5（`.flashdeck` 增强包：manifest + deck.json + audio，禁止网络下载、路径穿越、符号链接、
 * ZIP bomb、重复路径、校验和不符、未知文件；限制解压字节数与媒体数量）、§13.3（固定允许路径
 * `manifest.json`/`deck.json`/`audio/<sha256>.<ext>`，音频 8 MiB 上限，允许 mp3/ogg/wav/m4a）、
 * §14 P2-02（路径穿越 / ZIP bomb / 坏哈希）。
 *
 * 验证方式：用 [ZipOutputStream] 现场造包（重复路径必须手写 raw ZIP，因为 JDK 的 ZipOutputStream
 * 拒绝写重名条目），每个非法场景断言抛出的**具体 [FlashdeckProblem] 子类型**。
 *
 * 已知局限：
 *  - 512 MiB 总解压上限没有实测（要真的产出 512 MiB 数据），只用 8 MiB 单音频上限与重复/穿越等
 *    结构性限制做代理验证；ZIP bomb 的"声明大小撒谎"场景用压缩率极高的重复数据近似真实攻击。
 *  - 加密条目无法用 JDK API 生成，`EncryptedOrUnreadable` 分支未覆盖（记为 NOT COVERED）。
 */
class FlashdeckReaderTest {

    private val reader = FlashdeckReader()
    private val json = Json { ignoreUnknownKeys = false }

    private val deckJson = """{"format":"recall.deck","schemaVersion":1,"deck":{"name":"Pack"},"entries":[]}"""

    // ------------------------------------------------------------------ 造包工具

    private fun sha256(bytes: ByteArray): String = FlashdeckReader.sha256Hex(bytes)

    private fun manifest(entries: List<Pair<String, ByteArray>>): ByteArray {
        val files = entries.joinToString(",") { (path, bytes) ->
            """{"path":"$path","sha256":"${sha256(bytes)}","bytes":${bytes.size}}"""
        }
        return """{"schemaVersion":1,"files":[$files]}""".toByteArray(Charsets.UTF_8)
    }

    /** 正常包：manifest.json + 给定条目。 */
    private fun zipOf(entries: List<Pair<String, ByteArray>>, manifestOverride: ByteArray? = null): ByteArray {
        val all = buildList {
            add(FlashdeckLimits.MANIFEST_PATH to (manifestOverride ?: manifest(entries)))
            addAll(entries)
        }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in all) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun open(bytes: ByteArray) = { ByteArrayInputStream(bytes) }

    private fun expectProblem(bytes: ByteArray, check: (FlashdeckProblem) -> Boolean) {
        try {
            reader.read(open(bytes))
            fail("应当抛出 FlashdeckException")
        } catch (e: FlashdeckException) {
            assertTrue("错误类型不符: ${e.problem}", check(e.problem))
        }
    }

    /**
     * 手写 stored(无压缩) ZIP，用于生成 JDK ZipOutputStream 拒绝的重名条目。
     * 结构：local header + data（每条目），central directory，EOCD。
     */
    private fun rawZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        val offsets = mutableListOf<Int>()
        for ((name, data) in entries) {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(data) }.value.toInt()
            offsets += out.size()
            out.le32(0x04034b50)
            out.le16(20)      // version needed
            out.le16(0)       // flags
            out.le16(0)       // method: stored
            out.le16(0)       // time
            out.le16(0)       // date
            out.le32(crc)
            out.le32(data.size)
            out.le32(data.size)
            out.le16(nameBytes.size)
            out.le16(0)       // extra
            out.write(nameBytes)
            out.write(data)
        }
        for ((index, entry) in entries.withIndex()) {
            val nameBytes = entry.first.toByteArray(Charsets.UTF_8)
            val data = entry.second
            val crc = CRC32().apply { update(data) }.value.toInt()
            central.le32(0x02014b50)
            central.le16(20)  // version made by
            central.le16(20)  // version needed
            central.le16(0)
            central.le16(0)
            central.le16(0)
            central.le16(0)
            central.le32(crc)
            central.le32(data.size)
            central.le32(data.size)
            central.le16(nameBytes.size)
            central.le16(0)
            central.le16(0)
            central.le16(0)
            central.le16(0)
            central.le32(0)
            central.le32(offsets[index])
            central.write(nameBytes)
        }
        val cdBytes = central.toByteArray()
        // 中央目录的起始偏移必须在写 EOCD 之前取，否则会把 EOCD 头部算进去（旧版本钉死的 bug）。
        val cdOffset = out.size()
        out.write(cdBytes)
        out.le32(0x06054b50)
        out.le16(0)
        out.le16(0)
        out.le16(entries.size)
        out.le16(entries.size)
        out.le32(cdBytes.size)
        out.le32(cdOffset)
        out.le16(0)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.le16(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.le32(value: Int) {
        le16(value and 0xFFFF)
        le16((value ushr 16) and 0xFFFF)
    }

    // ------------------------------------------------------------------ 合法包

    @Test
    fun `合法包通过并返回deck与音频`() {
        val audio = byteArrayOf(0x49, 0x44, 0x33, 1, 2, 3)
        val audioPath = "audio/${sha256(audio)}.mp3"
        val pack = zipOf(
            listOf(
                FlashdeckLimits.DECK_PATH to deckJson.toByteArray(Charsets.UTF_8),
                audioPath to audio,
            ),
        )
        val result = reader.read(open(pack))
        assertEquals(deckJson, result.deckJson)
        assertEquals(1, result.audio.size)
        assertTrue(result.audio.containsKey(audioPath))
        assertEquals(1, result.manifest.schemaVersion)
    }

    @Test
    fun `只有文本没有音频的包也合法`() {
        val pack = zipOf(listOf(FlashdeckLimits.DECK_PATH to deckJson.toByteArray(Charsets.UTF_8)))
        val result = reader.read(open(pack))
        assertTrue(result.audio.isEmpty())
    }

    // ------------------------------------------------------------------ 结构类拒绝

    @Test
    fun `未许可的额外文件报UnknownEntry`() {
        val pack = zipOf(
            listOf(
                FlashdeckLimits.DECK_PATH to deckJson.toByteArray(Charsets.UTF_8),
                "README.txt" to "hi".toByteArray(),
            ),
        )
        expectProblem(pack) { it is FlashdeckProblem.UnknownEntry && it.path == "README.txt" }
    }

    @Test
    fun `路径穿越报PathTraversal`() {
        val pack = zipOf(
            listOf(
                FlashdeckLimits.DECK_PATH to deckJson.toByteArray(Charsets.UTF_8),
                "../../etc/passwd" to "x".toByteArray(),
            ),
        )
        expectProblem(pack) { it is FlashdeckProblem.PathTraversal }
    }

    @Test
    fun `绝对路径报PathTraversal`() {
        val pack = zipOf(
            listOf(
                FlashdeckLimits.DECK_PATH to deckJson.toByteArray(Charsets.UTF_8),
                "/data/local/tmp/evil.so" to "x".toByteArray(),
            ),
        )
        expectProblem(pack) { it is FlashdeckProblem.PathTraversal }
    }

    @Test
    fun `重复路径报DuplicatePath`() {
        val deckBytes = deckJson.toByteArray(Charsets.UTF_8)
        val pack = rawZip(
            listOf(
                FlashdeckLimits.MANIFEST_PATH to manifest(listOf(FlashdeckLimits.DECK_PATH to deckBytes)),
                FlashdeckLimits.DECK_PATH to deckBytes,
                FlashdeckLimits.DECK_PATH to deckBytes,
            ),
        )
        expectProblem(pack) { it is FlashdeckProblem.DuplicatePath && it.path == FlashdeckLimits.DECK_PATH }
    }

    @Test
    fun `目录条目报DirectoryEntry`() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("audio/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(FlashdeckLimits.DECK_PATH))
            zip.write(deckJson.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(FlashdeckLimits.MANIFEST_PATH))
            zip.write(manifest(listOf(FlashdeckLimits.DECK_PATH to deckJson.toByteArray(Charsets.UTF_8))))
            zip.closeEntry()
        }
        expectProblem(out.toByteArray()) { it is FlashdeckProblem.DirectoryEntry }
    }

    @Test
    fun `校验和不符报ChecksumMismatch`() {
        val deckBytes = deckJson.toByteArray(Charsets.UTF_8)
        val lyingManifest = """{"schemaVersion":1,"files":[{"path":"deck.json","sha256":"${"0".repeat(64)}","bytes":${deckBytes.size}}]}"""
            .toByteArray(Charsets.UTF_8)
        val pack = zipOf(listOf(FlashdeckLimits.DECK_PATH to deckBytes), manifestOverride = lyingManifest)
        expectProblem(pack) { it is FlashdeckProblem.ChecksumMismatch && it.path == FlashdeckLimits.DECK_PATH }
    }

    @Test
    fun `缺deck_json报MissingFile`() {
        val audio = byteArrayOf(1, 2, 3)
        val pack = zipOf(listOf("audio/${sha256(audio)}.wav" to audio))
        expectProblem(pack) { it is FlashdeckProblem.MissingFile && it.path == FlashdeckLimits.DECK_PATH }
    }

    @Test
    fun `缺manifest报MissingFile`() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(FlashdeckLimits.DECK_PATH))
            zip.write(deckJson.toByteArray())
            zip.closeEntry()
        }
        expectProblem(out.toByteArray()) { it is FlashdeckProblem.MissingFile && it.path == FlashdeckLimits.MANIFEST_PATH }
    }

    @Test
    fun `manifest声明了音频但包里没有报MissingFile`() {
        val audio = byteArrayOf(9, 9, 9)
        val audioPath = "audio/${sha256(audio)}.ogg"
        val declaredOnly = manifest(
            listOf(
                FlashdeckLimits.DECK_PATH to deckJson.toByteArray(Charsets.UTF_8),
                audioPath to audio,
            ),
        )
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(FlashdeckLimits.MANIFEST_PATH))
            zip.write(declaredOnly)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(FlashdeckLimits.DECK_PATH))
            zip.write(deckJson.toByteArray())
            zip.closeEntry()
        }
        expectProblem(out.toByteArray()) { it is FlashdeckProblem.MissingFile && it.path == audioPath }
    }

    @Test
    fun `条目未在manifest登记报BadManifest`() {
        val deckBytes = deckJson.toByteArray(Charsets.UTF_8)
        val emptyManifest = """{"schemaVersion":1,"files":[]}""".toByteArray()
        val pack = zipOf(listOf(FlashdeckLimits.DECK_PATH to deckBytes), manifestOverride = emptyManifest)
        expectProblem(pack) { it is FlashdeckProblem.BadManifest }
    }

    @Test
    fun `不支持的manifest版本报BadManifest`() {
        val deckBytes = deckJson.toByteArray(Charsets.UTF_8)
        val badVersion = """{"schemaVersion":2,"files":[{"path":"deck.json","sha256":"${sha256(deckBytes)}","bytes":${deckBytes.size}}]}"""
            .toByteArray()
        val pack = zipOf(listOf(FlashdeckLimits.DECK_PATH to deckBytes), manifestOverride = badVersion)
        expectProblem(pack) { it is FlashdeckProblem.BadManifest }
    }

    @Test
    fun `manifest本身不是合法JSON报BadManifest`() {
        val deckBytes = deckJson.toByteArray(Charsets.UTF_8)
        val pack = zipOf(listOf(FlashdeckLimits.DECK_PATH to deckBytes), manifestOverride = "{oops".toByteArray())
        expectProblem(pack) { it is FlashdeckProblem.BadManifest }
    }

    // ------------------------------------------------------------------ 音频限制

    @Test
    fun `非法音频扩展名报InvalidAudioExtension`() {
        val audio = byteArrayOf(1, 2, 3, 4)
        val pack = zipOf(
            listOf(
                FlashdeckLimits.DECK_PATH to deckJson.toByteArray(Charsets.UTF_8),
                "audio/${sha256(audio)}.txt" to audio,
            ),
        )
        expectProblem(pack) { it is FlashdeckProblem.InvalidAudioExtension }
    }

    @Test
    fun `音频超过8MiB报SizeLimitExceeded`() {
        val big = ByteArray((FlashdeckLimits.MAX_AUDIO_BYTES + 1).toInt())
        val pack = zipOf(
            listOf(
                FlashdeckLimits.DECK_PATH to deckJson.toByteArray(Charsets.UTF_8),
                "audio/${sha256(big)}.mp3" to big,
            ),
        )
        expectProblem(pack) { it is FlashdeckProblem.SizeLimitExceeded && it.path.startsWith("audio/") }
    }

    @Test
    fun `音频文件名不是sha256形状时报PathTraversal即非法路径`() {
        val audio = byteArrayOf(1, 2, 3)
        val pack = zipOf(
            listOf(
                FlashdeckLimits.DECK_PATH to deckJson.toByteArray(Charsets.UTF_8),
                "audio/track1.mp3" to audio,
            ),
        )
        expectProblem(pack) { it is FlashdeckProblem.PathTraversal }
    }
}
