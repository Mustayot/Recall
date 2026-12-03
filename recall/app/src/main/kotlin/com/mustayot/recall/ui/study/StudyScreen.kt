package com.mustayot.recall.ui.study

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import com.mustayot.recall.ui.components.RecallMotionMark
import com.mustayot.recall.ui.components.RecallMotif
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mustayot.recall.AppContainer
import com.mustayot.recall.core.domain.CardDirection
import com.mustayot.recall.core.domain.SourceRef
import com.mustayot.recall.core.domain.StudyMode
import com.mustayot.recall.core.fsrs.Rating
import com.mustayot.recall.data.CardContent
import com.mustayot.recall.AudioFeatureGate
import com.mustayot.recall.data.Presentation
import com.mustayot.recall.ui.common.BodyLine
import com.mustayot.recall.ui.common.HintLine
import com.mustayot.recall.ui.common.SectionLabel
import com.mustayot.recall.ui.common.abbreviatePos
import com.mustayot.recall.ui.common.labelZh
import androidx.compose.ui.text.style.TextOverflow
import com.mustayot.recall.ui.components.CardExit
import com.mustayot.recall.ui.components.EmptyState
import com.mustayot.recall.ui.components.LoadingIndicator
import com.mustayot.recall.ui.components.PrimaryButton
import com.mustayot.recall.ui.components.RecallMotion
import com.mustayot.recall.ui.components.RecallMotionProgress
import com.mustayot.recall.ui.components.RecallMotionStack
import com.mustayot.recall.ui.components.RecallScore
import com.mustayot.recall.ui.components.RecallTopBar
import com.mustayot.recall.ui.components.ScoreBar
import com.mustayot.recall.ui.components.SecondaryButton
import com.mustayot.recall.ui.components.TopBarTextAction
import com.mustayot.recall.ui.components.WordText
import com.mustayot.recall.ui.theme.LocalRecallColors
import com.mustayot.recall.ui.theme.LocalRecallTypographyTokens
import com.mustayot.recall.ui.theme.MotionMillis
import com.mustayot.recall.ui.theme.RecallDimens
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * 学习页（V1.1 契约 §4 / §5）。
 *
 * 结构：顶栏（退出 / 真实进度 / 撤销）→ 4dp 真实进度 → 有界卡片区（叠卡层次、横拖只做视觉回弹）
 * → 固定底部操作区（正面只有「显示答案」；背面是四档显式评分 + 真实预计间隔）。
 *
 * 铁律：
 *  - 四档**显式**评分，横拖只做视觉反馈并回弹，不映射任何档位；
 *  - 离场动画只在**评分事务确认成功**之后启动（`state.exit` 由 ViewModel 在成功分支创建）；
 *  - 离场期间只渲染旧卡的只读快照并清空语义，新卡正文不提前渲染；
 *  - 听音卡没成功播放过不可评分；三个方向的正面都不显示拼写/音标/中文答案；
 *  - 系统动画缩放为 0 时全部瞬切，业务与无障碍不受影响。
 */
