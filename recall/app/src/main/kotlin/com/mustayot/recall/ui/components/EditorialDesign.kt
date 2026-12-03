package com.mustayot.recall.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.mustayot.recall.R
import androidx.compose.ui.unit.dp
import com.mustayot.recall.ui.theme.LocalReduceMotion
import com.mustayot.recall.ui.theme.MotionMillis

/** The visual motifs are purely decorative; none encode a word's answer or study state. */
enum class RecallMotif(val back: Int, val front: Int, val spark: Int) {
    MEMORY(R.drawable.motion_memory_back, R.drawable.motion_memory_front, R.drawable.motion_memory_spark),
    LIBRARY(R.drawable.motion_library_back, R.drawable.motion_library_front, R.drawable.motion_library_spark),
    BOOK(R.drawable.motion_book_back, R.drawable.motion_book_front, R.drawable.motion_book_spark),
    BOOKMARK(R.drawable.motion_bookmark_back, R.drawable.motion_bookmark_front, R.drawable.motion_bookmark_spark),
    LAYERS(R.drawable.motion_layers_back, R.drawable.motion_layers_front, R.drawable.motion_layers_spark),
    STATS(R.drawable.motion_stats_back, R.drawable.motion_stats_front, R.drawable.motion_stats_spark),
    SETTINGS(R.drawable.motion_settings_back, R.drawable.motion_settings_front, R.drawable.motion_settings_spark),
    COMPLETE(R.drawable.motion_complete_back, R.drawable.motion_complete_front, R.drawable.motion_complete_spark);
}

/** Decorative motion settles after entry; recycled list rows draw directly at rest. */
@Composable
fun RecallMotionMark(
    modifier: Modifier = Modifier,
    motif: RecallMotif = RecallMotif.MEMORY,
    animateEntrance: Boolean = true,
) {
    val arrival = rememberEditorialArrival(animateEntrance, motif)
    val mark = modifier.clearAndSetSemantics {}
    Box(if (arrival == null) mark else mark.graphicsLayer {
        val progress = arrival.value
        alpha = progress
        scaleX = .90f + .10f * progress
        scaleY = scaleX
        translationY = (1f - progress) * 5.dp.toPx()
    }) {
        Image(painterResource(motif.back), null, Modifier.matchParentSize(), contentScale = ContentScale.Fit)
        Image(painterResource(motif.front), null, Modifier.matchParentSize(), contentScale = ContentScale.Fit)
        Image(painterResource(motif.spark), null, Modifier.matchParentSize(), alpha = .85f, contentScale = ContentScale.Fit)
    }
}

/** The home emblem breathes independently after the header enters. */
@Composable
fun RecallHeroEmblem(modifier: Modifier = Modifier) {
    Image(
        painterResource(R.drawable.recall_hero_emblem),
        contentDescription = null,
        modifier = modifier.editorialBreathing(),
        contentScale = ContentScale.Fit,
    )
}

@Composable
internal fun Modifier.editorialBreathing(): Modifier {
    if (LocalReduceMotion.current) return this
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (lifecycleState != Lifecycle.State.RESUMED) return this

    val progress by rememberInfiniteTransition(label = "header breathing").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "header breathing progress",
    )
    return graphicsLayer {
        val breath = progress
        scaleX = 1f + .025f * breath
        scaleY = scaleX
        translationY = -3.dp.toPx() * breath
    }
}

@Composable
internal fun rememberEditorialArrival(
    animate: Boolean = true,
    key: Any = Unit,
    delayMillis: Int = 0,
): Animatable<Float, AnimationVector1D>? {
    if (!animate || LocalReduceMotion.current) return null
    var settled by rememberSaveable(key) { mutableStateOf(false) }
    if (settled) return null
    val arrival = remember(key) { Animatable(0f) }
    LaunchedEffect(arrival) {
        arrival.animateTo(1f, tween(MotionMillis.cardEnter, delayMillis, easing = RecallMotion.Ease))
        settled = true
    }
    return arrival
}

/** One-shot editorial entrance. Never gates user events. */
@Composable
fun EditorialEntrance(modifier: Modifier = Modifier, delayMillis: Int = 0, content: @Composable BoxScope.() -> Unit) {
    val progress = rememberEditorialArrival(delayMillis = delayMillis)
    Box(
        modifier = if (progress == null) modifier else modifier.graphicsLayer {
            alpha = progress.value
            translationY = (1f - progress.value) * 14.dp.toPx()
        },
        content = content,
    )
}
