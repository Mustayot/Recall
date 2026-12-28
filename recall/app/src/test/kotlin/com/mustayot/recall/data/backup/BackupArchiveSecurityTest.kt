package com.mustayot.recall.data.backup

import com.mustayot.recall.core.backup.BackupArchiveValidator
import com.mustayot.recall.core.backup.BackupPaths
import com.mustayot.recall.core.backup.BackupRejectReason
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * R02 备份安全：归档路径、目录边界、重复条目、manifest 完整性、文件数量与总大小、
 * 哈希、媒体引用与实体一致性、拒绝非法覆盖。
 *
 * 每个用例都断言**专属错误码**（`RestoreResult.Corrupt.code`），而不是只看一句「Corrupt」——
 * 否则「路径穿越被拒」和「哈希错了」在测试里长得一模一样，等于没测。
 */
class BackupArchiveSecurityTest : BackupTestBase() {

    private fun corruptCode(bytes: ByteArray): BackupRejectReason {
        val result = backup.verify { ByteArrayInputStream(bytes) }
        assertTrue("必须是 Corrupt，实际 $result", result is RestoreResult.Corrupt)
        return (result as RestoreResult.Corrupt).code
    }

    private suspend fun assertDataUntouched(expected: Map<String, Int>) {
        assertEquals("校验失败不得写任何数据", expected, rowCounts())
    }

    /** 生成一份普通备份，并把某个条目的名字换成恶意路径。 */
    private fun withRenamedEntry(zipBytes: ByteArray, original: String, evil: String): ByteArray {
        val entries = entriesOf(zipBytes)
        val renamed = LinkedHashMap<String, ByteArray>()
        for ((name, bytes) in entries) {
            renamed[if (name == original) evil else name] = bytes
        }
        return zipOf(renamed)
    }

    // ---------------------------------------------------------------- 路径

    @Test
    fun `zip_slip路径穿越被拒绝`() = runBlocking {
        seedBasic()
        val before = rowCounts()
        val bytes = exportBytes()
        val mediaPath = entriesOf(bytes).keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }

