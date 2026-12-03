package com.mustayot.recall.ui.theme

import androidx.compose.ui.unit.dp

/**
 * 设计令牌 · 间距、圆角与动效时长（V1.1 契约第 3、4 节）。
 *
 * 间距阶梯：4 / 8 / 12 / 16 / 20 / 24 / 32 dp。
 * 页面水平边距 20dp；**学习卡圆角 24dp（V1.1 由 20dp 修订）**；普通容器 16–20dp；按钮 12–14dp；
 * 触控目标 ≥48×48dp。动效时长集中在 [MotionMillis]，缓动曲线见 `ui/components/RecallMotion.kt`。
 */
object RecallDimens {

    // ---------- 间距阶梯 ----------
    val spacing4 = 4.dp
    val spacing8 = 8.dp
    val spacing12 = 12.dp
    val spacing16 = 16.dp
    val spacing20 = 20.dp
    val spacing24 = 24.dp
    val spacing32 = 32.dp

    /** 页面水平边距 */
    val pageHorizontal = 20.dp

    /** 学习卡圆角（V1.1：24dp） */
    val cardRadius = 30.dp

    /** 普通容器圆角（列表行、分组块） */
    val containerRadius = 24.dp

    /** 按钮圆角 */
    val buttonRadius = 18.dp

    /** 最小触控目标（Material 无障碍下限） */
    val minTouchTarget = 48.dp

    /** 默认淡入淡出时长（毫秒）；开启「减少动画」时降为 0 */
    const val fadeMillis = 150

    // ---------- 组件内部使用的派生值（同样只从上面的阶梯取） ----------
    /** 顶栏最小高度 */
    val topBarHeight = 56.dp

    /** 边线宽度：1dp，装饰性细线 */
    val borderWidth = 1.dp

    /** 进度条高度（V1.1：4dp，与原型一致） */
    val progressBarHeight = 7.dp

    /**
     * 评分条 2×2 断点：可用宽度小于该值时改为两行。
     *
     * 推导：单按钮要放下「忘记 + Again」两行（16sp 中文两字 + 14sp 英文约 40dp + 左右各 8dp 内边距），
     * 最小约 64dp；四列 + 三条 8dp 间隙 ≈ 280dp，留一点余量取 288dp。
     * 360dp 机型（页面可用 320dp）仍是单行四列，320dp 机型（可用 280dp）自动转 2×2。
     */
    val scoreBarStackBreakpoint = 288.dp

    /** 评分条 2×2 断点：字体放大超过该倍数时改为两行 */
    const val scoreBarStackFontScale = 1.15f

    /** 加载指示器尺寸 */
    val loadingIndicatorSize = 32.dp

    // ---------- 背景卡层次（V1.1 契约 §3） ----------
    /** 第一层背景卡下移量 */
    val stackDropFirst = 9.dp

    /** 第二层背景卡下移量 */
    val stackDropSecond = 18.dp

    /** 第一层背景卡缩放 */
    const val stackScaleFirst = 0.97f

    /** 第二层背景卡缩放 */
    const val stackScaleSecond = 0.94f

    /** 浅色主题顶卡投影高度（深色主题不加厚影，用边框与表面色区分） */
    val cardShadowLight = 9.dp
}

/**
 * 动效时长（毫秒）与弹性参数（V1.1 契约第 4 节）。
 *
 * 这些是**视觉**时长，不是业务时钟：任何情况都不得用它们判断事务是否完成，
 * 也不得为了让动画好看而人为延迟真实评分。
 */
object MotionMillis {
    /** 卡片按下缩放 */
    const val pressDown = 120

    /** 卡片松开回弹 */
    const val pressUp = 150

    /** 正面 → 背面 */
    const val reveal = 460

    /** 背面 → 正面（原逻辑允许时） */
    const val unreveal = 250

    /** 评分成功离场 */
    const val cardExit = 300

    /** 下一卡入场 */
    const val cardEnter = 360

    /** 进度条推进 */
    const val progress = 550

    /** 底栏选中 */
    const val tab = 160

    /** 完成页淡入 */
    const val completion = 450

    /** 回弹弹簧：阻尼比 */
    const val springDamping = 0.72f

    /** 回弹弹簧：刚度 */
    const val springStiffness = 500f

    /** 横向拖动最大旋转角度 */
    const val dragMaxRotation = 10f

    /** 评分离场旋转角度 */
    const val exitRotation = 12f

    /** 评分离场位移相对卡宽的比例 */
    const val exitDistanceRatio = 1.1f

    /** 松手回弹时顶卡横向位移上限（相对卡宽） */
    const val dragMaxTravelRatio = 0.70f
}
