package org.stem.wallet

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.LocaleList
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.ByteArrayOutputStream

class WalletPaymentQrTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun receivingAndImportingPaymentRequestsRequireExplicitConsent() = withWallet { model, profile, picker, root ->
        val account = compose.runOnUiThread { checkNotNull(model.account) }
        compose.chooseAssetNetwork("receive", "ckb")
        click("Request an amount")
        field("Requested amount in CKB", "2.123456789")
        click("Create payment request")
        compose.onNodeWithText("Enter an amount with up to 8 decimal places").assertIsDisplayed()
        field("Requested amount in CKB", "1.25000001")
        click("Create payment request")
        compose.onNodeWithText("CKB payment request").assertIsDisplayed()
        compose.onNodeWithContentDescription("Payment request QR code").assertIsDisplayed()
        capture("receive")
        click("Address only")
        compose.onNodeWithText("Receive on CKB").assertIsDisplayed()
        compose.onNodeWithContentDescription("CKB receiving address QR code").assertIsDisplayed()
        click("Copy address")
        assertEquals(account.getString("ckb"), compose.runOnUiThread {
            compose.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
        })
        capture("address-mode")
        click("Payment link")
        compose.onNodeWithText("CKB payment request").assertIsDisplayed()
        compose.onNodeWithContentDescription("Payment request QR code").assertIsDisplayed()
        click("Copy payment link")
        val clipboard = compose.runOnUiThread { compose.activity.getSystemService(ClipboardManager::class.java).primaryClip }
        val ownLink = checkNotNull(clipboard).getItemAt(0).text.toString()
        // Let Android dismiss its own clipboard preview before capturing the next screen.
        if (screensEnabled()) SystemClock.sleep(8_000)
        val request = PaymentRequest.read(ownLink)
        assertEquals("1.25000001", request.amount)
        assertEquals(account.getString("ckb"), request.recipient)
        compose.navigateUp("Assets")

        queueAndOpen(model, ownLink)
        click("Create payment draft")
        draft(request.recipient, "1.25000001")
        val beneficiary = newRecipient(profile)
        val otherRequest = PaymentRequest.create(profile, RecipientChain.CKB, beneficiary.getString("ckb"), "2.75")
        queueAndOpen(model, otherRequest.link())
        compose.onNodeWithText("This opens a separate payment draft.").assertIsDisplayed()
        capture("review")
        click("Cancel")
        draft(request.recipient, "1.25000001")
        click("Review request")
        click("Create payment draft")
        draft(otherRequest.recipient, "2.75")
        compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsEnabled()
        compose.runOnUiThread { assertNull(model.plan) }

        val foreign = PaymentRequest.create(profile, RecipientChain.STEM, beneficiary.getString("stem"), "8")
        val wrongQr = qr(File(root, "foreign.png"), foreign.link())
        click("Scan QR")
        capture("scan-sheet")
        picker.result = Uri.fromFile(wrongQr)
        click("Choose QR image")
        awaitText("This request uses Stem. Choose that network to pay.")
        compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsNotEnabled()
        assertEquals(otherRequest.recipient, compose.runOnUiThread { model.activePaymentDrafts().first().second.form.recipient })
        click("Keep current draft")
        draft(otherRequest.recipient, "2.75")
        compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsEnabled()

        val wrongGenesis = ownLink.replace(testHash("01"), testHash("0a"))
        compose.runOnUiThread {
            compose.activity.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Wrong network", wrongGenesis))
        }
        click("Paste")
        awaitText("This request belongs to a different CKB network")
        compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsNotEnabled()
        click("Keep current draft")
        draft(otherRequest.recipient, "2.75")