        val evil = withRenamedEntry(bytes, mediaPath, "media/../../evil.mp3")
        assertEquals(BackupRejectReason.ENTRY_PATH_TRAVERSAL, corruptCode(evil))
        assertDataUntouched(before)
    }

    @Test
    fun `绝对路径被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val mediaPath = entriesOf(bytes).keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        assertEquals(
            BackupRejectReason.ENTRY_PATH_LEADING_SLASH,
            corruptCode(withRenamedEntry(bytes, mediaPath, "/data/local/tmp/evil.mp3")),
        )
    }

    @Test
    fun `反斜杠路径被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val mediaPath = entriesOf(bytes).keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        assertEquals(
            BackupRejectReason.ENTRY_PATH_BACKSLASH,
            corruptCode(withRenamedEntry(bytes, mediaPath, "media\\..\\..\\evil.mp3")),
        )
    }

    @Test
    fun `NUL字节路径被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val mediaPath = entriesOf(bytes).keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        assertEquals(
            BackupRejectReason.ENTRY_PATH_NUL,
            corruptCode(withRenamedEntry(bytes, mediaPath, "media/aa/evil\u0000.mp3")),
        )
    }

    @Test
    fun `盘符路径被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val mediaPath = entriesOf(bytes).keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        assertEquals(
            BackupRejectReason.ENTRY_PATH_DRIVE_LETTER,
            corruptCode(withRenamedEntry(bytes, mediaPath, "C:/evil.mp3")),
        )
    }

    @Test
    fun `UNC路径被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val mediaPath = entriesOf(bytes).keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        assertEquals(
            BackupRejectReason.ENTRY_PATH_UNC,
            corruptCode(withRenamedEntry(bytes, mediaPath, "\\\\server\\share\\evil.mp3")),
        )
    }

    @Test
    fun `超长路径被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val mediaPath = entriesOf(bytes).keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        val longName = "media/${"a".repeat(300)}.mp3"
        assertEquals(
            BackupRejectReason.ENTRY_PATH_TOO_LONG,
            corruptCode(withRenamedEntry(bytes, mediaPath, longName)),
        )
    }

    @Test
    fun `白名单外的根被拒绝`() = runBlocking {
        seedBasic()
        val before = rowCounts()
        val bytes = exportBytes()
        val entries = entriesOf(bytes)
        entries["evil.bin"] = byteArrayOf(1, 2, 3)
        assertEquals(BackupRejectReason.ENTRY_PATH_UNKNOWN_ROOT, corruptCode(zipOf(entries)))
        assertDataUntouched(before)
    }

    // ---------------------------------------------------------------- 重复条目

    /**
     * 把归档里 [alias] 这个名字**逐字节改回** [name]，从而制造出「同名条目重复」。
     *
     * 直接的 `ZipOutputStream` 会拒绝写重名条目，所以先写一个同长度的别名条目，再做字节级改名；
     * 名字出现在本地头与中央目录两处，都会被替换（这也正是真实攻击工具的做法）。
     */
    private fun forceDuplicateName(zipBytes: ByteArray, name: String, alias: String): ByteArray {
        require(name.length == alias.length) { "别名必须与目标同长度：$alias vs $name" }
        val from = alias.toByteArray(Charsets.UTF_8)
        val to = name.toByteArray(Charsets.UTF_8)
        val out = zipBytes.copyOf()
        var replacements = 0
        var i = 0
        while (i <= out.size - from.size) {
            var match = true
            for (j in from.indices) {
                if (out[i + j] != from[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                for (j in from.indices) out[i + j] = to[j]
                replacements++
                i += from.size
            } else {
                i++
            }
        }
        assertTrue("没能定位到别名条目（替换 $replacements 处）", replacements >= 2)
        return out
    }

    @Test
    fun `同名重复条目被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val entries = entriesOf(bytes)
        val mediaPath = entries.keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        // 同长度的别名：把文件名首字符换掉
        val fileName = mediaPath.substringAfterLast('/')
        val aliasName = "z" + fileName.drop(1)
        val aliasPath = mediaPath.replace(fileName, aliasName)

        val withAlias = entriesOf(bytes)
        withAlias[aliasPath] = byteArrayOf(1, 2, 3)
        val aliased = zipOf(withAlias)
        assertEquals(BackupRejectReason.ENTRY_DUPLICATE, corruptCode(forceDuplicateName(aliased, mediaPath, aliasPath)))
    }

    @Test
    fun `大小写不同但规范化后同名的条目被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val mediaPath = entriesOf(bytes).keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        // 只把文件名部分大写，保留合法的 media/ 根，这样才轮到「规范化后重名」这条规则
        val fileName = mediaPath.substringAfterLast('/')
        val upper = mediaPath.replace(fileName, fileName.uppercase())
        val entries = entriesOf(bytes)
        entries[upper] = byteArrayOf(1, 2, 3)
        assertEquals(
            BackupRejectReason.ENTRY_DUPLICATE_NORMALIZED,
            corruptCode(zipOf(entries)),
        )
    }

    @Test
    fun `内容相同但名字不同的条目被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val entries = entriesOf(bytes)
        val mediaPath = entries.keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        entries["media/zz/copy.mp3"] = entries[mediaPath]!!.copyOf()
        assertEquals(BackupRejectReason.ENTRY_DUPLICATE_CONTENT, corruptCode(zipOf(entries)))
    }

    // ---------------------------------------------------------------- manifest 完整性

    @Test
    fun `manifest缺条目被拒绝`() = runBlocking {
        seedBasic()
        val before = rowCounts()
        val bytes = exportBytes()
        val entries = entriesOf(bytes)
        val mediaPath = entries.keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        val withoutMedia = entries.filterKeys { it != mediaPath }
        val code = corruptCode(zipOf(withoutMedia))
        assertEquals(BackupRejectReason.MANIFEST_ENTRY_MISSING, code)
        assertDataUntouched(before)
    }

    @Test
    fun `归档多出manifest未声明的文件被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val entries = entriesOf(bytes)
        entries["media/zz/undeclared.mp3"] = byteArrayOf(7, 7, 7)
        assertEquals(BackupRejectReason.MANIFEST_ENTRY_EXTRA, corruptCode(zipOf(entries)))
    }

    @Test
    fun `manifest哈希不符被拒绝`() = runBlocking {
        seedBasic()
        val before = rowCounts()
        val bytes = exportBytes()
        val entries = entriesOf(bytes)
        val data = entries[BackupPaths.DATA]!!.copyOf()
        // 改一个字节但保持长度不变：先绕过字节数检查，专门命中哈希检查
        data[data.size / 2] = (data[data.size / 2].toInt() xor 0x20).toByte()
        entries[BackupPaths.DATA] = data
        assertEquals(BackupRejectReason.MANIFEST_HASH_MISMATCH, corruptCode(zipOf(entries)))
        assertDataUntouched(before)
    }

    @Test
    fun `manifest字节数不符被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val entries = entriesOf(bytes)
        entries[BackupPaths.DATA] = entries[BackupPaths.DATA]!! + byteArrayOf(0x20)
        assertEquals(BackupRejectReason.MANIFEST_SIZE_MISMATCH, corruptCode(zipOf(entries)))
    }

    @Test
    fun `manifest条目数不符被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val tampered = mutateManifest(bytes) { manifest ->
            val copy = manifest.toMutableMap()
            copy["entryCount"] = kotlinx.serialization.json.JsonPrimitive(99)
            kotlinx.serialization.json.JsonObject(copy)
        }
        assertEquals(BackupRejectReason.MANIFEST_COUNT_MISMATCH, corruptCode(tampered))
    }

    @Test
    fun `manifest总大小不符被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val tampered = mutateManifest(bytes) { manifest ->
            val copy = manifest.toMutableMap()
            copy["totalBytes"] = kotlinx.serialization.json.JsonPrimitive(123456789L)
            kotlinx.serialization.json.JsonObject(copy)
        }
        assertEquals(BackupRejectReason.MANIFEST_TOTAL_SIZE_MISMATCH, corruptCode(tampered))
    }

    @Test
    fun `manifest把自己列进去被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val tampered = mutateManifest(bytes) { manifest ->
            val files = manifest["files"] as kotlinx.serialization.json.JsonArray
            val extra = kotlinx.serialization.json.buildJsonObject {
                put("path", kotlinx.serialization.json.JsonPrimitive(BackupPaths.MANIFEST))
                put("sha256", kotlinx.serialization.json.JsonPrimitive("00"))
                put("bytes", kotlinx.serialization.json.JsonPrimitive(1))
            }
            val copy = manifest.toMutableMap()
            copy["files"] = kotlinx.serialization.json.JsonArray(files + extra)
            kotlinx.serialization.json.JsonObject(copy)
        }
        assertEquals(BackupRejectReason.MANIFEST_SELF_REFERENCE, corruptCode(tampered))
    }

    // ---------------------------------------------------------------- 资源上限 / zip bomb

    @Test
    fun `条目数超限被拒绝`() = runBlocking {
        seedBasic()
        val archive = File(baseDir, "count.zip")
        archive.writeBytes(exportBytes())
        val staging = File(baseDir, "count-staging")
        val validation = BackupArchiveValidator(maxEntries = 2).validate(archive, staging)
        assertTrue("必须被拒绝，实际 $validation", validation is com.mustayot.recall.core.backup.ArchiveValidation.Rejected)
        assertEquals(
            BackupRejectReason.ENTRY_COUNT_EXCEEDED,
            (validation as com.mustayot.recall.core.backup.ArchiveValidation.Rejected).rejection.code,
        )
    }

    @Test
    fun `总解压大小超限被拒绝`() = runBlocking {
        seedBasic()
        val archive = File(baseDir, "total.zip")
        archive.writeBytes(exportBytes())
        val staging = File(baseDir, "total-staging")
        val validation = BackupArchiveValidator(maxTotalBytes = 16).validate(archive, staging)
        assertTrue(validation is com.mustayot.recall.core.backup.ArchiveValidation.Rejected)
        assertEquals(
            BackupRejectReason.TOTAL_SIZE_EXCEEDED,
            (validation as com.mustayot.recall.core.backup.ArchiveValidation.Rejected).rejection.code,
        )
    }

    @Test
    fun `zip炸弹解压比异常被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val entries = entriesOf(bytes)
        // 5 MiB 全零：单条上限以内，但压缩比约 1000:1
        entries["media/zz/bomb.mp3"] = ByteArray(5 * 1024 * 1024)
        assertEquals(BackupRejectReason.COMPRESSION_RATIO_EXCEEDED, corruptCode(zipOf(entries)))
    }

    @Test
    fun `加密条目被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val mediaPath = entriesOf(bytes).keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        val encrypted = patchFlags(bytes, mediaPath) { flags -> flags or 0x0001 }
        assertEquals(BackupRejectReason.ENTRY_ENCRYPTED, corruptCode(encrypted))
    }

    @Test
    fun `符号链接条目被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val mediaPath = entriesOf(bytes).keys.first { it.startsWith(BackupPaths.MEDIA_PREFIX) }
        // 0xA1FF = S_IFLNK | 0777
        val symlinked = patchUnixMode(bytes, mediaPath, 0xA1FF)
        assertEquals(BackupRejectReason.ENTRY_SYMLINK, corruptCode(symlinked))
    }

    // ---------------------------------------------------------------- 实体一致性

    @Test
    fun `媒体引用缺失被拒绝`() = runBlocking {
        seedBasic()
        val before = rowCounts()
        val bytes = exportBytes()
        val broken = rewriteData(bytes) { data ->
            data.copy(
                mediaAssets = data.mediaAssets.map { it.copy(relativePath = "media/zz/does-not-exist.mp3") },
            )
        }
        assertEquals(BackupRejectReason.MEDIA_REF_MISSING, corruptCode(broken))
        assertDataUntouched(before)
    }

    @Test
    fun `媒体孤儿文件被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val orphaned = rewriteData(bytes) { data -> data.copy(mediaAssets = emptyList()) }
        assertEquals(BackupRejectReason.MEDIA_ORPHAN, corruptCode(orphaned))
    }

    @Test
    fun `发音关联指向不存在的音频被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val broken = rewriteData(bytes) { data ->
            data.copy(
                pronunciationMedia = data.pronunciationMedia.map { it.copy(mediaAssetId = "no-such-asset") },
            )
        }
        assertEquals(BackupRejectReason.DB_REF_MISSING, corruptCode(broken))
    }

    @Test
    fun `发音关联指向不存在的读音被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val broken = rewriteData(bytes) { data ->
            data.copy(
                pronunciationMedia = data.pronunciationMedia.map { it.copy(pronunciationId = "no-such-pron") },
            )
        }
        assertEquals(BackupRejectReason.DB_REF_MISSING, corruptCode(broken))
    }

    @Test
    fun `manifest行数与data_json不符被拒绝`() = runBlocking {
        seedBasic()
        val bytes = exportBytes()
        val tampered = mutateManifest(bytes) { manifest ->
            val counts = manifest["counts"] as kotlinx.serialization.json.JsonObject
            val copy = counts.toMutableMap()
            copy["senses"] = kotlinx.serialization.json.JsonPrimitive(999)
            val outer = manifest.toMutableMap()
            outer["counts"] = kotlinx.serialization.json.JsonObject(copy)
            kotlinx.serialization.json.JsonObject(outer)
        }
        assertEquals(BackupRejectReason.DATA_COUNT_MISMATCH, corruptCode(tampered))
    }
}
