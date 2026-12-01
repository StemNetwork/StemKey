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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.URI

class WalletSeparateDraftsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun reusingARecipientAndAcceptingALinkKeepTheOriginalDraftAndConsumeOnlyTheSignedDraft() {
        val fixture = InstrumentationRegistry.getArguments().getString("stemPaymentAssetFixture")
        assumeTrue(!fixture.isNullOrBlank())
        val profile = testPaymentAssetProfile(checkNotNull(fixture))
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "separate-payment-drafts").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val disk = WalletFiles(app)
        val firstStore = ViewModelStore()
        val secondStore = ViewModelStore()
        val language = mutableStateOf("en")
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        fun address(index: Int) = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", index), phrase).getString("ckb")
        try {
            val receiptAddress = address(1)
            val manualAddress = address(2)
            val requestedAddress = address(3)
            val network = "${testHash("01")}/${testHash("04")}"
            val original = Receipt(testHash("97"), Action.CKB, receiptAddress, "21000000000", "320000", network,
                "", "[]", 200, submitted = true, accepted = true, ckbConfirmed = true)
            val manualScope = PaymentDraftScope(network, 0, RecipientChain.CKB, null, null)
            val manualDraft = SavedPaymentDraft("existing-draft", PaymentDraft(fee = DecimalInput("0.00125"), recipients = listOf(
                PaymentDraftRecipient(manualAddress, DecimalInput("180.05")),
                PaymentDraftRecipient(receiptAddress, DecimalInput("190.25")))))
            disk.apply {
                create(phrase, PASSWORD)
                profile(profile)
                accounts(WalletAccounts.initial.rename(0, "Workshop").add("Reserve").select(0))
                receipts(listOf(original))
                paymentDrafts(mapOf(manualScope to manualDraft))
            }
            val first = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, firstStore).also { it.start() }
            }
            val active = mutableStateOf(first)
            show(active, language)
            unlock(first)
            tag("wallet-tab-activity")
            tag("receipt-${original.id}")
            click("Pay again")
            field("CKB recipient").assertTextContains(receiptAddress)
            field("Amount in CKB").assertTextContains("", substring = false)
            compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsNotEnabled()
            assertEquals(manualDraft, compose.runOnUiThread { first.paymentDraft(manualScope) })
            field("Amount in CKB").performTextReplacement("205")
            click("Back", scroll = true)
            expect { first.displayedReceipt()?.id == original.id }
            click("Back", scroll = true)
            tag("wallet-tab-assets")

            compose.runOnUiThread { first.queuePaymentLink(PaymentRequest.create(profile, RecipientChain.CKB, requestedAddress, "210.5").link()) }
            click("Review request")
            click("Create payment draft")
            field("CKB recipient").assertTextContains(requestedAddress)
            field("Amount in CKB").assertTextContains("210.5")
            click("Back", scroll = true)
            tag("wallet-payment-drafts", scroll = true)
            val firstDrafts = compose.runOnUiThread { first.activePaymentDrafts() }
            assertEquals(3, firstDrafts.size)
            val repeat = firstDrafts.single { (scope, _) -> scope.slot?.origin == PaymentDraftOrigin.RECEIPT }.second
            val request = firstDrafts.single { (scope, _) -> scope.slot?.origin == PaymentDraftOrigin.REQUEST }.second
            assertNotEquals(repeat.id, request.id)
            assertEquals("205", repeat.form.amount.text)
            assertEquals(manualDraft, firstDrafts.single { (scope, _) -> scope == manualScope }.second)
            compose.runOnUiThread { language.value = "zh-Hans" }
            compose.onNodeWithText("已保存的付款草稿", useUnmergedTree = true).assertIsDisplayed()
            capture("drafts-dark-zh", dark = true)
            compose.runOnUiThread { language.value = "en" }
            compose.waitUntil(15_000) { runCatching { disk.paymentDrafts().size == 3 }.getOrDefault(false) }
            val sealed = File(root, "wallet-payment-drafts-v1").readBytes().toString(Charsets.UTF_8)
            assertTrue(listOf(receiptAddress, manualAddress, requestedAddress).none(sealed::contains))

            val reopened = compose.runOnUiThread {
                first.lock()
                firstStore.clear()
                testWalletModel(app, secondStore).also { it.start(); active.value = it }
            }
            unlock(reopened)
            tag("wallet-payment-drafts", scroll = true)
            tag("wallet-draft-${request.id}")
            field("CKB recipient").assertTextContains(requestedAddress)
            field("Amount in CKB").assertTextContains("210.5")
            capture("resumed-request-light-en", dark = false)
            click("Review transaction")
            expect { !reopened.busy && reopened.plan != null }
            assertEquals(request.id, compose.runOnUiThread { reopened.plan?.paymentDraftId })
            click("Sign and submit")
            expect { !reopened.busy && reopened.receipts.any { it.paymentDraftId == request.id } }
            assertNull(compose.runOnUiThread { reopened.activePaymentDrafts().firstOrNull { (_, saved) -> saved.id == request.id } })
            click("Back", scroll = true)
            tag("wallet-draft-${manualDraft.id}")
            field("CKB recipient", 1).assertTextContains(manualAddress)
            field("Amount in CKB", 2).assertTextContains("190.25")
            click("Change fee", scroll = true)
            field("Fee in CKB").assertTextContains("0.00125")
            click("Back", scroll = true)
            tag("wallet-remove-draft-${repeat.id}")
            tag("payment-confirm-discard")
            compose.onNodeWithTag("wallet-draft-${repeat.id}").assertDoesNotExist()
            compose.waitUntil(15_000) { runCatching { disk.paymentDrafts() == mapOf(manualScope to manualDraft) }.getOrDefault(false) }
        } finally {
            compose.runOnUiThread { firstStore.clear(); secondStore.clear() }
            phrase.fill(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun repeatsTheWholeConfirmedBatchWithNewAmountsAndKeepsTheSourceReceipts() {
        val fixture = InstrumentationRegistry.getArguments().getString("stemPaymentAssetFixture")
        assumeTrue(!fixture.isNullOrBlank())
        val profile = testPaymentAssetProfile(checkNotNull(fixture))
        val rpc = URI(profile.getJSONObject("ckb").getString("rpc"))
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "repeat-batch").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val disk = WalletFiles(app)
        val store = ViewModelStore()
        val language = mutableStateOf("en")
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val network = "${testHash("01")}/${testHash("04")}"
        var submittedId: String? = null
        try {
            fun address(index: Int) = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", index),
                phrase).getString("ckb")
            val firstAddress = address(1)
            val secondAddress = address(2)
            val (firstToken, secondToken) = Ledgers(profile).tokens
            fun token(token: BridgeToken, units: String) = JSONObject().put("kind", "token").put("id", token.id)
                .put("symbol", token.symbol).put("decimals", token.decimals).put("amount", units).put("capacity", "14200000000")
            fun recipient(address: String, vararg outputs: JSONObject) = JSONObject().put("recipient", address)
                .put("capacity", outputs.sumOf { it.getString("capacity").toBigInteger() }.toString()).put("outputs", outputs.toList().asJson())
            val ordinary = JSONObject().put("kind", "capacity").put("capacity", "20050000000")
            val collectible = JSONObject().put("kind", "spore").put("id", testHash("55")).put("label", "Original artwork")
                .put("capacity", "14500000000")
            fun confirmed(id: String, vararg recipients: JSONObject): Receipt {
                val batch = JSONObject().put("recipients", recipients.toList().asJson()).put("token_change", emptyList<JSONObject>().asJson())
                val amount = recipients.sumOf { it.getString("capacity").toBigInteger() }.toString()
                return Receipt(id, Action.CKB_BATCH, firstAddress, amount, "300000", network, "", "[]", 200,
                    submitted = true, accepted = true, ckbConfirmed = true, batch = batch.toString())
            }
            val original = confirmed(testHash("97"), recipient(firstAddress, ordinary, token(firstToken, "250"), token(secondToken, "175")),
                recipient(secondAddress, token(secondToken, "375")))
            val artwork = confirmed(testHash("98"), recipient(firstAddress, token(firstToken, "250"), collectible),
                recipient(secondAddress, ordinary))
            disk.create(phrase, PASSWORD)
            disk.profile(profile)
            disk.receipts(listOf(original, artwork))
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store).also { it.start() }
            }
            show(mutableStateOf(model), language)
            unlock(model)
            tag("wallet-tab-activity")
            tag("receipt-${artwork.id}")
            click("New payment to these addresses", scroll = true)
            compose.onNodeWithText("Original artwork").assertDoesNotExist()
            field("CKB recipient", 1).assertTextContains(firstAddress)
            field("CKB recipient", 2).assertTextContains(secondAddress)
            field("Amount in TKN", 1).assertTextContains("", substring = false)
            assertEquals(listOf(PaymentDraftAsset(PaymentAssetKind.TOKEN, firstToken.id)),
                compose.runOnUiThread { model.activePaymentDrafts().single().second.form.recipients?.first()?.assets })
            click("Back", scroll = true)
            expect { model.displayedReceipt()?.id == artwork.id }
            click("Back", scroll = true)
            tag("receipt-${original.id}")
            capture("repeat-batch-source-light-en", dark = false)
            click("View asset activity", scroll = true)
            tag("receipt-asset-activity-${firstToken.id}", scroll = true)
            compose.onNodeWithText("CKB · ${shortAssetId(firstToken.id)}").assertIsDisplayed()
            compose.onNodeWithTag("receipt-${original.id}").assertTextContains("2.5 TKN")
            tag("receipt-${artwork.id}")
            compose.onNodeWithText("Original artwork").assertIsDisplayed()
            click("Activity")
            tag("receipt-${original.id}")
            tag("receipt-asset-activity-${secondToken.id}", scroll = true)
            compose.onNodeWithText("CKB · ${shortAssetId(secondToken.id)}").assertIsDisplayed()
            compose.onNodeWithTag("receipt-${original.id}").assertTextContains("5.5 TKN")
            compose.onNodeWithTag("receipt-${artwork.id}").assertDoesNotExist()
            capture("receipt-same-symbol-activity-light-en", dark = false)
            click("Back to receipt")
            click("Pay again")
            val firstAmounts = compose.onAllNodes(hasTestTag("wallet-field:Amount in TKN") and hasAnyAncestor(hasTestTag("batch-recipient-1")))
            field("CKB recipient", 1).assertTextContains(firstAddress)
            field("CKB recipient", 2).assertTextContains(secondAddress)
            field("Amount in CKB", 1).assertTextContains("", substring = false)
            field("Amount in CKB", 2).assertTextContains("", substring = false)
            compose.onNodeWithTag("batch-separate-ckb-1").performScrollTo().assertIsOn()
            firstAmounts[0].assertTextContains("", substring = false)
            firstAmounts[1].assertTextContains("", substring = false)
            field("Amount in TKN", 2).assertTextContains("", substring = false)
            compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsNotEnabled()
            val repeated = compose.runOnUiThread { model.activePaymentDrafts().first().second }
            val rows = checkNotNull(repeated.form.recipients)
            assertEquals(listOf(firstToken.id, secondToken.id), rows[0].assets.map(PaymentDraftAsset::id))
            assertEquals(listOf(secondToken.id), rows[1].assets.map(PaymentDraftAsset::id))
            assertEquals(DecimalInput("0.001"), repeated.form.fee)
            assertTrue(repeated.form.selectedCells.isEmpty() && !repeated.form.maximum)
            compose.waitUntil(15_000) { disk.paymentDrafts().values.any { it == repeated } }

            compose.runOnUiThread { language.value = "zh-Hans" }
            compose.onNodeWithText("已带入收款人和代币。请输入新金额。").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("收款人 1 · 请输入金额。").assertDoesNotExist()
            capture("repeat-batch-draft-dark-zh", dark = true)
            compose.runOnUiThread { language.value = "en" }
            field("Amount in CKB", 1).performScrollTo().performTextReplacement("210.5")
            firstAmounts[0].performScrollTo().performTextReplacement("1.25")
            firstAmounts[1].performScrollTo().performTextReplacement("2.5")
            field("Amount in TKN", 2).performScrollTo().performTextReplacement("3.75")
            click("Review transaction")
            expect { !model.busy && model.plan != null }
            val plan = compose.runOnUiThread { checkNotNull(model.plan) }
            val newBatch = plan.review.getJSONObject("batch")
            val newRows = newBatch.getJSONArray("recipients").objects()
            assertEquals(listOf(firstAddress, secondAddress), newRows.map { it.getString("recipient") })
            val firstOutputs = newRows[0].getJSONArray("outputs").objects()
            assertEquals("21050000000", firstOutputs.single { it.getString("kind") == "capacity" }.getString("capacity"))
            assertEquals(mapOf(firstToken.id to "125", secondToken.id to "250"),
                firstOutputs.filter { it.getString("kind") == "token" }.associate { it.getString("id") to it.getString("amount") })
            assertEquals("375", newRows[1].getJSONArray("outputs").getJSONObject(0).getString("amount"))
            assertEquals(repeated.id, plan.paymentDraftId)
            val id = plan.review.getString("id").also { submittedId = it }
            assertNotEquals(original.id, id)
            walletFixtureRpc(rpc, "test_receipt_mode", id, "unknown", true)
            walletFixtureRpc(rpc, "test_submission_ack", true)
            click("Sign and submit")
            expect { !model.busy && model.displayedReceipt()?.id == id }
            assertEquals(1, (walletFixtureRpc(rpc, "test_receipt_counts") as JSONObject).getInt("broadcasts"))
            assertEquals(newBatch.toString(), disk.receipts().single { it.id == id }.batch)
            assertEquals(original.batch, disk.receipts().single { it.id == original.id }.batch)
            assertEquals(artwork.batch, disk.receipts().single { it.id == artwork.id }.batch)
            compose.waitUntil(15_000) { disk.paymentDrafts().values.none { it.id == repeated.id } }
        } finally {
            submittedId?.let { walletFixtureRpc(rpc, "test_receipt_mode", it, "unknown", true) }
            compose.runOnUiThread { store.clear() }
            phrase.fill(0)
            root.deleteRecursively()
        }
    }

    private fun show(active: State<WalletModel>, language: State<String>) {
        compose.setContent {
            val dark = language.value == "zh-Hans"
            val config = Configuration(compose.activity.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(language.value))
            }
            val resources = compose.activity.createConfigurationContext(config).resources
            val view = LocalView.current
            SideEffect {
                WindowCompat.getInsetsController(compose.activity.window, view).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                StemTheme(dark = dark) { key(active.value) { Wallet(active.value) } }
            }
        }
    }

    private fun unlock(model: WalletModel) {
        field("Password").performTextReplacement(PASSWORD)
        click("Unlock")
        expect { model.unlocked && !model.busy && model.ckbBalance != null }
    }

    private fun field(label: String, row: Int? = null) = compose.onNode(hasTestTag("wallet-field:$label").let { matcher ->
        if (row == null) matcher else matcher and hasAnyAncestor(hasTestTag("batch-recipient-$row"))
    })

    private fun tag(label: String, scroll: Boolean = false) {
        val node = compose.onNodeWithTag(label)
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun expect(condition: () -> Boolean) = compose.waitUntil(25_000) { compose.runOnUiThread(condition) }

    private fun capture(name: String, dark: Boolean) {
        if (InstrumentationRegistry.getArguments().getString("stemSeparateDraftScreens") != "true") return
        compose.waitForIdle()
        assertEquals(1f, compose.activity.resources.configuration.fontScale)
        val end = SystemClock.uptimeMillis() + 3000
        do {
            val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
            try {
                assertEquals(1080, bitmap.width)
                assertEquals(2400, bitmap.height)
                val ime = compose.runOnUiThread { ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) }
                if (ime != true && dark == (Color.red(bitmap.getPixel(24, 400)) < 128) &&
                    dark == (Color.red(bitmap.getPixel(bitmap.width / 2, bitmap.height - 32)) > 128)) {
                    File(test.targetContext.filesDir, "separate-drafts-$name.png").outputStream().use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    return
                }
            } finally { bitmap.recycle() }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < end)
        error("Couldn’t capture the requested appearance for $name")
    }

    private companion object { const val PASSWORD = "Synthetic separate draft fixture" }
}