        chooseImage(picker, qr(File(root, "request.png"), ownLink))
        awaitText("Review payment request")
        compose.onNodeWithText("2.75 → 1.25000001 CKB").assertIsDisplayed()
        click("Replace payment details")
        draft(request.recipient, "1.25000001")
        val stemAddress = beneficiary.getString("stem")
        chooseImage(picker, qr(File(root, "wrong-chain-address.png"), stemAddress))
        awaitText("This is a Stem address. Enter a CKB address for this payment.")
        draft(stemAddress, "1.25000001")
        compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsNotEnabled()
        chooseImage(picker, qr(File(root, "address.png"), otherRequest.recipient))
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText(otherRequest.recipient)).fetchSemanticsNodes().isNotEmpty()
        }
        draft(otherRequest.recipient, "1.25000001")
        compose.runOnUiThread {
            assertNull(model.plan)
            assertEquals(emptyList<Receipt>(), model.activeReceipts())
        }
        if (screensEnabled()) qr(File(instrumentation.targetContext.filesDir, "request-camera-fixture.png"), otherRequest.link())
    }

    @Test
    fun configuredTokenRequestsBindTheirChainAndTypeThroughReceiveScanAndReview() {
        val fixture = InstrumentationRegistry.getArguments().getString("stemWatchHoldingsFixture")
        assumeTrue("Requires the watched holdings fixture", fixture != null)
        val metadata = JSONObject(java.util.Base64.getDecoder().decode(checkNotNull(fixture)).decodeToString())
        val profile = testPaymentAssetProfile(fixture).apply {
            getJSONObject("stem").put("lock_code", metadata.getString("stem_lock_code"))
        }
        val language = mutableStateOf("en")
        val dark = mutableStateOf(true)
        withWallet(profile, language, dark) { model, _, picker, root ->
            compose.runOnUiThread { model.start() }
            val (token, other) = compose.runOnUiThread { model.tokens }
            assertEquals(token.symbol, other.symbol)
            val beneficiary = newRecipient(profile)
            fun tapTag(id: String) = compose.onNodeWithTag(id).performScrollTo().assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            fun action(chain: RecipientChain, label: String) =
                compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(hasTestTag("wallet-token-${chain.profileKey}")))
            tapTag("wallet-library-token-${token.id}")
            fun receive(chain: RecipientChain): PaymentRequest {
                action(chain, "Receive").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
                click("Request an amount")
                field("Requested amount in ${token.symbol}", "1.25")
                click("Create payment request")
                compose.onNodeWithTag("wallet-request-amount").assertTextContains("1.25 ${token.symbol}")
                compose.onNodeWithContentDescription("Payment request QR code").assertIsDisplayed()
                if (chain == RecipientChain.CKB) {
                    compose.runOnUiThread {
                        language.value = "zh-Hans"
                        dark.value = false
                        val clear = android.graphics.Color.TRANSPARENT
                        val bars = SystemBarStyle.light(clear, clear)
                        compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                    }
                    compose.onNodeWithTag("wallet-request-amount").assertTextContains("1.25 ${token.symbol}")
                    capture("token-receive-ckb-light-zh")
                    compose.runOnUiThread {
                        language.value = "en"
                        dark.value = true
                        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                        compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                    }
                }
                click("Copy payment link")
                val link = compose.runOnUiThread {
                    val board = compose.activity.getSystemService(ClipboardManager::class.java)
                    checkNotNull(board.primaryClip).getItemAt(0).text.toString()
                }
                val app = instrumentation.targetContext
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(app.packageName)
                assertEquals(MainActivity::class.java.name, app.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.name)
                val resolved = runBlocking { model.readPaymentLink(link, chain) }
                assertEquals(token.paymentOption(chain).typeHash, resolved.token?.typeHash)
                assertEquals("1.25", resolved.amount)
                compose.navigateUp(token.symbol, scroll = true)
                return resolved
            }
            val ckb = receive(RecipientChain.CKB)
            val stem = receive(RecipientChain.STEM)
            assertEquals(token.id, ckb.token?.typeHash)
            assertEquals(token.wrappedTypeHash, stem.token?.typeHash)
            assertEquals(false, runBlocking {
                runCatching { model.readPaymentLink(ckb.link().replace(token.id, token.wrappedTypeHash)) }.isSuccess
            })

            val send = action(RecipientChain.CKB, "Send").performScrollTo()
            compose.waitUntil(15_000) { runCatching { send.assertIsEnabled() }.isSuccess }
            send.performSemanticsAction(SemanticsActions.OnClick)
            val recipient = beneficiary.getString("ckb")
            val wrongToken = PaymentRequest.createToken(profile, RecipientChain.CKB, recipient, "1.25", other.paymentOption(RecipientChain.CKB))
            chooseImage(picker, qr(File(root, "different-token.png"), wrongToken.link()))
            awaitText("This request is for a different token.")
            click("Keep current draft")
            val payment = PaymentRequest.createToken(profile, RecipientChain.CKB, recipient, "1.25", token.paymentOption(RecipientChain.CKB))
            chooseImage(picker, qr(File(root, "token.png"), payment.link()))
            awaitText("Review payment request")
            compose.onNode(hasText("Type hash") and hasClickAction()).performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText(token.id).performScrollTo().assertIsDisplayed()
            click("Fill payment details")
            compose.onNodeWithTag("wallet-field:CKB recipient").assertTextContains(recipient)
            compose.onNodeWithTag("wallet-field:Amount in ${token.symbol}").assertTextContains("1.25")
            val previousDraft = compose.runOnUiThread { model.paymentDraft(model.paymentDraftScope(RecipientChain.CKB, token.id)) }

            queueAndOpen(model, payment.link())
            compose.onNodeWithText("1.25 ${token.symbol}").assertIsDisplayed()
            val createDraft = compose.onNodeWithTag("wallet-payment-request-confirm")
            compose.waitUntil(15_000) { runCatching { createDraft.assertIsEnabled() }.isSuccess }
            if (screensEnabled()) SystemClock.sleep(8_000)
            capture("token-linked-review")
            click("Create payment draft")
            compose.onNodeWithTag("batch-recipient-1").assertIsDisplayed()
            assertEquals(previousDraft, compose.runOnUiThread { model.paymentDraft(model.paymentDraftScope(RecipientChain.CKB, token.id)) })
            val updated = PaymentRequest.createToken(profile, RecipientChain.CKB, recipient, "2.75", token.paymentOption(RecipientChain.CKB))
            val field = compose.onNode(hasTestTag("wallet-field:CKB recipient") and hasAnyAncestor(hasTestTag("batch-recipient-1")))
            field.performScrollTo().performTextReplacement(updated.link())
            compose.onNode(hasText("Review request") and hasClickAction()).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("1.25 → 2.75 ${token.symbol}").assertIsDisplayed()
            click("Replace payment details")
            click("Review transaction")
            compose.waitUntil(20_000) { compose.runOnUiThread { !model.busy && model.plan != null } }
            val reviewed = compose.runOnUiThread { checkNotNull(model.plan).review }
            val row = reviewed.getJSONObject("batch").getJSONArray("recipients").getJSONObject(0)
            assertEquals(recipient, row.getString("recipient"))
            val output = row.getJSONArray("outputs").objects().single { it.getString("kind") == "token" }
            assertEquals(token.id, output.getString("id"))
            assertEquals(updated.token?.units.toString(), output.getString("amount"))
            assertEquals(emptyList<Receipt>(), compose.runOnUiThread { model.activeReceipts() })
        }
    }

    @Test
    fun standaloneCkbRequestsKeepExactTokenIdentityFromReceiveToPaymentReview() {
        val fixture = InstrumentationRegistry.getArguments().getString("stemStandaloneCkbTokenFixture")
        assumeTrue("Requires wallet_balance_fixture.py --standalone-xudt", fixture != null)
        val profile = testStandaloneCkbTokenProfile(checkNotNull(fixture))
        val configured = profile.getJSONObject("ckb").getJSONArray("payment_tokens")
        val otherType = JSONObject(configured.getJSONObject(0).toString())
        otherType.getJSONObject("type").put("args", testHash("29"))
        configured.put(otherType)
        val language = mutableStateOf("en")
        val dark = mutableStateOf(true)
        withWallet(profile, language, dark) { model, _, picker, root ->
            compose.runOnUiThread { model.start() }
            val (held, empty) = compose.runOnUiThread {
                assertEquals(emptyList<BridgeToken>(), model.tokens)
                model.ckbPaymentTokens
            }
            assertEquals(held.symbol, empty.symbol)
            assertEquals("0", runBlocking { model.availablePaymentAsset(RecipientChain.CKB, empty.paymentOption().draft()) })
            fun press(label: String) = compose.onNode(hasText(label) and hasClickAction()).performScrollTo().assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            fun asset(id: String) = compose.onNodeWithTag("wallet-receive-asset-$id").performScrollTo().assertIsDisplayed()
            fun qrPayload(): String {
                val qr = compose.onNodeWithTag("wallet-receive-qr").assertIsDisplayed().captureToImage().asAndroidBitmap()
                val png = ByteArrayOutputStream().apply { check(qr.compress(Bitmap.CompressFormat.PNG, 100, this)) }.toByteArray()
                return WalletQr.fromImage(png.inputStream())
            }
            fun enterAmount(value: String) {
                press("Request an amount")
                field("Requested amount in DEMO", "1.251")
                compose.onNode(hasText("Create payment request") and hasClickAction()).assertIsNotEnabled()
                field("Requested amount in DEMO", value)
                click("Create payment request")
            }

            compose.chooseAssetNetwork("receive", "ckb")
            press("Choose asset")
            asset(held.id)
            asset(empty.id)
            capture("standalone-ckb-assets-dark-en")
            asset(empty.id).performSemanticsAction(SemanticsActions.OnClick)
            enterAmount("2.25")
            val first = PaymentRequest.read(qrPayload())
            assertEquals(empty.id, first.token?.typeHash)
            assertEquals("225", first.token?.units.toString())
            press("Choose asset")
            asset("ckb").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("wallet-request-amount").assertDoesNotExist()
            assertEquals(first.recipient, qrPayload())
            compose.navigateUp("Assets", scroll = true)

            compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag("ckb-holding-${held.id}")).fetchSemanticsNodes().isNotEmpty()
            }
            press("DEMO")
            compose.onNodeWithTag("ckb-token-receive-${held.id}").performScrollTo().assertIsEnabled()
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("Receive DEMO").assertIsDisplayed()
            enterAmount("1.25")
            val payload = qrPayload()
            val request = PaymentRequest.read(payload)
            assertEquals(held.id, request.token?.typeHash)
            assertEquals("125", request.token?.units.toString())
            assertEquals(profile.getJSONObject("ckb").getString("genesis"), request.genesis)
            compose.runOnUiThread {
                language.value = "zh-Hant"
                dark.value = false
                val clear = android.graphics.Color.TRANSPARENT
                val bars = SystemBarStyle.light(clear, clear)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            compose.onNodeWithTag("wallet-request-amount").assertTextContains("1.25 DEMO")
            capture("standalone-ckb-request-light-hant")
            assertEquals(payload, qrPayload())
            compose.runOnUiThread {
                language.value = "en"
                dark.value = true
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            compose.onNode(hasText("Share payment link") and hasClickAction()).assertIsEnabled()
            click("Copy payment link")
            assertEquals(payload, compose.runOnUiThread {
                val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
                clipboard.primaryClip?.getItemAt(0)?.text?.toString()
            })
            val destination = newRecipient(profile)
            runBlocking {
                suspend fun rejected(link: String) = runCatching { model.readPaymentLink(link) }.exceptionOrNull()
                val valid = model.readPaymentLink(payload)
                assertEquals(held.paymentOption(), valid.token?.option)
                assertEquals("This payment request uses an unavailable token Type",
                    rejected(payload.replace(held.id, testHash("ef")))?.message)
                assertEquals(PaymentRequestNetworkMismatch::class.java,
                    rejected(payload.replace(request.genesis, testHash("ef")))?.javaClass)
                val wrongChain = PaymentRequest.createToken(profile, RecipientChain.STEM, destination.getString("stem"), "1.25",
                    held.paymentOption())
                assertEquals("This payment request uses an unavailable token Type",
                    rejected(wrongChain.link())?.message)
            }

            queueAndOpen(model, payload)
            compose.onNode(hasText("1.25 DEMO") and hasAnyAncestor(hasTestTag("wallet-payment-request-review"))).assertIsDisplayed()
            val confirm = compose.onNodeWithTag("wallet-payment-request-confirm")
            compose.waitUntil(15_000) { runCatching { confirm.assertIsEnabled() }.isSuccess }
            compose.onNodeWithTag("wallet-payment-request-balance").assertTextContains("123.45 DEMO")
            assertEquals(emptyList<Pair<PaymentDraftScope, SavedPaymentDraft>>(), compose.runOnUiThread { model.activePaymentDrafts() })
            click("Create payment draft")
            val (scope, draft) = compose.runOnUiThread { model.activePaymentDrafts().single() }
            assertEquals(PaymentAssetKind.TOKEN, scope.assetKind)
            assertEquals(held.id, scope.asset)
            assertEquals("1.25", draft.form.recipients?.single()?.assets?.single()?.amount?.text)
            assertNull(compose.runOnUiThread { model.plan })

            val incoming = PaymentRequest.createToken(profile, RecipientChain.CKB, destination.getString("ckb"), "2.5", held.paymentOption())
            chooseImage(picker, qr(File(root, "standalone-xudt.png"), incoming.link()))
            awaitText("Review payment request")
            compose.onNodeWithText("1.25 → 2.5 DEMO").assertIsDisplayed()
            click("Replace payment details")
            click("Review transaction")
            compose.waitUntil(20_000) { compose.runOnUiThread { !model.busy && (model.plan != null || model.error != null) } }
            val plan = compose.runOnUiThread { checkNotNull(model.plan) { model.error.orEmpty() } }
            val row = plan.review.getJSONObject("batch").getJSONArray("recipients").getJSONObject(0)
            val token = row.getJSONArray("outputs").objects().single { it.getString("kind") == "token" }
            assertEquals(destination.getString("ckb"), row.getString("recipient"))
            assertEquals(held.id, token.getString("id"))
            assertEquals("250", token.getString("amount"))
            awaitText("Sign and submit")
            capture("standalone-ckb-transaction-dark-en")
            assertEquals(emptyList<Receipt>(), compose.runOnUiThread { model.activeReceipts() })
        }
    }

    @Test
    fun aRequestReplacesOnlyItsRecipientAndClearsThatRecipientsAssetsAfterConsent() {
        val fixture = InstrumentationRegistry.getArguments().getString("stemWatchHoldingsFixture")
        assumeTrue("Requires the Spore fixture", fixture != null)
        val profile = testPaymentAssetProfile(checkNotNull(fixture))
        val language = mutableStateOf("en")
        val dark = mutableStateOf(true)
        withWallet(profile, language, dark) { model, _, _, _ ->
            val account = compose.runOnUiThread { checkNotNull(model.account) }
            val newAddress = newRecipient(profile).getString("ckb")
            val request = PaymentRequest.create(profile, RecipientChain.CKB, newAddress, "175.25")
            val scope = compose.runOnUiThread { model.paymentDraftScope(RecipientChain.CKB) }
            val spore = compose.runOnUiThread { model.spores.first() }
            val originalAddress = account.getString("ckb")
            val first = PaymentDraftRecipient(originalAddress, DecimalInput("250"),
                listOf(PaymentDraftAsset(PaymentAssetKind.SPORE, spore.id)))
            val second = PaymentDraftRecipient(originalAddress, DecimalInput("100"))
            val original = PaymentDraft(recipients = listOf(first, second), fee = DecimalInput("0.01"),
                selectedCells = listOf(outPoint(testHash("42"), 0).outPointBytes()))
            val draftId = compose.runOnUiThread {
                assertEquals(true, model.savePaymentDraft(scope, original))
                checkNotNull(model.paymentDraft(scope)).id
            }
            fun openDraft() = compose.onNodeWithTag("wallet-draft-$draftId").performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("wallet-payment-drafts").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            openDraft()
            val recipient = compose.onNode(hasTestTag("wallet-field:CKB recipient") and hasAnyAncestor(hasTestTag("batch-recipient-1")))
            val reviewRequest = compose.onNode(hasText("Review request") and hasClickAction())
            fun enter() {
                recipient.performScrollTo().performTextReplacement(request.link())
                reviewRequest.performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
                assertEquals(original, compose.runOnUiThread { model.paymentDraft(scope)?.form })
            }
            enter()
            for (locale in listOf("en", "zh-Hans")) for (night in listOf(true, false)) {
                val chinese = locale == "zh-Hans"
                compose.runOnUiThread {
                    language.value = locale
                    dark.value = night
                    val clear = android.graphics.Color.TRANSPARENT
                    val bars = if (night) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
                    compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                }
                val effects = hasAnyAncestor(hasTestTag("wallet-request-replacement-effects"))
                for (text in listOf(
                    if (chinese) "收款人 1 的变更" else "Changes to recipient 1",
                    "250 → 175.25 CKB", originalAddress, newAddress, spore.label,
                    if (chinese) "手动选择 → 自动选择" else "Manual → Automatic",
                )) compose.onNode(hasText(text) and effects).assertIsDisplayed()
                compose.onNodeWithTag("wallet-payment-request-confirm").assertIsDisplayed()
                capture("batch-replace-${if (night) "dark" else "light"}-$locale")
            }
            compose.runOnUiThread { language.value = "en" }
            click("Cancel")
            recipient.assertTextContains(originalAddress)
            assertEquals(original, compose.runOnUiThread { model.paymentDraft(scope)?.form })
            enter()
            click("Replace recipient 1’s details")
            recipient.assertTextContains(newAddress)
            val filled = compose.runOnUiThread { checkNotNull(model.paymentDraft(scope)).form }
            assertEquals(listOf(PaymentDraftRecipient(newAddress, DecimalInput("175.25")), second), filled.recipients)
            assertEquals(emptyList<String>(), filled.selectedCells)
            assertEquals(original.fee, filled.fee)
            assertEquals(false, filled.maximum)
            compose.onNodeWithTag("batch-spore-${spore.id}").assertDoesNotExist()
            compose.onNode(hasText("Review transaction") and hasClickAction()).assertIsEnabled()
            click("Review transaction")
            compose.waitUntil(20_000) { compose.runOnUiThread { !model.busy && model.plan != null } }
            val reviewed = compose.runOnUiThread { checkNotNull(model.plan).review }
            val rows = reviewed.getJSONObject("batch").getJSONArray("recipients").objects()
            assertEquals(listOf(newAddress, originalAddress), rows.map { it.getString("recipient") })
            assertEquals(listOf("17525000000", "10000000000"), rows.map { it.getString("capacity") })
            assertEquals(listOf("capacity", "capacity"), rows.flatMap { row ->
                row.getJSONArray("outputs").objects().map { it.getString("kind") }
            })
            assertEquals(emptyList<Receipt>(), compose.runOnUiThread { model.activeReceipts() })
            click("Edit transaction")
            compose.onNodeWithTag("wallet-up-link").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            openDraft()
            recipient.assertTextContains(newAddress)
            assertEquals(filled, compose.runOnUiThread { model.paymentDraft(scope)?.form })
        }
    }

    @Test
    fun readsARequestFromTheLiveCamera() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stemLiveQr") == "true")
        withWallet { model, profile, _, _ ->
            assertEquals(PackageManager.PERMISSION_GRANTED, compose.activity.checkSelfPermission(Manifest.permission.CAMERA))
            val account = compose.runOnUiThread { checkNotNull(model.account) }
            val initial = PaymentRequest.create(profile, RecipientChain.CKB, account.getString("ckb"), "1")
            queueAndOpen(model, initial.link())
            click("Create payment draft")
            click("Scan QR")
            click("Use camera")
            awaitText("Review payment request", timeout = 25_000)
            compose.onNodeWithText("2.75 CKB").assertIsDisplayed()
            capture("camera-result")
            click("Replace payment details")
            draft(newRecipient(profile).getString("ckb"), "2.75")
            compose.runOnUiThread { assertNull(model.plan) }
        }
    }

    private fun withWallet(profile: JSONObject = testWalletProfile("Payment test network"),
        language: State<String> = mutableStateOf("en"), dark: State<Boolean> = mutableStateOf(true),
        block: (WalletModel, JSONObject, TestDocumentPicker, File) -> Unit) {
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "payment-qr").toFile()
        val app = isolatedApplication(context, root)
        val store = ViewModelStore()
        val picker = TestDocumentPicker()
        try {
            WalletFiles(app).also {
                it.create(PHRASE, PASSWORD)
                it.profile(profile)
            }
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store)
            }
            compose.setContent {
                val configuration = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(configuration).resources
                StemTheme(dark = dark.value) {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker,
                        LocalConfiguration provides configuration, LocalResources provides resources) { Wallet(model) }
                }
            }
            field("Password", PASSWORD)
            click("Unlock")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
            block(model, profile, picker, root)
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    private fun queueAndOpen(model: WalletModel, link: String) {
        compose.runOnUiThread { model.queuePaymentLink(link) }
        click("Review request")
        compose.onNodeWithText("Review payment request").assertIsDisplayed()
    }

    private fun chooseImage(picker: TestDocumentPicker, file: File) {
        click("Scan QR")
        picker.result = Uri.fromFile(file)
        click("Choose QR image")
    }

    private fun draft(recipient: String, amount: String) {
        compose.onNodeWithTag("wallet-field:CKB recipient").assertTextContains(recipient)
        compose.onNodeWithTag("wallet-field:Amount in CKB").assertTextContains(amount)
    }

    private fun click(text: String) = compose.onNode(hasText(text) and hasClickAction()).assertIsEnabled()
        .performSemanticsAction(SemanticsActions.OnClick)

    private fun field(label: String, text: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(text)

    private fun awaitText(text: String, timeout: Long = 10_000) {
        compose.waitUntil(timeout) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    private fun newRecipient(profile: JSONObject): JSONObject = NativeWallet.json("account", JSONObject()
        .put("profile", profile).put("account_index", 1), PHRASE)

    private fun qr(file: File, text: String): File {
        val image = WalletQr.bitmap(text)
        try { file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { image.recycle() }
        return file
    }

    private fun screensEnabled() = InstrumentationRegistry.getArguments().getString("stemPaymentScreens") == "true"

    private fun capture(name: String) {
        if (!screensEnabled()) return
        compose.waitForIdle()
        SystemClock.sleep(250)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            val output = File(instrumentation.targetContext.filesDir, "request-$name.png")
            output.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private companion object {
        val PHRASE = ("abandon ".repeat(11) + "about").toByteArray()
        const val PASSWORD = "Synthetic QR fixture"
    }
}
