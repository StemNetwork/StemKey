package org.stem.wallet

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import android.os.SystemClock
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class WalletNetworkSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun checksBothReplacementEndpointsBeforeSavingAndKeepsTheWalletState() {
        val args = InstrumentationRegistry.getArguments()
        val ckbPort = args.getString("stemNetworkCkbPort")?.toIntOrNull()
        val stemPort = args.getString("stemNetworkStemPort")?.toIntOrNull()
        val replacementPort = args.getString("stemNetworkReplacementPort")?.toIntOrNull()
        assumeTrue("Requires the balance fixture with both Stem forwards", ckbPort != null && stemPort != null && replacementPort != null)
        val originalUrl = "http://127.0.0.1:$ckbPort"
        val profile = testWalletProfile("Workshop devnet").apply {
            getJSONObject("ckb").put("rpc", originalUrl)
            getJSONObject("stem").put("host", "127.0.0.1").put("port", stemPort)
        }
        val target = test.targetContext
        val root = kotlin.io.path.createTempDirectory(target.cacheDir.toPath(), "wallet-node-settings").toFile()
        val app = isolatedApplication(target, root)
        val store = ViewModelStore()
        val files = WalletFiles(app)
        val language = mutableStateOf("en")
        val dark = mutableStateOf(true)
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        try {
            files.create(phrase, PASSWORD)
            val before = profile.toString()
            val accounts = WalletAccounts.initial.add("Workshop reserve").select(1)
            files.accounts(accounts)
            val owner = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", 1), phrase)
            val address = owner.getString("ckb")
            val draft = PaymentDraft(recipient = address, amount = DecimalInput("128.5"))
            val id = testHash("77")
            val receipt = Receipt(id, Action.CKB, address, "6400000000", "100000", "${testHash("01")}/${testHash("04")}",
                "", "[]", 220, submitted = true, accepted = true, ckbConfirmed = true, accountIndex = 1)
            files.receipts(listOf(receipt))
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store).also { it.start() }
            }
            compose.setContent {
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                SideEffect {
                    WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView).apply {
                        isAppearanceLightStatusBars = !dark.value
                        isAppearanceLightNavigationBars = !dark.value
                    }
                }
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    StemTheme(dark.value) { Wallet(model) }
                }
            }
            field("Password", PASSWORD, scroll = false)
            click("Unlock")
            await { model.unlocked && !model.busy }
            tap("wallet-tab-settings")
            tap("settings-network", scroll = true)
            compose.onNodeWithTag("wallet-field:Paste network profile").assertExists()
            field("Paste network profile", before)
            click("Verify and save profile", scroll = true)
            await { !model.busy && model.ckbBalance != null && model.stemBalance != null }
            compose.onNodeWithTag("wallet-field:Network profile").assertDoesNotExist()
            compose.runOnUiThread { model.savePaymentDraft(model.paymentDraftScope(RecipientChain.CKB), draft) }
            click("Check connection")
            await { !model.busy && model.networkCheck?.passed == true }
            assertEquals(before, files.profile()?.toString())

            click("Advanced network settings", scroll = true)
            field("CKB RPC URL", "$originalUrl/different-genesis")
            click("Check and save")
            await { !model.busy && model.networkCheck?.ckb == NodeCheckStatus.DIFFERENT_DEPLOYMENT }
            assertEquals(NodeCheckStatus.VERIFIED, compose.runOnUiThread { model.networkCheck?.stem })
            assertStatus("ckb", "Deployment mismatch")
            assertStatus("stem", "Verified")
            assertEquals(before, files.profile()?.toString())
            capture("wrong-deployment-en")

            val updatedUrl = "$originalUrl/rpc"
            field("CKB RPC URL", updatedUrl)
            field("Stem client port", "655350")
            click("Check and save")
            compose.onNode(hasText("Enter a port between 1 and 65535.")).assertExists()
            field("Stem client port", "1")
            click("Check and save")
            await { !model.busy && model.networkCheck?.stem == NodeCheckStatus.UNAVAILABLE }
            assertEquals(NodeCheckStatus.VERIFIED, compose.runOnUiThread { model.networkCheck?.ckb })
            assertEquals(before, files.profile()?.toString())

            field("Stem client port", checkNotNull(replacementPort).toString())
            click("Check and save")
            await { !model.busy && model.networkCheck?.saved == true }
            val expected = JSONObject(before).apply {
                getJSONObject("ckb").put("rpc", updatedUrl)
                getJSONObject("stem").put("port", replacementPort)
            }.toString()
            assertEquals(expected, files.profile()?.toString())
            assertEquals(accounts, files.accounts())
            compose.runOnUiThread {
                assertEquals(expected, model.profile?.toString())
                assertEquals(address, model.account?.getString("ckb"))
                assertEquals(id, model.activeReceipts().single().id)
                assertEquals(draft, model.paymentDraft(model.paymentDraftScope(RecipientChain.CKB))?.form)
                language.value = "zh-Hans"
                dark.value = false
            }
            assertStatus("ckb", "已验证")
            assertStatus("stem", "已验证")
            click("高级网络设置", scroll = true)
            compose.onNodeWithTag("wallet-field:CKB RPC 网址").assertTextContains(updatedUrl)
            compose.onNodeWithTag("wallet-up-link").performScrollTo()
            capture("saved-zh")
            compose.navigateUp("更多")
            tap("wallet-tab-assets")
            compose.chooseAssetNetwork("send", "ckb")
            compose.onNodeWithTag("wallet-field:金额（CKB）").assertTextContains("128.5")
        } finally {
            phrase.fill(0)
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    private fun await(check: () -> Boolean) = compose.waitUntil(25_000) { compose.runOnUiThread(check) }

    private fun tap(tag: String, scroll: Boolean = false) {
        val node = compose.onNodeWithTag(tag)
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun field(label: String, value: String, scroll: Boolean = true) {
        val node = compose.onNodeWithTag("wallet-field:$label")
        if (scroll) node.performScrollTo()
        node.performTextReplacement(value)
    }

    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun assertStatus(chain: String, label: String) =
        compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag("node-check-$chain"))).assertExists()

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemNetworkScreens") != "true") return
        compose.runOnUiThread { compose.activity.window.insetsController?.hide(WindowInsets.Type.ime()) }
        compose.waitForIdle()
        SystemClock.sleep(250)
        val screen = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, screen.width)
            assertEquals(2400, screen.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale, 0f)
            File(test.targetContext.filesDir, "network-settings-$name.png").outputStream().use {
                check(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            screen.recycle()
        }
    }

    private companion object {
        const val PASSWORD = "Synthetic node endpoint fixture"
    }
}
