package com.mustayot.recall.core.importing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InputStream

/**
 * 覆盖契约：R03（所有 JSON 输入必须在**读取过程中**执行字节限制；禁止 `readBytes()` 后判断大小）。
 *
 * 验证方式：
 *  - 自造 [CountingSource] 记录「最大单次读取长度」与「总读取字节」，断言流式读取器一次只要 ≤ 32 KiB，
 *    并且 `EntryTooLarge` 是在超限那一刻抛出的（此后不再继续读剩余内容）；
 *  - `ImportValidator.parseStream` 走两遍流式路径（[JsonScanner] + `decodeFromStream`），
 *    断言具体错误码。
 *
 * 已知局限：
 *  - 64 MiB 总字节上限用「注入小 limit 的 [LimitedInputStream]」等价验证，不真的构造 64 MiB 字符串
 *    （构造 64 MiB 字符串本身就会让测试进程吃掉 128 MiB 堆，与"避免 OOM"的初衷相反）。
 *  - 「不整体缓冲」用单次读取长度 + 总读取量做代理断言，不是堆快照。
 */
class LimitedStreamTest {

    private val validEntry =
        """{"word":"apple","kind":"word","pos":"noun","meaningZh":"苹果","pronunciations":[{"ipaUs":"/ˈæp.əl/"}]}"""

    private fun document(entries: List<String>, deckName: String = "流式测试"): String =
        """{"format":"recall.deck","schemaVersion":1,"deck":{"name":"$deckName"},"entries":[${entries.joinToString(",")}]}"""

    private fun codes(outcome: ValidationOutcome): List<ImportErrorCode> =
        (outcome as ValidationOutcome.Failure).errors.map { it.code }

    private fun parse(text: String) =
        ImportValidator.parseStream(open = { CountingSource(text.toByteArray(Charsets.UTF_8)) })

    /** 记录单次读取上限与总读取量的内存流，用来断言"没有整体缓冲"。 */
    private class CountingSource(private val payload: ByteArray) : InputStream() {
        var maxSingleRead = 0
        var totalRead = 0L
        private var position = 0

        override fun read(): Int {
            if (position >= payload.size) return -1
            totalRead += 1
            if (maxSingleRead < 1) maxSingleRead = 1
            return payload[position++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= payload.size) return -1
            val n = minOf(len, payload.size - position)
            System.arraycopy(payload, position, b, off, n)
            position += n
            totalRead += n
            if (n > maxSingleRead) maxSingleRead = n
            return n
        }
    }

    /** 永不结束的流：用来证明超限会在读到上限的那一刻停下，不会读完整条流。 */
    private class InfiniteSource : InputStream() {
        var totalRead = 0L
        override fun read(): Int {
            totalRead += 1
            return 'a'.code
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            java.util.Arrays.fill(b, off, off + len, 'a'.code.toByte())
            totalRead += len
            return len
        }
    }

    // ------------------------------------------------------------------ 流式限额

    @Test
    fun `单字段超过16KiB时抛EntryTooLarge且单次读取不超过分块上限`() {
        val source = CountingSource(
            document(listOf(validEntry.replace("苹果", "苹".repeat(ImportLimits.MAX_TEXT_BYTES + 1)))).toByteArray(),
        )
        try {
            JsonScanner.scan(LimitedInputStream(source, ImportLimits.MAX_DOCUMENT_BYTES, "deck.json", LimitScope.DOCUMENT))
            fail("超长字段必须抛 EntryTooLarge")
        } catch (e: EntryTooLarge) {
            assertEquals(LimitScope.FIELD, e.scope)
            assertEquals(ImportLimits.MAX_TEXT_BYTES.toLong(), e.limit)
            assertTrue("超限时读出的字节数应当刚好越过上限，实际 ${e.bytesRead}", e.bytesRead > e.limit)
        }
        assertTrue(
            "单次读取长度必须 ≤ 32 KiB，实际 ${source.maxSingleRead}",
            source.maxSingleRead <= ImportLimits.READ_CHUNK_BYTES,
        )
    }