@Composable
fun StudyScreen(
    container: AppContainer,
    mode: StudyMode,
    deckIds: Set<String>,
    resume: Boolean,
    onExit: () -> Unit,
) {
    val viewModel: StudyViewModel = viewModel(factory = StudyViewModel.factory(container))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val motionEnabled = !com.mustayot.recall.ui.theme.LocalReduceMotion.current
    val darkTheme = colors.background.luminance() < 0.5f

    LaunchedEffect(mode, deckIds, resume) {
        viewModel.startIfNeeded(mode, deckIds, resume)
    }

    // 活跃学习时长：进页面开始计时，离开（后台或退出）累加；后台时间不计。
    LifecycleStartEffect(viewModel) {
        viewModel.onScreenStart()
        onStopOrDispose { viewModel.onScreenStop() }
    }
    val exitStudy = {
        viewModel.exit()
        onExit()
    }
    BackHandler(onBack = exitStudy)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // 固定评分按钮仍可触达，较长的提示随答案一起滚动。
        val guidanceInCard = maxHeight < 440.dp ||
            (maxHeight < 700.dp && LocalDensity.current.fontScale >= 1.5f)
        Column(modifier = Modifier.fillMaxSize()) {
            RecallTopBar(
                title = if (state.finished) "学习完成" else "学习",
                onBack = exitStudy,
                backLabel = "退出学习",
                actions = {
                    if (state.mode == StudyMode.FORMAL) {
                        TopBarTextAction(
                            text = "撤销",
                            onClick = viewModel::undo,
                            enabled = !state.busy && !state.finished && state.exit == null,
                        )
                    }
                },
            )

            if (!state.finished) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = RecallDimens.pageHorizontal, vertical = RecallDimens.spacing8),
                    verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4),
                ) {
                    RecallMotionProgress(
                        actualFraction = state.progressFraction,
                        track = colors.brandContainer,
                        fill = colors.brandPrimary,
                        motionEnabled = motionEnabled,
                        modifier = Modifier.semantics {
                            contentDescription = "学习进度 ${state.progressText}"
                        },
                    )
                    Text(
                        text = "第 ${(state.cursor + 1).coerceAtMost(state.queueSize)} 张 · 共 ${state.queueSize} 张",
                        color = colors.onSurfaceSecondary,
                        style = typography.caption,
                        modifier = Modifier.semantics {
                            contentDescription = "第 ${state.progressText} 张"
                        },
                    )
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = RecallDimens.pageHorizontal, vertical = RecallDimens.spacing8),
            ) {
                val presentation = state.presentation
                when {
                    state.loading -> LoadingIndicator(text = "正在准备队列…")

                    state.error != null -> EmptyState(
                        title = "无法开始学习",
                        description = state.error,
                        actionLabel = "返回",
                        onAction = exitStudy,
                    )

                    // 离场：只渲染旧卡的只读快照，绝不渲染新卡正文。
                    state.exit != null -> ExitCard(
                        exit = state.exit!!,
                        epoch = state.epoch,
                        motionEnabled = motionEnabled,
                        darkTheme = darkTheme,
                        onFinished = viewModel::onCardExitFinished,
                    )

                    state.finished -> CompletionView(
                        detail = state.finishedDetail,
                        motionEnabled = motionEnabled,
                        onExit = exitStudy,
                    )

                    presentation != null -> CardArea(
                        state = state,
                        presentation = presentation,
                        motionEnabled = motionEnabled,
                        darkTheme = darkTheme,
                        guidanceInCard = guidanceInCard,
                        onReveal = viewModel::reveal,
                        onPlay = viewModel::playAudio,
                    )
                }
            }

            if (state.lastError != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = RecallDimens.pageHorizontal, vertical = RecallDimens.spacing4)
                        .clickable(role = Role.Button) { viewModel.consumeLastError() },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = state.lastError!!,
                        color = colors.scores.again,
                        style = typography.caption,
                        modifier = Modifier.semantics { contentDescription = "提示：${state.lastError}" },
                    )
                }
            }

            // 底部固定操作区：不随卡片正文滚动，安全区常驻。
            if (!state.loading && state.error == null && !state.finished && state.exit == null &&
                state.presentation != null
            ) {
                BottomActions(
                    state = state,
                    presentation = state.presentation!!,
                    onReveal = viewModel::reveal,
                    onRate = { score -> viewModel.rate(score.toRating()) },
                    onSkip = viewModel::skipCard,
                    guidanceInCard = guidanceInCard,
                )
            }
        }
    }
}

private fun RecallScore.toRating(): Rating = when (this) {
    RecallScore.AGAIN -> Rating.AGAIN
    RecallScore.HARD -> Rating.HARD
    RecallScore.GOOD -> Rating.GOOD
    RecallScore.EASY -> Rating.EASY
}

