package org.stem.wallet

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class WalletRecipientPickerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun searchesScopedRecipientsInBothLanguagesAndFillsOnlyTheChosenDraft() {
        val port = InstrumentationRegistry.getArguments().getString("stemBalanceCkbPort")?.toIntOrNull()
        assumeTrue("Requires the deterministic balance fixture", port != null)
        val context = test.targetContext
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "wallet-recipients").toFile()
        val app = isolatedApplication(context, directory)
        val store = ViewModelStore()
        val profile = testWalletProfile("Workshop devnet").apply {
            getJSONObject("ckb").put("rpc", "http://10.0.2.2:$port")
        }
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val chain = RecipientChain.CKB
        val network = "${testHash("01")}/${testHash("04")}"
        val language = mutableStateOf("zh-Hans")
        fun addresses(index: Int) = NativeWallet.json("account",
            JSONObject().put("profile", profile).put("account_index", index), phrase)
        fun receipt(id: String, destination: String, account: Int = 0) =
            Receipt(testHash(id), Action.CKB, destination, "6400000000", "100000", network, "", "[]", 220,
                submitted = true, accepted = true, ckbConfirmed = true, accountIndex = account)

        try {
            val reserve = addresses(1).getString("ckb")
            val studio = addresses(2)
            val recent = addresses(3).getString("ckb")
            val foreign = addresses(4).getString("ckb")
            WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
                accounts(WalletAccounts.initial.add("Reserve").select(0))
                contacts(listOf(
                    SavedRecipient(network, chain, studio.getString("ckb"), "杭州工作室"),
                    SavedRecipient(network, RecipientChain.STEM, studio.getString("stem"), "Stem only"),
                    SavedRecipient("${testHash("11")}/${testHash("04")}", chain, foreign, "Other network"),
                ))
                receipts(listOf(receipt("41", recent), receipt("42", reserve), receipt("43", foreign, account = 1)))
            }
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
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    StemTheme { Wallet(model) }
                }
            }
            field("密码", PASSWORD)
            click("解锁")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.unlocked && !model.busy && model.ckbBalance != null } }
            compose.chooseAssetNetwork("send", "ckb")
            field("金额（CKB）", "128.5")
            click("收款人")
            compose.waitUntil(10_000) { compose.runOnUiThread { model.ownRecipients(chain).size == 2 } }
            compose.onNodeWithText("选择收款人").assertIsDisplayed()
            compose.onNodeWithText("我的账户").assertIsDisplayed()
            compose.onNodeWithText("账户 1").assertIsDisplayed()
            compose.onNodeWithText("Stem only").assertDoesNotExist()
            compose.onNodeWithText("Other network").assertDoesNotExist()
            capture("picker-zh")
            compose.onNodeWithTag("wallet-recipient-results").performScrollToNode(hasText("最近使用的收款人"))
            compose.onNodeWithText("最近使用的收款人").assertIsDisplayed()

            field("搜索名称或地址", foreign.takeLast(12))
            compose.onNodeWithText("没有匹配的收款人").assertIsDisplayed()
            click("清除搜索")
            compose.onNodeWithTag("wallet-field:搜索名称或地址").assertIsFocused()
            compose.onNodeWithContentDescription("清除搜索").assertDoesNotExist()
            field("搜索名称或地址", "  reSeRVe  ")
            compose.onNodeWithText("Reserve").assertIsDisplayed()
            compose.onNodeWithText("杭州工作室").assertDoesNotExist()
            compose.runOnUiThread { language.value = "en" }
            compose.onNodeWithTag("wallet-field:Search names or addresses").assertTextContains("  reSeRVe  ")
            field("Search names or addresses", recent.takeLast(12))
            compose.onNodeWithText("Recent address").assertIsDisplayed()
            compose.onNodeWithText("Reserve").assertDoesNotExist()
            field("Search names or addresses", reserve.takeLast(12))
            compose.onNodeWithText("Reserve").assertIsDisplayed()
            compose.onNodeWithText("Recent address").assertDoesNotExist()
            compose.onNodeWithTag("wallet-field:Search names or addresses").performImeAction()
            capture("search-en")
            click("Reserve")
            compose.onNodeWithTag("wallet-field:CKB recipient").assertTextContains(reserve)
            compose.onNodeWithText("My account · Reserve").assertIsDisplayed()
            compose.onNodeWithTag("wallet-field:Amount in CKB").assertTextContains("128.5")
            capture("selected-en")
            click("Review transaction")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.plan != null || model.error != null } }
            assertNull(compose.runOnUiThread { model.error })
            compose.onNodeWithText("My account · Reserve").assertIsDisplayed()
            capture("review-en")
            compose.onNodeWithTag("review-recipient-address-1").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText(reserve).assertIsDisplayed()
            click("Close")
            click("Edit transaction", scroll = true)

            compose.onNodeWithTag("send-add-recipient").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            click("Recipients", within = "batch-recipient-2", scroll = true)
            field("Search names or addresses", "杭州")
            click("杭州工作室")
            compose.onNode(hasTestTag("wallet-field:CKB recipient") and hasAnyAncestor(hasTestTag("batch-recipient-2")))
                .assertTextContains(studio.getString("ckb"))
            compose.onNode(hasTestTag("wallet-field:CKB recipient") and hasAnyAncestor(hasTestTag("batch-recipient-1")))
                .assertTextContains(reserve)
            compose.onNodeWithText("Saved recipient · 杭州工作室").assertExists()
            assertEquals(0, compose.runOnUiThread { model.accounts.selectedIndex })
            assertNull(compose.runOnUiThread { model.plan })
            compose.onNode(hasTestTag("wallet-field:Amount in CKB") and hasAnyAncestor(hasTestTag("batch-recipient-2")))
                .performScrollTo().performTextReplacement("75")
            click("Review transaction")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.plan != null || model.error != null } }
            assertNull(compose.runOnUiThread { model.error })
            compose.onNodeWithText("Saved recipient · 杭州工作室").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("review-recipient-address-2").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText(studio.getString("ckb")).assertIsDisplayed()
            click("Close")
        } finally {
            compose.runOnUiThread { store.clear() }
            directory.deleteRecursively()
            phrase.fill(0)
        }
    }

    @Test
    fun savesARecipientFromItsReceiptAndEditsItInTheFreshPaymentDraft() {
        val arguments = InstrumentationRegistry.getArguments()
        val port = arguments.getString("stemBalanceCkbPort")?.toIntOrNull()
        val stemPort = arguments.getString("stemBalanceStemPort")?.toIntOrNull()
        assumeTrue("Requires the deterministic balance fixture", port != null)
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "wallet-receipt-contact").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val store = ViewModelStore()
        val profile = testWalletProfile("Workshop devnet").apply {
            getJSONObject("ckb").put("rpc", "http://10.0.2.2:$port")
            if (stemPort != null) getJSONObject("stem").put("host", "10.0.2.2").put("port", stemPort)
        }
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val chain = RecipientChain.CKB
        val network = "${testHash("01")}/${testHash("04")}"
        val language = mutableStateOf("en")
        try {
            val owner = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", 1), phrase)
            val address = owner.getString("ckb")
            val id = testHash("44")
            val stemContact = SavedRecipient(network, RecipientChain.STEM, owner.getString("stem"), "Stem account only")
            val disk = WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
                receipts(listOf(Receipt(id, Action.CKB, address, "6400000000", "100000", network, "", "[]", 220,
                    submitted = true, accepted = true, ckbConfirmed = true)))
                contacts(listOf(stemContact))
            }
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store).also { it.start() }
            }
            compose.setContent {
                val dark = language.value == "en"
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                SideEffect {
                    val window = compose.activity.window
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    StemTheme(dark = dark) { Wallet(model) }
                }
            }
            fun activate(tag: String, scroll: Boolean = false) {
                val node = compose.onNodeWithTag(tag)
                if (scroll) node.performScrollTo()
                node.performSemanticsAction(SemanticsActions.OnClick)
            }
            fun expect(name: String?) = compose.waitUntil(15_000) {
                compose.runOnUiThread { !model.busy && model.savedRecipients(chain).singleOrNull()?.name == name }
            }
            val fullAddress = compose.onNode(hasText(address) and hasAnyAncestor(hasTestTag("recipient-address-sheet")))
            field("Password", PASSWORD)
            click("Unlock")
            compose.waitUntil(15_000) {
                compose.runOnUiThread { model.unlocked && !model.busy && model.ckbBalance != null && (stemPort == null || model.stemBalance != null) }
            }
            activate("wallet-tab-activity")
            activate("receipt-$id")
            activate("receipt-recipient-address-1", scroll = true)
            fullAddress.assertIsDisplayed()
            capture("receipt-contact-dark-en")
            click("Save recipient")
            compose.onNodeWithTag("wallet-field:Contact address").assertDoesNotExist()
            field("Recipient name", "X".repeat(33))
            compose.onNodeWithText("Use a recipient name of 1–32 visible characters").assertIsDisplayed()
            compose.onNode(hasText("Save recipient") and hasClickAction()).assertIsNotEnabled()
            field("Recipient name", "Studio treasury")
            click("Save recipient")
            expect("Studio treasury")
            assertEquals(setOf(stemContact, SavedRecipient(network, chain, address, "Studio treasury")), disk.contacts().toSet())
            click("Close")
            click("Pay again")
            compose.onNodeWithTag("wallet-field:CKB recipient").assertTextContains(address)
            compose.onNodeWithTag("wallet-field:Amount in CKB").assertTextContains("", substring = false)
            compose.runOnUiThread { language.value = "zh-Hant" }
            click("已儲存的收款人 · Studio treasury")
            fullAddress.assertIsDisplayed()
            capture("draft-contact-light-hant")
            click("編輯收款人")
            field("收款人名稱", "Studio reserve")
            click("儲存收款人")
            expect("Studio reserve")
            click("編輯收款人")
            click("移除已儲存的收款人")
            expect(null)
            assertEquals(listOf(stemContact), disk.contacts())
            click("關閉")
            compose.onNodeWithTag("wallet-field:CKB 收款地址").assertTextContains(address)
            assertEquals(id, compose.runOnUiThread { model.activeReceipts().single().id })
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
            phrase.fill(0)
        }
    }

    private fun field(label: String, value: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(value)

    private fun click(label: String, within: String? = null, scroll: Boolean = false) {
        val button = hasText(label) and hasClickAction()
        val node = compose.onNode(if (within == null) button else button and hasAnyAncestor(hasTestTag(within)))
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemRecipientScreens") != "true") return
        compose.waitForIdle()
        compose.waitUntil(5_000) {
            compose.runOnUiThread {
                ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
        }
        SystemClock.sleep(200)
        val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            File(test.targetContext.filesDir, "recipient-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val PASSWORD = "recipient-test-password"
    }
}
