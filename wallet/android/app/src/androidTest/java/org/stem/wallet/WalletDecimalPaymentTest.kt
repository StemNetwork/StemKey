package org.stem.wallet

import android.os.ParcelFileDescriptor
import androidx.activity.BackEventCompat
import androidx.compose.ui.test.getUnclippedBoundsInRoot

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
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
import java.net.URI

class WalletDecimalPaymentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun exactDraftAndFeeSurviveLanguageSwitchAndRestoreThroughBatchReview() {
        val assetFixture = InstrumentationRegistry.getArguments().getString("stemPaymentAssetFixture")
        assumeTrue("Requires wallet_balance_fixture.py --payment-assets", assetFixture != null)
        val profile = testPaymentAssetProfile(checkNotNull(assetFixture))
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        fun setBalances(failCkb: Boolean, failStem: Boolean, failureDelay: Int = 0) {
            assertEquals(true, walletFixtureRpc(rpc, "test_home_balances", failCkb, failStem, failureDelay))
        }
        val directory = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "wallet-decimal-payment").toFile()
        val app = isolatedApplication(test.targetContext, directory)
        val store = ViewModelStore()
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val language = mutableStateOf("fr-FR")
        val dark = mutableStateOf(true)
        var clearFocus: (() -> Unit)? = null
        val restoration = StateRestorationTester(compose)
        fun address(index: Int, chain: String = "ckb") =
            NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", index), phrase).getString(chain)

        try {
            setBalances(failCkb = true, failStem = true, failureDelay = 4)
            val firstAddress = address(1)
            val secondAddress = address(2)
            WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
            }
            val model = compose.runOnUiThread {
                testWalletModel(app, store).also { it.start() }
            }
            restoration.setContent {
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    val focus = LocalFocusManager.current
                    SideEffect {
                        clearFocus = { focus.clearFocus() }
                        val transparent = android.graphics.Color.TRANSPARENT
                        val bars = if (dark.value) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
                        compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                    }
                    StemTheme(dark = dark.value) { Wallet(model) }
                }
            }
            field("Password").performTextReplacement(PASSWORD)
            click("Unlock")
            val sendStatus = compose.onNodeWithTag("wallet-send-balance-status")
            val send = compose.onNodeWithTag("wallet-send")
            val receive = compose.onNodeWithTag("wallet-receive")
            await { compose.onAllNodes(hasTestTag("wallet-send-balance-status") and hasText("Checking balance…"))
                .fetchSemanticsNodes().isNotEmpty() }
            sendStatus.assertIsDisplayed()
            send.assertIsNotEnabled()
            receive.assertIsEnabled()
            await { compose.runOnUiThread { model.ckbStatus != null && model.stemStatus != null } }
            sendStatus.assertTextContains("Balance unavailable", substring = true).assertTextContains("Check connection")
            send.assertIsNotEnabled()
            receive.assertIsEnabled()
            capture("home-balance-unavailable-dark-en")
            tagClick("wallet-send-balance-status")
            compose.onNodeWithTag("wallet-network-settings").assertIsDisplayed()
            button("Check connection").assertIsEnabled()
            setBalances(failCkb = true, failStem = false)
            tagClick("wallet-up-link")
            await { compose.runOnUiThread { model.stemBalance != null && model.ckbBalance == null } }
            sendStatus.assertDoesNotExist()
            send.performScrollTo()
            tagClick("wallet-send")
            compose.onNodeWithTag("wallet-quick-send").assertIsDisplayed()
            val stemAddress = address(1, "stem")
            field("Recipient").performTextReplacement(firstAddress)
            field("Amount in CKB").performTextReplacement("128,50")
            compose.onNodeWithText("Pay from CKB balance").assertIsDisplayed()
            compose.onNodeWithTag("wallet-payment-source").assertTextContains("Balance unavailable", substring = true)
            button("Review transaction").assertIsNotEnabled()
            click("Max", scroll = true)
            compose.onNode(hasText("Balance unavailable") and hasAnyAncestor(hasTestTag("payment-maximum-preview"))).assertExists()
            click("Enter amount", scroll = true)
            field("Recipient").performTextReplacement(stemAddress)
            compose.onNodeWithText("Pay from Stem balance").assertIsDisplayed()
            field("Amount in CKB").assertTextContains("128,50")
            button("Review transaction").assertIsEnabled()
            tagClick("wallet-up-link")
            setBalances(failCkb = false, failStem = false)
            await { compose.runOnUiThread { model.unlocked && !model.busy && model.ckbBalance != null } }
            compose.chooseAssetNetwork("send", "ckb")
            val wrongChain = "This is a Stem address. Enter a CKB address for this payment."
            field("Amount in CKB").performTextReplacement("128,50")
            field("CKB recipient").performTextReplacement(stemAddress)
            compose.onNodeWithText(wrongChain).assertIsDisplayed()
            tagClick("payment-fix-field")
            field("CKB recipient").assertIsDisplayed().assertIsFocused()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, wrongChain))
            compose.runOnUiThread { clearFocus?.invoke(); language.value = "en" }
            capture("single-wrong-chain-dark-en")
            compose.runOnUiThread { language.value = "fr-FR" }
            field("CKB recipient").performTextReplacement(firstAddress)
            compose.runOnUiThread {
                val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("Test Stem address", stemAddress))
            }
            click("Paste", scroll = true)
            field("CKB recipient").assertTextContains(stemAddress)
            field("Amount in CKB").assertTextContains("128,50")
            button("Review transaction").assertIsNotEnabled()
            assertNull(compose.runOnUiThread { model.plan })
            field("CKB recipient").performTextReplacement(firstAddress)
            field("Amount in CKB").performTextReplacement("128.500")
            compose.onNodeWithText("Use “,” as the decimal separator and omit digit grouping.").assertExists()
            button("Review transaction").assertIsNotEnabled()
            compose.runOnUiThread { language.value = "en" }
            restoration.emulateSavedInstanceStateRestore()
            field("Amount in CKB").assertTextContains("128.500")
            button("Review transaction").assertIsNotEnabled()

            compose.runOnUiThread { language.value = "fr-FR" }
            field("Amount in CKB").performTextReplacement("128,50000001")
            click("Payment options", scroll = true)
            click("Change fee", scroll = true)
            field("Fee in CKB").assertTextContains("0,001")
            field("Fee in CKB").performTextReplacement("0,001200001")
            compose.onNodeWithText("Enter at most 8 decimal places.").assertExists()
            button("Review transaction").assertIsNotEnabled()
            field("Fee in CKB").performTextReplacement("0,00120001")
            compose.onNodeWithTag("capacity-maximum").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            awaitText("1574,99879999 CKB")
            click("Review transaction")
            await { compose.runOnUiThread { model.plan != null || model.error != null } }
            val maximum = compose.runOnUiThread { checkNotNull(model.plan) { model.error.orEmpty() } }
            assertEquals(Action.CKB, maximum.action)
            assertEquals("157499879999", maximum.review.getString("amount"))
            assertEquals("0", maximum.review.getString("change"))
            click("Edit transaction", scroll = true)
            click("Enter amount", scroll = true)
            click("Review transaction")
            await { compose.runOnUiThread { model.plan != null || model.error != null } }
            assertNull(compose.runOnUiThread { model.error })
            val single = compose.runOnUiThread { checkNotNull(model.plan) }
            assertEquals("12850000001", single.review.getString("amount"))
            assertEquals("120001", single.review.getString("fee"))
            compose.onNodeWithText("128,50000001 CKB").assertIsDisplayed()
            compose.onNodeWithText("Includes 0,00120001 CKB network fee").assertIsDisplayed()
            capture("review-fr")
            if (InstrumentationRegistry.getArguments().getString("stemReviewMotion") == "true") {
                exerciseReviewBackMotion(model, single)
            } else click("Edit transaction", scroll = true)
            field("Amount in CKB").assertTextContains("128,50000001")

            compose.onNodeWithTag("send-add-recipient").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            click("Payment options", scroll = true)
            click("Change fee", scroll = true)
            field("Fee in CKB").performTextReplacement("0,001200001")
            field("Fee in CKB").performImeAction()
            compose.runOnUiThread { language.value = "zh-Hant"; dark.value = false }
            val missingAddress = "請輸入 CKB 地址。"
            compose.onNodeWithTag("payment-fix-field").assertTextContains("收款人 2 · $missingAddress")
            tagClick("payment-fix-field")
            field("CKB 收款地址", 2).assertIsDisplayed().assertIsFocused()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, missingAddress))
            compose.onNodeWithText(missingAddress).assertIsDisplayed()
            button("核對交易").assertIsNotEnabled()
            assertNull(compose.runOnUiThread { model.plan })
            compose.runOnUiThread { clearFocus?.invoke() }
            capture("batch-first-error-light-hant")
            field("CKB 收款地址", 2).performTextReplacement(secondAddress)
            tagClick("payment-fix-field")
            field("金額（CKB）", 2).assertIsDisplayed().assertIsFocused()
            compose.runOnUiThread { language.value = "fr-FR"; dark.value = true }
            field("CKB recipient", 2).performScrollTo().performTextReplacement(secondAddress)
            field("Amount in CKB", 2).performScrollTo().performTextReplacement("190,75")
            tagClick("payment-fix-field")
            field("Fee in CKB").assertIsDisplayed().assertIsFocused()
            field("Fee in CKB").performTextReplacement("0,00120001")
            field("Fee in CKB").performImeAction()
            val assetTag = "payment-asset-" + compose.runOnUiThread { model.tokens.first().id }
            compose.onNodeWithTag("batch-add-asset-2").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            await { compose.onAllNodes(hasTestTag(assetTag)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(assetTag).performSemanticsAction(SemanticsActions.OnClick)
            field("Amount in TKN", 2).performScrollTo().performTextReplacement("1,23")
            compose.runOnUiThread { language.value = "zh-Hans" }
            restoration.emulateSavedInstanceStateRestore()
            field("金额（CKB）", 1).assertTextContains("128.50000001")
            field("金额（CKB）", 2).assertTextContains("190.75")
            field("金额（TKN）", 2).assertTextContains("1.23")
            field("金额（TKN）", 2).performScrollTo().performTextReplacement("1.234")
            compose.runOnUiThread { clearFocus?.invoke() }
            compose.onNodeWithText("最多输入 2 位小数。").performScrollTo().assertIsDisplayed()
            button("核对交易").assertIsNotEnabled()
            capture("precision-zh")
            field("金额（TKN）", 2).performTextReplacement("１．２３")
            click("核对交易")
            await { compose.runOnUiThread { model.plan != null || model.error != null } }
            assertNull(compose.runOnUiThread { model.error })
            val batch = compose.runOnUiThread { checkNotNull(model.plan) }
            assertEquals("120001", batch.review.getString("fee"))
            val rows = batch.review.getJSONObject("batch").getJSONArray("recipients").objects()
            assertEquals(listOf(firstAddress, secondAddress), rows.map { it.getString("recipient") })
            assertEquals(listOf("12850000001", "19075000000"), rows.map { it.getString("capacity") })
            val token = rows[1].getJSONArray("outputs").objects().single { it.getString("kind") == "token" }
            assertEquals("123", token.getString("amount"))
            compose.runOnUiThread { language.value = "fr-FR" }
            val recipientTwo = hasAnyAncestor(hasTestTag("review-recipient-2"))
            compose.onNode(hasText("190,75 CKB") and recipientTwo).performScrollTo().assertIsDisplayed()
            compose.onNode(hasText("1,23 TKN") and recipientTwo).performScrollTo().assertIsDisplayed()
            capture("batch-review-fr")

            click("Transaction details", scroll = true)
            val input = batch.review.getJSONArray("inputs").getJSONObject(0)
            fun setInput(state: String) { assertEquals(true, walletFixtureRpc(rpc, "test_payment_input_state", input, state)) }
            fun broadcasts(): Int = (walletFixtureRpc(rpc, "test_receipt_counts") as JSONObject).getInt("broadcasts")
            val before = broadcasts()
            try {
                setInput("unavailable")
                click("Sign and submit")
                await { compose.runOnUiThread { !model.busy && model.error != null } }
                compose.onNodeWithText("Payment input lookup temporarily unavailable", substring = true).assertIsDisplayed()
                button("Sign and submit").assertIsEnabled()
                setInput("spent")
                click("Sign and submit")
                await { compose.runOnUiThread { !model.busy && model.paymentReviewNeedsRefresh(batch) } }
                compose.onNodeWithText("Payment Cells have changed. Edit the payment and review it again.").assertIsDisplayed()
                button("Sign and submit").assertDoesNotExist()
                capture("review-input-changed-dark-en")
                assertEquals(before, broadcasts())
                assertNull(compose.runOnUiThread { model.selectedReceipt })
                click("Back to edit and review again")
                field("CKB recipient", 2).assertTextContains(secondAddress)
                field("Amount in CKB", 2).assertTextContains("190,75")
                field("Amount in TKN", 2).assertTextContains("1,23")
                setInput("ready")
                click("Review transaction")
                await { compose.runOnUiThread { model.plan != null || model.error != null } }
                val refreshed = compose.runOnUiThread { checkNotNull(model.plan) { model.error.orEmpty() } }
                assertEquals(batch.review.getString("id"), refreshed.review.getString("id"))
                assertEquals("120001", refreshed.review.getString("fee"))
                button("Sign and submit").assertIsEnabled()
            } finally {
                setInput("ready")
            }
        } finally {
            setBalances(failCkb = false, failStem = false)
            compose.runOnUiThread { store.clear() }
            phrase.fill(0)
            directory.deleteRecursively()
        }
    }

    private fun exerciseReviewBackMotion(model: WalletModel, plan: Plan) {
        val dispatcher = compose.activity.onBackPressedDispatcher
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
        fun scale(value: String) {
            if (value == "null") shell("settings delete global animator_duration_scale")
            else shell("settings put global animator_duration_scale $value")
        }
        val previous = shell("settings get global animator_duration_scale")
        val amount = compose.onNodeWithText("128,50000001 CKB")
        fun x() = amount.getUnclippedBoundsInRoot().left.value
        val baseline = x()
        val start = BackEventCompat(0f, 400f, 0f, BackEventCompat.EDGE_LEFT)
        fun progress(value: Float) = BackEventCompat(80f, 400f, value, BackEventCompat.EDGE_LEFT)
        fun begin() {
            compose.runOnUiThread { dispatcher.dispatchOnBackStarted(start) }
            compose.runOnUiThread { dispatcher.dispatchOnBackProgressed(progress(.65f)) }
        }
        try {
            scale("1")
            begin()
            await { x() > baseline + 5f }
            compose.runOnUiThread { dispatcher.dispatchOnBackCancelled() }
            await { kotlin.math.abs(x() - baseline) < .5f }
            assertEquals(plan, compose.runOnUiThread { model.plan })

            begin()
            await { x() > baseline + 5f }
            scale("0")
            await { kotlin.math.abs(x() - baseline) < .5f }
            compose.runOnUiThread { dispatcher.dispatchOnBackProgressed(progress(.9f)) }
            assertEquals(baseline, x(), .5f)
            compose.runOnUiThread { dispatcher.onBackPressed() }
            await { compose.runOnUiThread { model.plan == null } }
        } finally {
            scale(previous)
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(20_000, condition)

    private fun awaitText(text: String) = await { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    private fun field(label: String, row: Int? = null) = compose.onNode(hasTestTag("wallet-field:$label").let {
        if (row == null) it else it and hasAnyAncestor(hasTestTag("batch-recipient-$row"))
    })

    private fun button(label: String) = compose.onNode(hasText(label) and hasClickAction())

    private fun tagClick(tag: String) {
        compose.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun click(label: String, scroll: Boolean = false) {
        val node = button(label)
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemDecimalScreens") != "true") return
        compose.runOnUiThread {
            val window = compose.activity.window
            WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
        compose.waitForIdle()
        SystemClock.sleep(280)
        val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            File(test.targetContext.filesDir, "decimal-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val PASSWORD = "exact-decimal-test"
    }
}
