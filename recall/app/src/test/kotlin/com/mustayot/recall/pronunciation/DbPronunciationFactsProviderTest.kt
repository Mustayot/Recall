package com.mustayot.recall.pronunciation

import com.mustayot.recall.core.domain.VerificationStatus
import com.mustayot.recall.core.pronunciation.AudioSourceKind
import com.mustayot.recall.core.pronunciation.PronunciationPolicy
import com.mustayot.recall.core.time.TimeProvider
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.db.CardEntity
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.PronunciationEntity
import com.mustayot.recall.data.db.RecallDatabase
import com.mustayot.recall.data.db.SenseEntity
import com.mustayot.recall.data.db.SensePronunciationEntity
import com.mustayot.recall.pronunciation.service.DbPronunciationFactsProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * 统一发音事实提供者（R04）。
 *
 * 重点：字段全部来自实测（磁盘文件、库里的 formatVerified、accent、readingConfirmed），
 * 批量查询不 N+1，异音同形词/同音词组能被识别，最终结论交给 [PronunciationPolicy]。
 */
@RunWith(RobolectricTestRunner::class)
class DbPronunciationFactsProviderTest {

    private lateinit var db: RecallDatabase
    private lateinit var mediaStore: MediaStore
    private lateinit var rootDir: File
    private lateinit var dbName: String
    private lateinit var provider: DbPronunciationFactsProvider