    @Test
    fun `总字节超限在读到上限的那一刻就抛出而不读完整个流`() {
        val source = InfiniteSource()
        val limit = 4096L
        val limited = LimitedInputStream(source, limit, "deck.json", LimitScope.DOCUMENT)
        try {
            val buffer = ByteArray(ImportLimits.READ_CHUNK_BYTES)
            while (limited.read(buffer, 0, buffer.size) >= 0) {
                // 一直读到超限
            }
            fail("必须抛 EntryTooLarge")
        } catch (e: EntryTooLarge) {
            assertEquals(LimitScope.DOCUMENT, e.scope)
            assertTrue("超限时不应继续读剩余内容，实际读了 ${source.totalRead} 字节", source.totalRead <= limit + ImportLimits.READ_CHUNK_BYTES)
        }
    }

    @Test
    fun `skip不可用来绕过计数`() {
        val limited = LimitedInputStream(CountingSource(ByteArray(100)), 10, "x", LimitScope.ENTRY)
        assertEquals("skip 必须恒为 0，必须真读", 0L, limited.skip(50))
        val thrown = runCatching {
            val buffer = ByteArray(64)
            while (limited.read(buffer, 0, buffer.size) >= 0) Unit
        }.exceptionOrNull()
        assertTrue("超过 10 字节必须抛 EntryTooLarge，实际 $thrown", thrown is EntryTooLarge)
    }

    @Test
    fun `合法文档走流式路径可解析`() {
        val outcome = parse(document(listOf(validEntry)))
        assertTrue("应通过，实际 $outcome", outcome is ValidationOutcome.Success)
        assertEquals("apple", (outcome as ValidationOutcome.Success).document.entries[0].word)
    }

    @Test
    fun `流式路径也拒绝重复JSON键`() {
        val broken = """{"format":"recall.deck","schemaVersion":1,"deck":{"name":"D"},"entries":[$validEntry],""" +
            """"format":"recall.deck"}"""
        assertEquals(listOf(ImportErrorCode.DUPLICATE_JSON_KEY), codes(parse(broken)))
    }

    @Test
    fun `流式路径检测嵌套过深`() {
        val deep = "{\"format\":\"recall.deck\",\"schemaVersion\":1,\"deck\":{\"name\":\"D\"},\"entries\":[" +
            "[".repeat(ImportLimits.MAX_JSON_DEPTH + 2) + "]".repeat(ImportLimits.MAX_JSON_DEPTH + 2) + "]}"
        assertEquals(listOf(ImportErrorCode.STRUCTURE_LIMIT), codes(parse(deep)))
    }

    @Test
    fun `流式路径在解码前就拒掉超过一万条词义`() {
        val entries = (0..ImportLimits.MAX_SENSES).map { i ->
            validEntry.replace("\"apple\"", "\"word$i\"").replace("苹果", "释义$i")
        }
        val outcome = parse(document(entries))
        assertEquals(listOf(ImportErrorCode.TOO_MANY_ENTRIES), codes(outcome))
    }

    @Test
    fun `流式路径报告畸形JSON`() {
        assertEquals(listOf(ImportErrorCode.MALFORMED_JSON), codes(parse("{\"format\":\"recall.deck\", ")))
    }

    @Test
    fun `超大文档只被分块读取而不是整体读入`() {
        val entries = (0 until 2000).map { i ->
            validEntry.replace("\"apple\"", "\"word$i\"").replace("苹果", "释义$i")
        }
        val text = document(entries)
        val bytes = text.toByteArray(Charsets.UTF_8)
        // parseStream 会调用 open 两次（扫描 + 解码），每次都必须拿到一条新流。
        val created = mutableListOf<CountingSource>()
        val outcome = ImportValidator.parseStream(open = { CountingSource(bytes).also { created += it } })
        assertTrue("2000 条应通过，实际 $outcome", outcome is ValidationOutcome.Success)
        val maxSingleRead = created.maxOf { it.maxSingleRead }
        val totalRead = created.sumOf { it.totalRead }
        assertTrue(
            "最大单次读取必须 ≤ 32 KiB（否则就是把整块读进内存），实际 $maxSingleRead",
            maxSingleRead <= ImportLimits.READ_CHUNK_BYTES,
        )
        assertTrue(
            "必须真的把整份文档读完（两遍：扫描 + 解码），实际总读取 $totalRead",
            totalRead >= bytes.size.toLong(),
        )
    }

    @Test
    fun `声明字节数超限直接拒绝`() {
        val outcome = ImportValidator.parseStream(
            { CountingSource(document(listOf(validEntry)).toByteArray()) },
            declaredBytes = ImportLimits.MAX_DOCUMENT_BYTES + 1,
        )
        assertEquals(listOf(ImportErrorCode.TOO_LARGE), codes(outcome))
    }
}
