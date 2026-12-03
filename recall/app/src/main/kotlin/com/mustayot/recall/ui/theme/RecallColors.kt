package com.mustayot.recall.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * 设计令牌 · 颜色（契约第 11 节）。
 *
 * 所有十六进制值集中在此对象里，验收时可直接逐字比对。
 * 禁止在别处硬编码颜色，也禁止用 Color.Red / MaterialTheme.colorScheme.primary 之类默认值替代。
 */
object RecallColorTokens {

    // ---------- 浅色主题 ----------
    /** 品牌主色 */
    val LightBrandPrimary = Color(0xFF65508F)

    /** 品牌容器色（用于选中底色、禁用底、进度条轨道等） */
    val LightBrandContainer = Color(0xFFEDE7F9)

    /** 页面底色 */
    val LightBackground = Color(0xFFF3F5F2)

    /** 卡片 / 内容表面 */
    val LightSurface = Color(0xFFFFFFFF)

    /** 强调色（链接、次要按钮文字） */
    val LightAccent = Color(0xFF604987)

    /** 主色上的文字/图标 */
    val LightOnPrimary = Color(0xFFFFFFFF)

    /** 正文主色 */
    val LightOnSurface = Color(0xFF262331)

    /** 辅助正文（浅色模式下正文辅助信息只能用这个） */
    val LightOnSurfaceSecondary = Color(0xFF625F6C)

    /** 边线 */
    val LightOutline = Color(0xFFE6E3EB)

    /** 仅允许用于非必要装饰（分隔点缀、极淡的次要标记） */
    val LightDecoration = Color(0xFF777580)

    // ---------- 深色主题（固定，不跟随系统取色） ----------
    val DarkBackground = Color(0xFF141419)
    val DarkSurface = Color(0xFF202027)
    val DarkBrandPrimary = Color(0xFFB8A6DF)
    val DarkBrandContainer = Color(0xFF352B49)
    val DarkAccent = Color(0xFFD3C2FA)
    val DarkOnPrimary = Color(0xFF302044)
    val DarkOnSurface = Color(0xFFF3F1F7)
    val DarkOnSurfaceSecondary = Color(0xFFBBB6C6)
    val DarkOutline = Color(0xFF45424E)

    // ---------- 评分色 · 浅色 ----------
    val LightScoreAgain = Color(0xFFB42318)
    val LightScoreHard = Color(0xFF92400E)
    val LightScoreGood = Color(0xFF166534)
    val LightScoreEasy = Color(0xFF3D5F50)

    // ---------- 评分色 · 深色 ----------
    val DarkScoreAgain = Color(0xFFFDA29B)
    val DarkScoreHard = Color(0xFFFCD38D)
    val DarkScoreGood = Color(0xFF86E0A4)
    val DarkScoreEasy = Color(0xFFB3D9C6)
}

/**
 * 复习评分四档的文字色。按钮本身统一「白/深色表面上描边 + 有色文字」，所以这里只有文字色。
 */
@Immutable
data class ScoreColors(
    val again: Color,
    val hard: Color,
    val good: Color,
    val easy: Color,
)

/**
 * 语义色令牌。UI 层只从这里取色，不直接摸十六进制。
 */
@Immutable
data class RecallColors(
    val brandPrimary: Color,
    val brandContainer: Color,
    val background: Color,
    val surface: Color,
    val accent: Color,
    val onPrimary: Color,
    val onSurface: Color,
    val onSurfaceSecondary: Color,
    val outline: Color,
    val decoration: Color,
    val scores: ScoreColors,
)

val LightRecallColors: RecallColors = RecallColors(
    brandPrimary = RecallColorTokens.LightBrandPrimary,
    brandContainer = RecallColorTokens.LightBrandContainer,
    background = RecallColorTokens.LightBackground,
    surface = RecallColorTokens.LightSurface,
    accent = RecallColorTokens.LightAccent,
    onPrimary = RecallColorTokens.LightOnPrimary,
    onSurface = RecallColorTokens.LightOnSurface,
    onSurfaceSecondary = RecallColorTokens.LightOnSurfaceSecondary,
    outline = RecallColorTokens.LightOutline,
    decoration = RecallColorTokens.LightDecoration,
    scores = ScoreColors(
        again = RecallColorTokens.LightScoreAgain,
        hard = RecallColorTokens.LightScoreHard,
        good = RecallColorTokens.LightScoreGood,
        easy = RecallColorTokens.LightScoreEasy,
    ),
)

val DarkRecallColors: RecallColors = RecallColors(
    brandPrimary = RecallColorTokens.DarkBrandPrimary,
    brandContainer = RecallColorTokens.DarkBrandContainer,
    background = RecallColorTokens.DarkBackground,
    surface = RecallColorTokens.DarkSurface,
    accent = RecallColorTokens.DarkAccent,
    onPrimary = RecallColorTokens.DarkOnPrimary,
    onSurface = RecallColorTokens.DarkOnSurface,
    onSurfaceSecondary = RecallColorTokens.DarkOnSurfaceSecondary,
    outline = RecallColorTokens.DarkOutline,
    // 深色主题不额外给装饰色，退化为辅助正文色，避免引入未冻结的色值
    decoration = RecallColorTokens.DarkOnSurfaceSecondary,
    scores = ScoreColors(
        again = RecallColorTokens.DarkScoreAgain,
        hard = RecallColorTokens.DarkScoreHard,
        good = RecallColorTokens.DarkScoreGood,
        easy = RecallColorTokens.DarkScoreEasy,
    ),
)

/** 当前主题的语义色。必须由 RecallTheme 提供。 */
val LocalRecallColors = staticCompositionLocalOf { LightRecallColors }

/** 语义色的简短访问入口：`RecallThemeColors.current.onSurface` */
object RecallThemeColors {
    val current: RecallColors
        @androidx.compose.runtime.Composable
        @androidx.compose.runtime.ReadOnlyComposable
        get() = LocalRecallColors.current
}