    private val verifiedVoice = TtsManager.VoiceInfo(
        name = "en-us-x-sfg#male_2",
        localeTag = "en-US",
        requiresNetwork = false,
        quality = 400,
        latency = 300,
    )

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        dbName = "facts-${UUID.randomUUID()}.db"
        db = RecallDatabase.build(context, dbName)
        rootDir = File(context.filesDir, "facts-${UUID.randomUUID()}").also { it.mkdirs() }
        mediaStore = MediaStore(rootDir, db, TimeProvider { FIXED_NOW })
        provider = DbPronunciationFactsProvider(db, mediaStore) { verifiedVoice }
    }

    @After
    fun tearDown() {
        db.close()
        RuntimeEnvironment.getApplication().deleteDatabase(dbName)
        rootDir.deleteRecursively()
    }

    private data class Seeded(
        val lexemeId: String,
        val senseId: String,
        val cardId: String,
        val pronunciationIds: List<String>,
    )

    private suspend fun seed(
        word: String,
        readings: List<Pair<String, String?>>,
        bindCardPronunciation: Boolean = true,
    ): Seeded {
        val lexemeId = UUID.randomUUID().toString()
        db.lexemeDao().insert(LexemeEntity(lexemeId, word, word.lowercase(), "word", FIXED_NOW, FIXED_NOW))
        val senseId = UUID.randomUUID().toString()
        db.senseDao().insert(
            SenseEntity(
                id = senseId,
                lexemeId = lexemeId,
                pos = "noun",
                meaningZh = "释义",
                createdAtUtcMillis = FIXED_NOW,
                updatedAtUtcMillis = FIXED_NOW,
            ),
        )
        val pids = readings.mapIndexed { index, (ipa, spokenForm) ->
            val pid = UUID.randomUUID().toString()
            db.pronunciationDao().insert(
                PronunciationEntity(
                    id = pid,
                    lexemeId = lexemeId,
                    ipaUs = ipa,
                    dialect = "en-US",
                    spokenForm = spokenForm,
                    verificationStatus = "source_checked",
                ),
            )
            db.pronunciationDao().linkSense(SensePronunciationEntity(senseId, pid, isDefault = index == 0))
            pid
        }
        val cardId = UUID.randomUUID().toString()
        db.cardDao().insert(
            CardEntity(
                id = cardId,
                senseId = senseId,
                direction = "audio_to_meaning",
                pronunciationId = if (bindCardPronunciation) pids.first() else null,
                createdAtUtcMillis = FIXED_NOW,
            ),
        )
        return Seeded(lexemeId, senseId, cardId, pids)
    }

    private suspend fun attachMedia(
        pronunciationId: String,
        accent: String = "en-US",
        formatVerified: Boolean = true,
        verificationStatus: VerificationStatus = VerificationStatus.SOURCE_CHECKED,
        author: String? = "Dvortygirl",
        license: String? = "CC BY-SA 3.0",
        licenseUrl: String? = "https://creativecommons.org/licenses/by-sa/3.0",
        writeFile: Boolean = true,
    ) {
        val bytes = TestAudioBytes.validOpusA()
        val asset = mediaStore.save(
            bytes = bytes,
            mime = "audio/ogg",
            extension = "ogg",
            sourcePage = "https://commons.wikimedia.org/wiki/File:En-us-test.ogg",
            author = author,
            license = license,
            licenseUrl = licenseUrl,
            provenance = "test",
            verificationStatus = verificationStatus,
            apiSource = "commons",
            accent = accent,
            formatVerified = formatVerified,
            durationMs = 1_000L,
            remoteUrl = "https://upload.wikimedia.org/wikipedia/commons/0/00/En-us-test.ogg",
            cacheOrigin = "downloaded",
        )
        if (!writeFile) mediaStore.fileFor(asset.relativePath).delete()
        mediaStore.link(
            pronunciationId = pronunciationId,
            assetId = asset.id,
            isDefault = true,
            matchedSpokenForm = "test",
            matchReason = "测试",
        )
    }

    @Test
    fun `批量取多张卡片的事实并且字段来自实测`() = runBlocking {
        val sea = seed("sea", listOf("/siː/" to "sea"))
        val see = seed("see", listOf("/siː/" to "see"))
        val cup = seed("cup", listOf("/kʌp/" to "cup"))
        attachMedia(sea.pronunciationIds.single())
        attachMedia(see.pronunciationIds.single())
        attachMedia(cup.pronunciationIds.single())

        val facts = provider.factsForCards(listOf(sea.cardId, see.cardId, cup.cardId))
        assertEquals("三张卡片一次查完", 3, facts.size)
        val cupFacts = facts.getValue(cup.cardId)
        assertTrue("磁盘上真有文件", cupFacts.recordingPresent)
        assertTrue("库里 formatVerified 为真", cupFacts.recordingFormatVerified)
        assertTrue(cupFacts.recordingAccentAmerican)
        assertTrue("source_checked + 作者 ⇒ 来源已核验", cupFacts.recordingSourceVerified)
        assertFalse("自动流程不许声称人工审听", cupFacts.recordingHumanAudited)
        assertTrue("TTS voice 已校验通过", cupFacts.ttsEngineVerified)
        assertEquals("en-us-x-sfg#male_2", cupFacts.ttsVoiceName)
    }

    @Test
    fun `异音同形词被标成歧义读音且未确认时不算确认`() = runBlocking {
        val read = seed("read", listOf("/riːd/" to "read", "/red/" to "read past"))
        attachMedia(read.pronunciationIds[0])
        val facts = provider.factsForCards(listOf(read.cardId)).getValue(read.cardId)
        assertTrue("同拼写两种 IPA ⇒ 歧义", facts.isAmbiguousReading)
        assertFalse("读音没被来源确认就不能算确认", facts.recordingReadingConfirmed)

        val availability = PronunciationPolicy.evaluate(facts)
        assertEquals("歧义读音不许用 TTS 顶替", AudioSourceKind.NONE, availability.kind)
        assertFalse(availability.listeningCardAllowed)
        assertNotNull(availability.reason)
    }

    @Test
    fun `读音被来源确认后异音同形词可进入听音队列`() = runBlocking {
        val read = seed("read", listOf("/riːd/" to "read", "/red/" to "read past"))
        val pid = read.pronunciationIds[0]
        attachMedia(pid)
        db.audioDao().markReadingConfirmed(pid, "https://commons.wikimedia.org/wiki/File:En-us-read.ogg")
        val facts = provider.factsForCards(listOf(read.cardId)).getValue(read.cardId)
        assertTrue(facts.isAmbiguousReading)
        assertTrue("来源确认后应为 true", facts.recordingReadingConfirmed)
        val availability = PronunciationPolicy.evaluate(facts)
        assertTrue("确认过的歧义读音允许听音卡", availability.listeningCardAllowed)
        assertEquals(AudioSourceKind.RECORDING, availability.kind)
    }

    @Test
    fun `同音词组被识别为不能用于听音卡`() = runBlocking {
        val sea = seed("sea", listOf("/siː/" to "sea"))
        val see = seed("see", listOf("/siː/" to "see"))
        attachMedia(sea.pronunciationIds.single())
        val facts = provider.factsForCards(listOf(sea.cardId)).getValue(sea.cardId)
        assertTrue("sea/see 同音 ⇒ homophoneGrouped", facts.homophoneGrouped)
        val availability = PronunciationPolicy.evaluate(facts)
        assertTrue("能放音", availability.playable)
        assertFalse("但听音卡区分不了词，必须禁用", availability.listeningCardAllowed)
    }

    @Test
    fun `文件缺失时按不可播放处理`() = runBlocking {
        // 这里刻意用「没有 TTS」的 provider：否则策略会合法地退回 TTS，掩盖「文件缺失」这条事实
        val noTts = DbPronunciationFactsProvider(db, mediaStore) { null }
        val cup = seed("cup", listOf("/kʌp/" to "cup"))
        attachMedia(cup.pronunciationIds.single(), writeFile = false)
        val facts = noTts.factsForCards(listOf(cup.cardId)).getValue(cup.cardId)
        assertFalse("库里有记录但磁盘没文件，必须报不存在", facts.recordingPresent)
        assertFalse(PronunciationPolicy.evaluate(facts).playable)
    }

    @Test
    fun `来源未核验或授权缺失时不算来源已核验`() = runBlocking {
        val a = seed("alpha", listOf("/ˈælfə/" to "alpha"))
        attachMedia(a.pronunciationIds.single(), verificationStatus = VerificationStatus.UNVERIFIED)
        val aFacts = provider.factsForCards(listOf(a.cardId)).getValue(a.cardId)
        assertFalse("verificationStatus=unverified ⇒ 未核验", aFacts.recordingSourceVerified)

        val b = seed("beta", listOf("/ˈbeɪtə/" to "beta"))
        attachMedia(b.pronunciationIds.single(), author = null, license = null, licenseUrl = null)
        val bFacts = provider.factsForCards(listOf(b.cardId)).getValue(b.cardId)
        assertFalse("作者与许可都空 ⇒ 授权不明", bFacts.recordingSourceVerified)
    }

    @Test
    fun `英式口音不会被当成美式`() = runBlocking {
        val noTts = DbPronunciationFactsProvider(db, mediaStore) { null }
        val cheap = seed("cheap", listOf("/tʃiːp/" to "cheap"))
        attachMedia(cheap.pronunciationIds.single(), accent = "en-GB")
        val facts = noTts.factsForCards(listOf(cheap.cardId)).getValue(cheap.cardId)
        assertFalse(facts.recordingAccentAmerican)
        val availability = PronunciationPolicy.evaluate(facts)
        assertEquals("不许静默降级到英式", AudioSourceKind.NONE, availability.kind)
        assertTrue(availability.reason!!.contains("美式"))
    }

    @Test
    fun `没有读音的卡片不进入结果由调用方当不可用`() = runBlocking {
        val orphan = seed("orphan", listOf("/ˈɔːrfən/" to "orphan"), bindCardPronunciation = false)
        // 没有 sense_pronunciations 默认绑定 ⇒ 卡片拿不到读音
        db.pronunciationDao().linkSense(SensePronunciationEntity(orphan.senseId, orphan.pronunciationIds.single(), isDefault = false))
        val facts = provider.factsForCards(listOf(orphan.cardId))
        assertTrue("拿不到读音的卡片必须缺席，不能默认当可用", facts.isEmpty())
    }

    @Test
    fun `没有校验通过的TTS时录音仍可用`() = runBlocking {
        val noTts = DbPronunciationFactsProvider(db, mediaStore) { null }
        val cup = seed("cup2", listOf("/kʌp/" to "cup2"))
        attachMedia(cup.pronunciationIds.single())
        val facts = noTts.factsForCards(listOf(cup.cardId)).getValue(cup.cardId)
        assertFalse(facts.ttsEngineVerified)
        assertNull(facts.ttsVoiceName)
        val availability = PronunciationPolicy.evaluate(facts)
        assertTrue("TTS 不可用不构成阻塞，真人录音照样能放", availability.playable)
        assertEquals(AudioSourceKind.RECORDING, availability.kind)
    }

    @Test
    fun `单条事实查询与批量查询结论一致`() = runBlocking {
        val cup = seed("cup3", listOf("/kʌp/" to "cup3"))
        attachMedia(cup.pronunciationIds.single())
        val batch = provider.factsForCards(listOf(cup.cardId)).getValue(cup.cardId)
        val single = provider.factsForPronunciation(cup.pronunciationIds.single())!!
        assertEquals(batch.recordingPresent, single.recordingPresent)
        assertEquals(batch.recordingFormatVerified, single.recordingFormatVerified)
        assertEquals(batch.recordingAccentAmerican, single.recordingAccentAmerican)
        assertEquals(batch.recordingReadingConfirmed, single.recordingReadingConfirmed)
        assertEquals(batch.isAmbiguousReading, single.isAmbiguousReading)
    }

    companion object {
        private const val FIXED_NOW = 1_700_000_000_000L
    }
}
