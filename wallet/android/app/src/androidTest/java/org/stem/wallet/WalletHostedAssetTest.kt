package org.stem.wallet

import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class WalletHostedAssetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theHostedChainIssuesBurnsAndExchangesTokensAndPublishesACollectible() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val encoded = InstrumentationRegistry.getArguments().getString("stemHostedAssetProfile").orEmpty()
        assumeTrue(encoded.isNotBlank())
        val profile = JSONObject(Base64.decode(encoded, Base64.URL_SAFE).toString(Charsets.UTF_8))
        check(profile.has("capped_token") && profile.has("collectible") && profile.has("intent_lock"))
        check(profile.getJSONObject("stem").getString("https_rpc").startsWith("https://"))
        val directory = kotlin.io.path.createTempDirectory(instrumentation.targetContext.cacheDir.toPath(), "hosted-assets").toFile()
        val app = isolatedApplication(instrumentation.targetContext, directory)
        val store = ViewModelStore()
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val password = "Synthetic hosted wallet password"
        try {
            WalletFiles(app).apply {
                create(phrase, password)
                profile(profile)
                accounts(WalletAccounts.initial.rename(0, "Exchange maker").add("Exchange taker").select(0))
            }
            val taker = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", 1), phrase)
                .getString("stem")
            val model = compose.runOnUiThread { testWalletModel(app, store).also(WalletModel::start) }
            compose.setContent { StemTheme { Wallet(model) } }
            compose.onNodeWithTag("wallet-field:Password").performTextReplacement(password)
            compose.onNodeWithText("Unlock").performClick()
            await(model, "unlock and balance") { it.unlocked && it.stemBalance != null }
            compose.onNodeWithTag("asset-create-action").assertDoesNotExist()
            compose.openAssetOptions()
            compose.onNodeWithTag("asset-create-action").assertTextContains("Create token")
            compose.onNodeWithTag("asset-refresh-action").assertExists()
            compose.onNodeWithTag("asset-create-action").performClick()
            compose.navigateUp("Assets")
            compose.onNodeWithTag("wallet-open-swap").performScrollTo().performClick()
            compose.onNodeWithText("Accept offer").assertExists()
            compose.onNodeWithText("Post offer").assertExists()
            compose.onNodeWithText("Assets").performClick()

            fun tx(action: Action, review: () -> Unit): Receipt {
                compose.runOnUiThread { model.dismissError(); review() }
                await(model, "review ${action.name}") { !it.busy && it.plan?.action == action }
                val plan = compose.runOnUiThread { checkNotNull(model.plan).review }
                val id = plan.getString("id")
                compose.runOnUiThread { model.confirm() }
                await(model, "certify ${action.name}") {
                    val receipt = it.receipt(id)
                    check(receipt?.rejected == null) { receipt?.rejected.orEmpty() }
                    receipt?.certified != null
                }
                val receipt = compose.runOnUiThread { checkNotNull(model.receipt(id)) }
                compose.runOnUiThread { model.showReceipt(null) }
                instrumentation.sendStatus(2, android.os.Bundle().apply { putString("hostedAsset", "$action $id") })
                return receipt
            }
            fun issue(symbol: String): CappedToken {
                val definition = JSONObject().put("name", "Hosted $symbol").put("symbol", symbol)
                    .put("uri", "").put("decimals", 0).put("cap", "100")
                val receipt = tx(Action.STEM_TOKEN_CREATE) {
                    model.reviewCapped(CappedForm(CappedOperation.CREATE, "40", "0.01", definition = definition))
                }
                return CappedToken.read(JSONObject(checkNotNull(receipt.supply)))
            }
            val certifiedTitle = InstrumentationRegistry.getArguments().getString("stemHostedCertifiedTitle")
            if (certifiedTitle != null) {
                val title = runBlocking { model.nativeCollectibles() }.single { it.name == certifiedTitle }
                assertTrue(title.held && title.controls)
                val assets = runBlocking { model.cappedTokens() }
                assertTrue(assets.any { it.symbol == "BETA" && it.balance == "40" })
                fun capture(file: String) {
                    if (InstrumentationRegistry.getArguments().getString("stemCaptureHosted") != "1") return
                    compose.runOnUiThread { compose.activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) }
                    compose.waitForIdle()
                    android.os.SystemClock.sleep(200)
                    val image = instrumentation.uiAutomation.takeScreenshot()
                    try {
                        java.io.File(instrumentation.targetContext.cacheDir, file).outputStream().use {
                            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                        }
                    } finally { image.recycle() }
                }
                fun assertSingleRow(parent: String, vararg controls: String) {
                    val row = compose.onNodeWithTag(parent).performScrollTo().getUnclippedBoundsInRoot()
                    val buttons = controls.map { compose.onNodeWithTag(it).assertIsDisplayed().getUnclippedBoundsInRoot() }
                    for ((tag, button) in controls.zip(buttons)) {
                        val width = (button.right - button.left).value
                        val height = (button.bottom - button.top).value
                        assertTrue("$tag touch target is ${width} × ${height} dp", width >= 47.9f && height >= 47.9f)
                        assertTrue("$tag is outside $parent", button.left >= row.left && button.right <= row.right)
                        assertEquals("$tag is on another line", (row.top + row.bottom).value / 2,
                            (button.top + button.bottom).value / 2, 1f)
                    }
                    assertTrue(buttons.zipWithNext().all { (first, second) -> first.right <= second.left })
                }
                assertSingleRow("asset-home-actions", "wallet-send", "wallet-receive", "wallet-open-swap")
                assertSingleRow("asset-library-controls", "asset-filter-tokens", "asset-filter-collectibles", "asset-search-toggle", "asset-options")
                val networkName = profile.getString("name")
                compose.onNodeWithTag("wallet-account-toolbar").assertIsDisplayed()
                compose.onNodeWithTag("wallet-account-picker").assertTextContains("Exchange maker")
                compose.onNodeWithText("StemKey").assertDoesNotExist()
                compose.onNodeWithText(networkName).assertDoesNotExist()
                compose.onNodeWithText("Tokens & collectibles").assertDoesNotExist()
                compose.onNodeWithText("Balances").assertDoesNotExist()
                capture("stemkey-assets.png")
                compose.openAssetOptions()
                capture("stemkey-asset-options.png")
                compose.onNodeWithTag("asset-create-action").performClick()
                compose.navigateUp("Assets")
                compose.onNodeWithTag("wallet-network-menu").performClick()
                compose.onNodeWithTag("wallet-network-sheet").assertIsDisplayed()
                compose.onNodeWithText(networkName).assertIsDisplayed()
                capture("stemkey-network-sheet.png")
                compose.onNodeWithTag("wallet-network-sheet-settings").performClick()
                compose.onNodeWithTag("wallet-network-settings").assertIsDisplayed()
                compose.navigateUp("Assets")
                compose.onNodeWithTag("wallet-network-sheet").assertDoesNotExist()
                compose.onNodeWithTag("wallet-account-picker").assertTextContains("Exchange maker")
                compose.onNodeWithTag("wallet-network-menu").performClick()
                compose.onNodeWithTag("wallet-network-sheet-settings").performClick()
                compose.onNodeWithTag("wallet-field:CKB RPC URL").assertDoesNotExist()
                compose.onNodeWithText("Advanced network settings").performScrollTo().performClick()
                compose.onNodeWithTag("wallet-field:CKB RPC URL").assertExists()
                compose.navigateUp("Assets")
                await(model, "CKB balance before transfer review") { it.ckbBalance != null }
                compose.onNodeWithTag("wallet-send").performScrollTo().performClick()
                compose.onNodeWithTag("wallet-quick-send").assertIsDisplayed()
                compose.onNodeWithTag("wallet-send-ckb").assertDoesNotExist()
                compose.onNodeWithText("Review transaction").assertIsNotEnabled()
                val stemRecipient = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", 1), phrase)
                val recipientInput = compose.onNodeWithTag("wallet-field:Recipient")
                recipientInput.performTextReplacement(stemRecipient.getString("stem"))
                compose.onNodeWithText("Pay from Stem balance").assertExists()
                recipientInput.performTextReplacement(stemRecipient.getString("ckb"))
                compose.onNodeWithText("Pay from CKB balance").assertExists()
                compose.onNodeWithTag("wallet-field:Amount in CKB").performTextReplacement("100")
                compose.onNodeWithText("Review transaction").performClick()
                await(model, "prepare automatic CKB payment") {
                    !it.busy && it.plan?.action == Action.CKB && it.plan?.recipient == stemRecipient.getString("ckb")
                }
                compose.onNodeWithTag("review-net-debit").assertExists()
                compose.runOnUiThread { model.cancelReview() }
                compose.navigateUp("Assets")
                compose.onNodeWithTag("wallet-receive").performScrollTo().performClick()
                compose.onNodeWithTag("wallet-receive-qr").assertIsDisplayed()
                val ckbReceive = compose.runOnUiThread { model.account?.getString("ckb") }
                compose.onNodeWithText(checkNotNull(ckbReceive)).performScrollTo().assertExists()
                compose.onNodeWithTag("wallet-receive-stem").performScrollTo().performClick()
                val stemReceive = compose.runOnUiThread { model.account?.getString("stem") }
                compose.onNodeWithText(checkNotNull(stemReceive)).performScrollTo().assertExists()
                compose.onNodeWithText(ckbReceive).assertDoesNotExist()
                compose.navigateUp("Assets")
                compose.onNodeWithTag("wallet-tab-settings").performClick()
                compose.onNodeWithTag("wallet-open-spaces").performScrollTo().performClick()
                compose.navigateUp("More")
                compose.onNodeWithTag("wallet-open-apps").performScrollTo().performClick()
                compose.navigateUp("More")
                compose.onNodeWithTag("wallet-tab-assets").performClick()
                compose.onNodeWithTag("asset-filter-collectibles").performScrollTo().performClick()
                compose.waitUntil(15_000) {
                    compose.onAllNodes(hasTestTag("wallet-library-native-${title.id}")).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("wallet-library-native-${title.id}").performScrollTo().performClick()
                compose.onNodeWithTag("wallet-native-collectible-detail").assertExists()
                compose.onNodeWithText("Manage collectible").performScrollTo().assertExists()
                instrumentation.sendStatus(2, android.os.Bundle().apply { putString("verifiedTitle", title.id) })
                return
            }
            val alpha = issue("ALFA")
            val beta = issue("BETA")
            val mint = tx(Action.STEM_TOKEN_MINT) {
                model.reviewCapped(CappedForm(CappedOperation.MINT, "20", "0.01", alpha.id))
            }
            assertEquals("60", JSONObject(checkNotNull(mint.supply)).getString("issued"))
            val burn = tx(Action.STEM_TOKEN_BURN) {
                model.reviewCapped(CappedForm(CappedOperation.BURN, "5", "0.01", alpha.id))
            }
            val supply = JSONObject(checkNotNull(burn.supply))
            assertEquals("60", supply.getString("issued"))
            assertEquals("5", supply.getString("burned"))
            assertEquals("55", supply.getString("circulating"))
            tx(Action.STEM) { model.review(Action.STEM, taker, "3", "0.01") }
            tx(Action.STEM_TOKEN_SEND) {
                model.reviewCapped(CappedForm(CappedOperation.SEND, "12", "0.01", beta.id, recipient = taker))
            }
            val seed = checkNotNull(beta.seed)
            fun post() = tx(Action.STEM_TOKEN_OFFER) {
                model.reviewSwap(TokenSwapForm(TokenSwapOperation.POST, give = alpha.id, giveAmount = "55",
                    wantedSeed = outPoint(seed.transactionId, seed.index), wantedAmount = "12", salt = newSwapSalt()))
            }
            val cancelled = post()
            val cancelledPoint = JSONObject(checkNotNull(cancelled.swap)).getJSONObject("out_point")
            tx(Action.STEM_TOKEN_CANCEL_OFFER) {
                model.reviewSwap(TokenSwapForm(TokenSwapOperation.CANCEL, point = cancelledPoint))
            }
            assertEquals("55", runBlocking { model.cappedTokens() }.single { it.id == alpha.id }.balance)
            val posted = post()
            val document = JSONObject(runBlocking { model.signSwapOffer(posted.id) })
            val point = document.getJSONObject("out_point")
            compose.runOnUiThread { model.selectAccount(1) }
            await(model, "select taker") { it.accounts.selectedIndex == 1 && !it.busy }
            val swapped = tx(Action.STEM_TOKEN_SWAP) {
                model.reviewSwap(TokenSwapForm(TokenSwapOperation.TAKE, point = point, offer = document))
            }
            val terms = JSONObject(checkNotNull(swapped.swap))
            assertEquals("12", terms.getJSONObject("pay").getString("units"))
            assertEquals("55", terms.getJSONObject("receive").getString("units"))
            val received = runBlocking { model.cappedTokens() }
            assertEquals("55", received.single { it.id == alpha.id }.balance)
            assertTrue(received.none { it.id == beta.id && it.balance != "0" })

            compose.runOnUiThread { model.selectAccount(0) }
            await(model, "select maker") { it.accounts.selectedIndex == 0 && !it.busy }
            val maker = runBlocking { model.cappedTokens() }
            assertTrue(maker.none { it.id == alpha.id && it.balance != "0" })
            assertEquals("40", maker.single { it.id == beta.id }.balance)

            val created = tx(Action.STEM_COLLECTIBLE_CREATE) {
                val definition = CollectibleFields("Hosted artwork", "Minted on the public testnet", "", "", "[]").definition()
                model.reviewCollectible(CollectibleForm(CollectibleOperation.CREATE, null, "0.01", "", true, definition, null))
            }
            val title = NativeCollectible.read(JSONObject(checkNotNull(created.collectible)))
            assertTrue(runBlocking { model.nativeCollectibles() }.any { it.id == title.id && it.held && it.controls })
        } finally {
            phrase.fill(0)
            compose.runOnUiThread { store.clear() }
            directory.deleteRecursively()
        }
    }

    private fun await(model: WalletModel, stage: String, predicate: (WalletModel) -> Boolean) {
        compose.waitUntil(conditionDescription = stage, timeoutMillis = 60_000) {
            compose.runOnUiThread {
                check(model.error == null) { "$stage failed: ${model.error}" }
                predicate(model)
            }
        }
    }
}
