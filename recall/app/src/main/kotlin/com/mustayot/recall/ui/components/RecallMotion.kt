package com.mustayot.recall.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.mustayot.recall.ui.theme.MotionMillis
import com.mustayot.recall.ui.theme.RecallDimens
import kotlin.math.abs

/**
 * V1.1 动效统一入口（契约第 4 节）。
 *
 * 所有非线性动效必须走这里的曲线与时长，禁止在页面里再写魔法数字。
 * 唯一例外：进度条这类「明确数值推进」的线性场景可以按需调整曲线，但时长仍取 [MotionMillis]。
 *
 * 铁律（来自契约）：
 *  - 拖动只做视觉反馈，**不映射任何评分档位**，松手必须回弹到权威状态；
 *  - 评分离场动画只能在**事务确认成功之后**启动，失败不离场；
 *  - 尊重系统动画比例：`motionEnabled == false` 时一律瞬时切换，不影响业务与无障碍；
 *  - 不得在 UI 线程 sleep 或用固定延时判断业务完成。
 */
object RecallMotion {
    /** 主缓动 cubic-bezier(0.2, 0.8, 0.2, 1) */
    val Ease = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)

    /** 答案区缓动 cubic-bezier(0.18, 0.8, 0.2, 1) */
    val RevealEase = CubicBezierEasing(0.18f, 0.8f, 0.2f, 1f)

    /** 回弹弹簧（阻尼 0.85、刚度 500），目标无明显多次振荡 */
    fun <T> springSpec() = spring<T>(
        dampingRatio = MotionMillis.springDamping,
        stiffness = MotionMillis.springStiffness,
    )

    /** 卡片按下 / 松开的缩放值 */
    const val PRESSED_SCALE = 0.965f
}

/**
 * 卡片按下缩放：1 → 0.985 → 1，按下 120ms、松开 150ms，可中断。
 *
 * 用法：把返回的 Modifier 加到**可点击卡片根节点**上，配合 `interactionSource` 让点击与按压缩放
 * 使用同一个 source（不要把缩放加到会触发翻面的内层元素上）。
 */
@Composable
fun Modifier.cardPressScale(
    interactionSource: MutableInteractionSource,
    motionEnabled: Boolean = true,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) RecallMotion.PRESSED_SCALE else 1f,
        animationSpec = if (!motionEnabled) snap() else tween(
            durationMillis = if (pressed) MotionMillis.pressDown else MotionMillis.pressUp,
            easing = RecallMotion.Ease,
        ),
        label = "card press scale",
    )
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * 学习卡片层次（顶层卡 + 最多两张背景卡）。
 *
 * - 背景卡只表示「后面还有卡」：`remainingAfterCurrent > 0` 才绘制第一层，`> 1` 才绘制第二层；
 *   没有真实下一张时**不假装还有卡**。
 * - 横向拖动只改 `translationX` 与旋转（≤±10°），松手用弹簧回到 0；**不提交评分、不改变游标**。
 * - 背景卡与离场快照必须清空无障碍语义（`clearAndSetSemantics`），避免 TalkBack 读到装饰层。
 *
 * 外层必须给出有界高度（例如 `Modifier.weight(1f)`）；内部纵向滚动交给 `content`。
 */
