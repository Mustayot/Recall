package com.mustayot.recall.core.flashdeck

import com.mustayot.recall.core.importing.EntryTooLarge
import com.mustayot.recall.core.importing.ImportLimits
import com.mustayot.recall.core.importing.LimitScope
import com.mustayot.recall.core.importing.LimitedInputStream
import com.mustayot.recall.core.importing.NonClosingInputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Streaming, whitelist-based `.flashdeck` reader（R03 重写）。
 *
 * 三遍，每遍都只占常量内存：
 *
 *  1. **包结构**：顺序读完包体（累计字节受 [FlashdeckLimits.MAX_PACKAGE_BYTES] 约束），
 *     解析中央目录（[ZipDirectory]），在这里拒绝符号链接、加密条目、目录项、路径穿越/绝对路径、
 *     NUL/超长名、重复路径（含大小写/分隔符归一的重复）、非白名单扩展名、声明大小超限。
 *  2. **文本类条目**：`manifest.json` / `deck.json` 走 [LimitedInputStream]，边读边计数，
 *     任何一步超过各自上限立即抛 [EntryTooLarge]，绝不 `readBytes()` 后判断。
 *  3. **音频条目**：逐条流式校验（真实魔数 / HTML 错误页 / 声明大小 / 文件名哈希 / manifest 哈希），
 *     字节通过 [AudioSink] **交出去**，Reader 自己不保留——200 个 4 MiB 条目也只有一块 32 KiB 缓冲。
 *
 * 兼容 API [read] 会把音频收进内存（只适合小包、旧调用点）；新代码一律用 [readStreaming]。
 */