/** 卡片区：叠卡层次 + 入场动画（只有评分成功后前进才播，撤销/跳过/刷新一律瞬切）。 */
@Composable
private fun CardArea(
    state: StudyUiState,
    presentation: Presentation,
    motionEnabled: Boolean,
    darkTheme: Boolean,
    guidanceInCard: Boolean,
    onReveal: () -> Unit,
    onPlay: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val animate = state.animateEnter && motionEnabled
    val shift = remember(state.switchToken) { Animatable(if (animate) 1f else 0f) }
    val scale = remember(state.switchToken) { Animatable(if (animate) 0.95f else 1f) }
    val alpha = remember(state.switchToken) { Animatable(if (animate) 0f else 1f) }

    LaunchedEffect(state.switchToken, motionEnabled) {
        if (!animate) {
            shift.snapTo(0f)
            scale.snapTo(1f)
            alpha.snapTo(1f)
            return@LaunchedEffect
        }
        coroutineScope {
            launch { shift.animateTo(0f, tween(MotionMillis.cardEnter, easing = RecallMotion.Ease)) }
            launch { scale.animateTo(1f, tween(MotionMillis.cardEnter, easing = RecallMotion.Ease)) }
            launch { alpha.animateTo(1f, tween(MotionMillis.cardEnter, easing = RecallMotion.Ease)) }
        }
    }

    val remaining = (state.queueSize - state.cursor - 1).coerceAtLeast(0)
    val focusRequester = remember { FocusRequester() }

    // 新卡进入后把焦点交给卡片区，TalkBack 会从新卡开始读（旧卡已清空语义）。
    LaunchedEffect(state.switchToken, motionEnabled) {
        runCatching { focusRequester.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                translationY = (shift.value * 24f).dp.toPx()
                rotationZ = shift.value * 2.5f
                scaleX = scale.value
                scaleY = scale.value
                this.alpha = alpha.value
            }
            .focusRequester(focusRequester)
            .focusable()
            .semantics {
                contentDescription = "第 ${(state.cursor + 1).coerceAtMost(state.queueSize)} 张，" +
                    "共 ${state.queueSize} 张"
            },
    ) {
        key(presentation.presentationId) {
            RecallMotionStack(
                presentationId = presentation.presentationId,
                remainingAfterCurrent = remaining,
                motionEnabled = motionEnabled,
                // 横拖只做「实体感」；不映射任何评分档位（契约禁止滑动评分）。
                dragEnabled = true,
                surface = colors.surface,
                backSurface = colors.brandContainer,
                outline = colors.outline,
                darkTheme = darkTheme,
                modifier = Modifier.fillMaxSize(),
            ) {
                CardFace(
                    presentation = presentation,
                    state = state,
                    onReveal = onReveal,
                    onPlay = onPlay,
                    guidanceInCard = guidanceInCard,
                )
            }
        }
    }
}

/** 顶卡内容：正面（不泄答案）或背面（按原顺序渲染存在的数据，内部滚动）。 */
@Composable
internal fun CardFace(
    presentation: Presentation,
    state: StudyUiState,
    onReveal: () -> Unit,
    onPlay: () -> Unit,
    guidanceInCard: Boolean = false,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val scroll = rememberScrollState()
    val motion = !com.mustayot.recall.ui.theme.LocalReduceMotion.current
    val reveal = remember(presentation.presentationId, state.revealed) { Animatable(if (motion && state.revealed) 0f else 1f) }
    LaunchedEffect(state.revealed, motion) {
        scroll.scrollTo(0)
        if (motion && state.revealed) reveal.animateTo(1f, tween(MotionMillis.reveal, easing = RecallMotion.RevealEase))
        else reveal.snapTo(1f)
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
    val cardHeight = maxHeight
    Column(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                cameraDistance = 24.dp.toPx()
                rotationY = if (state.revealed) -70f * (1f-reveal.value) else 0f
                alpha = if (state.revealed) reveal.value else 1f
                scaleX = .95f + .05f * reveal.value
                scaleY = scaleX
            }
            .verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
    ) {
        // 角标：方向标签，不携带任何答案信息。
        if (!state.revealed || !guidanceInCard) DirectionBadge(direction = presentation.direction)

        if (!state.revealed) {
            Box(Modifier.fillMaxWidth().heightIn(min = (cardHeight * .66f).coerceAtLeast(0.dp)), contentAlignment = Alignment.Center) {
              Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (cardHeight > 280.dp) RecallMotionMark(Modifier.size(96.dp), RecallMotif.MEMORY)
                FrontContent(
                presentation = presentation,
                audioState = state.audioState,
                audioAvailable = state.audioAvailable,
                audioReason = state.audioReason,
                audioPlaybackError = state.audioPlaybackError,
                audioNotice = state.audioNotice,
                audioSourceLabel = state.audioSourceLabel,
                onReveal = onReveal,
                onPlay = onPlay,
            )
                Text("轻触卡片，揭晓答案", color = colors.onSurfaceSecondary, style = typography.caption)
              }
            }
        } else {
            BackContent(
                presentation = presentation,
                sources = state.sources,
                audioAvailable = state.audioAvailable,
                audioReason = state.audioReason,
                audioPlaybackError = state.audioPlaybackError,
                audioNotice = state.audioNotice,
                audioSourceLabel = state.audioSourceLabel,
                audioState = state.audioState,
                onPlay = onPlay,
                meaningBeforeIpa = guidanceInCard,
            ) {
                if (guidanceInCard) {
                    DirectionBadge(direction = presentation.direction)
                    RatingGuidance(state, wrapIntervals = true)
                }
            }
        }
    }
    }
}

