package org.stem.wallet

import android.animation.ValueAnimator
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private class ReviewBackMotion {
    val offset = Animatable(0f)
    var recovery: Job? = null
}

@Composable
internal fun rememberReviewBackMotion(plan: Plan, enabled: Boolean, onBack: () -> Unit): Modifier {
    val motion = remember(plan) { ReviewBackMotion() }
    val activeMotion by rememberUpdatedState(motion)
    val canLeave by rememberUpdatedState(enabled)
    val animate = LocalWalletMotionEnabled.current
    val animateBack by rememberUpdatedState(animate)
    val leave by rememberUpdatedState(onBack)
    val scope = rememberCoroutineScope()
    LaunchedEffect(motion, animate, enabled) {
        if (!animate || !enabled) {
            motion.recovery?.cancel()
            motion.offset.snapTo(0f)
        }
    }
    PredictiveBackHandler(enabled = enabled) { events ->
        motion.recovery?.cancel()
        try {
            var track = true
            events.collect { event ->
                track = track && animateBack && ValueAnimator.areAnimatorsEnabled()
                if (canLeave && motion === activeMotion && track) {
                    val edge = if (event.swipeEdge == BackEventCompat.EDGE_LEFT) 1f else -1f
                    motion.offset.snapTo(edge * event.progress.coerceIn(0f, 1f))
                }
            }
            motion.offset.snapTo(0f)
            if (canLeave && motion === activeMotion) leave()
        } catch (cancelled: CancellationException) {
            if (motion === activeMotion && motion.offset.value != 0f) {
                motion.recovery = scope.launch {
                    if (animateBack && ValueAnimator.areAnimatorsEnabled()) motion.offset.animateTo(0f, tween(160))
                    else motion.offset.snapTo(0f)
                }
            }
            throw cancelled
        }
    }
    return if (animate && enabled) Modifier.graphicsLayer { translationX = 22.dp.toPx() * motion.offset.value } else Modifier
}
