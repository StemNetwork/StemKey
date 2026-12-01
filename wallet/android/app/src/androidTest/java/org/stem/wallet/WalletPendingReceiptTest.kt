package org.stem.wallet

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.LocaleList
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class WalletPendingReceiptTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun signedTokenReceiptKeepsItsReviewedDebitCellsAndSubmissionAttemptsAfterConfirmation() {
        val fixture = InstrumentationRegistry.getArguments().getString("stemPaymentAssetFixture")
        assumeTrue("Requires wallet_balance_fixture.py --payment-assets", fixture != null)
        val profile = testPaymentAssetProfile(checkNotNull(fixture)).apply {
            getJSONObject("bridge").put("confirmations", 1)
        }
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        val context = test.targetContext
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "payment-receipt").toFile()
        val app = isolatedApplication(context, directory)
        val store = ViewModelStore()
        val language = mutableStateOf("en")
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        fun account(index: Int) = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", index), phrase)
        var receiptId: String? = null
        try {
            val ledger = Ledgers(profile, account(0))
            val recipient = account(1).getString("ckb")
            val plan = ledger.prepare(Action.CKB, recipient, "0", "0.001", emptyList(),
                assetId = ledger.tokens.first().id, tokenAmount = "1.25")
            val assembled = runBlocking {
                withContext(Dispatchers.Main) {
                    withTimeout(10_000) { CccCodec(context).encode(plan.review.getJSONObject("ckb_template")) }
                }
            }
            assertEquals(plan.review.getString("id"), assembled.getString("hash"))
            plan.request.put("ccc_transaction", assembled.getString("molecule"))
            val signed = ledger.sign(plan, phrase, null)
            receiptId = signed.id
            val review = checkNotNull(plan.payment)
            val funding = checkNotNull(review.funding)
            assertEquals(review, signed.paymentAccounting)
            assertTrue(funding.inputOutpoints.isNotEmpty())
            assertEquals(true, walletFixtureRpc(rpc, "test_receipt_mode", signed.id, "unknown", true))
            val files = WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
                receipts(listOf(signed))
            }
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store).also { it.start() }
            }
            compose.setContent {
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    StemTheme(dark = language.value == "zh-Hans") { Wallet(model) }
                }
            }
            compose.onNodeWithTag("wallet-field:Password").performTextReplacement(PASSWORD)
            click("Unlock", scroll = false)
            await { model.unlocked && model.ckbBalance != null }
            compose.runOnUiThread { model.background() }
            compose.onNodeWithTag("wallet-send").performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("wallet-send-ckb").assertIsEnabled().assert(hasText("CKB"))
            val ckbAmount = compose.runOnUiThread {
                capacityNumberFormat(Locale.ENGLISH).format(checkNotNull(model.ckbBalance).shannons.toBigDecimal().movePointLeft(8))
            }
            compose.onNodeWithTag("wallet-send-ckb").assert(hasText("$ckbAmount CKB", substring = true))
            capture("send-chain-light-en") { frame -> Color.red(frame.getPixel(24, 240)) < 230 }
            test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            for (token in ledger.tokens) {
                compose.onNodeWithTag("wallet-library-token-${token.id}").performScrollTo()
                    .assert(hasContentDescription("CKB · Type hash · ${token.id}"))
            }
            capture("distinct-token-rows-light-en")
            openPending("View transaction status")
            compose.onNodeWithText("Reviewed net debit").assertIsDisplayed()
            val debit = "−${capacity(review.capacityDebit.toString())} CKB"
            compose.onNodeWithText(debit).assertIsDisplayed()
            compose.onNodeWithText("−1.25 TKN").assertIsDisplayed()
            capture("token-review-light-en")
            click("Retry same transaction")
            await { !model.busy && model.displayedReceipt()?.submissionAttempts?.size == 1 }
            assertFalse(files.receipts().single().submissionAttempts.single().acknowledged)
            assertEquals(true, walletFixtureRpc(rpc, "test_submission_ack", true))
            click("Retry same transaction")
            await { !model.busy && model.displayedReceipt()?.submissionAttempts?.lastOrNull()?.acknowledged == true }
            val attempts = files.receipts().single().submissionAttempts
            assertEquals(listOf(1L, 2L), attempts.map { it.number })
            assertEquals(listOf(false, true), attempts.map { it.acknowledged })
            val submitted = walletFixtureRpc(rpc, "test_submitted_transactions") as JSONArray
            assertEquals(2, submitted.length())
            for (transaction in submitted.objects()) {
                assertEquals(JSONObject(signed.transaction).toString(), transaction.toString())
            }
            assertEquals(true, walletFixtureRpc(rpc, "test_receipt_mode", signed.id, "pending"))
            click("Retry same transaction")
            await { !model.busy && model.displayedReceipt()?.accepted == true }
            assertEquals(attempts, files.receipts().single().submissionAttempts)
            compose.onNodeWithTag("wallet-milestone:Accepted")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "In progress"))
                .assertTextContains("Node accepted")
            capture("receipt-node-accepted-light-en")
            click("Status history")
            compose.onNodeWithText("Attempt 2 · Node acknowledged").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Attempt 1 · No node acknowledgment recorded").performScrollTo().assertIsDisplayed()
            capture("submission-history-light-en")
            click("Status history")
            assertEquals(true, walletFixtureRpc(rpc, "test_receipt_mode", signed.id, "committed"))
            click("Recheck status")
            await { model.receiptRecheck?.status == ReceiptRecheckStatus.CHECKED && model.displayedReceipt()?.ckbConfirmed == true }
            val saved = files.receipts().single()
            assertEquals(review, saved.paymentAccounting)
            assertEquals("[]", saved.inputs)
            assertEquals("", saved.transaction)
            assertEquals(attempts, saved.submissionAttempts)
            compose.onNodeWithText("Reviewed net debit").assertDoesNotExist()
            compose.runOnUiThread {
                language.value = "zh-Hans"
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            compose.onNodeWithText("账户净扣减").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(debit).assertIsDisplayed()
            capture("token-confirmed-dark-zh")
            click("状态记录")
            compose.onNodeWithText("第 2 次尝试 · 节点已应答").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("第 1 次尝试 · 尚未记录节点应答").performScrollTo().assertIsDisplayed()
            capture("submission-history-dark-zh")
            click("状态记录")
            click("交易详情")
            compose.onNodeWithText("退回至本账户的找零").performScrollTo().assertIsDisplayed()
            click("付款 Cell")
            for (point in funding.inputOutpoints) compose.onNodeWithText(point).performScrollTo().assertIsDisplayed()
            capture("token-inputs-dark-zh")
            assertEquals(2, (walletFixtureRpc(rpc, "test_receipt_counts") as JSONObject).getInt("broadcasts"))
        } finally {
            compose.runOnUiThread { store.clear() }
            receiptId?.let {
                walletFixtureRpc(rpc, "test_submission_ack", false)
                walletFixtureRpc(rpc, "test_receipt_mode", it, "unknown")
            }
            phrase.fill(0)
            directory.deleteRecursively()
        }
    }

    @Test
    fun homeTracksTheSelectedAccountsPendingReceiptAndChecksWithoutBroadcasting() {
        val fixtures = InstrumentationRegistry.getArguments()
        val ckbPort = fixtures.getString("stemPendingCkbPort")?.toIntOrNull()
        val stemPort = fixtures.getString("stemPendingStemPort")?.toIntOrNull()
        assumeTrue(ckbPort != null && stemPort != null)
        val rpc = URI("http://10.0.2.2:$ckbPort")
        val context = test.targetContext
        val directory = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "pending-receipt").toFile()
        val app = isolatedApplication(context, directory)
        val store = ViewModelStore()
        val profile = testWalletProfile("Workshop devnet").apply {
            getJSONObject("ckb").put("rpc", rpc.toString())
            getJSONObject("stem").put("host", "10.0.2.2").put("port", stemPort)
        }
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val network = "${testHash("01")}/${testHash("04")}"
        val current = Receipt(testHash("42"), Action.CKB, "fixture-recipient", "12550000000", "100000",
            network, "{}", "[]", 220)
        val another = current.copy(id = testHash("43"), amount = "21000000000", accountIndex = 1)
        fun setStatus(status: String, reset: Boolean = false) {
            assertEquals(true, walletFixtureRpc(rpc, "test_receipt_mode", current.id, status, reset))
        }
        try {
            setStatus("unknown", reset = true)
            WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
                accounts(WalletAccounts.initial.rename(0, "Everyday").add("Savings").select(0))
                receipts(listOf(another, current))
            }
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store).also { it.start() }
            }
            val language = mutableStateOf("zh-Hans")
            val dark = mutableStateOf(true)
            compose.setContent {
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    StemTheme(dark.value) { Wallet(model) }
                }
            }
            val notice = compose.onNodeWithTag("wallet-pending-receipt")
            compose.onNodeWithTag("wallet-field:密码").performTextReplacement(PASSWORD)
            click("解锁", scroll = false)
            await { model.unlocked && model.ckbBalance != null && model.stemBalance != null }
            compose.runOnUiThread { model.background() }
            notice.performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("提交状态未确认").assertIsDisplayed()
            compose.onNodeWithText("CKB · 125.5 CKB").assertIsDisplayed()
            compose.onNodeWithText("CKB · 210 CKB").assertDoesNotExist()
            capture("assets-unconfirmed-zh")
            openPending("查看交易状态")
            assertEquals(current.id, compose.runOnUiThread { model.displayedReceipt()?.id })
            compose.onNodeWithText("提交状态未确认").assertIsDisplayed()
            compose.onNodeWithText("重新检查状态").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("wallet-milestone:Accepted").assertDoesNotExist()
            if (fixtures.getString("stemPendingScreens") == "true") {
                capture("receipt-unconfirmed-dark-zh")
                compose.runOnUiThread {
                    language.value = "en"
                    dark.value = false
                    val bars = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                }
                compose.onNodeWithText("Submission unconfirmed").assertIsDisplayed()
                capture("receipt-unconfirmed-light-en")
                compose.runOnUiThread {
                    language.value = "zh-Hans"
                    dark.value = true
                    val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                }
            }
            compose.onNodeWithText(current.id).assertExists()

            setStatus("unavailable")
            click("重新检查状态")
            await { model.receiptRecheck?.status == ReceiptRecheckStatus.UNAVAILABLE }
            compose.onNodeWithTag("wallet-receipt-recheck-outcome").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("暂时无法重新查询，当前显示上次已知状态。").assertIsDisplayed()
            assertEquals(ReceiptPhase.READY, compose.runOnUiThread { model.displayedReceipt()?.phase })
            capture("receipt-unavailable-zh")

            setStatus("pending")
            click("重新检查状态")
            await { model.receiptRecheck?.status == ReceiptRecheckStatus.CHECKED && model.displayedReceipt()?.accepted == true }
            compose.runOnUiThread { language.value = "en" }
            compose.onNodeWithText("Status checked").assertIsDisplayed()
            compose.onNodeWithText("Waiting for confirmation on CKB.").assertIsDisplayed()
            capture("receipt-checked-en")
            click("Back")
            notice.performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Node accepted").assertIsDisplayed()
            capture("assets-accepted-en")

            openPending("View transaction status")
            setStatus("committed")
            click("Recheck status")
            await { model.receiptRecheck?.status == ReceiptRecheckStatus.CHECKED && model.displayedReceipt()?.ckbConfirmed == true }
            assertTrue(WalletFiles(app).receipts().single { it.id == current.id }.ckbConfirmed)
            assertFalse(WalletFiles(app).receipts().single { it.id == another.id }.ckbConfirmed)
            assertTrue(WalletFiles(app).receipts().single { it.id == current.id }.transaction.isEmpty())
            click("Back")
            notice.assertDoesNotExist()

            compose.runOnUiThread { model.selectAccount(1) }
            await { !model.busy && model.accounts.selectedIndex == 1 }
            notice.performScrollTo().assertIsDisplayed()
            openPending("View transaction status")
            assertEquals(another.id, compose.runOnUiThread { model.displayedReceipt()?.id })
            val counts = walletFixtureRpc(rpc, "test_receipt_counts") as JSONObject
            assertTrue(counts.getInt("reads") >= 3)
            assertEquals(0, counts.getInt("broadcasts"))
        } finally {
            compose.runOnUiThread { store.clear() }
            setStatus("unknown")
            phrase.fill(0)
            directory.deleteRecursively()
        }
    }

    private fun openPending(action: String) {
        compose.onNodeWithTag("wallet-pending-receipt").performScrollTo().assertIsEnabled()
            .assert(SemanticsMatcher("has a localized action") { it.config[SemanticsActions.OnClick].label == action })
            .performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(20_000) { compose.runOnUiThread(condition) }

    private fun click(text: String, scroll: Boolean = true) {
        val node = compose.onNode(hasText(text) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun capture(name: String, visible: (Bitmap) -> Boolean = { true }) {
        if (InstrumentationRegistry.getArguments().getString("stemPendingScreens") != "true") return
        compose.waitForIdle()
        val deadline = SystemClock.uptimeMillis() + 3_000
        do {
            val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
            try {
                assertEquals(1080, bitmap.width)
                assertEquals(2400, bitmap.height)
                assertEquals(1f, compose.activity.resources.configuration.fontScale)
                if (visible(bitmap)) {
                    File(test.targetContext.filesDir, "pending-$name.png").outputStream().use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    return
                }
            } finally { bitmap.recycle() }
            SystemClock.sleep(60)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Android did not display the $name fixture before capture")
    }

    private companion object {
        const val PASSWORD = "Synthetic pending receipt password"
    }
}