class FlashdeckReader(
    private val json: Json = Json {
        ignoreUnknownKeys = false
        isLenient = false
    },
) {
    /** 一条音频条目的元数据（不含字节）。 */
    data class AudioBlob(
        val path: String,
        /** 文件名里携带的 sha256（= 内容哈希，已校验一致）。 */
        val sha256: String,
        val bytes: Long,
        val format: MediaFormat.AudioKind,
        val extension: String,
    )

    /**
     * 音频字节消费者。[stream] 由 Reader 负责收尾校验（长度 + 哈希），
     * 实现方**不要关闭**它，读不完也没关系（Reader 会 drain 剩下的字节）。
     */
    fun interface AudioSink {
        fun onAudio(blob: AudioBlob, stream: InputStream)
    }

    /** 流式读取结果：`deckBytes` 是受限额约束的文档字节，音频只给元数据。 */
    data class Streamed(
        val manifest: FlashdeckManifest,
        val deckBytes: ByteArray,
        val audio: List<AudioBlob>,
        /** 实际处理顺序（测试用来断言"逐条目流式处理"而不是"先全收集再处理"）。 */
        val order: List<String>,
    ) {
        val deckJson: String get() = String(deckBytes, Charsets.UTF_8)
    }

    /** 兼容旧调用点：把音频一并收进内存。**只适合小包**，大包请用 [readStreaming]。 */
    data class Result(
        val manifest: FlashdeckManifest,
        val deckJson: String,
        val audio: Map<String, ByteArray>,
    )

    fun read(openStream: () -> InputStream): Result {
        val collected = LinkedHashMap<String, ByteArray>()
        val streamed = readStreaming(openStream) { blob, stream ->
            collected[blob.path] = readExactly(stream, blob.bytes, blob.path)
        }
        return Result(streamed.manifest, streamed.deckJson, collected)
    }

    fun readStreaming(openStream: () -> InputStream, sink: AudioSink? = null): Streamed {
        // ── 第 1 遍：包结构 ──
        val packageDir = inspectPackage(openStream)

        // ── 第 2 遍：manifest.json + deck.json ──
        val documents = readDocuments(openStream, packageDir)
        val manifest = documents.manifest
        val expected = manifest.files.associateBy { it.path }

        // ── 第 3 遍：音频条目逐条流式校验 ──
        val audio = mutableListOf<AudioBlob>()
        val order = mutableListOf<String>()
        val seenAudio = HashSet<String>()
        var totalExtracted = 0L

        openStream().use { raw ->
            val zip = ZipInputStream(raw)
            while (true) {
                val entry: ZipEntry = zip.nextEntry ?: break
                val path = entry.name
                if (path == FlashdeckLimits.MANIFEST_PATH || path == FlashdeckLimits.DECK_PATH) continue

                val record = packageDir[path]
                    ?: throw FlashdeckException(FlashdeckProblem.UnregisteredEntry(path))
                val kind = FlashdeckPaths.classify(path)
                if (kind != FlashdeckPaths.PathKind.Audio) {
                    throw FlashdeckException(FlashdeckProblem.UnknownEntry(path))
                }

                val hashing = HashingLimitedStream(zip, FlashdeckLimits.MAX_AUDIO_BYTES, path)
                val head = hashing.readHead(MediaFormat.HEAD_BYTES)
                val extension = path.substringAfterLast('.').lowercase()
                val audioKind = when (val sniff = MediaFormat.sniff(head)) {
                    is MediaFormat.Sniff.HtmlPage ->
                        throw FlashdeckException(
                            FlashdeckProblem.InvalidMediaFormat(path, "字节是 HTML/XML 错误页，不是音频"),
                        )

                    is MediaFormat.Sniff.Unknown ->
                        throw FlashdeckException(
                            FlashdeckProblem.InvalidMediaFormat(path, "不是已知音频魔数（OggS/ID3/MPEG 帧/RIFF）"),
                        )

                    is MediaFormat.Sniff.Audio -> sniff.kind
                }
                if (audioKind.extension != extension) {
                    throw FlashdeckException(
                        FlashdeckProblem.InvalidMediaFormat(path, "扩展名 .$extension 与实际格式 ${audioKind.extension} 不一致"),
                    )
                }

                val blob = AudioBlob(
                    path = path,
                    sha256 = path.removePrefix(FlashdeckLimits.AUDIO_PREFIX).substringBeforeLast('.'),
                    bytes = record.uncompressedSize,
                    format = audioKind,
                    extension = extension,
                )
                val replay = SequenceInputStream(
                    ByteArrayInputStream(head),
                    NonClosingInputStream(hashing),
                )
                sink?.onAudio(blob, replay)

                hashing.drain()
                val actualBytes = hashing.bytesRead
                if (actualBytes != record.uncompressedSize) {
                    throw FlashdeckException(FlashdeckProblem.SizeMismatch(path, record.uncompressedSize, actualBytes))
                }
                val actualSha = hashing.sha256Hex()
                if (!blob.sha256.equals(actualSha, ignoreCase = true)) {
                    throw FlashdeckException(FlashdeckProblem.ChecksumMismatch(path, blob.sha256, actualSha))
                }
                val declared = expected[path]
                    ?: throw FlashdeckException(FlashdeckProblem.BadManifest("条目未在 manifest 中登记: $path"))
                if (!declared.sha256.equals(actualSha, ignoreCase = true)) {
                    throw FlashdeckException(FlashdeckProblem.ChecksumMismatch(path, declared.sha256, actualSha))
                }
                if (declared.bytes != actualBytes) {
                    throw FlashdeckException(FlashdeckProblem.SizeMismatch(path, declared.bytes, actualBytes))
                }

                totalExtracted += actualBytes
                if (totalExtracted > FlashdeckLimits.MAX_TOTAL_EXTRACTED_BYTES) {
                    throw FlashdeckException(
                        FlashdeckProblem.SizeLimitExceeded(path, totalExtracted, FlashdeckLimits.MAX_TOTAL_EXTRACTED_BYTES),
                    )
                }
                if (audio.size + 1 > FlashdeckLimits.MAX_MEDIA_FILES) {
                    throw FlashdeckException(FlashdeckProblem.TooManyMedia(audio.size + 1))
                }
                if (!seenAudio.add(path)) {
                    throw FlashdeckException(FlashdeckProblem.DuplicatePath(path))
                }
                audio += blob
                order += path
            }
        }

        for (file in manifest.files) {
            if (file.path.startsWith(FlashdeckLimits.AUDIO_PREFIX) && file.path !in seenAudio) {
                throw FlashdeckException(FlashdeckProblem.MissingFile(file.path))
            }
        }
        return Streamed(manifest = manifest, deckBytes = documents.deckBytes, audio = audio, order = order)
    }

    // ------------------------------------------------------------------ 第 1 遍

    private fun inspectPackage(openStream: () -> InputStream): Map<String, ZipDirectory.Record> {
        val pkg = openStream().use { raw ->
            ZipDirectory.inspect(
                LimitedInputStream(raw, FlashdeckLimits.MAX_PACKAGE_BYTES, "package", LimitScope.PACKAGE),
            )
        }
        // Reuse the duplicate check as an index for the document and audio passes.
        val byName = HashMap<String, ZipDirectory.Record>()
        val seenNormalized = HashSet<String>()
        for (record in pkg.records) {
            val path = record.name
            if (record.isSymlink) throw FlashdeckException(FlashdeckProblem.SymlinkEntry(path))
            if (record.isEncrypted) throw FlashdeckException(FlashdeckProblem.EncryptedEntry(path))
            if (path.contains('\u0000')) {
                throw FlashdeckException(FlashdeckProblem.InvalidEntryName(path, "名字里含 NUL"))
            }
            val nameBytes = path.toByteArray(Charsets.UTF_8).size
            if (nameBytes > FlashdeckLimits.MAX_ENTRY_NAME_BYTES) {
                throw FlashdeckException(
                    FlashdeckProblem.InvalidEntryName(path.take(64), "$nameBytes 字节超过上限"),
                )
            }
            if (record.isDirectory) throw FlashdeckException(FlashdeckProblem.DirectoryEntry(path))
            if (byName.put(path, record) != null) throw FlashdeckException(FlashdeckProblem.DuplicatePath(path))
            val normalizedPath = FlashdeckPaths.normalized(path)
            if (!seenNormalized.add(normalizedPath)) {
                throw FlashdeckException(FlashdeckProblem.DuplicateNormalizedPath(path, normalizedPath))
            }
            when (FlashdeckPaths.classify(path)) {
                FlashdeckPaths.PathKind.Illegal -> throw FlashdeckException(FlashdeckProblem.PathTraversal(path))
                FlashdeckPaths.PathKind.IllegalAudioExtension ->
                    throw FlashdeckException(FlashdeckProblem.InvalidAudioExtension(path))

                FlashdeckPaths.PathKind.Unknown -> throw FlashdeckException(FlashdeckProblem.UnknownEntry(path))

                FlashdeckPaths.PathKind.Audio -> if (record.uncompressedSize > FlashdeckLimits.MAX_AUDIO_BYTES) {
                    throw FlashdeckException(
                        FlashdeckProblem.SizeLimitExceeded(
                            path,
                            record.uncompressedSize,
                            FlashdeckLimits.MAX_AUDIO_BYTES,
                        ),
                    )
                }

                FlashdeckPaths.PathKind.Deck -> if (record.uncompressedSize > FlashdeckLimits.MAX_DECK_BYTES) {
                    throw FlashdeckException(
                        FlashdeckProblem.SizeLimitExceeded(path, record.uncompressedSize, FlashdeckLimits.MAX_DECK_BYTES),
                    )
                }

                FlashdeckPaths.PathKind.Manifest -> if (record.uncompressedSize > FlashdeckLimits.MAX_MANIFEST_BYTES) {
                    throw FlashdeckException(
                        FlashdeckProblem.SizeLimitExceeded(
                            path,
                            record.uncompressedSize,
                            FlashdeckLimits.MAX_MANIFEST_BYTES,
                        ),
                    )
                }
            }
        }
        return byName
    }

    // ------------------------------------------------------------------ 第 2 遍

    private class Documents(val manifest: FlashdeckManifest, val deckBytes: ByteArray)

    private fun readDocuments(openStream: () -> InputStream, pkg: Map<String, ZipDirectory.Record>): Documents {
        var manifestText: String? = null
        var deckBytes: ByteArray? = null
        var deckSha: String? = null
        var deckDeclared: Long? = null

        openStream().use { raw ->
            val zip = ZipInputStream(raw)
            while (true) {
                val entry: ZipEntry = zip.nextEntry ?: break
                when (entry.name) {
                    FlashdeckLimits.MANIFEST_PATH -> {
                        val limited = LimitedInputStream(
                            zip,
                            FlashdeckLimits.MAX_MANIFEST_BYTES,
                            FlashdeckLimits.MANIFEST_PATH,
                            LimitScope.ENTRY,
                        )
                        manifestText = limited.readUtf8Text()
                        val record = pkg[FlashdeckLimits.MANIFEST_PATH]
                        if (record != null && record.uncompressedSize != limited.bytesRead) {
                            throw FlashdeckException(
                                FlashdeckProblem.SizeMismatch(
                                    FlashdeckLimits.MANIFEST_PATH,
                                    record.uncompressedSize,
                                    limited.bytesRead,
                                ),
                            )
                        }
                    }

                    FlashdeckLimits.DECK_PATH -> {
                        val limited = LimitedInputStream(
                            zip,
                            FlashdeckLimits.MAX_DECK_BYTES,
                            FlashdeckLimits.DECK_PATH,
                            LimitScope.DOCUMENT,
                        )
                        val digest = MessageDigest.getInstance("SHA-256")
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(ImportLimits.READ_CHUNK_BYTES)
                        while (true) {
                            val n = limited.read(buffer, 0, buffer.size)
                            if (n <= 0) break
                            digest.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                        }
                        deckBytes = out.toByteArray()
                        deckSha = digest.digest().joinToString("") { "%02x".format(it) }
                        deckDeclared = limited.bytesRead
                    }
                }
            }
        }

        val text = manifestText
            ?: throw FlashdeckException(FlashdeckProblem.MissingFile(FlashdeckLimits.MANIFEST_PATH))
        val manifest = try {
            json.decodeFromString(FlashdeckManifest.serializer(), text)
        } catch (e: SerializationException) {
            throw FlashdeckException(FlashdeckProblem.BadManifest(e.message ?: "无法解析"))
        } catch (e: IllegalArgumentException) {
            throw FlashdeckException(FlashdeckProblem.BadManifest(e.message ?: "无法解析"))
        }
        if (manifest.schemaVersion != 1) {
            throw FlashdeckException(FlashdeckProblem.BadManifest("不支持的 schemaVersion=${manifest.schemaVersion}"))
        }
        if (manifest.files.size > FlashdeckLimits.MAX_PACKAGE_ENTRIES) {
            throw FlashdeckException(FlashdeckProblem.TooManyEntries(manifest.files.size))
        }
        for (file in manifest.files) {
            val kind = FlashdeckPaths.classify(file.path)
            if (kind != FlashdeckPaths.PathKind.Audio && kind != FlashdeckPaths.PathKind.Deck) {
                throw FlashdeckException(FlashdeckProblem.BadManifest("manifest 登记了非法路径: ${file.path}"))
            }
            if (file.bytes > FlashdeckLimits.MAX_AUDIO_BYTES && kind == FlashdeckPaths.PathKind.Audio) {
                throw FlashdeckException(
                    FlashdeckProblem.SizeLimitExceeded(file.path, file.bytes, FlashdeckLimits.MAX_AUDIO_BYTES),
                )
            }
        }

        val bytes = deckBytes
            ?: throw FlashdeckException(FlashdeckProblem.MissingFile(FlashdeckLimits.DECK_PATH))
        val declared = manifest.files.firstOrNull { it.path == FlashdeckLimits.DECK_PATH }
            ?: throw FlashdeckException(FlashdeckProblem.BadManifest("条目未在 manifest 中登记: ${FlashdeckLimits.DECK_PATH}"))
        if (!declared.sha256.equals(deckSha, ignoreCase = true)) {
            throw FlashdeckException(FlashdeckProblem.ChecksumMismatch(FlashdeckLimits.DECK_PATH, declared.sha256, deckSha ?: ""))
        }
        if (declared.bytes != deckDeclared) {
            throw FlashdeckException(FlashdeckProblem.SizeMismatch(FlashdeckLimits.DECK_PATH, declared.bytes, deckDeclared ?: 0L))
        }
        val record = pkg[FlashdeckLimits.DECK_PATH]
        if (record != null && record.uncompressedSize != deckDeclared) {
            throw FlashdeckException(
                FlashdeckProblem.SizeMismatch(FlashdeckLimits.DECK_PATH, record.uncompressedSize, deckDeclared ?: 0L),
            )
        }
        return Documents(manifest, bytes)
    }

    // ------------------------------------------------------------------ 工具

    private fun readExactly(stream: InputStream, count: Long, path: String): ByteArray {
        val out = ByteArrayOutputStream(minOf(count, 1L shl 20).toInt().coerceAtLeast(16))
        val buffer = ByteArray(ImportLimits.READ_CHUNK_BYTES)
        var total = 0L
        while (total < count) {
            val want = minOf(count - total, buffer.size.toLong()).toInt()
            val n = stream.read(buffer, 0, want)
            if (n <= 0) break
            out.write(buffer, 0, n)
            total += n
        }
        if (total != count) {
            throw FlashdeckException(FlashdeckProblem.SizeMismatch(path, count, total))
        }
        return out.toByteArray()
    }

    /**
     * 边读边算 SHA-256、边计数、边执行 8 MiB 上限的包装流。
     * 交给消费者的那一段只负责"给字节"，收尾校验（长度/哈希）由 Reader 做。
     */
    private class HashingLimitedStream(source: InputStream, limit: Long, path: String) : InputStream() {
        private val limited = LimitedInputStream(source, limit, path, LimitScope.ENTRY)
        private val digest = MessageDigest.getInstance("SHA-256")

        val bytesRead: Long get() = limited.bytesRead

        override fun read(): Int {
            val b = limited.read()
            if (b >= 0) digest.update(b.toByte())
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = limited.read(b, off, len)
            if (n > 0) digest.update(b, off, n)
            return n
        }

        override fun available(): Int = 0

        override fun close() {
            // 由 Reader 收尾，不关闭底层 ZIP 流。
        }

        fun readHead(size: Int): ByteArray {
            val out = ByteArray(size)
            var filled = 0
            while (filled < size) {
                val n = read(out, filled, size - filled)
                if (n <= 0) break
                filled += n
            }
            return if (filled == size) out else out.copyOf(filled)
        }

        fun drain(): Long {
            val buffer = ByteArray(ImportLimits.READ_CHUNK_BYTES)
            val before = bytesRead
            while (true) {
                val n = read(buffer, 0, buffer.size)
                if (n <= 0) break
            }
            return bytesRead - before
        }

        fun sha256Hex(): String = digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