/**
 * 方向角标（英译中 / 中译英 / 听音辨义）。
 *
 * 与原型一致的「eyebrow」小字：辅助色 + 加宽字距；只表达卡片方向，不含任何答案信息。
 */
@Composable
private fun DirectionBadge(direction: CardDirection) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    Text(
        text = directionLabel(direction),
        color = colors.onSurfaceSecondary,
        style = typography.caption.copy(
            fontWeight = FontWeight.Medium,
            letterSpacing = 1.2.sp,
        ),
        modifier = Modifier.clip(RoundedCornerShape(50.dp)).background(colors.brandContainer)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics { contentDescription = "卡片方向：${directionLabel(direction)}" },
    )
}

/** 卡片方向的中文角标文案（不携带任何答案信息）。 */
private fun directionLabel(direction: CardDirection): String = when (direction) {
    CardDirection.EN_TO_ZH -> "英译中"
    CardDirection.ZH_TO_EN -> "中译英"
    CardDirection.AUDIO_TO_MEANING -> "听音辨义"
}

/**
 * 正面内容。
 *
 * - 英译中：只给词形与原协议允许的提示；
 * - 中译英：只给中文测试提示，**不显示英文拼写/IPA**；
 * - 听音：只有中央播放控件与状态，**不显示拼写、IPA、中文答案**。
 */
