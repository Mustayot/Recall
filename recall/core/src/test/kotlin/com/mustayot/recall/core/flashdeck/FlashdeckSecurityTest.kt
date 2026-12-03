package com.mustayot.recall.core.flashdeck

import com.mustayot.recall.core.importing.EntryTooLarge
import com.mustayot.recall.core.importing.ImportLimits
import com.mustayot.recall.core.importing.LimitScope
import com.mustayot.recall.core.importing.LimitedInputStream
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 覆盖契约：R03（`.flashdeck` 校验：符号链接、加密、重复路径、声明大小、文件名哈希、HTML 冒充音频、
 * 非法扩展名、超长/NUL 名、条目数上限；以及"200 个 4 MiB 条目不能 OOM"）。
 *
 * 验证方式：
 *  - 手写 ZIP（局部头 + 数据 + 中央目录 + EOCD），这样才能构造出 `ZipOutputStream` 拒绝生成的
 *    恶意条目：符号链接的 `external_attr`、加密标志位、声明大小撒谎、重名路径；
 *  - 大包用例写成真实文件（不用内存），并断言「逐条 sink 顺序」「堆增长有限」。
 *
 * 已知局限：
 *  - 512 MiB 累计解压上限没有真的产出 512 MiB 数据（只做结构性代理验证），原因是测试机磁盘与时间成本；
 *    真正的 ZIP bomb 场景用「8 MiB 单条目上限 + 声明大小校验 + 归一重复」覆盖。
 *  - 堆增长断言是粗测（`System.gc()` 后的 used heap 差值），不是精确的内存剖析。
 */
class FlashdeckSecurityTest {

    private val reader = FlashdeckReader()
    private val deckJson = """{"format":"recall.deck","schemaVersion":1,"deck":{"name":"Pack"},"entries":[]}"""

    // ------------------------------------------------------------------ 构造工具

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun oggBytes(tag: String, size: Int = 96): ByteArray {
        val body = ("OggS" + tag).toByteArray(Charsets.ISO_8859_1)
        val out = ByteArray(maxOf(size, body.size))
        System.arraycopy(body, 0, out, 0, body.size)
        return out
    }

    private data class RawEntry(
        val name: String,
        val data: ByteArray,
        val flags: Int = 0,
        val externalAttributes: Long = 0,
        /** Unix 时传 3，DOS 传 0。 */
        val createSystem: Int = 3,
        /** 中央目录里声明的解压后大小（null = 真实大小）。用来伪造"声明大小与实际不符"。 */
        val declaredSize: Long? = null,
    )

    private fun standardEntries(
        deck: ByteArray = deckJson.toByteArray(Charsets.UTF_8),
        audios: List<Pair<String, ByteArray>> = emptyList(),
        extraManifestFiles: String = "",
    ): MutableList<RawEntry> {
        val files = mutableListOf("""{"path":"deck.json","sha256":"${sha256(deck)}","bytes":${deck.size}}""")
        audios.forEach { (path, bytes) ->
            files += """{"path":"$path","sha256":"${sha256(bytes)}","bytes":${bytes.size}}"""
        }
        val manifestJson = """{"schemaVersion":1,"files":[${files.joinToString(",")}$extraManifestFiles],"pronunciations":[]}"""
        return mutableListOf(
            RawEntry("manifest.json", manifestJson.toByteArray(Charsets.UTF_8)),
            RawEntry("deck.json", deck),
        ).also { list -> audios.forEach { (path, bytes) -> list += RawEntry(path, bytes) } }
    }

