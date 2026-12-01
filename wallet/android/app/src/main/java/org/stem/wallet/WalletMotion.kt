package org.stem.wallet

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal object WalletMotion {
    val settle = CubicBezierEasing(.16f, 1f, .3f, 1f)
    const val TabSelectMillis = 110
    const val PageMillis = 180
    const val DetailMillis = 130
    const val CapacityMillis = 220
}

internal val LocalWalletMotionEnabled = staticCompositionLocalOf { true }

internal class WalletDetailFocus {
    var opener by mutableStateOf<String?>(null)
}

private val LocalWalletDetailFocus = staticCompositionLocalOf<Pair<WalletDetailFocus, Boolean>?> { null }

@Composable
internal fun WalletDetailList(focus: WalletDetailFocus, detailOpen: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalWalletDetailFocus provides (focus to !detailOpen), content = content)
}

@Composable
internal fun Modifier.walletDetailLink(id: String, onClick: () -> Unit, role: Role? = Role.Button): Modifier {
    val (focus, canRestore) = LocalWalletDetailFocus.current ?: return clickable(role = role, onClick = onClick)
    val input = LocalInputModeManager.current
    val requester = remember(id) { FocusRequester() }
    var focused by remember(id) { mutableStateOf(false) }
    val restore = canRestore && focus.opener == id
    LaunchedEffect(restore) {
        if (restore) {
            if (input.inputMode == InputMode.Keyboard) requester.requestFocus()
            focus.opener = null
        }
    }
    return focusRequester(requester).onFocusChanged { focused = it.isFocused }.clickable(role = role) {
        focus.opener = id.takeIf { focused && input.inputMode == InputMode.Keyboard }
        onClick()
    }
}

@Composable
internal fun walletMotionEnabled(): Boolean {
    val resolver = LocalContext.current.contentResolver
    val setting = Settings.Global.ANIMATOR_DURATION_SCALE
    fun readEnabled() = Settings.Global.getFloat(resolver, setting,
        if (ValueAnimator.areAnimatorsEnabled()) 1f else 0f) > 0f
    var enabled by remember(resolver) { mutableStateOf(readEnabled()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                enabled = readEnabled()
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(setting), false, observer)
        enabled = readEnabled()
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return enabled
}

@Composable
internal fun walletTabIndicator(): State<Float> = walletEntranceProgress(Unit, WalletMotion.TabSelectMillis)

@Composable
internal fun walletCapacityReveal(): State<Float> = walletEntranceProgress(Unit, WalletMotion.CapacityMillis)

@Composable
internal fun Modifier.walletDetailEntrance(destination: Any?): Modifier {
    if (destination == null) return this
    val fraction = walletEntranceProgress(destination, WalletMotion.DetailMillis)
    return graphicsLayer { alpha = .92f + .08f * fraction.value }
}

@Composable
private fun walletEntranceProgress(destination: Any, duration: Int): State<Float> {
    val enabled = LocalWalletMotionEnabled.current
    val progress = remember(destination) { Animatable(if (enabled) 0f else 1f) }
    LaunchedEffect(progress, enabled) {
        if (enabled) progress.animateTo(1f, tween(duration, easing = WalletMotion.settle))
        else progress.snapTo(1f)
    }
    return if (enabled) progress.asState() else remember { mutableStateOf(1f) }
}

/** Draw only the live destination. A null key settles the layer immediately. */
@Composable
internal fun Modifier.walletPageEntrance(destination: Any?): Modifier {
    val animate = LocalWalletMotionEnabled.current
    val progress = remember { Animatable(1f) }
    var previous by remember { mutableStateOf(destination) }
    LaunchedEffect(destination, animate) {
        if (!animate || destination == null || previous == destination) {
            progress.snapTo(1f)
            previous = destination
        } else {
            progress.snapTo(0f)
            previous = destination
            progress.animateTo(1f, tween(WalletMotion.PageMillis, easing = WalletMotion.settle))
        }
    }
    if (!animate || destination == null) return this
    return graphicsLayer {
        val fraction = if (previous == destination) progress.value else 0f
        alpha = .9f + .1f * fraction
        translationY = 6.dp.toPx() * (1f - fraction)
    }
}