@Composable
private fun FrontContent(
    presentation: Presentation,
    audioState: AudioUiState,
    audioAvailable: Boolean,
    audioReason: String?,
    audioPlaybackError: String?,
    audioNotice: String?,
    audioSourceLabel: String,
    onReveal: () -> Unit,
    onPlay: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val content = presentation.content
    // 获取/播放中不接受重复点击（真正的单飞在发音域，这里只防抖动）。
    val audioBusy = audioState == AudioUiState.PLAYING

    Column(
        modifier = Modifier
            .fillMaxWidth()
            // 点击正面 = 原「显示答案」按钮，同一个 VM 事件；听音卡的播放控件自己消费点击，
            // 不会因为「点播放」而误翻面。
            .clickable(role = Role.Button, onClick = onReveal)
            .padding(vertical = RecallDimens.spacing24),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when (presentation.direction) {
            CardDirection.EN_TO_ZH -> {
                WordText(word = content.word, modifier = Modifier.fillMaxWidth())
                content.promptEnToZh?.let { prompt -> HintLine(text = "提示：$prompt") }
            }

            CardDirection.ZH_TO_EN -> {
                Text(
                    text = content.meaningZh,
                    color = colors.onSurface,
                    style = typography.meaningZh,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                content.promptZhToEn?.let { prompt -> HintLine(text = "提示：$prompt") }
                if (content.synonymNotes.isNotEmpty()) {
                    HintLine(text = "同义词提示：" + content.synonymNotes.joinToString("、") { it.term })
                }
            }

            CardDirection.AUDIO_TO_MEANING -> {
                // F1：尚未缓存但能自动获取的普通词也允许点击（异音同形词需要已确认读音的录音，不在此列）。
                val fetchable = content.pronunciationId != null &&
                    !content.requiresAuditedRecording && !audioAvailable
                Box(
                    modifier = Modifier
                        .size(RecallDimens.spacing32 * 3)
                        .background(
                            color = if (audioAvailable) colors.brandContainer else colors.surface,
                            shape = CircleShape,
                        )
                        .then(
                            if ((audioAvailable || fetchable) && !audioBusy) {
                                Modifier.clickable(role = Role.Button, onClick = onPlay)
                            } else {
                                Modifier
                            },
                        )
                        .semantics(mergeDescendants = true) {
                            contentDescription = when {
                                audioBusy -> "正在获取发音"
                                audioAvailable -> if (audioState == AudioUiState.FAILED) "播放失败，点击重试" else "播放发音"
                                fetchable -> "获取美式发音"
                                else -> "发音暂不可用"
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = when {
                            audioBusy -> "获取中…"
                            audioAvailable -> if (audioState == AudioUiState.FAILED) "重试播放" else "播放发音"
                            fetchable -> "获取发音"
                            else -> "发音不可用"
                        },
                        color = if (audioAvailable || fetchable) colors.accent else colors.onSurfaceSecondary,
                        style = typography.body.copy(fontWeight = FontWeight.SemiBold),
                        textAlign = TextAlign.Center,
                    )
                }
                if (audioAvailable) {
                    HintLine(text = "真人录音")
                } else if (fetchable) {
                    HintLine(text = "尚未缓存，点击自动获取美式音频")
                }
                if (audioState == AudioUiState.PLAYING) {
                    HintLine(text = "正在获取发音（缓存优先，缺缓存才联网获取）…")
                }
                if (audioNotice != null && audioState != AudioUiState.FAILED) {
                    HintLine(text = audioNotice)
                }
                if (audioState == AudioUiState.FAILED) {
                    HintLine(
                        text = "播放失败：${audioPlaybackError ?: "未知原因"}。这张卡不能评分，可以跳过。",
                    )
                } else if (!audioAvailable && !fetchable) {
                    HintLine(
                        text = "发音暂不可用。这张卡不能评分，可以跳过。",
                    )
                }
            }
        }
    }
}

/** 背面内容：只显示存在的数据，顺序固定；长内容在卡片内部滚动。 */
@Composable
private fun BackContent(
    presentation: Presentation,
    sources: List<SourceRef>,
    audioAvailable: Boolean,
    audioReason: String?,
    audioPlaybackError: String?,
    audioNotice: String?,
    audioSourceLabel: String,
    audioState: AudioUiState,
    onPlay: (() -> Unit)?,
    meaningBeforeIpa: Boolean = false,
    afterMeaning: @Composable () -> Unit = {},
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val content: CardContent = presentation.content
    val audioBusy = audioState == AudioUiState.PLAYING
    // F1：尚未缓存但能自动获取的普通词也允许点击。
    val fetchable = content.pronunciationId != null &&
        !content.requiresAuditedRecording && !audioAvailable

    Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing12)) {
        WordText(
            word = content.word,
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Start,
        )

        val ipa = content.ipaUs
        if (!meaningBeforeIpa && ipa != null) {
            // 发音功能暂停：只保留美式 IPA 音标，不显示扬声器/获取按钮/发音状态/核验状态/错误信息。
            Text(text = ipa, color = colors.onSurfaceSecondary, style = typography.ipa)
        }

        Text(
            text = abbreviatePos(content.pos.code) + " · " + content.meaningZh,
            color = colors.onSurface,
            style = typography.meaningZh,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (meaningBeforeIpa && ipa != null) {
            Text(text = ipa, color = colors.onSurfaceSecondary, style = typography.ipa)
        }
        afterMeaning()

        content.definitionEn?.let { LabeledBlock(label = "英文释义") { BodyLine(text = it) } }
        if (content.exampleEn != null || content.exampleZh != null) {
            LabeledBlock(label = "例句") {
                content.exampleEn?.let { BodyLine(text = it) }
                content.exampleZh?.let { HintLine(text = it) }
            }
        }
        if (content.collocations.isNotEmpty()) {
            LabeledBlock(label = "搭配") {
                content.collocations.forEach { BodyLine(text = "· $it") }
            }
        }
        if (content.synonymNotes.isNotEmpty()) {
            LabeledBlock(label = "近义辨析") {
                content.synonymNotes.forEach { note -> BodyLine(text = "${note.term}：${note.distinction}") }
            }
        }
        if (content.antonyms.isNotEmpty()) {
            LabeledBlock(label = "反义词") { BodyLine(text = content.antonyms.joinToString("、")) }
        }
        if (content.commonErrors.isNotEmpty()) {
            LabeledBlock(label = "常见错误") {
                content.commonErrors.forEach { BodyLine(text = "· $it") }
            }
        }
        content.register?.let { LabeledBlock(label = "语体") { BodyLine(text = it) } }
    }
}

@Composable
private fun LabeledBlock(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4)) {
        SectionLabel(text = label)
        content()
    }
}

