package com.mustayot.recall.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 设计令牌 · 字号（V1.1 契约第 3 节）。
 *
 * V1.1 修订：**英文字形与英文品牌语句使用系统衬线字体** `FontFamily.Serif`（不下载任何字体），
 * 中文、正文、按钮、数字与 IPA 继续使用系统无衬线。其余尺寸沿用原冻结值：
 * 词形 42sp（长短语降到 36sp 后自然换行）、中文释义 24sp、IPA 17sp、正文 16sp、辅助 14sp；
 * 新增：主页面英文标题 32sp、中文标题 26sp、统计重点数值 34sp（tabular）、Logo `recall.` 24sp 半粗。
 */
@Immutable
data class RecallTypography(
    /** 英文单词 · 42sp */
    val word: TextStyle,
    /** 英文单词 · 长词压缩档 36sp，仍放不下才换行 */
    val wordCompact: TextStyle,
    /** 中文释义 · 24sp */
    val meaningZh: TextStyle,
    /** 音标 · 17sp */
    val ipa: TextStyle,
    /** 正文 · 16sp */
    val body: TextStyle,
    /** 辅助 / 说明 · 14sp */
    val caption: TextStyle,
    /** 英文品牌语句 `recall.` · 24sp 半粗衬线（V1.1） */
    val brandWord: TextStyle,
    /** 主页面英文标题（如 `One word at a time.`）· 32sp 衬线（V1.1） */
    val pageTitleEn: TextStyle,
    /** 主页面中文标题 · 26sp 无衬线（V1.1） */
    val pageTitleZh: TextStyle,
    /** 统计重点数值 · 34sp，尽量 tabular digits（V1.1） */
    val statValue: TextStyle,
)

/** 系统无衬线字体族的显式别名，避免以后有人误以为是「默认值」而换成别的字体。 */
private val SystemSans: FontFamily = FontFamily.Default

/**
 * 系统衬线字体族（V1.1 契约第 3 节）：只用于英文品牌语句与英文词形。
 * 不下载字体文件；系统字形覆盖不全时由系统 fallback 兜底。
 */
private val SystemSerif: FontFamily = FontFamily.Serif

val DefaultRecallTypography: RecallTypography = RecallTypography(
    word = TextStyle(
        fontFamily = SystemSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 48.sp,
        lineHeight = 58.sp,
        letterSpacing = 0.sp,
    ),
    wordCompact = TextStyle(
        fontFamily = SystemSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 36.sp,
        lineHeight = 44.sp,
        letterSpacing = 0.sp,
    ),
    meaningZh = TextStyle(
        fontFamily = SystemSans,
        fontWeight = FontWeight.Medium,
        fontSize = 24.sp,
        lineHeight = 34.sp,
        letterSpacing = 0.sp,
    ),
    ipa = TextStyle(
        fontFamily = SystemSans,
        fontWeight = FontWeight.Normal,
        fontSize = 17.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.sp,
    ),
    body = TextStyle(
        fontFamily = SystemSans,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 26.sp,
        letterSpacing = 0.sp,
    ),
    caption = TextStyle(
        fontFamily = SystemSans,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
    ),
    brandWord = TextStyle(
        fontFamily = SystemSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.5).sp,
    ),
    pageTitleEn = TextStyle(
        fontFamily = SystemSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 39.sp,
        lineHeight = 45.sp,
        letterSpacing = (-1.4).sp,
    ),
    pageTitleZh = TextStyle(
        fontFamily = SystemSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 30.sp,
        lineHeight = 39.sp,
        letterSpacing = 0.sp,
    ),
    statValue = TextStyle(
        fontFamily = SystemSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 42.sp,
        lineHeight = 48.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
    ),
)

/** 当前主题的字号令牌。必须由 RecallTheme 提供。 */
val LocalRecallTypographyTokens = staticCompositionLocalOf { DefaultRecallTypography }

/** 字号令牌的简短访问入口：`RecallTypographyTokens.current.word` */
object RecallTypographyTokens {
    val current: RecallTypography
        @Composable
        @ReadOnlyComposable
        get() = LocalRecallTypographyTokens.current
}

/**
 * 把设计令牌映射到 Material3 的 [Typography]，让 Material 自带组件（Button、Text 等）
 * 在没显式传样式时也不会掉回 Material 默认字体与字号。
 */
fun RecallTypography.toMaterialTypography(): Typography = Typography(
    displayLarge = word,
    displayMedium = wordCompact,
    displaySmall = wordCompact,
    headlineLarge = meaningZh,
    headlineMedium = meaningZh,
    headlineSmall = meaningZh,
    titleLarge = meaningZh,
    titleMedium = ipa,
    titleSmall = body,
    bodyLarge = body,
    bodyMedium = body,
    bodySmall = caption,
    labelLarge = body,
    labelMedium = caption,
    labelSmall = caption,
)
