package com.mustayot.recall.ui.imports

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import com.mustayot.recall.core.importing.ImportPreview
import com.mustayot.recall.core.importing.PreviewDecision
import com.mustayot.recall.core.importing.PreviewEntry
import com.mustayot.recall.core.importing.PromptIssueAction
import com.mustayot.recall.data.PromptIssueReport
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 导入预览页的 R06 契约（UI-06 的自动化部分）：
 * `promptIssues` 必须逐条列出、每条都带处置动作；预览页要写明「提交前不写库 / 原子提交」。
 *
 * 预览区内容很长，测试里套一层可滚动容器并 `performScrollTo()`，
 * 断言的是「内容逐条出现」，不依赖首屏高度。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h2400dp-xhdpi")
class ImportScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private fun previewStep(
        promptIssues: List<PromptIssueReport>,
        entries: List<PreviewEntry>,
    ) = ImportStep.Preview(
        preview = ImportPreview(
            deckName = "学术英语",
            entries = entries,
            newSenseCount = entries.count { it.decision is PreviewDecision.CreateNew },
            exactDuplicateCount = 0,
            idConflictCount = entries.count { it.decision is PreviewDecision.IdConflict },
            suspectCount = 0,
        ),
        resolutions = emptyMap(),
        audioCount = 2,
        entryCount = entries.size,
        multiReadingEntryCount = 1,
        promptIssues = promptIssues,
        promptMode = PromptIssueAction.MARK_NEEDS_FIX,
    )

    private fun show(step: ImportStep.Preview) {
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ImportPreviewSection(
                    step = step,
                    onResolution = { _, _ -> },
                    onCommit = {},
                    onDiscard = {},
                )
            }
        }
    }

    @Test
    fun `预览页逐条列出提示问题`() {
        val issues = listOf(
            PromptIssueReport(
                entryIndex = 0,
                word = "albeit",
                field = "EN_TO_ZH_PROMPT",
                verdict = "LEAKS_ZH_ANSWER",
                reason = "英译中提示包含中文答案「尽管」",
                action = "MARK_NEEDS_FIX",
            ),
            PromptIssueReport(
                entryIndex = 2,
                word = "insofar as",
                field = "ZH_TO_EN_PROMPT",
                verdict = "LEAKS_EN_ANSWER",
                reason = "中译英提示包含目标英文 insofar",
                action = "MARK_NEEDS_FIX",
            ),
        )
        val entries = listOf(
            PreviewEntry(0, "albeit", "尽管；虽然", PreviewDecision.CreateNew(null, "albeit")),
            PreviewEntry(2, "insofar as", "在……范围内", PreviewDecision.CreateNew(null, "insofar as")),
        )
        show(previewStep(issues, entries))

        compose.onNodeWithText("提示问题 2 条").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("albeit：英译中提示包含中文答案「尽管」").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("insofar as：中译英提示包含目标英文 insofar").performScrollTo().assertIsDisplayed()
        // 每条的处置动作必须写出来，不能默默放过（两条问题各一个标签）
        compose.onAllNodesWithText("已标记待修正").assertCountEquals(2)
    }

    @Test
    fun `预览页写明提交前不写库且提交是原子的`() {
        val entries = listOf(
            PreviewEntry(0, "judicious", "明智的；审慎的", PreviewDecision.CreateNew(null, "judicious")),
        )
        show(previewStep(emptyList(), entries))

        compose.onNodeWithText("共 1 条，确认之前不会写入任何数据").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(
            "提交是原子的：任何一条写入失败都会整份回滚，不会留下「导入了一半」的词库。",
        ).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `冲突条目必须逐条人工确认`() {
        val entries = listOf(
            PreviewEntry(
                index = 1,
                word = "read",
                meaningZh = "阅读",
                decision = PreviewDecision.IdConflict("sense-1", listOf("meaningZh")),
            ),
        )
        show(previewStep(emptyList(), entries))

        compose.onNodeWithText("这一条怎么处理").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("关联已有词义").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("作为新词义").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("按导入内容修正").performScrollTo().assertIsDisplayed()
    }
}