/** 底部固定操作区：正面只有显示答案；背面是真实间隔 + 四档显式评分。 */
@Composable
internal fun BottomActions(
    state: StudyUiState,
    presentation: Presentation,
    onReveal: () -> Unit,
    onRate: (RecallScore) -> Unit,
    onSkip: () -> Unit,
    guidanceInCard: Boolean = false,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = RecallDimens.pageHorizontal, vertical = RecallDimens.spacing12),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing8),
    ) {
        if (!state.revealed) {
            PrimaryButton(
                text = "显示答案",
                onClick = onReveal,
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.busy,
                fillWidth = true,
            )
            if (presentation.direction == CardDirection.AUDIO_TO_MEANING) {
                HintLine(text = "听音卡要先点播放听发音，翻面后才能评分。")
                if (!state.audioAvailable) {
                    HintLine(
                        text = "发音暂不可用，" +
                            "这张卡不能评分。",
                    )
                }
                SecondaryButton(
                    text = "跳过本卡（不记分）",
                    onClick = onSkip,
                    enabled = !state.busy,
                    fillWidth = true,
                )
            }
        } else {
            if (!guidanceInCard) RatingGuidance(state)
            ScoreBar(onScore = onRate, enabled = state.canRate)
            if (presentation.direction == CardDirection.AUDIO_TO_MEANING && !state.audioPlayedOnce) {
                HintLine(
                    text = if (state.audioAvailable) {
                        "先播放一次发音才能评分。"
                    } else {
                        "发音暂不可用，" +
                            "这张卡不能评分。"
                    },
                )
            }
            if (AudioFeatureGate.pronunciationEnabled &&
                (state.promptBlockedCount > 0 || state.audioExcludedCount > 0)
            ) {
                HintLine(
                    text = buildString {
                        append("本次队列已排除 ")
                        append("${state.audioExcludedCount} 张发音不可用的听音卡")
                        if (state.promptBlockedCount > 0) {
                            append("、${state.promptBlockedCount} 张提示不合规的卡片")
                        }
                        append("。提示问题可在词库页「待修正提示」里修。")
                    },
                )
            }
        }
    }
}

@Composable
private fun RatingGuidance(state: StudyUiState, wrapIntervals: Boolean = false) {
    if (state.isPractice) {
        HintLine(text = "练习模式：评分只写入练习记录，不改变正式记忆进度与配额。")
    } else {
        IntervalHints(intervals = state.intervals, wrap = wrapIntervals)
    }
    HintLine(text = "先在心里回忆答案，再选择一档评分。")
}

