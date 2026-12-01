package org.stem.wallet

import androidx.compose.animation.animateColor
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun WalletPrimaryButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, icon: Int? = null, trailingIcon: Int? = null) {
    WalletAction(ButtonFace.PRIMARY, onClick, modifier, enabled, icon = icon, primaryLabel = label,
        trailingIcon = trailingIcon) {}
}

@Composable
internal fun WalletDestructiveButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    icon: Int? = null, content: @Composable RowScope.() -> Unit) {
    WalletAction(ButtonFace.DESTRUCTIVE, onClick, modifier, enabled, icon = icon, content = content)
}

@Composable
internal fun WalletSecondaryButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    icon: Int? = null, content: @Composable RowScope.() -> Unit) {
    WalletAction(ButtonFace.SECONDARY, onClick, modifier, enabled, icon = icon, content = content)
}

@Composable
internal fun WalletTextButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 10.dp, vertical = 8.dp), icon: Int? = null,
    content: @Composable RowScope.() -> Unit) {
    WalletAction(ButtonFace.TEXT, onClick, modifier, enabled, contentPadding, icon, content = content)
}

@Composable
internal fun WalletReceiptLink(label: String, enabled: Boolean = true, primary: Boolean = false, open: () -> Unit) {
    if (primary) WalletPrimaryButton(label, open, Modifier.fillMaxWidth(), enabled,
        trailingIcon = R.drawable.stemkey_ic_caret_right)
    else WalletSecondaryButton(open, Modifier.fillMaxWidth(), enabled) {
        Text(label, Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        WalletGlyph(R.drawable.stemkey_ic_caret_right, 16.dp)
    }
}

@Composable
internal fun WalletDropdownButton(label: String, actionLabel: String, onClick: () -> Unit) {
    WalletTextButton(onClick, Modifier.semantics { this.onClick(label = actionLabel, action = null) }) {
        Text(label, Modifier.weight(1f, fill = false), maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(6.dp))
        WalletGlyph(R.drawable.stemkey_ic_caret_down, 16.dp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WalletIconButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    content: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val animate = LocalWalletMotionEnabled.current
    val state = buttonState(interactions, enabled)
    val transition = updateTransition(state, label = "Wallet icon button")
    val ink = if (state == ButtonState.PRESSED || state == ButtonState.HOVERED) scheme.primary else scheme.onSurfaceVariant
    val animatedFill by transition.animateColor(transitionSpec = { buttonAnimation(animate) }, label = "Icon button fill") {
        when (it) {
            ButtonState.PRESSED -> scheme.primaryContainer
            ButtonState.HOVERED -> scheme.surfaceVariant
            else -> Color.Transparent
        }
    }
    val fill = if (state == ButtonState.PRESSED) scheme.primaryContainer else animatedFill
    val dark = LocalDarkWallet.current
    val target = modifier.sizeIn(minWidth = ControlHeight, minHeight = ControlHeight)
        .walletButtonFace(fill, radius = 7.dp, verticalInset = 4.dp, horizontalInset = 4.dp)
        .walletButtonFocus(interactions, enabled, dark, faceInset = 4.dp)
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        IconButton(onClick, target, enabled,
            shape = RoundedCornerShape(7.dp), interactionSource = interactions,
            colors = IconButtonDefaults.iconButtonColors(containerColor = Color.Transparent, contentColor = ink,
                disabledContentColor = disabledButtonInk(dark)), content = content)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WalletFilterChip(selected: Boolean, onClick: () -> Unit, label: @Composable () -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true, selectedInk: Color = Color.Unspecified, compact: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val animate = LocalWalletMotionEnabled.current
    val state = buttonState(interactions, enabled)
    val transition = updateTransition(state, label = "Wallet filter chip")
    val ink = if (selectedInk == Color.Unspecified) scheme.primary else selectedInk
    val resting = scheme.surfaceVariant
    val selection = if (selectedInk == Color.Unspecified) scheme.primaryContainer
        else lerp(scheme.surface, selectedInk, .18f)
    val base = if (selected) selection else resting
    val down = lerp(base, if (selected) ink else scheme.onSurfaceVariant, .18f)
    val animatedFill by transition.animateColor(transitionSpec = { buttonAnimation(animate) }, label = "Chip fill") {
        when (it) {
            ButtonState.PRESSED -> down
            ButtonState.HOVERED -> lerp(base, if (selected) ink else scheme.onSurfaceVariant, .07f)
            else -> base
        }
    }
    val fill = if (state == ButtonState.PRESSED) down else animatedFill
    val target = if (compact) modifier.sizeIn(minWidth = ControlHeight) else modifier.sizeIn(minHeight = ControlHeight, minWidth = ControlHeight)
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        FilterChip(selected, onClick, label, target
            .walletButtonFocus(interactions, enabled, LocalDarkWallet.current), enabled = enabled, shape = RoundedCornerShape(8.dp),
            border = null, interactionSource = interactions,
            colors = FilterChipDefaults.filterChipColors(containerColor = fill, selectedContainerColor = fill,
                selectedLabelColor = ink, labelColor = scheme.onSurfaceVariant))
    }
}

@Composable
internal fun WalletActionPair(firstLabel: String, secondLabel: String, modifier: Modifier = Modifier, withIcons: Boolean = false,
    first: @Composable (Modifier) -> Unit, second: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val gap = 8.dp
        val labelStyle = MaterialTheme.typography.labelLarge
        val measurer = rememberTextMeasurer()
        val padding = if (withIcons) 56.dp else 28.dp
        val labelSpace = with(LocalDensity.current) { ((maxWidth - gap) / 2 - padding).toPx() }
        val fits = listOf(firstLabel, secondLabel).all {
            measurer.measure(AnnotatedString(it), labelStyle, maxLines = 1, softWrap = false).size.width <= labelSpace
        }
        if (fits) {
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                first(Modifier.weight(1f))
                second(Modifier.weight(1f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                first(Modifier.fillMaxWidth())
                second(Modifier.fillMaxWidth())
            }
        }
    }
}

private enum class ButtonFace { PRIMARY, SECONDARY, TEXT, DESTRUCTIVE }
private enum class ButtonState { RESTING, HOVERED, PRESSED, DISABLED }

private val ButtonHoverEasing = CubicBezierEasing(.2f, 0f, 0f, 1f)
private val ButtonRadius = 8.dp
private val ButtonInset = 14.dp
private val ButtonIconSize = 20.dp
private val ButtonIconGap = 8.dp

@Composable
private fun buttonState(interactions: MutableInteractionSource, enabled: Boolean): ButtonState {
    val pressed by interactions.collectIsPressedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    return when {
        !enabled -> ButtonState.DISABLED
        pressed -> ButtonState.PRESSED
        hovered -> ButtonState.HOVERED
        else -> ButtonState.RESTING
    }
}

private fun <T> Transition.Segment<ButtonState>.buttonAnimation(animate: Boolean): FiniteAnimationSpec<T> = when {
    !animate || targetState == ButtonState.PRESSED ||
        targetState == ButtonState.DISABLED || initialState == ButtonState.DISABLED -> snap()
    initialState == ButtonState.PRESSED -> tween(durationMillis = 130, easing = WalletMotion.settle)
    else -> tween(durationMillis = 100, easing = ButtonHoverEasing)
}

private fun disabledButtonInk(dark: Boolean) = if (dark) Color(0xFFA4B4C7) else Color(0xFF51667F)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WalletAction(
    face: ButtonFace,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    contentPadding: PaddingValues = PaddingValues(horizontal = ButtonInset, vertical = 8.dp),
    icon: Int? = null,
    primaryLabel: String? = null,
    trailingIcon: Int? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val dark = LocalDarkWallet.current
    val scheme = MaterialTheme.colorScheme
    val animate = LocalWalletMotionEnabled.current
    val interactions = remember { MutableInteractionSource() }
    val state = buttonState(interactions, enabled)
    val transition = updateTransition(state, label = "Wallet action")
    val fill = when (face) {
        ButtonFace.PRIMARY -> scheme.secondary
        ButtonFace.SECONDARY -> if (dark) Color(0xFF1E2D40) else Color(0xFFE8EFF9)
        ButtonFace.TEXT -> Color.Transparent
        ButtonFace.DESTRUCTIVE -> scheme.error
    }
    val ink = when (face) {
        ButtonFace.PRIMARY -> scheme.onSecondary
        ButtonFace.DESTRUCTIVE -> if (dark) scheme.onPrimary else scheme.onSecondary
        else -> scheme.primary
    }
    val hover = when (face) {
        ButtonFace.PRIMARY -> if (dark) Color(0xFFC2D6F8) else Color(0xFF1F407A)
        ButtonFace.SECONDARY -> if (dark) Color(0xFF263A53) else Color(0xFFE0EAF8)
        ButtonFace.TEXT -> scheme.surfaceVariant
        ButtonFace.DESTRUCTIVE -> if (dark) Color(0xFFFFBDC6) else Color(0xFF922E3E)
    }
    val down = when (face) {
        ButtonFace.PRIMARY -> if (dark) Color(0xFF96B7EE) else Color(0xFF193567)
        ButtonFace.SECONDARY -> if (dark) Color(0xFF2B415E) else Color(0xFFD8E5F7)
        ButtonFace.TEXT -> scheme.primaryContainer
        ButtonFace.DESTRUCTIVE -> if (dark) Color(0xFFF29BA8) else Color(0xFF812636)
    }
    val animatedFill by transition.animateColor(transitionSpec = { buttonAnimation(animate) }, label = "Action fill") {
        when (it) {
            ButtonState.PRESSED -> down
            ButtonState.HOVERED -> hover
            else -> fill
        }
    }
    val background = if (state == ButtonState.PRESSED) down else animatedFill
    val disabledFill = when (face) {
        ButtonFace.PRIMARY, ButtonFace.DESTRUCTIVE -> if (dark) Color(0xFF253243) else Color(0xFFE7EDF4)
        else -> Color.Transparent
    }
    val faceInset = when (face) {
        ButtonFace.SECONDARY -> 2.dp
        ButtonFace.TEXT -> 4.dp
        else -> 0.dp
    }
    val radius = if (face == ButtonFace.TEXT) 7.dp else ButtonRadius
    val drawsOwnFace = faceInset != 0.dp
    val colors = ButtonDefaults.buttonColors(containerColor = if (drawsOwnFace) Color.Transparent else background, contentColor = ink,
        disabledContainerColor = disabledFill, disabledContentColor = disabledButtonInk(dark))
    val shape = RoundedCornerShape(radius)
    val target = modifier.sizeIn(minWidth = ControlHeight, minHeight = ControlHeight)
        .then(if (drawsOwnFace) Modifier.walletButtonFace(if (enabled) background else disabledFill, radius, faceInset) else Modifier)
        .walletButtonFocus(interactions, enabled, dark, faceInset)
    val body: @Composable RowScope.() -> Unit = {
        if (primaryLabel != null) {
            PrimaryButtonContent(primaryLabel, icon, trailingIcon)
        } else {
            val faceHeight = when (face) {
                ButtonFace.SECONDARY -> 44.dp
                ButtonFace.DESTRUCTIVE -> ControlHeight
                else -> 40.dp
            }
            Row(Modifier.heightIn(min = faceHeight - 16.dp), verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    WalletGlyph(icon, ButtonIconSize)
                    Spacer(Modifier.width(ButtonIconGap))
                }
                content()
            }
        }
    }
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        when (face) {
            ButtonFace.PRIMARY, ButtonFace.DESTRUCTIVE -> Button(onClick, target, enabled, shape, colors,
                elevation = null, contentPadding = contentPadding,
                interactionSource = interactions, content = body)
            ButtonFace.SECONDARY -> FilledTonalButton(onClick, target, enabled, shape, colors,
                elevation = null, contentPadding = contentPadding, interactionSource = interactions, content = body)
            ButtonFace.TEXT -> TextButton(onClick, target, enabled, shape, colors,
                contentPadding = contentPadding, interactionSource = interactions, content = body)
        }
    }
}

@Composable
private fun PrimaryButtonContent(label: String, icon: Int?, trailingIcon: Int?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ButtonIconGap)) {
        if (icon != null) WalletGlyph(icon, ButtonIconSize)
        if (trailingIcon == null) Text(label, textAlign = TextAlign.Center)
        else {
            Text(label, Modifier.weight(1f))
            WalletGlyph(trailingIcon, 16.dp)
        }
    }
}

@Composable
private fun Modifier.walletButtonFocus(interactions: MutableInteractionSource, enabled: Boolean, dark: Boolean,
    faceInset: Dp = 0.dp): Modifier {
    val focused by interactions.collectIsFocusedAsState()
    val color = if (dark) Color(0xFFB6D0FA) else Color(0xFF315EA9)
    return drawWithContent {
        drawContent()
        if (enabled && focused) {
            val length = (size.width * .64f).coerceIn(24.dp.toPx(), 64.dp.toPx())
            drawRoundRect(color, Offset((size.width - length) / 2, size.height - faceInset.toPx() + 2.dp.toPx()),
                Size(length, 2.dp.toPx()), CornerRadius(1.dp.toPx()))
        }
    }
}

private fun Modifier.walletButtonFace(color: Color, radius: Dp, verticalInset: Dp, horizontalInset: Dp = 0.dp) = drawBehind {
    val x = horizontalInset.toPx().coerceAtMost(size.width / 2)
    val y = verticalInset.toPx().coerceAtMost(size.height / 2)
    drawRoundRect(color, Offset(x, y), Size(size.width - 2 * x, size.height - 2 * y), CornerRadius(radius.toPx()))
}
