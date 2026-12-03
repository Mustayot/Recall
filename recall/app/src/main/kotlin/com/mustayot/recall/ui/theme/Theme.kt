package com.mustayot.recall.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.database.ContentObserver
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * 主题模式：跟随系统 / 强制浅色 / 强制深色。
 * 只由调用方（设置项）决定，主题本身不持有状态。
 */
enum class ThemeMode(val labelZh: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
}

/** 减少动画标志。由 [RecallTheme] 依据系统「动画时长缩放」提供，组件据此把动画时长降为 0ms。 */
val LocalReduceMotion = staticCompositionLocalOf { false }

/** 当前是否开启「减少动画」。 */
object RecallMotion {
    val reduceMotion: Boolean
        @Composable
        get() = LocalReduceMotion.current

    /** 淡入淡出实际时长：正常 150ms，减少动画时 0ms。 */
    val fadeMillis: Int
        @Composable
        get() = if (LocalReduceMotion.current) 0 else RecallDimens.fadeMillis
}

/** 浅色 Material 配色，全部由冻结令牌推导，禁用动态配色。 */
private val LightRecallMaterialScheme = lightColorScheme(
    primary = LightRecallColors.brandPrimary,
    onPrimary = LightRecallColors.onPrimary,
    primaryContainer = LightRecallColors.brandContainer,
    onPrimaryContainer = LightRecallColors.onSurface,
    secondary = LightRecallColors.accent,
    onSecondary = LightRecallColors.surface,
    secondaryContainer = LightRecallColors.brandContainer,
    onSecondaryContainer = LightRecallColors.onSurface,
    tertiary = LightRecallColors.accent,
    onTertiary = LightRecallColors.surface,
    tertiaryContainer = LightRecallColors.brandContainer,
    onTertiaryContainer = LightRecallColors.onSurface,
    background = LightRecallColors.background,
    onBackground = LightRecallColors.onSurface,
    surface = LightRecallColors.surface,
    onSurface = LightRecallColors.onSurface,
    surfaceVariant = LightRecallColors.brandContainer,
    onSurfaceVariant = LightRecallColors.onSurfaceSecondary,
    surfaceTint = LightRecallColors.brandPrimary,
    outline = LightRecallColors.outline,
    outlineVariant = LightRecallColors.outline,
    error = LightRecallColors.scores.again,
    onError = LightRecallColors.surface,
    errorContainer = LightRecallColors.brandContainer,
    onErrorContainer = LightRecallColors.scores.again,
    scrim = LightRecallColors.onSurface,
)

/** 深色 Material 配色，同样只由冻结令牌推导。 */
private val DarkRecallMaterialScheme = darkColorScheme(
    primary = DarkRecallColors.brandPrimary,
    onPrimary = DarkRecallColors.onPrimary,
    primaryContainer = DarkRecallColors.brandContainer,
    onPrimaryContainer = DarkRecallColors.onSurface,
    secondary = DarkRecallColors.accent,
    onSecondary = DarkRecallColors.onSurface,
    secondaryContainer = DarkRecallColors.brandContainer,
    onSecondaryContainer = DarkRecallColors.onSurface,
    tertiary = DarkRecallColors.accent,
    onTertiary = DarkRecallColors.onSurface,
    tertiaryContainer = DarkRecallColors.brandContainer,
    onTertiaryContainer = DarkRecallColors.onSurface,
    background = DarkRecallColors.background,
    onBackground = DarkRecallColors.onSurface,
    surface = DarkRecallColors.surface,
    onSurface = DarkRecallColors.onSurface,
    surfaceVariant = DarkRecallColors.brandContainer,
    onSurfaceVariant = DarkRecallColors.onSurfaceSecondary,
    surfaceTint = DarkRecallColors.brandPrimary,
    outline = DarkRecallColors.outline,
    outlineVariant = DarkRecallColors.outline,
    error = DarkRecallColors.scores.again,
    onError = DarkRecallColors.background,
    errorContainer = DarkRecallColors.brandContainer,
    onErrorContainer = DarkRecallColors.scores.again,
    scrim = DarkRecallColors.background,
)

/**
 * Recall 设计系统入口。
 *
 * - 不使用动态配色（dynamicColor 恒为关闭），颜色只来自冻结令牌。
 * - 系统栏/窗口底色按主题背景色设置，仅用 WindowCompat 与 window background，不申请任何权限。
 * - 「减少动画」优先用调用方传入的 [reduceMotionOverride]，未传时读系统设置。
 */
@Composable
fun RecallTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    reduceMotionOverride: Boolean? = null,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val systemReduceMotion = rememberSystemReduceMotion()
    val reduceMotion = reduceMotionOverride ?: systemReduceMotion

    val colors = if (darkTheme) DarkRecallColors else LightRecallColors
    val typography = DefaultRecallTypography

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivity()?.window ?: return@SideEffect
            // 窗口底色跟主题背景走，避免系统栏区域闪白/闪黑
            window.setBackgroundDrawable(ColorDrawable(colors.background.toArgb()))
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    CompositionLocalProvider(
        LocalRecallColors provides colors,
        LocalRecallTypographyTokens provides typography,
        LocalReduceMotion provides reduceMotion,
    ) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkRecallMaterialScheme else LightRecallMaterialScheme,
            typography = typography.toMaterialTypography(),
            content = content,
        )
    }
}

/**
 * 读系统「减少动画」：动画时长缩放 = 0 视为关闭动画。
 * 会随设置变化刷新（注册 ContentObserver），不需要重启界面。
 */
@Composable
private fun rememberSystemReduceMotion(): Boolean {
    val context = LocalContext.current
    var reduceMotion by remember(context) {
        mutableStateOf(context.readAnimatorDisabled())
    }
    DisposableEffect(context) {
        val resolver = context.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduceMotion = context.readAnimatorDisabled()
            }
        }
        resolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
            false,
            observer,
        )
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return reduceMotion
}

private fun Context.readAnimatorDisabled(): Boolean {
    val scale = Settings.Global.getFloat(
        contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )
    return scale == 0f
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
