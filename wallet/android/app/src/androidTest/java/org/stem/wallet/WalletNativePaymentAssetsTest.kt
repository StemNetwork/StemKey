package org.stem.wallet

import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.LocaleList
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

class WalletNativePaymentAssetsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()
    private val language = mutableStateOf("en")
    private val dark = mutableStateOf(true)

    @Test
    fun standaloneCkbTokenSendsFromHoldingsAndVerifiesItsCodeAtReviewAndSigning() {
        val encoded = InstrumentationRegistry.getArguments().getString("stemStandaloneCkbTokenFixture")
        assumeTrue("Requires wallet_balance_fixture.py --standalone-xudt", encoded != null)
        val profile = testStandaloneCkbTokenProfile(checkNotNull(encoded))
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        withWallet(profile) { model, files, account ->
            val asset = compose.runOnUiThread {
                assertTrue(model.tokens.isEmpty())
                model.ckbPaymentTokens.single()
            }
            val destination = account(1).getString("ckb")
            var id: String? = null
            try {
                await { compose.runOnUiThread { model.ckbBalance != null } }
                compose.chooseAssetNetwork("send", "ckb")
                click("Add asset", scroll = true)
                val option = compose.onNodeWithTag("payment-asset-${asset.id}")
                await { compose.onAllNodes(hasTestTag("payment-asset-${asset.id}")).fetchSemanticsNodes().isNotEmpty() }
                option.assertIsDisplayed().assertTextContains("DEMO")
                tag("payment-asset-${asset.id}")
                awaitField("Amount in DEMO", 1)
                tag("wallet-up-link", scroll = true)

                tag("asset-search-toggle", scroll = true)
                field("Asset name or ID").performTextReplacement("DEMO")
                field("Asset name or ID").performImeAction()
                hideAssetSearchKeyboard()
                awaitText("1 match")
                val holding = hasAnyAncestor(hasTestTag("ckb-holding-${asset.id}"))
                compose.onNode(hasText(shortPaymentAssetHash(asset.id), substring = true) and holding)
                    .performScrollTo().assertIsDisplayed()
                tag("asset-search-toggle", scroll = true)
                awaitText("DEMO")
                click("DEMO", scroll = true)
                awaitText("Available to send · 123.45 DEMO")
                compose.onNodeWithTag("ckb-token-send-${asset.id}").performScrollTo().assertIsDisplayed().assertIsEnabled()
                capture("standalone-xudt-holding-dark-en")
                tag("ckb-token-send-${asset.id}")
                field("CKB recipient", 1).performTextReplacement(destination)
                field("Amount in DEMO", 1).performScrollTo().performTextReplacement("45.67")
                field("Amount in DEMO", 1).performImeAction()
                awaitText("Available · 123.45 DEMO")

                setFixture(rpc, "test_standalone_xudt_code", false)
                click("Review transaction")
                await { compose.runOnUiThread { !model.busy && model.error != null } }
                assertEquals("CKB token code differs from the profile", compose.runOnUiThread { model.error })
                assertNull(compose.runOnUiThread { model.plan })
                setFixture(rpc, "test_standalone_xudt_code", true)
                click("Review transaction")
                val plan = prepared(model, Action.CKB_BATCH)
                val batch = plan.review.getJSONObject("batch")
                val output = batch.getJSONArray("recipients").getJSONObject(0).getJSONArray("outputs").getJSONObject(0)
                assertEquals(asset.id, output.getString("id"))
                assertEquals("4567", output.getString("amount"))
                assertEquals("7778", batch.getJSONArray("token_change").getJSONObject(0).getString("amount"))
                assertEquals(asset.id, plan.payment?.assets?.values?.single()?.typeHash)
                capture("standalone-xudt-review-dark-en")

                val transactionId = plan.review.getString("id").also { id = it }
                setFixture(rpc, "test_receipt_mode", transactionId, "unknown", true)
                setFixture(rpc, "test_submission_ack", true)
                setFixture(rpc, "test_standalone_xudt_code", false)
                click("Sign and submit")
                await { compose.runOnUiThread { !model.busy && model.error != null } }
                assertEquals("CKB token code differs from the profile", compose.runOnUiThread { model.error })
                assertNull(compose.runOnUiThread { model.receipt(transactionId) })
                assertEquals(0, (walletFixtureRpc(rpc, "test_receipt_counts") as JSONObject).getInt("broadcasts"))
                setFixture(rpc, "test_standalone_xudt_code", true)
                click("Sign and submit")
                await { compose.runOnUiThread { !model.busy && model.selectedReceipt == transactionId } }
                assertEquals(1, (walletFixtureRpc(rpc, "test_receipt_counts") as JSONObject).getInt("broadcasts"))
                assertEquals(transactionId, files.receipts().single().id)

                click("Transaction details", scroll = true)
                compose.onNodeWithText(transactionId).assertExists()
                tag("receipt-asset-activity-${asset.id}", scroll = true)
                compose.onNodeWithText("DEMO activity").assertIsDisplayed()
                compose.onNodeWithText("CKB · This account").assertIsDisplayed()
                compose.onNodeWithTag("receipt-$transactionId").assertIsDisplayed().assertTextContains("-45.67 DEMO")
                capture("standalone-xudt-receipt-activity-dark-en")
                click("Back to receipt")
                compose.onNodeWithText(transactionId).assertExists()
                click("Transaction details", scroll = true)

                setFixture(rpc, "test_receipt_mode", transactionId, "committed")
                await {
                    if (compose.runOnUiThread { model.receipt(transactionId)?.ckbConfirmed == true }) true
                    else {
                        if (compose.onAllNodes(hasText("Recheck status") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()) {
                            click("Recheck status", scroll = true)
                        }
                        false
                    }
                }
                compose.runOnUiThread { language.value = "zh-Hant"; dark.value = false }
                compose.onNodeWithTag("receipt-asset-activity-${asset.id}").performScrollTo().assertIsDisplayed()
                capture("standalone-xudt-receipt-light-hant")
                compose.runOnUiThread { language.value = "en"; dark.value = true }
                click("Pay again")
                field("CKB recipient", 1).assertTextContains(destination)
                field("Amount in DEMO", 1).assertTextContains("", substring = false)
            } finally {
                setFixture(rpc, "test_standalone_xudt_code", true)
                id?.let { setFixture(rpc, "test_receipt_mode", it, "unknown", true) }
            }
        }
    }

    @Test
    fun sendsAnOrdinaryCkbCellAlongsideAnAssetAndKeepsBothAmountsInTheReceipt() {
        val encoded = InstrumentationRegistry.getArguments().getString("stemStandaloneCkbTokenFixture")
        assumeTrue("Requires wallet_balance_fixture.py --standalone-xudt", encoded != null)
        val profile = testStandaloneCkbTokenProfile(checkNotNull(encoded))
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        var submittedId: String? = null
        try {
            withWallet(profile) { model, files, account ->
                val asset = compose.runOnUiThread { model.ckbPaymentTokens.single() }
                val destination = account(1).getString("ckb")
                await { compose.runOnUiThread { model.ckbBalance != null } }
                compose.chooseAssetNetwork("send", "ckb")
                field("CKB recipient").performTextReplacement(destination)
                field("Amount in CKB").performTextReplacement("200.5")
                click("Add asset", scroll = true)
                await { compose.onAllNodes(hasTestTag("payment-asset-${asset.id}")).fetchSemanticsNodes().isNotEmpty() }
                tag("payment-asset-${asset.id}")
                tag("batch-separate-ckb-1", scroll = true)
                field("Amount in DEMO", 1).performScrollTo().performTextReplacement("45.67")
                field("Amount in DEMO", 1).performImeAction()
                awaitText("Available · 123.45 DEMO")

                compose.runOnUiThread { language.value = "zh-Hant" }
                field("金額（CKB）", 1).performScrollTo().performTextReplacement("1")
                click("核對交易")
                val minimum = hasText("輸出至少需要 61 CKB。", substring = true)
                await { compose.onAllNodes(minimum).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(minimum).performScrollTo().assertIsDisplayed()
                assertNull(compose.runOnUiThread { model.plan })
                compose.runOnUiThread { language.value = "en" }
                field("Amount in CKB", 1).performScrollTo().performTextReplacement("200.5")
                click("Max", scroll = true)
                await { compose.onAllNodes(hasTestTag("payment-maximum-plain-transfer")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("payment-maximum-plain-transfer").assertTextContains("CKB transfer", substring = true)
                click("Enter amount", scroll = true)
                field("Amount in CKB", 1).assertTextContains("200.5")
                click("Review transaction")
                val plan = prepared(model, Action.CKB_BATCH)
                val batch = plan.review.getJSONObject("batch")
                val row = batch.getJSONArray("recipients").getJSONObject(0)
                val outputs = row.getJSONArray("outputs").objects()
                assertEquals(listOf("capacity", "token"), outputs.map { it.getString("kind") })
                assertEquals("20050000000", outputs[0].getString("capacity"))
                assertEquals("14200000000", outputs[1].getString("capacity"))
                assertEquals(asset.id, outputs[1].getString("id"))
                assertEquals("4567", outputs[1].getString("amount"))
                assertEquals("34250100000", plan.payment?.capacityDebit.toString())

                fun shown(section: String, kind: String, label: String, amount: String) {
                    val rowTag = "recipient-$kind-capacity"
                    val recipient = hasAnyAncestor(hasTestTag("$section-recipient-1"))
                    compose.onNode(hasTestTag(rowTag) and recipient).performScrollTo().assertIsDisplayed()
                    compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag(rowTag)) and recipient).assertIsDisplayed()
                    compose.onNode(hasText(amount) and hasAnyAncestor(hasTestTag(rowTag)) and recipient).assertIsDisplayed()
                }
                shown("review", "plain", "CKB transfer", "200.5 CKB")
                shown("review", "carried", "Carried capacity", "142 CKB")
                capture("separate-ckb-review-dark-en")

                val id = plan.review.getString("id").also { submittedId = it }
                setFixture(rpc, "test_receipt_mode", id, "unknown", true)
                setFixture(rpc, "test_submission_ack", true)
                click("Sign and submit")
                await { compose.runOnUiThread { !model.busy && model.selectedReceipt == id } }
                assertEquals(1, (walletFixtureRpc(rpc, "test_receipt_counts") as JSONObject).getInt("broadcasts"))
                setFixture(rpc, "test_receipt_mode", id, "committed")
                await {
                    if (compose.runOnUiThread { model.receipt(id)?.ckbConfirmed == true }) true
                    else {
                        if (compose.onAllNodes(hasText("Recheck status") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()) {
                            click("Recheck status", scroll = true)
                        }
                        false
                    }
                }
                val stored = files.receipts().single { it.id == id }
                assertEquals(batch.toString(), stored.batch)
                assertEquals("34250100000", stored.paymentAccounting?.capacityDebit.toString())
                compose.runOnUiThread { language.value = "zh-Hant"; dark.value = false }
                shown("receipt", "plain", "轉帳 CKB", "200.5 CKB")
                shown("receipt", "carried", "附帶容量", "142 CKB")
                capture("separate-ckb-receipt-light-hant")
                click("交易詳情", scroll = true)
                compose.onNodeWithText("轉帳 CKB · 200.5 CKB").performScrollTo().assertIsDisplayed()
                compose.onNodeWithText("45.67 DEMO · 142 CKB").performScrollTo().assertIsDisplayed()
            }
        } finally {
            submittedId?.let { setFixture(rpc, "test_receipt_mode", it, "unknown", true) }
        }
    }

    @Test
    fun combinesSelectedStandaloneCkbTokenCellsAndRechecksTheirCode() {
        val encoded = InstrumentationRegistry.getArguments().getString("stemStandaloneCkbTokenFixture")
        assumeTrue("Requires wallet_balance_fixture.py --standalone-xudt", encoded != null)
        val profile = testStandaloneCkbTokenProfile(checkNotNull(encoded))
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        var submittedId: String? = null
        setFixture(rpc, "test_standalone_xudt_extra_holding", 5500)
        try {
            withWallet(profile) { model, files, account ->
                val ledger = Ledgers(profile, account(0))
                val token = ledger.ckbPaymentTokens.single()
                val cells = ledger.consolidationCells(RecipientChain.CKB, emptyList()).available
                val selected = cells.filter { it.assetKey == "token:${token.id}" }
                assertEquals(setOf("12345", "5500"), selected.map { it.assetUnits.toString() }.toSet())
                assertTrue(cells.any { it.assetKey == null })
                assertTrue(cells.all { it.assetKey == null || it.assetKey == "token:${token.id}" })

                await { compose.runOnUiThread { model.ckbBalance != null } }
                click("Manage Cells", scroll = true)
                click("CKB")
                awaitText("0 of 64 selected")
                val list = compose.onNodeWithTag("combine-cell-list")
                selected.forEach { cell ->
                    val cellTag = "funding-cell:${cell.key}"
                    list.performScrollToNode(hasTestTag(cellTag))
                    tag(cellTag)
                }
                compose.onNodeWithText("2 of 64 selected").assertIsDisplayed()
                capture("standalone-xudt-combine-dark-en")

                setFixture(rpc, "test_standalone_xudt_code", false)
                click("Review consolidation")
                await { compose.runOnUiThread { !model.busy && model.error != null } }
                assertEquals("CKB token code differs from the profile", compose.runOnUiThread { model.error })
                assertNull(compose.runOnUiThread { model.plan })
                setFixture(rpc, "test_standalone_xudt_code", true)
                click("Review consolidation")
                val plan = prepared(model, Action.CKB_CONSOLIDATE)
                val summary = plan.review.getJSONObject("consolidation")
                val output = summary.getJSONArray("outputs").objects().single()
                assertEquals(token.id, output.getString("type_hash"))
                assertEquals("17845", output.getString("amount"))
                assertEquals((selected.sumOf(FundingCell::capacity) - 100_000.toBigInteger()).toString(), output.getString("capacity"))
                assertEquals(selected.map(FundingCell::key).toSet(),
                    summary.getJSONArray("input_cells").objects().map { it.getJSONObject("out_point").outPointBytes() }.toSet())
                click("Output Cells", scroll = true)
                compose.onNodeWithText("178.45 DEMO").performScrollTo().assertIsDisplayed()
                capture("standalone-xudt-combine-review-dark-en")

                val id = plan.review.getString("id").also { submittedId = it }
                setFixture(rpc, "test_receipt_mode", id, "unknown", true)
                setFixture(rpc, "test_submission_ack", true)
                setFixture(rpc, "test_standalone_xudt_code", false)
                click("Sign and combine")
                await { compose.runOnUiThread { !model.busy && model.error != null } }
                assertEquals("CKB token code differs from the profile", compose.runOnUiThread { model.error })
                assertEquals(0, (walletFixtureRpc(rpc, "test_receipt_counts") as JSONObject).getInt("broadcasts"))
                assertNull(compose.runOnUiThread { model.receipt(id) })
                setFixture(rpc, "test_standalone_xudt_code", true)
                click("Sign and combine")
                await { compose.runOnUiThread { !model.busy && model.selectedReceipt == id } }
                assertEquals(1, (walletFixtureRpc(rpc, "test_receipt_counts") as JSONObject).getInt("broadcasts"))
                assertEquals(summary.toString(), files.receipts().single { it.id == id }.consolidation)
                setFixture(rpc, "test_receipt_mode", id, "committed")
                await {
                    if (compose.runOnUiThread { model.receipt(id)?.ckbConfirmed == true }) true
                    else {
                        if (compose.onAllNodes(hasText("Recheck status") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()) {
                            click("Recheck status", scroll = true)
                        }
                        false
                    }
                }
                compose.runOnUiThread { language.value = "zh-Hant"; dark.value = false }
                click("輸出 Cell", scroll = true)
                compose.onNodeWithText("178.45 DEMO").performScrollTo().assertIsDisplayed()
                capture("standalone-xudt-combine-receipt-light-hant")
            }
        } finally {
            setFixture(rpc, "test_standalone_xudt_code", true)
            setFixture(rpc, "test_standalone_xudt_extra_holding", 0)
            submittedId?.let { setFixture(rpc, "test_receipt_mode", it, "unknown", true) }
        }
    }

    @Test
    fun previewsTheExactMaximumForAStemPaymentWithTokenChange() {
        val profile = nativeFixtureProfile("stemNativePaymentAssetFixture")
        withWallet(profile) { model, _, account ->
            compose.chooseAssetNetwork("send", "stem")
            click("Add asset", scroll = true)
            awaitText("STUDIO")
            click("STUDIO")
            click("Max", scroll = true)
            awaitText("Enter a valid recipient address to calculate the maximum.")
            compose.onNodeWithText("Review transaction").assertIsNotEnabled()
            field("Stem recipient").performScrollTo().performTextReplacement(account(1).getString("stem"))
            awaitText("Check the asset amounts to calculate the maximum.")
            awaitField("Amount in STUDIO", 1)
            field("Amount in STUDIO", 1).performScrollTo().performTextReplacement("1.25")
            field("Amount in STUDIO", 1).performImeAction()
            awaitText("Token change to this account · 38.75 STUDIO")
            compose.onNodeWithTag("payment-maximum-preview").performScrollTo().assertIsDisplayed()
            val cap = compose.onNodeWithTag("payment-maximum-amount").fetchSemanticsNode()
                .config[SemanticsProperties.Text].single().text
            capture("maximum-capped-dark-en")
            click("Review transaction")
            val plan = prepared(model, Action.STEM_BATCH)
            assertEquals("${capacity(plan.review.getString("amount"))} CKB", cap)
            val payment = plan.review.getJSONObject("batch")
            assertEquals("125", payment.getJSONArray("recipients").getJSONObject(0).getJSONArray("outputs").getJSONObject(0).getString("amount"))
            val change = payment.getJSONArray("token_change").getJSONObject(0)
            assertEquals("3875", change.getString("amount"))
            assertEquals(change.getString("capacity"), plan.review.getString("change"))
        }
    }

    @Test
    fun cappedTokenSendUsesVerifiedAvailableAmount() {
        val profile = nativeFixtureProfile("stemNativePaymentAssetFixture")
        withWallet(profile) { model, files, account ->
            val receiver = account(1).getString("stem")
            awaitText("Studio Credit")
            click("Studio Credit", scroll = true)
            await { compose.onAllNodes(hasTestTag("wallet-capped-detail")).fetchSemanticsNodes().isNotEmpty() }
            click("Send", scroll = true)
            awaitText("Available · 40 STUDIO")
            field("Stem recipient").performTextReplacement(receiver)
            field("Amount in STUDIO").performScrollTo().performTextReplacement("40.01")
            field("Amount in STUDIO").performImeAction()
            compose.onNodeWithText("Amount exceeds the available quantity.").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Review transaction").assertIsNotEnabled()
            click("Use available", scroll = true)
            field("Amount in STUDIO").assertTextContains("40")
            val (scope, saved) = compose.runOnUiThread { model.activePaymentDrafts().single() }
            assertEquals(PaymentAssetKind.CAPPED, scope.assetKind)
            val asset = saved.form.recipients?.single()?.assets?.single()
            assertEquals(scope.asset, asset?.id)
            assertEquals("40", asset?.amount?.text)
            await { runCatching { files.paymentDrafts()[scope] == saved }.getOrDefault(false) }
            tag("wallet-up-link", scroll = true)
            compose.navigateUp("Assets", scroll = true)
            tag("wallet-payment-drafts", scroll = true)
            tag("wallet-draft-${saved.id}", scroll = true)
            awaitText("Available · 40 STUDIO")
            field("Stem recipient").assertTextContains(receiver)
            field("Amount in STUDIO").assertTextContains("40")
            compose.onNodeWithText("Choose Cells").assertExists()
            compose.runOnUiThread { language.value = "zh-Hans" }
            awaitText("可用 · 40 STUDIO")
            compose.onNodeWithText("核对交易").assertIsEnabled()
            capture("capped-shared-send-dark-zh")
            click("核对交易")
            val plan = prepared(model, Action.STEM_BATCH)
            val output = plan.review.getJSONObject("batch").getJSONArray("recipients").getJSONObject(0)
                .getJSONArray("outputs").objects().single { it.getString("kind") == "capped" }
            assertEquals(scope.asset, output.getString("id"))
            assertEquals("4000", output.getString("amount"))
            assertEquals(saved.id, plan.paymentDraftId)
        }
    }

    @Test
    fun collectibleTransferDraftReopensWithArtworkRules() {
        val profile = nativeFixtureProfile("stemNativePaymentAssetFixture")
        withWallet(profile) { model, files, account ->
            val receiver = account(1).getString("stem")
            compose.runOnUiThread { dark.value = false }
            tag("asset-filter-collectibles", scroll = true)
            awaitText("Paper Study")
            click("Paper Study", scroll = true)
            awaitText("Send collectible")
            click("Send collectible")
            awaitText("Review transfer")
            field("Stem recipient").performScrollTo().performTextReplacement(receiver)
            click("Change fee", scroll = true)
            field("Fee in CKB").performScrollTo().performTextReplacement("0.02")
            field("Fee in CKB").performImeAction()
            val (scope, saved) = compose.runOnUiThread { model.activePaymentDrafts().single() }
            assertEquals(PaymentAssetKind.COLLECTIBLE, scope.assetKind)
            await { runCatching { files.paymentDrafts()[scope] == saved }.getOrDefault(false) }
            tag("wallet-up-link", scroll = true)
            compose.navigateUp("Assets", scroll = true)
            tag("wallet-payment-drafts", scroll = true)
            tag("wallet-draft-${saved.id}", scroll = true)
            awaitText("Review transfer")
            field("Stem recipient").assertTextContains(receiver)
            compose.onNodeWithText("The creator keeps content editing permission.").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("payment-discard-draft").assertExists()
            capture("collectible-draft-light-en")
            click("Review transfer")
            val plan = prepared(model, Action.STEM_COLLECTIBLE_SEND)
            assertEquals("2000000", plan.review.getString("fee"))
            assertEquals(scope.asset, plan.review.getJSONObject("collectible").getString("id"))
            assertEquals(saved.id, plan.paymentDraftId)
        }
    }

    @Test
    fun assetDetailsShowWhatCanBeSentWhilePendingInputsRemainHeld() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        val network = "${testHash("01")}/${testHash("04")}"
        val pendingCkb = Receipt(testHash("a7"), Action.CKB, "recipient", "0", "0", network,
            "{}", listOf(outPoint(testHash("3e"), 0)).asJson().toString(), 220)
        val stemPoints = listOf("47", "48", "33", "35", "62").map { outPoint(testHash(it), 0) }
        val pendingStem = Receipt(testHash("a8"), Action.STEM_BATCH, "recipient", "0", "0", network,
            "0x00", stemPoints.asJson().toString(), 84)
        setFixture(rpc, "test_receipt_mode", pendingCkb.id, "unknown", true)
        try {
            withWallet(profile, initialReceipts = listOf(pendingCkb, pendingStem)) { model, _, _ ->
                val token = compose.runOnUiThread { model.tokens.first() }
                compose.runOnUiThread { dark.value = false }
                await { compose.onAllNodes(hasTestTag("wallet-library-token-${token.id}")).fetchSemanticsNodes().isNotEmpty() }
                tag("wallet-library-token-${token.id}", scroll = true)
                awaitText("Available to send · 12.5 TKN")
                awaitText("Available to send · 0 TKN")
                compose.onNodeWithText("139.5 TKN").assertIsDisplayed()
                val stem = hasAnyAncestor(hasTestTag("wallet-token-stem"))
                val ckb = hasAnyAncestor(hasTestTag("wallet-token-ckb"))
                compose.onNode(hasText("Send") and stem).assertIsNotEnabled()
                compose.onNode(hasText("Receive") and stem).assertIsEnabled()
                compose.onNode(hasText("Send") and ckb).assertIsEnabled()
                capture("availability-wrapped-light-en")

                val ckbTip = compose.runOnUiThread { model.ckbIndex }
                setFixture(rpc, "test_receipt_mode", pendingCkb.id, "rejected")
                awaitText("Available to send · 52.5 TKN")
                assertEquals(ckbTip, compose.runOnUiThread { model.ckbIndex })
                compose.navigateUp("Assets")

                awaitText("Studio Credit")
                click("Studio Credit", scroll = true)
                awaitText("Available to send · 0 STUDIO")
                compose.onNode(hasText("40 STUDIO") and hasAnyAncestor(hasTestTag("wallet-capped-held"))).assertIsDisplayed()
                compose.onNodeWithText("Send").assertIsNotEnabled()
                compose.onNodeWithText("Receive").assertIsEnabled()
                compose.runOnUiThread { dark.value = true; language.value = "zh-Hans" }
                awaitText("可发送 · 0 STUDIO")
                capture("availability-capped-dark-zh")
                compose.runOnUiThread { language.value = "en" }
                compose.navigateUp("Assets")

                click("Collectibles", scroll = true)
                awaitText("Paper Study")
                click("Paper Study", scroll = true)
                awaitText("Currently unavailable to send")
                compose.onNodeWithText("Send collectible").assertIsNotEnabled()
                click("Manage collectible", scroll = true)
                compose.onNodeWithText("Burn collectible").assertIsNotEnabled()
                compose.onNodeWithText("Edit artwork content").assertIsEnabled()
                capture("availability-collectible-dark-en")
                compose.navigateUp("Assets")

                awaitText("Letterpress Proof")
                click("Letterpress Proof", scroll = true)
                awaitText("Currently unavailable to send")
                val custody = compose.onNodeWithTag("wallet-spore-custody").assertIsDisplayed()
                    .assertTextContains("Held by this wallet on Stem")
                val send = compose.onNodeWithText("Send Spore on Stem").assertIsDisplayed().assertIsNotEnabled()
                compose.onNodeWithText("Move across chains to CKB").assertIsDisplayed().assertIsNotEnabled()
                awaitText("Workshop edition")
                val preview = compose.onNodeWithTag("wallet-spore-artwork-text").assertIsDisplayed()
                assertTrue(custody.fetchSemanticsNode().boundsInRoot.bottom <= send.fetchSemanticsNode().boundsInRoot.top)
                assertTrue(send.fetchSemanticsNode().boundsInRoot.bottom <= preview.fetchSemanticsNode().boundsInRoot.top)
                compose.onNodeWithTag("wallet-spore-artwork-image").assertDoesNotExist()
                capture("spore-text-dark-en")
                click("View artwork", scroll = true)
                val inViewer = hasAnyAncestor(hasTestTag("wallet-artwork-viewer"))
                await { compose.onAllNodes(hasText("Workshop edition") and inViewer).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(hasText("Workshop edition") and inViewer).assertIsDisplayed()
                click("Close")

                val cover = writeSporeTestCover(File.createTempFile("spore-cover", ".png", test.targetContext.cacheDir))
                try {
                    val route = compose.runOnUiThread { model.spores.single { it.label == "Letterpress Proof" } }
                    compose.runOnUiThread {
                        model.setAssetCover(ShowcaseKind.SPORE, route.id, Uri.fromFile(cover), checkNotNull(model.assetCoverScope()))
                    }
                    await { compose.runOnUiThread { !model.busy && model.assetCover(ShowcaseKind.SPORE, route.id) != null } }
                    await { compose.onAllNodes(hasTestTag("wallet-spore-artwork-image")).fetchSemanticsNodes().isNotEmpty() }
                    compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
                    awaitText("此钱包在 Stem 上持有")
                    compose.onNodeWithTag("wallet-spore-artwork-image").performScrollTo().assertIsDisplayed()
                    compose.onNodeWithText("查看作品").assertIsDisplayed()
                    capture("spore-image-light-zh")
                    tag("wallet-spore-artwork-image", scroll = true)
                    compose.onNode(hasText("放大") and inViewer).assertIsDisplayed().assertIsEnabled()
                    click("链上作品")
                    await { compose.onAllNodes(hasText("Workshop edition") and inViewer).fetchSemanticsNodes().isNotEmpty() }
                    click("关闭")
                } finally {
                    cover.delete()
                    compose.runOnUiThread { language.value = "en" }
                }
                compose.navigateUp("Assets", scroll = true)
                setFixture(rpc, "test_watch_spore_artwork_failure", true)
                try {
                    awaitText("Paper Original")
                    click("Paper Original", scroll = true)
                    awaitText("Artwork unavailable")
                    compose.onNodeWithText("Held by this wallet on CKB").assertIsDisplayed()
                    compose.onNodeWithText("Move across chains to Stem").assertIsDisplayed().assertIsEnabled()
                    compose.onNodeWithTag("wallet-spore-artwork-image").assertDoesNotExist()
                    capture("spore-artwork-unavailable-light-en")
                } finally {
                    setFixture(rpc, "test_watch_spore_artwork_failure", false)
                }
            }
        } finally {
            setFixture(rpc, "test_receipt_mode", pendingCkb.id, "unknown", true)
        }
    }

    @Test
    fun sendsSporesFromBothAssetDetailsAndRestoresTheExactDrafts() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture").apply { getJSONObject("bridge").put("confirmations", 1) }
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        var submitted: String? = null
        val picker = TestDocumentPicker()
        try {
            withWallet(profile, picker = picker) { model, files, account ->
                val receiver = account(1)
                fun openSpore(label: String) {
                    awaitText(label)
                    click(label, scroll = true)
                    await { compose.onAllNodes(hasTestTag("wallet-spore-transfer")).fetchSemanticsNodes().isNotEmpty() }
                }
                fun saved(chain: RecipientChain, route: SporeRoute): SavedPaymentDraft {
                    val (scope, draft) = compose.runOnUiThread { model.activePaymentDrafts().single { it.first.asset == route.id } }
                    assertEquals(chain, scope.chain)
                    assertEquals(PaymentAssetKind.SPORE, scope.assetKind)
                    assertEquals(receiver.getString(chain.profileKey), draft.form.recipients?.single()?.address)
                    assertEquals(listOf(PaymentDraftAsset(PaymentAssetKind.SPORE, route.id)), draft.form.recipients?.single()?.assets)
                    await { runCatching { files.paymentDrafts()[scope] == draft }.getOrDefault(false) }
                    return draft
                }
                fun checkReviewed(plan: Plan, chain: RecipientChain, asset: SporeRoute, draft: SavedPaymentDraft): SporeIdentity {
                    val row = plan.review.getJSONObject("batch").getJSONArray("recipients").getJSONObject(0)
                    assertEquals(receiver.getString(chain.profileKey), row.getString("recipient"))
                    val output = row.getJSONArray("outputs").objects().single()
                    assertEquals("spore", output.getString("kind"))
                    assertEquals(asset.id, output.getString("id"))
                    assertEquals("25000000000", output.getString("capacity"))
                    assertEquals(draft.id, plan.paymentDraftId)
                    assertEquals(asset.paymentOption(chain).typeHash, plan.payment?.assets?.get(PaymentAssetKind.SPORE to asset.id)?.typeHash)
                    val identity = SporeIdentity.read(output.getJSONObject("spore"))
                    assertEquals(asset.originalTypeHash, identity.typeHash)
                    assertEquals("text/plain", identity.contentType)
                    return identity
                }

                compose.runOnUiThread { dark.value = false }
                tag("asset-filter-collectibles", scroll = true)
                val (original, mapped) = compose.runOnUiThread { model.spores }
                openSpore(original.label)
                awaitText("Held by this wallet on CKB")
                val send = compose.onNodeWithText("Send Spore on CKB").assertIsDisplayed().assertIsEnabled()
                val crossChain = compose.onNodeWithTag("wallet-spore-cross-chain").assertIsDisplayed().assertIsEnabled()
                    .assertTextContains("Move across chains to Stem").assertTextContains("CKB → Stem")
                assertTrue(send.fetchSemanticsNode().boundsInRoot.bottom <= crossChain.fetchSemanticsNode().boundsInRoot.top)
                awaitText("Workshop edition")
                capture("spore-actions-ckb-light-en")
                click("Send Spore on CKB", scroll = true)
                val ckbRecipient = field("CKB recipient")
                val spore = compose.onNodeWithTag("batch-spore-${original.id}").assertIsDisplayed()
                assertTrue(spore.fetchSemanticsNode().boundsInRoot.bottom <= ckbRecipient.fetchSemanticsNode().boundsInRoot.top)
                val wrongChain = "This is a Stem address. Enter a CKB address for this payment."
                fun rejectedAddress() {
                    compose.onNodeWithText(wrongChain).performScrollTo().assertIsDisplayed()
                    compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsNotEnabled()
                    assertTrue(compose.runOnUiThread { model.plan == null })
                }
                field("Amount in CKB").performScrollTo().performTextReplacement("0")
                ckbRecipient.performScrollTo().performTextReplacement(receiver.getString("stem"))
                rejectedAddress()
                capture("spore-wrong-chain-ckb-light-en")
                ckbRecipient.performTextReplacement(receiver.getString("ckb"))
                compose.runOnUiThread {
                    val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
                    clipboard.setPrimaryClip(ClipData.newPlainText("Wrong-chain address", receiver.getString("stem")))
                }
                click("Paste", scroll = true)
                rejectedAddress()
                ckbRecipient.performTextReplacement(receiver.getString("ckb"))
                val qrFile = File.createTempFile("wrong-chain-", ".png", test.targetContext.cacheDir)
                val bitmap = WalletQr.bitmap(receiver.getString("stem"))
                try {
                    qrFile.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    click("Scan QR", scroll = true)
                    picker.result = Uri.fromFile(qrFile)
                    click("Choose QR image")
                    awaitText(wrongChain)
                    rejectedAddress()
                    assertEquals(1, picker.launches)
                    field("Amount in CKB").assertTextContains("0")
                    spore.assertIsDisplayed()
                } finally {
                    bitmap.recycle()
                    qrFile.delete()
                }
                field("CKB recipient").performTextReplacement(receiver.getString("ckb"))
                compose.onNodeWithText(original.label).performScrollTo().assertIsDisplayed()
                field("Amount in CKB").performImeAction()
                val ckbDraft = saved(RecipientChain.CKB, original)
                capture("spore-direct-ckb-light-en")
                tag("wallet-up-link", scroll = true)
                awaitText("Held by this wallet on CKB")
                compose.navigateUp("Assets", scroll = true)

                openSpore(mapped.label)
                awaitText("Held by this wallet on Stem")
                compose.runOnUiThread { dark.value = true; language.value = "zh-Hans" }
                awaitText("此钱包在 Stem 上持有")
                compose.onNodeWithTag("wallet-spore-cross-chain").assertIsDisplayed().assertIsEnabled()
                    .assertTextContains("跨链转移到 CKB").assertTextContains("Stem → CKB")
                awaitText("Workshop edition")
                capture("spore-actions-stem-dark-zh")
                click("在 Stem 发送 Spore", scroll = true)
                compose.runOnUiThread { language.value = "en" }
                field("Stem recipient").performTextReplacement(receiver.getString("stem"))
                field("Amount in CKB").performImeAction()
                val stemDraft = saved(RecipientChain.STEM, mapped)
                compose.runOnUiThread { dark.value = true; language.value = "zh-Hans" }
                awaitText("同链发送 · Stem")
                compose.onNodeWithText(mapped.label).performScrollTo().assertIsDisplayed()
                capture("spore-direct-stem-dark-zh")
                click("核对交易")
                val stem = prepared(model, Action.STEM_BATCH)
                val mappedIdentity = checkReviewed(stem, RecipientChain.STEM, mapped, stemDraft)
                compose.onNodeWithText("${mapped.label} · 在 Stem 发送").assertIsDisplayed()
                compose.onNodeWithText("随 Spore 转出的容量 250 CKB").performScrollTo().assertIsDisplayed()
                click("交易详情", scroll = true)
                compose.onNodeWithText(mappedIdentity.contentHash).performScrollTo().assertIsDisplayed()
                click("编辑交易", scroll = true)
                tag("wallet-up-link", scroll = true)
                compose.runOnUiThread { language.value = "en" }
                compose.navigateUp("Assets", scroll = true)

                setFixture(rpc, "test_watch_stem_spore_spent", true)
                tag("wallet-payment-drafts", scroll = true)
                compose.onNodeWithTag("wallet-draft-${stemDraft.id}").performScrollTo().assertTextContains(mapped.label, substring = true)
                tag("wallet-draft-${stemDraft.id}", scroll = true)
                awaitText("Currently unavailable to send")
                compose.onNodeWithText("Review transaction").assertIsNotEnabled()
                field("Amount in CKB").performScrollTo()
                compose.onNodeWithTag("batch-find-unavailable-spore").assertIsDisplayed()
                    .assertTextContains("${mapped.label} can’t be sent on Stem right now")
                capture("spore-unavailable-draft-dark-en")
                tag("batch-find-unavailable-spore")
                compose.onNodeWithText("Currently unavailable to send").assertIsDisplayed()
                tag("wallet-up-link", scroll = true)
                setFixture(rpc, "test_watch_stem_spore_spent", false)

                compose.runOnUiThread { dark.value = false }
                compose.onNodeWithTag("wallet-draft-${ckbDraft.id}").performScrollTo().assertTextContains(original.label, substring = true)
                tag("wallet-draft-${ckbDraft.id}", scroll = true)
                field("CKB recipient").assertTextContains(receiver.getString("ckb"))
                click("Review transaction")
                val ckb = prepared(model, Action.CKB_BATCH)
                val identity = checkReviewed(ckb, RecipientChain.CKB, original, ckbDraft)
                compose.onNodeWithText("${original.label} · Send on CKB").assertIsDisplayed()
                compose.onNodeWithText("Capacity sent with the Spore: 250 CKB").performScrollTo().assertIsDisplayed()
                capture("spore-review-summary-ckb-light-en")
                assertEquals(mappedIdentity.contentHash, identity.contentHash)
                click("Transaction details", scroll = true)
                compose.onNodeWithText(identity.contentHash).performScrollTo().assertIsDisplayed()
                capture("spore-reviewed-identity-light-en")
                val id = ckb.review.getString("id")
                submitted = id
                assertEquals(true, walletFixtureRpc(rpc, "test_receipt_mode", id, "unknown", true))
                assertEquals(true, walletFixtureRpc(rpc, "test_submission_ack", true))
                click("Sign and submit")
                await { compose.runOnUiThread { !model.busy && model.receipt(id)?.submitted == true } }
                await { runCatching { files.paymentDrafts().values.none { it.id == ckbDraft.id } }.getOrDefault(false) }
                assertTrue(files.paymentDrafts().values.any { it.id == stemDraft.id })
                assertEquals(true, walletFixtureRpc(rpc, "test_receipt_mode", id, "committed"))
                if (compose.runOnUiThread { model.receipt(id)?.ckbConfirmed == false } &&
                    compose.onAllNodes(hasText("Recheck status") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()) {
                    click("Recheck status", scroll = true)
                }
                await { compose.runOnUiThread { model.receipt(id)?.ckbConfirmed == true } }
                assertEquals(ckb.review.getJSONObject("batch").toString(), files.receipts().single { it.id == id }.batch)
                compose.onNodeWithTag("wallet-milestone:CKB confirmed").performScrollTo().assertIsDisplayed()
                compose.onNodeWithText("${original.label} · Send on CKB").assertIsDisplayed()
                compose.onNodeWithText("Capacity sent with the Spore: 250 CKB").performScrollTo().assertIsDisplayed()
                compose.onNode(hasText(original.label) and hasAnyAncestor(hasTestTag("receipt-recipient-1"))).performScrollTo().assertIsDisplayed()
                capture("spore-confirmed-ckb-light-en")
                click("New payment to this address", scroll = true)
                compose.onNodeWithText("Recipient address filled in. Choose an amount or add assets.").assertIsDisplayed()
                field("CKB recipient").assertTextContains(receiver.getString("ckb"))
                compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsNotEnabled()
                val newDraft = compose.runOnUiThread {
                    model.activePaymentDrafts().single { it.first.slot?.origin == PaymentDraftOrigin.RECEIPT }
                }
                assertEquals(null, newDraft.first.asset)
                assertEquals(null, newDraft.second.form.recipients)
                assertEquals(receiver.getString("ckb"), newDraft.second.form.recipient)
                capture("spore-new-payment-light-en")
            }
        } finally {
            setFixture(rpc, "test_watch_stem_spore_spent", false)
            submitted?.let {
                walletFixtureRpc(rpc, "test_submission_ack", false)
                walletFixtureRpc(rpc, "test_receipt_mode", it, "unknown", true)
            }
        }
    }

    @Test
    fun sendsNativeAndWrappedAssetsThroughTheSameBatchReview() {
        val profile = nativeFixtureProfile("stemNativePaymentAssetFixture")
        withWallet(profile) { model, _, account ->
            val wrapped = compose.runOnUiThread { model.tokens.first() }
            click("Asset tools", scroll = true)
            click("Bridge", scroll = true)
            val capacity = compose.onNode(hasText("CKB capacity") and hasClickAction()).assertIsDisplayed()
            assertEquals("Choose bridge asset", capacity.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
            capacity.performSemanticsAction(SemanticsActions.OnClick)
            val wrappedLabel = "${wrapped.symbol} · ${shortAssetId(wrapped.id)}"
            compose.onNodeWithText(wrappedLabel).performSemanticsAction(SemanticsActions.OnClick)
            val selected = compose.onNode(hasText(wrappedLabel) and hasClickAction()).assertIsDisplayed()
            assertEquals("Choose bridge asset", selected.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
            selected.performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("CKB capacity").performSemanticsAction(SemanticsActions.OnClick)
            compose.runOnUiThread { dark.value = false }
            compose.onNodeWithText("Intercell messages").performScrollTo().assertIsDisplayed()
            capture("bridge-en")
            compose.runOnUiThread {
                dark.value = true
                language.value = "zh-Hans"
            }
            compose.onNodeWithText("Intercell 消息").performScrollTo().assertIsDisplayed()
            capture("bridge-zh")
            compose.runOnUiThread {
                dark.value = false
                language.value = "en"
            }
            compose.navigateUp("Assets", scroll = true)
            click("Manage Cells", scroll = true)
            await { compose.onAllNodes(hasText("Loading Cells…")).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("combine-cell-list").performScrollToNode(hasText("Refresh Cells"))
            compose.onNode(hasText("Refresh Cells") and hasClickAction()).assertIsDisplayed()
            capture("refresh-en")
            compose.runOnUiThread {
                dark.value = true
                language.value = "zh-Hans"
            }
            compose.onNodeWithText("合并 Cell").assertIsDisplayed()
            compose.onNode(hasText("刷新 Cell") and hasClickAction()).assertIsDisplayed()
            capture("refresh-zh")
            compose.runOnUiThread { language.value = "en" }
            compose.navigateUp("Assets")
            compose.chooseAssetNetwork("send", "stem")
            field("Stem recipient").performTextReplacement(account(1).getString("stem"))
            click("Add asset", scroll = true)
            awaitText("STUDIO")
            awaitText("Paper Study")
            compose.onNodeWithTag("payment-asset-${wrapped.id}").assertIsDisplayed()
            capture("picker-en")
            compose.runOnUiThread { language.value = "zh-Hans" }
            field("搜索名称或 Type 哈希").assertIsDisplayed()
            capture("picker-zh")
            compose.runOnUiThread { language.value = "en" }
            field("Search by name or Type hash").performTextReplacement("Studio Credit")
            await { compose.onAllNodes(hasText("Paper Study")).fetchSemanticsNodes().isEmpty() }
            click("STUDIO")
            awaitField("Amount in STUDIO", 1)
            field("Amount in STUDIO", 1).performTextReplacement("1.25")
            tag("batch-add-asset-1", scroll = true)
            awaitText("Paper Study")
            click("Paper Study")
            click("Add recipient", scroll = true)
            val removeRecipient = compose.onNodeWithTag("batch-remove-recipient-2")
            removeRecipient.assertContentDescriptionEquals("Remove recipient 2")
            compose.runOnUiThread { language.value = "zh-Hans" }
            removeRecipient.assertContentDescriptionEquals("移除第 2 位收款人")
            compose.runOnUiThread { language.value = "en" }
            field("Stem recipient", 2).performScrollTo().performTextReplacement(account(2).getString("stem"))
            tag("batch-add-asset-2", scroll = true)
            await { compose.onAllNodes(hasTestTag("payment-asset-${wrapped.id}")).fetchSemanticsNodes().isNotEmpty() }
            field("Search by name or Type hash").performTextReplacement("Paper Study")
            awaitText("No matching assets.")
            field("Search by name or Type hash").performTextReplacement("")
            await { compose.onAllNodes(hasTestTag("payment-asset-${wrapped.id}")).fetchSemanticsNodes().isNotEmpty() }
            tag("payment-asset-${wrapped.id}")
            field("Amount in TKN", 2).performScrollTo().performTextReplacement("1.2")
            tag("batch-add-asset-2", scroll = true)
            await { compose.onAllNodes(hasText("STUDIO") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            click("STUDIO")
            awaitField("Amount in STUDIO", 2)
            field("Amount in STUDIO", 2).performScrollTo().performTextReplacement("2.5")
            click("Review transaction")
            await { compose.runOnUiThread { !model.busy } }
            val plan = compose.runOnUiThread { checkNotNull(model.plan) { model.error.orEmpty() } }
            val batch = plan.review.getJSONObject("batch")
            val outputs = batch.getJSONArray("recipients").objects().map { it.getJSONArray("outputs").objects() }
            assertEquals(listOf(listOf("capped", "collectible"), listOf("token", "capped")), outputs.map { group -> group.map { it.getString("kind") } })
            assertEquals("12000000000", outputs[0][1].getString("capacity"))
            assertEquals(listOf("375", "1", "120"), plan.payment?.assetDebits?.map { it.units.toString() })
            assertEquals(2, batch.getJSONArray("asset_references").length())
            compose.onNodeWithText("−3.75 STUDIO").assertIsDisplayed()
            compose.onNodeWithText("−1 Collectible").assertIsDisplayed()
            val funding = checkNotNull(plan.payment?.funding)
            val inputs = checkNotNull(funding.details)
            assertEquals(null, inputs.mode)
            assertTrue(inputs.inputs.any { it.typed })
            assertEquals(plan.review.getJSONArray("inputs").length(), inputs.inputs.size)
            capture("review-en")
            click("Funding Cells", scroll = true)
            compose.onNodeWithText("Automatic selection").performScrollTo().assertIsDisplayed()
            val inputTotal = "${capacity(inputs.totalCapacity.toString())} CKB"
            compose.onNodeWithText(inputTotal).performScrollTo().assertIsDisplayed()
            for (number in 1..inputs.inputs.size) {
                compose.onNodeWithContentDescription("Copy input outpoint $number").assertExists()
            }
            compose.onNodeWithText(funding.inputOutpoints.last()).performScrollTo().assertIsDisplayed()
            capture("funding-en")
            compose.runOnUiThread { language.value = "zh-Hans" }
            compose.onNodeWithContentDescription("复制第 ${inputs.inputs.size} 个输入引用").assertExists()
            compose.onNodeWithText(funding.inputOutpoints.last()).performScrollTo().assertIsDisplayed()
            capture("funding-zh")
            click("付款 Cell", scroll = true)
            compose.onNodeWithText("−1 收藏品").assertIsDisplayed()
            capture("review-zh")
            val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
            setMetadataChanged(rpc, true)
            try {
                click("签名并提交")
                await { compose.runOnUiThread { !model.busy } }
                compose.runOnUiThread {
                    assertEquals("Stem asset metadata changed since review", model.error)
                    assertEquals(plan, model.plan)
                    assertTrue(model.receipts.isEmpty())
                }
            } finally {
                setMetadataChanged(rpc, false)
            }
            click("签名并提交")
            await { compose.runOnUiThread { !model.busy } }
            val receipt = compose.runOnUiThread { checkNotNull(model.receipts.firstOrNull()) { model.error.orEmpty() } }
            assertEquals(Action.STEM_BATCH, receipt.action)
            assertEquals(plan.review.getString("id"), receipt.id)
            assertTrue(receipt.transaction.isNotBlank())
            assertEquals(funding, receipt.paymentAccounting?.funding)
        }
    }

    @Test
    fun readOnlyCkbTokenKeepsPublicBalanceActivityAndReceiveOnTheWatchedAddress() {
        val encoded = InstrumentationRegistry.getArguments().getString("stemStandaloneCkbTokenFixture")
        assumeTrue("Requires wallet_balance_fixture.py --standalone-xudt", encoded != null)
        val profile = testStandaloneCkbTokenProfile(checkNotNull(encoded))
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        withWallet(profile) { model, _, account ->
            val watch = account(1)
            val address = watch.getString("ckb")
            val lock = watch.getJSONObject("ckb_lock")
            val owner = lock.getString("args")
            val signingOwner = account(0).getJSONObject("ckb_lock").getString("args")
            assertFalse(owner == signingOwner)
            val token = compose.runOnUiThread { model.ckbPaymentTokens.single() }
            val unknown = JSONObject().put("code_hash", testHash("ab")).put("hash_type", "type").put("args", testHash("cd"))
            val otherType = NativeWallet.run("ckb_script_hash", unknown).toString()
            val watchAssets = compose.onNodeWithTag("watch-assets")
            val holding = "watch-holding-${token.id}"
            val duplicate = "ckb-holding-${token.id}"
            val invalid = "Some assets could not be checked. Last known holdings are shown where available."
            val body = JSONObject().put("version", "0x0").put("cell_deps", JSONArray()).put("header_deps", JSONArray())
                .put("inputs", JSONArray()).put("outputs", JSONArray(listOf(
                    JSONObject().put("capacity", "0x6fc23ac00").put("lock", lock).put("type", token.type))))
                .put("outputs_data", JSONArray(listOf("0x39300000000000000000000000000000"))).put("witnesses", JSONArray())
            val tx = NativeWallet.run("ckb_transaction_hash", body).toString()
            val reference = JSONObject().put("id", tx).put("cells", JSONArray(listOf(listOf("output", "0x0"))))
            val feed = JSONObject().put("accounts", JSONObject().put(owner, JSONArray(listOf(reference))))
                .put("transactions", JSONObject().put(tx, body))
            fun setHolding(units: Int, unavailable: Boolean = false) =
                setFixture(rpc, "test_standalone_xudt_holding", owner, units, unavailable)
            fun show(label: String) {
                awaitText(label)
                watchAssets.performScrollToNode(hasTestTag(holding))
                compose.onNodeWithText(label).assertIsDisplayed()
            }
            try {
                setHolding(12_345)
                setFixture(rpc, "test_activity_feed", feed)
                compose.runOnUiThread { model.addWatchedAccount("Public treasury", RecipientChain.CKB, address) }
                await { compose.runOnUiThread { !model.busy && model.watchedAccounts.size == 1 } }
                compose.runOnUiThread { model.openWatchedAccount(model.watchedAccounts.single().key) }
                await { compose.runOnUiThread { !model.busy && model.watchSession?.entry?.address == address } }
                show("123.45 DEMO")
                watchAssets.performScrollToNode(hasTestTag("ckb-holding-$otherType"))
                compose.onNodeWithTag("ckb-holding-$otherType").assertIsDisplayed()
                compose.onNodeWithTag(duplicate).assertDoesNotExist()
                watchAssets.performScrollToNode(hasTestTag(holding))
                click("123.45 DEMO", scroll = true)
                val receive = "watch-token-receive-${token.id}"
                compose.onNodeWithTag(receive).performScrollTo().assertIsDisplayed()
                compose.onNodeWithTag("wallet-send").assertDoesNotExist()
                capture("watch-standalone-xudt-dark-en")
                tag(receive)
                compose.onNodeWithText("CKB · Public treasury · Read-only").assertIsDisplayed()
                click("Request an amount", scroll = true)
                field("Requested amount in DEMO").performTextReplacement("2.5")
                click("Create payment request")
                compose.runOnUiThread { language.value = "zh-Hant"; dark.value = false }
                compose.onNodeWithTag("wallet-request-amount").assertTextContains("2.5 DEMO")
                capture("watch-standalone-xudt-request-light-hant")
                compose.runOnUiThread { language.value = "en"; dark.value = true }
                click("Copy payment link")
                val request = PaymentRequest.read(compose.runOnUiThread {
                    val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
                    checkNotNull(clipboard.primaryClip).getItemAt(0).text.toString()
                })
                assertEquals(address, request.recipient)
                assertEquals(token.id, request.token?.typeHash)
                assertEquals("250", request.token?.units.toString())
                compose.navigateUp("Assets", scroll = true)

                watchAssets.performScrollToNode(hasTestTag(holding))
                if (compose.onAllNodes(hasTestTag(receive)).fetchSemanticsNodes().isEmpty()) click("123.45 DEMO", scroll = true)
                click("View asset activity", scroll = true)
                awaitText("+123.45 DEMO")
                compose.onNodeWithTag("chain-CKB-$tx").assertIsDisplayed()
                // Wait for Android's clipboard preview to leave the screen.
                capture("watch-standalone-xudt-history-dark-en", settleMillis = 8_000)
                tag("chain-CKB-$tx")
                awaitText("+300 CKB")
                val detail = hasText("+123.45 DEMO") and hasAnyAncestor(hasTestTag("activity-net-change"))
                compose.onNode(detail).assertIsDisplayed()
                compose.navigateUp("Activity", scroll = true)
                tag("wallet-tab-assets")

                setHolding(25_000, unavailable = true)
                watchAssets.performScrollToIndex(0)
                click("Refresh")
                awaitText(invalid)
                show("123.45 DEMO")
                compose.onNodeWithTag(duplicate).assertDoesNotExist()
                setHolding(25_000)
                watchAssets.performScrollToIndex(0)
                click("Refresh")
                show("250 DEMO")
                compose.onNodeWithText(invalid).assertDoesNotExist()
                setHolding(0)
                watchAssets.performScrollToIndex(0)
                click("Refresh")
                await { compose.onAllNodes(hasTestTag(holding)).fetchSemanticsNodes().isEmpty() }
                click("Receive", scroll = true)
                click("Choose asset", scroll = true)
                tag("wallet-receive-asset-${token.id}", scroll = true)
                compose.onNodeWithText("Receive DEMO").assertIsDisplayed()
                compose.onNodeWithText("CKB · Public treasury · Read-only").assertIsDisplayed()
                compose.runOnUiThread {
                    assertNull(model.plan)
                    assertTrue(model.activePaymentDrafts().isEmpty())
                    assertTrue(model.receipts.isEmpty())
                }
            } finally {
                setFixture(rpc, "test_standalone_xudt_holding", signingOwner, 12_345, false)
                assertEquals(true, walletFixtureRpc(rpc, "test_activity_feed", JSONObject.NULL))
            }
        }
    }

    @Test
    fun readOnlyAccountsShowPublicHoldingsAndOpenAssetActivity() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        withWallet(profile) { model, _, account ->
            fun openWatch(name: String, chain: RecipientChain, index: Int) {
                val address = account(index).getString(chain.profileKey)
                compose.runOnUiThread { model.addWatchedAccount(name, chain, address) }
                await { compose.runOnUiThread { model.watchedAccounts.any { it.name == name } && !model.busy } }
                compose.runOnUiThread { model.openWatchedAccount(model.watchedAccounts.first { it.name == name }.key) }
                await { compose.runOnUiThread { model.watchSession?.entry?.name == name && !model.busy } }
            }

            openWatch("Watched Studio", RecipientChain.STEM, 0)
            val token = "Studio Credit · 40 STUDIO"
            awaitText(token)
            awaitText("Paper Study")
            awaitText("Letterpress Proof")
            compose.onNodeWithText("Paper Original").assertDoesNotExist()
            val identities = compose.runOnUiThread { model.tokens.map { shortAssetId(it.wrappedTypeHash) } }
            assertEquals(2, identities.size)
            for (identity in identities) compose.onNodeWithText(identity).assertIsDisplayed()
            capture("watch-holdings-en")
            compose.runOnUiThread { language.value = "zh-Hans" }
            awaitText("收藏品")
            capture("watch-holdings-zh")
            compose.runOnUiThread { language.value = "en" }
            click(token, scroll = true)
            compose.onNodeWithText("Type hash").performScrollTo().assertIsDisplayed()
            click("View asset activity", scroll = true)
            awaitText("+40 STUDIO")
            compose.runOnUiThread {
                assertEquals("STUDIO", model.watchedActivityBrowser.assetFilter?.asset?.label)
                assertTrue(model.receipts.isEmpty())
            }
            capture("watch-activity-en")
            val indexed = "chain-STEM-${testHash("63")}" // fixture tag 99
            tag(indexed)
            val net = hasAnyAncestor(hasTestTag("activity-net-change"))
            val netCapacity = hasAnyAncestor(hasTestTag("activity-net-capacity"))
            awaitText("+25 CKB")
            compose.onNode(hasText("+40 STUDIO") and net).assertIsDisplayed()
            compose.onNode(hasText("+25 CKB") and netCapacity).assertIsDisplayed()
            compose.onNodeWithText("Studio Credit · +40 STUDIO").assertDoesNotExist()
            capture("transaction-capacity-stem-en")
            compose.runOnUiThread { language.value = "zh-Hans" }
            awaitText("净容量变化")
            capture("transaction-capacity-stem-zh")
            compose.onNodeWithText("供应控制 Cell 已更新").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("未知资产 · 1 个输入 Cell · 1 个输出 Cell").performScrollTo().assertIsDisplayed()
            capture("transaction-protocol-stem-zh")
            compose.runOnUiThread { language.value = "en" }
            compose.onNodeWithText("-7.25 TKN").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Unknown asset · 1 input · 1 output Cells").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Supply controller Cell updated").performScrollTo().assertIsDisplayed()
            capture("transaction-assets-stem-en")
            compose.navigateUp("Activity", scroll = true)
            tag("wallet-tab-assets")

            fixtureFlag(rpc, "test_watch_asset_failure", true)
            try {
                click("Refresh", scroll = true)
                awaitText("Some assets could not be checked. Last known holdings are shown where available.")
                compose.onNodeWithText(token).performScrollTo().assertIsDisplayed()
                compose.runOnUiThread { language.value = "zh-Hans" }
                awaitText("部分资产暂时无法查询。已有的持仓继续显示上次结果。")
                capture("watch-retained-zh")
            } finally {
                fixtureFlag(rpc, "test_watch_asset_failure", false)
                compose.runOnUiThread { language.value = "en" }
            }
            click("Refresh", scroll = true)
            await { compose.onAllNodes(hasText("Some assets could not be checked.", substring = true)).fetchSemanticsNodes().isEmpty() }
            openWatch("Watched CKB", RecipientChain.CKB, 0)
            awaitText("139.5 TKN")
            awaitText("Paper Original")
            compose.onNodeWithText("Letterpress Proof").assertDoesNotExist()
            compose.onNodeWithText(token).assertDoesNotExist()
            capture("watch-ckb-en")
            openWatch("Other CKB", RecipientChain.CKB, 1)
            awaitText("139.5 TKN")
            compose.onNodeWithText("Paper Original").assertDoesNotExist()
        }
    }

    @Test
    fun discoversUnconfiguredCkbTypesForTheExactOwnerAndShowsCellHistory() {
        val profile = nativeFixtureProfile("stemCkbTypedFixture")
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        val type = JSONObject().put("code_hash", testHash("ab")).put("hash_type", "type").put("args", testHash("cd"))
        val typeHash = NativeWallet.run("ckb_script_hash", type).toString()
        val hashLabel = shortAssetId(typeHash)
        val group = "ckb-holding-$typeHash"
        val accounts = WalletAccounts.initial.rename(0, "Studio").add("Reserve").select(0)
        val network = profile.getJSONObject("ckb").getString("genesis") + "/" + profile.getJSONObject("stem").getString("genesis")
        withWallet(profile, accounts) { model, files, account ->
            val lock = account(0).getJSONObject("ckb_lock")
            fun output(shannons: Long) = JSONObject().put("capacity", "0x${shannons.toString(16)}").put("lock", lock).put("type", type)
            val body = JSONObject().put("version", "0x0").put("cell_deps", JSONArray()).put("header_deps", JSONArray())
                .put("inputs", JSONArray()).put("outputs", JSONArray(listOf(output(25_000_000_000), output(30_000_000_000))))
                .put("outputs_data", JSONArray(listOf("0x", "0x28230000000000000000000000000000"))).put("witnesses", JSONArray())
            val tx = NativeWallet.run("ckb_transaction_hash", body).toString()
            val indexRow = JSONObject().put("id", tx).put("cells", JSONArray(listOf(listOf("output", "0x0"), listOf("output", "0x1"))))
            val feed = JSONObject().put("accounts", JSONObject().put(lock.getString("args"), JSONArray(listOf(indexRow))))
                .put("transactions", JSONObject().put(tx, body))
            walletFixtureRpc(rpc, "test_activity_feed", feed)
            val timeline = compose.onNodeWithTag("wallet-activity")
            val assetOption = "activity-asset-option-$typeHash"
            fun enterActivitySearch(query: String) {
                compose.setActivityFiltersVisible(true)
                timeline.performScrollToNode(hasTestTag("wallet-field:Find activity"))
                field("Find activity").performTextReplacement(query)
                hideAssetSearchKeyboard()
            }
            fun findType() {
                await { compose.onAllNodes(hasTestTag(assetOption)).fetchSemanticsNodes().isNotEmpty() }
                timeline.performScrollToNode(hasTestTag(assetOption))
                compose.onNodeWithTag(assetOption).assertTextContains("Cell type · CKB").assertIsDisplayed()
            }
            try {
                awaitText(hashLabel)
                val scope = hasAnyAncestor(hasTestTag(group))
                compose.onNode(hasText("2 Cells · 550 CKB") and scope).performScrollTo().assertIsDisplayed()
                compose.runOnUiThread {
                    val ckb = model.tokens.first().id
                    val spore = model.spores.first().originalTypeHash
                    assertTrue(ckb != typeHash && spore != typeHash)
                }
                for (known in compose.runOnUiThread { model.tokens.map { it.id } + model.spores.map { it.originalTypeHash } }) {
                    compose.onNodeWithTag("ckb-holding-$known").assertDoesNotExist()
                }
                tag("asset-search-toggle", scroll = true)
                field("Asset name or ID").performTextReplacement(typeHash)
                hideAssetSearchKeyboard()
                click(hashLabel, scroll = true)
                compose.onNode(hasText(typeHash) and scope).performScrollTo().assertIsDisplayed()
                click("Type script", scroll = true)
                compose.onNode(hasText(testHash("ab")) and scope).performScrollTo().assertIsDisplayed()
                click("Type script", scroll = true)
                click("View Cells", scroll = true)
                compose.onNodeWithText("${testHash("18")} #0").performScrollTo().assertIsDisplayed()
                click("View Cells", scroll = true)
                tag("ckb-holding-pin-$typeHash", scroll = true)
                await { compose.runOnUiThread { !model.busy && typeHash in model.pinnedAssets(ShowcaseKind.CKB_TYPE) } }
                assertEquals(setOf(typeHash), files.showcase().pinned(network, 0, ShowcaseKind.CKB_TYPE))
                assertEquals(emptySet<String>(), files.showcase().pinned(network, 1, ShowcaseKind.CKB_TYPE))
                compose.onNodeWithTag("ckb-holding-activity-$typeHash").performScrollTo().assertIsDisplayed()
                capture("ckb-typed-signing-dark-en")
                tag("ckb-holding-activity-$typeHash")
                awaitText("+2 Cells")
                compose.onNodeWithText("Same-type Cell activity").assertIsDisplayed()
                compose.onNodeWithTag("chain-CKB-$tx").assertIsDisplayed()
                capture("ckb-typed-activity-dark-en")
                compose.navigateUp("Assets")
                tag("asset-search-toggle", scroll = true)
                tag("asset-filter-pinned", scroll = true)
                compose.onNodeWithTag(group).performScrollTo().assertIsDisplayed()
                val bridgeToken = compose.runOnUiThread { model.tokens.first().id }
                compose.onNodeWithTag("wallet-library-token-$bridgeToken").assertDoesNotExist()
                compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
                compose.onNodeWithTag(group).performScrollTo().assertIsDisplayed()
                capture("ckb-type-pinned-light-zh")
                compose.runOnUiThread { language.value = "en"; dark.value = true; model.lock() }
                field("Password").performTextReplacement(PASSWORD)
                click("Unlock")
                await { compose.runOnUiThread { model.unlocked && !model.busy && typeHash in model.pinnedAssets(ShowcaseKind.CKB_TYPE) } }
                compose.runOnUiThread { model.selectAccount(1) }
                await { compose.runOnUiThread { !model.busy && model.accounts.selectedIndex == 1 } }
                assertEquals(emptySet<String>(), compose.runOnUiThread { model.pinnedAssets(ShowcaseKind.CKB_TYPE) })
                tag("wallet-tab-activity")
                compose.chooseActivityFilter("activity-filter-ckb", keepOpen = true)
                enterActivitySearch(typeHash.take(12))
                awaitText("No matching assets.")
                compose.onNodeWithTag(assetOption).assertDoesNotExist()
                compose.chooseActivityFilter("activity-scope-all", keepOpen = true)
                findType()
                capture("ckb-type-search-all-dark-en")
                tag(assetOption)
                awaitText("+2 Cells")
                compose.onNodeWithText("Same-type Cell activity").assertIsDisplayed()
                compose.onNodeWithTag("chain-CKB-$tx").assertIsDisplayed()

                fun watch(index: Int) {
                    val name = "CKB watch $index"
                    compose.runOnUiThread { model.addWatchedAccount(name, RecipientChain.CKB, account(index).getString("ckb")) }
                    await { compose.runOnUiThread { model.watchedAccounts.any { it.name == name } && !model.busy } }
                    compose.runOnUiThread { model.openWatchedAccount(model.watchedAccounts.first { it.name == name }.key) }
                    await { compose.runOnUiThread { model.watchSession?.entry?.name == name && !model.busy } }
                }
                watch(0)
                awaitText("139.5 TKN")
                val list = compose.onNodeWithTag("watch-assets")
                list.performScrollToNode(hasTestTag(group))
                compose.onNode(hasText("2 Cells · 550 CKB") and scope).assertIsDisplayed()
                compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
                list.performScrollToNode(hasTestTag(group))
                compose.onNode(hasText("2 个 Cell · 550 CKB") and scope).assertIsDisplayed()
                capture("ckb-typed-watched-light-zh")
                compose.runOnUiThread { language.value = "en"; dark.value = true }
                click(hashLabel)
                list.performScrollToNode(hasTestTag("ckb-holding-activity-$typeHash"))
                tag("ckb-holding-activity-$typeHash")
                awaitText("+2 Cells")
                compose.onNodeWithText("Same-type Cell activity").assertIsDisplayed()
                enterActivitySearch(typeHash)
                findType()
                compose.onNodeWithTag("activity-search-transaction").assertExists()
                tag(assetOption)
                awaitText("+2 Cells")
                watch(1)
                awaitText("139.5 TKN")
                list.performScrollToNode(hasText(account(1).getString("ckb")))
                compose.onNodeWithTag(group).assertDoesNotExist()
            } finally {
                walletFixtureRpc(rpc, "test_activity_feed", JSONObject.NULL)
            }
        }
    }

    @Test
    fun spentCkbTypeKeepsItsHistoryAndReturnsToTheOriginalTransaction() {
        val profile = nativeFixtureProfile("stemCkbTypedFixture")
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        val type = JSONObject().put("code_hash", testHash("ab")).put("hash_type", "type").put("args", testHash("cd"))
        val typeHash = NativeWallet.run("ckb_script_hash", type).toString()
        withWallet(profile) { model, _, account ->
            val owner = account(0)
            val lock = owner.getJSONObject("ckb_lock")
            fun output(shannons: Long, recipient: JSONObject = lock) = JSONObject()
                .put("capacity", "0x${shannons.toString(16)}").put("lock", recipient).put("type", type)
            fun transaction(outputs: List<JSONObject>, inputs: List<JSONObject> = emptyList()) = JSONObject()
                .put("version", "0x0").put("cell_deps", JSONArray()).put("header_deps", JSONArray())
                .put("inputs", JSONArray(inputs.map { JSONObject().put("previous_output", it).put("since", "0x0") }))
                .put("outputs", JSONArray(outputs)).put("outputs_data", JSONArray(outputs.map { "0x00".padEnd(34, '0') }))
                .put("witnesses", JSONArray())
            fun id(tx: JSONObject) = NativeWallet.run("ckb_transaction_hash", tx).toString()
            val origin = transaction(listOf(output(25_000_000_000), output(30_000_000_000)))
            val received = id(origin)
            val spend = transaction(listOf(output(54_999_900_000, account(1).getJSONObject("ckb_lock"))),
                listOf(outPoint(received), outPoint(received, 1)))
            val sent = id(spend)
            fun entry(id: String, direction: String) = JSONObject().put("id", id)
                .put("cells", JSONArray(listOf(listOf(direction, "0x0"), listOf(direction, "0x1"))))
            val feed = JSONObject()
                .put("accounts", JSONObject().put(lock.getString("args"), JSONArray(listOf(entry(sent, "input"), entry(received, "output")))))
                .put("transactions", JSONObject().put(sent, spend).put(received, origin))
            val spentRow = "chain-CKB-$sent"
            val receivedRow = "chain-CKB-$received"
            val historyButton = "activity-type-history-0-$typeHash"
            val typeOption = "activity-asset-option-$typeHash"
            val list = compose.onNodeWithTag("wallet-activity")
            fun search(value: String) {
                compose.setActivityFiltersVisible(true)
                list.performScrollToNode(hasTestTag("wallet-field:Find activity"))
                field("Find activity").performTextReplacement(value)
                hideAssetSearchKeyboard()
            }
            fun selectTransaction() {
                await { compose.onAllNodes(hasTestTag(spentRow)).fetchSemanticsNodes().isNotEmpty() }
                list.performScrollToNode(hasTestTag(spentRow))
                tag(spentRow)
                awaitText("Unknown asset · 2 input · 0 output Cells")
                compose.onNodeWithText(typeHash).assertDoesNotExist()
                compose.onNodeWithTag(historyButton).performScrollTo()
                    .assertTextContains("View same-type Cell activity").assertIsDisplayed()
            }
            fun assertBothChanges() {
                awaitText("+2 Cells")
                compose.onNodeWithTag(receivedRow).assertTextContains("+2 Cells")
                compose.onNodeWithTag(spentRow).assertTextContains("-2 Cells")
            }
            fixtureFlag(rpc, "test_ckb_typed_spent", true)
            walletFixtureRpc(rpc, "test_activity_feed", feed)
            try {
                assertTrue(runBlocking { model.ckbTypedHoldings() }.none { it.hash == typeHash })
                tag("wallet-tab-activity")
                compose.chooseActivityFilter("activity-filter-ckb", keepOpen = true)
                search(typeHash.take(12))
                awaitText("No matching assets.")
                search(sent)
                list.performScrollToNode(hasTestTag("activity-search-transaction"))
                tag("activity-search-transaction")
                selectTransaction()
                compose.onNodeWithTag(historyButton).performScrollTo().assertIsDisplayed()
                capture("spent-ckb-transaction-dark-en")
                tag(historyButton)
                assertBothChanges()
                compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
                awaitText("同类型 Cell 动态")
                capture("spent-ckb-history-light-zh")
                compose.runOnUiThread { language.value = "en"; dark.value = true }
                tag(receivedRow)
                awaitText(received)
                compose.navigateUp("Activity", scroll = true)
                list.performScrollToNode(hasText("Transaction") and hasTestTag("wallet-up-link"))
                compose.navigateUp("Transaction")
                compose.onNodeWithTag(historyButton).assertIsDisplayed()
                compose.onNodeWithText(sent).performScrollTo().assertIsDisplayed()
                compose.navigateUp("Activity", scroll = true)
                compose.onNodeWithTag("activity-active-transaction-id").assertTextContains(sent)
                compose.onNodeWithTag(receivedRow).assertDoesNotExist()
                search(typeHash.take(12))
                await { compose.onAllNodes(hasTestTag(typeOption)).fetchSemanticsNodes().isNotEmpty() }
                list.performScrollToNode(hasTestTag(typeOption))
                tag(typeOption)
                assertBothChanges()

                val name = "Spent type watch"
                compose.runOnUiThread { model.addWatchedAccount(name, RecipientChain.CKB, owner.getString("ckb")) }
                await { compose.runOnUiThread { !model.busy && model.watchedAccounts.any { it.name == name } } }
                compose.runOnUiThread { model.openWatchedAccount(model.watchedAccounts.single { it.name == name }.key) }
                await { compose.runOnUiThread { !model.busy && model.watchSession?.entry?.name == name } }
                awaitText("139.5 TKN")
                compose.onNodeWithTag("ckb-holding-$typeHash").assertDoesNotExist()
                tag("wallet-tab-activity")
                selectTransaction()
                tag(historyButton, scroll = true)
                assertBothChanges()
                compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithTag(historyButton).assertIsDisplayed()
                compose.navigateUp("Activity", scroll = true)
                search(typeHash.take(12))
                await { compose.onAllNodes(hasTestTag(typeOption)).fetchSemanticsNodes().isNotEmpty() }
                tag(typeOption)
                assertBothChanges()
            } finally {
                walletFixtureRpc(rpc, "test_activity_feed", JSONObject.NULL)
                fixtureFlag(rpc, "test_ckb_typed_spent", false)
            }
        }
    }

    @Test
    fun pastesAnExactCkbTypeScriptAndFindsOlderActivityWithoutHoldings() {
        val profile = nativeFixtureProfile("stemCkbTypedFixture")
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        val type = JSONObject().put("code_hash", testHash("ab")).put("hash_type", "type").put("args", testHash("cd"))
        val extension = JSONObject(type.toString()).put("args", type.getString("args") + "ee")
        val typeHash = NativeWallet.run("ckb_script_hash", type).toString()
        val accounts = WalletAccounts.initial.rename(0, "Studio").add("Reserve").select(0)
        withWallet(profile, accounts) { model, _, account ->
            val owner = account(0).getJSONObject("ckb_lock")
            val reserve = account(1).getJSONObject("ckb_lock")
            val bodies = JSONObject()
            val blocks = JSONObject()
            val older = "0xd1"
            fun output(lock: JSONObject, script: JSONObject, capacity: Long = 25_000_000_000) = JSONObject()
                .put("capacity", "0x${capacity.toString(16)}").put("lock", lock).put("type", script)
            fun record(height: String, outputs: List<JSONObject>, inputs: List<JSONObject> = emptyList()): String {
                val tx = JSONObject().put("version", "0x0").put("cell_deps", JSONArray()).put("header_deps", JSONArray())
                    .put("inputs", JSONArray(inputs.map { JSONObject().put("previous_output", it).put("since", "0x0") }))
                    .put("outputs", JSONArray(outputs)).put("outputs_data", JSONArray(outputs.map { "0x" })).put("witnesses", JSONArray())
                val id = NativeWallet.run("ckb_transaction_hash", tx).toString()
                bodies.put(id, tx)
                blocks.put(id, height)
                return id
            }
            fun indexRow(id: String, direction: String, count: Int = 1) = JSONObject()
                .put("id", id).put("height", blocks.getString(id))
                .put("cells", JSONArray(List(count) { index -> listOf(direction, "0x${index.toString(16)}") }))
            fun page(rows: List<JSONObject>, next: String = "0x") = JSONObject().put("entries", JSONArray(rows)).put("next", next)
            val falseMatches = List(16) { index -> record("0xd3", listOf(output(owner, extension, 25_000_000_000L + index))) }
            val received = record(older, listOf(output(owner, type), output(owner, extension)))
            val sent = record(older, listOf(output(reserve, type), output(reserve, extension)),
                listOf(outPoint(received), outPoint(received, 1)))
            val ownerPages = JSONObject().put("start", page(falseMatches.map { indexRow(it, "output") }, "0x23"))
                .put("0x23", page(listOf(indexRow(sent, "input", 2), indexRow(received, "output", 2))))
            val reservePages = JSONObject().put("start", page(listOf(indexRow(sent, "output", 2))))
            val feed = JSONObject().put("accounts", JSONObject()).put("type", type)
                .put("typed_pages", JSONObject().put(owner.getString("args"), ownerPages).put(reserve.getString("args"), reservePages))
                .put("transactions", bodies).put("blocks", blocks)
            val activity = compose.onNodeWithTag("wallet-activity")
            val sentTag = "chain-CKB-$sent"
            val receivedTag = "chain-CKB-$received"
            fun openScriptSearch() {
                compose.setActivityFiltersVisible(true)
                activity.performScrollToNode(hasTestTag("activity-find-ckb-script"))
                tag("activity-find-ckb-script")
            }
            fun setClipboard(text: String) = compose.runOnUiThread {
                compose.activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Type script", text))
            }
            fixtureFlag(rpc, "test_ckb_typed_spent", true)
            walletFixtureRpc(rpc, "test_activity_feed", feed)
            try {
                assertTrue(runBlocking { model.ckbTypedHoldings() }.none { it.hash == typeHash })
                tag("wallet-tab-activity")
                compose.chooseActivityFilter("activity-scope-all", keepOpen = true)
                openScriptSearch()
                compose.onNodeWithTag("activity-ckb-script-input").performTextReplacement(typeHash)
                click("Search Cell activity", scroll = true)
                awaitText("Enter a Type script with valid code_hash, hash_type and args fields.")
                compose.onNodeWithTag("activity-active-asset").assertDoesNotExist()
                setClipboard(type.toString(2))
                click("Paste", scroll = true)
                capture("ckb-script-entry-dark-en", settleMillis = 8_000)
                click("Search Cell activity", scroll = true)
                awaitText("+1 Cell")
                activity.performScrollToNode(hasTestTag(sentTag))
                compose.onNodeWithTag(sentTag).assertTextContains("0 Cells")
                compose.onNodeWithTag(receivedTag).assertTextContains("+1 Cell")
                for (id in falseMatches) compose.onNodeWithTag("chain-CKB-$id").assertDoesNotExist()
                compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
                awaitText("Cell 类型")
                capture("ckb-script-history-light-zh")
                compose.runOnUiThread { language.value = "en"; dark.value = true }
                tag(sentTag)
                val first = hasAnyAncestor(hasTestTag("activity-account-change-0"))
                val second = hasAnyAncestor(hasTestTag("activity-account-change-1"))
                compose.onNode(hasText("-1 Cell") and first).assertIsDisplayed()
                compose.onNode(hasText("+1 Cell") and second).assertIsDisplayed()
                compose.onNodeWithText(typeHash).performScrollTo().assertIsDisplayed()
                click("Copy Type script", scroll = true)
                val copied = compose.runOnUiThread {
                    compose.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text.toString()
                }
                assertEquals(typeHash, activityFromCkbTypeScript(copied).id)
                compose.navigateUp("Activity", scroll = true)
                compose.onNodeWithTag(sentTag).assertTextContains("0 Cells")

                val watched = "Script search watch"
                compose.runOnUiThread { model.addWatchedAccount(watched, RecipientChain.CKB, account(0).getString("ckb")) }
                await { compose.runOnUiThread { !model.busy && model.watchedAccounts.any { it.name == watched } } }
                compose.runOnUiThread { model.openWatchedAccount(model.watchedAccounts.single { it.name == watched }.key) }
                await { compose.runOnUiThread { !model.busy && model.watchSession?.entry?.name == watched } }
                tag("wallet-tab-activity")
                openScriptSearch()
                click("Paste", scroll = true)
                click("Search Cell activity", scroll = true)
                awaitText("-1 Cell")
                activity.performScrollToNode(hasTestTag(sentTag))
                compose.onNodeWithTag(sentTag).assertTextContains("-1 Cell")
            } finally {
                walletFixtureRpc(rpc, "test_activity_feed", JSONObject.NULL)
                fixtureFlag(rpc, "test_ckb_typed_spent", false)
            }
        }
    }

    @Test
    fun cappedRequestUsesVerifiedMetadataEvenBeforeThePayerOwnsTheToken() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        val accounts = WalletAccounts.initial.rename(0, "Studio").add("Payer").select(0)
        withWallet(profile, accounts) { model, _, account ->
            val token = runBlocking { model.cappedTokens().single { it.symbol == "STUDIO" } }
            awaitText(token.name)
            tag("wallet-library-capped-${token.id}", scroll = true)
            click("Receive", scroll = true)
            click("Request an amount", scroll = true)
            field("Requested amount in STUDIO").performTextReplacement("2.751")
            compose.onNode(hasText("Create payment request") and hasClickAction()).assertIsNotEnabled()
            field("Requested amount in STUDIO").performTextReplacement("2.75")
            hideAssetSearchKeyboard()
            click("Create payment request")
            compose.onNodeWithTag("wallet-request-amount").assertTextContains("2.75 STUDIO")
            compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
            compose.onNodeWithTag("wallet-request-amount").assertTextContains("2.75 STUDIO")
            capture("capped-request-receive-light-zh")
            compose.runOnUiThread { language.value = "en"; dark.value = true }
            click("Copy payment link")
            val wire = compose.runOnUiThread {
                val board = compose.activity.getSystemService(ClipboardManager::class.java)
                checkNotNull(board.primaryClip).getItemAt(0).text.toString()
            }
            val raw = PaymentRequest.read(wire)
            assertEquals(RecipientChain.STEM, raw.chain)
            assertEquals(account(0).getString("stem"), raw.recipient)
            assertEquals(token.id, raw.token?.typeHash)
            assertEquals("275", raw.token?.units.toString())
            compose.navigateUp("Token", scroll = true)
            compose.navigateUp("Assets", scroll = true)
            tag("wallet-tab-settings")
            val balance = compose.onNodeWithTag("wallet-payment-request-balance")
            compose.runOnUiThread { model.queuePaymentLink(wire) }
            click("Review request")
            awaitText("40 STUDIO")
            balance.assertTextContains("40 STUDIO")
            compose.onNodeWithTag("wallet-payment-request-confirm").assertTextContains("Create payment draft").assertIsEnabled()
            compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
            awaitText("付款账户")
            capture("capped-request-funded-light-zh", settleMillis = 8_000)
            compose.runOnUiThread { language.value = "en"; dark.value = true }
            click("Cancel")
            compose.runOnUiThread { model.selectAccount(1) }
            await { compose.runOnUiThread { !model.busy && model.accounts.selectedIndex == 1 } }
            assertTrue(runBlocking { model.cappedTokens().isEmpty() })
            val resolved = runBlocking { model.readPaymentLink(wire) }
            assertEquals(PaymentAssetKind.CAPPED, resolved.token?.option?.kind)
            assertEquals("2.75", resolved.amount)
            assertEquals("0.01", resolved.newDraft().fee.text)
            assertTrue(runBlocking { runCatching { model.readPaymentLink(wire.replace(token.id, testHash("ee"))) }.isFailure })

            try {
                fixtureFlag(rpc, "test_watch_asset_failure", true)
                click("Review request")
                awaitText("Couldn’t verify the requested token. Try again.")
                compose.onNodeWithTag("wallet-payment-request-confirm").assertDoesNotExist()
                assertEquals(wire, compose.runOnUiThread { model.pendingPaymentLink })
                fixtureFlag(rpc, "test_watch_asset_failure", false)
                // Fail the payer's balance scan after its metadata scan. The recipient's scan uses a different lock.
                walletFixtureRpc(rpc, "test_capped_scan_failure_after", account(1).getString("stem_lock_hash"), 1)
                click("Retry request check")
                awaitText("Balance couldn’t be checked")
                balance.assertTextContains("Balance couldn’t be checked")
                compose.onNodeWithTag("wallet-payment-request-confirm").assertTextContains("Save payment draft").assertIsEnabled()
                capture("capped-request-balance-unavailable-dark-en")
                click("Retry balance check", scroll = true)
                awaitText("0 STUDIO")
                balance.assertTextContains("0 STUDIO").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
                val review = hasAnyAncestor(hasTestTag("wallet-payment-request-review"))
                compose.onNode(hasText("Payer") and review).assertIsDisplayed()
                compose.onNode(hasText("2.75 STUDIO") and review).assertIsDisplayed()
                compose.onNode(hasText(token.name) and review).assertIsDisplayed()
                compose.onNode(hasText(token.id) and review).assertDoesNotExist()
                capture("capped-request-review-dark-en")
                click("Type hash", scroll = true)
                compose.onNode(hasText(token.id) and review).performScrollTo().assertIsDisplayed()
                click("Save payment draft")
            } finally {
                fixtureFlag(rpc, "test_watch_asset_failure", false)
                walletFixtureRpc(rpc, "test_capped_scan_failure_after", JSONObject.NULL)
            }
            await { compose.runOnUiThread { model.activePaymentDrafts().isNotEmpty() } }
            val draft = compose.runOnUiThread { model.activePaymentDrafts().single().second.form }
            assertEquals("0.01", draft.fee.text)
            val row = checkNotNull(draft.recipients).single()
            assertEquals(raw.recipient, row.address)
            assertEquals(listOf(PaymentDraftAsset(PaymentAssetKind.CAPPED, token.id, DecimalInput("2.75"))), row.assets)
            assertTrue(compose.runOnUiThread { model.activeReceipts().isEmpty() })
        }
    }

    @Test
    fun pendingRequestResumesAfterImportingItsNetwork() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        val genesis = testHash("a7")
        val requestedProfile = JSONObject(profile.toString()).apply {
            put("name", "Request test network")
            getJSONObject("ckb").put("genesis", genesis)
            remove("bridge") // The fixture bridge policy pins the original CKB genesis.
        }
        val picker = TestDocumentPicker()
        withWallet(profile, picker = picker) { model, _, account ->
            val request = PaymentRequest.create(requestedProfile, RecipientChain.CKB, account(1).getString("ckb"), "70")
            compose.runOnUiThread { model.queuePaymentLink(request.link()) }
            click("Review request")
            awaitText("This request belongs to a different CKB network")
            compose.onNodeWithTag("wallet-payment-request-confirm").assertDoesNotExist()
            capture("request-network-mismatch-dark-en")
            click("Open network settings")
            compose.onNodeWithTag("wallet-network-settings").assertIsDisplayed()
            assertEquals(request.link(), compose.runOnUiThread { model.pendingPaymentLink })
            assertTrue(compose.runOnUiThread { model.activePaymentDrafts().isEmpty() })
            val file = File.createTempFile("wallet-request-network", ".json", compose.activity.cacheDir)
            try {
                file.writeText(requestedProfile.toString())
                picker.result = Uri.fromFile(file)
                walletFixtureRpc(rpc, "test_ckb_genesis", genesis)
                click("Import network profile", scroll = true)
                await {
                    compose.runOnUiThread { !model.busy && (model.profile?.optString("name") == "Request test network" || model.error != null) } ||
                        compose.onAllNodes(hasText("Couldn’t open the file.")).fetchSemanticsNodes().isNotEmpty()
                }
                compose.runOnUiThread {
                    assertEquals(model.error, "Request test network", model.profile?.optString("name"))
                }
                compose.navigateUp("Payment request", scroll = true)
                awaitText("70 CKB")
                compose.onNodeWithText("CKB · Request test network").assertIsDisplayed()
                assertEquals(request.link(), compose.runOnUiThread { model.pendingPaymentLink })
                click("Create payment draft")
                await { compose.runOnUiThread { model.activePaymentDrafts().singleOrNull()?.second?.form?.recipient == request.recipient } }
            } finally {
                file.delete()
                walletFixtureRpc(rpc, "test_ckb_genesis", JSONObject.NULL)
            }
        }
    }

    @Test
    fun assetLibrarySearchDistinguishesSameNamedTokensAndCollectibles() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture").apply {
            getJSONObject("bridge").getJSONArray("spores").getJSONObject(0).put("label", "Paper Study")
        }
        withWallet(profile) { model, _, _ ->
            val tokens = model.tokens.filter { it.symbol == "TKN" }
            assertEquals(2, tokens.size)
            val target = tokens.last()
            fun search(value: String, label: String = "Asset name or ID") {
                field(label).performScrollTo().performTextReplacement(value)
                field(label).performImeAction()
                hideAssetSearchKeyboard()
            }
            tag("asset-search-toggle", scroll = true)
            search("TKN")
            awaitText("2 matches")
            for (asset in tokens) {
                compose.onNodeWithTag("wallet-library-token-${asset.id}").performScrollTo()
                    .assertTextContains("CKB · ${shortAssetId(asset.id)}")
                compose.onNodeWithContentDescription("CKB · Type hash · ${asset.id}", useUnmergedTree = true).assertExists()
            }
            compose.onNodeWithTag("asset-search-match-count").performScrollTo()
            capture("library-same-symbol-search-dark-en")

            search(target.wrappedTypeHash)
            awaitText("1 match")
            val chosen = "wallet-library-token-${target.id}"
            compose.onNodeWithTag(chosen).performScrollTo()
                .assertTextContains("Stem · ${shortAssetId(target.wrappedTypeHash)}")
            compose.onNodeWithTag("wallet-library-token-${tokens.first().id}").assertDoesNotExist()
            tag(chosen, scroll = true)
            click("Asset identity", scroll = true)
            compose.onNodeWithText(target.wrappedTypeHash).performScrollTo().assertIsDisplayed()
            compose.navigateUp("Assets", scroll = true)
            field("Asset name or ID").performScrollTo().assertTextContains(target.wrappedTypeHash)
            compose.onNodeWithTag(chosen).performScrollTo().assertIsDisplayed()

            tag("asset-filter-collectibles", scroll = true)
            search("Paper Study")
            awaitText("2 matches")
            val spore = model.spores.single { it.label == "Paper Study" }
            val native = runBlocking { model.nativeCollectibles().single { it.name == "Paper Study" } }
            val sporeRow = "wallet-library-spore-${spore.id}"
            val nativeRow = "wallet-library-native-${native.id}"
            compose.onNodeWithTag(sporeRow).performScrollTo()
                .assertTextContains("CKB · ${shortAssetId(spore.originalTypeHash)}")
            compose.onNodeWithTag(nativeRow).performScrollTo()
                .assertTextContains("Stem · ${shortAssetId(native.id)}")
            compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
            compose.onNodeWithTag("asset-search-match-count").performScrollTo().assertTextContains("2 项匹配")
            capture("library-same-name-collectibles-light-hans")
            tag(nativeRow, scroll = true)
            compose.navigateUp("资产", scroll = true)
            field("资产名称或 ID").performScrollTo().assertTextContains("Paper Study")
            compose.onNodeWithTag("asset-filter-collectibles").assertIsSelected()
            compose.onNodeWithTag(sporeRow).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag(nativeRow).performScrollTo().assertIsDisplayed()
            field("资产名称或 ID").performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription("清除搜索").performSemanticsAction(SemanticsActions.OnClick)
            field("资产名称或 ID").assertIsDisplayed()
            compose.onNodeWithContentDescription("清除搜索").assertDoesNotExist()
            compose.onNodeWithTag("asset-search-toggle").performScrollTo().assertTextContains("关闭搜索")
            tag("asset-search-toggle")
            field("资产名称或 ID").assertDoesNotExist()
        }
    }

    @Test
    fun unifiedAssetCreatorKeepsIndependentDraftsAndReturnsToTheAssetSearch() {
        val accounts = WalletAccounts.initial.rename(0, "Workshop").add("Reserve").select(0)
        withWallet(nativeFixtureProfile("stemWatchHoldingsFixture"), accounts) { model, _, _ ->
            tag("asset-search-toggle", scroll = true)
            field("Asset name or ID").performTextReplacement("studio")
            field("Asset name or ID").performImeAction()
            compose.onNodeWithTag("asset-create-action").performScrollTo().assertTextContains("Create").assertIsDisplayed()
            tag("asset-create-action", scroll = true)
            compose.onNodeWithText("Create asset").assertIsDisplayed()
            compose.onNodeWithText("Fungible token").assertIsSelected()
            field("Name").performScrollTo().performTextReplacement("Studio Notes")
            field("Symbol").performScrollTo().performTextReplacement("NOTE")
            field("Initial amount").performScrollTo().performTextReplacement("25")
            field("Cumulative cap").performScrollTo().performTextReplacement("100")
            hideAssetSearchKeyboard()
            compose.onNodeWithText("Create asset").performScrollTo()
            capture("asset-create-token-dark-en")

            click("Collectible", scroll = true)
            field("Name").assertTextContains("", substring = false)
            field("Name").performScrollTo().performTextReplacement("Daybreak")
            field("Description").performScrollTo().performTextReplacement("An edition from the workshop.")
            hideAssetSearchKeyboard()
            click("Fungible token", scroll = true)
            field("Name").assertTextContains("Studio Notes")
            field("Symbol").assertTextContains("NOTE")
            field("Cumulative cap").assertTextContains("100")

            click("Collectible", scroll = true)
            field("Name").assertTextContains("Daybreak")
            compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
            compose.onNodeWithText("收藏品").assertIsSelected()
            field("描述").assertTextContains("An edition from the workshop.")
            compose.onNodeWithText("创建资产").performScrollTo()
            capture("asset-create-collectible-light-zh")
            compose.navigateUp("资产", scroll = true)
            field("资产名称或 ID").assertTextContains("studio")
            compose.runOnUiThread { language.value = "en" }
            tag("asset-filter-collectibles", scroll = true)
            tag("asset-create-action", scroll = true)
            compose.onNodeWithText("Collectible").assertIsSelected()
            field("Name").assertTextContains("Daybreak")
            compose.navigateUp("Assets", scroll = true)

            compose.runOnUiThread { model.selectAccount(1) }
            await { compose.runOnUiThread { model.accounts.selectedIndex == 1 && !model.busy } }
            tag("asset-create-action", scroll = true)
            compose.onNodeWithText("Fungible token").assertIsSelected()
            field("Name").assertTextContains("", substring = false)
            click("Collectible", scroll = true)
            field("Name").assertTextContains("", substring = false)
        }
    }

    @Test
    fun issuanceRulesBlockInvalidSupplyAndAnnounceErrorsBeforeReview() {
        val width = mutableStateOf<Int?>(null)
        withWallet(nativeFixtureProfile("stemWatchHoldingsFixture"), viewportWidth = width) { model, _, _ ->
            tag("asset-create-action", scroll = true)
            field("Name").performScrollTo().performTextReplacement("Studio Notes")
            field("Symbol").performScrollTo().performTextReplacement("NOTE")
            field("Decimals").performScrollTo().performTextReplacement("100")
            val precisionError = "Enter a whole number from 0 to 38."
            field("Decimals").assertTextContains("100").assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, precisionError))
            compose.onNodeWithText("Review creation").assertIsNotEnabled()
            field("Decimals").performTextReplacement("0")
            field("Initial amount").performScrollTo().performTextReplacement("101")
            field("Cumulative cap").performScrollTo().performTextReplacement("100")
            hideAssetSearchKeyboard()
            val amountError = "The initial amount cannot exceed the cumulative cap."
            field("Initial amount").performScrollTo().assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, amountError))
            compose.onNodeWithText(amountError).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Review creation").assertIsNotEnabled()
            compose.runOnUiThread { assertTrue(model.plan == null && model.error == null && !model.busy) }
            capture("issuance-rules-dark-en")

            compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
            val zhError = "初始发行量不能超过累计发行上限。"
            field("初始数量").performScrollTo().assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, zhError))
            compose.onNodeWithText(zhError).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("核对创建").assertIsNotEnabled()
            capture("issuance-rules-light-zh")
            compose.runOnUiThread { width.value = 360 }
            field("初始数量").performScrollTo().performTextReplacement("100")
            hideAssetSearchKeyboard()
            compose.onNodeWithText(zhError).assertDoesNotExist()
            compose.onNodeWithText("核对创建").assertIsEnabled()
            field("名称").assertTextContains("Studio Notes")
            compose.navigateUp("资产", scroll = true)
            tag("asset-search-toggle", scroll = true)
            compose.onNodeWithTag("asset-create-action").performScrollTo().assertTextContains("创建").assertIsDisplayed()
            compose.onNodeWithTag("asset-search-toggle").performScrollTo().assertTextContains("关闭搜索")
            tag("asset-search-toggle")
            field("资产名称或 ID").assertDoesNotExist()
        }
    }

    @Test
    fun assetCreationStatusReopensTheSamePendingReceiptForThisAccount() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        val network = profile.getJSONObject("ckb").getString("genesis") + "/" + profile.getJSONObject("stem").getString("genesis")
        val other = Receipt(testHash("aa"), Action.STEM_TOKEN_CREATE, "recipient", "0", "1000000", network,
            "0x00", "[]", 84, accountIndex = 1)
        val accounts = WalletAccounts.initial.rename(0, "Workshop").add("Reserve").select(0)
        withWallet(profile, accounts, initialReceipts = listOf(other)) { model, _, _ ->
            tag("asset-create-action", scroll = true)
            field("Name").performScrollTo().performTextReplacement("Studio Notes")
            field("Symbol").performScrollTo().performTextReplacement("NOTE")
            field("Initial amount").performScrollTo().performTextReplacement("100")
            field("Cumulative cap").performScrollTo().performTextReplacement("100")
            hideAssetSearchKeyboard()
            click("Review creation")
            val id = prepared(model, Action.STEM_TOKEN_CREATE).review.getString("id")
            click("Sign and submit")
            await { compose.runOnUiThread { !model.busy && model.receipt(id) != null } }
            val signed = compose.runOnUiThread { checkNotNull(model.receipt(id)) }
            assertEquals(ReceiptPhase.READY, signed.phase)
            assertTrue(signed.transaction.isNotEmpty())
            click("Assets", scroll = true)
            val status = "wallet-pending-receipt"
            compose.onNodeWithTag(status).performScrollTo().assertTextContains("Submission unconfirmed · View creation status").assertTextContains("Studio Notes")
            compose.onNodeWithTag("asset-creation-receipt-$id").assertDoesNotExist()
            compose.onNodeWithTag("asset-creation-receipt-${other.id}").assertDoesNotExist()
            capture("creation-pending-dark-en")
            tag(status)
            compose.onNodeWithText("Submission unconfirmed").assertIsDisplayed()
            assertEquals(id, compose.runOnUiThread { model.displayedReceipt()?.id })
            click("Retry same transaction", scroll = true)
            await { compose.runOnUiThread { !model.busy && (model.receipt(id)?.submissionAttempts?.size ?: 0) > signed.submissionAttempts.size } }
            assertEquals(signed.transaction, compose.runOnUiThread { model.receipt(id)?.transaction })
            click("Back", scroll = true)
            tag(status, scroll = true)
            assertEquals(id, compose.runOnUiThread { model.displayedReceipt()?.id })
        }
    }

    @Test
    fun assetIdentityCopiesTheExactChainIdentifiersAndNativeIssuanceSeeds() {
        withWallet(nativeFixtureProfile("stemWatchHoldingsFixture")) { model, _, _ ->
            fun copy(subject: String, expected: String) {
                val action = compose.onNodeWithContentDescription(subject).performScrollTo()
                action.assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
                assertEquals(expected, compose.runOnUiThread {
                    val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                })
            }

            val token = compose.runOnUiThread { model.tokens.first() }
            val tokenTag = "wallet-library-token-${token.id}"
            await { compose.onAllNodes(hasTestTag(tokenTag)).fetchSemanticsNodes().size == 1 }
            tag(tokenTag, scroll = true)
            click("Asset identity", scroll = true)
            for (chain in RecipientChain.entries) {
                val send = hasText("Send") and isEnabled() and hasAnyAncestor(hasTestTag("wallet-token-${chain.profileKey}"))
                await { compose.onAllNodes(send).fetchSemanticsNodes().size == 1 }
            }
            compose.onNodeWithContentDescription("Copy Original CKB Type hash").performScrollTo()
            capture("bridged-identity-dark-en")
            copy("Copy Original CKB Type hash", token.id)
            copy("Copy Wrapped Stem Type hash", token.wrappedTypeHash)
            compose.navigateUp("Assets", scroll = true)

            val capped = runBlocking { model.cappedTokens().single { it.symbol == "STUDIO" } }
            awaitText(capped.name)
            click(capped.name, scroll = true)
            click("Asset identity", scroll = true)
            copy("Copy Token Type hash", capped.id)
            copy("Copy Supply controller Type hash", checkNotNull(capped.controllerTypeHash))
            copy("Copy Issuance seed Cell", "${testHash("29")}:${0x29292929L}")
            compose.navigateUp("Assets", scroll = true)

            tag("asset-filter-collectibles", scroll = true)
            val spore = compose.runOnUiThread { model.spores.single { it.label == "Letterpress Proof" } }
            awaitText(spore.label)
            click(spore.label, scroll = true)
            click("Asset identity", scroll = true)
            copy("Copy Spore ID", spore.id)
            copy("Copy Original CKB Type hash", spore.originalTypeHash)
            copy("Copy Wrapped Stem Type hash", spore.nativeTypeHash)
            compose.navigateUp("Assets", scroll = true)

            val work = runBlocking { model.nativeCollectibles().single { it.name == "Paper Study" } }
            awaitText(work.name)
            click(work.name, scroll = true)
            await { compose.onAllNodes(hasText("Send collectible") and isEnabled()).fetchSemanticsNodes().size == 1 }
            compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
            click("内容、规则与链上标识", scroll = true)
            copy("复制内容 Cell Type 哈希", checkNotNull(work.contentTypeHash))
            copy("复制发行种子 Cell", "${testHash("2a")}:${0x2a2a2a2aL}")
            copy("复制内容状态哈希", work.stateHash)
            compose.onNodeWithText(work.stateHash).performScrollTo().assertIsDisplayed()
            capture("native-identity-light-zh", settleMillis = 6_500)
        }
    }

    @Test
    fun nativeCollectibleCoverKeepsChainArtworkAndSurvivesUnlock() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        val picker = TestDocumentPicker()
        val coverFile = writeSporeTestCover(File.createTempFile("native-collectible-cover", ".png", test.targetContext.cacheDir))
        val invalidFile = File.createTempFile("invalid-cover", ".png", test.targetContext.cacheDir).apply { writeText("Invalid artwork") }
        try {
            withWallet(profile, picker = picker) { model, files, _ ->
                fun openPaper() {
                    tag("asset-filter-collectibles", scroll = true)
                    awaitText("Paper Study")
                    click("Paper Study", scroll = true)
                }
                fun snapshot() = runBlocking { model.nativeCollectibles().single { it.name == "Paper Study" } }
                val original = snapshot()
                val kind = ShowcaseKind.NATIVE_COLLECTIBLE
                val scope = "${testHash("01")}/${testHash("04")}"
                val viewer = hasAnyAncestor(hasTestTag("wallet-artwork-viewer"))
                val preview = hasTestTag("wallet-native-collectible-artwork")
                assertEquals(0, original.imageSize)
                openPaper()
                click("Artwork options", scroll = true)
                click("Choose local cover", scroll = true)
                await { compose.runOnUiThread { picker.launches == 1 } }
                assertTrue(files.showcase().covers.isEmpty())

                compose.runOnUiThread { picker.result = Uri.fromFile(coverFile) }
                click("Choose local cover", scroll = true)
                await { compose.runOnUiThread { !model.busy && model.assetCover(kind, original.id) != null } }
                val saved = checkNotNull(files.showcase().cover(scope, kind, original.id))
                compose.runOnUiThread { picker.result = Uri.fromFile(invalidFile); language.value = "zh-Hans" }
                click("更换本地封面", scroll = true)
                await { compose.runOnUiThread { !model.busy && model.error != null } }
                compose.onNodeWithText("请选择 PNG、JPEG 或 WebP 图片。").performScrollTo().assertIsDisplayed()
                assertEquals(saved, files.showcase().cover(scope, kind, original.id))
                compose.runOnUiThread { model.dismissError(); language.value = "en" }

                click("View artwork", scroll = true)
                compose.onNode(hasText("Local cover") and viewer).assertIsSelected()
                await { compose.onAllNodes(hasText("Zoom in") and viewer).fetchSemanticsNodes().size == 1 }
                capture("native-local-cover-dark-en")
                click("On-chain artwork")
                compose.onNode(hasText("This collectible has no embedded artwork on-chain.") and viewer).assertIsDisplayed()
                compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
                compose.onNode(hasText("链上作品") and viewer).assertIsSelected()
                compose.onNode(hasText("本地封面") and hasClickAction() and viewer).performSemanticsAction(SemanticsActions.OnClick)
                await { compose.onAllNodes(hasText("放大") and viewer).fetchSemanticsNodes().size == 1 }
                capture("native-local-cover-light-zh")
                click("关闭作品")
                compose.runOnUiThread { language.value = "en" }
                compose.navigateUp("Assets", scroll = true)
                val libraryRow = hasTestTag("wallet-library-native-${original.id}")
                compose.onNode(libraryRow).performScrollTo()
                await { compose.onAllNodes(preview and hasAnyAncestor(libraryRow), useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
                assertEquals(original, snapshot())
                assertTrue(compose.runOnUiThread { model.activeReceipts().isEmpty() })

                compose.runOnUiThread { model.lock() }
                field("Password").performTextReplacement(PASSWORD)
                click("Unlock")
                await { compose.runOnUiThread { model.unlocked && !model.busy && model.assetCover(kind, original.id) == saved } }
                openPaper()
                awaitText("View artwork")
                val removeCover = hasText("Remove local cover") and hasClickAction()
                if (compose.onAllNodes(removeCover).fetchSemanticsNodes().isEmpty()) {
                    click("Artwork options", scroll = true)
                }
                click("Remove local cover", scroll = true)
                await { compose.runOnUiThread { !model.busy && model.assetCover(kind, original.id) == null } }
                compose.onNodeWithText("View artwork").assertDoesNotExist()
                assertTrue(files.showcase().covers.isEmpty())
                assertEquals(original, snapshot())
            }
        } finally {
            coverFile.delete()
            invalidFile.delete()
        }
    }

    @Test
    fun assetRefreshReadsBothChainsAtTheSameHeightAndKeepsTheSelectedResult() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        val endpoint = URI(profile.getJSONObject("ckb").getString("rpc"))
        val originalOrientation = compose.runOnUiThread { compose.activity.requestedOrientation }
        try {
            compose.runOnUiThread { compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            await { compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            withWallet(profile) { model, _, _ ->
                val token = compose.runOnUiThread { model.tokens.first() }
                val tokenTag = "wallet-library-token-${token.id}"
                val button = compose.onNodeWithTag("asset-refresh-action")
                val search = field("Asset name or ID")
                fun state(label: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label)
                fun waitForRefresh(label: String) {
                    await { compose.onAllNodes(hasTestTag("asset-refresh-action") and state(label) and isEnabled()).fetchSemanticsNodes().size == 1 }
                }
                tag("asset-search-toggle", scroll = true)
                search.performTextReplacement(token.wrappedTypeHash)
                search.performImeAction()
                tag(tokenTag, scroll = true)
                compose.onNodeWithTag("wallet-token-detail").assertIsDisplayed()
                awaitText("CKB · 139.5 TKN")
                awaitText("Stem · 94.25 TKN")
                setFixture(endpoint, "test_payment_token_delta", 100)
                setFixture(endpoint, "test_stem_payment_token_delta", 200)
                compose.onNodeWithTag(tokenTag).assertTextContains("CKB · 139.5 TKN").assertTextContains("Stem · 94.25 TKN")
                button.assertContentDescriptionEquals("Refresh assets")
                tag("asset-refresh-action", scroll = true)
                waitForRefresh("Assets refreshed")
                compose.onNodeWithTag(tokenTag).assertIsSelected().assertTextContains("CKB · 140.5 TKN").assertTextContains("Stem · 96.25 TKN")
                compose.onNode(hasText("140.5 TKN") and hasAnyAncestor(hasTestTag("wallet-token-ckb"))).assertExists()
                compose.onNode(hasText("96.25 TKN") and hasAnyAncestor(hasTestTag("wallet-token-stem"))).assertExists()
                search.assertTextContains(token.wrappedTypeHash)
                captureAssetWorkspace("asset-refresh-dark-en")

                setFixture(endpoint, "test_watch_asset_failure", true)
                compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
                button.performScrollTo().assertContentDescriptionEquals("刷新资产")
                tag("asset-refresh-action")
                waitForRefresh("部分资产刷新失败。")
                compose.onNodeWithText("部分资产刷新失败。").assertIsDisplayed()
                compose.onNodeWithTag(tokenTag).assertIsSelected().assertTextContains("CKB · 140.5 TKN")
                field("资产名称或 ID").assertTextContains(token.wrappedTypeHash)
                captureAssetWorkspace("asset-refresh-partial-light-zh")
                setFixture(endpoint, "test_watch_asset_failure", false)
                tag("asset-refresh-action", scroll = true)
                waitForRefresh("资产已刷新")
                compose.onNodeWithText("部分资产刷新失败。").assertDoesNotExist()
            }
        } finally {
            setFixture(endpoint, "test_watch_asset_failure", false)
            setFixture(endpoint, "test_payment_token_delta", 0)
            setFixture(endpoint, "test_stem_payment_token_delta", 0)
            compose.runOnUiThread { compose.activity.requestedOrientation = originalOrientation }
        }
    }

    @Test
    fun assetRefreshRemovesASporeWhoseCustodyChangedAtTheSameTip() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        val endpoint = URI(profile.getJSONObject("ckb").getString("rpc"))
        try {
            withWallet(profile) { _, _, _ ->
                tag("asset-filter-collectibles", scroll = true)
                tag("asset-search-toggle", scroll = true)
                val search = field("Asset name or ID")
                search.performTextReplacement("Letterpress")
                search.performImeAction()
                awaitText("Letterpress Proof")
                setFixture(endpoint, "test_watch_stem_spore_spent", true)
                tag("asset-refresh-action", scroll = true)
                awaitText("No matching assets in this account.")
                compose.onNodeWithText("Letterpress Proof").assertDoesNotExist()
                search.assertTextContains("Letterpress")
                setFixture(endpoint, "test_watch_stem_spore_spent", false)
                await { compose.onAllNodes(hasTestTag("asset-refresh-action") and isEnabled()).fetchSemanticsNodes().size == 1 }
                tag("asset-refresh-action", scroll = true)
                awaitText("Letterpress Proof")
                search.assertTextContains("Letterpress")
                awaitText("Workshop edition")
                await {
                    val refreshed = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Assets refreshed")
                    compose.onAllNodes(hasTestTag("asset-refresh-action") and refreshed and isEnabled()).fetchSemanticsNodes().size == 1
                }
                capture("asset-refresh-collectible-dark-en")
            }
        } finally {
            setFixture(endpoint, "test_watch_stem_spore_spent", false)
        }
    }

    @Test
    fun phoneAssetDetailsRefreshWrappedBalancesAndSporeCustodyInPlace() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        val endpoint = URI(profile.getJSONObject("ckb").getString("rpc"))
        try {
            withWallet(profile) { model, _, _ ->
                val token = compose.runOnUiThread { model.tokens.first() }
                val tokenTag = "wallet-library-token-${token.id}"
                val refresh = "asset-detail-refresh-action"
                val updated = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Assets refreshed")
                await { compose.onAllNodes(hasTestTag(tokenTag)).fetchSemanticsNodes().size == 1 }
                tag(tokenTag, scroll = true)
                awaitText("139.5 TKN")
                setFixture(endpoint, "test_payment_token_delta", 100)
                compose.onNodeWithTag(refresh).assertContentDescriptionEquals("Refresh assets")
                tag(refresh, scroll = true)
                await { compose.onAllNodes(hasTestTag(refresh) and updated and isEnabled()).fetchSemanticsNodes().size == 1 }
                compose.onNodeWithText("140.5 TKN").assertExists()
                capture("detail-token-refreshed-dark-en")
                compose.navigateUp("Assets", scroll = true)
                compose.onNodeWithTag(tokenTag).assertTextContains("CKB · 140.5 TKN")
                tag("asset-filter-collectibles", scroll = true)
                awaitText("Letterpress Proof")
                click("Letterpress Proof", scroll = true)
                awaitText("Held by this wallet on Stem")
                setFixture(endpoint, "test_watch_stem_spore_spent", true)
                tag(refresh, scroll = true)
                awaitText("Spore Cell is unavailable")
                compose.onNodeWithText("Send Spore on Stem").assertDoesNotExist()
                compose.onNodeWithText("Letterpress Proof").assertExists()
            }
        } finally {
            setFixture(endpoint, "test_payment_token_delta", 0)
            setFixture(endpoint, "test_watch_stem_spore_spent", false)
        }
    }

    @Test
    fun pendingSupplyChangeBlocksAnotherAndReopensTheSignedReceipt() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        withWallet(profile) { model, _, _ ->
            awaitText("Studio Credit")
            click("Studio Credit", scroll = true)
            tag("wallet-capped-manage", scroll = true)
            compose.onNodeWithTag("wallet-capped-supply").assertIsDisplayed()
            compose.onNodeWithText("10 STUDIO").assertIsDisplayed()
            click("Mint", scroll = true)
            field("Amount in STUDIO").performScrollTo().performTextReplacement("1")
            hideAssetSearchKeyboard()
            click("Review mint")
            val id = prepared(model, Action.STEM_TOKEN_MINT).review.getString("id")
            click("Sign and submit")
            await { compose.runOnUiThread { !model.busy && model.receipt(id)?.phase == ReceiptPhase.READY } }
            click("Back", scroll = true)
            compose.onNodeWithTag("wallet-capped-supply").assertIsDisplayed()
            compose.onNodeWithText("Mint").assertIsNotEnabled()
            compose.onNodeWithText("Burn").assertIsNotEnabled()
            click("Supply change pending · View status", scroll = true)
            assertEquals(id, compose.runOnUiThread { model.displayedReceipt()?.id })
            compose.onNodeWithTag("receipt-return-supply").assertDoesNotExist()
            compose.onNodeWithText("Recheck status").performScrollTo().assertIsEnabled()
            compose.onNodeWithText("Retry same transaction").performScrollTo().assertIsEnabled()
            click("Back", scroll = true)
            compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
            compose.onNodeWithText("供应量变更待确认 · 查看状态").assertIsDisplayed()
            capture("supply-pending-light-zh")
        }
    }

    @Test
    fun wideAssetBrowserKeepsResultsAroundTheSelectedAssetAndAdaptsToNarrowWidth() {
        val profile = nativeFixtureProfile("stemWatchHoldingsFixture")
        val initial = compose.runOnUiThread { compose.activity.requestedOrientation }
        val viewport = mutableStateOf<Int?>(null)
        try {
            compose.runOnUiThread { compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            await { compose.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            withWallet(profile, WalletAccounts.initial.rename(0, "Workshop").add("Reserve").select(0), viewportWidth = viewport) { model, _, _ ->
                val listPane = "asset-list-pane"
                val detailPane = "asset-detail-pane"
                val library = hasAnyAncestor(hasTestTag("wallet-asset-library"))
                fun row(name: String) = compose.onNode(hasText(name) and hasClickAction() and library)
                fun open(name: String) = row(name).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
                fun search(query: String) {
                    val input = field("Asset name or ID").performScrollTo()
                    input.performTextReplacement(query)
                    input.performImeAction()
                    hideAssetSearchKeyboard()
                }
                fun awaitTag(value: String) = await { compose.onAllNodes(hasTestTag(value)).fetchSemanticsNodes().size == 1 }
                fun expectPanes() {
                    val list = compose.onNodeWithTag(listPane).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    val detail = compose.onNodeWithTag(detailPane).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertTrue(list.right <= detail.left)
                    compose.onNodeWithTag("wallet-tab-assets").assertIsSelected()
                }
                tag("asset-search-toggle", scroll = true)
                search("studio")
                awaitText("Studio Credit")
                open("Studio Credit")
                awaitTag("wallet-capped-detail")
                row("Studio Credit").assertIsSelected()
                field("Asset name or ID").assertTextContains("studio")
                expectPanes()
                awaitText("Available to send · 40 STUDIO")
                captureAssetWorkspace("wide-token-en")
                tag("wallet-capped-manage", scroll = true)
                compose.onNodeWithTag("wallet-capped-supply").assertIsDisplayed()
                compose.onNodeWithTag("asset-two-pane").assertDoesNotExist()
                compose.navigateUp("Token", scroll = true)
                expectPanes()
                row("Studio Credit").assertIsSelected()
                field("Asset name or ID").assertTextContains("studio")
                tag("asset-create-action", scroll = true)
                compose.onNodeWithTag("asset-two-pane").assertDoesNotExist()
                compose.onNodeWithText("Fungible token").assertIsSelected()
                compose.navigateUp("Assets", scroll = true)
                expectPanes()
                row("Studio Credit").assertIsSelected()
                field("Asset name or ID").assertTextContains("studio")

                compose.onNode(hasText("Receive") and hasClickAction() and hasAnyAncestor(hasTestTag("wallet-capped-detail")))
                    .performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
                awaitText("Receive STUDIO")
                compose.onNodeWithTag("asset-two-pane").assertDoesNotExist()
                compose.navigateUp("Token")
                expectPanes()
                tag("asset-filter-collectibles", scroll = true)
                compose.onNodeWithTag(detailPane).assertDoesNotExist()
                compose.onNodeWithTag("wallet-capped-detail").assertDoesNotExist()
                field("Asset name or ID").assertTextContains("studio")
                tag("asset-filter-tokens", scroll = true)
                row("Studio Credit").assertIsDisplayed()
                compose.onNodeWithTag(detailPane).assertDoesNotExist()
                open("Studio Credit")
                expectPanes()
                test.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                compose.onNodeWithTag("asset-two-pane").assertDoesNotExist()
                field("Asset name or ID").assertTextContains("studio")

                val wrapped = compose.runOnUiThread { model.tokens.first() }
                search(wrapped.wrappedTypeHash)
                val wrappedTag = "wallet-library-token-${wrapped.id}"
                awaitTag(wrappedTag)
                tag(wrappedTag, scroll = true)
                awaitTag("wallet-token-detail")
                compose.onNodeWithTag(wrappedTag).assertIsSelected()
                expectPanes()

                search("paper")
                compose.onNodeWithTag("wallet-token-detail").assertDoesNotExist()
                tag("asset-filter-collectibles", scroll = true)
                search("")
                awaitText("Paper Study")
                awaitText("Letterpress Proof")
                open("Paper Study")
                awaitTag("wallet-native-collectible-detail")
                row("Paper Study").assertIsSelected()
                expectPanes()
                row("Paper Study").assertIsDisplayed()
                compose.waitUntil(5_000) { row("Letterpress Proof").isDisplayed() }
                compose.onNodeWithContentDescription("Close details").assertIsDisplayed()
                await { compose.onAllNodes(hasText("Send collectible") and isEnabled()).fetchSemanticsNodes().size == 1 }
                compose.onNodeWithText("Send collectible").assertIsDisplayed()
                compose.runOnUiThread { dark.value = false }
                captureAssetWorkspace("wide-collectible-light-en")
                compose.runOnUiThread { language.value = "zh-Hans"; dark.value = false }
                field("资产名称或 ID").assertIsDisplayed()
                row("Paper Study").assertIsDisplayed()
                row("Letterpress Proof").assertIsDisplayed()
                compose.onNodeWithContentDescription("关闭详情").assertIsDisplayed()
                captureAssetWorkspace("wide-collectible-zh")
                compose.runOnUiThread { language.value = "en"; dark.value = true }

                search("paper")
                expectPanes()
                compose.runOnUiThread { viewport.value = 410 }
                compose.onNodeWithTag("asset-two-pane").assertDoesNotExist()
                compose.onNodeWithTag("wallet-native-collectible-detail").assertIsDisplayed()
                compose.runOnUiThread { viewport.value = null }
                expectPanes()
                row("Paper Study").assertIsSelected()
                field("Asset name or ID").assertTextContains("paper")

                search("letterpress")
                compose.onNodeWithTag("wallet-native-collectible-detail").assertDoesNotExist()
                awaitText("Letterpress Proof")
                search("")
                compose.onNodeWithTag(detailPane).assertDoesNotExist()
                open("Letterpress Proof")
                expectPanes()
                row("Letterpress Proof").assertIsSelected()
                compose.onNodeWithTag("wallet-spore-custody").performScrollTo().assertIsDisplayed()

                compose.runOnUiThread { model.selectAccount(1) }
                await { compose.runOnUiThread { model.accounts.selectedIndex == 1 && !model.busy } }
                compose.onNodeWithTag("asset-two-pane").assertDoesNotExist()
                field("Asset name or ID").assertDoesNotExist()
            }
        } finally {
            compose.runOnUiThread { compose.activity.requestedOrientation = initial }
        }
    }

    @Test
    fun phoneAssetListsReturnToTheSameScrolledRowsAndKeepTheirOwnQueries() {
        withWallet(nativeFixtureProfile("stemWatchHoldingsFixture"), heightLimit = 380) { _, _, _ ->
            fun scrollPosition(tag: String): Float {
                val scrollable = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                    hasAnyAncestor(hasTestTag(tag))
                return compose.onNode(scrollable).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
            }
            val library = hasAnyAncestor(hasTestTag("wallet-asset-library"))
            val token = compose.onNode(hasText("Studio Credit") and hasClickAction() and library)
            awaitText("Studio Credit")
            token.performScrollTo()
            val before = token.getUnclippedBoundsInRoot().top
            token.performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("asset-two-pane").assertDoesNotExist()
            compose.navigateUp("Assets", scroll = true)
            token.assertIsDisplayed()
            assertEquals(before.value, token.getUnclippedBoundsInRoot().top.value, 1f)

            click("Capped tokens on Stem", scroll = true)
            field("Token name or Type hash").performScrollTo().performTextReplacement("studio")
            hideAssetSearchKeyboard()
            val galleryToken = compose.onNode(hasText("Studio Credit") and hasClickAction() and
                hasAnyAncestor(hasTestTag("wallet-capped-library")))
            galleryToken.performScrollTo()
            val tokenSpot = galleryToken.getUnclippedBoundsInRoot().top
            val tokenScroll = scrollPosition("wallet-capped-library")
            assertTrue(tokenScroll > 0f)
            galleryToken.performSemanticsAction(SemanticsActions.OnClick)
            compose.navigateUp("Capped tokens", scroll = true)
            field("Token name or Type hash").assertTextContains("studio")
            assertEquals(tokenSpot.value, galleryToken.getUnclippedBoundsInRoot().top.value, 1f)
            assertEquals(tokenScroll, scrollPosition("wallet-capped-library"), 2f)
            compose.navigateUp("Assets", scroll = true)

            tag("asset-filter-collectibles", scroll = true)
            click("Stem collectibles", scroll = true)
            click("Held", scroll = true)
            click("Search", scroll = true)
            field("Collectible name or Type hash").performScrollTo().performTextReplacement("paper")
            hideAssetSearchKeyboard()
            val artRow = hasText("Paper Study") and hasClickAction() and hasAnyAncestor(hasTestTag("wallet-native-collectibles"))
            await { compose.onAllNodes(artRow).fetchSemanticsNodes().size == 1 }
            val art = compose.onNode(artRow)
            art.performScrollTo()
            val artSpot = art.getUnclippedBoundsInRoot().top
            val artScroll = scrollPosition("wallet-native-collectibles")
            assertTrue(artScroll > 0f)
            art.performSemanticsAction(SemanticsActions.OnClick)
            compose.navigateUp("Stem collectibles", scroll = true)
            field("Collectible name or Type hash").assertTextContains("paper")
            compose.onNodeWithText("Held").assertIsSelected()
            assertEquals(artSpot.value, art.getUnclippedBoundsInRoot().top.value, 1f)
            assertEquals(artScroll, scrollPosition("wallet-native-collectibles"), 2f)
        }
    }

    private fun hideAssetSearchKeyboard() {
        val window = compose.activity.window
        val decor = window.decorView
        val ime = WindowInsetsCompat.Type.ime()
        compose.runOnUiThread { WindowCompat.getInsetsController(window, decor).hide(ime) }
        await { compose.runOnUiThread { ViewCompat.getRootWindowInsets(decor)?.isVisible(ime) != true } }
    }

    private fun nativeFixtureProfile(argument: String): JSONObject {
        val fixture = InstrumentationRegistry.getArguments().getString(argument)
        assumeTrue("Requires wallet_balance_fixture.py native asset fixture", fixture != null)
        val metadata = JSONObject(Base64.decode(checkNotNull(fixture), Base64.DEFAULT).toString(Charsets.UTF_8))
        return testPaymentAssetProfile(fixture).apply {
            getJSONObject("stem").put("lock_code", metadata.getString("stem_lock_code"))
            put("capped_token", metadata.getJSONObject("capped_token"))
            put("collectible", metadata.getJSONObject("collectible"))
        }
    }

    @Test
    fun certifiesMixedNativePaymentAndChecksRecipientBalances() = mixedPaymentDevnet(bridgeFunded = false)

    @Test
    fun certifiesBridgeFundedMixedPaymentAndChecksRecipientBalances() = mixedPaymentDevnet(bridgeFunded = true)

    private fun mixedPaymentDevnet(bridgeFunded: Boolean) {
        val arguments = InstrumentationRegistry.getArguments()
        val raw = arguments.getString(if (bridgeFunded) "stemWalletProfile" else "stemMixedPaymentProfile")
        assumeTrue("Requires the matching Stem mixed payment devnet fixture", raw != null)
        val profile = JSONObject(Base64.decode(checkNotNull(raw), Base64.URL_SAFE).toString(Charsets.UTF_8))
        check(profile.getString("name") == if (bridgeFunded) "Android bridge devnet" else "Stem mixed payment devnet")
        check(profile.getJSONObject("stem").getString("host") in setOf("127.0.0.1", "10.0.2.2"))
        val accounts = WalletAccounts.initial.rename(0, "Treasury").add("Studio").add("Archive").add("Operations").select(0)
        withWallet(profile, accounts) { model, files, account ->
            val treasury = account(0)
            val studio = account(1)
            val archive = account(2)
            val operations = account(3)
            val studioAddress = studio.getString("stem")
            val archiveAddress = archive.getString("stem")
            val operationsAddress = operations.getString("stem")
            val sender = Ledgers(profile, treasury)
            val wrapped = if (bridgeFunded) compose.runOnUiThread { model.tokens.single() } else null
            val deposit = wrapped?.let { fundWrappedPayment(model, sender, treasury.getString("stem"), it) }
            val token = JSONObject().put("name", "Studio Credit").put("symbol", "STUDIO").put("decimals", 2)
                .put("cap", "50").put("uri", "")
            compose.runOnUiThread { model.reviewCapped(CappedForm(CappedOperation.CREATE, "40", "0.001", definition = token)) }
            val issuance = certify(model, Action.STEM_TOKEN_CREATE)
            val tokenId = checkNotNull(issuance.token).id
            click("Back", scroll = true)
            val artwork = JSONObject().put("name", "Paper Study").put("description", "Study 01")
                .put("artwork_link", "").put("related_link", "").put("properties", JSONArray())
            compose.runOnUiThread {
                model.reviewCollectible(CollectibleForm(CollectibleOperation.CREATE, null, "0.001", "", true, artwork, null))
            }
            val minted = certify(model, Action.STEM_COLLECTIBLE_CREATE)
            val title = NativeCollectible.read(JSONObject(checkNotNull(minted.collectible)))
            click("Back", scroll = true)
            val titlePoint = combineNativeAssets(model, files, sender, treasury.getString("stem"), tokenId, title)
            val before = sender.balanceDetails(RecipientChain.STEM, emptySet())
            assertTrue(before.complete)
            assertEquals("4000", sender.cappedTokens().single { it.id == tokenId }.balance)
            assertTrue(sender.collectibles().single { it.id == title.id }.held)
            verifyUnifiedAssetLibrary(model, files, tokenId, title.id, wrapped)
            val titleCell = sender.stemQuery("/stem/cell", titlePoint).getJSONObject("value").getString("cell")
            val inventory = NativeWallet.json("balance_inventory", JSONObject().put("profile", profile).put("chain", "stem")
                .put("sender_args", treasury.getString("args")).put("stem_cells", JSONArray(listOf(titleCell))))
            val titleCapacity = inventory.getJSONArray("cells").getJSONObject(0).getString("capacity")

            compose.chooseAssetNetwork("send", "stem")
            field("Stem recipient").performTextReplacement(studioAddress)
            click("Add asset", scroll = true)
            awaitText("Paper Study")
            awaitText("STUDIO")
            if (wrapped != null) compose.onNodeWithTag("payment-asset-${wrapped.id}").assertIsDisplayed()
            capture("picker-en", live = true)
            compose.runOnUiThread { language.value = "zh-Hans" }
            field("搜索名称或 Type 哈希").assertIsDisplayed()
            capture("picker-zh", live = true)
            compose.runOnUiThread { language.value = "en" }
            click("STUDIO")
            awaitField("Amount in STUDIO", 1)
            field("Amount in STUDIO", 1).performTextReplacement("1.25")
            tag("batch-add-asset-1", scroll = true)
            awaitText("Paper Study")
            click("Paper Study")
            click("Add recipient", scroll = true)
            field("Stem recipient", 2).performScrollTo().performTextReplacement(archiveAddress)
            tag("batch-add-asset-2", scroll = true)
            await { compose.onAllNodes(hasText("STUDIO") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            click("STUDIO")
            awaitField("Amount in STUDIO", 2)
            field("Amount in STUDIO", 2).performScrollTo().performTextReplacement("2.50")
            if (wrapped != null) {
                tag("batch-add-asset-2", scroll = true)
                awaitText(wrapped.symbol)
                click(wrapped.symbol)
                val label = "Amount in ${wrapped.symbol}"
                awaitField(label, 2)
                field(label, 2).performScrollTo().performTextReplacement("225")
            }
            click("Add recipient", scroll = true)
            field("Stem recipient", 3).performScrollTo().performTextReplacement(operationsAddress)
            field("Amount in CKB", 3).performScrollTo().performTextReplacement("100")
            click("Review transaction")
            val plan = prepared(model, Action.STEM_BATCH)
            val batch = plan.review.getJSONObject("batch")
            val rows = batch.getJSONArray("recipients").objects()
            assertEquals(listOf(studioAddress, archiveAddress, operationsAddress), rows.map { it.getString("recipient") })
            val archiveKinds = if (wrapped == null) listOf("capped") else listOf("capped", "token")
            assertEquals(listOf(listOf("capped", "collectible"), archiveKinds, listOf("capacity")),
                rows.map { row -> row.getJSONArray("outputs").objects().map { it.getString("kind") } })
            assertEquals(titleCapacity, rows[0].getJSONArray("outputs").getJSONObject(1).getString("capacity"))
            val changes = batch.getJSONArray("token_change").objects()
            assertEquals("3625", changes.single { it.getString("id") == tokenId }.getString("amount"))
            val wrappedOutput = wrapped?.let { asset -> rows[1].getJSONArray("outputs").objects().single { it.getString("id") == asset.id } }
            val wrappedChange = wrapped?.let { asset -> changes.single { it.getString("id") == asset.id } }
            val payment = checkNotNull(plan.payment)
            if (wrapped != null) {
                assertEquals("225", checkNotNull(wrappedOutput).getString("amount"))
                assertEquals("675", checkNotNull(wrappedChange).getString("amount"))
                val debit = payment.assetDebits.single { it.asset.id == wrapped.id }
                assertEquals(wrapped.wrappedTypeHash, debit.asset.typeHash)
                assertEquals("225", debit.units.toString())
                compose.onNodeWithText("−225 ${wrapped.symbol}").assertIsDisplayed()
            }
            compose.onNodeWithText("−3.75 STUDIO").assertIsDisplayed()
            capture("review-en", live = true)
            compose.runOnUiThread { language.value = "zh-Hans" }
            compose.onNodeWithText("−1 收藏品").assertIsDisplayed()
            capture("review-zh", live = true)
            val receipt = certify(model, Action.STEM_BATCH, "签名并提交")
            assertEquals(plan.review.getString("id"), receipt.id)
            assertEquals(batch.toString(), receipt.batch)
            val height = checkNotNull(receipt.certified)
            val saved = files.receipts().single { it.id == receipt.id }
            assertEquals(height, saved.certified)
            assertEquals(payment, saved.paymentAccounting)
            compose.onNodeWithTag("wallet-milestone:Certified").assertTextContains("已记录在 Stem 区块 $height")
            compose.onNodeWithText("账户净扣减").assertIsDisplayed()
            compose.onNodeWithText("输出容量合计").assertDoesNotExist()
            capture("receipt-zh", live = true)
            compose.runOnUiThread { language.value = "en" }
            compose.onNodeWithText("−3.75 STUDIO").assertIsDisplayed()
            compose.onNodeWithText("1.25 STUDIO").assertIsDisplayed()
            compose.onNodeWithText("Pay again").assertDoesNotExist()
            compose.onNodeWithText("New payment to these addresses").assertExists()
            if (wrapped != null) compose.onNodeWithText("−225 ${wrapped.symbol}").assertIsDisplayed()
            capture("receipt-en", live = true)
            compose.onNodeWithText("Accepted").assertDoesNotExist()
            click("Status history", scroll = true)
            compose.onNodeWithTag("wallet-milestone:Accepted").performScrollTo().assertIsDisplayed()
            click("Status history", scroll = true)
            tag("receipt-recipient-address-1", scroll = true)
            compose.onNodeWithText(studioAddress).assertIsDisplayed()
            click("Close")
            compose.onNodeWithText(receipt.id).assertDoesNotExist()
            click("Transaction details", scroll = true)
            compose.onNodeWithText("Output capacity total").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Recipient 1 carried capacity").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(receipt.id).performScrollTo().assertIsDisplayed()

            val after = sender.balanceDetails(RecipientChain.STEM, emptySet())
            val studioLedger = Ledgers(profile, studio)
            val archiveLedger = Ledgers(profile, archive)
            val operationsLedger = Ledgers(profile, operations)
            val recipientBalances = listOf(studioLedger, archiveLedger, operationsLedger).map { ledger ->
                ledger.balanceDetails(RecipientChain.STEM, emptySet())
            }
            assertTrue((recipientBalances + after).all { it.complete && it.height >= height })
            assertEquals(payment.capacityDebit, before.total - after.total)
            assertEquals(receipt.amount.toBigInteger(), recipientBalances.sumOf(CapacityBreakdown::total))
            assertEquals("10000000000", recipientBalances[2].available.toString())
            val supply = sender.cappedTokens().single { it.id == tokenId }
            assertEquals("3625", supply.balance)
            assertEquals("4000", supply.circulating)
            assertEquals("125", studioLedger.cappedTokens().single { it.id == tokenId }.balance)
            assertEquals("250", archiveLedger.cappedTokens().single { it.id == tokenId }.balance)
            val received = studioLedger.collectibles().single { it.id == title.id }
            assertTrue(received.held)
            assertFalse(received.controls)
            assertEquals(title.stateHash, received.stateHash)
            val creator = sender.collectibles().single { it.id == title.id }
            assertFalse(creator.held)
            assertTrue(creator.controls)
            if (wrapped != null) {
                val change = sender.stemTokenBalance(wrapped)
                val sent = archiveLedger.stemTokenBalance(wrapped)
                assertTrue(change.height >= height && sent.height >= height)
                assertEquals("675", change.units)
                assertEquals("225", sent.units)
                assertEquals("0", studioLedger.stemTokenBalance(wrapped).units)
                assertEquals("0", operationsLedger.stemTokenBalance(wrapped).units)
                assertEquals("300", sender.ckbTokenBalance(wrapped, sender.ckbIndexTip()))
                val outputIndex = checkNotNull(wrappedOutput).getInt("index")
                val changeIndex = checkNotNull(wrappedChange).getInt("index")
                test.sendStatus(2, android.os.Bundle().apply {
                    putString("walletDevnetMixedPayment", "${receipt.id} $height $outputIndex $changeIndex")
                    putString("walletDevnetTransactions", "\nxUDT deposit ${checkNotNull(deposit)}\nMixed payment ${receipt.id}")
                })
            } else test.sendStatus(0, android.os.Bundle().apply {
                putString("stream", "\nCertified mixed payment ${receipt.id} at height $height\n")
            })
        }
    }

    private fun combineNativeAssets(model: WalletModel, files: WalletFiles, ledger: Ledgers, address: String,
        tokenId: String, title: NativeCollectible): String {
        val chain = RecipientChain.STEM
        val asset = PaymentAsset(PaymentAssetKind.CAPPED, tokenId, "1")
        compose.runOnUiThread { model.reviewBatch(chain, listOf(PaymentRecipient(address, "0", listOf(asset))), "0.001", null) }
        val original = certify(model, Action.STEM_BATCH)
        assertEquals(address, original.repeatPaymentTemplate()?.recipients?.single()?.address)
        val savedDrafts = compose.runOnUiThread { model.activePaymentDrafts() }
        compose.runOnUiThread { language.value = "zh-Hans" }
        compose.onNodeWithText("Stem 转账").assertIsDisplayed()
        compose.onNodeWithText("收款人").assertIsDisplayed()
        compose.onNodeWithText("再次付款").assertIsDisplayed()
        capture("repeat-asset-receipt-zh", live = true)
        click("再次付款")
        awaitField("金额（STUDIO）", 1)
        field("Stem 收款地址").assertTextContains(address)
        field("金额（CKB）").assertTextContains("", substring = false)
        field("金额（STUDIO）", 1).assertTextContains("", substring = false)
        compose.onNode(hasText("核对交易") and hasClickAction()).assertIsNotEnabled()
        val repeated = compose.runOnUiThread {
            model.activePaymentDrafts().single { item -> savedDrafts.none { it.first == item.first } }
        }
        assertEquals(PaymentDraftOrigin.RECEIPT, repeated.first.slot?.origin)
        assertEquals(chain, repeated.first.chain)
        assertEquals(tokenId, repeated.first.asset)
        assertEquals(PaymentAssetKind.CAPPED, repeated.first.assetKind)
        assertEquals(PaymentDraftRecipient(address, assets = listOf(PaymentDraftAsset(PaymentAssetKind.CAPPED, tokenId))),
            repeated.second.form.recipients?.single())
        capture("repeat-asset-draft-zh", live = true)
        tag("wallet-up-link", scroll = true)
        await { compose.runOnUiThread { model.displayedReceipt()?.id == original.id } }
        compose.runOnUiThread { language.value = "en" }
        tag("wallet-up-link", scroll = true)
        val cells = ledger.consolidationCells(chain, emptyList()).available
        val holdings = cells.filter { it.assetKey == "capped:$tokenId" }
        assertEquals(setOf("1 STUDIO", "39 STUDIO"), holdings.map(FundingCell::asset).toSet())
        val titleCell = cells.single { it.assetKey == "collectible:${title.id}" }
        assertEquals(title.name, titleCell.asset)
        val selected = holdings + titleCell
        click("Manage Cells", scroll = true)
        click("Stem")
        awaitText("0 of 64 selected")
        val list = compose.onNodeWithTag("combine-cell-list")
        fun selectCell(cell: FundingCell) {
            val cellTag = "funding-cell:${cell.key}"
            list.performScrollToNode(hasTestTag(cellTag))
            tag(cellTag)
        }
        selected.forEach(::selectCell)
        capture("native-consolidation-selection-en", live = true)
        click("Clear selection")
        compose.onNodeWithText("0 of 64 selected").assertIsDisplayed()
        compose.onNodeWithText("Review consolidation").assertIsNotEnabled()
        compose.onNodeWithText("Clear selection").assertIsNotEnabled()
        selected.forEach(::selectCell)
        click("Review consolidation")
        val plan = prepared(model, Action.STEM_CONSOLIDATE)
        val summary = plan.review.getJSONObject("consolidation")
        val outputs = summary.getJSONArray("outputs").objects()
        val tokenOutput = outputs.single { it.getString("kind") == "capped" }
        val titleOutput = outputs.single { it.getString("kind") == "collectible" }
        assertEquals(3, summary.getInt("before"))
        assertEquals(2, summary.getInt("after"))
        assertEquals("4000", tokenOutput.getString("amount"))
        assertEquals(tokenId, tokenOutput.getString("type_hash"))
        assertEquals(title.id, titleOutput.getString("type_hash"))
        assertEquals(titleCell.capacity.toString(), titleOutput.getString("capacity"))
        assertEquals(selected.sumOf(FundingCell::capacity) - 100_000.toBigInteger(), outputs.sumOf { it.getString("capacity").toBigInteger() })
        val used = summary.getJSONArray("input_cells").objects().map { it.getJSONObject("out_point").outPointBytes() }.toSet()
        assertEquals(selected.map(FundingCell::key).toSet(), used)
        val references = summary.getJSONArray("asset_references").objects()
        assertEquals(2, references.size)
        assertTrue(references.none { it.outPointBytes() in used })
        compose.runOnUiThread { language.value = "zh-Hans" }
        compose.onNodeWithText("3 个输入 → 2 个输出").assertIsDisplayed()
        capture("native-consolidation-review-zh", live = true)
        val receipt = certify(model, Action.STEM_CONSOLIDATE, "签名并合并")
        val stored = files.receipts().single { it.id == receipt.id }
        assertEquals(summary.toString(), stored.consolidation)
        assertEquals("[]", stored.inputs)
        compose.runOnUiThread { language.value = "en" }
        click("Output Cells", scroll = true)
        compose.onNodeWithText("40 STUDIO").performScrollTo().assertIsDisplayed()
        capture("native-consolidation-receipt-en", live = true)
        val merged = outPoint(receipt.id, tokenOutput.getLong("index")).outPointBytes()
        val kept = outPoint(receipt.id, titleOutput.getLong("index")).outPointBytes()
        val live = ledger.consolidationCells(chain, emptyList()).available
        assertTrue(live.none { it.key in used })
        assertEquals("40 STUDIO", live.single { it.key == merged }.asset)
        assertEquals(title.name, live.single { it.key == kept }.asset)
        val current = ledger.collectibles().single { it.id == title.id }
        assertTrue(current.held)
        assertEquals(title.stateHash, current.stateHash)
        assertEquals("4000", ledger.cappedTokens().single { it.id == tokenId }.circulating)
        tag("wallet-up-link", scroll = true)
        tag("wallet-up-link")
        return kept
    }

    private fun verifyUnifiedAssetLibrary(model: WalletModel, files: WalletFiles, tokenId: String, collectibleId: String,
        wrapped: BridgeToken?) {
        val tokenTag = "wallet-library-capped-$tokenId"
        val collectibleTag = "wallet-library-native-$collectibleId"
        fun awaitTag(value: String) = await { compose.onAllNodes(hasTestTag(value)).fetchSemanticsNodes().isNotEmpty() }
        awaitTag(tokenTag)
        if (wrapped != null) awaitTag("wallet-library-token-${wrapped.id}")
        compose.onNodeWithTag("wallet-up-link").assertDoesNotExist()
        compose.onNodeWithTag("wallet-send").assertExists()
        if (compose.runOnUiThread { model.ckbBalance == null && model.ckbStatus?.let { it != NODE_CATCHING_UP } == true }) {
            compose.onNodeWithTag("wallet-balance-status-ckb", useUnmergedTree = true).assertTextContains("Balance unavailable")
        }
        compose.onNodeWithTag(tokenTag).performScrollTo().assertIsDisplayed()
        capture("library-tokens-en", live = true)
        tag("asset-search-toggle", scroll = true)
        field("Asset name or ID").assertIsFocused()
        compose.onNodeWithTag("wallet-send").assertDoesNotExist()
        field("Asset name or ID").performTextReplacement("studio")
        awaitTag(tokenTag)
        field("Asset name or ID").performTextReplacement(tokenId.uppercase())
        awaitTag(tokenTag)
        tag(tokenTag, scroll = true)
        awaitTag("wallet-capped-detail")
        click("Pin asset", scroll = true)
        await { compose.runOnUiThread { tokenId in model.pinnedAssets(ShowcaseKind.CAPPED_TOKEN) } }
        compose.navigateUp("Assets", scroll = true)
        field("Asset name or ID").assertTextContains(tokenId.uppercase())
        tag("asset-filter-pinned")
        awaitTag(tokenTag)
        if (wrapped != null) {
            compose.onNodeWithTag("wallet-library-token-${wrapped.id}").assertDoesNotExist()
            tag("asset-filter-pinned")
            field("Asset name or ID").performTextReplacement(wrapped.wrappedTypeHash)
            val bridgeTag = "wallet-library-token-${wrapped.id}"
            awaitTag(bridgeTag)
            compose.onNodeWithTag(tokenTag).assertDoesNotExist()
            tag(bridgeTag, scroll = true)
            click("Asset identity", scroll = true)
            compose.onNodeWithText("Wrapped Stem Type hash").performScrollTo().assertIsDisplayed()
            compose.navigateUp("Assets", scroll = true)
        }
        field("Asset name or ID").performTextReplacement(collectibleId)
        field("Asset name or ID").performImeAction()
        tag("asset-filter-collectibles")
        awaitTag(collectibleTag)
        compose.runOnUiThread { language.value = "zh-Hans" }
        try {
            awaitText("代币与藏品")
            field("资产名称或 ID").assertTextContains(collectibleId)
            capture("library-collectibles-zh", live = true)
        } finally {
            compose.runOnUiThread { language.value = "en" }
        }
        tag(collectibleTag, scroll = true)
        awaitTag("wallet-native-collectible-detail")
        click("Manage collectible", scroll = true)
        click("Pin collectible", scroll = true)
        await { compose.runOnUiThread { collectibleId in model.pinnedAssets(ShowcaseKind.NATIVE_COLLECTIBLE) } }
        compose.navigateUp("Assets", scroll = true)
        field("Asset name or ID").assertTextContains(collectibleId)
        tag("asset-filter-pinned")
        awaitTag(collectibleTag)
        val scope = compose.runOnUiThread { checkNotNull(model.profile).let {
            it.getJSONObject("ckb").getString("genesis") + "/" + it.getJSONObject("stem").getString("genesis")
        } }
        val showcase = files.showcase()
        assertEquals(setOf(tokenId), showcase.pinned(scope, 0, ShowcaseKind.CAPPED_TOKEN))
        assertEquals(setOf(collectibleId), showcase.pinned(scope, 0, ShowcaseKind.NATIVE_COLLECTIBLE))
        assertTrue(showcase.pinned(scope, 1, ShowcaseKind.CAPPED_TOKEN).isEmpty())
        assertTrue(showcase.pinned(scope, 1, ShowcaseKind.NATIVE_COLLECTIBLE).isEmpty())
        tag("asset-search-toggle", scroll = true)
        field("Asset name or ID").assertDoesNotExist()
        compose.onNodeWithTag("wallet-send").assertExists()
    }

    private fun fundWrappedPayment(model: WalletModel, sender: Ledgers, address: String, asset: BridgeToken): String {
        assertEquals("1200", sender.ckbTokenBalance(asset, sender.ckbIndexTip()))
        assertEquals("0", sender.stemTokenBalance(asset).units)
        compose.runOnUiThread {
            model.review(Action.DEPOSIT, address, "500", "0.01", assetId = asset.id, tokenAmount = "900")
        }
        val review = prepared(model, Action.DEPOSIT).review
        val token = TokenTransfer.read(review.getJSONObject("token"))
        assertEquals(asset.id, token.id)
        assertEquals("900", token.amount)
        assertEquals("300", token.change)
        val id = review.getString("id")
        click("Sign and submit")
        await { compose.runOnUiThread { model.receipt(id)?.submitted == true || (!model.busy && model.error != null) } }
        compose.runOnUiThread { check(model.receipt(id)?.submitted == true) { model.error.orEmpty() } }
        test.sendStatus(2, android.os.Bundle().apply { putString("walletDevnetSubmission", "${Action.DEPOSIT.caption} $id") })
        val seconds = InstrumentationRegistry.getArguments().getString("stemWalletTimeout")?.toLong() ?: 240L
        compose.waitUntil(seconds * 6_000) {
            compose.runOnUiThread {
                val receipt = checkNotNull(model.receipt(id))
                check(receipt.rejected == null) { receipt.rejected.orEmpty() }
                receipt.ckbConfirmed && receipt.certified != null && receipt.settled
            }
        }
        assertEquals("900", sender.stemTokenBalance(asset).units)
        assertEquals("300", sender.ckbTokenBalance(asset, sender.ckbIndexTip()))
        click("Back", scroll = true)
        return id
    }

    private fun withWallet(profile: JSONObject, accounts: WalletAccounts = WalletAccounts.initial, initialReceipts: List<Receipt> = emptyList(),
        picker: TestDocumentPicker? = null, viewportWidth: State<Int?>? = null, heightLimit: Int? = null,
        flow: (WalletModel, WalletFiles, (Int) -> JSONObject) -> Unit) {
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "wallet-native-assets").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val store = ViewModelStore()
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        fun account(index: Int) = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", index), phrase)
        try {
            val wallet = WalletFiles(app).apply {
                create(phrase, PASSWORD)
                profile(profile)
                accounts(accounts)
                if (initialReceipts.isNotEmpty()) receipts(initialReceipts)
            }
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store).also { it.start() }
            }
            compose.setContent {
                val narrow = viewportWidth?.value
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                    if (narrow != null) screenWidthDp = narrow
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                val useDarkTheme = dark.value
                SideEffect {
                    val window = compose.activity.window
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !useDarkTheme
                        isAppearanceLightNavigationBars = !useDarkTheme
                    }
                }
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    val width = if (narrow == null) Modifier.fillMaxWidth() else Modifier.width(narrow.dp)
                    Box(if (heightLimit == null) width.fillMaxHeight() else width.height(heightLimit.dp)) {
                        if (picker == null) StemTheme(dark = useDarkTheme) { Wallet(model) }
                        else CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                            StemTheme(dark = useDarkTheme) { Wallet(model) }
                        }
                    }
                }
            }
            field("Password").performTextReplacement(PASSWORD)
            click("Unlock")
            try {
                await { compose.runOnUiThread { model.unlocked && !model.busy && model.stemBalance != null } }
            } catch (failure: ComposeTimeoutException) {
                val status = compose.runOnUiThread { model.error ?: model.stemStatus }
                throw AssertionError("Wallet did not load the Stem balance: ${status ?: "no status reported"}", failure)
            }
            flow(model, wallet, ::account)
        } finally {
            compose.runOnUiThread { store.clear() }
            phrase.fill(0)
            root.deleteRecursively()
        }
    }

    private fun prepared(model: WalletModel, action: Action): Plan {
        await { compose.runOnUiThread { !model.busy } }
        val plan = compose.runOnUiThread { checkNotNull(model.plan) { model.error.orEmpty() } }
        assertEquals(action, plan.action)
        return plan
    }

    private fun certify(model: WalletModel, action: Action, label: String = "Sign and submit"): Receipt {
        val id = prepared(model, action).review.getString("id")
        click(label)
        await {
            compose.runOnUiThread {
                !model.busy && (model.receipt(id)?.let { it.certified != null || it.rejected != null } == true || model.error != null)
            }
        }
        return compose.runOnUiThread {
            val receipt = checkNotNull(model.receipt(id)) { model.error.orEmpty() }
            check(receipt.certified != null) { receipt.rejected ?: model.error ?: "The payment did not certify" }
            assertEquals(id, model.selectedReceipt)
            receipt
        }
    }

    private fun field(label: String, row: Int? = null) = compose.onNode(fieldMatcher(label, row))

    private fun fieldMatcher(label: String, row: Int?) = hasTestTag("wallet-field:$label").let {
        if (row == null) it else it and hasAnyAncestor(hasTestTag("batch-recipient-$row"))
    }

    private fun awaitField(label: String, row: Int) = await { compose.onAllNodes(fieldMatcher(label, row)).fetchSemanticsNodes().isNotEmpty() }

    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun tag(tag: String, scroll: Boolean = false) {
        val node = compose.onNodeWithTag(tag)
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun awaitText(text: String) = await { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    private fun await(condition: () -> Boolean) = compose.waitUntil(25_000, condition)

    private fun setMetadataChanged(endpoint: URI, enabled: Boolean) = fixtureFlag(endpoint, "test_native_payment_metadata", enabled)

    private fun fixtureFlag(endpoint: URI, method: String, enabled: Boolean) = setFixture(endpoint, method, enabled)

    private fun setFixture(endpoint: URI, method: String, vararg params: Any) {
        val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
            .put("params", JSONArray(params.toList()))
        val connection = endpoint.toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            assertTrue(JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getBoolean("result"))
        } finally {
            connection.disconnect()
        }
    }

    private fun capture(name: String, live: Boolean = false, settleMillis: Long = 250) {
        val argument = if (live) "stemMixedPaymentScreens" else "stemNativePaymentScreens"
        if (InstrumentationRegistry.getArguments().getString(argument) != "true") return
        compose.waitForIdle()
        SystemClock.sleep(settleMillis)
        val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            val family = when {
                !live -> "native-payment"
                InstrumentationRegistry.getArguments().getString("stemWalletProfile") != null -> "bridge-mixed-payment"
                else -> "mixed-payment-devnet"
            }
            File(test.targetContext.filesDir, "$family-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private fun captureAssetWorkspace(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemAssetWorkspaceScreens") != "true") return
        compose.waitForIdle()
        // SystemUI animates the appearance of the clock and gesture bar outside Compose.
        SystemClock.sleep(350)
        val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(2400, bitmap.width)
            assertEquals(1080, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            File(test.targetContext.filesDir, "asset-workspace-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private companion object {
        const val PASSWORD = "native-payment-fixture"
    }
}
