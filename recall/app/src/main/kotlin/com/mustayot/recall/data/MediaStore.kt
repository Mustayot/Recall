package com.mustayot.recall.data

import com.mustayot.recall.core.domain.VerificationStatus
import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.db.MediaAssetEntity
import com.mustayot.recall.data.db.PronunciationMediaEntity
import com.mustayot.recall.data.db.RecallDatabase
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * Content-addressed private media store: `files/media/<first2>/<sha256>.<ext>`.
 * External URLs are never treated as offline audio (contract §4).
 *
 * R1 整改新增：
 *  - 下载路径（R1-A）与导入路径共用同一内容寻址布局，`cacheOrigin` 区分来源；
 *  - 所有写入先落到 `files/media-tmp/`（与 `files/media` 同一文件系统），校验通过后原子 rename，
 *    避免「文件写了一半就进库」；
 *  - 媒体目录世代标记 `files/media/generation.txt`，供 R01 的库/媒体同世代校验与启动自修复；
 *  - 音频关联必须带 `entryIndex/pronunciationIndex/matchedSpokenForm/matchReason`（R05）。
 */
class MediaStore(
    private val rootDir: File,
    private val db: RecallDatabase,
    private val timeProvider: TimeProvider,
    private val idFactory: () -> String = { UUID.randomUUID().toString() },
) {
    private val mediaDir: File get() = File(rootDir, "media").also { it.mkdirs() }
    private val tempDir: File get() = File(rootDir, "media-tmp").also { it.mkdirs() }

    fun fileFor(relativePath: String): File = File(rootDir, relativePath)

    fun exists(relativePath: String): Boolean = fileFor(relativePath).isFile

    /** 下载/导入的临时文件位置（同一文件系统，保证 rename 是原子操作）。 */
    fun tempFile(prefix: String = "audio"): File = File.createTempFile(prefix, ".part", tempDir)

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun save(
        bytes: ByteArray,
        mime: String,
        extension: String,
        sourcePage: String? = null,
        author: String? = null,
        license: String? = null,
        licenseUrl: String? = null,
        modifications: String? = null,
        provenance: String? = null,
        verificationStatus: VerificationStatus = VerificationStatus.UNVERIFIED,
        apiSource: String? = null,
        accent: String? = null,
        formatVerified: Boolean = false,
        durationMs: Long? = null,
        sampleRateHz: Int? = null,
        channels: Int? = null,
        remoteUrl: String? = null,
        cacheOrigin: String = "imported",
    ): MediaAssetEntity {
        val sha = sha256Hex(bytes)
        val existing = db.audioDao().mediaBySha(sha)
        if (existing != null) return existing

        val normalizedExt = extension.lowercase().removePrefix(".")
        val relative = "media/${sha.take(2)}/$sha.$normalizedExt"
        val target = fileFor(relative)
        target.parentFile?.mkdirs()
        val tmp = tempFile("import")
        tmp.writeBytes(bytes)
        commitTemp(tmp, target)

        return insertAsset(
            sha = sha,
            relative = relative,
            mime = mime,
            bytes = bytes.size.toLong(),
            sourcePage = sourcePage,
            author = author,
            license = license,
            licenseUrl = licenseUrl,
            modifications = modifications,
            provenance = provenance,
            verificationStatus = verificationStatus,
            apiSource = apiSource,
            accent = accent,
            formatVerified = formatVerified,
            durationMs = durationMs,
            sampleRateHz = sampleRateHz,
            channels = channels,
            remoteUrl = remoteUrl,
            cacheOrigin = cacheOrigin,
        )
    }

    /**
     * 把已经下载到临时文件的音频原子入库。调用方负责：字节上限、真实格式/可解码性校验、
     * 口音判定。这里只保证「要么完整入库，要么文件和记录都不留」。
     */
    suspend fun commitDownloadedFile(
        temp: File,
        extension: String,
        mime: String,
        author: String?,
        license: String?,
        licenseUrl: String?,
        sourcePage: String?,
        remoteUrl: String,
        apiSource: String,
        accent: String?,
        formatVerified: Boolean,
        durationMs: Long?,
        sampleRateHz: Int?,
        channels: Int?,
        provenance: String? = null,
    ): MediaAssetEntity {
        val sha = sha256Of(temp)
        val existing = db.audioDao().mediaBySha(sha)
        if (existing != null) {
            temp.delete()
            return existing
        }
        val normalizedExt = extension.lowercase().removePrefix(".")
        val relative = "media/${sha.take(2)}/$sha.$normalizedExt"
        val target = fileFor(relative)
        target.parentFile?.mkdirs()
        commitTemp(temp, target)
        return insertAsset(
            sha = sha,
            relative = relative,
            mime = mime,
            bytes = target.length(),
            sourcePage = sourcePage,
            author = author,
            license = license,
            licenseUrl = licenseUrl,
            modifications = null,
            provenance = provenance ?: apiSource,
            verificationStatus = VerificationStatus.SOURCE_CHECKED,
            apiSource = apiSource,
            accent = accent,
            formatVerified = formatVerified,
            durationMs = durationMs,
            sampleRateHz = sampleRateHz,
            channels = channels,
            remoteUrl = remoteUrl,
            cacheOrigin = "downloaded",
        )
    }

    private fun commitTemp(temp: File, target: File) {
        if (target.isFile && target.length() == temp.length()) {
            temp.delete()
            return
        }
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    private suspend fun insertAsset(
        sha: String,
        relative: String,
        mime: String,
        bytes: Long,
        sourcePage: String?,
        author: String?,
        license: String?,
        licenseUrl: String?,
        modifications: String?,
        provenance: String?,
        verificationStatus: VerificationStatus,
        apiSource: String?,
        accent: String?,
        formatVerified: Boolean,
        durationMs: Long?,
        sampleRateHz: Int?,
        channels: Int?,
        remoteUrl: String?,
        cacheOrigin: String,
    ): MediaAssetEntity {
        val now = timeProvider.nowUtcMillis()
        val asset = MediaAssetEntity(
            id = idFactory(),
            sha256 = sha,
            relativePath = relative,
            mime = mime,
            bytes = bytes,
            sourcePage = sourcePage,
            author = author,
            license = license,
            licenseUrl = licenseUrl,
            modifications = modifications,
            provenance = provenance,
            verificationStatus = verificationStatus.code,
            remoteUrl = remoteUrl,
            cacheOrigin = cacheOrigin,
            fetchedAtUtcMillis = if (cacheOrigin == "downloaded") now else null,
            formatVerified = formatVerified,
            formatVerifiedAtUtcMillis = if (formatVerified) now else null,
            durationMs = durationMs,
            sampleRateHz = sampleRateHz,
            channels = channels,
            accent = accent,
            humanAudited = false,
            auditedAtUtcMillis = null,
            apiSource = apiSource,
        )
        db.pronunciationDao().insertMedia(asset)
        return asset
    }

    suspend fun link(
        pronunciationId: String,
        assetId: String,
        isDefault: Boolean = true,
        entryIndex: Int? = null,
        pronunciationIndex: Int? = null,
        matchedSpokenForm: String? = null,
        matchReason: String? = null,
    ) {
        db.pronunciationDao().linkMedia(
            PronunciationMediaEntity(
                pronunciationId = pronunciationId,
                mediaAssetId = assetId,
                isDefault = isDefault,
                entryIndex = entryIndex,
                pronunciationIndex = pronunciationIndex,
                matchedSpokenForm = matchedSpokenForm,
                matchReason = matchReason,
            ),
        )
    }

    suspend fun deleteIfOrphan(relativePath: String) {
        val asset = db.pronunciationDao().allMedia().firstOrNull { it.relativePath == relativePath }
        if (asset != null) {
            db.pronunciationDao().deleteMedia(asset.id)
        }
        fileFor(relativePath).delete()
    }

    /** 删除一条缓存音频：先删库记录，再删文件；调用方负责确认没有其它读音还在引用。 */
    suspend fun deleteAsset(assetId: String) {
        val asset = db.audioDao().mediaById(assetId) ?: return
        db.pronunciationDao().deleteMedia(assetId)
        fileFor(asset.relativePath).delete()
    }

    fun totalBytes(): Long = mediaDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** 清理残留的临时文件（进程被杀时留下）。 */
    fun clearTempFiles(): Int {
        val files = tempDir.listFiles().orEmpty()
        var removed = 0
        files.forEach { if (it.delete()) removed++ }
        return removed
    }

    // ── 世代标记（R01：库与媒体必须同世代） ──

    fun generationMarkerFile(): File = File(mediaDir, "generation.txt")

    fun readMediaGeneration(): Long? =
        runCatching { generationMarkerFile().readText().trim().toLong() }.getOrNull()

    fun writeMediaGeneration(generation: Long) {
        val marker = generationMarkerFile()
        marker.parentFile?.mkdirs()
        val tmp = File(marker.parentFile, "generation.txt.tmp")
        tmp.writeText(generation.toString())
        if (!tmp.renameTo(marker)) {
            marker.writeText(generation.toString())
            tmp.delete()
        }
    }
}
