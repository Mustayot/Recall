package com.mustayot.recall.pronunciation

import com.mustayot.recall.core.domain.VerificationStatus
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.RecallDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.UUID

/**
 * 覆盖契约 §6 的播放优先级与降级规则（P0-06 / P3-02 的可自动验证部分）：
 *   已审听真人录音 > 经验证的离线 en-US TTS > 明确不可用；
 *   异音同形词/歧义短语只能使用已审听录音，TTS 不得替代；
 *   未审听录音不得冒充可用音频；
 *   文件缺失必须报不可用，而不是静默回退。
 *
 * 已知局限：本测试**不能**证明发音正确，也不能证明 TTS 真的能合成（那需要真机 + 人工审听），
 * 只验证来源选择与降级逻辑。
 */
@RunWith(RobolectricTestRunner::class)
class PronunciationResolverTest {

    private lateinit var db: RecallDatabase
    private lateinit var mediaStore: MediaStore
    private lateinit var resolver: PronunciationResolver
    private lateinit var rootDir: File
    private lateinit var dbName: String

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        dbName = "pron-test-${UUID.randomUUID()}.db"
        db = RecallDatabase.build(context, dbName)
        rootDir = File(context.filesDir, "pron-test-${UUID.randomUUID()}").also { it.mkdirs() }
        mediaStore = MediaStore(rootDir, db, com.mustayot.recall.core.time.TimeProvider { 1_700_000_000_000L })
        resolver = PronunciationResolver(mediaStore)
    }

    @After
    fun tearDown() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase(dbName)
        rootDir.deleteRecursively()
    }

    private fun writeAudio(relative: String, bytes: ByteArray = byteArrayOf(1, 2, 3, 4)) {
        val file = mediaStore.fileFor(relative)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
    }

    @Test
    fun `已审听录音优先于TTS`() {
        writeAudio("media/ab/abcd.mp3")
        val source = resolver.resolve(
            audioRelativePath = "media/ab/abcd.mp3",
            audioVerification = VerificationStatus.AUDIO_AUDITED,
            ttsAvailable = true,
            requiresAuditedRecording = false,
        )
        assertEquals(PronunciationResolver.Source.Kind.AUDITED_RECORDING, source.kind)
        assertFalse("已审听录音不应再走 TTS", source.ttsAllowed)
        assertNull(source.reason)
    }

    @Test
    fun `无审听录音时使用离线TTS并标记为TTS`() {
        val source = resolver.resolve(
            audioRelativePath = null,
            audioVerification = null,
            ttsAvailable = true,
            requiresAuditedRecording = false,
        )
        assertEquals(PronunciationResolver.Source.Kind.TTS, source.kind)
        assertTrue(source.ttsAllowed)
    }

    @Test
    fun `既无音频也无TTS时明确不可用并给出原因`() {
        val source = resolver.resolve(
            audioRelativePath = null,
            audioVerification = null,
            ttsAvailable = false,
            requiresAuditedRecording = false,
        )
        assertEquals(PronunciationResolver.Source.Kind.UNAVAILABLE, source.kind)
        assertTrue("必须给出原因", !source.reason.isNullOrBlank())
    }

    @Test
    fun `异音同形词禁止用TTS替代`() {
        val source = resolver.resolve(
            audioRelativePath = null,
            audioVerification = null,
            ttsAvailable = true,
            requiresAuditedRecording = true,
        )
        assertEquals(PronunciationResolver.Source.Kind.UNAVAILABLE, source.kind)
        assertFalse(source.ttsAllowed)
        assertTrue(source.reason!!.contains("审听"))
    }

    @Test
    fun `异音同形词有已审听录音时可用`() {
        writeAudio("media/cd/cdef.wav")
        val source = resolver.resolve(
            audioRelativePath = "media/cd/cdef.wav",
            audioVerification = VerificationStatus.AUDIO_AUDITED,
            ttsAvailable = false,
            requiresAuditedRecording = true,
        )
        assertEquals(PronunciationResolver.Source.Kind.AUDITED_RECORDING, source.kind)
    }

    @Test
    fun `未审听录音不升级为已审听`() {
        writeAudio("media/ef/efab.mp3")
        val source = resolver.resolve(
            audioRelativePath = "media/ef/efab.mp3",
            audioVerification = VerificationStatus.UNVERIFIED,
            ttsAvailable = false,
            requiresAuditedRecording = false,
        )
        assertEquals(PronunciationResolver.Source.Kind.UNVERIFIED_RECORDING, source.kind)
        assertEquals(VerificationStatus.UNVERIFIED, source.verification)
    }

    @Test
    fun `记录的数据行却缺少文件时必须报不可用`() {
        val source = resolver.resolve(
            audioRelativePath = "media/00/missing.mp3",
            audioVerification = VerificationStatus.AUDIO_AUDITED,
            ttsAvailable = false,
            requiresAuditedRecording = false,
        )
        assertEquals(PronunciationResolver.Source.Kind.UNAVAILABLE, source.kind)
        assertTrue(source.reason!!.isNotBlank())
    }

    @Test
    fun `MediaStore按内容寻址去重`() {
        val a = kotlinx.coroutines.runBlocking { mediaStore.save(byteArrayOf(9, 9, 9), "audio/mpeg", "mp3") }
        val b = kotlinx.coroutines.runBlocking { mediaStore.save(byteArrayOf(9, 9, 9), "audio/mpeg", "mp3") }
        assertEquals("相同内容必须复用同一条媒体记录", a.id, b.id)
        assertTrue(mediaStore.exists(a.relativePath))
    }
}
