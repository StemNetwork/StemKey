package org.stem.wallet

import android.content.ClipboardManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import android.os.SystemClock
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.URI

class WalletSigningReviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun reviewedSignerAndNetCostsMatchThePreparedBatchAndStayVisibleBeforeSigning() {
        val assetFixture = InstrumentationRegistry.getArguments().getString("stemPaymentAssetFixture")
        assumeTrue("Requires wallet_balance_fixture.py --payment-assets", assetFixture != null)
        val profile = testPaymentAssetProfile(checkNotNull(assetFixture)).apply {
            getJSONObject("bridge").put("confirmations", 1)
        }
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        val directory = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "wallet-signing-review").toFile()
        val app = isolatedApplication(test.targetContext, directory)
        val store = ViewModelStore()
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val language = mutableStateOf("zh-Hans")
        var submittedId: String? = null
        fun account(index: Int, config: JSONObject = profile) =
            NativeWallet.json("account", JSONObject().put("profile", config).put("account_index", index), phrase)

        try {
            val other = account(0)
            val owner = account(1)
            val address = owner.getString("ckb")
            WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
                accounts(WalletAccounts.initial.rename(0, "日常").add("储备"))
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
                val dark = language.value == "zh-Hans"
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
            compose.onNodeWithTag("wallet-field:密码").performTextReplacement(PASSWORD)
            click("解锁")
            await { compose.runOnUiThread { model.unlocked && !model.busy && model.ckbBalance != null } }
            compose.chooseAssetNetwork("send", "ckb")
            compose.onNodeWithTag("send-add-recipient").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            val token = compose.runOnUiThread { model.tokens.first() }
            val assetTag = "payment-asset-${token.id}"
            for ((row, recipient) in listOf(2 to address, 1 to other.getString("ckb"))) {
                field("CKB 收款地址", row, recipient)
                field("金额（CKB）", row, if (row == 1) "200.5" else "180.5")
                compose.onNodeWithTag("batch-add-asset-$row").performScrollTo().assertIsDisplayed().performClick()
                await { compose.onAllNodes(hasTestTag(assetTag)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("CKB · 收款人 $row").assertIsDisplayed()
                if (row == 2) capture("picker-recipient-2-zh")
                compose.onNodeWithTag(assetTag).performClick()
                field("金额（TKN）", row, if (row == 1) "1.2" else "1.3")
                compose.onNode(hasTestTag("wallet-field:金额（TKN）") and hasAnyAncestor(hasTestTag("batch-recipient-$row")))
                    .performImeAction()
            }
            compose.onNodeWithText("在 CKB 上转账").performScrollTo()
            capture("batch-form-zh")
            click("核对交易")
            await { compose.runOnUiThread { model.plan != null || model.error != null } }
            assertNull(compose.runOnUiThread { model.error })
            val plan = compose.runOnUiThread { checkNotNull(model.plan) }
            assertEquals(address, plan.signer.address)
            assertEquals(1, plan.signer.accountIndex)
            assertEquals(testHash("01"), plan.signer.genesis)
            assertEquals("20050100000", plan.payment?.capacityDebit.toString())
            assertEquals("120", plan.payment?.assetDebits?.single()?.units.toString())
            compose.onNodeWithTag("review-signing-account").assertTextContains("储备 · CKB")
            compose.onNodeWithText("账户净扣减").assertIsDisplayed()
            compose.onNodeWithText("−200.501 CKB").assertIsDisplayed()
            compose.onNodeWithText("−1.2 TKN").assertIsDisplayed()
            compose.onNodeWithText("含网络手续费 0.001 CKB").assertIsDisplayed()
            assertEquals(0f, reviewScroll())
            capture("review-zh")
            compose.onNodeWithText("包含转回签名账户的付款。").performScrollTo().assertIsDisplayed()
            compose.runOnUiThread { language.value = "en" }
            compose.onNodeWithText("Net account debit").assertIsDisplayed()
            compose.onNodeWithText("−200.501 CKB").assertIsDisplayed()
            compose.onNodeWithText("−1.2 TKN").assertIsDisplayed()
            compose.onNodeWithTag("review-signing-account").performScrollTo()
            capture("review-en")
            val totalNote = compose.onNodeWithText("Includes payments back to the signing account.")
            totalNote.performScrollTo().assertIsDisplayed()
            assertTrue(compose.onNodeWithText("Output capacity total").getUnclippedBoundsInRoot().bottom <=
                totalNote.getUnclippedBoundsInRoot().top)
            compose.onNodeWithText("381 CKB").assertExists()
            capture("self-payment-total-light-en")
            compose.onNodeWithTag("review-signing-account").performScrollTo()
            compose.runOnUiThread { language.value = "zh-Hans" }

            compose.onNodeWithTag("review-signing-account").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("储备").assertIsDisplayed()
            compose.onNode(hasText(address) and hasAnyAncestor(hasTestTag("review-signer-details")))
                .performScrollTo().assertIsDisplayed()
            click("网络详情", scroll = true)
            compose.onNodeWithText(testHash("01")).performScrollTo().assertIsDisplayed()
            capture("signer-zh")
            click("关闭")

            compose.runOnUiThread { language.value = "en" }
            compose.onNodeWithText("Returns to the signing account").performScrollTo().assertIsDisplayed()
            click("Transaction details", scroll = true)
            compose.onNodeWithText(token.id).performScrollTo().assertIsDisplayed()
            val otherNetwork = testWalletProfile("Other profile").apply { getJSONObject("ckb").put("genesis", testHash("99")) }
            val otherSigner = runCatching { Ledgers(profile, other).sign(plan, byteArrayOf(), null) }.exceptionOrNull()
            val otherGenesis = runCatching { Ledgers(otherNetwork, account(1, otherNetwork)).sign(plan, byteArrayOf(), null) }.exceptionOrNull()
            val mismatch = "The signing account or network changed. Review the transaction again."
            assertEquals(mismatch, otherSigner?.message)
            assertEquals(mismatch, otherGenesis?.message)
            compose.onNodeWithTag("review-signing-account").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithContentDescription("Copy Wallet address").performSemanticsAction(SemanticsActions.OnClick)
            val clipboard = compose.runOnUiThread {
                compose.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
            }
            assertEquals(address, clipboard)
            click("Close")

            val review = compose.onNodeWithTag("review-net-debit").performScrollTo().assertIsDisplayed()
            val restingX = review.fetchSemanticsNode().boundsInRoot.left
            val restingScroll = reviewScroll()
            startBackGesture()
            compose.waitForIdle()
            assertSame(plan, compose.runOnUiThread { model.plan })
            assertTrue(review.fetchSemanticsNode().boundsInRoot.left > restingX)
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.dispatchOnBackCancelled() }
            compose.waitForIdle()
            assertSame(plan, compose.runOnUiThread { model.plan })
            assertEquals(restingX, review.fetchSemanticsNode().boundsInRoot.left, 0.5f)
            assertEquals(restingScroll, reviewScroll())

            startBackGesture()
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
            await { compose.runOnUiThread { model.plan == null } }
            compose.onNode(hasTestTag("wallet-field:Amount in CKB") and hasAnyAncestor(hasTestTag("batch-recipient-1")))
                .performScrollTo().assertTextContains("200.5")
            compose.onNode(hasTestTag("wallet-field:Amount in TKN") and hasAnyAncestor(hasTestTag("batch-recipient-2")))
                .performScrollTo().assertTextContains("1.3")
            click("Review transaction")
            await { compose.runOnUiThread { model.plan != null } }
            compose.runOnUiThread { model.selectAccount(0) }
            await { compose.runOnUiThread { !model.busy && model.accounts.selectedIndex == 0 } }
            assertNull(compose.runOnUiThread { model.plan })

            val rows = PaymentRecipient.read(plan.request.getJSONObject("batch").getJSONArray("recipients"))
            compose.runOnUiThread { model.selectAccount(1) }
            await { compose.runOnUiThread { !model.busy && model.accounts.selectedIndex == 1 } }
            compose.runOnUiThread { model.reviewBatch(RecipientChain.CKB, rows, "0.001", null) }
            await { compose.runOnUiThread { !model.busy && (model.plan != null || model.error != null) } }
            val repeated = compose.runOnUiThread { checkNotNull(model.plan) { model.error.orEmpty() } }
            val id = plan.review.getString("id")
            assertEquals(id, repeated.review.getString("id"))
            submittedId = id
            assertEquals(true, walletFixtureRpc(rpc, "test_receipt_mode", id, "unknown", true))
            assertEquals(true, walletFixtureRpc(rpc, "test_submission_ack", true))
            compose.runOnUiThread { model.background() }
            click("Sign and submit")
            await { compose.runOnUiThread { !model.busy && model.displayedReceipt()?.id == id } }
            assertEquals(true, walletFixtureRpc(rpc, "test_receipt_mode", id, "committed"))
            click("Recheck status", scroll = true)
            await { compose.runOnUiThread { model.displayedReceipt()?.ckbConfirmed == true } }
            assertEquals(plan.payment, WalletFiles(app).receipts().single { it.id == id }.paymentAccounting)
            compose.onNodeWithTag("wallet-milestone:CKB confirmed").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("−200.501 CKB").assertIsDisplayed()
            compose.onNodeWithText("−1.2 TKN").assertIsDisplayed()
            val recipient = compose.onNodeWithTag("receipt-recipient-2").performScrollTo().assertIsDisplayed()
            compose.onNode(hasText("Returns to the signing account") and hasAnyAncestor(hasTestTag("receipt-recipient-2"))).assertIsDisplayed()
            compose.onNodeWithText("1.3 TKN").assertIsDisplayed()
            val history = compose.onNodeWithText("Status history").performScrollTo().assertIsDisplayed()
            assertTrue(recipient.getUnclippedBoundsInRoot().bottom <= history.getUnclippedBoundsInRoot().top)
            compose.onNodeWithTag("wallet-submission-history").assertDoesNotExist()
            capture("self-payment-receipt-light-en")
            click("Status history", scroll = true)
            compose.onNodeWithTag("wallet-submission-history").performScrollTo().assertIsDisplayed()
            assertTrue(recipient.getUnclippedBoundsInRoot().bottom <= history.getUnclippedBoundsInRoot().top)
            click("Status history", scroll = true)
            click("Transaction details", scroll = true)
            totalNote.performScrollTo().assertIsDisplayed()
            compose.runOnUiThread { language.value = "zh-Hans" }
            compose.onNodeWithText("包含转回签名账户的付款。").performScrollTo().assertIsDisplayed()
            capture("self-payment-receipt-details-dark-zh")
        } finally {
            submittedId?.let {
                walletFixtureRpc(rpc, "test_submission_ack", false)
                walletFixtureRpc(rpc, "test_receipt_mode", it, "unknown", true)
            }
            compose.runOnUiThread { store.clear() }
            phrase.fill(0)
            directory.deleteRecursively()
        }
    }

    private fun field(label: String, row: Int, value: String) {
        compose.onNode(hasTestTag("wallet-field:$label") and hasAnyAncestor(hasTestTag("batch-recipient-$row")))
            .performScrollTo().performTextReplacement(value)
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(20_000, condition)

    private fun reviewScroll(): Float {
        val key = SemanticsProperties.VerticalScrollAxisRange
        val page = compose.onNode(SemanticsMatcher.keyIsDefined(key)).fetchSemanticsNode()
        return compose.runOnIdle { page.config[key].value() }
    }

    private fun startBackGesture() = compose.runOnUiThread {
        with(compose.activity.onBackPressedDispatcher) {
            dispatchOnBackStarted(BackEventCompat(0f, 480f, 0f, BackEventCompat.EDGE_LEFT))
            dispatchOnBackProgressed(BackEventCompat(110f, 480f, 0.64f, BackEventCompat.EDGE_LEFT))
        }
    }

    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemSigningReviewScreens") != "true") return
        compose.runOnUiThread {
            val window = compose.activity.window
            WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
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
            File(test.targetContext.filesDir, "signing-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val PASSWORD = "signing-review-test"
    }
}
