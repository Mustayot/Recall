package com.mustayot.recall.ui.library

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 词库页契约（UI-06 的自动化部分）：真实词义数/待复习数、未分类与回收站入口、空状态。
 *
 * 这些数字只能来自 `observeDeckStats()` 的真实统计，页面不生成任何演示值；
 * 这里驱动真实 UI 状态，确认它逐字照实显示、没有词库时给空状态而不是「0 个词义」。
 */
@RunWith(RobolectricTestRunner::class)
// 高窗口：词库页是 LazyColumn，管理组在词库列表下方，需要足够高的视口才会被组合出来。
@Config(sdk = [34], qualifiers = "w411dp-h2400dp-xhdpi")
class LibraryScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private fun show(state: LibraryUiState) {
        compose.setContent {
            LibraryContent(
                state = state,
                onQueryChange = {},
                onOpenDeck = {},
                onEditSense = {},
                onCreateDeck = {},
                onOpenImport = {},
                onOpenTrash = {},
                onOpenPromptFixes = {},
                onToggleUncategorized = {},
                onShowCreateDeck = {},
                onDismissCreateDeck = {},
                onCreateDeckNamed = {},
                onConsumeMessage = {},
                onRetry = {},
            )
        }
    }

    @Test
    fun `词库行显示真实词义数与待复习数`() {
        show(
            LibraryUiState(
                loading = false,
                decks = listOf(LibraryDeckRow(id = "d-1", name = "学术英语", senseCount = 30, dueCount = 12)),
            ),
        )
        compose.onNodeWithText("学术英语").assertIsDisplayed()
        compose.onNodeWithText("30 个词义 · 12 张待复习").assertIsDisplayed()
        compose.onNodeWithText("共 1 个").assertIsDisplayed()
    }

    @Test
    fun `管理组显示未分类与回收站的真实计数`() {
        show(
            LibraryUiState(
                loading = false,
                decks = listOf(LibraryDeckRow(id = "d-1", name = "学术英语", senseCount = 30, dueCount = 12)),
                uncategorizedCount = 7,
                trashCount = 3,
            ),
        )
        compose.onNodeWithText("未分类词义").assertIsDisplayed()
        compose.onNodeWithText("7 个词义不在任何词库里").assertIsDisplayed()
        compose.onNodeWithText("回收站").assertIsDisplayed()
        compose.onNodeWithText("3 个词义").assertIsDisplayed()
    }

    @Test
    fun `没有词库时显示空状态而不是零计数卡片`() {
        show(LibraryUiState(loading = false, decks = emptyList()))
        compose.onNodeWithText("还没有词库").assertIsDisplayed()
    }

    @Test
    fun `搜索没有结果时给出可操作的空状态`() {
        show(
            LibraryUiState(
                loading = false,
                query = "serendipity",
                searching = false,
                senses = emptyList(),
                decks = listOf(LibraryDeckRow(id = "d-1", name = "学术英语", senseCount = 30, dueCount = 12)),
            ),
        )
        compose.onNodeWithText("搜索结果").assertIsDisplayed()
        compose.onNodeWithText("共 0 条").assertIsDisplayed()
        compose.onNodeWithText("没有匹配的词义").assertIsDisplayed()
    }
}