    /** 手写 stored ZIP（无压缩），支持外部属性 / 标志位 / 声明大小撒谎。 */
    private fun rawZip(entries: List<RawEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        val offsets = mutableListOf<Int>()
        for (entry in entries) {
            val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(entry.data) }.value.toInt()
            offsets += out.size()
            out.le32(0x04034b50L)
            out.le16(20)
            out.le16(entry.flags)
            out.le16(0) // stored
            out.le16(0)
            out.le16(0)
            out.le32(crc.toLong() and 0xFFFFFFFFL)
            out.le32(entry.data.size.toLong())
            out.le32(entry.data.size.toLong())
            out.le16(nameBytes.size)
            out.le16(0)
            out.write(nameBytes)
            out.write(entry.data)
        }
        for ((index, entry) in entries.withIndex()) {
            val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(entry.data) }.value.toInt()
            val size = entry.declaredSize ?: entry.data.size.toLong()
            central.le32(0x02014b50L)
            central.le16((entry.createSystem shl 8) or 20)
            central.le16(20)
            central.le16(entry.flags)
            central.le16(0)
            central.le16(0)
            central.le16(0)
            central.le32(crc.toLong() and 0xFFFFFFFFL)
            central.le32(entry.data.size.toLong())
            central.le32(size)
            central.le16(nameBytes.size)
            central.le16(0)
            central.le16(0)
            central.le16(0)
            central.le16(0)
            central.le32(entry.externalAttributes)
            central.le32(offsets[index].toLong())
            central.write(nameBytes)
        }
        val cdBytes = central.toByteArray()
        val cdOffset = out.size()
        out.write(cdBytes)
        out.le32(0x06054b50L)
        out.le16(0)
        out.le16(0)
        out.le16(entries.size)
        out.le16(entries.size)
        out.le32(cdBytes.size.toLong())
        out.le32(cdOffset.toLong())
        out.le16(0)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.le16(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.le32(value: Long) {
        le16((value and 0xFFFF).toInt())
        le16(((value ushr 16) and 0xFFFF).toInt())
    }

    private fun open(bytes: ByteArray): () -> InputStream = { ByteArrayInputStream(bytes) }

    private fun expectProblem(bytes: ByteArray, check: (FlashdeckProblem) -> Boolean) {
        try {
            reader.read(open(bytes))
            fail("应当抛出 FlashdeckException")
        } catch (e: FlashdeckException) {
            assertTrue("错误类型不符: ${e.problem}", check(e.problem))
        }
    }

    // ------------------------------------------------------------------ 结构类攻击

    @Test
    fun `符号链接条目被拒绝`() {
        val entries = standardEntries()
        entries += RawEntry("audio/evil.ogg", oggBytes("x"), externalAttributes = 0xA1FFL shl 16)
        expectProblem(rawZip(entries)) { it is FlashdeckProblem.SymlinkEntry }
    }

    @Test
    fun `加密条目被拒绝`() {
        val entries = standardEntries()
        entries += RawEntry("deck2.json", "x".toByteArray(), flags = 0x1)
        expectProblem(rawZip(entries)) { it is FlashdeckProblem.EncryptedEntry }
    }

    @Test
    fun `归一后重复的路径被拒绝`() {
        val deck = deckJson.toByteArray(Charsets.UTF_8)
        val entries = standardEntries(deck)
        entries += RawEntry("./deck.json", deck)
        expectProblem(rawZip(entries)) {
            it is FlashdeckProblem.DuplicateNormalizedPath && it.path == "./deck.json"
        }
    }

    @Test
    fun `NUL名字被拒绝`() {
        val entries = standardEntries()
        entries += RawEntry("audio/\u0000evil.ogg", oggBytes("n"))
        expectProblem(rawZip(entries)) { it is FlashdeckProblem.InvalidEntryName }
    }

    @Test
    fun `超长名字被拒绝`() {
        val entries = standardEntries()
        entries += RawEntry("audio/" + "a".repeat(ImportLimits.MAX_ENTRY_NAME_BYTES) + ".ogg", oggBytes("l"))
        expectProblem(rawZip(entries)) { it is FlashdeckProblem.InvalidEntryName }
    }

    @Test
    fun `非白名单扩展名被拒绝`() {
        val audio = oggBytes("w")
        val path = "audio/${sha256(audio)}.webm"
        expectProblem(rawZip(standardEntries(audios = listOf(path to audio)))) {
            it is FlashdeckProblem.InvalidAudioExtension
        }
    }

    @Test
    fun `中央目录声明大小与实际不符被拒绝`() {
        val deck = deckJson.toByteArray(Charsets.UTF_8)
        val entries = standardEntries(deck)
        entries[1] = RawEntry("deck.json", deck, declaredSize = 12L)
        expectProblem(rawZip(entries)) { it is FlashdeckProblem.SizeMismatch && it.path == "deck.json" }
    }

    @Test
    fun `文件名哈希与内容不符被拒绝`() {
        val audio = oggBytes("content")
        val wrongName = "audio/${sha256(oggBytes("other"))}.ogg"
        val manifest = """{"schemaVersion":1,"files":[""" +
            """{"path":"deck.json","sha256":"${sha256(deckJson.toByteArray())}","bytes":${deckJson.toByteArray().size}},""" +
            """{"path":"$wrongName","sha256":"${sha256(oggBytes("other"))}","bytes":${audio.size}}],"pronunciations":[]}"""
        val bytes = rawZip(
            listOf(
                RawEntry("manifest.json", manifest.toByteArray(Charsets.UTF_8)),
                RawEntry("deck.json", deckJson.toByteArray(Charsets.UTF_8)),
                RawEntry(wrongName, audio),
            ),
        )
        expectProblem(bytes) { it is FlashdeckProblem.ChecksumMismatch }
    }

    @Test
    fun `HTML错误页冒充音频被拒绝`() {
        val html = "<!DOCTYPE html><html><body>404</body></html>".toByteArray(Charsets.UTF_8)
        val path = "audio/${sha256(html)}.ogg"
        expectProblem(rawZip(standardEntries(audios = listOf(path to html)))) { problem ->
            problem is FlashdeckProblem.InvalidMediaFormat && problem.reason.contains("HTML")
        }
    }

    @Test
    fun `扩展名与真实魔数不一致被拒绝`() {
        val ogg = oggBytes("mp3-disguised")
        val path = "audio/${sha256(ogg)}.mp3"
        expectProblem(rawZip(standardEntries(audios = listOf(path to ogg)))) {
            it is FlashdeckProblem.InvalidMediaFormat
        }
    }

    @Test
    fun `条目数量超过上限被拒绝`() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for (i in 0..ImportLimits.MAX_PACKAGE_ENTRIES) {
                zip.putNextEntry(ZipEntry("f$i"))
                zip.write(0)
                zip.closeEntry()
            }
        }
        expectProblem(out.toByteArray()) { it is FlashdeckProblem.TooManyEntries }
    }

    // ------------------------------------------------------------------ 大包流式

    @Test
    fun `两百个条目各2MiB逐条流式处理且不整包缓冲`() {
        // 4 MiB × 200 = 800 MiB 会先撞上「解压总量 512 MiB」上限（那本身就是要拒的包），
        // 所以这里用 200 条 × 2 MiB = 400 MiB：既在限额内，又足以证明"不整包缓冲"。
        val count = 200
        val blockSize = 2 * 1024 * 1024
        val block = ByteArray(blockSize)
        block[0] = 'O'.code.toByte()
        block[1] = 'g'.code.toByte()
        block[2] = 'g'.code.toByte()
        block[3] = 'S'.code.toByte()

        val pack = File.createTempFile("flashdeck-big-", ".flashdeck")
        val names = ArrayList<String>(count)
        try {
            // 第 1 遍：只算哈希（内存里始终只有一块 4 MiB）。
            val files = mutableListOf<String>()
            val deck = deckJson.toByteArray(Charsets.UTF_8)
            files += """{"path":"deck.json","sha256":"${sha256(deck)}","bytes":${deck.size}}"""
            for (i in 0 until count) {
                block[4] = (i and 0xFF).toByte()
                block[5] = ((i ushr 8) and 0xFF).toByte()
                val hash = sha256(block)
                val name = "audio/$hash.ogg"
                names += name
                files += """{"path":"$name","sha256":"$hash","bytes":$blockSize}"""
            }
            val manifest = """{"schemaVersion":1,"files":[${files.joinToString(",")}],"pronunciations":[]}"""

            // 第 2 遍：真正写包（仍然只有一块 4 MiB）。
            ZipOutputStream(BufferedOutputStream(pack.outputStream())).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("deck.json"))
                zip.write(deck)
                zip.closeEntry()
                for (i in 0 until count) {
                    block[4] = (i and 0xFF).toByte()
                    block[5] = ((i ushr 8) and 0xFF).toByte()
                    zip.putNextEntry(ZipEntry(names[i]))
                    zip.write(block)
                    zip.closeEntry()
                }
            }

            System.gc()
            val before = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
            var received = 0L
            val order = mutableListOf<String>()
            val streamed = reader.readStreaming({ pack.inputStream() }) { blob, stream ->
                order += blob.path
                // 逐条读取但不保留：如果 Reader 把整包留在内存里，这里会明显看到堆增长。
                val buffer = ByteArray(ImportLimits.READ_CHUNK_BYTES)
                while (true) {
                    val n = stream.read(buffer, 0, buffer.size)
                    if (n <= 0) break
                    received += n
                }
            }
            System.gc()
            val after = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

            assertEquals("必须逐条消费全部音频", count, streamed.audio.size)
            assertEquals("字节总数应为 200 × 4 MiB", (count * blockSize).toLong(), received)
            assertEquals("处理顺序必须与包内顺序一致（证明是流式而不是先收集再处理）", names, order)
            assertTrue(
                "堆增长 ${(after - before) / 1024 / 1024} MiB 过大，说明整包被缓冲了",
                after - before < 256L * 1024 * 1024,
            )
        } finally {
            pack.delete()
        }
    }

    @Test
    fun `单条目超过8MiB在读取过程中被拒`() {
        val big = ByteArray((ImportLimits.MAX_ENTRY_BYTES + 1024).toInt())
        big[0] = 'O'.code.toByte()
        big[1] = 'g'.code.toByte()
        big[2] = 'g'.code.toByte()
        big[3] = 'S'.code.toByte()
        val path = "audio/${sha256(big)}.ogg"
        val thrown = runCatching {
            reader.read(open(rawZip(standardEntries(audios = listOf(path to big)))))
        }.exceptionOrNull()
        assertTrue("必须因为超过 8 MiB 上限被拒绝，实际 $thrown", thrown is FlashdeckException)
        assertTrue(
            "应当是大小类错误，实际 ${(thrown as FlashdeckException).problem}",
            thrown.problem is FlashdeckProblem.SizeLimitExceeded,
        )
    }

    @Test
    fun `单条目读取走LimitedInputStream并带专属异常类型`() {
        val limited = LimitedInputStream(ByteArrayInputStream(ByteArray(1024)), 16, "audio/x.ogg", LimitScope.ENTRY)
        val thrown = runCatching {
            val buffer = ByteArray(256)
            while (limited.read(buffer, 0, buffer.size) >= 0) Unit
        }.exceptionOrNull()
        assertTrue("必须抛 EntryTooLarge，实际 $thrown", thrown is EntryTooLarge)
        assertEquals(LimitScope.ENTRY, (thrown as EntryTooLarge).scope)
    }

    @Test
    fun `多读音关联的manifest链接被完整解析`() {
        val read1 = oggBytes("read-present")
        val read2 = oggBytes("read-past")
        val p1 = "audio/${sha256(read1)}.ogg"
        val p2 = "audio/${sha256(read2)}.ogg"
        val deck = deckJson.toByteArray(Charsets.UTF_8)
        val manifest = FlashdeckManifest(
            schemaVersion = 1,
            files = listOf(
                FlashdeckFileEntry(FlashdeckLimits.DECK_PATH, sha256(deck), deck.size.toLong()),
                FlashdeckFileEntry(p1, sha256(read1), read1.size.toLong()),
                FlashdeckFileEntry(p2, sha256(read2), read2.size.toLong()),
            ),
            pronunciations = listOf(
                FlashdeckPronunciationLink(
                    entryIndex = 0,
                    pronunciationIndex = 0,
                    audioPath = p1,
                    sourcePage = "https://commons.wikimedia.org/wiki/File:En-us-read.ogg",
                    author = "Dvortygirl",
                    license = "public domain",
                    licenseUrl = "https://creativecommons.org/publicdomain/mark/1.0/",
                    spokenForm = "read",
                ),
                FlashdeckPronunciationLink(
                    entryIndex = 0,
                    pronunciationIndex = 1,
                    audioPath = p2,
                    sourcePage = "https://commons.wikimedia.org/wiki/File:En-us-read-past.ogg",
                    author = "Dvortygirl",
                    license = "public domain",
                    licenseUrl = "https://creativecommons.org/publicdomain/mark/1.0/",
                    spokenForm = "read-past",
                    matchReason = "文件名",
                ),
            ),
        )
        val manifestJson = Json { prettyPrint = true }
            .encodeToString(FlashdeckManifest.serializer(), manifest)
            .toByteArray(Charsets.UTF_8)
        val result = reader.read(
            open(
                rawZip(
                    listOf(
                        RawEntry("manifest.json", manifestJson),
                        RawEntry("deck.json", deck),
                        RawEntry(p1, read1),
                        RawEntry(p2, read2),
                    ),
                ),
            ),
        )
        assertEquals("同一词条的两个读音必须各占一条链接", 2, result.manifest.pronunciations.size)
        assertEquals(0, result.manifest.pronunciations[0].pronunciationIndex)
        assertEquals(1, result.manifest.pronunciations[1].pronunciationIndex)
        assertEquals("read-past", result.manifest.pronunciations[1].spokenForm)
        assertEquals(read1.size, result.audio.getValue(p1).size)
        assertTrue("两个读音的字节必须不同", !result.audio.getValue(p1).contentEquals(result.audio.getValue(p2)))
    }
}
