package org.stem.wallet

import android.content.ClipboardManager
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class WalletReceivePresentationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun localizesAmountsAndSharesExactlyTheVisibleAddressOrRequest() {
        val profile = testWalletProfile("Workshop devnet")
        val account = testAccount(profile)
        val configuration = mutableStateOf(profile)
        val chain = mutableStateOf(RecipientChain.CKB)
        val language = mutableStateOf("zh-Hans")
        var chooser: Intent? = null
        edgeToEdge()
        compose.setContent {
            val current = chain.value
            val context = LocalContext.current
            val shareContext = remember(context) {
                object : ContextWrapper(context) {
                    override fun startActivity(intent: Intent) {
                        chooser = intent
                    }
                }
            }
            CompositionLocalProvider(LocalContext provides shareContext) {
                ReceiveFixture(language.value) { width ->
                    ReceiveAddress(current, account.getString(current.profileKey), configuration.value,
                        if (current == RecipientChain.CKB) "日常" else "Treasury monitor", width,
                        readOnly = current == RecipientChain.STEM) {}
                }
            }
        }
        val address = account.getString("ckb")
        assertEquals(address, qrPayload())
        val qr = compose.onNodeWithTag("wallet-receive-qr").fetchSemanticsNode().boundsInRoot
        val actions = compose.onNodeWithTag("wallet-receive-address-share").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val maxGap = with(compose.density) { 24.dp.toPx() }
        assertTrue(actions.top - qr.bottom in 0f..maxGap)
        capture("address-zh")
        click("分享地址")
        assertShared(chooser, address)

        click("指定收款金额", scroll = true)
        field("请求金额（CKB）", "0")
        click("创建付款请求")
        compose.onNodeWithText("请输入大于零的金额").assertIsDisplayed()
        compose.runOnUiThread { language.value = "fr-FR" }
        field("Requested amount in CKB", "1,25000001")
        compose.onNodeWithTag("wallet-field:Requested amount in CKB").assertTextContains("1,25000001")
        compose.runOnUiThread { language.value = "zh-Hans" }
        compose.onNodeWithTag("wallet-field:请求金额（CKB）").assertTextContains("1.25000001")
        click("创建付款请求")
        val link = qrPayload()
        val request = PaymentRequest.read(link)
        assertEquals(125000001uL, request.shannons)
        assertEquals(address, request.recipient)
        assertEquals(RecipientChain.CKB, request.chain)
        request.requireProfile(profile)
        compose.onNodeWithTag("wallet-request-amount").assertTextContains("1.25000001 CKB")
        compose.onNode(hasText("分享付款链接") and hasAnyAncestor(hasTestTag("wallet-payment-link-actions"))).assertIsDisplayed()
        capture("request-zh")
        click("分享付款链接")
        assertShared(chooser, link)
        click("仅复制地址", scroll = true)
        compose.onNodeWithText("分享付款链接").assertIsDisplayed()
        compose.onNodeWithText("复制付款链接").assertIsDisplayed()
        compose.onNodeWithText("已复制地址").assertIsDisplayed()
        assertEquals(address, clipboardText())
        compose.onNodeWithTag("wallet-receive-qr").performScrollTo()
        assertEquals(link, qrPayload())
        click("复制付款链接")
        compose.onNodeWithText("已复制付款链接").assertIsDisplayed()
        assertEquals(link, clipboardText())
        if (screensEnabled()) SystemClock.sleep(8_000)

        compose.runOnUiThread { language.value = "en" }
        click("Edit amount", scroll = true)
        compose.onNodeWithTag("wallet-field:Requested amount in CKB").assertTextContains("1.25000001")
        field("Requested amount in CKB", "9")
        click("Receive")
        assertEquals(link, qrPayload())
        capture("request-en")
        click("Address only", scroll = true)
        assertEquals(address, qrPayload())
        click("Payment link", scroll = true)
        assertEquals(link, qrPayload())
        click("Address only", scroll = true)
        assertEquals(address, qrPayload())
        compose.onNodeWithText("Copy payment link").assertDoesNotExist()

        click("Request an amount", scroll = true)
        field("Requested amount in CKB", "2.5")
        click("Create payment request")
        assertEquals("2.5", PaymentRequest.read(qrPayload()).amount)
        compose.runOnUiThread {
            configuration.value = JSONObject(profile.toString()).apply { getJSONObject("ckb").put("genesis", testHash("28")) }
        }
        assertEquals(address, qrPayload())
        compose.onNodeWithText("Share payment link").assertDoesNotExist()
        compose.runOnUiThread { chain.value = RecipientChain.STEM }
        val watchedAddress = account.getString("stem")
        assertEquals(watchedAddress, qrPayload())
        compose.onNodeWithText("Stem · Treasury monitor · Read-only").assertIsDisplayed()
        click("Share address")
        assertShared(chooser, watchedAddress)
        capture("watch-en")
    }

    @Test
    fun landscapeKeepsTheQrBesideTheAddressAndActions() {
        val profile = testWalletProfile("Workshop devnet")
        val address = testAccount(profile).getString("ckb")
        val original = compose.runOnUiThread { compose.activity.requestedOrientation }
        try {
            compose.runOnUiThread { compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            compose.waitUntil(10_000) {
                compose.runOnUiThread { compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            }
            edgeToEdge()
            compose.setContent {
                ReceiveFixture("en") { width ->
                    ReceiveAddress(RecipientChain.CKB, address, profile, "Everyday", width) {}
                }
            }
            compose.onNodeWithTag("wallet-receive-wide").performScrollTo().assertIsDisplayed()
            val qrBounds = compose.onNodeWithTag("wallet-receive-qr").fetchSemanticsNode().boundsInRoot
            val actions = compose.onNode(hasText("Share address") and hasClickAction())
            actions.assertIsDisplayed()
            assertTrue(qrBounds.right < actions.fetchSemanticsNode().boundsInRoot.left)
            assertEquals(address, qrPayload())
            capture("landscape-en", landscape = true)
            click("Request an amount", scroll = true)
            field("Requested amount in CKB", "1.25")
            click("Create payment request")
            val requestQr = compose.onNodeWithTag("wallet-receive-qr")
            val shareRequest = compose.onNode(hasText("Share payment link") and hasClickAction())
            shareRequest.assertIsDisplayed()
            assertTrue(requestQr.fetchSemanticsNode().boundsInRoot.right < shareRequest.fetchSemanticsNode().boundsInRoot.left)
            assertEquals("1.25", PaymentRequest.read(qrPayload()).amount)
            capture("landscape-request-en", landscape = true)
        } finally {
            compose.runOnUiThread { compose.activity.requestedOrientation = original }
        }
    }

    @Composable
    private fun ReceiveFixture(language: String, content: @Composable (Modifier) -> Unit) {
        val config = Configuration(compose.activity.resources.configuration).apply { setLocales(LocaleList.forLanguageTags(language)) }
        val resources = compose.activity.createConfigurationContext(config).resources
        CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
            StemTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                        content(Modifier.widthIn(max = 720.dp).fillMaxWidth())
                    }
                }
            }
        }
    }

    private fun testAccount(profile: JSONObject): JSONObject {
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        return try { NativeWallet.json("account", profile, phrase) } finally { phrase.fill(0) }
    }

    private fun edgeToEdge() {
        compose.runOnUiThread {
            val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        }
    }

    private fun field(label: String, text: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(text)

    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    @Suppress("DEPRECATION")
    private fun assertShared(chooser: Intent?, text: String) {
        assertEquals(Intent.ACTION_CHOOSER, chooser?.action)
        val send = checkNotNull(chooser?.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals(text, send.getStringExtra(Intent.EXTRA_TEXT))
    }

    private fun qrPayload(): String {
        val bitmap = compose.onNodeWithTag("wallet-receive-qr").assertIsDisplayed().captureToImage().asAndroidBitmap()
        val png = ByteArrayOutputStream().apply { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, this)) }.toByteArray()
        return WalletQr.fromImage(png.inputStream())
    }

    private fun clipboardText(): String? = compose.runOnUiThread {
        compose.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
    }

    private fun screensEnabled() = InstrumentationRegistry.getArguments().getString("stemReceiveScreens") == "true"

    private fun capture(name: String, landscape: Boolean = false) {
        if (!screensEnabled()) return
        compose.waitForIdle()
        compose.waitUntil(5_000) {
            compose.runOnUiThread {
                ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
        }
        SystemClock.sleep(200)
        val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(if (landscape) 2400 else 1080, bitmap.width)
            assertEquals(if (landscape) 1080 else 2400, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            File(test.targetContext.filesDir, "receive-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }
}
