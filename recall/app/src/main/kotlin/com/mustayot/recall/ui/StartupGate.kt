package com.mustayot.recall.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.mustayot.recall.AppContainer
import com.mustayot.recall.ui.theme.RecallDimens
import com.mustayot.recall.ui.theme.RecallThemeColors
import com.mustayot.recall.ui.theme.RecallTypographyTokens

/**
 * R2-01：启动恢复屏障的界面部分。
 *
 * 恢复闸门放行之前**不渲染任何业务页面**，因此不存在「UI 已经读到数据库、而恢复还没结束」的窗口。
 * 三种状态：
 *  - 进行中：一屏极简的「正在完成上次未结束的数据恢复…」，不做假进度、不做装饰动画；
 *  - 就绪：渲染真实应用；
 *  - 被阻断（恢复无法安全完成）：明确说明「已保留现场、禁止写入」，不提供任何会写数据的入口。
 */
@Composable
fun RecallStartupGate(
    container: AppContainer,
    content: @Composable () -> Unit,
) {
    var gate by remember { mutableStateOf<AppContainer.RecoveryGate>(container.gate) }
    var attempts by remember { mutableStateOf(0) }
    LaunchedEffect(attempts) {
        gate = container.ensureRecovered(retryCatalog = attempts > 0)
    }
    when (val current = gate) {
        is AppContainer.RecoveryGate.Pending -> StartupNotice(
            title = "正在准备数据",
            body = "正在准备词库和学习记录…",
        )
        is AppContainer.RecoveryGate.Ready -> content()
        is AppContainer.RecoveryGate.Blocked -> if (current.retryCatalog) {
            StartupNotice("未能准备词库", current.reason, danger = true, retry = {
                gate = AppContainer.RecoveryGate.Pending
                attempts++
            })
        } else StartupNotice(
            title = "数据需要人工检查",
            body = current.reason +
                "\n\n为避免覆盖仍未恢复完的数据，应用已停止写入。请保留设备数据并联系维护者；" +
                "在这之前不要卸载应用，否则现场会丢失。",
            danger = true,
        )
    }
}

@Composable
private fun StartupNotice(
    title: String,
    body: String,
    danger: Boolean = false,
    retry: (() -> Unit)? = null,
) {
    val colors = RecallThemeColors.current
    val typography = RecallTypographyTokens.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .safeDrawingPadding()
            .padding(RecallDimens.pageHorizontal),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.Start,
    ) {
        Text(
            text = title,
            style = typography.pageTitleZh,
            color = if (danger) colors.scores.again else colors.onSurface,
        )
        Text(
            text = body,
            style = typography.body,
            color = colors.onSurfaceSecondary,
            modifier = Modifier.padding(top = RecallDimens.spacing12),
        )
        if (retry != null) androidx.compose.material3.Button(onClick = retry) { Text("重试") }
    }
}