/** 四档预计间隔：数值全部来自 FsrsScheduler 试算，不是演示数字。 */
@Composable
private fun IntervalHints(intervals: Map<Rating, String>, wrap: Boolean) {
    if (intervals.isEmpty()) return
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val ordered = listOf(
        Rating.AGAIN to "忘记",
        Rating.HARD to "困难",
        Rating.GOOD to "记得",
        Rating.EASY to "轻松",
    )
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val stacked = wrap || maxWidth < RecallDimens.scoreBarStackBreakpoint
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing4)) {
                Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                    ordered.take(2).forEach { (rating, label) ->
                        IntervalCell(
                            label, intervals[rating] ?: "—", colors.onSurfaceSecondary,
                            typography.caption, Modifier.weight(1f), maxLines = if (wrap) 2 else 1,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                    ordered.drop(2).forEach { (rating, label) ->
                        IntervalCell(
                            label, intervals[rating] ?: "—", colors.onSurfaceSecondary,
                            typography.caption, Modifier.weight(1f), maxLines = if (wrap) 2 else 1,
                        )
                    }
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(RecallDimens.spacing8)) {
                ordered.forEach { (rating, label) ->
                    IntervalCell(
                        label, intervals[rating] ?: "—", colors.onSurfaceSecondary,
                        typography.caption, Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun IntervalCell(
    label: String,
    interval: String,
    color: androidx.compose.ui.graphics.Color,
    style: androidx.compose.ui.text.TextStyle,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
) {
    Text(
        text = "$label $interval",
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = "$label 后 $interval" },
        color = color,
        style = style,
        textAlign = TextAlign.Center,
        maxLines = maxLines,
    )
}

/**
 * 离场快照：评分事务已成功后，把旧卡按契约规格送走（Again 向左、其余向右，±12°，1.1 倍卡宽）。
 *
 * 只读、无交互、语义被清空；动画结束后由页面通知 ViewModel 清空快照。
 * 系统动画关闭时直接结束，不阻塞业务。
 */
@Composable
private fun ExitCard(
    exit: CardExitState,
    epoch: Long,
    motionEnabled: Boolean,
    darkTheme: Boolean,
    onFinished: () -> Unit,
) {
    val colors = LocalRecallColors.current
    var widthPx by remember { mutableStateOf(0f) }
    val progress = remember(epoch, exit.snapshot.presentationId) { Animatable(0f) }

    LaunchedEffect(epoch, exit.snapshot.presentationId, motionEnabled) {
        if (!motionEnabled) {
            onFinished()
        } else {
            progress.animateTo(1f, tween(MotionMillis.cardExit, easing = RecallMotion.Ease))
            onFinished()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { widthPx = it.width.toFloat() }
            .graphicsLayer {
                translationX = CardExit.translationRatio(exit.ratingIsAgain) * widthPx * progress.value
                rotationZ = CardExit.rotationDegrees(exit.ratingIsAgain) * progress.value
                alpha = (1f - progress.value).coerceIn(0f, 1f)
                scaleX = 1f - .10f * progress.value
                scaleY = scaleX
                translationY = -28.dp.toPx() * progress.value
            }
            .clearAndSetSemantics {},
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .shadow(
                    elevation = if (darkTheme) 0.dp else RecallDimens.cardShadowLight,
                    shape = RoundedCornerShape(RecallDimens.cardRadius),
                    clip = false,
                )
                .clip(RoundedCornerShape(RecallDimens.cardRadius))
                .background(colors.surface)
                .border(
                    RecallDimens.borderWidth,
                    colors.outline,
                    RoundedCornerShape(RecallDimens.cardRadius),
                )
                .padding(RecallDimens.spacing24),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                BackContent(
                    presentation = exit.snapshot,
                    sources = exit.sources,
                    audioAvailable = exit.snapshot.audioAvailable,
                    audioReason = exit.snapshot.audioReason,
                    audioPlaybackError = null,
                    audioNotice = null,
                    audioSourceLabel = if (exit.snapshot.audioSourceKind == "tts") {
                        "语音合成（离线美式，非真人录音）"
                    } else {
                        "真人录音（美式）"
                    },
                    audioState = AudioUiState.IDLE,
                    // 离场快照不可交互。
                    onPlay = null,
                )
            }
        }
    }
}

/** 完成页：`Well done.` /「本轮完成」，只有真实结果，无庆祝特效。 */
@Composable
private fun CompletionView(
    detail: String?,
    motionEnabled: Boolean,
    onExit: () -> Unit,
) {
    val colors = LocalRecallColors.current
    val typography = LocalRecallTypographyTokens.current
    val alpha = remember { Animatable(if (motionEnabled) 0f else 1f) }

    LaunchedEffect(motionEnabled) {
        if (motionEnabled) {
            alpha.animateTo(1f, tween(MotionMillis.completion, easing = RecallMotion.Ease))
        } else {
            alpha.snapTo(1f)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { this.alpha = alpha.value; scaleX = .9f + .1f * alpha.value; scaleY = scaleX }
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(RecallDimens.spacing16),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(32.dp))
        RecallMotionMark(Modifier.size(148.dp), RecallMotif.COMPLETE)
        Text(
            text = "Well done.",
            color = colors.onSurface,
            style = typography.pageTitleEn,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = "本轮完成",
            color = colors.onSurfaceSecondary,
            style = typography.pageTitleZh,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        detail?.let {
            Text(
                text = it,
                color = colors.onSurfaceSecondary,
                style = typography.body,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        PrimaryButton(text = "回到首页", onClick = onExit, fillWidth = true)
    }
}

/**
 * 音标/发音核验状态（R1-A 第 4 节：来源核验、格式验证、人工审听是三种不同事实）。
 *
 * 自动核验**不允许**写成「已审听」：只有 humanAudited 才是人工审听。
 */
private fun verificationLabel(code: String?): String = when (code) {
    "audio_audited" -> "录音已人工审听"
    "source_checked" -> "来源与格式已自动核验，未做人工审听"
    "unverified" -> "音标与发音未核验"
    null -> "音标与发音来源未知"
    else -> "核验状态：$code"
}
