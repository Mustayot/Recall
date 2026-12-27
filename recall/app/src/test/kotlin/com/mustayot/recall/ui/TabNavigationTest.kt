package com.mustayot.recall.ui

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.mustayot.recall.AppContainer
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h1100dp-xhdpi")
class TabNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun homeWorksAfterShortcutTabsAndNestedPages() {
        val container = AppContainer(ApplicationProvider.getApplicationContext())
        try {
            compose.setContent { RecallApp(container) }
            fun awaitText(label: String) {
                compose.waitUntil(15000) {
                    compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
                }
            }
            fun home() {
                compose.onNodeWithContentDescription("首页").performClick()
                compose.onNodeWithContentDescription("首页，已选中").assertIsSelected()
                awaitText("管理词库")
            }
            awaitText("管理词库")
            compose.onNodeWithText("THE ART OF REMEMBERING").assertExists()
            compose.onNodeWithText("One word\nat a time.").assertExists()
            compose.onNodeWithText("DAILY SESSION").assertExists()
            compose.onNodeWithText("每天前进一点，让语言成为自己的东西。").assertDoesNotExist()
            compose.onNodeWithText("管理词库").performScrollTo().performClick()
            compose.onNodeWithText("RECALL / LIBRARY").assertIsDisplayed()
            compose.onNodeWithText("你的词库").assertIsDisplayed()
            home()
            for (tab in listOf("统计", "设置", "词库")) {
                compose.onNodeWithContentDescription(tab).performClick()
                compose.onNodeWithContentDescription("$tab，已选中").assertIsSelected()
                home()
            }
            compose.onNodeWithText("管理词库").performScrollTo().performClick()
            compose.onNodeWithText("回收站").performScrollTo().performClick()
            home()
        } finally {
            container.database.close()
        }
    }
}