@Composable
fun RecallMotionStack(
    presentationId: String,
    remainingAfterCurrent: Int,
    motionEnabled: Boolean,
    dragEnabled: Boolean,
    surface: Color,
    backSurface: Color,
    outline: Color,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    var dragging by remember(presentationId) { mutableStateOf(false) }
    var targetX by remember(presentationId) { mutableStateOf(0f) }

    LaunchedEffect(presentationId, motionEnabled, dragEnabled) {
        if (!motionEnabled || !dragEnabled) {
            dragging = false
            targetX = 0f
        }
    }

    val x by animateFloatAsState(
        targetValue = if (motionEnabled) targetX else 0f,
        animationSpec = if (!motionEnabled || dragging) snap() else RecallMotion.springSpec(),
        label = "recall drag spring return",
    )

    val density = LocalDensity.current
    val firstDrop = with(density) { RecallDimens.stackDropFirst.toPx() }
    val secondDrop = with(density) { RecallDimens.stackDropSecond.toPx() }
    val shape = RoundedCornerShape(RecallDimens.cardRadius)

    val dragModifier = if (motionEnabled && dragEnabled) {
        Modifier.pointerInput(presentationId) {
            detectHorizontalDragGestures(
                onDragStart = {
                    dragging = true
                    targetX = 0f
                },
                onHorizontalDrag = { change, dragAmount ->
                    change.consume()
                    val maxTravel = size.width.toFloat() * MotionMillis.dragMaxTravelRatio
                    targetX = (targetX + dragAmount).coerceIn(-maxTravel, maxTravel)
                },
                onDragEnd = {
                    dragging = false
                    targetX = 0f
                },
                onDragCancel = {
                    dragging = false
                    targetX = 0f
                },
            )
        }
    } else {
        Modifier
    }

    Box(
        modifier.padding(
            bottom = if (remainingAfterCurrent > 0) RecallDimens.spacing16 else 0.dp,
        ),
    ) {
        if (remainingAfterCurrent > 1) {
            Box(
                Modifier.matchParentSize()
                    .graphicsLayer {
                        val p = (abs(x) / size.width.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        translationY = secondDrop * (1f - p * 0.35f)
                        scaleX = RecallDimens.stackScaleSecond + p * 0.02f
                        scaleY = scaleX
                    }
                    .clip(shape)
                    .background(backSurface)
                    .border(RecallDimens.borderWidth, outline, shape)
                    .clearAndSetSemantics {},
            )
        }
        if (remainingAfterCurrent > 0) {
            Box(
                Modifier.matchParentSize()
                    .graphicsLayer {
                        val p = (abs(x) / size.width.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        translationY = firstDrop * (1f - p * 0.5f)
                        scaleX = RecallDimens.stackScaleFirst + p * 0.02f
                        scaleY = scaleX
                    }
                    .clip(shape)
                    .background(surface)
                    .border(RecallDimens.borderWidth, outline, shape)
                    .clearAndSetSemantics {},
            )
        }
        Box(
            Modifier.fillMaxSize()
                .then(dragModifier)
                .graphicsLayer {
                    translationX = x * .82f
                    cameraDistance = 18.dp.toPx()
                    rotationY = (x / size.width.coerceAtLeast(1f) * 20f).coerceIn(-12f, 12f)
                    rotationZ = (x / size.width.coerceAtLeast(1f) * 16f)
                        .coerceIn(-MotionMillis.dragMaxRotation, MotionMillis.dragMaxRotation)
                }
                .shadow(
                    elevation = if (darkTheme) 0.dp else RecallDimens.cardShadowLight,
                    shape = shape,
                    clip = false,
                )
                .clip(shape)
                .background(surface)
                .background(Brush.verticalGradient(listOf(surface, backSurface.copy(alpha = .62f), surface)))
                .border(RecallDimens.borderWidth, outline, shape)
                .padding(RecallDimens.spacing24),
            content = content,
        )
    }
}

/**
 * 正面 → 背面的内容过渡：词形上移约 8dp，答案从下方约 12dp 渐显并自然扩展。
 *
 * 只有在**权威状态已揭晓**时才渲染 [answer] 的内容；新卡或撤销把答案收回去时立即移除内容
 * （敏感文字不做淡出动画），避免答案在无障碍树或视觉上残留。
 */
@Composable
fun RecallRevealContent(
    revealed: Boolean,
    motionEnabled: Boolean,
    modifier: Modifier = Modifier,
    prompt: @Composable ColumnScope.() -> Unit,
    answer: @Composable ColumnScope.() -> Unit,
) {
    val twelvePx = with(LocalDensity.current) { RecallDimens.spacing12.toPx() }
    val eightPx = with(LocalDensity.current) { RecallDimens.spacing8.toPx() }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            modifier = Modifier.graphicsLayer {
                translationY = if (revealed) -eightPx else 0f
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            content = prompt,
        )
        if (revealed) {
            if (motionEnabled) {
                val visible = remember { MutableTransitionState(false).apply { targetState = true } }
                AnimatedVisibility(
                    visibleState = visible,
                    enter = expandVertically(
                        animationSpec = tween(MotionMillis.reveal, easing = RecallMotion.RevealEase),
                    ) +
                        fadeIn(animationSpec = tween(300)) +
                        slideInVertically(
                            animationSpec = tween(MotionMillis.reveal, easing = RecallMotion.RevealEase),
                        ) { twelvePx.toInt() },
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, content = answer)
                }
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally, content = answer)
            }
        }
    }
}

/**
 * 进度条：只把**真实进度**推进到新值（400–550ms）。
 *
 * 父级负责挂语义（"第 n 张 / 总数"），这里不造进度、不做循环动画。
 */
@Composable
fun RecallMotionProgress(
    actualFraction: Float,
    track: Color,
    fill: Color,
    motionEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val target = if (actualFraction.isFinite()) actualFraction.coerceIn(0f, 1f) else 0f
    val progress by animateFloatAsState(
        targetValue = target,
        animationSpec = if (motionEnabled) {
            tween(MotionMillis.progress, easing = RecallMotion.Ease)
        } else {
            snap()
        },
        label = "recall progress",
    )
    val shape = RoundedCornerShape(RecallDimens.progressBarHeight)
    Box(
        modifier
            .fillMaxWidth()
            .height(RecallDimens.progressBarHeight)
            .clip(shape)
            .background(track),
    ) {
        Box(
            Modifier
                .fillMaxWidth(progress)
                .height(RecallDimens.progressBarHeight)
                .clip(shape)
                .background(Brush.horizontalGradient(listOf(fill.copy(alpha = .68f), fill))),
        )
    }
}

/**
 * 评分成功后的离场位移（相对卡宽的比例与旋转角）。
 *
 * 调用方**只能**在事务确认成功后使用：先冻结当前展示快照，再让它按这个规格离场，
 * 期间对旧快照调用 `clearAndSetSemantics {}` 并禁用交互。
 */
object CardExit {
    /** Again 向左，其余向右 */
    fun translationRatio(ratingIsAgain: Boolean): Float =
        if (ratingIsAgain) -MotionMillis.exitDistanceRatio else MotionMillis.exitDistanceRatio

    /** 离场旋转（Again 逆时针） */
    fun rotationDegrees(ratingIsAgain: Boolean): Float =
        if (ratingIsAgain) -MotionMillis.exitRotation else MotionMillis.exitRotation
}
