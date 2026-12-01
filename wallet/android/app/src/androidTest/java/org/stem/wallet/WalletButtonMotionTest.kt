package org.stem.wallet

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs

class WalletButtonMotionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val clicks = mutableIntStateOf(0)
    private val enabled = mutableStateOf(true)
    private var motionEnabled = true
    private val button get() = compose.onNodeWithTag("primary")
    private val label get() = compose.onNodeWithText("Send", useUnmergedTree = true)

    @Test
    fun pressChangesTheFaceOnTheFirstFrameWithoutMovingAndCancelsOutside() {
        showButtons(dark = false, motion = true)
        val originalBounds = button.fetchSemanticsNode().boundsInRoot
        val labelBounds = label.fetchSemanticsNode().boundsInRoot
        val resting = face(button)
        assertEquals(resting, face(button, fromEnd = true))
        capture("light-resting")
        compose.mainClock.autoAdvance = false
        try {
            button.performTouchInput { down(center) }
            compose.mainClock.advanceTimeByFrame()
            val pressed = face(button)
            assertTrue("Face changes on the first frame", contrast(resting, pressed) > .06f)
            assertEquals(pressed, face(button, fromEnd = true))
            assertEquals(originalBounds, button.fetchSemanticsNode().boundsInRoot)
            assertEquals(labelBounds, label.fetchSemanticsNode().boundsInRoot)
            assertEquals(0, clicks.intValue)
            capture("light-pressed")

            button.performTouchInput { moveTo(Offset(centerX, -px(80).toFloat())); up() }
            compose.mainClock.advanceTimeBy(32)
            assertTrue("Release is still settling", contrast(resting, face(button)) > 0f)
            compose.mainClock.advanceTimeBy(144)
            assertEquals(resting, face(button))
            assertEquals(0, clicks.intValue)

            button.performTouchInput { down(center); up() }
            compose.mainClock.advanceTimeBy(176)
            assertEquals(1, clicks.intValue)
            assertEquals(resting, face(button))

            val scrolling = compose.onNodeWithTag("scroll-action")
            val scroll = compose.onNodeWithTag("button-scroll")
            val beforeScroll = scrolling.getUnclippedBoundsInRoot().top
            scroll.performTouchInput {
                down(Offset(centerX, px(30).toFloat()))
                moveBy(Offset(0f, -px(26).toFloat()))
                up()
            }
            compose.mainClock.advanceTimeBy(176)
            assertTrue(scrolling.getUnclippedBoundsInRoot().top < beforeScroll)
            assertEquals(1, clicks.intValue)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reducedMotionPreservesStableGeometryFocusAndSingleKeyboardActivation() {
        val systemReducedMotion = InstrumentationRegistry.getArguments().getString("stemSystemReducedMotion") == "true"
        showButtons(dark = true, motion = if (systemReducedMotion) null else false, direction = LayoutDirection.Rtl)
        compose.runOnIdle { assertEquals(false, motionEnabled) }
        val resting = face(button)
        val labelBounds = label.fetchSemanticsNode().boundsInRoot
        val narrow = compose.onNodeWithTag("narrow")
        assertEquals(px(128).toFloat(), narrow.fetchSemanticsNode().boundsInRoot.width, 1f)
        for (tag in listOf("primary", "secondary", "text", "destructive", "icon", "chip")) {
            val bounds = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            assertTrue("$tag has a 48 dp target", bounds.height >= px(48) - 1 && bounds.width >= px(48) - 1)
        }
        for (tag in listOf("primary", "chip", "icon")) {
            val control = compose.onNodeWithTag(tag)
            val idle = face(control)
            control.performTouchInput { down(center) }
            assertTrue("$tag changes color in reduced motion", contrast(idle, face(control)) > .03f)
            control.performTouchInput { cancel() }
            assertEquals(idle, face(control))
        }
        assertEquals(resting, face(button))
        assertEquals(labelBounds, label.fetchSemanticsNode().boundsInRoot)
        assertEquals(0, clicks.intValue)

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
        button.performSemanticsAction(SemanticsActions.RequestFocus)
        button.assertIsFocused()
        val bounds = button.fetchSemanticsNode().boundsInRoot
        val screen = compose.onNodeWithTag("button-demo").captureToImage().toPixelMap()
        val focus = screen[bounds.center.x.toInt(), bounds.bottom.toInt() + px(3)]
        assertTrue(focus.blue > .9f && focus.green > .7f)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_SPACE)
        compose.runOnIdle { assertEquals(1, clicks.intValue) }
        capture("dark-rtl-focus")

        compose.runOnIdle { enabled.value = false }
        button.assertIsNotEnabled()
        assertEquals(labelBounds, label.fetchSemanticsNode().boundsInRoot)
        button.performTouchInput { down(center); up() }
        assertEquals(1, clicks.intValue)
    }

    private fun showButtons(dark: Boolean, motion: Boolean?, direction: LayoutDirection = LayoutDirection.Ltr) {
        compose.runOnUiThread {
            val clear = android.graphics.Color.TRANSPARENT
            val bars = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
            compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        }
        compose.setContent {
            StemTheme(dark) {
                val animate = motion ?: LocalWalletMotionEnabled.current
                SideEffect { motionEnabled = animate }
                CompositionLocalProvider(LocalWalletMotionEnabled provides animate,
                    LocalLayoutDirection provides direction) {
                    Surface(Modifier.fillMaxSize().testTag("button-demo"), color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.safeDrawingPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            WalletPrimaryButton("Send", { clicks.intValue++ }, Modifier.width(252.dp).testTag("primary"),
                                enabled = enabled.value, icon = R.drawable.stemkey_ic_arrow_up_right)
                            WalletPrimaryButton("Replace payment details", {}, Modifier.width(128.dp).testTag("narrow"))
                            WalletSecondaryButton({}, Modifier.width(252.dp).testTag("secondary")) { Text("Receive") }
                            WalletTextButton({}, Modifier.testTag("text")) { Text("Find address") }
                            WalletDestructiveButton({}, Modifier.testTag("destructive")) { Text("Remove wallet") }
                            WalletIconButton({ clicks.intValue++ }, Modifier.testTag("icon")) {
                                WalletGlyph(R.drawable.stemkey_ic_x, description = "Close")
                            }
                            WalletFilterChip(false, { clicks.intValue++ }, { Text("Filter") }, Modifier.testTag("chip"))
                            Column(Modifier.height(68.dp).testTag("button-scroll").verticalScroll(rememberScrollState())) {
                                WalletPrimaryButton("Scroll action", { clicks.intValue++ }, Modifier.testTag("scroll-action"))
                                Spacer(Modifier.height(160.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    private fun face(node: SemanticsNodeInteraction, fromEnd: Boolean = false): Color {
        val pixels = node.captureToImage().toPixelMap()
        return pixels[if (fromEnd) pixels.width - 1 - px(8) else px(8), pixels.height / 2]
    }

    private fun contrast(first: Color, second: Color) =
        abs(first.red - second.red) + abs(first.green - second.green) + abs(first.blue - second.blue)

    private fun px(dp: Int) = with(compose.density) { dp.dp.roundToPx() }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemButtonScreens") != "true") return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, screen.width)
            assertEquals(2400, screen.height)
            File(instrumentation.targetContext.filesDir, "wallet-button-$name.png").outputStream().use {
                check(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { screen.recycle() }
    }
}
