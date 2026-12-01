package org.stem.wallet

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class WalletCappedTokenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun certifiedCreationMintBurnAndTransferUpdateBothAccounts() {
        val raw = InstrumentationRegistry.getArguments().getString("stemCappedProfile").orEmpty()
        assumeTrue(raw.isNotBlank())
        val config = JSONObject(Base64.decode(raw, Base64.URL_SAFE).toString(Charsets.UTF_8))
        val endpoint = config.getJSONObject("stem")
        check(config.has("capped_token") && (endpoint.optString("host") == "10.0.2.2" ||
            endpoint.optString("https_rpc").startsWith("https://")))
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "capped-token").toFile()
        val app = isolatedApplication(context, root)
        val store = ViewModelStore()
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val password = "Synthetic capped token password"
        try {
            WalletFiles(app).apply {
                create(phrase, password)
                profile(config)
                accounts(WalletAccounts.initial.rename(0, "Studio treasury").add("Recipient").select(0))
            }
            val receiver = NativeWallet.json("account", JSONObject().put("profile", config).put("account_index", 1), phrase).getString("stem")
            val model = compose.runOnUiThread {
                val transparent = SystemBarStyle.dark(Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = transparent, navigationBarStyle = transparent)
                testWalletModel(app, store).also(WalletModel::start)
            }
            compose.setContent { StemTheme { Wallet(model) } }
            field("Password", password)
            click("Unlock")
            val withCkb = !config.getJSONObject("ckb").getString("rpc").endsWith(":1")
            await(model) { it.unlocked && !it.busy && it.stemBalance != null && (!withCkb || it.ckbBalance != null) }
            compose.onNodeWithTag("asset-create-action").performScrollTo().performClick()
            compose.onNodeWithText("Fungible token").assertIsSelected()
            if (config.has("collectible")) compose.onNodeWithText("Collectible").assertIsDisplayed()
            else compose.onNodeWithText("Collectible").assertDoesNotExist()
            field("Name", "Studio Credits")
            field("Symbol", "STUDIO")
            field("Decimals", "0")
            field("Initial amount", "100")
            field("Cumulative cap", "150")
            field("Metadata link", "https://studio.example/credits")
            hideKeyboard()
            compose.onNodeWithText("Create asset").performScrollTo()
            capture("create")
            click("Review creation")
            await(model) { !it.busy && it.plan?.action == Action.STEM_TOKEN_CREATE }
            click("Edit transaction", scroll = true)
            compose.onNodeWithTag("wallet-field:Name").assertTextContains("Studio Credits")
            compose.onNodeWithTag("wallet-field:Cumulative cap").assertTextContains("150")
            click("Review creation")
            await(model) { !it.busy && it.plan?.action == Action.STEM_TOKEN_CREATE }
            compose.onNodeWithText("Initial issuance").assertIsDisplayed()
            compose.onNodeWithText("100 STUDIO / 150 STUDIO").assertIsDisplayed()
            capture("review")
            val reviewed = compose.runOnUiThread { checkNotNull(model.plan).review }
            val reviewedSupply = CappedToken.read(reviewed.getJSONObject("supply"))
            val seed = checkNotNull(reviewedSupply.seed)
            assertEquals(AssetSeed.read(reviewed.getJSONArray("inputs").getJSONObject(0)), seed)
            val controller = checkNotNull(reviewedSupply.controllerTypeHash)
            assertFalse(controller == reviewedSupply.id)
            click("Asset identity", scroll = true)
            compose.onNodeWithContentDescription("Copy Issuance seed Cell").performScrollTo().assertIsDisplayed()
            val created = submit(model, Action.STEM_TOKEN_CREATE)
            val origin = CappedToken.read(JSONObject(checkNotNull(created.supply)))
            assertEquals(seed, origin.seed)
            assertEquals(controller, origin.controllerTypeHash)
            val id = checkNotNull(created.token).id
            click("Asset identity", scroll = true)
            compose.onNodeWithText(seed.reference).performScrollTo().assertIsDisplayed()
            click("Assets", scroll = true)
            compose.onNodeWithTag("asset-filter-tokens").assertIsSelected()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("wallet-library-capped-$id").fetchSemanticsNodes().isNotEmpty() }
            click("View new asset", scroll = true)
            compose.onNodeWithTag("wallet-capped-detail").assertIsDisplayed()
            compose.onNodeWithText("Studio Credits").assertIsDisplayed()
            click("Assets", scroll = true)
            compose.onNodeWithTag("asset-create-action").performScrollTo().performClick()
            compose.onNodeWithTag("wallet-field:Name").assertTextContains("", substring = false)
            click("Assets", scroll = true)
            click("Capped tokens on Stem", scroll = true)

            fun openToken() {
                val tag = "wallet-capped-$id"
                compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag(tag).performScrollTo().performClick()
            }
            openToken()
            click("Asset identity", scroll = true)
            compose.onNodeWithContentDescription("Copy Supply controller Type hash").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Open metadata link").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(seed.reference).performScrollTo().assertIsDisplayed()
            capture("identity")
            click("Manage supply", scroll = true)
            compose.onNodeWithTag("wallet-capped-supply").assertIsDisplayed()
            compose.onNodeWithText("Remaining mint allowance").assertIsDisplayed()
            compose.onNodeWithText("50 STUDIO").assertIsDisplayed()
            val refreshTag = "asset-detail-refresh-action"
            compose.onNodeWithTag(refreshTag).performClick()
            val refreshed = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Assets refreshed")
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag(refreshTag) and refreshed and isEnabled()).fetchSemanticsNodes().size == 1 }
            compose.waitUntil(15_000) { compose.onAllNodesWithText("Available to burn · 100 STUDIO").fetchSemanticsNodes().size == 1 }
            capture("supply-available")
            click("Mint", scroll = true)
            field("Amount in STUDIO", "51")
            hideKeyboard()
            val overLimit = "The amount exceeds the remaining mint allowance."
            compose.onNodeWithTag("wallet-field:Amount in STUDIO")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, overLimit))
            compose.onNodeWithText("Review mint").assertIsNotEnabled()
            capture("mint-over-limit")
            field("Amount in STUDIO", "50")
            hideKeyboard()
            click("Review mint")
            await(model) { !it.busy && it.plan?.action == Action.STEM_TOKEN_MINT }
            click("Edit transaction", scroll = true)
            compose.onNodeWithTag("wallet-field:Amount in STUDIO").assertTextContains("50")
            click("Review mint")
            val minted = submit(model, Action.STEM_TOKEN_MINT)
            val afterMint = CappedToken.read(JSONObject(checkNotNull(minted.supply)))
            assertEquals(seed, afterMint.seed)
            assertEquals(controller, afterMint.controllerTypeHash)
            compose.onNodeWithTag("receipt-return-supply").assertTextContains("Return to supply").assertIsDisplayed().performClick()
            compose.onNodeWithTag("wallet-capped-supply").assertIsDisplayed()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("150 STUDIO / 150 STUDIO").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("150 STUDIO / 150 STUDIO").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Mint").performScrollTo().assertIsNotEnabled()
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("Burn") and isEnabled()).fetchSemanticsNodes().size == 1 }
            click("Burn", scroll = true)
            field("Amount in STUDIO", "20")
            click("Review burn")
            await(model) { !it.busy && it.plan?.action == Action.STEM_TOKEN_BURN }
            capture("burn-review")
            val burned = submit(model, Action.STEM_TOKEN_BURN)
            val state = JSONObject(checkNotNull(burned.supply))
            assertEquals("150", state.getString("issued"))
            assertEquals("20", state.getString("burned"))
            assertEquals("130", state.getString("circulating"))
            compose.onNodeWithTag("receipt-return-supply").assertIsDisplayed()
            capture("burn-return-to-supply")
            compose.onNodeWithTag("receipt-return-supply").performClick()
            compose.onNodeWithTag("wallet-capped-supply").assertIsDisplayed()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("130 STUDIO").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Mint").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText("0 STUDIO").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Manage supply").performScrollTo().assertIsDisplayed()
            capture("supply")
            click("Manage supply", scroll = true)
            click("View activity", scroll = true)
            val burnRow = "chain-STEM-${burned.id}"
            compose.waitUntil(20_000) {
                runCatching { compose.onNodeWithTag("wallet-activity").performScrollToNode(hasTestTag(burnRow)) }.isSuccess
            }
            compose.onNodeWithTag(burnRow).assertTextContains("-20 STUDIO").assertTextContains("Burn token").performClick()
            compose.onNodeWithText("Burn token").assertIsDisplayed()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("activity-net-capacity").fetchSemanticsNodes().size == 1 }
            click("View wallet receipt", scroll = true)
            assertEquals(burned.id, compose.runOnUiThread { model.displayedReceipt()?.id })
            compose.navigateUp("On-chain activity", scroll = true)
            compose.onNodeWithText("View wallet receipt").assertIsDisplayed()
            compose.onNodeWithText("-20 STUDIO").performScrollTo().assertIsDisplayed()
            val supplyCell = hasText("Supply controller Cell updated") and hasClickAction() and
                hasAnyAncestor(hasTestTag("activity-type-0-$controller"))
            compose.onNode(supplyCell).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Unknown asset", substring = true).assertDoesNotExist()
            capture("burn-indexed-activity")
            compose.onNode(supplyCell).performClick()
            compose.onNodeWithText("1 input · 1 output Cells").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(controller).performScrollTo().assertIsDisplayed()
            compose.navigateUp("Activity", scroll = true)
            compose.navigateUp("Asset", scroll = true)
            click("Receive", scroll = true)
            compose.onNodeWithTag("wallet-receive-qr").assertIsDisplayed()
            compose.onNodeWithText("Token Type hash").performScrollTo().assertIsDisplayed()
            capture("receive")
            val offered = runBlocking { model.cappedTokens().single { it.id == id } }
            click("Request an amount", scroll = true)
            field("Requested amount in STUDIO", "30")
            hideKeyboard()
            click("Create payment request")
            compose.onNodeWithTag("wallet-request-amount").assertTextContains("30 STUDIO")
            capture("receive-request")
            click("Token", scroll = true)
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("Send") and isEnabled()).fetchSemanticsNodes().size == 1 }
            click("Send", scroll = true)
            click("Recipients", scroll = true)
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("Recipient") and hasClickAction()).fetchSemanticsNodes().size == 1 }
            click("Recipient")
            compose.onNodeWithTag("wallet-field:Stem recipient").assertTextContains(receiver)
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("wallet-field:Amount in STUDIO").fetchSemanticsNodes().isNotEmpty() }
            val request = PaymentRequest.createToken(config, RecipientChain.STEM, receiver, "30", offered.paymentOption())
            compose.runOnUiThread {
                compose.activity.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("Token request", request.link()))
            }
            click("Paste", scroll = true)
            compose.waitUntil(15_000) { compose.onAllNodesWithText("30 STUDIO").fetchSemanticsNodes().isNotEmpty() }
            click("Type hash", scroll = true)
            compose.onNodeWithText(id).performScrollTo().assertIsDisplayed()
            click("Replace payment details")
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("wallet-field:Amount in STUDIO").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("wallet-field:Amount in STUDIO").assertTextContains("30")
            click("Review transaction")
            val transfer = submit(model, Action.STEM_BATCH)
            assertEquals(PaymentDraftAsset(PaymentAssetKind.CAPPED, id),
                transfer.repeatPaymentTemplate()?.recipients?.single()?.assets?.single())
            checkNotNull(transfer.paymentDraftId).let { draftId ->
                compose.waitUntil(15_000) { WalletFiles(app).paymentDrafts().values.none { it.id == draftId } }
            }
            click("Pay again")
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("wallet-field:Amount in STUDIO").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("wallet-field:Amount in STUDIO").assertTextContains("", substring = false)
            compose.onNodeWithTag("wallet-field:Stem recipient").assertTextContains(receiver)
            click("Back", scroll = true)
            click("Back")

            compose.runOnUiThread { model.selectAccount(1) }
            await(model) { !it.busy && it.accounts.selectedIndex == 1 }
            openToken()
            compose.onNodeWithText("30 STUDIO").assertIsDisplayed()
            compose.onNodeWithText("Manage supply").assertDoesNotExist()
            capture("recipient")
            click("View activity", scroll = true)
            val indexed = "chain-STEM-${transfer.id}"
            compose.waitUntil(15_000) { compose.onAllNodesWithTag(indexed).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(indexed).assertTextContains("+30 STUDIO")
            capture("activity")
            val stored = WalletFiles(app).receipts().find { it.id == burned.id }
            assertEquals(burned.supply, stored?.supply)
            assertFalse(stored?.certified == null)
        } finally {
            phrase.fill(0)
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    private fun submit(model: WalletModel, action: Action): Receipt {
        await(model) { !it.busy && (it.plan?.action == action || it.error != null) }
        val id = compose.runOnUiThread { checkNotNull(model.plan) { model.error.orEmpty() }.review.getString("id") }
        click("Sign and submit")
        await(model) { !it.busy && (it.receipt(id)?.let { result -> result.certified != null || result.rejected != null } == true || it.error != null) }
        return compose.runOnUiThread {
            val receipt = checkNotNull(model.receipt(id)) { model.error.orEmpty() }
            check(receipt.certified != null) { receipt.rejected ?: model.error ?: "The transaction did not certify" }
            assertEquals(id, model.selectedReceipt)
            receipt
        }
    }

    private fun await(model: WalletModel, predicate: (WalletModel) -> Boolean) = compose.waitUntil(35_000) {
        compose.runOnUiThread { predicate(model) }
    }

    private fun field(label: String, text: String) = compose.onNodeWithTag("wallet-field:$label").performScrollTo().performTextReplacement(text)

    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performClick()
    }

    private fun hideKeyboard() {
        val window = compose.activity.window
        val decor = window.decorView
        val ime = WindowInsetsCompat.Type.ime()
        compose.runOnUiThread { WindowCompat.getInsetsController(window, decor).hide(ime) }
        compose.waitUntil(5_000) { compose.runOnUiThread { ViewCompat.getRootWindowInsets(decor)?.isVisible(ime) != true } }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemCappedScreens") != "true") return
        compose.waitForIdle()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            File(instrumentation.targetContext.filesDir, "capped100-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }
}
