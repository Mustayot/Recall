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

            item(key = "brand") {
                GroupPanel {
                    Column(
                        modifier = Modifier.padding(RecallDimens.spacing20),
                        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
                    ) {
                        Text(
                            text = "recall.",
                            color = colors.onSurface,
                            style = typography.brandWord,
                        )
                        Text(
                            text = "Little by little.\nWord by word.",
                            color = colors.onSurface,
                            style = typography.pageTitleEn,
                        )
                        Text(
                            text = "离线优先的私人英语词汇工具：中文界面、无账号、无统计与广告 SDK、无 AI 服务。" +
                                "联网仅用于按需获取发音音频（HTTPS），音频本地持久缓存后可离线播放。",
                            color = colors.onSurfaceSecondary,
                            style = typography.caption,
                        )
                    }
                }
            }

            item(key = "scheduler") {
                NoticePanel(
                    text = "FSRS-6 调度：目标保留率默认 0.90，学习步骤 1m / 10m，重新学习 10m，" +
                        "默认每日新增 20 个词义。以上都是真实生效的调度参数，不是演示值。",
                )
            }

            item(key = "licenseHeader") {
                SectionHeader(
                    title = "开源组件与许可",
                    supporting = "只列出本项目实际使用的依赖",
                )
            }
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
