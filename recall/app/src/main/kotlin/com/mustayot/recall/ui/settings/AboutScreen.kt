package com.mustayot.recall.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.mustayot.recall.BuildConfig
import com.mustayot.recall.ui.common.NoticePanel
import com.mustayot.recall.ui.common.PageHead
import com.mustayot.recall.ui.common.GroupPanel
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.components.SectionHeader
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.RecallDimens

/**
 * 关于与开源许可（对照原型 `about`）。
 *
 * 版本号读 `BuildConfig`（真实打包版本），许可证列表来自 `SettingsViewModel.LICENSES`（真实依赖）。
 */
@Composable
fun AboutPage(onBack: () -> Unit) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val version = "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）"

    Column(modifier = Modifier.fillMaxSize()) {
        RecallTopBar(title = "关于 Recall", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = RecallDimens.pageHorizontal,
                end = RecallDimens.pageHorizontal,
                top = RecallDimens.spacing8,
                bottom = RecallDimens.spacing24,
            ),
            verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
        ) {
            item(key = "head") {
                PageHead(
                    eyebrow = "ABOUT",
                    title = "关于 Recall",
                    subtitle = "版本 $version",
                )
            }

            item(key = "privacy") {
                NoticePanel(text = "学习记录保存在本机。更换设备前，请先导出备份。")
            }
            item(key = "catalog") {
                SectionHeader(title = "词库与许可")
                NoticePanel(text = "CET-4、CET-6 基于 CETVocabulary 选词，按 CC BY-NC-SA 4.0 共享。美式发音参考 CMUdict。")
            }
            item(key = "licenseHeader") { SectionHeader(title = "开源组件与许可") }
            items(SettingsViewModel.LICENSES, key = { it }) { line ->
                GroupPanel {
                    Text(
                        text = line,
                        modifier = Modifier.padding(RecallDimens.spacing16),
                        color = colors.onSurface,
                        style = typography.caption.copy(fontWeight = FontWeight.Normal),
                    )
                }
            }
        }
    }
}
