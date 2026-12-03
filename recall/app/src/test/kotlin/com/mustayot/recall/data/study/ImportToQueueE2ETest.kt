package com.mustayot.recall.data.study

import android.app.Application
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.importing.PromptIssueAction
import com.mustayot.recall.core.recall.PromptSafetyVerdict
import com.mustayot.recall.data.EditIntent
import com.mustayot.recall.data.ImportReport
import com.mustayot.recall.data.ImportRepository
import com.mustayot.recall.data.ImportResult
import com.mustayot.recall.data.MediaStore
import com.mustayot.recall.data.RateResult
import com.mustayot.recall.data.SenseDraft
import com.mustayot.recall.data.TestDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * R06-3：**真实导入 → 学习队列 → 评分** 的端到端。
 *
 * 走真实的 `ImportRepository`（预览 + 提交，不 mock、不直接往 DAO 里塞词条），
 * 再走真实的 `StudyRepository.startSession`，断言：
 *  1. 提示泄露答案 / 多义词无语境的词条不会出卡，并出现在「待修正」清单里；
 *  2. 提示合规的卡能正常出卡并评分；
 *  3. 听音卡按真实发音事实准入（一次批量取事实）。
 *
 * 导入侧对提示问题的处置是**可选**的（`PromptMode.REJECT` / `MARK_NEEDS_FIX`）：
 * 这里用 `MARK_NEEDS_FIX`，让问题词条真正落到库里，从而验证学习队列这一层的拦截。
 * 默认 `REJECT` 的行为另有一个用例单独断言（整份拒绝 + PROMPT_* 错误码）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImportToQueueE2ETest : StudyTestSupport() {

    private lateinit var imports: ImportRepository
    private lateinit var mediaRoot: File

    @Before
    fun setUpImport() {
        mediaRoot = TestDatabase.tempDir("e2e-media")
        imports = ImportRepository(db, catalog, MediaStore(mediaRoot, db, time), time)
    }

    @After
    fun tearDownImport() {
        mediaRoot.deleteRecursively()
    }

    // ------------------------------------------------------------------ fixtures

    private fun entry(
        word: String,
        pos: String,
        meaningZh: String,
        promptEnToZh: String? = null,
        promptZhToEn: String? = null,
        ipa: String = "/$word/",
        kind: String = "word",
    ): String {
        val extra = buildString {
            if (promptEnToZh != null) append(",\n      \"promptEnToZh\": \"$promptEnToZh\"")
            if (promptZhToEn != null) append(",\n      \"promptZhToEn\": \"$promptZhToEn\"")
        }
        return """
    {
      "word": "$word",
      "kind": "$kind",
      "pos": "$pos",
      "meaningZh": "$meaningZh",
      "pronunciations": [{ "ipaUs": "$ipa", "dialect": "en-US" }]$extra
    }
        """.trim()
    }

    private fun deckJson(vararg entries: String): String = """
{
  "format": "recall.deck",
  "schemaVersion": 1,
  "deck": { "name": "导入测试词库" },
  "entries": [
${entries.joinToString(",\n")}
  ]
}
    """.trim()

    private suspend fun importWithFixMode(rawJson: String): ImportReport {
        val preview = imports.previewJson(rawJson, promptMode = PromptIssueAction.MARK_NEEDS_FIX)
        assertTrue("导入预览应通过校验，实际 $preview", preview is ImportResult.NeedsPreview)
        preview as ImportResult.NeedsPreview
        return when (
            val committed = imports.commit(
                document = preview.document,
                preview = preview.preview,
                fingerprint = preview.fingerprint,
                promptMode = PromptIssueAction.MARK_NEEDS_FIX,
            )
        ) {
            is ImportResult.Committed -> committed.report
            else -> throw AssertionError("导入提交必须成功，实际 $committed")
        }
    }

    private suspend fun senseIdFor(deckId: String, meaningZh: String): String =
        catalog.sensesInDeck(deckId).first { it.sense.meaningZh == meaningZh }.sense.id

    // ------------------------------------------------------------------ 用例

    @Test
    fun `真实导入后合规卡出卡而泄露提示的卡被拦下`() = runBlocking {
        val raw = deckJson(
            entry("apple", "noun", "苹果", "一种红色或绿色的水果", "一种红色或绿色的水果（名词）"),
            entry("bank", "noun", "银行", "存钱取钱、办理贷款的机构", "存钱取钱、办理贷款的机构（名词）"),
            entry("bank", "noun", "河岸", "河水与陆地相接的斜坡", "河水与陆地相接的斜坡（名词）"),
            entry("read", "verb", "阅读（现在式）", "每天早上看新闻、看书的动作", "每天早上看新闻、看书的动作（动词）"),
            entry("read", "verb", "阅读（过去式）", "去年把整本书看完的动作", "去年把整本书看完的动作（动词）"),
            // 泄露答案：英译中提示里直接写了中文答案。
            entry("abandon", "verb", "放弃；抛弃", "动词：放弃、抛弃", "不再继续做某事（动词）"),
        )

        val report = importWithFixMode(raw)
        assertEquals("六个词条都应落库", 6, report.createdSenses)
        val deckId = report.deckId

        val abandonSense = senseIdFor(deckId, "放弃；抛弃")
        val abandonEn = cardIdOf(abandonSense, CardDirection.EN_TO_ZH)
        val abandonZh = cardIdOf(abandonSense, CardDirection.ZH_TO_EN)
        val appleSense = senseIdFor(deckId, "苹果")
        val appleEn = cardIdOf(appleSense, CardDirection.EN_TO_ZH)

        // 待修正清单必须点名那张泄露答案的卡。
        val fixes = study.pendingPromptFixes()
        val leak = fixes.single { it.cardId == abandonEn }
        assertEquals(PromptSafetyVerdict.LEAKS_ZH_ANSWER, leak.verdict)
        assertTrue("泄露卡不应出现在合规清单之外的多余位置", fixes.none { it.cardId == appleEn })

        val start = study.startSession(StudyMode.FORMAL, setOf(deckId))
        val queue = queueIds(start.sessionId)
        assertTrue("导入的合规卡必须能出卡，实际 $queue", appleEn in queue)
        assertTrue("泄露答案的英译中卡不得出卡", abandonEn !in queue)
        assertTrue("被标记待修正的词条整卡暂停，中译英也不得出卡", abandonZh !in queue)
        assertEquals("必须如实统计被提示规则拦下的卡", 1, start.promptBlockedCount)
        assertEquals(
            "统计口径必须与排除明细一致",
            start.promptBlockedCount,
            start.excludedByReason["prompt_unsafe"],
        )

        // 端到端最后一步：真实评分。
        val presentation = start.presentation ?: error("队列非空时必须首卡")
        val result = rate(start.sessionId, presentation)
        assertTrue("导入卡必须能正常评分，实际 $result", result is RateResult.Applied)
        assertEquals("必须写入一条正式复习事件", 1, db.reviewEventDao().count())
    }

    @Test
    fun `导入侧默认拒绝模式下泄露提示的整份文件被拒`() = runBlocking {
        val raw = deckJson(
            entry("abandon", "verb", "放弃；抛弃", "动词：放弃、抛弃", null),
        )
        val result = imports.previewJson(raw)

        assertTrue("默认 REJECT 模式必须拒绝整份导入，实际 $result", result is ImportResult.Rejected)
        result as ImportResult.Rejected
        assertTrue(
            "错误码必须能识别为提示泄露，实际 ${result.errors.map { it.code }}",
            result.errors.any { it.code == com.mustayot.recall.core.importing.ImportErrorCode.PROMPT_LEAKS_ANSWER },
        )
        assertEquals("被拒绝时不得写任何词义", 0, db.senseDao().allActive().size)
    }

    @Test
    fun `导入的多义词缺消歧语境时被拦下补齐提示后正常出卡`() = runBlocking {
        val raw = deckJson(
            entry("bank", "noun", "银行"),
            entry("bank", "noun", "河岸"),
        )
        val report = importWithFixMode(raw)
        val bankMoney = senseIdFor(report.deckId, "银行")
        val bankRiver = senseIdFor(report.deckId, "河岸")

        val fixes = study.pendingPromptFixes()
        assertEquals("两个词义 × 两个文字方向都要进清单，实际 $fixes", 4, fixes.size)
        assertTrue(
            "原因必须是多义词缺消歧语境",
            fixes.all { it.verdict == PromptSafetyVerdict.MISSING_CONTEXT_FOR_AMBIGUOUS },
        )

        // 修提示 + 解除导入侧的暂停标记（模拟用户在词库里补齐语境）。
        listOf(bankMoney to "银行", bankRiver to "河岸").forEach { (senseId, meaning) ->
            val promptEn = if (meaning == "银行") "存钱取钱、办理贷款的机构" else "河水与陆地相接的斜坡"
            catalog.updateSense(
                senseId,
                SenseDraft(
                    word = "bank",
                    meaningZh = meaning,
                    promptEnToZh = promptEn,
                    promptZhToEn = "$promptEn（名词）",
                    ipaUs = "/bæŋk/",
                ),
                EditIntent.CORRECTION,
            )
            catalog.senseCards(senseId).forEach { catalog.pauseCard(it.id, false) }
        }

        val start = study.startSession(StudyMode.FORMAL, setOf(report.deckId))
        assertTrue("补齐语境后必须重新出卡", start.queueSize > 0)
        assertEquals("待修正清单必须清空", 0, study.pendingPromptFixes().size)
        assertNotNull(start.presentation)
    }

    @Test
    fun `导入后的听音卡按真实发音事实准入`() = runBlocking {
        val raw = deckJson(
            entry("apple", "noun", "苹果", "一种红色或绿色的水果", "一种红色或绿色的水果（名词）"),
            entry("banana", "noun", "香蕉", "一种长的黄色水果", "一种长的黄色水果（名词）"),
        )
        val report = importWithFixMode(raw)
        val appleAudio = cardIdOf(senseIdFor(report.deckId, "苹果"), CardDirection.AUDIO_TO_MEANING)
        val bananaAudio = cardIdOf(senseIdFor(report.deckId, "香蕉"), CardDirection.AUDIO_TO_MEANING)

        facts.set(appleAudio, FakePronunciationFactsProvider.usableRecording())
        facts.set(bananaAudio, FakePronunciationFactsProvider.nothing())
        // 全新词义一天只出一张卡，先把听音卡种成「已到期复习」，否则「被排除」是空断言。
        seedDueReview(appleAudio)
        seedDueReview(bananaAudio)
        facts.resetCalls()

        val start = study.startSession(StudyMode.FORMAL, setOf(report.deckId))
        val queue = queueIds(start.sessionId)

        assertTrue("有可用美式录音的听音卡应进入队列", appleAudio in queue)
        assertFalse("没有可播放发音的听音卡不得进入队列", bananaAudio in queue)
        assertEquals("排除数必须如实统计", 1, start.audioExcludedCount)
        assertTrue("导入的这批卡必须是一次批量取事实", facts.callCount <= 3)
    }
}
