package com.mustayot.recall.core.importing

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CoderResult
import java.nio.charset.CodingErrorAction

/** 超限发生的层级，用于把异常翻译成对的 [ImportErrorCode] 与面向用户的文案。 */
enum class LimitScope {
    /** 整个 JSON 文档。 */
    DOCUMENT,

    /** 单个 JSON 字段 / 字符串 token。 */
    FIELD,

    /** 单个 ZIP 条目。 */
    ENTRY,

    /** 压缩包本体。 */
    PACKAGE,

    /** 解压后累计字节。 */
    TOTAL_EXTRACTED,

    /** 结构类上限（嵌套深度、条目数量、名字长度）。 */
    STRUCTURE,
}

/**
 * 读取过程中超限的专属异常（R03）。
 *
 * 它**只**在已经读出的字节数超过上限的那一刻抛出——也就是说，抛出时进程里最多只有 [LimitedInputStream.chunkBytes]
 * 字节的缓冲区，绝不会出现「先读完 10 GB 再判断」的情形。
 */
class EntryTooLarge(
    val path: String,
    val scope: LimitScope,
    val limit: Long,
    val bytesRead: Long,
    detail: String? = null,
) : IOException(buildMessage(path, scope, limit, bytesRead, detail)) {
    private companion object {
        fun buildMessage(path: String, scope: LimitScope, limit: Long, bytesRead: Long, detail: String?): String {
            val what = when (scope) {
                LimitScope.DOCUMENT -> "文档"
                LimitScope.FIELD -> "字段"
                LimitScope.ENTRY -> "条目"
                LimitScope.PACKAGE -> "压缩包"
                LimitScope.TOTAL_EXTRACTED -> "解压总量"
                LimitScope.STRUCTURE -> "结构"
            }
            val base = "${what}「$path」读取到 $bytesRead 字节，超过上限 $limit 字节"
            return if (detail.isNullOrBlank()) base else "$base（$detail）"
        }
    }
}

/**
 * 只读、带字节上限的输入流（R03 的核心件）。
 *
 * 三条纪律：
 *  1. **读的过程中计数**：累计超过 [limit] 立刻抛 [EntryTooLarge]，不留"读完再判断"的路径；
 *  2. **单次读取封顶**：[read] 每次最多向底层流索取 [chunkBytes]（默认 32 KiB），即使调用方要 1 GB 也一样。
 *     这让峰值内存与文件大小无关，测试用 `maxSingleRead` 断言这件事；
 *  3. **禁止跳读**：[skip] 恒返回 0，避免绕过计数（调用方必须真读）。
 */
class LimitedInputStream(
    private val source: InputStream,
    private val limit: Long,
    val path: String,
    private val scope: LimitScope = LimitScope.ENTRY,
    private val chunkBytes: Int = ImportLimits.READ_CHUNK_BYTES,
) : InputStream() {

    /** 已经读出的字节数（真实计数，不信任何声明值）。 */
    var bytesRead: Long = 0L
        private set

    /** 本流历史上最大的一次单次读取长度，供测试断言"没有整体缓冲"。 */
    var maxSingleRead: Int = 0
        private set

    override fun read(): Int {
        val b = source.read()
        if (b < 0) return -1
        count(1)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val capped = if (len > chunkBytes) chunkBytes else len
        val n = source.read(b, off, capped)
        if (n <= 0) return n
        if (n > maxSingleRead) maxSingleRead = n
        count(n)
        return n
    }

    /** 恒为 0：不允许靠 skip 绕过计数。 */
    override fun skip(n: Long): Long = 0L

    override fun available(): Int = 0

    override fun close() {
        source.close()
    }

    override fun markSupported(): Boolean = false

    private fun count(n: Int) {
        bytesRead += n
        if (bytesRead > limit) throw EntryTooLarge(path, scope, limit, bytesRead)
    }

    /** 把剩余字节全部读掉（同时计数并校验上限），返回本次读掉的字节数。 */
    fun drain(): Long {
        val buffer = ByteArray(ImportLimits.READ_CHUNK_BYTES)
        val before = bytesRead
        while (true) {
            val n = try {
                read(buffer)
            } catch (e: EntryTooLarge) {
                throw e
            }
            if (n <= 0) break
        }
        return bytesRead - before
    }

    /** 读取开头至多 [size] 字节（用于魔数嗅探），不保证读满。 */
    fun readHead(size: Int): ByteArray {
        val buffer = ByteArray(size)
        var filled = 0
        while (filled < size) {
            val n = read(buffer, filled, size - filled)
            if (n <= 0) break
            filled += n
        }
        return if (filled == size) buffer else buffer.copyOf(filled)
    }

    /**
     * 以 UTF-8 增量解码读成 [String]，全程累计字节计数。
     *
     * 与"先 `readBytes()` 再 `String(...)`"的区别：这里没有一次性字节数组，
     * 且任何时刻的边界都只是 [chunkBytes] 与逐步增长的 StringBuilder（后者受 [limit] 约束）。
     */
    fun readUtf8Text(): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val out = StringBuilder()
        val buffer = ByteArray(ImportLimits.READ_CHUNK_BYTES)
        val byteBuffer = ByteBuffer.allocate(ImportLimits.READ_CHUNK_BYTES)
        val charBuffer = CharBuffer.allocate(ImportLimits.READ_CHUNK_BYTES)
        while (true) {
            val n = read(buffer, 0, buffer.size)
            val eof = n <= 0
            byteBuffer.clear()
            if (!eof) byteBuffer.put(buffer, 0, n)
            byteBuffer.flip()
            while (true) {
                val result: CoderResult = decoder.decode(byteBuffer, charBuffer, eof)
                charBuffer.flip()
                out.append(charBuffer)
                charBuffer.clear()
                if (result.isOverflow) continue
                break
            }
            if (eof) break
        }
        while (true) {
            val result = decoder.flush(charBuffer)
            charBuffer.flip()
            out.append(charBuffer)
            charBuffer.clear()
            if (result.isOverflow) continue
            break
        }
        return out.toString()
    }
}

/**
 * 交给消费者读、但**不允许它关闭底层流**的包装。
 *
 * 原因：媒体字节一旦交给调用方，Reader 之后还要从同一条流继续读（校验长度与哈希），
 * 消费者随手 `use {}` 就关掉会让"实际大小 / 校验和"校验失去意义。
 */
class NonClosingInputStream(private val inner: InputStream) : InputStream() {
    override fun read(): Int = inner.read()
    override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
    override fun available(): Int = inner.available()
    override fun close() {
        // 故意不关闭：由 Reader 负责收尾。
    }

    override fun markSupported(): Boolean = false
}
