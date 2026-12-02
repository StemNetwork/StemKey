package org.stem.wallet

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import android.util.Base64
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.core.os.LocaleListCompat
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class WalletDevnetTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var model: WalletModel
    private var timeout = 240_000L

    @Test
    fun pairedDevicesReturnOfflineApprovalsAndRevokeEachOther() = exercisePairedApprovalInbox(RecipientChain.CKB)

    @Test
    fun pairedApprovalInboxReceivesCertifiedStemPayment() = exercisePairedApprovalInbox(RecipientChain.STEM)

    private fun browserFixture(name: String, text: String) {
        val directory = instrumentation.targetContext.filesDir
        val file = File(directory, "browser-peer-$name")
        val temporary = File(directory, "$name.tmp")
        temporary.writeText(text)
        check(temporary.renameTo(file))
    }

    private fun pairBrowserFixture(relay: String, name: String, screenshot: String): PairedPeer {
        fun hub() = compose.runOnUiThread { checkNotNull(model.peerDevices) }
        tab("settings")
        click("Paired devices", scroll = true)
        fill("HTTPS relay address", relay)
        click("Save relay")
        await("browser relay configured") { !it.busy && it.peerDevices?.relay == relay }
        click("Create pairing code")
        await("phone pairing invitation") { !it.busy && it.peerDevices?.pairing != null }
        browserFixture("invitation", checkNotNull(hub().pairing).invitation)
        await("browser comparison code") { !it.busy && it.peerDevices?.candidate != null }
        browserFixture("comparison", checkNotNull(hub().candidate).code)
        assertTrue(hub().peers.isEmpty())
        captureArtworkFixture(screenshot)
        hostFile("browser-peer", "confirmed")
        assertTrue(hub().peers.isEmpty())
        click("Codes match")
        await("paired with Chromium") { !it.busy && it.peerDevices?.peers?.size == 1 }
        val peer = hub().peers.single()
        compose.onNodeWithTag("rename-peer-${peer.id}").performScrollTo().performClick()
        compose.onNodeWithTag("wallet-field:Device name").performTextReplacement(name)
        click("Save name")
        await("device labeled") { !it.busy && it.peerDevices?.peers?.singleOrNull()?.name == name }
        click("Back")
        return peer
    }

    private fun browserFixtureCkb(profile: JSONObject, method: String, vararg parameters: Any): Any {
        val url = URI(profile.getJSONObject("ckb").getString("rpc")).toURL()
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            connection.setRequestProperty("Content-Type", "application/json")
            val request = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
                .put("params", JSONArray(parameters.toList()))
            connection.outputStream.use { it.write(request.toString().toByteArray()) }
            val reply = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            check(reply.isNull("error")) { reply.getJSONObject("error").toString() }
            return reply.get("result")
        } finally { connection.disconnect() }
    }

    @Test
    fun browserFundingAccessCanBeGrantedAndRevoked() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("stemBrowserFunding") == "true")
        val relay = checkNotNull(arguments.getString("stemPeerRelay"))
        val site = AppSite.read(checkNotNull(arguments.getString("stemBrowserSite")))
        val profile = connect(requireBridge = false)
        val original = compose.runOnUiThread { checkNotNull(model.account) }
        val expected = JSONObject()
        for (chain in listOf("ckb", "stem")) {
            expected.put(chain, JSONObject().put("genesis", profile.getJSONObject(chain).getString("genesis"))
                .put("address", original.getString(chain)))
        }
        val peer = pairBrowserFixture(relay, "Workshop browser", "funding100-pair")
        browserFixture("website-funding.json", expected.toString())
        tab("apps")
        await("website asked to connect") { it.browserConnections.singleOrNull()?.site?.origin == site.origin }
        click("Website requests · 1", scroll = true)
        fun openConsent(funding: Boolean) {
            await("website asked for the expected permissions") {
                it.browserConnections.singleOrNull()?.let { request ->
                    request.site.origin == site.origin && request.item.peerId == peer.id && request.connection().funding == funding
                } == true
            }
            val request = compose.runOnUiThread { model.browserConnections.single() }
            compose.onNodeWithTag("browser-connection-${request.item.message.id}").performScrollTo().performClick()
            compose.onNodeWithTag("wallet-app-consent-origin").assertTextContains(site.origin)
        }
        openConsent(false)
        compose.onNodeWithText("Funding access").assertDoesNotExist()
        click("Connect account")
        await("ordinary connection saved") { !it.busy && it.appGrants.singleOrNull()?.funding == false }
        val grantId = compose.runOnUiThread { model.appGrants.single().id }
        captureArtworkFixture("funding100-consent") {
            openConsent(true)
            compose.onNodeWithText("Funding access").assertIsDisplayed()
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasText("Connect and share funding") and hasClickAction() and isEnabled())
                    .fetchSemanticsNodes().size == 1
            }
        }
        click("Connect and share funding")
        await("funding permission added to the existing grant") {
            !it.busy && it.appGrants.singleOrNull()?.let { grant -> grant.funding && grant.id == grantId } == true
        }
        compose.runOnUiThread { model.addAccount("Savings") }
        await("different account selected on the phone") { !it.busy && it.accounts.selected.name == "Savings" }
        browserFixture("funding-account-switched", "selected")
        hostFile("browser-peer", "funding-queried")
        compose.navigateUp("Apps")
        click("Connected apps · 1", scroll = true)
        compose.onNodeWithText("Can read this account’s funding Cells and assets").assertIsDisplayed()
        captureArtworkFixture("funding100-connected")
        click("Stop sharing funding")
        await("funding permission removed while the connection stays") {
            !it.busy && it.appGrants.singleOrNull()?.let { grant -> grant.id == grantId && !grant.funding } == true
        }
        compose.onNodeWithText("Stop sharing funding").assertDoesNotExist()
        captureArtworkFixture("funding100-revoked")
        browserFixture("funding-revoked", "revoked")
        hostFile("browser-peer", "funding-complete")
        fixtureEvent("walletDevnetTransactions", "Website funding access verified")
    }

    @Test
    fun browserMessagesSignExactTextOnlyForTheirOrigin() {
        val options = InstrumentationRegistry.getArguments()
        assumeTrue(options.getString("stemBrowserMessages") == "true")
        val relay = checkNotNull(options.getString("stemPeerRelay"))
        val site = AppSite.read(checkNotNull(options.getString("stemBrowserSite")))
        val profile = connect(requireBridge = false)
        val owner = compose.runOnUiThread { checkNotNull(model.account) }
        val history = compose.runOnUiThread { model.activeReceipts().map(Receipt::id) }
        val fixture = JSONObject().put("owner", owner.getString("args"))
        for (chain in listOf("stem", "ckb")) {
            val label = if (chain == "stem") "Stem" else "CKB"
            fixture.put(chain, JSONObject().put("chain", chain).put("genesis", profile.getJSONObject(chain).getString("genesis"))
                .put("title", "$label sign-in request").put("nonce", "workshop-$chain-session-4821")
                .put("message", "Sign in to Workshop Supply.\nSession $chain-4821 · Café team"))
        }
        val browser = "Workshop browser"
        val peer = pairBrowserFixture(relay, browser, "app-message100-pair")
        browserFixture("website-messages.json", fixture.toString())
        tab("apps")
        await("website asked to connect") { it.browserConnections.singleOrNull()?.site?.origin == site.origin }
        click("Website requests · 1", scroll = true)
        val connection = compose.runOnUiThread { model.browserConnections.single() }
        assertEquals(peer.id, connection.item.peerId)
        captureArtworkFixture("app-message100-connect") {
            compose.onNodeWithTag("browser-connection-${connection.item.message.id}").performScrollTo().performClick()
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasText("Connect account") and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
            }
        }
        click("Connect account")
        await("website granted the personal account") { !it.busy && it.appGrants.singleOrNull()?.peer == peer.id }
        hostFile("browser-peer", "message-pending")
        await("both messages awaiting review") {
            !it.busy && it.appRequests.size == 2 && it.appRequests.all { row -> row.kind == AppRequestKind.MESSAGE && row.state() == "pending" }
        }
        captureArtworkFixture("app-message100-inbox")
        fun openReview(id: String) {
            compose.onNodeWithTag("app-request-$id").performScrollTo().performClick()
            click("Review message")
            await("message ready for review") { !it.busy && it.appReview?.takeIf { review -> review.requestId == id }?.message != null }
            compose.onNodeWithTag("wallet-app-message-review").assertIsDisplayed()
            compose.onNodeWithText(site.origin, substring = true).assertIsDisplayed()
            compose.onNodeWithText(browser, substring = true).assertIsDisplayed()
        }
        for (chain in listOf("stem", "ckb")) {
            val expected = fixture.getJSONObject(chain)
            val request = compose.runOnUiThread { model.appRequests.single { it.title == expected.getString("title") } }
            openReview(request.id)
            compose.onNodeWithText(expected.getString("message")).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Sign and submit").assertDoesNotExist()
            captureArtworkFixture("app-message100-review-$chain")
            click("Sign and return")
            await("message proof saved for the website") { !it.busy && it.appRequests.any { row -> row.id == request.id && row.state() == "signed" } }
            val proof = compose.runOnUiThread { checkNotNull(model.appRequests.single { it.id == request.id }.signed) }
            val checked = NativeWallet.json("message_verify", JSONObject().put("profile", profile).put("proof", proof))
            assertEquals("current", checked.getString("status"))
            assertEquals(expected.getString("message"), checked.getJSONObject("claims").getString("message"))
            assertEquals(expected.getString("nonce"), checked.getJSONObject("claims").getString("nonce"))
            compose.onNodeWithText("Save proof file").assertIsDisplayed()
            if (chain == "stem") captureArtworkFixture("app-message100-signed")
            click("Done")
        }
        assertEquals(history, compose.runOnUiThread { model.activeReceipts().map(Receipt::id) })
        browserFixture("message-signed", "ready")
        val expiring = hostFile("browser-peer", "message-expiring")
        openReview(expiring)
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasText("This message request has expired.")).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText("Sign and return").assertDoesNotExist()
        captureArtworkFixture("app-message100-expired")
        browserFixture("message-expired", "refused")
        hostFile("browser-peer", "message-complete")
        await("disconnect removed access to saved proofs") { it.appGrants.isEmpty() && it.appRequests.isEmpty() }
        fixtureEvent("walletDevnetTransactions", "Website message proofs verified")
    }

    @Test
    fun externalMessageLinksResumeAfterUnlockAndExport() {
        val picker = TestDocumentPicker()
        val profile = connect(requireBridge = false, picker = picker)
        compose.runOnUiThread { model.addAccount("Savings") }
        await("second signing account created") { !it.busy && it.accounts.selected.name == "Savings" }
        val savings = compose.runOnUiThread { checkNotNull(model.account) }
        compose.runOnUiThread { model.selectAccount(0) }
        await("first signing account selected") { !it.busy && it.accounts.selectedIndex == 0 }
        val owner = compose.runOnUiThread { checkNotNull(model.account) }
        val origin = "https://id.northline.example"
        val literal = "Confirm your address for the Northline studio portal.\nSession 815 · Café desk  "
        val now = java.time.Instant.now().epochSecond
        fun claims(chain: String, address: String) = JSONObject().put("format", MESSAGE_REQUEST_FORMAT).put("chain", chain)
            .put("genesis", profile.getJSONObject(chain).getString("genesis")).put("address", address).put("origin", origin)
            .put("nonce", "northline-message-815").put("issued_at", now - 10).put("expires_at", now + 280).put("message", literal)
        fun open(document: JSONObject): String {
            val data = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(document.toString().toByteArray())
            val link = "stemwallet://message/v1?data=$data"
            compose.runOnUiThread {
                val activity = compose.activity
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE)
                    .setPackage(activity.packageName))
            }
            await("Android delivered the external message request") { it.pendingMessageLink == link }
            return link
        }
        fun waitForMessage(text: String) {
            compose.waitUntil(15_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1 }
        }
        tab("settings")
        click("Lock wallet", scroll = true)
        await("wallet locked before link delivery") { !it.unlocked }
        val draft = claims("ckb", savings.getString("ckb"))
        val pending = open(draft)
        compose.onNodeWithText("Unlock to review a message request.").assertIsDisplayed()
        compose.onNodeWithText(literal).assertDoesNotExist()
        compose.onNodeWithText(origin).assertDoesNotExist()
        captureArtworkFixture("message-link100-locked")
        fill("Password", TEST_PASSWORD)
        click("Unlock")
        await("wallet unlocked for message") { it.unlocked && !it.busy && it.pendingMessageLink == pending }
        captureArtworkFixture("message-link100-received")
        click("Review message")
        waitForMessage("Switch to Savings")
        assertEquals(0, compose.runOnUiThread { model.accounts.selectedIndex })
        compose.onNodeWithText("Sign message").assertDoesNotExist()
        captureArtworkFixture("message-link100-account")
        click("Switch to Savings")
        await("user selected the addressed signing account") { !it.busy && it.accounts.selected.name == "Savings" }
        waitForMessage("Review message request")
        compose.onNodeWithText(origin).assertIsDisplayed()
        compose.onNodeWithText("The requester supplied this website. Its identity is unverified.").assertIsDisplayed()
        compose.onNodeWithText(literal).assertIsDisplayed()
        captureArtworkFixture("message-link100-review")
        click("Sign message")
        waitForMessage("Message signed")
        val proofFile = File(instrumentation.targetContext.cacheDir, "linked-message-proof.json")
        try {
            compose.runOnUiThread { picker.result = Uri.fromFile(proofFile) }
            click("Save proof file", scroll = true)
            waitForMessage("File saved")
            captureArtworkFixture("message-link100-signed")
            val proof = JSONObject(proofFile.readText())
            val verified = NativeWallet.json("message_verify", JSONObject().put("profile", profile).put("proof", proof.toString()))
            assertEquals("current", verified.getString("status"))
            val verifiedClaims = verified.getJSONObject("claims")
            assertEquals(literal, verifiedClaims.getString("message"))
            assertEquals(origin, verifiedClaims.getString("origin"))
            assertEquals(savings.getString("ckb"), verifiedClaims.getString("address"))
            assertEquals(draft.getString("nonce"), verifiedClaims.getString("nonce"))
            assertTrue(compose.runOnUiThread { model.activeReceipts().isEmpty() })
        } finally { proofFile.delete() }

        val wrongNetwork = open(claims("stem", owner.getString("stem")).put("genesis", testHash("19")))
        compose.onNodeWithText("Message signed").assertIsDisplayed()
        click("Done")
        assertEquals(wrongNetwork, compose.runOnUiThread { model.pendingMessageLink })
        click("Review message")
        waitForMessage("Message belongs to a different network genesis")
        compose.onNodeWithText("Sign message").assertDoesNotExist()
        click("Dismiss request")
        assertEquals(null, compose.runOnUiThread { model.pendingMessageLink })

        open(claims("stem", savings.getString("stem")).put("issued_at", now - 60).put("expires_at", now - 1))
        click("Review message")
        waitForMessage("This message request has expired")
        captureArtworkFixture("message-link100-expired")
        click("Dismiss request")
        assertEquals(null, compose.runOnUiThread { model.pendingMessageLink })

        val stem = claims("stem", savings.getString("stem")).put("nonce", "northline-stem-challenge-815")
        open(stem)
        click("Review message")
        waitForMessage("Review message request")
        compose.onNodeWithText("Switch to Savings").assertDoesNotExist()
        compose.onNodeWithText("Stem").assertIsDisplayed()
        click("Sign message")
        waitForMessage("Message signed")
        try {
            compose.runOnUiThread { picker.result = Uri.fromFile(proofFile) }
            click("Save proof file", scroll = true)
            waitForMessage("File saved")
            val verified = NativeWallet.json("message_verify", JSONObject().put("profile", profile).put("proof", proofFile.readText()))
            assertEquals("current", verified.getString("status"))
            val checked = verified.getJSONObject("claims")
            assertEquals("stem", checked.getString("chain"))
            assertEquals(savings.getString("stem"), checked.getString("address"))
            assertEquals(literal, checked.getString("message"))
            assertEquals(stem.getString("nonce"), checked.getString("nonce"))
        } finally { proofFile.delete() }
        click("Done")
        assertEquals(null, compose.runOnUiThread { model.pendingMessageLink })
        assertTrue(compose.runOnUiThread { model.activeReceipts().isEmpty() })
        fixtureEvent("walletDevnetTransactions", "External message link proof verified")
    }

    @Test
    fun externalContractRequestsSignAndExportWithoutBroadcast() {
        val encoded = InstrumentationRegistry.getArguments().getString("stemExternalContract")
        assumeTrue(!encoded.isNullOrBlank())
        val request = JSONObject(Base64.decode(checkNotNull(encoded), Base64.URL_SAFE or Base64.NO_WRAP).toString(Charsets.UTF_8))
        val ckb = request.getString("chain") == "ckb"
        val chain = if (ckb) "ckb" else "stem"
        val picker = TestDocumentPicker()
        val profile = connect(requireBridge = false, picker = picker)
        val signer = compose.runOnUiThread { checkNotNull(model.account).getString(chain) }
        val history = compose.runOnUiThread { model.activeReceipts().map(Receipt::id) }
        val context = instrumentation.targetContext
        val input = File(context.cacheDir, "external-contract-request.json")
        val output = File(context.cacheDir, "external-contract-result.json")
        val transactionData = File(context.cacheDir, "external-contract-reviewed.json")
        val screenshot = "external-contract100-$chain"

        fun packet(body: JSONObject) = JSONObject().put("format", EXTERNAL_CONTRACT_FORMAT).put("signer", signer).put("request", body)
        fun importFile(body: JSONObject) {
            input.writeText(packet(body).toString())
            compose.runOnUiThread { picker.result = Uri.fromFile(input) }
            click("Open request file")
        }
        fun deliverLink(body: JSONObject) {
            val bytes = packet(body).toString().toByteArray(Charsets.UTF_8)
            val link = "stemwallet://contract/v1?data=" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            compose.runOnUiThread {
                val activity = compose.activity
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE)
                    .setPackage(activity.packageName))
            }
            await("Android received the contract link") { it.pendingContractLink == link }
        }
        fun review(id: String): JSONObject {
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("Review transaction") and hasClickAction()).fetchSemanticsNodes().size == 1 }
            click("Review transaction")
            await("external contract reviewed independently") { !it.busy && it.externalContractReview?.id == id }
            return compose.runOnUiThread { checkNotNull(model.externalContractReview).summary }
        }
        fun live(point: JSONObject): Boolean = if (ckb) {
            (browserFixtureCkb(profile, "get_live_cell", point, true) as JSONObject).getString("status") == "live"
        } else NativeWallet.json("prove_live", JSONObject().put("profile", profile).put("point", point)).getBoolean("live")

        try {
            if (ckb) {
                tab("apps")
                click("Contract requests", scroll = true)
                importFile(request)
            } else {
                tab("settings")
                click("Lock wallet", scroll = true)
                await("wallet locked for external contract") { !it.unlocked }
                deliverLink(request)
                compose.onNodeWithText("Unlock to review a contract request.").assertIsDisplayed()
                compose.onNodeWithText(request.getString("title")).assertDoesNotExist()
                captureArtworkFixture("$screenshot-locked")
                fill("Password", TEST_PASSWORD)
                click("Unlock")
                await("wallet unlocked for external contract") { it.unlocked && !it.busy }
                click("Open request")
            }
            await("external contract saved") { !it.busy && it.externalContracts.singleOrNull()?.result == null && it.externalContracts.size == 1 }
            val entry = compose.runOnUiThread { model.externalContracts.single() }
            assertEquals(if (ckb) ContractRequestSource.FILE else ContractRequestSource.LINK, entry.source)
            val summary = review(entry.id)
            assertEquals(if (ckb) 3 else 2, summary.getJSONArray("inputs").length())
            assertEquals("1000000", summary.getString("fee"))
            assertEquals("100000000000", summary.getString("wallet_inputs"))
            assertEquals("95999000000", summary.getString("wallet_outputs"))
            assertEquals(1, summary.getJSONArray("groups").objects().count { it.optJSONObject("seal")?.optInt("size") == 65 })
            captureArtworkFixture("$screenshot-review")
            compose.onNodeWithTag("contract-json-preview").assertDoesNotExist()
            click("Full transaction data", scroll = true)
            val preview = compose.onNodeWithTag("contract-json-preview")
            val previewText = preview.fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
            assertTrue(previewText.startsWith("{"))
            assertTrue(previewText.length <= 1201)
            if (entry.content.length > 1200) {
                assertTrue(previewText.endsWith("…"))
                compose.onNodeWithText("This preview is shortened. Save the JSON file to inspect every field.").assertExists()
            }
            compose.runOnUiThread { picker.result = Uri.fromFile(transactionData) }
            click("Save transaction data", scroll = true)
            compose.waitUntil(15_000) { transactionData.isFile && transactionData.readText() == entry.content }
            assertEquals(request.get("transaction").toString(), JSONObject(transactionData.readText()).get("transaction").toString())
            compose.onNodeWithText("Sign contract").assertIsEnabled()
            preview.performScrollTo().assertIsDisplayed()
            captureArtworkFixture("$screenshot-full-data")
            val recovered = withAppJournalWriteBlocked {
                click("Sign contract")
                await("signature retained despite a journal write failure") {
                    !it.busy && it.signingRecovery.singleOrNull() is AppSigningRecovery.External
                }
                val result = compose.runOnUiThread { model.signingRecovery.single() as AppSigningRecovery.External }
                assertEquals(entry, WalletLibraryStore(context).load().files.apps().contracts.single())
                compose.onNodeWithText("Signature ready").assertIsDisplayed()
                compose.onNodeWithText("Sign contract").assertDoesNotExist()
                captureArtworkFixture("$screenshot-recovery-en")
                click("Inspect signed data", scroll = true)
                compose.onNodeWithTag("contract-json-preview").assertExists()
                compose.runOnUiThread { picker.result = Uri.fromFile(output) }
                click("Save signed transaction", scroll = true)
                compose.waitUntil(15_000) { output.isFile && output.readText() == result.result }

                compose.runOnUiThread { model.lock() }
                await("locked wallet hides session results") { !it.unlocked && it.signingRecovery.isEmpty() }
                fill("Password", TEST_PASSWORD)
                click("Unlock")
                await("the same wallet reopened with the result still available") {
                    it.unlocked && !it.busy && it.signingRecovery.singleOrNull() == result
                }
                compose.onNodeWithText("Signature ready").assertIsDisplayed()
                click("Contract requests")
                compose.onNodeWithTag("external-contract-${entry.id}").performScrollTo().performClick()
                compose.onNodeWithText("Signature ready").assertIsDisplayed()
                result
            }
            click("Retry wallet save")
            await("partial signature saved locally") { !it.busy && it.externalContracts.singleOrNull()?.result != null }
            val saved = WalletLibraryStore(context).load().files.apps().contracts.single()
            assertEquals(entry.id, saved.id)
            assertEquals(0, saved.account)
            assertEquals(recovered.result, saved.result)
            assertTrue(compose.runOnUiThread { model.signingRecovery.isEmpty() })
            val result = JSONObject(checkNotNull(saved.result))
            assertEquals(APP_CONTRACT_PROTOCOL, result.getString("protocol"))
            assertFalse(result.getBoolean("broadcast"))
            assertEquals(summary.getString("tx_id"), result.getString("txId"))
            val txId = result.getString("txId")
            val point = JSONObject().put("tx_hash", txId).put("index", "0x0")
            assertFalse(live(point))

            click("Done")
            compose.onNodeWithTag("external-contract-${entry.id}").performScrollTo().performClick()
            compose.onNodeWithText("Contract signed").assertIsDisplayed()
            click("Inspect signed data", scroll = true)
            compose.onNodeWithTag("contract-json-preview").assertExists()
            compose.runOnUiThread { picker.result = Uri.fromFile(output) }
            click("Save signed transaction", scroll = true)
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("File saved")).fetchSemanticsNodes().size == 1 }
            assertEquals(saved.result, output.readText())
            captureArtworkFixture("$screenshot-export")
            click("Done")
            captureArtworkFixture("$screenshot-list")

            val repeat = JSONObject(request.toString()).put("title", "Recheck the workshop transaction")
            if (ckb) {
                deliverLink(repeat)
                click("Open request")
            } else importFile(repeat)
            await("second contract reached the request list") { !it.busy && it.externalContracts.size == 2 }
            val pending = compose.runOnUiThread { model.externalContracts.single { it.result == null } }
            assertNotEquals(entry.source, pending.source)
            review(pending.id)

            if (ckb) {
                val transaction = result.getJSONObject("transaction")
                val original = request.getJSONObject("transaction")
                val witnesses = transaction.getJSONArray("witnesses")
                val before = original.getJSONArray("witnesses")
                for (index in 1 until before.length()) assertEquals(before.getString(index), witnesses.getString(index))
                assertEquals(txId, browserFixtureCkb(profile, "send_transaction", transaction, "passthrough"))
                compose.waitUntil(timeout) { live(point).also { if (!it) browserFixtureCkb(profile, "generate_block") } }
            } else {
                val stem = profile.getJSONObject("stem")
                NativeWallet.json("stem_submit", JSONObject().put("host", stem.getString("host")).put("port", stem.getInt("port"))
                    .put("transaction", result.getString("transaction")))
                compose.waitUntil(timeout) { live(point) }
                assertEquals(1, NativeWallet.json("prove_live", JSONObject().put("profile", profile).put("point", point)).getInt("type_count"))
            }
            click("Sign contract")
            await("spent Cell prevented a second signature", allowError = true) {
                !it.busy && it.error?.contains("spent or unavailable") == true && it.externalContracts.count { item -> item.result != null } == 1
            }
            compose.onNodeWithText("Sign contract").assertDoesNotExist()
            compose.onNodeWithText("Back to request").assertIsDisplayed()
            captureArtworkFixture("$screenshot-stale")
            assertEquals(history, compose.runOnUiThread { model.activeReceipts().map(Receipt::id) })
            fixtureEvent("walletDevnetTransactions", "External contract export $txId")
        } finally {
            input.delete()
            output.delete()
            transactionData.delete()
        }
    }

    @Test
    fun externalDaoDepositPrepareAndClaim() {
        val encoded = InstrumentationRegistry.getArguments().getString("stemExternalContract")
        assumeTrue(!encoded.isNullOrBlank())
        val deposit = JSONObject(Base64.decode(checkNotNull(encoded), Base64.URL_SAFE).toString(Charsets.UTF_8))
        val picker = TestDocumentPicker()
        val language = mutableStateOf("en")
        val profile = connect(requireBridge = false, picker = picker, language = language)
        val signer = compose.runOnUiThread { checkNotNull(model.account).getString("ckb") }
        val context = instrumentation.targetContext
        val input = File(context.cacheDir, "dao-contract-request.json")
        val export = File(context.cacheDir, "dao-contract-result.json")
        val fee = 1_000_000L
        val principal = 50_000_000_000L

        fun rpc(method: String, vararg args: Any) = browserFixtureCkb(profile, method, *args)
        fun point(hash: String, index: Int = 0) = JSONObject().put("tx_hash", hash).put("index", "0x${index.toString(16)}")
        fun atom(value: Long) = "0x${value.toString(16)}"
        fun number(value: String) = value.removePrefix("0x").toLong(16)
        fun le(value: Long) = (0 until 8).joinToString("") { "%02x".format((value ushr (8 * it)) and 255) }
        fun typeWitness(index: Long) = "0x1c00000010000000100000001c00000008000000" + le(index)
        fun request(title: String, tx: JSONObject) = JSONObject(deposit.toString()).put("title", title).put("transaction", tx)
        fun import(body: JSONObject): String {
            val title = body.getString("title")
            input.writeText(JSONObject().put("format", EXTERNAL_CONTRACT_FORMAT).put("signer", signer).put("request", body).toString())
            compose.runOnUiThread { picker.result = Uri.fromFile(input) }
            click("Open request file")
            await("DAO request $title saved") { !it.busy && it.externalContracts.any { item -> item.title == title } }
            return compose.runOnUiThread { model.externalContracts.single { it.title == title }.id }
        }
        fun review(id: String, phase: String): JSONObject {
            click("Review transaction")
            await("DAO $phase review") { !it.busy && it.externalContractReview?.id == id }
            val summary = compose.runOnUiThread { checkNotNull(model.externalContractReview).summary }
            assertEquals(fee.toString(), summary.getString("fee"))
            val action = summary.getJSONArray("dao").objects().single()
            assertEquals(phase, action.getString("action"))
            assertTrue(action.getBoolean("wallet"))
            assertEquals(principal.toString(), action.getString("principal"))
            if (phase == "claim") {
                compose.onNodeWithText("Matured at").assertIsDisplayed()
                compose.onNodeWithText("Network fee · 0.01 CKB").assertIsDisplayed()
                try {
                    compose.runOnUiThread { language.value = "zh-Hans" }
                    compose.onNodeWithText("审查 CKB DAO 交易").performScrollTo().assertIsDisplayed()
                    compose.onNodeWithText("解锁于").performScrollTo().assertIsDisplayed()
                    click("DAO 区块与时间锁详情", scroll = true)
                    compose.onNodeWithText("交易时间锁").performScrollTo().assertIsDisplayed()
                    captureArtworkFixture("dao100-claim-hans")
                    compose.runOnUiThread { language.value = "zh-Hant" }
                    compose.onNodeWithText("交易時間鎖").performScrollTo().assertIsDisplayed()
                    captureArtworkFixture("dao100-claim-hant")
                    click("DAO 區塊與時間鎖詳情", scroll = true)
                    compose.onNodeWithText("審查 CKB DAO 交易").performScrollTo()
                } finally {
                    compose.runOnUiThread { language.value = "en" }
                }
            }
            captureArtworkFixture("dao100-$phase")
            return action
        }
        fun reject(id: String, reason: String) {
            click("Review transaction")
            await("DAO request rejected with $reason", allowError = true) { !it.busy && it.error?.contains(reason) == true }
            assertEquals(null, compose.runOnUiThread { model.externalContractReview })
            assertEquals(null, compose.runOnUiThread { model.externalContracts.single { it.id == id }.result })
            compose.onNodeWithText("Sign contract").assertDoesNotExist()
            click("Contract requests")
        }
        fun live(hash: String, index: Int = 0) = (rpc("get_live_cell", point(hash, index), true) as JSONObject).getString("status") == "live"
        fun signAndCommit(id: String, phase: String): Pair<String, JSONObject> {
            click("Sign contract")
            await("DAO $phase signed") { !it.busy && it.externalContracts.any { item -> item.id == id && item.result != null } }
            val saved = compose.runOnUiThread { checkNotNull(model.externalContracts.single { it.id == id }.result) }
            val expected = JSONObject(saved)
            val txId = expected.getString("txId")
            assertFalse(expected.getBoolean("broadcast"))
            assertFalse(live(txId))
            compose.runOnUiThread { picker.result = Uri.fromFile(export) }
            click("Save signed transaction", scroll = true)
            compose.waitUntil(15_000) { export.isFile && export.readText() == saved }
            if (phase == "claim") captureArtworkFixture("dao100-export")
            val signed = JSONObject(export.readText()).getJSONObject("transaction")
            if (phase == "claim") assertTrue(signed.getJSONArray("witnesses").getString(0).endsWith(le(1)))
            assertEquals(txId, rpc("send_transaction", signed, "passthrough"))
            compose.waitUntil(30_000) { live(txId).also { if (!it) rpc("generate_block") } }
            val state = (rpc("get_transaction", txId) as JSONObject).getJSONObject("tx_status")
            assertEquals("committed", state.getString("status"))
            val header = rpc("get_header", state.getString("block_hash")) as JSONObject
            assertEquals(header.getString("hash"), rpc("get_block_hash", header.getString("number")))
            fixtureEvent("walletDevnetTransactions", "External DAO $phase $txId")
            click("Done")
            export.delete()
            return txId to header
        }

        try {
            tab("apps")
            click("Contract requests", scroll = true)
            val depositId = import(deposit)
            review(depositId, "deposit")
            val (depositHash, depositHeader) = signAndCommit(depositId, "deposit")
            val depositTx = deposit.getJSONObject("transaction")
            val deposited = depositTx.getJSONArray("outputs").getJSONObject(0)
            val change = JSONObject(depositTx.getJSONArray("outputs").getJSONObject(1).toString())
            change.put("capacity", atom(number(change.getString("capacity")) - fee))
            fun spend(p: JSONObject, since: Long = 0) = JSONObject().put("previous_output", p).put("since", atom(since))
            val prepTx = JSONObject(depositTx.toString())
                .put("inputs", JSONArray().put(spend(point(depositHash))).put(spend(point(depositHash, 1))))
                .put("outputs", JSONArray().put(deposited).put(change))
                .put("outputs_data", JSONArray().put("0x" + le(number(depositHeader.getString("number")))).put("0x"))
                .put("header_deps", JSONArray().put(depositHeader.getString("hash")))
            val invalidPrep = JSONObject(prepTx.toString())
            invalidPrep.getJSONArray("outputs").getJSONObject(0).put("capacity", atom(principal - 1))
            reject(import(request("Alter the deposit principal", invalidPrep)), "must preserve the deposit principal")
            val prepId = import(request("Prepare to withdraw 500 CKB", prepTx))
            review(prepId, "prepare")
            val (prepHash, prepHeader) = signAndCommit(prepId, "prepare")
            assertFalse(live(depositHash))

            val maximum = number(rpc("calculate_dao_maximum_withdraw", point(depositHash), prepHeader.getString("hash")) as String)
            assertTrue(maximum > principal)
            val depositEpoch = number(depositHeader.getString("epoch"))
            val unlockedAt = depositEpoch + 180
            val claimTx = JSONObject(depositTx.toString())
                .put("inputs", JSONArray().put(spend(point(prepHash), 0x2000_0000_0000_0000L or unlockedAt)))
                .put("outputs", JSONArray().put(change.put("capacity", atom(maximum - fee))))
                .put("outputs_data", JSONArray().put("0x"))
                .put("header_deps", JSONArray().put(prepHeader.getString("hash")).put(depositHeader.getString("hash")))
                .put("witnesses", JSONArray().put(typeWitness(1)))
            val claimId = import(request("Claim Nervos DAO withdrawal", claimTx))
            reject(claimId, "input time lock has not matured")
            val wrongIndex = JSONObject(claimTx.toString()).put("witnesses", JSONArray().put(typeWitness(257)))
            reject(import(request("Change the deposit header index", wrongIndex)), "Invalid Nervos DAO deposit Header Dep index")
            val wrongLock = JSONObject(claimTx.toString())
            wrongLock.getJSONArray("inputs").getJSONObject(0).put("since", atom(0x2000_0000_0000_0000L or (unlockedAt - 1)))
            reject(import(request("Change the DAO time lock", wrongLock)), "earlier than the minimum unlock epoch")

            fun epochOrdinal(encoded: Long): Long = (encoded and 0xff_ffffL) * 65_536 +
                ((encoded ushr 24) and 0xffff) * 65_536 / (encoded ushr 40)
            val maturity = epochOrdinal(unlockedAt)
            val deadline = android.os.SystemClock.elapsedRealtime() + timeout
            while (epochOrdinal(number((rpc("get_tip_header") as JSONObject).getString("epoch"))) < maturity) {
                check(android.os.SystemClock.elapsedRealtime() < deadline) { "Nervos DAO maturity did not advance" }
                rpc("generate_block")
            }
            compose.onNodeWithTag("external-contract-$claimId").performScrollTo().performClick()
            val action = review(claimId, "claim")
            assertEquals(maximum.toString(), action.getString("claimable"))
            assertEquals((maximum - principal).toString(), action.getString("compensation"))
            assertEquals(unlockedAt and 0xff_ffffL, action.getJSONObject("minimum_epoch").getLong("number"))
            signAndCommit(claimId, "claim")
            assertFalse(live(prepHash))
        } finally {
            input.delete()
            export.delete()
        }
    }

    @Test
    fun chromiumAndAndroidExchangeContractFilesAndSignatures() {
        val options = InstrumentationRegistry.getArguments()
        val relay = options.getString("stemPeerRelay")
        val requestArg = options.getString("stemExternalContract")
        val signatureArg = options.getString("stemExternalSignature")
        assumeTrue(!relay.isNullOrBlank() && !requestArg.isNullOrBlank() && !signatureArg.isNullOrBlank())
        fun decode(input: String?) = JSONObject(Base64.decode(checkNotNull(input), Base64.URL_SAFE or Base64.NO_WRAP).toString(Charsets.UTF_8))
        val request = decode(requestArg)
        val remote = decode(signatureArg)
        val chain = request.getString("chain")
        val profile = connect(requireBridge = false)
        val peerName = "Studio Chromium"
        val peer = pairBrowserFixture(checkNotNull(relay), peerName, "browser-contract100-$chain-pair")
        val history = compose.runOnUiThread { model.activeReceipts().map(Receipt::id) }
        assertEquals(1f, compose.activity.resources.configuration.fontScale)

        fun current(title: String) = compose.runOnUiThread { model.externalContracts.single { it.title == title } }
        fun openIncoming(title: String, result: Boolean) {
            await("Chromium contract request arrived") { wallet ->
                wallet.peerInboxPreviews.any { (item, preview) ->
                    item.peerId == peer.id && preview.contract && preview.title == title && preview.reply == result
                }
            }
            val item = compose.runOnUiThread { model.peerInboxPreviews.entries.single { (_, preview) ->
                preview.title == title && preview.reply == result
            }.key }
            compose.onNodeWithTag("peer-message-${item.message.id}").performScrollTo().performClick()
            await("Chromium contract request reviewed") { !it.busy && it.peerContractReview?.item == item }
        }
        fun send(button: String) {
            val selected = compose.runOnUiThread { model.peerDevices?.pendingDeliveries }
            assertEquals(0, selected)
            click(button, scroll = true)
            click(peerName, scroll = true)
            await("encrypted Chromium delivery sent") {
                !it.busy && it.peerQueueNotice == peerName && it.peerDevices?.pendingDeliveries == 0
            }
        }

        val browserTitle = request.getString("title")
        browserFixture("contract-request.json", ExternalContractDocument(request, null).encode().toString())
        tab("apps")
        click("Contract requests", scroll = true)
        openIncoming(browserTitle, result = false)
        captureArtworkFixture("browser-contract100-$chain-received")
        click("Open contract request")
        await("Chromium request saved locally") { !it.busy && it.externalContracts.singleOrNull()?.title == browserTitle }
        click("Review transaction")
        await("original Chromium transaction reviewed") { !it.busy && it.externalContractReview != null }
        val txId = compose.runOnUiThread { checkNotNull(model.externalContractReview).summary.getString("tx_id") }
        click("Sign contract")
        await("Chromium request signed") { !it.busy && it.externalContracts.singleOrNull()?.result != null }
        send("Send signatures to paired device")
        val browserResult = JSONObject(hostFile("browser-peer", "contract-download"))
        assertEquals(current(browserTitle).result, browserResult.toString())
        assertEquals(txId, browserResult.getString("txId"))

        val androidTitle = "Android contract follow-up"
        val otherRequest = JSONObject(request.toString()).put("title", androidTitle)
        val otherDocument = ExternalContractDocument(otherRequest, null)
        val foreignResult = JSONObject().put("protocol", APP_CONTRACT_PROTOCOL).put("chain", chain)
            .put("genesis", request.getString("genesis")).put("txId", txId).put("transaction", remote.get("transaction"))
            .put("signedGroup", remote.getInt("signedGroup")).put("broadcast", false)
        browserFixture("contract-signatures.json", foreignResult.toString())
        compose.runOnUiThread { model.importExternalContract(otherDocument.encode().toString(), ContractRequestSource.FILE) }
        await("second contract imported for sending") { !it.busy && it.externalContracts.any { entry -> entry.title == androidTitle } }
        send("Send to paired device")
        click("Contract requests")
        openIncoming(androidTitle, result = true)
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        assertEquals(null, current(androidTitle).result)
        captureArtworkFixture("browser-contract100-$chain-signatures")
        click("Save signatures")
        await("externally signed Chromium result saved") { !it.busy && it.externalContracts.any { entry ->
            entry.title == androidTitle && entry.result != null && entry.account == null
        } }
        val androidId = current(androidTitle).id
        click("Review transaction")
        await("second transaction reviewed") { !it.busy && it.externalContractReview?.id == androidId }
        click("Sign contract")
        await("Chromium and Android signatures merged") { !it.busy && it.externalContracts.any { entry ->
            entry.title == androidTitle && entry.account == 0
        } }
        val result = JSONObject(checkNotNull(current(androidTitle).result))
        assertEquals(2, result.getJSONArray("signedGroups").length())
        assertFalse(result.getBoolean("broadcast"))
        val importedTitle = "Downloaded contract"
        val importedRequest = JSONObject(request.toString()).put("title", importedTitle)
        compose.runOnUiThread { model.importExternalContract(ExternalContractDocument(importedRequest, null).encode().toString(),
            ContractRequestSource.FILE) }
        await("downloaded request imported") { !it.busy && it.externalContracts.any { entry -> entry.title == importedTitle } }
        val importedId = current(importedTitle).id
        compose.runOnUiThread { model.inspectExternalContractSignatures(importedId, browserResult.toString()) }
        await("downloaded signature verified before local signing") {
            !it.busy && it.externalContractMerge?.id == importedId && it.externalContractMerge?.preview?.getInt("verified") == 1
        }
        click("Save signatures")
        await("downloaded signature stored without local attribution") { wallet ->
            !wallet.busy && wallet.externalContracts.any { it.id == importedId && it.result != null && it.account == null }
        }
        assertEquals(history, compose.runOnUiThread { model.activeReceipts().map(Receipt::id) })
        val point = JSONObject().put("tx_hash", txId).put("index", "0x0")
        val live = if (chain == "ckb") (browserFixtureCkb(profile, "get_live_cell", point, true) as JSONObject).getString("status") == "live"
            else NativeWallet.json("prove_live", JSONObject().put("profile", profile).put("point", point)).getBoolean("live")
        assertFalse(live)
        browserFixture("contract-verified", result.toString())
        fixtureEvent("walletDevnetTransactions", "Browser paired contract $txId")
    }

    @Test
    fun pairedDevicesExchangeContractRequestsAndVerifiedSignatures() {
        val options = InstrumentationRegistry.getArguments()
        val relayArg = options.getString("stemPeerRelay")
        val contractArg = options.getString("stemExternalContract")
        val signatureArg = options.getString("stemExternalSignature")
        assumeTrue(!relayArg.isNullOrBlank() && !contractArg.isNullOrBlank() && !signatureArg.isNullOrBlank())
        fun decode(text: String?) = JSONObject(Base64.decode(checkNotNull(text), Base64.URL_SAFE or Base64.NO_WRAP).toString(Charsets.UTF_8))
        val request = decode(contractArg)
        val remote = decode(signatureArg)
        val origin = checkNotNull(relayArg)
        val relay = PeerRelay(origin)
        val profile = connect(requireBridge = false)
        val chain = request.getString("chain")
        val history = compose.runOnUiThread { model.activeReceipts().map(Receipt::id) }
        assertEquals(1f, compose.activity.resources.configuration.fontScale)

        compose.runOnUiThread { model.configurePeerRelay(origin) }
        await("relay configured") { !it.busy && it.peerDevices?.relay == origin }
        compose.runOnUiThread { model.startPeerPairing() }
        await("invitation saved") { !it.busy && it.peerDevices?.pairing != null }
        val invitation = compose.runOnUiThread { checkNotNull(model.peerDevices?.pairing).invitation }
        val offer = PeerPairing.invite(invitation, origin)
        val joiner = PeerPairing.join(invitation, origin)
        val key = checkNotNull(PeerPairing.candidate(joiner, offer))
        val peer = PairedPeer(key.id, "Studio phone", key.root, key.role)
        val remoteInbox = PeerPairing.inbox(peer, peer.role)
        val phoneInbox = PeerPairing.inbox(peer, peer.role.other)
        val decoder = java.util.Base64.getUrlDecoder()
        relay.pairing(offer, "join", decoder.decode(checkNotNull(joiner.reply)))
        relay.pairing(offer, joiner.role.wire, PeerPairing.approval(key, joiner.role))
        await("matching pairing code") { it.peerDevices?.candidate?.id == key.id }
        compose.runOnUiThread { model.confirmPeerPairing() }
        await("paired phone confirmed") { !it.busy && it.peerDevices?.peers?.singleOrNull()?.id == key.id }
        compose.runOnUiThread { model.renamePeerDevice(key.id, peer.name) }
        await("paired phone named") { !it.busy && it.peerDevices?.peers?.singleOrNull()?.name == peer.name }

        val document = ExternalContractDocument(request, signer = null)
        val expires = peerNow() + 600
        fun upload(result: JSONObject? = null): PeerMessage {
            val message = PeerPairing.newMessage().copy(expires = expires)
            val envelope = PeerContractEnvelope(document, expires, result).encode().toString().toByteArray()
            relay.message(phoneInbox, message, PeerPairing.seal(peer, message, envelope))
            await("paired contract appears in the inbox") {
                it.peerInboxPreviews.any { (item, preview) -> item.message == message && preview.contract }
            }
            return message
        }
        fun open(message: PeerMessage) = compose.onNodeWithTag("peer-message-${message.id}").performScrollTo().performClick()
        fun takeOutgoing(): PeerContractEnvelope {
            await("encrypted contract delivered") { !it.busy && it.peerQueueNotice == peer.name && it.peerDevices?.pendingDeliveries == 0 }
            val message = relay.list(remoteInbox).single()
            val frame = checkNotNull(relay.message(remoteInbox, message))
            val packet = JSONObject(PeerPairing.open(peer, message, frame).toString(Charsets.UTF_8))
            relay.acknowledge(remoteInbox, message.id)
            assertEquals(PeerContractEnvelope.FORMAT, packet.getString("format"))
            return PeerContractEnvelope.read(packet)
        }
        fun current() = compose.runOnUiThread { model.externalContracts.single() }
        fun send(button: String) {
            click(button, scroll = true)
            click(peer.name, scroll = true)
        }

        tab("apps")
        click("Contract requests", scroll = true)
        val incoming = upload()
        compose.onNodeWithTag("wallet-request-filter-all").assertDoesNotExist()
        captureArtworkFixture("paired-contract100-$chain-inbox")
        open(incoming)
        await("paired contract metadata reviewed") { !it.busy && it.peerContractReview?.item?.message == incoming }
        click("Open contract request")
        await("contract accepted before signing") { !it.busy && it.externalContracts.singleOrNull()?.source == ContractRequestSource.PAIRED }
        assertEquals(expires, current().expires)
        assertEquals(null, current().result)
        send("Send to paired device")
        val forwarded = takeOutgoing()
        assertEquals(document.encode().toString(), forwarded.document.encode().toString())
        assertEquals(expires, forwarded.expires)
        assertEquals(null, forwarded.result)

        click("Review transaction")
        await("unsigned contract reviewed") { !it.busy && it.externalContractReview != null }
        val id = compose.runOnUiThread { checkNotNull(model.externalContractReview).summary.getString("tx_id") }
        click("Request")
        click("Contract requests")
        val valid = JSONObject().put("protocol", APP_CONTRACT_PROTOCOL).put("chain", chain).put("genesis", request.getString("genesis"))
            .put("txId", id).put("transaction", remote.get("transaction")).put("signedGroup", remote.getInt("signedGroup")).put("broadcast", false)
        val wrong = upload(JSONObject(valid.toString()).put("txId", testHash("45")))
        open(wrong)
        await("different transaction rejected", allowError = true) {
            !it.busy && it.error?.contains("different transaction") == true && it.peerContractReview == null
        }
        assertEquals(null, current().result)
        click("Contract requests")
        val signatures = upload(valid)
        open(signatures)
        await("first remote signature verified") { !it.busy && it.peerContractReview?.signatures?.getInt("verified") == 1 }
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        assertEquals(null, current().result)
        captureArtworkFixture("paired-contract100-$chain-signature")
        val originalLanguage = AppCompatDelegate.getApplicationLocales()
        try {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans")) }
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("保存签名") and hasClickAction()).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText("保存签名").assertIsDisplayed()
            compose.onNodeWithText("已验证的 Lock 签名").performScrollTo().assertIsDisplayed()
            captureArtworkFixture("paired-contract100-$chain-signature-zh")
        } catch (failure: AssertionError) {
            throw AssertionError(compose.onRoot().printToString(), failure)
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError(compose.onRoot().printToString(), failure)
        } finally {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(originalLanguage) }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Save signatures") and hasClickAction()).fetchSemanticsNodes().size == 1 }
        click("Save signatures")
        await("remote signature saved without local attribution") {
            !it.busy && it.externalContracts.singleOrNull()?.result != null && it.externalContracts.single().account == null
        }
        val saved = current()
        assertEquals(saved, WalletLibraryStore(instrumentation.targetContext).load().files.apps().contracts.single())
        click("Review transaction")
        await("reviewed original transaction for local signature") { !it.busy && it.externalContractReview != null }
        click("Sign contract")
        await("local and remote signatures merged") { !it.busy && it.externalContracts.singleOrNull()?.account == 0 }
        val combined = JSONObject(checkNotNull(current().result))
        assertEquals(2, combined.getJSONArray("signedGroups").length())
        assertFalse(combined.getBoolean("broadcast"))
        send("Send signatures to paired device")
        assertEquals(combined.toString(), checkNotNull(takeOutgoing().result).toString())
        assertEquals(history, compose.runOnUiThread { model.activeReceipts().map(Receipt::id) })
        val point = JSONObject().put("tx_hash", id).put("index", "0x0")
        val live = if (chain == "ckb") (browserFixtureCkb(profile, "get_live_cell", point, true) as JSONObject).getString("status") == "live"
            else NativeWallet.json("prove_live", JSONObject().put("profile", profile).put("point", point)).getBoolean("live")
        assertFalse(live)
        fixtureEvent("walletDevnetTransactions", "Paired contract proved both signatures $id")
    }

    @Test
    fun browserAndAndroidExchangeContractsWithReceivingCodes() {
        val options = InstrumentationRegistry.getArguments()
        val relayAddress = options.getString("stemPeerRelay")
        val contractArg = options.getString("stemExternalContract")
        val signatureArg = options.getString("stemExternalSignature")
        assumeTrue(options.getString("stemBrowserPeer") == "true" && !relayAddress.isNullOrBlank() &&
            !contractArg.isNullOrBlank() && !signatureArg.isNullOrBlank())
        fun decode(value: String?) = JSONObject(Base64.decode(checkNotNull(value), Base64.URL_SAFE).toString(Charsets.UTF_8))
        val request = decode(contractArg)
        val foreign = decode(signatureArg)
        val chain = request.getString("chain")
        val relay = checkNotNull(relayAddress)
        val kind = TransferKind.CONTRACT
        val profile = connect(requireBridge = false)
        val history = compose.runOnUiThread { model.activeReceipts().map(Receipt::id) }
        val screen = "browser-code100-$chain"
        assertEquals(1f, compose.activity.resources.configuration.fontScale)
        assertTrue(compose.runOnUiThread { model.peerDevices?.peers.isNullOrEmpty() })

        tab("apps")
        click("Contract requests", scroll = true)
        click("Receive a contract", scroll = true)
        fill("HTTPS relay address", relay)
        click("Create receiving code")
        await("Android receiving code created") { !it.busy && it.transfers?.incoming(kind) != null }
        val invite = compose.runOnUiThread { checkNotNull(model.transfers?.incoming(kind)).invitation }
        browserFixture("transfer-invite.json", JSONObject().put("code", invite.code).put("relay", relay)
            .put("document", ExternalContractDocument(request, signer = null).encode()).toString())
        hostFile("browser-peer", "transfer-uploaded")
        click("Check for transfer")
        await("Chromium contract is ready for consent") { !it.busy && it.transferContractReview != null }
        assertTrue(compose.runOnUiThread { model.externalContracts.isEmpty() })
        val mailbox = DeviceTransfer.parse(invite).use { it.mailbox }
        assertEquals(null, PeerRelay(relay).transferReceipt(mailbox))
        captureArtworkFixture("$screen-received")
        click("Open contract request")
        await("Chromium request saved") { !it.busy && it.externalContracts.singleOrNull()?.source == ContractRequestSource.TRANSFER }

        click("Review transaction")
        await("contract reviewed against live Cells") { !it.busy && it.externalContractReview != null }
        val reviewed = compose.runOnUiThread { checkNotNull(model.externalContractReview) }
        val txId = reviewed.summary.getString("tx_id")
        click("Request")
        val independent = JSONObject().put("protocol", APP_CONTRACT_PROTOCOL).put("chain", chain).put("genesis", request.getString("genesis"))
            .put("txId", txId).put("transaction", foreign.get("transaction")).put("signedGroup", foreign.getInt("signedGroup")).put("broadcast", false)
        compose.runOnUiThread { model.inspectExternalContractSignatures(reviewed.id, independent.toString()) }
        await("independent Lock signature verified") { !it.busy && it.externalContractMerge?.preview?.getInt("verified") == 1 }
        click("Save signatures")
        await("independent signature stored") { !it.busy && it.externalContracts.singleOrNull()?.result != null }
        click("Review transaction")
        await("the original request remains signable") { !it.busy && it.externalContractReview != null }
        click("Sign contract")
        await("two combined signatures ready") { !it.busy && it.externalContracts.singleOrNull()?.account == 0 }
        val entry = compose.runOnUiThread { model.externalContracts.single() }
        val signatures = JSONObject(checkNotNull(entry.result))
        assertEquals(2, signatures.getJSONArray("signedGroups").length())
        assertFalse(signatures.getBoolean("broadcast"))

        val browser = JSONObject(hostFile("browser-peer", "transfer-browser-invite"))
        assertEquals(relay, browser.getString("relay"))
        val code = browser.getString("code")
        val image = Base64.decode(browser.getString("png"), Base64.DEFAULT)
        assertEquals(code, image.inputStream().use(WalletQr::fromImage))
        click("Send signatures with a code", scroll = true)
        fill("HTTPS relay address", relay)
        fill("Receiving code", code)
        click("Send encrypted transfer")
        val subject = entry.transferSubject()
        await("signatures uploaded for Chromium") { !it.busy && it.transfers?.outgoing(kind, subject)?.uploaded == true }
        browserFixture("transfer-signatures.json", signatures.toString())
        hostFile("browser-peer", "transfer-save-failed")
        val browserMailbox = DeviceTransfer.parse(TransferInvite(kind, relay, code)).use { it.mailbox }
        assertEquals(null, PeerRelay(relay).transferReceipt(browserMailbox))
        assertFalse(compose.runOnUiThread { checkNotNull(model.transfers?.outgoing(kind, subject)).received })
        browserFixture("transfer-no-receipt", "pending")
        val downloaded = JSONObject(hostFile("browser-peer", "transfer-downloaded"))
        assertEquals(signatures.toString(), downloaded.toString())
        await("Chromium receipt authenticated") { !it.busy && it.transfers?.outgoing(kind, subject)?.received == true }
        captureArtworkFixture("$screen-sent")
        val point = JSONObject().put("tx_hash", txId).put("index", "0x0")
        val live = if (chain == "ckb") (browserFixtureCkb(profile, "get_live_cell", point, true) as JSONObject).getString("status") == "live"
            else NativeWallet.json("prove_live", JSONObject().put("profile", profile).put("point", point)).getBoolean("live")
        assertFalse(live)
        assertEquals(history, compose.runOnUiThread { model.activeReceipts().map(Receipt::id) })
        fixtureEvent("walletDevnetTransactions", "Browser code contract $txId")
    }

    @Test
    fun receivingCodesExchangeContractRequestsAndVerifiedSignatures() {
        val options = InstrumentationRegistry.getArguments()
        val relayAddress = options.getString("stemPeerRelay")
        val contractArg = options.getString("stemExternalContract")
        val signatureArg = options.getString("stemExternalSignature")
        assumeTrue(!relayAddress.isNullOrBlank() && !contractArg.isNullOrBlank() && !signatureArg.isNullOrBlank())
        fun decode(text: String?) = JSONObject(Base64.decode(checkNotNull(text), Base64.URL_SAFE).toString(Charsets.UTF_8))
        val request = decode(contractArg)
        val foreign = decode(signatureArg)
        val origin = checkNotNull(relayAddress)
        val relay = PeerRelay(origin)
        val profile = connect(requireBridge = false)
        val kind = TransferKind.CONTRACT
        val chain = request.getString("chain")
        val screen = "contract-transfer100-$chain"
        val document = ExternalContractDocument(request, signer = null)
        val expires = peerNow() + 600
        val history = compose.runOnUiThread { model.activeReceipts().map(Receipt::id) }
        val journal = WalletLibraryStore(instrumentation.targetContext).load().files
        assertEquals(1f, compose.activity.resources.configuration.fontScale)

        fun entry() = compose.runOnUiThread { model.externalContracts.single() }

        fun receiveCode(): TransferInvite {
            click("Receive a contract", scroll = true)
            fill("HTTPS relay address", origin)
            click("Create receiving code")
            await("contract receiving code available") { !it.busy && it.transfers?.incoming(kind) != null }
            return compose.runOnUiThread { checkNotNull(model.transfers?.incoming(kind)).invitation }
        }

        fun deliver(invite: TransferInvite, signature: JSONObject?) = DeviceTransfer.parse(invite).use { channel ->
            val packet = PeerContractEnvelope(document, expires, signature).encode().toString().toByteArray()
            val frame = channel.seal(packet)
            relay.transfer(channel, frame)
            channel.receipt(frame)
        }

        fun awaitReceipt(expected: TransferReceipt) {
            compose.waitUntil(25_000) { relay.transferReceipt(expected.mailbox) != null }
            assertEquals(expected.proof, DeviceTransfer.encodeFrame(checkNotNull(relay.transferReceipt(expected.mailbox))))
        }

        fun sendFromWallet(button: String, sending: ExternalContract = entry(), keepOpenForCapture: Boolean = false): PeerContractEnvelope {
            val offer = DeviceTransfer.create(kind, origin)
            val subject = sending.transferSubject()
            click(button, scroll = true)
            fill("HTTPS relay address", origin)
            fill("Receiving code", offer.code)
            click("Send encrypted transfer")
            await("outgoing transfer queued and uploaded") { !it.busy && it.transfers?.outgoing(kind, subject)?.uploaded == true }
            val stored = journal.transfers().outgoing.single { it.subject == subject }
            assertEquals(offer, stored.invitation)
            click("Contract")
            click(button, scroll = true)
            compose.onNodeWithText("Waiting for the other device to save the transfer.").assertIsDisplayed()
            if (keepOpenForCapture) captureArtworkFixture("$screen-sending")
            val payload = DeviceTransfer.parse(offer).use { channel ->
                val frame = checkNotNull(relay.transfer(channel))
                assertEquals(stored.frame, DeviceTransfer.encodeFrame(frame))
                val packet = PeerContractEnvelope.read(JSONObject(channel.open(frame).toString(Charsets.UTF_8)))
                relay.sendTransferReceipt(channel.receipt(frame))
                packet
            }
            await("outgoing receipt authenticated") { !it.busy && it.transfers?.outgoing(kind, subject)?.received == true }
            assertTrue(journal.transfers().outgoing.single { it.subject == subject }.received)
            click("Done")
            return payload
        }

        tab("apps")
        click("Contract requests", scroll = true)
        val first = receiveCode()
        compose.onNodeWithContentDescription("Contract transfer QR code").assertIsDisplayed()
        captureArtworkFixture("$screen-code")
        click("Contract requests")
        click("Receive a contract", scroll = true)
        assertEquals(first, journal.transfers().incoming.single().invitation)
        val requestReceipt = deliver(first, null)
        click("Check for transfer")
        await("received contract metadata reviewed") { !it.busy && it.transferContractReview?.signatures == null && it.transferContractReview != null }
        assertEquals(null, relay.transferReceipt(requestReceipt.mailbox))
        assertTrue(journal.apps().contracts.isEmpty())
        captureArtworkFixture("$screen-request")
        withAppJournalWriteBlocked {
            click("Open contract request")
            await("failed save left the code and review in place", allowError = true) {
                !it.busy && it.error != null && it.transferContractReview != null && it.transfers?.incoming(kind)?.frame != null
            }
            assertEquals(null, relay.transferReceipt(requestReceipt.mailbox))
            assertTrue(journal.apps().contracts.isEmpty())
        }
        click("Open contract request")
        await("contract saved from a receiving code") { !it.busy && it.externalContracts.singleOrNull()?.source == ContractRequestSource.TRANSFER }
        awaitReceipt(requestReceipt)
        assertEquals(expires, entry().expires)
        val forwarded = sendFromWallet("Send request with a code")
        assertEquals(document.encode().toString(), forwarded.document.encode().toString())
        assertEquals(null, forwarded.result)
        assertEquals(expires, forwarded.expires)

        click("Review transaction")
        await("original unsigned transaction reviewed") { !it.busy && it.externalContractReview != null }
        val id = compose.runOnUiThread { checkNotNull(model.externalContractReview).summary.getString("tx_id") }
        click("Request")
        click("Contract requests")
        val signed = JSONObject().put("protocol", APP_CONTRACT_PROTOCOL).put("chain", chain).put("genesis", request.getString("genesis"))
            .put("txId", id).put("transaction", foreign.get("transaction")).put("signedGroup", foreign.getInt("signedGroup")).put("broadcast", false)
        val invalid = deliver(receiveCode(), JSONObject(signed.toString()).put("txId", testHash("45")))
        click("Check for transfer")
        await("signature for another transaction rejected", allowError = true) {
            !it.busy && it.error?.contains("different transaction") == true && it.transferContractReview == null
        }
        assertEquals(null, relay.transferReceipt(invalid.mailbox))
        assertEquals(null, entry().result)
        click("Cancel receiving code")
        await("invalid receiving code cleared") { !it.busy && it.transfers?.incoming(kind) == null }
        click("Contract requests")

        val signatureReceipt = deliver(receiveCode(), signed)
        click("Check for transfer")
        await("remote Lock signature verified") { !it.busy && it.transferContractReview?.signatures?.getInt("verified") == 1 }
        compose.onNodeWithText("1 / 2").assertIsDisplayed()
        assertEquals(null, relay.transferReceipt(signatureReceipt.mailbox))
        captureArtworkFixture("$screen-signatures")
        click("Save signatures")
        await("remote signature saved on the original request") {
            !it.busy && it.externalContracts.singleOrNull()?.let { row -> row.result != null && row.account == null } == true
        }
        awaitReceipt(signatureReceipt)
        click("Review transaction")
        await("local signer has reviewed the transaction") { !it.busy && it.externalContractReview != null }
        val combined = withAppJournalWriteBlocked {
            click("Sign contract")
            await("local signature retained while the wallet cannot save it") {
                !it.busy && it.signingRecovery.singleOrNull() is AppSigningRecovery.External
            }
            val work = compose.runOnUiThread { model.signingRecovery.single() as AppSigningRecovery.External }
            val result = JSONObject(work.result)
            assertEquals(2, result.getJSONArray("signedGroups").length())
            assertFalse(result.getBoolean("broadcast"))
            val returned = sendFromWallet("Send signatures with a code", work.signed, keepOpenForCapture = true)
            assertEquals(result.toString(), checkNotNull(returned.result).toString())
            assertEquals(work.request, journal.apps().contracts.single())
            result
        }
        click("Retry wallet save")
        await("second signature saved after the handoff") { !it.busy && it.externalContracts.singleOrNull()?.account == 0 }
        assertEquals(combined.toString(), journal.apps().contracts.single().result)
        assertEquals(2, journal.transfers().outgoing.count { it.invitation.kind == kind && it.received })
        assertEquals(history, compose.runOnUiThread { model.activeReceipts().map(Receipt::id) })
        val point = JSONObject().put("tx_hash", id).put("index", "0x0")
        val live = if (chain == "ckb") (browserFixtureCkb(profile, "get_live_cell", point, true) as JSONObject).getString("status") == "live"
            else NativeWallet.json("prove_live", JSONObject().put("profile", profile).put("point", point)).getBoolean("live")
        assertFalse(live)

        click("Contract requests")
        compose.navigateUp("Apps")
        val originalLanguage = AppCompatDelegate.getApplicationLocales()
        try {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans")) }
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("更多") and hasTestTag("wallet-tab-settings")).fetchSemanticsNodes().size == 1 }
            tab("apps")
            click("合约请求", scroll = true)
            click("接收合约", scroll = true)
            compose.onNodeWithTag("wallet-receive-contract-transfer").assertIsDisplayed()
            compose.onNodeWithText("创建接收码").assertIsDisplayed()
            captureArtworkFixture("$screen-receive-zh")
        } finally {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(originalLanguage) }
        }
        fixtureEvent("walletDevnetTransactions", "Receiving code proved both signatures $id")
    }

    @Test
    fun externalContractCombinesIndependentSignatures() {
        val options = InstrumentationRegistry.getArguments()
        val contractArg = options.getString("stemExternalContract")
        val signatureArg = options.getString("stemExternalSignature")
        assumeTrue(!contractArg.isNullOrBlank() && !signatureArg.isNullOrBlank())
        fun decode(text: String?) = JSONObject(Base64.decode(checkNotNull(text), Base64.URL_SAFE or Base64.NO_WRAP).toString(Charsets.UTF_8))
        val contract = decode(contractArg)
        val remote = decode(signatureArg)
        val chain = contract.getString("chain")
        val ckb = chain == "ckb"
        val picker = TestDocumentPicker()
        val profile = connect(requireBridge = false, picker = picker)
        val context = instrumentation.targetContext
        val requestFile = File(context.cacheDir, "independent-contract.json")
        val signatureFile = File(context.cacheDir, "independent-signature.json")
        val exportFile = File(context.cacheDir, "combined-contract.json")
        val screen = "contract-merge100-$chain"

        fun openFile(file: File, button: String, scroll: Boolean = false) {
            compose.runOnUiThread { picker.result = Uri.fromFile(file) }
            click(button, scroll = scroll)
        }
        fun loadSignatures(packet: JSONObject) {
            signatureFile.writeText(packet.toString())
            openFile(signatureFile, "Open signature file", scroll = true)
        }
        fun current() = compose.runOnUiThread { model.externalContracts.single() }
        try {
            val envelope = JSONObject().put("format", EXTERNAL_CONTRACT_FORMAT).put("request", contract)
            requestFile.writeText(envelope.toString())
            tab("apps")
            click("Contract requests", scroll = true)
            openFile(requestFile, "Open request file")
            await("unsigned contract imported") { !it.busy && it.externalContracts.size == 1 }
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("Review transaction") and hasClickAction()).fetchSemanticsNodes().size == 1 }
            click("Review transaction")
            await("reviewed exact unsigned transaction") { !it.busy && it.externalContractReview != null }
            val summary = compose.runOnUiThread { checkNotNull(model.externalContractReview).summary }
            assertTrue(summary.getJSONArray("groups").objects().none { it.optJSONObject("seal")?.optInt("size") == 65 })
            click("Sign contract")
            await("first independent signature saved") { !it.busy && it.externalContracts.singleOrNull()?.result != null }
            val initial = checkNotNull(current().result)
            val base = JSONObject(initial)
            val imported = JSONObject(initial).put("transaction", remote.get("transaction")).put("signedGroup", remote.getInt("signedGroup"))
            val other = JSONObject(imported.toString()).put("txId", testHash("45"))
            loadSignatures(other)
            await("a different transaction rejected", allowError = true) {
                !it.busy && it.error?.contains("different transaction") == true && it.externalContractMerge == null
            }
            assertEquals(initial, current().result)
            if (ckb) {
                val changed = JSONObject(imported.toString())
                val witnesses = changed.getJSONObject("transaction").getJSONArray("witnesses")
                val witness = witnesses.getString(1)
                val corrupt = witness.replaceRange(42, 43, if (witness[42] == '0') "1" else "0")
                witnesses.put(1, corrupt)
                loadSignatures(changed)
                await("corrupted signature rejected", allowError = true) {
                    !it.busy && it.error?.contains("signature", ignoreCase = true) == true && it.externalContractMerge == null
                }
                assertEquals(initial, current().result)
                val alteredProof = JSONObject(imported.toString())
                alteredProof.getJSONObject("transaction").getJSONArray("witnesses").put(3, "0x01")
                loadSignatures(alteredProof)
                await("changed extra witness rejected", allowError = true) {
                    !it.busy && it.error?.contains("outside the standard Lock signatures") == true
                }
                assertEquals(initial, current().result)
            }
            loadSignatures(imported)
            await("verified second signature awaiting consent") { !it.busy &&
                it.externalContractMerge?.preview?.getJSONArray("added")?.length() == 1 }
            assertEquals(initial, current().result)
            compose.onNodeWithText("Review signatures").assertIsDisplayed()
            compose.onNodeWithText("2 / 2").assertIsDisplayed()
            captureArtworkFixture("$screen-review")
            click("Merge signatures")
            await("merged result persisted") { !it.busy && it.externalContractMerge == null &&
                it.externalContracts.singleOrNull()?.result?.let { result -> JSONObject(result).optJSONArray("signedGroups")?.length() } == 2 }
            val combined = checkNotNull(current().result)
            assertEquals(combined, WalletLibraryStore(context).load().files.apps().contracts.single().result)
            loadSignatures(imported)
            await("reimport verified as already included") { !it.busy &&
                it.externalContractMerge?.preview?.getJSONArray("added")?.length() == 0 }
            compose.onNodeWithText("These signatures are already included.").assertIsDisplayed()
            click("Back to contract")
            assertEquals(combined, current().result)
            openFile(exportFile, "Save signed transaction", scroll = true)
            compose.waitUntil(10_000) { compose.onAllNodes(hasText("File saved")).fetchSemanticsNodes().size == 1 }
            assertEquals(combined, exportFile.readText())
            captureArtworkFixture("$screen-export")

            val result = JSONObject(combined)
            assertFalse(result.getBoolean("broadcast"))
            val txId = result.getString("txId")
            assertEquals(base.getString("txId"), txId)
            val point = JSONObject().put("tx_hash", txId).put("index", "0x0")
            if (ckb) {
                fun live() = (browserFixtureCkb(profile, "get_live_cell", point, true) as JSONObject).getString("status") == "live"
                assertFalse(live())
                val tx = result.getJSONObject("transaction")
                val witnesses = tx.getJSONArray("witnesses")
                assertEquals(base.getJSONObject("transaction").getJSONArray("witnesses").getString(0), witnesses.getString(0))
                assertEquals(remote.getJSONObject("transaction").getJSONArray("witnesses").getString(1), witnesses.getString(1))
                for (index in 2..3) assertEquals(contract.getJSONObject("transaction").getJSONArray("witnesses").getString(index), witnesses.getString(index))
                assertEquals(txId, browserFixtureCkb(profile, "send_transaction", tx, "passthrough"))
                compose.waitUntil(timeout) { live().also { if (!it) browserFixtureCkb(profile, "generate_block") } }
            } else {
                fun proof() = NativeWallet.json("prove_live", JSONObject().put("profile", profile).put("point", point))
                assertFalse(proof().getBoolean("live"))
                val stem = profile.getJSONObject("stem")
                NativeWallet.json("stem_submit", JSONObject().put("host", stem.getString("host")).put("port", stem.getInt("port"))
                    .put("transaction", result.getString("transaction")))
                compose.waitUntil(timeout) { proof().getBoolean("live") }
                assertEquals(1, proof().getInt("type_count"))
            }
            fixtureEvent("walletDevnetTransactions", "Merged contract signatures $txId")
        } finally {
            requestFile.delete()
            signatureFile.delete()
            exportFile.delete()
        }
    }

    @Test
    fun reopensSignedExternalContractAfterRestart() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stemCheckSavedExternalContract") == "true")
        val context = instrumentation.targetContext
        val saved = WalletLibraryStore(context).load().files.apps().contracts.single { it.result != null }
        val picker = TestDocumentPicker()
        model = compose.runOnUiThread { ViewModelProvider(compose.activity)[WalletModel::class.java] }
        compose.runOnUiThread {
            compose.activity.setContent {
                StemTheme { CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) { Wallet(model) } }
            }
        }
        timeout = 20_000
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("Unlock wallet")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(saved.title).assertDoesNotExist()
        fill("Password", TEST_PASSWORD)
        click("Unlock")
        await("restored signed contract loaded from disk") { it.unlocked && !it.busy && saved in it.externalContracts }
        tab("apps")
        click("Contract requests", scroll = true)
        compose.onNodeWithTag("external-contract-${saved.id}").performScrollTo().performClick()
        compose.onNodeWithText("Contract signed").assertIsDisplayed()
        val output = File(context.cacheDir, "reopened-contract-result.json")
        try {
            compose.runOnUiThread { picker.result = Uri.fromFile(output) }
            click("Save signed transaction", scroll = true)
            compose.waitUntil(15_000) { compose.onAllNodes(hasText("File saved")).fetchSemanticsNodes().size == 1 }
            assertEquals(saved.result, output.readText())
            fixtureEvent("walletDevnetTransactions", "Reopened saved contract ${JSONObject(checkNotNull(saved.result)).getString("txId")}")
        } finally { output.delete() }
    }

    @Test
    fun browserWebsitesReturnSignaturesOnlyToOrigin() {
        val options = InstrumentationRegistry.getArguments()
        val relay = options.getString("stemPeerRelay")
        val website = options.getString("stemBrowserSite")
        assumeTrue(!relay.isNullOrBlank() && !website.isNullOrBlank())
        val site = AppSite.read(checkNotNull(website))
        val picker = TestDocumentPicker()
        val profile = connect(requireBridge = false, picker = picker)
        val beneficiary = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        val genesis = profile.getJSONObject("stem").getString("genesis")
        val contract = options.getString("stemBrowserContract")?.let {
            JSONObject(Base64.decode(it, Base64.URL_SAFE or Base64.NO_WRAP).toString(Charsets.UTF_8))
        }
        val ckbContract = contract?.optString("chain") == "ckb"
        val siteRequest = contract ?: JSONObject().put("chain", "stem").put("genesis", genesis)
            .put("recipient", beneficiary.getString("stem")).put("amount", "125").put("fee", FEE)
            .put("title", "Workshop lighting order")
        val title = siteRequest.getString("title")
        val screenshots = if (ckbContract) "ckb-contract100" else if (contract == null) "website-peer100" else "contract-app100"
        val browser = "Workshop browser"
        val peer = pairBrowserFixture(checkNotNull(relay), browser, "$screenshots-pair")
        browserFixture("website-payment.json", siteRequest.toString())
        val history = compose.runOnUiThread { model.activeReceipts().map(Receipt::id) }
        tab("apps")
        await("external website consent arrived") { it.browserConnections.singleOrNull()?.site?.origin == site.origin }
        compose.runOnUiThread { model.lock() }
        await("locked wallet hides pending site requests") { !it.unlocked && it.browserConnections.isEmpty() }
        fill("Password", TEST_PASSWORD)
        click("Unlock")
        await("signing wallet unlocked") { it.unlocked && !it.busy }
        tab("apps")
        await("pending site request restored after unlock") { it.browserConnections.singleOrNull()?.site?.origin == site.origin }
        click("Website requests · 1", scroll = true)
        val connection = compose.runOnUiThread { model.browserConnections.single() }
        assertEquals(peer.id, connection.item.peerId)
        captureArtworkFixture("$screenshots-connect") {
            compose.onNodeWithTag("browser-connection-${connection.item.message.id}").performScrollTo().performClick()
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasText("Connect account") and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
            }
        }
        compose.onNodeWithTag("wallet-app-consent-origin").assertTextContains(site.origin)
        compose.onNodeWithText("From $browser").assertIsDisplayed()
        click("Connect account")
        await("external website grant is origin and peer scoped") {
            !it.busy && it.appGrants.singleOrNull()?.let { grant -> grant.origin == site.origin && grant.peer == peer.id } == true
        }
        await("external website payment in native inbox") { !it.busy && it.appRequests.singleOrNull()?.title == title }
        val request = compose.runOnUiThread { model.appRequests.single() }
        compose.onNodeWithTag("app-request-${request.id}").performScrollTo().performClick()
        click("Review transaction")
        await("review planned for the correct website") { !it.busy &&
            (if (contract == null) it.appReview?.payment?.action == Action.STEM else it.appReview?.contract != null) }
        compose.onNodeWithText(site.origin, substring = contract != null).assertIsDisplayed()
        compose.onNodeWithText(browser, substring = contract != null).assertIsDisplayed()
        if (contract != null) {
            val summary = compose.runOnUiThread { checkNotNull(model.appReview?.contract) }
            assertEquals(if (ckbContract) 3 else 2, summary.getJSONArray("inputs").length())
            assertEquals(if (ckbContract) 3 else 4, summary.getJSONArray("outputs").length())
            assertEquals(if (ckbContract) 3 else 4, summary.getJSONArray("groups").length())
            assertEquals(3, summary.getJSONArray("dependencies").length())
            assertEquals(1, summary.getJSONArray("headers").length())
            assertEquals("100000000000", summary.getString("wallet_inputs"))
            assertEquals("95999000000", summary.getString("wallet_outputs"))
            assertEquals("1000000", summary.getString("fee"))
            assertEquals(1, summary.getJSONArray("groups").objects().count { it.optJSONObject("seal")?.optInt("size") == 65 })
            if (ckbContract) {
                assertEquals(1, summary.getJSONArray("extra_witnesses").length())
                assertEquals("0x8000000000000001", summary.getJSONArray("inputs").getJSONObject(2).getJSONObject("since").getString("raw"))
            }
        }
        compose.onNodeWithText("Sign and submit").assertDoesNotExist()
        captureArtworkFixture("$screenshots-review")
        if (contract != null) {
            click(if (ckbContract) "Output Cells · 3" else "Output Cells · 4", scroll = true)
            val types = compose.onAllNodes(hasText("Type script"))
            assertEquals(if (ckbContract) 1 else 2, types.fetchSemanticsNodes().size)
            types[0].performScrollTo().assertIsDisplayed()
            compose.onRoot().performTouchInput { swipeUp(startY = height * 0.60f, endY = height * 0.37f, durationMillis = 500) }
            captureArtworkFixture("$screenshots-output")
        }
        val unsaved = withAppJournalWriteBlocked {
            click("Sign and return")
            await("website signature ready while the journal is unavailable") {
                !it.busy && it.signingRecovery.singleOrNull() is AppSigningRecovery.Website
            }
            val work = compose.runOnUiThread { model.signingRecovery.single() as AppSigningRecovery.Website }
            assertEquals(request, WalletLibraryStore(instrumentation.targetContext).load().files.apps().requests.single())
            compose.onNodeWithText("Signature ready").assertIsDisplayed()
            captureArtworkFixture("$screenshots-recovery")
            work
        }
        click("Retry wallet save")
        await("external website payment signed") { !it.busy && it.appRequests.any { row -> row.id == request.id && row.state() == "signed" } }
        assertEquals(unsaved.result, compose.runOnUiThread { model.appRequests.single { it.id == request.id }.signed })
        captureArtworkFixture("$screenshots-signed")
        val context = instrumentation.targetContext
        val encrypted = File(WalletLibraryStore(context).activeLocation().directory, "wallet-apps-sealed-v1").readBytes()
        assertTrue(encrypted.toString(Charsets.US_ASCII).startsWith("STEM-WALLET-APPS-1\n"))
        assertFalse(encrypted.toString(Charsets.US_ASCII).contains(site.origin))
        val exported = File(context.cacheDir, "website-result.json")
        try {
            val signed = compose.runOnUiThread { checkNotNull(model.appRequests.single { it.id == request.id }.signed) }
            compose.runOnUiThread { picker.result = Uri.fromFile(exported) }
            click("Save signed result", scroll = true)
            compose.waitUntil(15_000) { exported.isFile && exported.readText() == signed }
            captureArtworkFixture("$screenshots-export")
        } finally { exported.delete() }
        assertEquals(history, compose.runOnUiThread { model.activeReceipts().map(Receipt::id) })
        if (contract != null) {
            click("Done")
            await("site queued another review using the same Cells") { it.appRequests.size == 2 }
            val stale = compose.runOnUiThread { model.appRequests.first { it.id != request.id } }
            compose.onNodeWithTag("app-request-${stale.id}").performScrollTo().performClick()
            click("Review transaction")
            await("second request reviewed before its Inputs were spent") { !it.busy && it.appReview?.contract != null }
        }
        val payment = JSONObject(hostFile("browser-peer", "website-signed"))
        val saved = compose.runOnUiThread { JSONObject(checkNotNull(model.appRequests.single { it.id == request.id }.signed)) }
        assertEquals(saved.get("transaction").toString(), payment.get("transaction").toString())
        val txId = payment.getString("txId")
        assertEquals(saved.getString("txId"), txId)
        val point = JSONObject().put("tx_hash", txId).put("index", "0x0")
        fun live(): Boolean = if (ckbContract) {
            (browserFixtureCkb(profile, "get_live_cell", point, true) as JSONObject).getString("status") == "live"
        } else NativeWallet.json("prove_live", JSONObject().put("profile", profile).put("point", point)).getBoolean("live")
        assertFalse(live())
        if (ckbContract) {
            val completed = payment.getJSONObject("transaction")
            val original = checkNotNull(contract).getJSONObject("transaction")
            val witnesses = completed.getJSONArray("witnesses")
            val before = original.getJSONArray("witnesses")
            for (index in 1 until before.length()) assertEquals(before.getString(index), witnesses.getString(index))
            assertNotEquals(before.getString(0), witnesses.getString(0))
            assertTrue(witnesses.getString(0).endsWith(before.getString(0).drop(34)))
            assertEquals(txId, browserFixtureCkb(profile, "send_transaction", completed, "passthrough"))
            compose.waitUntil(timeout) {
                live().also { if (!it) browserFixtureCkb(profile, "generate_block") }
            }
            val cell = (browserFixtureCkb(profile, "get_live_cell", point, true) as JSONObject).getJSONObject("cell")
            assertEquals(original.getJSONArray("outputs").getJSONObject(0).getJSONObject("type").toString(),
                cell.getJSONObject("output").getJSONObject("type").toString())
        } else {
            val stem = profile.getJSONObject("stem")
            NativeWallet.json("stem_submit", JSONObject().put("host", stem.getString("host")).put("port", stem.getInt("port"))
                .put("transaction", payment.getString("transaction")))
            compose.waitUntil(timeout) { live() }
        }
        if (contract != null && !ckbContract) {
            val proof = NativeWallet.json("prove_live", JSONObject().put("profile", profile).put("point", point))
            assertEquals(1, proof.getInt("type_count"))
        }
        if (contract != null) {
            assertEquals(APP_CONTRACT_PROTOCOL, payment.getString("protocol"))
            assertEquals(false, payment.getBoolean("broadcast"))
        }
        fixtureEvent("walletDevnetTransactions", "Website peer ${if (contract == null) "payment" else "contract"} $txId")
        browserFixture("website-confirmed", txId)
        if (contract != null) {
            click("Sign and return")
            await("spent certified Cell rejected after review", allowError = true) {
                !it.busy && it.appReview?.contract != null && it.error?.contains("spent or unavailable") == true &&
                    it.appRequests.count { row -> row.state() == "signed" } == 1
            }
            compose.onNodeWithText(if (ckbContract) "CKB Cell is spent or unavailable" else "A transaction Cell is spent or unavailable")
                .performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Sign and return").assertDoesNotExist()
            compose.onNodeWithText("Back to request").assertIsDisplayed()
            captureArtworkFixture("$screenshots-stale")
            browserFixture("website-stale", "rejected")
        }
        hostFile("browser-peer", "website-closed")
        await("website disconnected from the wallet and closed its review", allowError = contract != null) {
            it.appGrants.isEmpty() && it.appRequests.isEmpty() && it.appReview == null && it.error == null
        }
    }

    @Test
    fun browserPeerReturnsExactStemProposalApprovals() {
        val options = InstrumentationRegistry.getArguments()
        val relay = options.getString("stemPeerRelay")
        assumeTrue(options.getString("stemBrowserPeer") == "true" && !relay.isNullOrEmpty())
        val profile = connect(requireBridge = false)
        val second = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        val secondAddress = second.getString("stem")
        val title = "Replace the workshop lighting"
        fun hub() = compose.runOnUiThread { checkNotNull(model.peerDevices) }
        fun waitEnabled(label: String) = compose.waitUntil(30_000) {
            compose.onAllNodes(hasText(label) and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        fun take(screen: String) = captureArtworkFixture("browser-peer100-$screen")
        val peer = pairBrowserFixture(checkNotNull(relay), "Workshop browser", "browser-peer100-confirm")

        tab("spaces")
        click("Create space")
        click("Stem")
        compose.onNodeWithTag("space-type-vault").performClick()
        fill("Name", "Workshop reserve")
        click("Add signer", scroll = true)
        fill("Signer 2 Stem address", secondAddress)
        click("Create space")
        await("browser fixture vault created") { !it.busy && it.sharedSpaces.size == 1 }
        val space = compose.runOnUiThread { model.sharedSpaces.single() }
        waitEnabled("Fund vault")
        click("Fund vault", scroll = true)
        fill("Amount in CKB", "400")
        fill("Fee in CKB", FEE)
        click("Review transaction")
        val funding = sign(Action.STEM, space.address, expectedAmount = "40000000000")
        receipt(funding, "browser vault funding certified") { it.certified != null }
        backFromTransfer()
        waitEnabled("New proposal")
        click("New proposal")
        fill("Proposal title", title)
        fill("Stem recipient", secondAddress)
        fill("Amount in CKB", "155")
        fill("Fee in CKB", FEE)
        click("Review proposal")
        await("unsigned Stem proposal") { !it.busy && it.spaceReview?.title == title }
        val original = compose.runOnUiThread { checkNotNull(model.spaceReview) }
        assertEquals(0, original.approvals)
        browserFixture("request.json", original.packet)
        click("Back", scroll = true)
        click("Space", scroll = true)
        compose.navigateUp("Spaces", scroll = true)

        await("browser request in the signed wallet inbox") { wallet ->
            val item = wallet.peerDevices?.inbox?.singleOrNull()
            item != null && wallet.peerInboxPreviews[item]?.title == title
        }
        click("Approval inbox · 1", scroll = true)
        val item = hub().inbox.single()
        compose.onNodeWithTag("peer-message-${item.message.id}").performScrollTo().performClick()
        await("browser proposal independently verified") { !it.busy && it.peerReview?.proposal?.id == original.id }
        take("review")
        click("Approve and return")
        await("phone signature created and delivered") { !it.busy && it.peerReview == null &&
            it.peerDevices?.pendingDeliveries == 0 && it.sharedProposals.singleOrNull()?.approvals == 1 }
        val phonePacket = compose.runOnUiThread { model.sharedProposals.single() }
        val returned = JSONObject(hostFile("browser-peer", "download"))
        assertEquals(JSONObject(phonePacket.packet).getJSONArray("approvals").getString(0),
            returned.getJSONArray("approvals").getString(0))
        val verified = SpaceProposal.read(NativeWallet.json("space_inspect",
            JSONObject().put("profile", profile).put("packet", returned)))
        assertEquals(original.id, verified.id)
        assertEquals(original.txId, verified.txId)

        val approval = NativeWallet.json("space_approve", JSONObject().put("profile", profile)
            .put("account_index", 0).put("packet", returned), BENEFICIARY_PHRASE.toByteArray())
        val external = SpaceProposal.read(approval)
        assertEquals(2, external.approvals)
        browserFixture("approval.json", external.packet)
        compose.onNodeWithTag("space-proposal-${original.id}").performScrollTo().performClick()
        await("phone proposal open after sending approval") { !it.busy && it.spaceReview?.approvals == 1 }
        click("Send to paired device", scroll = true)
        click("Workshop browser")
        await("browser approval merged into the exact proposal") {
            !it.busy && it.spaceReview?.approvals == 2 && it.peerDevices?.returnedApprovals?.get(original.id) == "Workshop browser"
        }
        take("ready")
        click("Broadcast transaction")
        val payment = receipt(original.txId, "browser approval payment certified") { it.certified != null }
        assertEquals("15500000000", payment.amount)
        assertEquals(original.id, payment.spaceProposal)
        take("receipt")
        fixtureEvent("walletDevnetTransactions", "Browser paired payment ${payment.id}")
        backFromTransfer()
        click("Back", scroll = true)
        click("Paired devices", scroll = true)
        compose.onNodeWithTag("forget-peer-${peer.id}").performScrollTo().performClick()
        click("Forget device")
        await("authenticated browser revocation delivered") {
            !it.busy && it.peerDevices?.peers?.isEmpty() == true && it.peerDevices?.pendingRemovals == 0
        }
        hostFile("browser-peer", "revoked")
    }

    private fun exercisePairedApprovalInbox(chain: RecipientChain) {
        val relay = InstrumentationRegistry.getArguments().getString("stemPeerRelay")
        assumeTrue(!relay.isNullOrBlank())
        val onStem = chain == RecipientChain.STEM
        val profile = connect(requireBridge = !onStem)
        val second = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        val secondAddress = second.getString(chain.profileKey)
        val ownerSlot = compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        val password = "Stem paired signer password"
        val context = instrumentation.targetContext

        fun hub() = compose.runOnUiThread { checkNotNull(model.peerDevices) }
        fun waitEnabled(label: String) = compose.waitUntil(30_000) {
            compose.onAllNodes(hasText(label) and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        fun take(screen: String) = captureArtworkFixture("approval-inbox100-${chain.profileKey}-$screen")
        fun openDevices() {
            tab("settings")
            click("Paired devices", scroll = true)
        }
        fun attachRelay() {
            fill("HTTPS relay address", checkNotNull(relay))
            click("Save relay")
            await("device relay configured") { !it.busy && it.peerDevices?.relay == relay }
        }
        fun switch(slot: String, unlockPassword: String) {
            compose.runOnUiThread { model.selectWallet(slot) }
            await("switch to paired device wallet") { !it.unlocked && !it.busy && it.walletLibrary.active == slot }
            fill("Password", unlockPassword)
            click("Unlock")
            await("paired device wallet unlocked") { it.unlocked && !it.busy }
        }
        fun rename(name: String) {
            val peer = hub().peers.single()
            compose.onNodeWithTag("rename-peer-${peer.id}").performScrollTo().performClick()
            compose.onNodeWithTag("wallet-field:Device name").performTextReplacement(name)
            click("Save name")
            await("device name saved") { !it.busy && it.peerDevices?.peers?.singleOrNull()?.name == name }
        }
        fun send(device: String, acknowledgements: Int) {
            await("expected proposal approvals") { !it.busy && it.spaceReview?.approvals == acknowledgements }
            click("Send to paired device", scroll = true)
            click(device)
            await("encrypted message delivered to relay") {
                !it.busy && it.peerQueueNotice == device && it.peerDevices?.pendingDeliveries == 0
            }
        }
        fun receive() {
            await("new verified device request from the relay") { wallet ->
                val item = wallet.peerDevices?.inbox?.singleOrNull()
                item != null && wallet.peerInboxPreviews[item]?.title == "Studio equipment"
            }
            tab("spaces")
            click("Approval inbox · 1", scroll = true)
            val item = hub().inbox.single()
            compose.onNodeWithText("Studio equipment").assertIsDisplayed()
            compose.onNodeWithText("Dismiss").assertIsDisplayed()
            take("incoming")
            compose.onNodeWithTag("peer-message-${item.message.id}").performScrollTo().performClick()
            await("authenticated device request reviewed") { !it.busy && it.peerReview?.item == item }
        }

        openDevices()
        attachRelay()
        click("Create pairing code")
        await("invitation saved") { !it.busy && it.peerDevices?.pairing != null }
        val code = checkNotNull(hub().pairing).invitation
        compose.onNodeWithContentDescription("Device pairing QR").assertIsDisplayed()
        val original = WalletLibraryStore(context).activeLocation()
        val encrypted = File(original.directory, "wallet-devices-v1").readBytes()
        assertFalseBytesContain(encrypted, code)
        val foreignDirectory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "foreign-device").toFile()
        try {
            File(foreignDirectory, "wallet-devices-v1").writeBytes(encrypted)
            assertTrue(runCatching { WalletFiles(WalletLocation(foreignDirectory, "foreign-slot")).peers() }.isFailure)
        } finally { foreignDirectory.deleteRecursively() }

        compose.runOnUiThread { model.beginWalletAdd() }
        await("other wallet enrollment") { !it.unlocked && !it.busy }
        compose.runOnUiThread { model.create(BENEFICIARY_PHRASE, password, password, "Signing phone") }
        await("independent signing device ready") { it.unlocked && !it.busy && it.account?.getString(chain.profileKey) == secondAddress }
        val secondSlot = compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        openDevices()
        attachRelay()
        click("Enter a pairing code", scroll = true)
        fill("Pairing code", code)
        click("Join device")
        await("joiner short verification code") { !it.busy && it.peerDevices?.candidate != null }
        val compare = checkNotNull(hub().candidate).code
        assertTrue(hub().peers.isEmpty())

        switch(ownerSlot, TEST_PASSWORD)
        openDevices()
        await("inviter received the persisted reply") { !it.busy && it.peerDevices?.candidate != null }
        assertEquals(compare, hub().candidate?.code)
        compose.onNodeWithText(compare).assertIsDisplayed()
        click("Codes match")
        await("one device approved") { !it.busy && it.peerDevices?.pairing?.localApproved == true }
        assertTrue(hub().peers.isEmpty())

        switch(secondSlot, password)
        openDevices()
        await("resumed comparison for the second device") { !it.busy && it.peerDevices?.candidate?.code == compare }
        click("Codes match")
        await("joiner pairing accepted") { !it.busy && it.peerDevices?.pairing == null && it.peerDevices?.peers?.size == 1 }
        rename("Studio tablet")

        switch(ownerSlot, TEST_PASSWORD)
        openDevices()
        await("inviter pairing accepted") { !it.busy && it.peerDevices?.pairing == null && it.peerDevices?.peers?.size == 1 }
        rename("Signing phone")
        click("Back")
        tab("spaces")
        click("Create space")
        if (onStem) click("Stem")
        compose.onNodeWithTag("space-type-vault").performClick()
        fill("Name", "Studio reserve")
        click("Add signer", scroll = true)
        fill("Signer 2 ${chain.name} address", secondAddress)
        click("Create space")
        await("vault exists") { !it.busy && it.sharedSpaces.any { space -> space.name == "Studio reserve" } }
        val space = compose.runOnUiThread { model.sharedSpaces.single { it.name == "Studio reserve" } }
        waitEnabled("Fund vault")
        click("Fund vault")
        fill("Amount in CKB", "400")
        fill("Fee in CKB", FEE)
        click("Review transaction")
        val funding = sign(chain.payment, space.address, expectedAmount = "40000000000")
        receipt(funding, "paired vault is funded") { if (onStem) it.certified != null else it.ckbConfirmed }
        backFromTransfer()
        waitEnabled("New proposal")
        click("New proposal")
        fill("Proposal title", "Studio equipment")
        fill("${chain.name} recipient", secondAddress)
        fill("Amount in CKB", "155")
        fill("Fee in CKB", FEE)
        click("Review proposal")
        await("exact paired payment proposal") { !it.busy && it.spaceReview?.title == "Studio equipment" }
        val originalProposal = compose.runOnUiThread { checkNotNull(model.spaceReview) }
        click("Save proposal")
        waitEnabled("Approve proposal")
        click("Approve proposal")
        send("Signing phone", 1)
        click("Back", scroll = true)
        compose.navigateUp("Spaces", scroll = true)
        click("Approval inbox", scroll = true)
        compose.onNodeWithText("Waiting for signatures").assertIsDisplayed()
        take("waiting")

        switch(secondSlot, password)
        receive()
        val preview = compose.runOnUiThread { checkNotNull(model.peerReview).proposal }
        assertEquals(originalProposal.id, preview.id)
        assertEquals(1, preview.approvals)
        assertTrue(compose.runOnUiThread { model.sharedProposals.isEmpty() })
        take("review")
        click("Approve and return")
        await("approval signed locally and returned to the original device") {
            !it.busy && it.peerReview == null && it.peerDevices?.inbox?.isEmpty() == true && it.peerDevices?.pendingDeliveries == 0 &&
                it.sharedProposals.singleOrNull()?.approvals == 2
        }

        switch(ownerSlot, TEST_PASSWORD)
        await("returned approval is verified and merged without importing another proposal") {
            !it.busy && it.sharedProposals.singleOrNull()?.approvals == 2 && it.peerDevices?.inbox?.isEmpty() == true &&
                it.peerDevices?.returnedApprovals?.get(originalProposal.id) == "Signing phone"
        }
        assertTrue(compose.runOnUiThread { model.spaceReceipt(originalProposal) == null })
        tab("spaces")
        click("Approval inbox · 1", scroll = true)
        compose.onNodeWithText("Ready to broadcast").assertIsDisplayed()
        compose.onNodeWithText("Approval received from Signing phone", substring = true).assertIsDisplayed()
        take("ready")
        compose.onNodeWithTag("space-proposal-${originalProposal.id}").performScrollTo().performClick()
        waitEnabled("Broadcast transaction")
        click("Broadcast transaction")
        val payment = receipt(originalProposal.txId, "device approved payment is confirmed") { if (onStem) it.certified != null else it.ckbConfirmed }
        assertEquals("15500000000", payment.amount)
        assertEquals(originalProposal.id, payment.spaceProposal)
        take("receipt")
        backFromTransfer()
        click("Back", scroll = true)
        click("Paired devices", scroll = true)
        compose.onNodeWithTag("forget-peer-${hub().peers.single().id}").performScrollTo().performClick()
        click("Forget device")
        await("local removal reached the relay") {
            !it.busy && it.peerDevices?.peers?.isEmpty() == true && it.peerDevices?.pendingRemovals == 0
        }
        switch(secondSlot, password)
        openDevices()
        await("remote authenticated device removal") {
            !it.busy && it.peerDevices?.peers?.isEmpty() == true && it.peerDevices?.removedNotice != null
        }
        assertEquals(0, hub().inbox.size)
        assertTrue(WalletFiles(context).peers().peers.isEmpty())
        fixtureEvent("walletDevnetTransactions", "Paired payment ${payment.id}")
    }

    private fun assertFalseBytesContain(bytes: ByteArray, text: String) {
        assertTrue(!bytes.toString(Charsets.UTF_8).contains(text))
    }

    @Test
    fun governanceWebsiteSignsExactStateAndReturnsToItsOrigin() {
        val args = InstrumentationRegistry.getArguments()
        val appSite = args.getString("stemAppFixture")
        val otherApp = args.getString("stemCommunityFixture")
        assumeTrue(args.getString("stemGovernanceWebsite") == "true" && !appSite.isNullOrBlank() && !otherApp.isNullOrBlank())
        val site = checkNotNull(appSite)
        val otherSite = checkNotNull(otherApp)
        val profile = connect(requireBridge = false)
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val beneficiary = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        val ledger = Ledgers(profile, owner)
        val name = "Printmakers Community"
        val title = "Buy screens for the shared workshop"

        fun take(screen: String) {
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            captureArtworkFixture("governance-app100-$screen")
        }
        fun waitEnabled(label: String) = compose.waitUntil(35_000) {
            compose.onAllNodes(hasText(label) and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        fun findWeb(view: View): WebView? = if (view is WebView) view else (view as? ViewGroup)?.let { group ->
            (0 until group.childCount).firstNotNullOfOrNull { findWeb(group.getChildAt(it)) }
        }
        fun script(source: String): Any? {
            val latch = CountDownLatch(1)
            var value: String? = null
            compose.runOnUiThread {
                val view = findWeb(compose.activity.window.decorView)
                if (view == null) latch.countDown() else view.evaluateJavascript(source) { value = it; latch.countDown() }
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            return value?.let { JSONTokener(it).nextValue() }?.takeUnless { it == JSONObject.NULL }
        }
        fun ready() = compose.waitUntil(30_000) { script("Boolean(window.fixture)").toString() == "true" }
        fun send(id: String, method: String, params: JSONObject = JSONObject()): JSONObject {
            val call = JSONObject().put("id", id).put("method", method).put("params", params)
            script("delete window.fixture.responses[${JSONObject.quote(id)}]; window.fixture.send($call); true")
            var found: JSONObject? = null
            compose.waitUntil(25_000) {
                found = (script("JSON.stringify(window.fixture.responses[${JSONObject.quote(id)}] || null)") as? String)
                    ?.takeUnless { it == "null" }?.let(::JSONObject)
                found != null
            }
            return checkNotNull(found)
        }
        fun open(url: String) {
            tab("apps")
            fill("App address", url)
            click("Open app", scroll = compose.runOnUiThread { model.appRequests.any { it.state() == "pending" } })
            ready()
        }
        fun openRequest(id: String) {
            compose.onNode(hasText("Requests", substring = true) and hasClickAction()).performClick()
            compose.onNodeWithTag("app-request-$id").performScrollTo().performClick()
            click("Review transaction")
        }

        fun issueCollectible(name: String): NativeCollectible {
            val definition = JSONObject().put("name", name).put("description", "").put("properties", JSONArray())
                .put("artwork_link", "").put("related_link", "")
            compose.runOnUiThread {
                model.reviewCollectible(CollectibleForm(CollectibleOperation.CREATE, null, FEE, "", false, definition, null))
            }
            await("$name reviewed") { !it.busy && it.plan?.action == Action.STEM_COLLECTIBLE_CREATE }
            val id = compose.runOnUiThread { checkNotNull(model.plan).review.getString("id") }
            click("Sign and submit")
            val signed = receipt(id, "$name certified") { it.certified != null }
            backFromTransfer()
            return NativeCollectible.read(JSONObject(checkNotNull(signed.collectible)))
        }
        val collectibleVoting = profile.optJSONObject("collectible") != null
        val ballotWorks = if (collectibleVoting) {
            listOf(issueCollectible("Aster Print"), issueCollectible("Birch Print")).sortedBy(NativeCollectible::id)
        } else emptyList()
        val chosenWork = ballotWorks.lastOrNull()
        val proposerWork = if (collectibleVoting) issueCollectible("Cedar Print") else null

        tab("spaces")
        click("Create space")
        click("Stem")
        compose.onNodeWithTag("space-type-governance").performScrollTo().performClick()
        fill("Community name", name)
        fill("Purpose", "Maintain a public print workshop.")
        if (chosenWork != null) {
            click("Collectibles", scroll = true)
            for (work in ballotWorks + listOfNotNull(proposerWork)) {
                val tag = "governance-eligible-collectible-${work.id}"
                compose.waitUntil(timeout) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
                compose.onNodeWithTag(tag).performScrollTo().performClick()
            }
            fill("Quorum in collectibles", "1")
            fill("Minimum proposal weight in collectibles", "1")
        } else {
            fill("Quorum in CKB", "50")
            fill("Minimum proposal weight in CKB", "50")
        }
        fill("Voting minutes", "1")
        fill("Fee in CKB", FEE)
        waitEnabled("Review community")
        click("Review community")
        await("community charter reviewed") { !it.busy && it.plan?.action == Action.STEM_GOVERNANCE }
        val createId = compose.runOnUiThread { checkNotNull(model.plan).review.getString("id") }
        click("Sign and submit")
        receipt(createId, "website fixture community certified") { it.certified != null }
        backFromTransfer()
        val community = compose.runOnUiThread { model.governanceCommunities.single() }
        if (proposerWork != null) {
            compose.runOnUiThread { model.review(Action.STEM, beneficiary.getString("stem"), "120", FEE) }
            val funding = sign(Action.STEM, beneficiary.getString("stem"), expectedAmount = "12000000000")
            receipt(funding, "second voter funded") { it.certified != null }
            backFromTransfer()
            compose.runOnUiThread {
                model.reviewCollectible(CollectibleForm(CollectibleOperation.SEND, proposerWork, FEE, beneficiary.getString("stem"), false, null, null))
            }
            await("second voter's collectible transfer reviewed") { !it.busy && it.plan?.action == Action.STEM_COLLECTIBLE_SEND }
            val id = compose.runOnUiThread { checkNotNull(model.plan).review.getString("id") }
            click("Sign and submit")
            receipt(id, "second voter's collectible transfer certified") { it.certified != null }
            backFromTransfer()
        }
        val address = ledger.governance(community.reference).treasuryAddress
        waitEnabled("Fund treasury")
        click("Fund treasury", scroll = true)
        fill("Amount in CKB", "150")
        fill("Fee in CKB", FEE)
        click("Review transaction")
        val funding = sign(Action.STEM, address, expectedAmount = "15000000000")
        receipt(funding, "website fixture treasury certified") { it.certified != null }
        backFromTransfer()
        val history = compose.runOnUiThread { model.activeReceipts().map(Receipt::id) }
        waitEnabled("Fund treasury")
        compose.navigateUp("Spaces", scroll = true)

        open(site)
        val capability = send("capabilities", "getCapabilities").getJSONObject("result")
        assertFalse(capability.getBoolean("broadcast"))
        assertEquals(APP_GOVERNANCE_PROTOCOL, capability.getJSONObject("communityActions").getString("protocol"))
        assertEquals(MAX_VOTING_COLLECTIBLES, capability.getJSONObject("communityActions").getInt("maxVotingCollectibles"))
        assertEquals("Connect this app first", send("unconnected", "getCommunity").getString("error"))
        captureArtworkFixture("governance-app100-connect") {
            script("window.fixture.send({id:'connect',method:'connect'}); true")
            waitEnabled("Community")
            click("Community")
            waitEnabled("Connect community")
            compose.onNodeWithTag("wallet-app-consent-origin").assertTextContains(AppSite.read(site).origin)
        }
        click("Connect community")
        await("community website grant saved") { !it.busy && it.appGrants.any { grant -> grant.mode == AppMode.COMMUNITY } }
        val identity = send("identity", "accounts").getJSONObject("result")
        assertEquals(community.id, identity.getString("communityId"))
        assertEquals(address, identity.getString("address"))
        assertEquals(owner.getString("stem"), identity.getString("signer"))
        assertFalse(identity.has("addresses"))

        fun state() = send("state", "getCommunity").getJSONObject("result")
        fun command(operation: GovernanceOperation, view: JSONObject = state()) = JSONObject()
            .put("communityId", view.getString("communityId")).put("genesis", view.getString("genesis"))
            .put("statePoint", view.getString("statePoint")).put("operation", operation.wire).put("fee", FEE)
        val started = state()
        assertFalse(started.has("state_cell"))
        assertFalse(started.has("walletAssets"))
        assertEquals("15000000000", started.getJSONArray("treasury").getJSONObject(0).getString("amount"))
        assertTrue(send("wrong-mode", "submitPayment").getString("error").contains("personal account"))
        val proposal = command(GovernanceOperation.PROPOSE, started).put("title", title)
            .put("details", "Fund replacement screens and supplies.")
            .put("decision", JSONObject().put("kind", "payment").put("recipient", beneficiary.getString("stem"))
                .put("asset", JSONObject().put("kind", "capacity")).put("amount", "3000000000"))
        if (chosenWork == null) proposal.put("weight", "6000000000") else {
            proposal.put("collectibleTypes", JSONArray(listOf(chosenWork.id)))
            val poisoned = JSONObject(proposal.toString()).put("collectibleTypes", JSONArray(listOf("0x" + "67".repeat(32))))
            assertEquals(GOVERNANCE_COLLECTIBLES_INELIGIBLE, send("ineligible", "submitGovernanceAction", poisoned).getString("error"))
        }
        val wrong = JSONObject(proposal.toString()).put("genesis", profile.getJSONObject("ckb").getString("genesis"))
        assertTrue(send("wrong-chain", "submitGovernanceAction", wrong).getString("error").contains("different community or network"))
        val other = JSONObject(proposal.toString()).put("communityId", "0x" + "55".repeat(32))
        assertTrue(send("wrong-community", "submitGovernanceAction", other).getString("error").contains("different community or network"))
        val staleTitle = "An earlier version of the proposal"
        val stale = JSONObject(proposal.toString()).put("title", staleTitle)
        val staleId = send("queue-stale", "submitGovernanceAction", stale).getJSONObject("result").getString("id")
        val events = mutableListOf<String>()

        fun signAndFetch(body: JSONObject, operation: GovernanceOperation, screenshot: String? = null): JSONObject {
            val queued = send("queue", "submitGovernanceAction", body).getJSONObject("result")
            val id = queued.getString("id")
            val query = JSONObject().put("id", id)
            assertFalse(send("pending", "request", query).getJSONObject("result").has("signed"))
            openRequest(id)
            await("${operation.label} native website review") { !it.busy && it.appReview?.payment?.action == Action.STEM_GOVERNANCE }
            val plan = compose.runOnUiThread { checkNotNull(model.appReview?.payment) }
            assertEquals(operation.wire, plan.review.getString("operation"))
            assertEquals(community.id, plan.review.getString("community_id"))
            compose.onNodeWithText(AppSite.read(site).origin).performScrollTo().assertIsDisplayed()
            val expected = chosenWork?.takeIf { operation in setOf(GovernanceOperation.PROPOSE, GovernanceOperation.VOTE, GovernanceOperation.RELEASE) }
            if (expected != null) {
                assertEquals(expected.id, plan.review.getJSONObject("action_review").getJSONArray("voting_collectibles").getString(0))
                val row = compose.onNodeWithTag("governance-reviewed-collectible-${expected.id}").performScrollTo().assertIsDisplayed()
                if (operation != GovernanceOperation.RELEASE) {
                    compose.onNode(hasText(expected.name) and hasAnyAncestor(hasTestTag("governance-reviewed-collectible-${expected.id}")))
                        .assertIsDisplayed()
                }
                row.assertIsDisplayed()
            }
            if (screenshot != null) take(screenshot)
            compose.onNodeWithText("Sign and submit").assertDoesNotExist()
            click("Sign and return")
            await("website signature persisted") { !it.busy && it.appRequests.any { row -> row.id == id && row.state() == "signed" } }
            if (expected != null) {
                click("Signed voting collectibles", scroll = true)
                compose.onNodeWithText(expected.id).performScrollTo().assertIsDisplayed()
            }
            if (operation == GovernanceOperation.PROPOSE) take("signed")
            click("Return to website")
            ready()
            val result = send("signed", "request", query).getJSONObject("result").getJSONObject("signed")
            assertEquals(plan.review.getString("id"), result.getString("txId"))
            assertEquals(body.getString("statePoint"), result.getString("statePoint"))
            assertEquals(operation.wire, result.getString("operation"))
            if (expected != null) assertEquals(JSONArray(listOf(expected.id)).toString(), result.getJSONArray("collectibleTypes").toString())
            else assertFalse(result.has("collectibleTypes"))
            assertEquals(result.toString(), WalletFiles(instrumentation.targetContext).apps().requests.first { it.id == id }.signed)
            assertFalse(send("list", "requests").getJSONArray("result").objects().any { it.has("signed") })
            assertEquals(history, compose.runOnUiThread { model.activeReceipts().map(Receipt::id) })
            return result.put("requestId", id)
        }
        fun externalSubmit(signed: JSONObject, marker: String) {
            val stem = profile.getJSONObject("stem")
            val old = signed.getString("statePoint")
            assertEquals(old, ledger.governance(community.reference, walletAssets = false).state
                .getJSONObject("state_point").outPointBytes())
            val txId = signed.getString("txId")
            NativeWallet.json("stem_submit", JSONObject().put("host", stem.getString("host")).put("port", stem.getInt("port"))
                .put("transaction", signed.getString("transaction")))
            compose.waitUntil(timeout) {
                val seen = ledger.governance(community.reference, walletAssets = false).state
                seen.getJSONObject("state_point").getString("tx_hash").equals(txId, true)
            }
            val point = JSONObject().put("tx_hash", txId).put("index", "0x0")
            assertTrue(NativeWallet.json("prove_live", JSONObject().put("profile", profile).put("point", point)).getBoolean("live"))
            events += "Stem governance website $marker $txId"
            fixtureEvent("walletGovernanceWebsiteStep", events.last())
        }
        val signed = signAndFetch(proposal, GovernanceOperation.PROPOSE, "proposal-review")
        val unchanged = state()
        assertEquals(started.getString("statePoint"), unchanged.getString("statePoint"))
        assertEquals(0, unchanged.getJSONArray("proposals").length())
        openRequest(staleId)
        await("the second request initially matches the live community state") { !it.busy && it.appReview?.requestId == staleId }
        externalSubmit(signed, "proposal")
        if (chosenWork != null) assertEquals(setOf(ballotWorks.first().id),
            ledger.collectibles().filter(NativeCollectible::held).map(NativeCollectible::id).toSet())
        click("Sign and return")
        await("the state was spent between review and signing", allowError = true) { !it.busy && it.error?.contains("community state changed") == true }
        assertTrue(WalletFiles(instrumentation.targetContext).apps().requests.first { it.id == staleId }.signed == null)
        click("Request", scroll = true)
        click("Review transaction")
        await("stale website request was refused before review", allowError = true) { !it.busy && it.error?.contains("community state changed") == true }
        compose.onNodeWithText(APP_GOVERNANCE_STALE).assertIsDisplayed()
        take("stale")
        click("Decline request", scroll = true)
        click("Decline")
        await("stale request declined") { !it.busy && it.appRequests.any { it.id == staleId && it.state() == "declined" } }
        click("Requests", scroll = true)
        compose.navigateUp("Website", scroll = true)
        compose.navigateUp("Apps")

        open(otherSite)
        script("window.fixture.send({id:'connect',method:'connect',params:{mode:'personal'}}); true")
        waitEnabled("Connect account")
        click("Connect account")
        await("other website grant saved") { !it.busy && it.appGrants.any { grant -> grant.mode == AppMode.PERSONAL } }
        assertTrue(send("identity", "accounts").getJSONObject("result").has("addresses"))
        assertEquals("App request is unavailable", send("isolation", "request",
            JSONObject().put("id", signed.getString("requestId"))).getString("error"))
        assertTrue(send("community-denied", "getCommunity").getString("error").contains("Connect a community"))

        compose.navigateUp("Apps")
        open(site)
        assertTrue(send("stale-again", "submitGovernanceAction", proposal).getString("error").contains("community state changed"))
        compose.waitUntil(timeout) {
            val row = ledger.governance(community.reference, walletAssets = false).proposals.single()
            if (!row.closed) Thread.sleep(1000)
            row.closed
        }
        val release = signAndFetch(command(GovernanceOperation.RELEASE).put("proposal", 1), GovernanceOperation.RELEASE, "release-review")
        externalSubmit(release, "release")
        if (chosenWork != null) assertEquals(ballotWorks.map(NativeCollectible::id).toSet(),
            ledger.collectibles().filter(NativeCollectible::held).map(NativeCollectible::id).toSet())
        val execution = signAndFetch(command(GovernanceOperation.EXECUTE).put("proposal", 1), GovernanceOperation.EXECUTE)
        externalSubmit(execution, "payment")
        assertEquals("12000000000", ledger.governance(community.reference, walletAssets = false).treasuryCapacity)
        val archive = signAndFetch(command(GovernanceOperation.ARCHIVE).put("proposal", 1), GovernanceOperation.ARCHIVE)
        externalSubmit(archive, "archive")
        assertTrue(ledger.governance(community.reference, walletAssets = false).proposals.isEmpty())
        if (proposerWork != null && chosenWork != null) {
            val proposer = Ledgers(profile, beneficiary)
            val current = state().getString("statePoint")
            val draft = JSONObject().put("operation", "propose").put("community", community.reference)
                .put("expected_state", current).put("fee", FEE)
                .put("title", "Keep the studio open").put("details", "Collect votes from both signing accounts.")
                .put("stake_amount", "1").put("stake_types", JSONArray(listOf(proposerWork.id)))
                .put("decision", JSONObject().put("kind", "resolution"))
            val secret = BENEFICIARY_PHRASE.toByteArray()
            val fixtureProposal = try { proposer.sign(proposer.governancePlan(draft, emptyList()), secret, null) } finally { secret.fill(0) }
            externalSubmit(JSONObject().put("statePoint", current).put("txId", fixtureProposal.id)
                .put("transaction", fixtureProposal.transaction), "second proposal")
            val live = state()
            val ballot = live.getJSONArray("proposals").getJSONObject(0).getLong("id")
            val vote = command(GovernanceOperation.VOTE, live).put("proposal", ballot).put("choice", "for")
                .put("collectibleTypes", JSONArray(listOf(chosenWork.id)))
            val signedVote = signAndFetch(vote, GovernanceOperation.VOTE, "vote-review")
            externalSubmit(signedVote, "collectible vote")
            assertEquals(setOf(ballotWorks.first().id), ledger.collectibles().filter(NativeCollectible::held).map(NativeCollectible::id).toSet())
            assertEquals(listOf("2", "0", "0"), ledger.governance(community.reference).proposals.single().totals)
        }
        assertEquals(history, compose.runOnUiThread { model.activeReceipts().map(Receipt::id) })
        fixtureEvent("walletDevnetTransactions", events.joinToString("\n"))
    }

    @Test
    fun websiteRequestsReturnOnlyReviewedSignaturesToTheConnectedOrigin() {
        val args = InstrumentationRegistry.getArguments()
        val personalSite = args.getString("stemAppFixture")
        val communitySite = args.getString("stemCommunityFixture")
        assumeTrue(!personalSite.isNullOrEmpty() && !communitySite.isNullOrEmpty())
        val profile = connect()
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val other = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())

        fun waitEnabled(label: String) = compose.waitUntil(30_000) {
            compose.onAllNodes(hasText(label) and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        fun findWeb(view: View): WebView? {
            if (view is WebView) return view
            return (view as? ViewGroup)?.let { group ->
                (0 until group.childCount).firstNotNullOfOrNull { index -> findWeb(group.getChildAt(index)) }
            }
        }
        fun script(source: String): Any? {
            val latch = CountDownLatch(1)
            var value: String? = null
            compose.runOnUiThread {
                val view = findWeb(compose.activity.window.decorView)
                if (view == null) latch.countDown()
                else view.evaluateJavascript(source) { value = it; latch.countDown() }
            }
            assertTrue("Website JavaScript result", latch.await(5, TimeUnit.SECONDS))
            return value?.let { JSONTokener(it).nextValue() }?.takeUnless { it == JSONObject.NULL }
        }
        fun ready() = compose.waitUntil(30_000) { script("Boolean(window.fixture)").toString() == "true" }
        fun webView() = compose.runOnUiThread { findWeb(compose.activity.window.decorView) }
        fun followInvoiceLink() {
            val bounds = script("""JSON.stringify((() => {
                const r = document.querySelector('a[href="/invoice"]').getBoundingClientRect();
                return [r.left + r.width / 2, r.top + r.height / 2, window.devicePixelRatio];
            })())""") as String
            val target = JSONArray(bounds)
            val origin = IntArray(2)
            compose.runOnUiThread { checkNotNull(findWeb(compose.activity.window.decorView)).getLocationOnScreen(origin) }
            val x = origin[0] + (target.getDouble(0) * target.getDouble(2)).toFloat()
            val y = origin[1] + (target.getDouble(1) * target.getDouble(2)).toFloat()
            val started = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action, x, y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            }
            compose.waitUntil(25_000) {
                script("location.pathname") == "/invoice" && script("Boolean(window.fixture)") == true &&
                    compose.onAllNodesWithTag("wallet-app-previous-page").fetchSemanticsNodes().isNotEmpty()
            }
        }
        fun takeBrowserScreenshot(name: String) = captureArtworkFixture("website-session100-$name")
        fun send(id: String, method: String, params: JSONObject = JSONObject()) {
            val call = JSONObject().put("id", id).put("method", method).put("params", params)
            script("delete window.fixture.responses[${JSONObject.quote(id)}]; window.fixture.send($call); true")
        }
        fun reply(id: String): JSONObject {
            var found: JSONObject? = null
            compose.waitUntil(20_000) {
                found = (script("JSON.stringify(window.fixture.responses[${JSONObject.quote(id)}] || null)") as? String)
                    ?.takeUnless { it == "null" }?.let(::JSONObject)
                found != null
            }
            return checkNotNull(found)
        }
        fun open(url: String) {
            fill("App address", url)
            click("Open app", scroll = compose.runOnUiThread { model.appRequests.any { it.state() == "pending" } })
            ready()
        }
        fun review(title: String) {
            val before = checkNotNull(webView())
            compose.onNodeWithTag("wallet-app-requests").performClick()
            compose.onNodeWithTag("wallet-app-origin").assertDoesNotExist()
            compose.onNodeWithText("Website requests").assertIsDisplayed()
            if (title == "Studio payment on ckb") takeBrowserScreenshot("inbox")
            click(title, scroll = true)
            click("Review transaction")
            assertTrue(webView() === before)
            assertEquals(View.INVISIBLE, compose.runOnUiThread { before.visibility })
        }
        fun fetch(id: String): JSONObject {
            val before = checkNotNull(webView())
            click("Return to website")
            ready()
            assertTrue(webView() === before)
            send("result", "request", JSONObject().put("id", id))
            return reply("result").getJSONObject("result").getJSONObject("signed")
        }

        tab("bridge")
        compose.onNodeWithText("Move assets between CKB and Stem.").assertIsDisplayed()
        compose.onNodeWithText("Deposit to Stem").assertIsEnabled()
        tab("spaces")
        click("Create space")
        compose.onNodeWithTag("space-type-vault").performClick()
        fill("Name", "Community studio")
        click("Add signer", scroll = true)
        fill("Signer 2 CKB address", other.getString("ckb"))
        click("Create space")
        await("community vault saved") { !it.busy && it.sharedSpaces.any { space -> space.name == "Community studio" } }
        val space = compose.runOnUiThread { model.sharedSpaces.single { it.name == "Community studio" } }
        waitEnabled("Fund vault")
        click("Fund vault")
        fill("Amount in CKB", "400")
        fill("Fee in CKB", FEE)
        click("Review transaction")
        val funding = sign(Action.CKB, space.address, expectedAmount = "40000000000")
        receipt(funding, "community vault funded") { it.ckbConfirmed }
        backFromTransfer()
        waitEnabled("New proposal")
        click("New proposal")
        fill("Proposal title", "Community equipment")
        fill("CKB recipient", other.getString("ckb"))
        fill("Amount in CKB", "130")
        fill("Fee in CKB", FEE)
        click("Review proposal")
        await("unsigned community proposal") { !it.busy && it.spaceReview?.title == "Community equipment" }
        val proposal = compose.runOnUiThread { checkNotNull(model.spaceReview) }
        click("Back", scroll = true)
        click("Space", scroll = true)
        compose.navigateUp("Spaces", scroll = true)

        val initial = compose.runOnUiThread { model.activeReceipts().map { it.id } }
        tab("apps")
        val link = "stemwallet://app/v1?url=${Uri.encode(checkNotNull(personalSite))}"
        compose.runOnUiThread {
            model.lock()
            val activity = compose.activity
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(activity.packageName))
        }
        compose.waitUntil(12_000) { compose.runOnUiThread { model.pendingAppLink == link } }
        compose.onNodeWithText("Unlock to review a website link.").assertIsDisplayed()
        compose.onNodeWithText(AppSite.read(personalSite).origin).assertDoesNotExist()
        fill("Password", TEST_PASSWORD)
        click("Unlock")
        await("wallet unlocked for website link") { it.unlocked && !it.busy }
        click("Review website link")
        compose.onNodeWithText(AppSite.read(personalSite).origin).assertIsDisplayed()
        compose.onNode(hasText("Open app") and hasClickAction() and isEnabled()).performClick()
        ready()
        compose.onNodeWithTag("wallet-app-origin").assertTextContains(AppSite.read(personalSite).origin)
        compose.waitUntil(15_000) { script("window.fixture.frames.slice().sort().join(',')") == "blocked,cross-origin" }
        compose.onNodeWithText("Connect an app").assertDoesNotExist()
        send("before", "accounts")
        assertEquals("Connect this app first", reply("before").getString("error"))
        send("connect", "connect", JSONObject().put("mode", "personal"))
        compose.onNodeWithTag("wallet-app-consent-origin").assertTextContains(AppSite.read(personalSite).origin)
        waitEnabled("Connect account")
        click("Connect account")
        assertEquals(owner.getString("stem"), reply("connect").getJSONObject("result").getJSONObject("addresses").getString("stem"))
        followInvoiceLink()
        compose.onNodeWithTag("wallet-app-previous-page").assertIsDisplayed()
        val instance = checkNotNull(webView())
        val orderNote = "Deliver after 4 PM"
        val noteValue = "document.querySelector('#order-note').value"
        script("$noteValue = ${JSONObject.quote(orderNote)}; true")
        compose.onNodeWithTag("wallet-app-requests").performClick()
        compose.onNodeWithText("Website requests").assertIsDisplayed()
        compose.navigateUp("Website")
        assertEquals(orderNote, script(noteValue))
        assertTrue(webView() === instance)

        var signedCkbId: String? = null
        for ((chain, amount) in listOf("ckb" to "155", "stem" to "125")) {
            val title = "Studio payment on $chain"
            val body = JSONObject().put("chain", chain).put("genesis", profile.getJSONObject(chain).getString("genesis"))
                .put("recipient", other.getString(chain)).put("amount", amount).put("fee", FEE).put("title", title)
            if (chain == "ckb") {
                val wrong = JSONObject(body.toString()).put("genesis", profile.getJSONObject("stem").getString("genesis"))
                send("wrong", "submitPayment", wrong)
                assertTrue(reply("wrong").getString("error").contains("different network"))
            }
            send("submit", "submitPayment", body)
            val id = reply("submit").getJSONObject("result").getString("id")
            send("pending", "request", JSONObject().put("id", id))
            assertTrue(!reply("pending").getJSONObject("result").has("signed"))
            review(title)
            await("exact website payment review") { !it.busy && it.appReview?.payment?.action?.ckbSource == (chain == "ckb") }
            val preview = compose.runOnUiThread { checkNotNull(model.appReview?.payment) }
            assertEquals(other.getString(chain), preview.recipient)
            assertEquals((amount.toLong() * 100_000_000).toString(), preview.review.getString("amount"))
            click("Sign and return")
            await("saved website signature") { !it.busy && it.appRequests.any { request -> request.id == id && request.state() == "signed" } }
            val signed = fetch(id)
            assertEquals("/invoice", script("location.pathname"))
            assertEquals(orderNote, script(noteValue))
            assertTrue(webView() === instance)
            if (chain == "ckb") takeBrowserScreenshot("returned")
            assertEquals(preview.review.getString("id"), signed.getString("txId"))
            if (chain == "ckb") signedCkbId = id
            fixtureEvent(if (chain == "ckb") "walletDevnetAppCkb" else "walletDevnetAppStem", signed.toString())
        }
        assertEquals(initial, compose.runOnUiThread { model.activeReceipts().map { it.id } })
        compose.onNodeWithTag("wallet-app-previous-page").performClick()
        compose.waitUntil(25_000) { script("location.pathname") == "/" && script("Boolean(window.fixture)") == true }
        script("window.fixture.scratch = 'reload me'; true")
        compose.onNodeWithTag("wallet-app-reload").performClick()
        compose.waitUntil(25_000) { script("window.fixture?.scratch === undefined && Boolean(window.fixture)") == true }
        script("window.location.assign(${JSONObject.quote(checkNotNull(communitySite))}); true")
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("Open the other website separately from Apps.")).fetchSemanticsNodes().isNotEmpty()
        }
        takeBrowserScreenshot("blocked")
        click("Try again")
        ready()
        assertEquals(AppSite.read(checkNotNull(personalSite)).origin, script("location.origin"))
        val beforeLink = webView()
        compose.onNodeWithTag("wallet-app-requests").performClick()
        val invoiceLink = "stemwallet://app/v1?url=${Uri.encode(AppSite.read(personalSite).origin + "/invoice?entry=link")}"
        compose.runOnUiThread {
            val activity = compose.activity
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(invoiceLink)).setPackage(activity.packageName))
        }
        compose.waitUntil(15_000) { compose.runOnUiThread { model.pendingAppLink == invoiceLink } }
        click("Review website link")
        click("Open app")
        compose.waitUntil(25_000) { script("Boolean(window.fixture)") == true && script("location.search") == "?entry=link" }
        assertTrue(webView() !== beforeLink)
        compose.navigateUp("Apps")
        open(checkNotNull(communitySite))
        send("connect", "connect", JSONObject().put("mode", "space"))
        compose.onNodeWithTag("wallet-app-consent-origin").assertTextContains(AppSite.read(communitySite).origin)
        waitEnabled("Connect space")
        click("Connect space")
        val identity = reply("connect").getJSONObject("result")
        assertEquals(space.address, identity.getString("address"))
        assertTrue(!identity.has("addresses"))
        send("cross", "request", JSONObject().put("id", checkNotNull(signedCkbId)))
        assertEquals("App request is unavailable", reply("cross").getString("error"))
        send("submit", "submitSpaceApproval", JSONObject().put("proposal", JSONObject(proposal.packet)))
        val id = reply("submit").getJSONObject("result").getString("id")
        review(proposal.title)
        await("exact community proposal review") { !it.busy && it.appReview?.proposal?.id == proposal.id }
        click("Approve and return")
        await("saved approval") { !it.busy && it.appRequests.any { request -> request.id == id && request.state() == "signed" } }
        val signed = fetch(id)
        val packet = JSONObject().put("profile", profile).put("packet", signed.getJSONObject("proposal"))
        val returned = SpaceProposal.read(NativeWallet.json("space_inspect", packet))
        assertEquals(1, returned.approvals)
        assertEquals(true, returned.member(owner.getString("ckb"))?.getBoolean("approved"))
        val remaining = BENEFICIARY_PHRASE.toByteArray()
        val cosigned = try { NativeWallet.json("space_approve", packet, remaining).getJSONObject("packet") }
            finally { remaining.fill(0) }
        val completed = NativeWallet.json("space_finalize", packet.put("packet", cosigned))
        fixtureEvent("walletDevnetAppSpace", JSONObject().put("txId", proposal.txId).put("transaction", completed.getJSONObject("transaction")).toString())
        assertEquals(initial, compose.runOnUiThread { model.activeReceipts().map { it.id } })
        assertEquals(2, WalletFiles(instrumentation.targetContext).apps().grants.size)
        assertEquals(3, WalletFiles(instrumentation.targetContext).apps().requests.count { it.state() == "signed" })
        compose.navigateUp("Apps")
        click("Connected apps · 2", scroll = true)
        click("Disconnect ${AppSite.read(communitySite).origin}", scroll = true)
        click("Disconnect")
        await("app permission revoked") { !it.busy && it.appGrants.size == 1 && it.appRequests.size == 2 }
    }

    @Test
    fun sharedSpacesCollectOnChainApprovalsAndEnforceTheUnlock() {
        val profile = connect()
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val signer = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        val ownerAddress = owner.getString("ckb")
        val signerAddress = signer.getString("ckb")
        val localWallet = checkNotNull(compose.runOnUiThread { model.walletLibrary.active })
        val signerPassword = "Shared space test signer"

        fun waitEnabled(label: String) = compose.waitUntil(30_000) {
            compose.onAllNodes(hasText(label) and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }

        fun create(name: String, timed: Long = 0): SharedSpace {
            tab("spaces")
            click("Create space")
            compose.onNodeWithTag(if (timed == 0L) "space-type-vault" else "space-type-timelock").performClick()
            fill("Name", name)
            if (timed == 0L) {
                click("Add signer", scroll = true)
                fill("Signer 2 CKB address", signerAddress)
            } else fill("Unlock time in UTC", java.time.Instant.ofEpochSecond(timed).toString())
            click("Create space")
            await("space saved") { !it.busy && it.sharedSpaces.any { space -> space.name == name } }
            val space = compose.runOnUiThread { model.sharedSpaces.single { it.name == name } }
            assertEquals(timed, space.unlockAt)
            waitEnabled("Fund vault")
            return space
        }

        fun fund(space: SharedSpace, value: String): String {
            click("Fund vault")
            compose.onNodeWithTag("wallet-field:CKB recipient").assertTextContains(space.address)
            fill("Amount in CKB", value)
            fill("Fee in CKB", FEE)
            click("Review transaction")
            val id = sign(Action.CKB, space.address, expectedAmount = (value.toLong() * 100_000_000).toString())
            receipt(id, "vault funding confirmed") { it.ckbConfirmed }
            backFromTransfer()
            waitEnabled("New proposal")
            return id
        }

        fun draft(title: String, value: String): SpaceProposal {
            click("New proposal")
            fill("Proposal title", title)
            fill("CKB recipient", signerAddress)
            fill("Amount in CKB", value)
            fill("Fee in CKB", FEE)
            click("Review proposal")
            await("exact space review") { !it.busy && it.spaceReview?.title == title }
            val proposal = compose.runOnUiThread { checkNotNull(model.spaceReview) }
            assertEquals(signerAddress, proposal.summary.getString("recipient"))
            assertEquals((value.toLong() * 100_000_000).toString(), proposal.summary.getString("amount"))
            click("Save proposal")
            await("proposal stored locally") { !it.busy && it.sharedProposals.any { saved -> saved.id == proposal.id } }
            return proposal
        }

        fun approve(expected: Int): SpaceProposal {
            click("Approve proposal")
            await("approval saved") { !it.busy && it.spaceReview?.approvals == expected }
            return compose.runOnUiThread { checkNotNull(model.spaceReview) }
        }

        fun importPacket(packet: String, approvals: Int) {
            tab("spaces")
            click("Import space or approvals", scroll = true)
            fill("Space or proposal JSON", packet)
            click("Review import")
            await("file revalidated") { !it.busy && it.spaceImport?.proposal?.approvals == approvals }
            click("Save imported proposal")
            await("file merged into this wallet") { !it.busy && it.spaceImport == null }
        }

        fun open(proposal: SpaceProposal) {
            compose.onNodeWithTag("space-proposal-${proposal.id}").performScrollTo().performClick()
            await("stored proposal opened") { !it.busy && it.spaceReview?.id == proposal.id }
        }

        fun settle(proposal: SpaceProposal): Receipt {
            click("Broadcast transaction")
            val confirmed = receipt(proposal.txId, "shared payment confirmed") { it.ckbConfirmed }
            assertEquals(Action.CKB_SPACE_PAYMENT, confirmed.action)
            assertEquals(proposal.id, confirmed.spaceProposal)
            assertEquals(proposal.summary.getString("amount"), confirmed.amount)
            milestone("CKB confirmed")
            return confirmed
        }

        val vault = create("Studio reserve")
        assertEquals(setOf(ownerAddress, signerAddress), vault.members.toSet())
        assertEquals(2, vault.threshold)
        val nonVaultSpend = fund(vault, "400")
        val unsigned = draft("Studio rent", "155")
        val first = approve(1)
        compose.onNodeWithText("Broadcast transaction").assertDoesNotExist()
        assertTrue(first.member(ownerAddress)?.getBoolean("approved") == true)

        compose.runOnUiThread { model.beginWalletAdd() }
        await("second private wallet creation") { !it.unlocked && !it.busy }
        compose.runOnUiThread { model.create(BENEFICIARY_PHRASE, signerPassword, signerPassword, "Cosigner") }
        await("independent signer active") { it.unlocked && !it.busy && it.account?.getString("ckb") == signerAddress }
        assertTrue(compose.runOnUiThread { model.sharedProposals.isEmpty() && model.sharedSpaces.isEmpty() })
        importPacket(unsigned.packet, 0)
        open(unsigned)
        val second = approve(1)
        assertTrue(second.member(signerAddress)?.getBoolean("approved") == true)
        assertTrue(second.member(ownerAddress)?.getBoolean("approved") == false)

        compose.runOnUiThread { model.selectWallet(localWallet) }
        await("returned to the original vault wallet") { !it.unlocked && !it.busy && it.walletLibrary.active == localWallet }
        compose.runOnUiThread { model.unlock(TEST_PASSWORD) }
        await("original wallet unlocked") { it.unlocked && !it.busy && it.account?.getString("ckb") == ownerAddress }
        importPacket(second.packet, 2)
        open(first)
        val ready = compose.runOnUiThread { checkNotNull(model.spaceReview) }
        assertEquals(2, ready.approvals)
        val payment = settle(ready)
        backFromTransfer()
        click("Back", scroll = true)
        compose.navigateUp("Spaces", scroll = true)

        val unlock = java.time.Instant.now().epochSecond + 95
        val timed = create("Release reserve", unlock)
        fund(timed, "300")
        draft("Scheduled disbursement", "120")
        val approved = approve(1)
        compose.onNodeWithText("Broadcast transaction").assertIsNotEnabled()
        click("Back", scroll = true)
        compose.navigateUp("Spaces", scroll = true)
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("Approval inbox") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        click("Approval inbox", scroll = true)
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("Waiting for unlock")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Ready to broadcast").assertDoesNotExist()
        captureArtworkFixture("ckb-space100-inbox-locked")
        compose.onNodeWithTag("space-proposal-${approved.id}").performScrollTo().performClick()
        compose.onNodeWithText("Broadcast transaction").assertIsNotEnabled()
        val candidate = NativeWallet.json("space_finalize", JSONObject().put("profile", profile)
            .put("packet", JSONObject(approved.packet))).getJSONObject("transaction")
        fixtureEvent("walletDevnetTimeLock", JSONObject().put("unlock", unlock).put("transaction", candidate).toString())
        val ledgers = Ledgers(profile, owner)
        var pollAfter = 0L
        compose.waitUntil(conditionDescription = "CKB reaches the scheduled unlock", timeoutMillis = 170_000) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now < pollAfter) false else {
                pollAfter = now + 1000
                runCatching { ledgers.spaceBalance(timed).networkTime >= unlock }.getOrDefault(false)
            }
        }
        waitEnabled("Broadcast transaction")
        click("Back", scroll = true)
        compose.onNodeWithText("Ready to broadcast").assertIsDisplayed()
        captureArtworkFixture("ckb-space100-inbox-ready")
        compose.onNodeWithTag("space-proposal-${approved.id}").performScrollTo().performClick()
        val released = settle(approved)
        val stored = WalletFiles(instrumentation.targetContext)
        assertEquals(setOf(vault.id, timed.id), stored.spaces().spaces.map(SharedSpace::id).toSet())
        assertEquals(2, stored.spaces().proposals.single { it.id == payment.spaceProposal }.approvals)
        assertEquals(1, stored.spaces().proposals.single { it.id == released.spaceProposal }.approvals)
        fixtureEvent("walletDevnetTransactions", "Shared payment ${payment.id}\nTime lock payment ${released.id}")

        val genesis = profile.getJSONObject("ckb").getString("genesis")
        val evidence = ledgers.discoverVaultSpend(VaultSpendReference(genesis, released.id))
        assertEquals(timed.id, evidence.spaces.single().id)
        assertEquals(unlock, evidence.spaces.single().unlockAt)
        assertTrue(runCatching { ledgers.discoverVaultSpend(VaultSpendReference(genesis, nonVaultSpend)) }.isFailure)
        assertTrue(runCatching { ledgers.discoverVaultSpend(VaultSpendReference(testHash("ff"), payment.id)) }.isFailure)

        compose.runOnUiThread { model.beginWalletAdd() }
        await("new observer wallet enrollment") { !it.unlocked && !it.busy }
        val third = "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong"
        val observerPassword = "Vault discovery fixture password"
        compose.runOnUiThread { model.create(third, observerPassword, observerPassword, "Vault observer") }
        await("empty observer wallet") { it.unlocked && !it.busy && it.sharedSpaces.isEmpty() }
        tab("spaces")
        click("Import space or approvals", scroll = true)
        click("Find a vault from a transaction", scroll = true)
        fill("CKB transaction ID", payment.id)
        click("Review import")
        await("confirmed vault spend reviewed") { !it.busy && it.spaceImport?.space?.id == vault.id }
        val preview = compose.runOnUiThread { checkNotNull(model.spaceImport) }
        assertEquals(vault.address, preview.space.address)
        assertEquals(vault.members, preview.space.members)
        assertEquals(2, preview.space.threshold)
        assertEquals(payment.id, preview.spend?.reference?.txId)
        assertTrue(compose.runOnUiThread { model.sharedSpaces.isEmpty() })
        captureArtworkFixture("ckb-vault-spend100-review-en")
        val previousLocale = AppCompatDelegate.getApplicationLocales()
        try {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans")) }
            compose.onNodeWithText("已核验的金库交易").assertIsDisplayed()
            captureArtworkFixture("ckb-vault-spend100-review-zh")
            click("保存共享空间")
        } finally {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(previousLocale) }
        }
        await("only the reviewed confirmed vault was saved") { !it.busy && it.sharedSpaces.singleOrNull()?.id == vault.id }
        fixtureEvent("walletDevnetVaultSpend", "Verified ${payment.id} and ${released.id}")
    }

    @Test
    fun stemVaultCoSignersAndTimeLocksConfirmOnStem() {
        val profile = connect(requireBridge = false)
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val recipient = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        val recipientAddress = recipient.getString("stem")
        val original = compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        val ledger = Ledgers(profile, owner)
        fun take(screen: String) = captureArtworkFixture("stem-space100-$screen")
        fun waitEnabled(text: String) = compose.waitUntil(30_000) {
            compose.onAllNodes(hasText(text) and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        fun review() = compose.runOnUiThread { checkNotNull(model.spaceReview) }
        fun create(name: String, unlock: Long = 0): SharedSpace {
            tab("spaces")
            click("Create space")
            click("Stem")
            if (unlock == 0L) take("network")
            compose.onNodeWithTag(if (unlock == 0L) "space-type-vault" else "space-type-timelock").performClick()
            fill("Name", name)
            if (unlock == 0L) {
                click("Add signer", scroll = true)
                fill("Signer 2 Stem address", recipientAddress)
            } else fill("Unlock time in UTC", java.time.Instant.ofEpochSecond(unlock).toString())
            click("Create space")
            await("Stem vault saved") { !it.busy && it.sharedSpaces.any { space -> space.name == name } }
            val space = compose.runOnUiThread { model.sharedSpaces.single { it.name == name } }
            assertEquals(RecipientChain.STEM, space.chain)
            assertEquals(unlock, space.unlockAt)
            waitEnabled("Fund vault")
            return space
        }
        fun fund(space: SharedSpace, amount: Long): String {
            waitEnabled("Fund vault")
            click("Fund vault")
            compose.onNodeWithTag("wallet-field:Stem recipient").assertTextContains(space.address)
            fill("Amount in CKB", amount.toString())
            fill("Fee in CKB", FEE)
            click("Review transaction")
            val id = sign(Action.STEM, space.address, expectedAmount = (amount * 100_000_000).toString())
            receipt(id, "Stem vault funds certified") { it.certified != null }
            backFromTransfer()
            waitEnabled("New proposal")
            return id
        }
        fun draft(title: String, amount: Long): SpaceProposal {
            click("New proposal")
            fill("Proposal title", title)
            fill("Stem recipient", recipientAddress)
            fill("Amount in CKB", amount.toString())
            fill("Fee in CKB", FEE)
            click("Review proposal")
            await("Stem vault proposal reviewed") { !it.busy && it.spaceReview?.title == title }
            val proposal = review()
            assertEquals(recipientAddress, proposal.summary.getString("recipient"))
            assertEquals((amount * 100_000_000).toString(), proposal.summary.getString("amount"))
            compose.onNodeWithText("$amount CKB").assertIsDisplayed()
            if (proposal.space.unlockAt == 0L) take("review")
            click("Save proposal")
            await("Stem proposal saved") { !it.busy && it.sharedProposals.any { stored -> stored.id == proposal.id } }
            return proposal
        }
        fun approve(count: Int): SpaceProposal {
            click("Approve proposal")
            await("collected $count Stem approvals") { !it.busy && it.spaceReview?.approvals == count }
            return review()
        }
        fun importMotion(proposal: SpaceProposal, count: Int) {
            tab("spaces")
            click("Import space or approvals", scroll = true)
            fill("Space or proposal JSON", proposal.packet)
            click("Review import")
            await("Stem proposal imported for review") { !it.busy && it.spaceImport?.proposal?.approvals == count }
            click("Save imported proposal")
            await("Stem proposal stored in this wallet") { !it.busy && it.spaceImport == null }
            compose.onNodeWithTag("space-proposal-${proposal.id}").performScrollTo().performClick()
            await("open the imported Stem proposal") { !it.busy && it.spaceReview?.id == proposal.id }
        }
        fun submit(proposal: SpaceProposal): Receipt {
            click("Broadcast transaction")
            val confirmed = receipt(proposal.txId, "Stem vault payment certified") { it.certified != null }
            assertEquals(Action.STEM_SPACE_PAYMENT, confirmed.action)
            assertEquals(proposal.id, confirmed.spaceProposal)
            assertEquals(recipientAddress, confirmed.recipient)
            milestone("Certified")
            return confirmed
        }

        val space = create("Studio reserve")
        assertEquals(setOf(owner.getString("stem"), recipientAddress), space.members.toSet())
        click("Receive")
        compose.onNodeWithText(space.address).performScrollTo().assertIsDisplayed()
        take("receive")
        click("Space", scroll = true)
        val funding = fund(space, 250)
        take("funded")
        val proposal = draft("Pay studio equipment", 125)
        val first = approve(1)
        assertTrue(first.member(owner.getString("stem"))?.getBoolean("approved") == true)
        compose.onNodeWithText("Broadcast transaction").assertDoesNotExist()
        compose.runOnUiThread { model.beginWalletAdd() }
        await("independent cosigner enrollment") { !it.unlocked && !it.busy }
        compose.runOnUiThread { model.create(BENEFICIARY_PHRASE, "Stem vault cosigner", "Stem vault cosigner", "Studio cosigner") }
        await("independent cosigner active") { !it.busy && it.unlocked && it.account?.getString("stem") == recipientAddress }
        val cosignerSlot = compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        importMotion(proposal, 0)
        val second = approve(1)
        assertTrue(second.member(recipientAddress)?.getBoolean("approved") == true)
        assertTrue(second.member(owner.getString("stem"))?.getBoolean("approved") == false)
        compose.runOnUiThread { model.selectWallet(original) }
        await("return to initiating wallet") { !it.unlocked && !it.busy && it.walletLibrary.active == original }
        compose.runOnUiThread { model.unlock(TEST_PASSWORD) }
        await("initiating wallet unlocked") { !it.busy && it.unlocked && it.account?.getString("stem") == owner.getString("stem") }
        importMotion(second, 2)
        compose.onNodeWithText("125 CKB").assertIsDisplayed()
        take("approvals")
        val paid = submit(proposal)
        take("receipt")
        assertEquals("12499000000", ledger.spaceBalance(space).capacity)
        backFromTransfer()
        click("Back", scroll = true)
        compose.navigateUp("Spaces", scroll = true)

        if (profile.has("capped_token") && profile.has("collectible")) {
            fun signAsset(action: Action, address: String): Receipt {
                await("${action.caption} reviewed") { !it.busy && it.plan?.action == action }
                val carried = compose.runOnUiThread { checkNotNull(model.plan).review.getString("amount") }
                val id = sign(action, address, expectedAmount = carried)
                val confirmed = receipt(id, "${action.caption} certified") { it.certified != null }
                backFromTransfer()
                return confirmed
            }
            compose.runOnUiThread {
                model.reviewCapped(CappedForm(CappedOperation.CREATE, "100", FEE, definition =
                    JSONObject().put("name", "Studio Credits").put("symbol", "STUDIO").put("decimals", 2)
                        .put("cap", "150").put("uri", "")))
            }
            val tokenId = checkNotNull(signAsset(Action.STEM_TOKEN_CREATE, owner.getString("stem")).token).id
            compose.runOnUiThread {
                model.reviewCollectible(CollectibleForm(CollectibleOperation.CREATE, null, FEE, "", true,
                    JSONObject().put("name", "Northern Light").put("description", "A limited studio print")
                        .put("artwork_link", "https://studio.example/northern-light.png").put("related_link", "")
                        .put("properties", org.json.JSONArray()), null))
            }
            val collectible = JSONObject(checkNotNull(signAsset(Action.STEM_COLLECTIBLE_CREATE, owner.getString("stem")).collectible))
            val collectibleId = collectible.getString("id")

            fun openVault() {
                tab("spaces")
                compose.onNodeWithTag("shared-space-${space.id}").performScrollTo().performClick()
                waitEnabled("Fund with assets")
            }
            fun funding(id: String, action: Action, amount: String? = null): Receipt {
                openVault()
                click("Fund with assets", scroll = true)
                waitEnabled("Choose asset")
                click("Choose asset")
                compose.onNodeWithTag("space-pick-$id").performScrollTo().performClick()
                if (amount != null) fill("Amount in STUDIO", amount)
                fill("Fee in CKB", FEE)
                click("Review transfer")
                val result = signAsset(action, space.address)
                compose.navigateUp("Spaces", scroll = true)
                return result
            }
            funding(tokenId, Action.STEM_TOKEN_SEND, "75.25")
            val fundedTitle = funding(collectibleId, Action.STEM_COLLECTIBLE_SEND)
            val held = ledger.spaceBalance(space).assets.associateBy { it.id }
            assertEquals("75.25", held.getValue(tokenId).available)
            assertEquals(PaymentAssetKind.COLLECTIBLE, held.getValue(collectibleId).kind)

            fun switch(slot: String, address: String, password: String) {
                compose.runOnUiThread { model.selectWallet(slot) }
                await("wallet switch") { !it.unlocked && !it.busy && it.walletLibrary.active == slot }
                compose.runOnUiThread { model.unlock(password) }
                await("signer unlocked") { it.unlocked && !it.busy && it.account?.getString("stem") == address }
            }
            fun payout(id: String, title: String, label: String, amount: String? = null): Receipt {
                openVault()
                compose.onNodeWithTag("space-asset-$id").performScrollTo().assertIsDisplayed()
                take("assets")
                click("New proposal")
                fill("Proposal title", title)
                fill("Stem recipient", recipientAddress)
                waitEnabled("Choose asset · CKB")
                click("Choose asset · CKB", scroll = true)
                compose.onNodeWithTag("space-pick-$id").performScrollTo().performClick()
                if (amount != null) fill("Amount in STUDIO", amount)
                fill("Fee in CKB", FEE)
                click("Review proposal")
                await("asset proposal reviewed") { !it.busy && it.spaceReview?.title == title }
                val asset = review().summary.getJSONObject("asset")
                assertEquals(id, asset.getString("id"))
                compose.onNodeWithText(label).assertIsDisplayed()
                take(if (amount == null) "collectible-review" else "token-review")
                click("Save proposal")
                val firstApproval = approve(1)
                switch(cosignerSlot, recipientAddress, "Stem vault cosigner")
                importMotion(firstApproval, 1)
                val approved = approve(2)
                switch(original, owner.getString("stem"), TEST_PASSWORD)
                importMotion(approved, 2)
                val paidAsset = submit(approved)
                assertEquals(id, JSONObject(checkNotNull(paidAsset.spaceAsset)).getString("id"))
                take(if (amount == null) "collectible-receipt" else "token-receipt")
                backFromTransfer()
                click("Back", scroll = true)
                compose.navigateUp("Spaces", scroll = true)
                return paidAsset
            }
            val tokenPayment = payout(tokenId, "Pay studio credits", "25.5 STUDIO", "25.5")
            assertEquals("4975", JSONObject(checkNotNull(tokenPayment.spaceAsset)).getString("change"))
            assertEquals("49.75", ledger.spaceBalance(space).assets.single { it.id == tokenId }.available)
            val titlePayment = payout(collectibleId, "Transfer the studio print", "Northern Light")
            assertEquals(fundedTitle.amount, titlePayment.amount)
            assertTrue(ledger.spaceBalance(space).assets.none { it.id == collectibleId })
            val recipientLedger = Ledgers(profile, recipient)
            assertEquals("2550", recipientLedger.cappedTokens().single { it.id == tokenId }.balance)
            val received = recipientLedger.collectibles().single { it.id == collectibleId }
            assertTrue(received.held && !received.controls)
            assertEquals(collectible.getString("state_hash"), received.stateHash)
            fixtureEvent("walletDevnetTransactions", "STEM vault token payment ${tokenPayment.id}\nSTEM vault collectible payment ${titlePayment.id}")
        }

        val unlock = java.time.Instant.now().epochSecond + 80
        val timed = create("Scheduled release", unlock)
        fund(timed, 200)
        draft("Release at the scheduled time", 100)
        val ready = approve(1)
        compose.onNodeWithText("Broadcast transaction").assertIsNotEnabled()
        take("locked")
        click("Back", scroll = true)
        compose.navigateUp("Spaces", scroll = true)
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("Approval inbox") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        click("Approval inbox", scroll = true)
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasText("Waiting for unlock")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Ready to broadcast").assertDoesNotExist()
        take("inbox-locked")
        compose.onNodeWithTag("space-proposal-${ready.id}").performScrollTo().performClick()
        compose.onNodeWithText("Broadcast transaction").assertIsNotEnabled()
        val pending = NativeWallet.json("space_finalize", JSONObject().put("profile", profile).put("packet", JSONObject(ready.packet)))
        val stem = profile.getJSONObject("stem")
        assertTrue(ledger.spaceBalance(timed).networkTime < unlock)
        val rejection = runCatching {
            NativeWallet.json("stem_submit", JSONObject().put("host", stem.getString("host")).put("port", stem.getInt("port"))
                .put("transaction", pending.getString("transaction")))
        }.exceptionOrNull()
        assertTrue(rejection?.message, rejection?.message?.contains("immature", ignoreCase = true) == true)
        var pollAfter = 0L
        compose.waitUntil(conditionDescription = "Stem committed clock passes the time lock", timeoutMillis = 140_000) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now < pollAfter) false else {
                pollAfter = now + 750
                runCatching { ledger.spaceBalance(timed).networkTime >= unlock }.getOrDefault(false)
            }
        }
        waitEnabled("Broadcast transaction")
        click("Back", scroll = true)
        compose.onNodeWithText("Ready to broadcast").assertIsDisplayed()
        take("inbox-ready")
        compose.onNodeWithTag("space-proposal-${ready.id}").performScrollTo().performClick()
        val released = submit(ready)
        assertEquals("9999000000", ledger.spaceBalance(timed).capacity)
        assertEquals("22500000000", Ledgers(profile, recipient).stemBalance().shannons)
        fixtureEvent("walletDevnetTransactions", "STEM vault payment ${paid.id}\nSTEM time lock payment ${released.id}")

        val genesis = stem.getString("genesis")
        fun reference(id: String, height: Long? = null) = VaultSpendReference(genesis, id, RecipientChain.STEM, height)
        val certifiedHeight = checkNotNull(released.certified)
        val evidence = ledger.discoverVaultSpend(reference(released.id, certifiedHeight))
        assertEquals(timed.id, evidence.spaces.single().id)
        assertEquals(unlock, evidence.spaces.single().unlockAt)
        assertTrue(runCatching { ledger.discoverVaultSpend(reference(released.id, certifiedHeight - 1)) }.isFailure)
        assertTrue(runCatching { ledger.discoverVaultSpend(reference(funding)) }.isFailure)
        assertTrue(runCatching { ledger.discoverVaultSpend(reference(paid.id).copy(genesis = testHash("ff"))) }.isFailure)

        compose.runOnUiThread { model.beginWalletAdd() }
        await("Stem observer enrollment") { !it.unlocked && !it.busy }
        val observer = "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong"
        val observerPassword = "Stem vault discovery fixture"
        compose.runOnUiThread { model.create(observer, observerPassword, observerPassword, "Vault observer") }
        await("fresh Stem observer wallet") { it.unlocked && !it.busy && it.sharedSpaces.isEmpty() }
        tab("spaces")
        click("Import space or approvals", scroll = true)
        click("Find a vault from a transaction")
        click("Stem")
        fill("Stem transaction ID", paid.id)
        take("discover-en")
        click("Review import")
        await("Stem archive proof reviewed") { !it.busy && it.spaceImport?.spend?.reference?.txId == paid.id }
        val preview = compose.runOnUiThread { checkNotNull(model.spaceImport) }
        assertEquals(space.id, preview.space.id)
        assertEquals(space.address, preview.space.address)
        assertEquals(space.members, preview.space.members)
        assertEquals(2, preview.space.threshold)
        val link = SpaceInvitationLink.encode(checkNotNull(preview.spend).reference.encode())
        assertEquals(reference(paid.id, paid.certified), VaultSpendReference.read(JSONObject(SpaceInvitationLink.document(link))))
        assertTrue(compose.runOnUiThread { model.sharedSpaces.isEmpty() })
        take("discover-review-en")
        val previousLocale = AppCompatDelegate.getApplicationLocales()
        try {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans")) }
            compose.onNodeWithText("已核验的金库交易").assertIsDisplayed()
            compose.onNodeWithText("Stem 已认证区块高度").performScrollTo().assertIsDisplayed()
            take("discover-review-zh")
            click("保存共享空间")
        } finally {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(previousLocale) }
        }
        await("only the verified Stem vault was saved") { !it.busy && it.sharedSpaces.singleOrNull()?.id == space.id }
        fixtureEvent("walletDevnetVaultSpend", "Verified ${paid.id} and ${released.id}")
    }

    @Test
    fun weightedCommunityVotesAndTreasuryExecuteOnStem() {
        val picker = TestDocumentPicker()
        val profile = connect(requireBridge = false, picker = picker)
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val voter = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        val ownerAddress = owner.getString("stem")
        val voterAddress = voter.getString("stem")
        val ownerSlot = compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        val voterPassword = "Independent community voter"
        val name = "Print Studio Collective"
        val title = "Fund the neighborhood print lab"
        val transactions = mutableListOf<String>()

        fun take(screen: String) = captureArtworkFixture("governance100-$screen")
        fun waitEnabled(label: String) = compose.waitUntil(timeout) {
            compose.onAllNodes(hasText(label) and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        fun waitTag(tag: String) = compose.waitUntil(timeout) {
            compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1
        }
        fun transfer(action: Action, address: String): Receipt {
            await("${action.caption} reviewed") { !it.busy && it.plan?.action == action }
            val amount = compose.runOnUiThread { checkNotNull(model.plan).review.getString("amount") }
            val id = sign(action, address, expectedAmount = amount)
            val confirmed = receipt(id, "${action.caption} certified") { it.certified != null }
            backFromTransfer()
            return confirmed
        }
        fun submit(operation: GovernanceOperation, marker: String, capture: String? = null, certifiedCapture: String? = null): Receipt {
            await("${operation.label} reviewed") { !it.busy && it.plan?.action == Action.STEM_GOVERNANCE }
            val review = compose.runOnUiThread { checkNotNull(model.plan).review }
            assertEquals(operation.wire, review.getString("operation"))
            if (capture != null) take(capture)
            val id = review.getString("id")
            click("Sign and submit")
            val certified = receipt(id, "${operation.label} certified") { it.certified != null && model.selectedReceipt == id }
            val stored = JSONObject(checkNotNull(certified.governance))
            assertEquals(operation.wire, stored.getString("operation"))
            assertEquals(review.getString("community_id"), stored.getJSONObject("community").getString("id"))
            transactions += "Stem governance $marker $id"
            fixtureEvent("walletGovernanceStep", transactions.last())
            milestone("Certified")
            if (certifiedCapture != null) take(certifiedCapture)
            backFromTransfer()
            return certified
        }
        fun switch(slot: String, password: String, address: String) {
            compose.runOnUiThread { model.selectWallet(slot) }
            await("community wallet switched") { !it.busy && !it.unlocked && it.walletLibrary.active == slot }
            compose.runOnUiThread { model.unlock(password) }
            await("community wallet unlocked") { !it.busy && it.unlocked && it.account?.getString("stem") == address }
        }
        fun openProposal(number: Long) {
            val tag = "governance-proposal-$number"
            waitTag(tag)
            compose.onNodeWithTag(tag).performScrollTo().performClick()
        }
        fun expectAgendaAction(label: String) {
            val action = hasText(label, substring = true) and hasAnyAncestor(hasTestTag("governance-next-action"))
            compose.waitUntil(conditionDescription = label, timeoutMillis = timeout) {
                compose.onAllNodes(action).fetchSemanticsNodes().size == 1
            }
            compose.onNode(action).assertIsDisplayed()
        }

        compose.runOnUiThread {
            model.reviewCapped(CappedForm(CappedOperation.CREATE, "200", FEE, definition = JSONObject()
                .put("name", "Studio Credits").put("symbol", "STUDIO").put("decimals", 2).put("cap", "200").put("uri", "")))
        }
        val token = checkNotNull(transfer(Action.STEM_TOKEN_CREATE, ownerAddress).token).id
        compose.runOnUiThread { model.review(Action.STEM, voterAddress, "180", FEE) }
        transfer(Action.STEM, voterAddress)
        compose.runOnUiThread { model.reviewCapped(CappedForm(CappedOperation.SEND, "80", FEE, token, voterAddress)) }
        transfer(Action.STEM_TOKEN_SEND, voterAddress)

        compose.runOnUiThread { model.beginWalletAdd() }
        await("independent community wallet enrollment") { !it.unlocked && !it.busy }
        compose.runOnUiThread { model.create(BENEFICIARY_PHRASE, voterPassword, voterPassword, "Independent voter") }
        await("independent voting wallet") { !it.busy && it.unlocked && it.account?.getString("stem") == voterAddress }
        val voterSlot = compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        switch(ownerSlot, TEST_PASSWORD, ownerAddress)

        tab("spaces")
        click("Create space")
        click("Stem")
        waitTag("space-type-governance")
        take("space-type")
        compose.onNodeWithTag("space-type-governance").performScrollTo().performClick()
        fill("Community name", name)
        fill("Purpose", "Support shared equipment and local printmaking.")
        click("Token", scroll = true)
        waitEnabled("Choose voting token")
        click("Choose voting token", scroll = true)
        compose.onNodeWithTag("governance-asset-$token").performClick()
        fill("Quorum in STUDIO", "100")
        fill("Minimum proposal weight in STUDIO", "60")
        fill("Support percent", "60")
        fill("Voting minutes", "1")
        fill("Fee in CKB", FEE)
        waitEnabled("Review community")
        click("Review community")
        val creation = submit(GovernanceOperation.CREATE, "created", "community-review")
        val community = GovernanceCommunity.read(JSONObject(checkNotNull(creation.governance)).getJSONObject("community"))
        assertEquals(name, community.name)
        val ownerLedger = Ledgers(profile, owner)
        val voterLedger = Ledgers(profile, voter)
        val treasury = ownerLedger.governance(community.reference).treasuryAddress
        waitEnabled("Fund treasury")
        click("Copy invitation link", scroll = true)
        val invitation = compose.runOnUiThread {
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java).primaryClip)
                .getItemAt(0).text.toString()
        }
        assertEquals(community.reference.toString(), SpaceInvitationLink.document(invitation))
        click("Fund treasury", scroll = true)
        fill("Amount in CKB", "150")
        fill("Fee in CKB", FEE)
        click("Review transaction")
        transfer(Action.STEM, treasury)
        waitEnabled("Fund with assets")
        click("Fund with assets", scroll = true)
        waitEnabled("Choose asset")
        click("Choose asset")
        compose.onNodeWithTag("space-pick-$token").performScrollTo().performClick()
        fill("Amount in STUDIO", "50")
        fill("Fee in CKB", FEE)
        click("Review transfer")
        transfer(Action.STEM_TOKEN_SEND, treasury)
        waitEnabled("New proposal")
        val funded = ownerLedger.governance(community.reference)
        assertEquals("15000000000", funded.treasuryCapacity)
        assertEquals("5000", funded.treasury.single { it.type == token }.amount)
        click("Treasury assets", scroll = true)
        take("treasury")
        click("New proposal")
        click("Payment")
        fill("Proposal title", title)
        fill("Details", "Buy new screens and ink for the community print lab.")
        click("Treasury asset · CKB", scroll = true)
        compose.onNodeWithTag("governance-asset-$token").performClick()
        fill("Stem recipient", voterAddress)
        fill("Payment amount in STUDIO", "30")
        fill("Voting weight in STUDIO", "60")
        fill("Fee in CKB", FEE)
        click("Review proposal")
        val opened = submit(GovernanceOperation.PROPOSE, "proposal", "proposal-review")
        assertEquals("6000", JSONObject(checkNotNull(opened.governance)).getString("weight"))
        val before = ownerLedger.governance(community.reference).proposals.single()
        assertEquals(listOf("6000", "0", "0"), before.totals)

        switch(voterSlot, voterPassword, voterAddress)
        tab("spaces")
        click("Join community", scroll = true)
        val referenceFile = File(instrumentation.targetContext.cacheDir, "fixture-community.json")
        try {
            referenceFile.writeText(community.reference.toString())
            picker.result = Uri.fromFile(referenceFile)
            click("Choose community file", scroll = true)
            waitEnabled("Review community")
            compose.onNodeWithTag("wallet-field:Community reference JSON").assertTextContains(community.reference.toString())
            assertEquals(1, picker.launches)
            take("join")
        } finally { referenceFile.delete() }
        click("Review community")
        await("independent file review uses a certified State Cell") {
            !it.busy && it.communityImport?.community?.id == community.id && it.governanceCommunities.isEmpty()
        }
        val checked = compose.runOnUiThread { checkNotNull(model.communityImport) }
        assertEquals(treasury, checked.treasuryAddress)
        assertTrue(checked.certifiedHeight >= checkNotNull(creation.certified))
        assertEquals("10000", checked.charter.getJSONObject("rules").getString("quorum"))
        compose.navigateUp("Spaces", scroll = true)

        compose.runOnUiThread {
            model.lock()
            val activity = compose.activity
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(invitation)).addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage(activity.packageName))
        }
        await("invitation is queued behind the lock screen") { !it.unlocked && it.pendingSpaceLink == invitation && it.communityImport == null }
        compose.onNodeWithText("Unlock to review a space invitation.").assertIsDisplayed()
        compose.onNodeWithText(name).assertDoesNotExist()
        take("invitation-locked")
        compose.runOnUiThread { model.unlock(voterPassword) }
        await("signing wallet unlocked while retaining invitation") { !it.busy && it.unlocked && it.pendingSpaceLink == invitation }
        click("Review invitation")
        await("community link opened before membership was saved") {
            !it.busy && it.communityImport?.community?.id == community.id && it.governanceCommunities.isEmpty()
        }
        assertEquals(treasury, compose.runOnUiThread { model.communityImport?.treasuryAddress })
        compose.onNodeWithText("Certified Stem block").assertIsDisplayed()
        take("invitation-community-en")
        val language = AppCompatDelegate.getApplicationLocales()
        fun openAfterLanguageChange(banner: String, confirm: String) {
            val headers = hasText(banner) and hasClickAction()
            val action = hasText(confirm) and hasClickAction() and isEnabled()
            compose.waitUntil(10_000) {
                compose.onAllNodes(headers or action).fetchSemanticsNodes().size == 1
            }
            if (compose.onAllNodes(headers).fetchSemanticsNodes().isNotEmpty()) click(banner)
            compose.waitUntil(10_000) { compose.onAllNodes(action).fetchSemanticsNodes().size == 1 }
        }
        try {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans")) }
            compose.activityRule.scenario.recreate()
            openAfterLanguageChange("审查邀请", "加入社区")
            compose.onNodeWithText("Stem 已认证区块高度").assertIsDisplayed()
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            take("invitation-community-zh")
        } finally {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(language) }
        }
        openAfterLanguageChange("Review invitation", "Join community")
        click("Join community")
        await("saved the independently joined community") {
            !it.busy && it.governanceCommunities.any { item -> item.id == community.id } && it.pendingSpaceLink == null
        }
        if (InstrumentationRegistry.getArguments().getString("stemGovernanceInvitations") == "true") {
            fixtureEvent("walletDevnetTransactions", "STEM governance invitation ${community.id}")
            return
        }
        expectAgendaAction("Cast vote")
        compose.onNode(hasText("Voting closes", substring = true) and hasAnyAncestor(hasTestTag("governance-next-action")))
            .assertIsDisplayed()
        take("agenda-vote")
        openProposal(1)
        click("Against", scroll = true)
        fill("Voting weight in STUDIO", "40")
        fill("Fee in CKB", FEE)
        click("Review vote")
        val cast = submit(GovernanceOperation.VOTE, "vote", "vote-review")
        assertEquals("against", JSONObject(checkNotNull(cast.governance)).getString("choice"))
        val tally = voterLedger.governance(community.reference).proposals.single()
        assertEquals(listOf("6000", "4000", "0"), tally.totals)
        assertTrue(tally.passed)
        expectAgendaAction("Return voting assets")
        take("agenda-release")
        openProposal(1)
        compose.onNodeWithText("Vote totals").performScrollTo().assertIsDisplayed()
        take("vote-tally")
        waitEnabled("Review return voting assets")
        fill("Fee in CKB", FEE)
        click("Review return voting assets")
        submit(GovernanceOperation.RELEASE, "released", "release-review")

        expectAgendaAction("Execute proposal")
        take("agenda-execute")
        openProposal(1)
        waitEnabled("Review execute proposal")
        fill("Fee in CKB", FEE)
        click("Review execute proposal")
        submit(GovernanceOperation.EXECUTE, "executed", "execute-review", "certified-payment")
        assertEquals("2000", voterLedger.governance(community.reference).treasury.single { it.type == token }.amount)
        assertEquals("11000", voterLedger.cappedTokens().single { it.id == token }.balance)
        openProposal(1)
        compose.onNodeWithText("Executed").performScrollTo().assertIsDisplayed()
        take("executed")

        switch(ownerSlot, TEST_PASSWORD, ownerAddress)
        tab("spaces")
        waitTag("governance-community-${community.id}")
        compose.onNodeWithTag("governance-community-${community.id}").performScrollTo().performClick()
        openProposal(1)
        waitEnabled("Review return voting assets")
        fill("Fee in CKB", FEE)
        click("Review return voting assets")
        submit(GovernanceOperation.RELEASE, "proposer-released")
        assertEquals("7000", ownerLedger.cappedTokens().single { it.id == token }.balance)

        switch(voterSlot, voterPassword, voterAddress)
        tab("spaces")
        waitTag("governance-community-${community.id}")
        compose.onNodeWithTag("governance-community-${community.id}").performScrollTo().performClick()
        openProposal(1)
        waitEnabled("Review return proposal deposit")
        fill("Fee in CKB", FEE)
        click("Review return proposal deposit")
        submit(GovernanceOperation.ARCHIVE, "archived")
        assertTrue(voterLedger.governance(community.reference).proposals.isEmpty())

        waitEnabled("New proposal")
        click("New proposal")
        click("Rules")
        fill("Proposal title", "Raise the support threshold")
        fill("Details", "Require support from 65 percent of votes cast.")
        fill("Support percent", "65")
        fill("Voting weight in STUDIO", "100")
        fill("Fee in CKB", FEE)
        waitEnabled("Review proposal")
        click("Review proposal")
        submit(GovernanceOperation.PROPOSE, "rules-proposal", "rules-review")
        openProposal(2)
        waitEnabled("Review return voting assets")
        fill("Fee in CKB", FEE)
        click("Review return voting assets")
        submit(GovernanceOperation.RELEASE, "rules-released")
        openProposal(2)
        waitEnabled("Review execute proposal")
        fill("Fee in CKB", FEE)
        click("Review execute proposal")
        submit(GovernanceOperation.EXECUTE, "rules", certifiedCapture = "certified-rules")
        val updated = voterLedger.governance(community.reference)
        assertEquals(6500, updated.charter.getJSONObject("rules").getInt("support_bps"))
        assertEquals(6000, updated.proposals.single().rules.getInt("support_bps"))
        fixtureEvent("walletDevnetTransactions", transactions.joinToString("\n"))
    }

    @Test
    fun governanceLocksTheChosenCollectiblesAndRefundsTheirExactTypes() {
        val profile = connect(requireBridge = false)
        assumeTrue(profile.optJSONObject("collectible") != null)
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val voter = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", 1), TEST_PHRASE.toByteArray())
        val ownerLedger = Ledgers(profile, owner)
        val voterLedger = Ledgers(profile, voter)

        fun submit(action: Action, operation: GovernanceOperation? = null, selected: NativeCollectible? = null): Receipt {
            await("${action.caption} reviewed") { !it.busy && it.plan?.action == action }
            val review = compose.runOnUiThread { checkNotNull(model.plan).review }
            val id = review.getString("id")
            val facts = review.optJSONObject("action_review")
            if (operation != null) assertEquals(operation.wire, facts?.getString("operation"))
            if (selected != null) {
                assertEquals(JSONArray(listOf(selected.id)).toString(), facts?.getJSONArray("voting_collectibles").toString())
                val row = compose.onNodeWithTag("governance-reviewed-collectible-${selected.id}")
                row.performScrollTo().assertIsDisplayed()
            }
            click("Sign and submit")
            var recoveries = 0
            await("${action.caption} certified", allowError = true) { wallet ->
                if (wallet.busy) return@await false
                val saved = wallet.receipt(id)
                check(saved?.rejected == null) { "${action.caption} rejected: ${saved?.rejected}" }
                if (saved?.certified != null && wallet.selectedReceipt == id) {
                    wallet.dismissError()
                    return@await true
                }
                wallet.error?.let { error ->
                    check("Connection reset by peer" in error && recoveries < 2) { "${action.caption} failed: $error" }
                    recoveries++
                    if (saved != null) wallet.retry(id) else wallet.confirm()
                }
                false
            }
            val committed = compose.runOnUiThread { checkNotNull(model.receipt(id)) }
            if (selected != null) {
                val saved = JSONObject(checkNotNull(committed.governance))
                assertEquals(selected.id, saved.getJSONArray("voting_collectibles").getString(0))
                assertEquals(selected.name, saved.getJSONObject("voting_collectible_labels").getString(selected.id))
                compose.onNodeWithTag("governance-reviewed-collectible-${selected.id}").performScrollTo().assertIsDisplayed()
            }
            fixtureEvent("walletCollectibleBallotStage", "${operation?.wire ?: action.name} $id")
            backFromTransfer()
            return committed
        }
        fun create(name: String): NativeCollectible {
            val definition = JSONObject().put("name", name).put("description", "").put("properties", JSONArray())
                .put("artwork_link", "").put("related_link", "")
            compose.runOnUiThread { model.reviewCollectible(CollectibleForm(CollectibleOperation.CREATE, null, FEE, "", false, definition, null)) }
            val item = submit(Action.STEM_COLLECTIBLE_CREATE)
            return NativeCollectible.read(JSONObject(checkNotNull(item.collectible)))
        }
        fun waitTag(tag: String) = compose.waitUntil(timeout) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
        fun choose(tag: String) {
            waitTag(tag)
            compose.onNodeWithTag(tag).performScrollTo().performClick()
        }
        fun snap(label: String) {
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            captureArtworkFixture("collectible-ballot100-$label")
        }

        val ownerTitles = listOf(create("Aster Print"), create("Birch Print")).sortedBy { it.id }
        val voterTitles = listOf(create("Cedar Print"), create("Dune Print")).sortedBy { it.id }
        val chosenByOwner = ownerTitles.last()
        val chosenByVoter = voterTitles.last()
        compose.runOnUiThread { model.addAccount("Ballot holder") }
        await("second account is available") { !it.busy && it.accounts.entries.size == 2 }
        compose.runOnUiThread { model.selectAccount(0) }
        await("returned to the proposer") { !it.busy && it.accounts.selectedIndex == 0 }

        tab("spaces")
        click("Create space")
        click("Stem")
        choose("space-type-governance")
        fill("Community name", "Print Ballot Studio")
        click("Collectibles", scroll = true)
        for (artwork in ownerTitles + voterTitles) choose("governance-eligible-collectible-${artwork.id}")
        fill("Quorum in collectibles", "2")
        fill("Minimum proposal weight in collectibles", "1")
        fill("Voting minutes", "1")
        fill("Fee in CKB", FEE)
        click("Review community")
        val created = submit(Action.STEM_GOVERNANCE, GovernanceOperation.CREATE)
        val community = GovernanceCommunity.read(JSONObject(checkNotNull(created.governance)).getJSONObject("community"))
        compose.runOnUiThread { model.review(Action.STEM, voter.getString("stem"), "100", FEE) }
        submit(Action.STEM)
        for (artwork in voterTitles) {
            compose.runOnUiThread {
                model.reviewCollectible(CollectibleForm(CollectibleOperation.SEND, artwork, FEE, voter.getString("stem"), false, null, null))
            }
            submit(Action.STEM_COLLECTIBLE_SEND)
        }

        compose.waitUntil(timeout) {
            compose.onAllNodes(hasText("New proposal") and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        click("New proposal")
        fill("Proposal title", "Support the community print studio")
        fill("Details", "Record approval for the next neighborhood workshop.")
        compose.onNode(hasText("Review proposal") and hasClickAction()).assertIsNotEnabled()
        choose("governance-vote-collectible-${chosenByOwner.id}")
        compose.onNodeWithTag("governance-vote-collectible-${ownerTitles.first().id}").assertIsDisplayed()
        snap("proposal-selection")
        click("Review proposal")
        await("selected proposal ballot reviewed") { !it.busy && it.plan?.action == Action.STEM_GOVERNANCE }
        click("Edit transaction", scroll = true)
        waitTag("governance-vote-collectible-${chosenByOwner.id}")
        compose.onNode(hasText("Review proposal") and hasClickAction()).assertIsEnabled()
        click("Review proposal")
        await("selected proposal preview reopened") { !it.busy && it.plan?.action == Action.STEM_GOVERNANCE }
        compose.onNodeWithTag("governance-reviewed-collectible-${chosenByOwner.id}").performScrollTo()
        snap("proposal-review")
        submit(Action.STEM_GOVERNANCE, GovernanceOperation.PROPOSE, chosenByOwner)
        assertEquals(setOf(ownerTitles.first().id), ownerLedger.collectibles().filter(NativeCollectible::held).map { it.id }.toSet())

        compose.navigateUp("Spaces", scroll = true)
        compose.runOnUiThread { model.selectAccount(1) }
        await("vote from second account") { !it.busy && it.accounts.selectedIndex == 1 }
        tab("spaces")
        choose("governance-community-${community.id}")
        choose("governance-proposal-1")
        compose.onNode(hasText("Review vote") and hasClickAction()).assertIsNotEnabled()
        choose("governance-vote-collectible-${chosenByVoter.id}")
        snap("vote-selection")
        click("Review vote")
        submit(Action.STEM_GOVERNANCE, GovernanceOperation.VOTE, chosenByVoter)
        assertEquals(setOf(voterTitles.first().id), voterLedger.collectibles().filter(NativeCollectible::held).map { it.id }.toSet())
        choose("governance-proposal-1")
        compose.waitUntil(timeout) {
            compose.onAllNodes(hasText("Review return voting assets") and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        click("Review return voting assets")
        await("exact refund reviewed") { !it.busy && it.plan?.action == Action.STEM_GOVERNANCE }
        compose.onNodeWithTag("governance-reviewed-collectible-${chosenByVoter.id}").performScrollTo()
        snap("refund-review")
        submit(Action.STEM_GOVERNANCE, GovernanceOperation.RELEASE, chosenByVoter)
        assertEquals(voterTitles.map { it.id }.toSet(), voterLedger.collectibles().filter(NativeCollectible::held).map { it.id }.toSet())
        fixtureEvent("walletDevnetTransactions", "Collectible ballot selected, certified and refunded ${chosenByVoter.id}")
    }

    @Test
    fun stemCouncilDecisionsAndTreasuryMigrationAreCertified() {
        val profile = connect(requireBridge = false)
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val ownerAddress = owner.getString("stem")
        val cosigner = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray()).getString("stem")
        val voterPhrase = "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong"
        val voter = NativeWallet.json("account", profile, voterPhrase.toByteArray()).getString("stem")
        val voterPassword = "Independent Stem voter"
        val cosignerPassword = "Independent Stem signer"
        val ownerSlot = compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        val ledger = Ledgers(profile, owner)
        val name = "Studio council"
        val initialCapacity = 40_000_000_000L
        val feeCapacity = 1_000_000L

        fun review() = compose.runOnUiThread { checkNotNull(model.spaceReview) }
        fun waitEnabled(label: String) = compose.waitUntil(timeout) {
            compose.onAllNodes(hasText(label) and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        fun take(screen: String) = captureArtworkFixture("stem-council100-$screen")
        fun save(proposal: SpaceProposal) {
            click("Save proposal")
            await("Stem council proposal saved") { !it.busy && it.sharedProposals.any { stored -> stored.id == proposal.id } }
        }
        fun approve(count: Int): SpaceProposal {
            click("Approve proposal")
            await("Stem council collected $count approvals") { !it.busy && it.spaceReview?.approvals == count }
            return review()
        }
        fun importMotion(proposal: SpaceProposal, approvals: Int) {
            tab("spaces")
            click("Import space or approvals", scroll = true)
            fill("Space or proposal JSON", proposal.packet)
            click("Review import")
            await("packet with $approvals approvals reviewed") { !it.busy && it.spaceImport?.proposal?.approvals == approvals }
            click("Save imported proposal")
            await("council packet imported") { !it.busy && it.spaceImport == null }
            compose.onNodeWithTag("space-proposal-${proposal.id}").performScrollTo().performClick()
            await("council motion opened") { !it.busy && it.spaceReview?.id == proposal.id }
        }
        fun enroll(phrase: String, password: String, displayName: String, address: String): String {
            compose.runOnUiThread { model.beginWalletAdd() }
            await("independent Stem council wallet enrollment") { !it.unlocked && !it.busy }
            compose.runOnUiThread { model.create(phrase, password, password, displayName) }
            await("independent Stem signer active") { !it.busy && it.unlocked && it.account?.getString("stem") == address }
            return compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        }
        fun switch(slot: String, password: String) {
            compose.runOnUiThread { model.selectWallet(slot) }
            await("Stem wallet switched") { !it.busy && !it.unlocked && it.walletLibrary.active == slot }
            compose.runOnUiThread { model.unlock(password) }
            await("Stem wallet unlocked") { !it.busy && it.unlocked }
        }
        fun transfer(action: Action, address: String): Receipt {
            await("${action.caption} reviewed") { !it.busy && it.plan?.action == action }
            val amount = compose.runOnUiThread { checkNotNull(model.plan).review.getString("amount") }
            val id = sign(action, address, expectedAmount = amount)
            val confirmed = receipt(id, "${action.caption} certified") { it.certified != null }
            backFromTransfer()
            return confirmed
        }
        fun submit(proposal: SpaceProposal): Receipt {
            click("Broadcast transaction")
            val confirmed = receipt(proposal.txId, "Stem council motion certified") { it.certified != null }
            assertEquals(Action.STEM_SPACE_PAYMENT, confirmed.action)
            assertEquals(proposal.id, confirmed.spaceProposal)
            assertEquals(proposal.title, JSONObject(checkNotNull(confirmed.spaceMotion)).getString("title"))
            milestone("Certified")
            backFromTransfer()
            return confirmed
        }

        compose.runOnUiThread {
            model.reviewCapped(CappedForm(CappedOperation.CREATE, "100", FEE, definition =
                JSONObject().put("name", "Studio Credits").put("symbol", "STUDIO").put("decimals", 2)
                    .put("cap", "150").put("uri", "")))
        }
        val token = checkNotNull(transfer(Action.STEM_TOKEN_CREATE, ownerAddress).token).id
        compose.runOnUiThread {
            model.reviewCollectible(CollectibleForm(CollectibleOperation.CREATE, null, FEE, "", true,
                JSONObject().put("name", "Northern Light").put("description", "A limited studio print")
                    .put("artwork_link", "https://studio.example/northern-light.png").put("related_link", "")
                    .put("properties", JSONArray()), null))
        }
        val title = JSONObject(checkNotNull(transfer(Action.STEM_COLLECTIBLE_CREATE, ownerAddress).collectible))
        val collectible = title.getString("id")

        tab("spaces")
        click("Create space")
        click("Stem")
        take("type")
        compose.onNodeWithTag("space-type-council").performClick()
        fill("Name", name)
        listOf(voter, cosigner).forEachIndexed { index, address ->
            click("Add signer", scroll = true)
            fill("Signer ${index + 2} Stem address", address)
        }
        click("Create space")
        await("Stem council saved") { !it.busy && it.sharedSpaces.any { saved -> saved.council && saved.name == name } }
        val space = compose.runOnUiThread { model.sharedSpaces.single { it.name == name } }
        assertEquals(RecipientChain.STEM, space.chain)
        assertEquals(2, space.threshold)
        fun openCouncil() {
            tab("spaces")
            compose.onNodeWithTag("shared-space-${space.id}").performScrollTo().performClick()
        }
        waitEnabled("Fund vault")
        click("Fund vault")
        fill("Amount in CKB", "400")
        fill("Fee in CKB", FEE)
        click("Review transaction")
        assertEquals(initialCapacity.toString(), transfer(Action.STEM, space.address).amount)

        fun fundAsset(id: String, action: Action, amount: String? = null) {
            waitEnabled("Fund with assets")
            click("Fund with assets", scroll = true)
            waitEnabled("Choose asset")
            click("Choose asset")
            compose.onNodeWithTag("space-pick-$id").performScrollTo().performClick()
            if (amount != null) fill("Amount in STUDIO", amount)
            fill("Fee in CKB", FEE)
            click("Review transfer")
            transfer(action, space.address)
        }
        fundAsset(token, Action.STEM_TOKEN_SEND, "75.25")
        fundAsset(collectible, Action.STEM_COLLECTIBLE_SEND)
        val originalHoldings = ledger.spaceBalance(space).assets
        assertEquals("75.25", originalHoldings.single { it.id == token }.available)
        assertEquals(PaymentAssetKind.COLLECTIBLE, originalHoldings.single { it.id == collectible }.kind)
        compose.waitUntil(timeout) {
            listOf(token, collectible).all { compose.onAllNodes(hasTestTag("space-asset-$it")).fetchSemanticsNodes().size == 1 }
        }
        compose.onNodeWithTag("space-asset-$collectible").performScrollTo().assertIsDisplayed()
        take("treasury")

        val decisionTitle = "Approve the studio budget"
        val decisionDetails = "Record approval of the studio budget for the coming year."
        click("New proposal")
        click("Resolution")
        fill("Proposal title", decisionTitle)
        fill("Details", decisionDetails)
        fill("Fee in CKB", FEE)
        click("Review proposal")
        await("Stem resolution reviewed") { !it.busy && it.spaceReview?.title == decisionTitle }
        val unsigned = review()
        assertEquals((initialCapacity - feeCapacity).toString(), unsigned.motion?.getString("plain_capacity"))
        assertEquals(decisionDetails, unsigned.motion?.getString("details"))
        assertEquals(space.address, unsigned.summary.getString("recipient"))
        take("resolution")
        save(unsigned)
        val first = approve(1)

        val voterSlot = enroll(voterPhrase, voterPassword, "Studio voter", voter)
        importMotion(first, 1)
        click("Against", scroll = true)
        click("Record against")
        await("dissent recorded without an approval") {
            !it.busy && it.spaceReview?.member(voter)?.optString("ballot") == "against"
        }
        val opposed = review()
        assertEquals(1, opposed.approvals)
        assertTrue(!opposed.ready)
        compose.onNodeWithText("Broadcast transaction").assertDoesNotExist()
        take("ballot")

        val cosignerSlot = enroll(BENEFICIARY_PHRASE, cosignerPassword, "Studio cosigner", cosigner)
        importMotion(opposed, 1)
        val ready = approve(2)
        assertEquals("against", ready.member(voter)?.getString("ballot"))
        val decision = submit(ready)
        click("Check on-chain result", scroll = true)
        await("the submitted resolution has a certificate") { !it.busy && it.councilResult(unsigned)?.tx == decision.id }
        assertEquals(originalHoldings.map { it.id }.toSet(), ledger.spaceBalance(space).assets.map { it.id }.toSet())

        switch(ownerSlot, TEST_PASSWORD)
        openCouncil()
        waitEnabled("Propose rule change")
        click("Propose rule change", scroll = true)
        val successorTitle = "Appoint the studio treasurer"
        fill("Proposal title", successorTitle)
        fill("Details", "Transfer the complete vault to the treasurer under the new rules.")
        space.members.indices.reversed().filter { space.members[it] != cosigner }.forEach { index ->
            click("Remove signer ${index + 1}", scroll = true)
        }
        fill("Approvals required", "1")
        fill("Fee in CKB", FEE)
        click("Review rule change")
        await("Stem successor reviewed") { !it.busy && it.spaceReview?.title == successorTitle }
        val draft = review()
        val motion = checkNotNull(draft.motion)
        val successor = SharedSpace.read(motion.getJSONObject("successor"))
        assertNotEquals(space.address, successor.address)
        assertEquals(listOf(cosigner), successor.members)
        assertEquals(1, successor.threshold)
        assertEquals(2, draft.summary.getInt("threshold"))
        assertEquals((initialCapacity - 2 * feeCapacity).toString(), motion.getString("plain_capacity"))
        val moving = motion.getJSONArray("assets").objects().associateBy { it.getString("id") }
        assertEquals("7525", moving.getValue(token).getString("amount"))
        assertEquals("Northern Light", moving.getValue(collectible).getString("label"))
        take("rule-change")
        save(draft)
        val signed = approve(1)
        compose.onNodeWithText("Broadcast transaction").assertDoesNotExist()
        switch(cosignerSlot, cosignerPassword)
        importMotion(signed, 1)
        val changed = submit(approve(2))

        switch(voterSlot, voterPassword)
        importMotion(draft, 0)
        click("Check on-chain result", scroll = true)
        await("an independent wallet verified the exact rotation") {
            !it.busy && it.councilSuccessor(space) == successor && it.councilResult(draft)?.tx == changed.id
        }
        val chainResult = compose.onNodeWithText("On-chain decision")
        chainResult.performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("2 of 2 approvals verified").assertIsDisplayed()
        take("verified")
        click("Open updated council")
        val holding = compose.onNodeWithTag("space-asset-$token")
        compose.waitUntil(timeout) { compose.onAllNodes(hasTestTag("space-asset-$token")).fetchSemanticsNodes().size == 1 }
        holding.performScrollTo().assertIsDisplayed()
        take("successor")
        assertEquals("0", ledger.spaceBalance(space).capacity)
        assertTrue(ledger.spaceBalance(space).assets.isEmpty())
        val after = ledger.spaceBalance(successor)
        assertEquals((initialCapacity - 2 * feeCapacity).toString(), after.capacity)
        assertEquals("75.25", after.assets.single { it.id == token }.available)
        assertEquals(PaymentAssetKind.COLLECTIBLE, after.assets.single { it.id == collectible }.kind)

        switch(cosignerSlot, cosignerPassword)
        openCouncil()
        compose.onNodeWithTag("space-proposal-${draft.id}").performScrollTo().performClick()
        await("signed rotation reopened") { !it.busy && it.spaceReview?.id == draft.id }
        click("Check on-chain result", scroll = true)
        await("the updated council is available to its signer") { !it.busy && it.councilSuccessor(space) == successor }
        click("Open updated council")
        waitEnabled("New proposal")
        click("New proposal")
        click("Resolution")
        val nextTitle = "Confirm the new council"
        fill("Proposal title", nextTitle)
        fill("Details", "Record the first resolution under the new approval threshold.")
        fill("Fee in CKB", FEE)
        click("Review proposal")
        await("the updated council can prepare a resolution") { !it.busy && it.spaceReview?.title == nextTitle }
        val next = review()
        assertEquals(successor.id, next.space.id)
        assertTrue(runCatching {
            NativeWallet.json("space_approve", JSONObject().put("profile", profile).put("packet", JSONObject(next.packet)),
                TEST_PHRASE.toByteArray())
        }.isFailure)
        save(next)
        assertTrue(approve(1).ready)
        val nextDecision = submit(next)
        fixtureEvent("walletDevnetTransactions", "STEM council resolution ${decision.id}\nSTEM council rules ${changed.id}\n" +
            "Updated Stem council resolution ${nextDecision.id}")
    }

    @Test
    fun councilDecisionsAndRuleChangesRequireCurrentSigners() {
        val profile = connect()
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val votePhrase = "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong"
        val voter = NativeWallet.json("account", profile, votePhrase.toByteArray()).getString("ckb")
        val cosigner = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray()).getString("ckb")
        val ownerSlot = compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        val token = compose.runOnUiThread { model.tokens.singleOrNull() }
        val spore = compose.runOnUiThread { model.spores.singleOrNull() }
        check((token == null) != (spore == null))
        val id = token?.id ?: checkNotNull(spore).id
        val label = token?.symbol ?: checkNotNull(spore).label
        val kind = if (token != null) "token" else "spore"
        val name = "Studio council"
        val title = "Approve the spring exhibition"
        val notes = "Open the spring exhibition in May. Keep the treasury for production."
        val policyTitle = "Update the signing committee"
        val cosignerPassword = "Independent council signer"
        val initialFunding = if (token != null) 500L else 400L
        val initialCapacity = initialFunding * 100_000_000
        val feeCapacity = 1_000_000

        fun waitEnabled(text: String) = compose.waitUntil(timeout) {
            compose.onAllNodes(hasText(text) and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        fun take(screen: String) = captureArtworkFixture("council100-$kind-$screen")
        fun review() = compose.runOnUiThread { checkNotNull(model.spaceReview) }
        fun save() {
            val proposal = review()
            click("Save proposal")
            await("council proposal saved") { !it.busy && it.sharedProposals.any { stored -> stored.id == proposal.id } }
        }
        fun approve(count: Int): SpaceProposal {
            click("Approve proposal")
            await("council collected $count approvals") { !it.busy && it.spaceReview?.approvals == count }
            return review()
        }
        fun open(proposal: SpaceProposal) {
            compose.onNodeWithTag("space-proposal-${proposal.id}").performScrollTo().performClick()
            await("reviewed council proposal opened") { !it.busy && it.spaceReview?.id == proposal.id }
        }
        fun importMotion(proposal: SpaceProposal, count: Int) {
            tab("spaces")
            click("Import space or approvals", scroll = true)
            fill("Space or proposal JSON", proposal.packet)
            click("Review import")
            await("reviewed $count incoming approvals") { !it.busy && it.spaceImport?.proposal?.approvals == count }
            click("Save imported proposal")
            await("council proposal imported") { !it.busy && it.spaceImport == null }
            open(proposal)
        }
        fun enroll(phrase: String, password: String, walletName: String, address: String): String {
            compose.runOnUiThread { model.beginWalletAdd() }
            await("independent council wallet enrollment") { !it.unlocked && !it.busy }
            compose.runOnUiThread { model.create(phrase, password, password, walletName) }
            await("independent council signer active") { !it.busy && it.unlocked && it.account?.getString("ckb") == address }
            return compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        }
        fun switch(slot: String, password: String) {
            compose.runOnUiThread { model.selectWallet(slot) }
            await("council wallet switched") { !it.busy && !it.unlocked && it.walletLibrary.active == slot }
            compose.runOnUiThread { model.unlock(password) }
            await("council wallet unlocked") { !it.busy && it.unlocked }
        }
        fun submit(proposal: SpaceProposal): Receipt {
            click("Broadcast transaction")
            val result = receipt(proposal.txId, "council motion confirmed") { it.ckbConfirmed }
            assertEquals(proposal.id, result.spaceProposal)
            assertEquals(proposal.title, JSONObject(checkNotNull(result.spaceMotion)).getString("title"))
            backFromTransfer()
            return result
        }

        tab("spaces")
        click("Create space")
        take("types")
        compose.onNodeWithTag("space-type-council").performClick()
        fill("Name", name)
        for ((index, address) in listOf(voter, cosigner).withIndex()) {
            click("Add signer", scroll = true)
            fill("Signer ${index + 2} CKB address", address)
        }
        click("Create space")
        await("council saved") { !it.busy && it.sharedSpaces.any { saved -> saved.council && saved.name == name } }
        val space = compose.runOnUiThread { model.sharedSpaces.single { it.name == name } }
        assertEquals(2, space.threshold)
        waitEnabled("Fund vault")
        click("Fund vault")
        fill("Amount in CKB", initialFunding.toString())
        fill("Fee in CKB", FEE)
        click("Review transaction")
        val capacityFunding = sign(Action.CKB, space.address, expectedAmount = initialCapacity.toString())
        receipt(capacityFunding, "council funded with capacity") { it.ckbConfirmed }
        backFromTransfer()
        waitEnabled("Fund with assets")
        click("Fund with assets", scroll = true)
        click("Add asset", scroll = true)
        compose.waitUntil(timeout) { compose.onAllNodes(hasTestTag("payment-asset-$id")).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("payment-asset-$id").performClick()
        if (token != null) fill("Amount in $label", "250")
        fill("Fee in CKB", FEE)
        click("Review transaction")
        await("funding with typed asset reviewed") { !it.busy && it.plan?.action == Action.CKB_BATCH }
        val assetFunding = compose.runOnUiThread { checkNotNull(model.plan).review.getString("id") }
        click("Sign and submit")
        receipt(assetFunding, "council funded with asset") { it.ckbConfirmed }
        backFromTransfer()

        waitEnabled("New proposal")
        click("New proposal")
        click("Resolution")
        fill("Proposal title", title)
        fill("Details", notes)
        fill("Fee in CKB", FEE)
        click("Review proposal")
        await("decision reviewed") { !it.busy && it.spaceReview?.title == title }
        val unsigned = review()
        assertEquals((initialCapacity - feeCapacity).toString(), unsigned.motion?.getString("plain_capacity"))
        assertEquals(notes, unsigned.motion?.getString("details"))
        assertEquals(space.address, unsigned.summary.getString("recipient"))
        take("resolution")
        save()
        val first = approve(1)

        enroll(votePhrase, "Independent council voter", "Council voter", voter)
        importMotion(first, 1)
        click("Against", scroll = true)
        click("Record against")
        await("member voted against without authorizing a spend") {
            !it.busy && it.spaceReview?.member(voter)?.optString("ballot") == "against"
        }
        val opposed = review()
        assertEquals(1, opposed.approvals)
        assertTrue(!opposed.ready)
        compose.onNodeWithText("Broadcast transaction").assertDoesNotExist()
        take("ballot")

        val cosignerSlot = enroll(BENEFICIARY_PHRASE, cosignerPassword, "Council cosigner", cosigner)
        importMotion(opposed, 1)
        val ready = approve(2)
        assertEquals("against", ready.member(voter)?.getString("ballot"))
        switch(ownerSlot, TEST_PASSWORD)
        importMotion(ready, 2)
        val decision = submit(ready)
        click("Check on-chain result", scroll = true)
        await("chain proof for the exact resolution") { !it.busy && it.councilResult(unsigned) != null }
        click("Back", scroll = true)

        waitEnabled("Propose rule change")
        click("Propose rule change", scroll = true)
        fill("Proposal title", policyTitle)
        fill("Details", "Move the vault to the remaining studio signer.")
        space.members.indices.reversed().filter { space.members[it] != cosigner }.forEach { index ->
            click("Remove signer ${index + 1}", scroll = true)
        }
        fill("Approvals required", "1")
        fill("Fee in CKB", FEE)
        click("Review rule change")
        await("rule change reviewed") { !it.busy && it.spaceReview?.title == policyTitle }
        val draft = review()
        val motion = checkNotNull(draft.motion)
        val successor = SharedSpace.read(motion.getJSONObject("successor"))
        assertNotEquals(space.address, successor.address)
        assertEquals(listOf(cosigner), successor.members)
        assertEquals(1, successor.threshold)
        assertEquals((initialCapacity - 2 * feeCapacity).toString(), motion.getString("plain_capacity"))
        assertEquals(id, motion.getJSONArray("assets").getJSONObject(0).getString("id"))
        assertEquals(if (token != null) "250" else label, motion.getJSONArray("assets").getJSONObject(0).getString(
            if (token != null) "amount" else "label"))
        assertEquals(2, draft.summary.getInt("threshold"))
        take("rule-change")
        save()
        val ownerApproval = approve(1)
        compose.onNodeWithText("Broadcast transaction").assertDoesNotExist()

        switch(cosignerSlot, cosignerPassword)
        importMotion(ownerApproval, 1)
        val rotation = approve(2)
        val changed = submit(rotation)
        switch(ownerSlot, TEST_PASSWORD)
        tab("spaces")
        compose.onNodeWithTag("shared-space-${space.id}").performScrollTo().performClick()
        open(ownerApproval)
        click("Check on-chain result", scroll = true)
        await("the other wallet verified the rotation from the mined witness") {
            !it.busy && it.councilSuccessor(space) == successor && it.councilResult(draft)?.tx == changed.id
        }
        take("verified")
        click("Open updated council")
        val holdings = compose.onNodeWithTag("space-asset-$id")
        compose.waitUntil(timeout) { compose.onAllNodes(hasTestTag("space-asset-$id")).fetchSemanticsNodes().size == 1 }
        holdings.performScrollTo().assertIsDisplayed()
        take("successor")
        val ledger = Ledgers(profile, owner)
        assertEquals("0", ledger.spaceBalance(space).capacity)
        assertTrue(ledger.spaceBalance(space).assets.isEmpty())
        assertEquals((initialCapacity - 2 * feeCapacity).toString(), ledger.spaceBalance(successor).capacity)
        assertEquals(id, ledger.spaceBalance(successor).assets.single().id)
        val stored = WalletFiles(instrumentation.targetContext).spaces()
        assertEquals(successor.id, stored.councilResults.single { it.proposal == draft.id }.successor)

        switch(cosignerSlot, cosignerPassword)
        tab("spaces")
        compose.onNodeWithTag("shared-space-${space.id}").performScrollTo().performClick()
        open(rotation)
        click("Check on-chain result", scroll = true)
        await("new council available to its signer") { !it.busy && it.councilSuccessor(space) == successor }
        click("Open updated council")
        waitEnabled("New proposal")
        click("New proposal")
        click("Resolution")
        val nextDecisionTitle = "Confirm the new committee"
        fill("Proposal title", nextDecisionTitle)
        fill("Details", "The updated council records its first decision.")
        fill("Fee in CKB", FEE)
        click("Review proposal")
        await("the successor can prepare a new decision") { !it.busy && it.spaceReview?.title == nextDecisionTitle }
        val nextDraft = review()
        assertEquals(successor.id, nextDraft.space.id)
        assertTrue(runCatching {
            NativeWallet.json("space_approve", JSONObject().put("profile", profile).put("packet", JSONObject(nextDraft.packet)),
                TEST_PHRASE.toByteArray())
        }.isFailure)
        save()
        val newApproval = approve(1)
        assertTrue(newApproval.ready)
        val nextDecision = submit(newApproval)
        fixtureEvent("walletDevnetTransactions",
            "Council funding $capacityFunding\nAsset funding $assetFunding\nCouncil resolution ${decision.id}\nCouncil rules ${changed.id}\n" +
                "Updated council resolution ${nextDecision.id}")
    }

    @Test
    fun sharedTreasuryReceivesAndPaysAssetsWithIndependentApprovals() = exerciseAssetTreasury(RecipientChain.CKB)

    @Test
    fun stemTreasuryReceivesAndPaysBridgeAssetsWithIndependentApprovals() = exerciseAssetTreasury(RecipientChain.STEM)

    private fun exerciseAssetTreasury(chain: RecipientChain) {
        val profile = connect()
        val onStem = chain == RecipientChain.STEM
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val cosigner = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        val recipient = cosigner.getString(chain.profileKey)
        val original = compose.runOnUiThread { checkNotNull(model.walletLibrary.active) }
        val token = compose.runOnUiThread { model.tokens.singleOrNull() }
        val spore = compose.runOnUiThread { model.spores.singleOrNull() }
        check((token == null) != (spore == null))
        val id = token?.id ?: checkNotNull(spore).id
        val label = token?.symbol ?: checkNotNull(spore).label
        val kind = if (token != null) "token" else "spore"
        val treasury = "Studio treasury"
        val title = if (token != null) "Pay the studio team" else "Send the studio collectible"
        fun waitEnabled(label: String) = compose.waitUntil(timeout) {
            compose.onAllNodes(hasText(label) and hasClickAction() and isEnabled()).fetchSemanticsNodes().size == 1
        }
        fun take(screen: String) = captureArtworkFixture("${if (onStem) "stem-" else ""}treasury100-$kind-$screen")
        fun importProposal(proposal: SpaceProposal, count: Int) {
            tab("spaces")
            click("Import space or approvals", scroll = true)
            fill("Space or proposal JSON", proposal.packet)
            click("Review import")
            await("portable proposal has $count approvals") { !it.busy && it.spaceImport?.proposal?.approvals == count }
            click("Save imported proposal")
            await("proposal was imported into the other wallet") { !it.busy && it.spaceImport == null }
            compose.onNodeWithTag("space-proposal-${proposal.id}").performScrollTo().performClick()
            await("open the reviewed asset proposal") { !it.busy && it.spaceReview?.id == proposal.id }
        }
        fun approve(count: Int): SpaceProposal {
            click("Approve proposal")
            await("collect approval $count") { !it.busy && it.spaceReview?.approvals == count }
            return compose.runOnUiThread { checkNotNull(model.spaceReview) }
        }

        var mappedIdentity: SporeIdentity? = null
        if (onStem) {
            check(profile.has("shared_vault"))
            val ownStem = owner.getString("stem")
            if (token != null) {
                compose.runOnUiThread { model.review(Action.DEPOSIT, ownStem, AMOUNT, FEE, assetId = token.id, tokenAmount = "900") }
                val deposit = sign(Action.DEPOSIT, ownStem, token, "900", "300")
                receipt(deposit, "xUDT minted on Stem") { it.certified != null && it.settled }
            } else {
                val route = checkNotNull(spore)
                compose.runOnUiThread { model.review(Action.SPORE_DEPOSIT, ownStem, "0", "0.001", sporeId = route.id) }
                val deposit = sign(Action.SPORE_DEPOSIT, ownStem, expectedAmount = "0")
                val held = receipt(deposit, "Spore custody on CKB") { it.ckbConfirmed && it.messageId != null }
                val identity = SporeIdentity.read(JSONObject(checkNotNull(held.spore)))
                backFromTransfer()
                val votes = hostFile("stem-space-assets", deposit)
                val carried = maxOf(100, 80 + (identity.contentSize + 99) / 100)
                compose.runOnUiThread {
                    model.review(Action.SPORE_IMPORT, ownStem, carried.toString(), "0.001", payload = votes, sporeId = route.id)
                }
                val imported = sign(Action.SPORE_IMPORT, ownStem,
                    expectedAmount = (carried * 100_000_000L).toString(), spore = identity)
                receipt(imported, "mapped Spore minted on Stem") { it.certified != null && it.settled }
                mappedIdentity = identity
            }
            backFromTransfer()
        }

        tab("spaces")
        click("Create space")
        if (onStem) click("Stem")
        compose.onNodeWithTag("space-type-vault").performClick()
        fill("Name", treasury)
        click("Add signer", scroll = true)
        fill("Signer 2 ${chain.name} address", recipient)
        click("Create space")
        await("space saved") { !it.busy && it.sharedSpaces.any { space -> space.name == treasury } }
        val space = compose.runOnUiThread { model.sharedSpaces.single { it.name == treasury } }
        waitEnabled("Fund vault")
        click("Fund vault")
        fill("Amount in CKB", "400")
        fill("Fee in CKB", FEE)
        click("Review transaction")
        val feeFunding = sign(chain.payment, space.address, expectedAmount = "40000000000")
        receipt(feeFunding, "vault fee funding confirmed") { if (onStem) it.certified != null else it.ckbConfirmed }
        backFromTransfer()

        waitEnabled("Fund with assets")
        click("Fund with assets", scroll = true)
        if (onStem) {
            waitEnabled("Choose asset")
            click("Choose asset")
            compose.onNodeWithTag("space-pick-$id").performScrollTo().performClick()
        } else {
            click("Add asset", scroll = true)
            val walletAsset = compose.onNodeWithTag("payment-asset-$id")
            compose.waitUntil(timeout) { compose.onAllNodes(hasTestTag("payment-asset-$id")).fetchSemanticsNodes().size == 1 }
            walletAsset.performClick()
        }
        if (token != null) fill("Amount in $label", "250")
        take("funding")
        fill("Fee in CKB", FEE)
        click(if (onStem) "Review transfer" else "Review transaction")
        await("exact asset funding review") { !it.busy && it.plan?.action == chain.batchPayment }
        val funding = compose.runOnUiThread { checkNotNull(model.plan) }
        assertEquals(space.address, funding.review.getJSONObject("batch").getJSONArray("recipients").getJSONObject(0).getString("recipient"))
        val assetFunding = funding.review.getString("id")
        click("Sign and submit")
        receipt(assetFunding, "the asset is committed to the vault") { if (onStem) it.certified != null else it.ckbConfirmed }
        backFromTransfer()

        val holdings = compose.onNodeWithTag("space-asset-$id")
        compose.waitUntil(timeout) { compose.onAllNodes(hasTestTag("space-asset-$id")).fetchSemanticsNodes().size == 1 }
        holdings.performScrollTo().assertIsDisplayed()
        compose.onNode(hasText(if (token != null) "250" else "1 Spore") and hasAnyAncestor(hasTestTag("space-asset-$id")),
            useUnmergedTree = true).assertIsDisplayed()
        take("holdings")
        click("New proposal")
        fill("Proposal title", title)
        fill("${chain.name} recipient", recipient)
        waitEnabled("Choose asset · CKB")
        click("Choose asset · CKB", scroll = true)
        compose.onNodeWithTag("space-pick-$id").performClick()
        if (token != null) fill("Amount in $label", "125")
        fill("Fee in CKB", FEE)
        click("Review proposal")
        await("asset proposal reviewed") { !it.busy && it.spaceReview?.title == title }
        val unsigned = compose.runOnUiThread { checkNotNull(model.spaceReview) }
        val exact = unsigned.summary.getJSONObject("asset")
        assertEquals(kind, exact.getString("kind"))
        assertEquals(id, exact.getString(if (token != null) "id" else "note_id"))
        if (token != null) {
            assertEquals("125", exact.getString("amount"))
            assertEquals("125", exact.getString("change"))
        }
        take("review")
        click("Save proposal")
        await("saved for independent approvals") { !it.busy && it.sharedProposals.any { saved -> saved.id == unsigned.id } }
        val first = approve(1)
        assertTrue(first.member(owner.getString(chain.profileKey))?.getBoolean("approved") == true)
        compose.onNodeWithText("Broadcast transaction").assertDoesNotExist()

        compose.runOnUiThread { model.beginWalletAdd() }
        await("independent signer enrollment") { !it.unlocked && !it.busy }
        compose.runOnUiThread { model.create(BENEFICIARY_PHRASE, "Treasury cosigner", "Treasury cosigner", "Treasury cosigner") }
        await("independent signer active") { it.unlocked && !it.busy && it.account?.getString(chain.profileKey) == recipient }
        importProposal(unsigned, 0)
        val second = approve(1)
        assertTrue(second.member(recipient)?.getBoolean("approved") == true)
        assertTrue(second.member(owner.getString(chain.profileKey))?.getBoolean("approved") == false)

        compose.runOnUiThread { model.selectWallet(original) }
        await("original signer selected") { !it.unlocked && !it.busy && it.walletLibrary.active == original }
        compose.runOnUiThread { model.unlock(TEST_PASSWORD) }
        await("original signer unlocked") { it.unlocked && !it.busy && it.account?.getString(chain.profileKey) == owner.getString(chain.profileKey) }
        importProposal(second, 2)
        waitEnabled("Broadcast transaction")
        click("Broadcast transaction")
        val payment = receipt(unsigned.txId, "asset payment confirmed") { if (onStem) it.certified != null else it.ckbConfirmed }
        assertEquals(unsigned.id, payment.spaceProposal)
        assertEquals(recipient, payment.recipient)
        assertEquals(unsigned.summary.getString("amount"), payment.amount)
        if (onStem) {
            val asset = JSONObject(checkNotNull(payment.spaceAsset))
            assertEquals(id, asset.getString("id"))
            val receiver = Ledgers(profile, cosigner)
            if (token != null) {
                val transfer = TokenTransfer.read(asset)
                assertEquals("125", transfer.amount)
                assertEquals("125", transfer.change)
                assertEquals("125", receiver.stemTokenBalance(token).units)
            } else {
                val identity = checkNotNull(mappedIdentity)
                assertEquals(identity, SporeIdentity.read(asset))
                val acquired = checkNotNull(receiver.sporeHolding(checkNotNull(spore)))
                assertTrue(acquired.stemOwned && acquired.escrowed)
                assertEquals(identity, acquired.metadata)
            }
        } else if (token != null) {
            assertEquals("125", payment.token?.amount)
            assertEquals("125", payment.token?.change)
        } else assertEquals(id, SporeIdentity.read(JSONObject(checkNotNull(payment.spore))).id)
        take("receipt")

        val ledgers = Ledgers(profile, owner)
        compose.waitUntil(timeout) {
            runCatching {
                val remaining = ledgers.spaceBalance(space).assets.singleOrNull { it.id == id }
                if (token != null) remaining?.available == "125" else remaining == null
            }.getOrDefault(false)
        }
        fixtureEvent("walletDevnetTransactions", "Space funding $feeFunding\nAsset funding $assetFunding\nAsset payment ${payment.id}")
    }

    @Test
    fun hostedHttpsProfileConfirmsStemPayment() {
        val encoded = InstrumentationRegistry.getArguments().getString("stemHttpsProfile")
        assumeTrue(!encoded.isNullOrBlank())
        val profile = JSONObject(Base64.decode(checkNotNull(encoded), Base64.URL_SAFE).toString(Charsets.UTF_8))
        val stem = profile.getJSONObject("stem")
        assertTrue(stem.getString("https_rpc").startsWith("https://"))
        assertFalse(stem.has("host"))
        assertFalse(stem.has("port"))
        timeout = 90_000L
        model = compose.runOnUiThread { ViewModelProvider(compose.activity)[WalletModel::class.java] }
        restoreAndConnect(profile)
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val beneficiary = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        tab("assets")
        await("HTTPS Stem balance and CKB indexer") {
            it.ckbBalance != null && (it.stemBalance?.shannons?.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO) >=
                20_000_000_000L.toBigInteger()
        }
        balanceAction("stem", "Send")
        fill("Amount in CKB", "100")
        fill("Fee in CKB", FEE)
        fill("Stem recipient", beneficiary.getString("stem"))
        click("Review transaction")
        val payment = sign(Action.STEM, beneficiary.getString("stem"), expectedAmount = "10000000000")
        receipt(payment, "HTTPS Stem payment certified") { it.certified != null }
        val network = NativeWallet.json("stem_query", JSONObject().put("https_rpc", stem.getString("https_rpc"))
            .put("path", "/stem/wallet-network").put("data", "0x").put("height", 0).put("prove", false))
        val rows = NativeWallet.json("stem_wallet_activity", JSONObject().put("profile", profile)
            .put("through", network.getLong("height")).put("limit", 12).put("lock", owner.getString("stem_lock_hash")))
        assertTrue(rows.getJSONArray("entries").length() > 0)
        fixtureEvent("walletDevnetTransactions", "Stem HTTPS $payment")
    }

    @Test
    fun hostedProfileLoadsCkbActivity() {
        val arguments = InstrumentationRegistry.getArguments()
        val encoded = arguments.getString("stemCkbHistoryProfile")
        assumeTrue(!encoded.isNullOrBlank())
        val profile = JSONObject(Base64.decode(checkNotNull(encoded), Base64.URL_SAFE).toString(Charsets.UTF_8))
        timeout = 90_000L
        model = compose.runOnUiThread { ViewModelProvider(compose.activity)[WalletModel::class.java] }
        restoreAndConnect(profile)
        await("CKB and Stem balances loaded") {
            it.ckbBalance != null && it.stemBalance != null && it.ckbStatus == null && it.stemStatus == null
        }
        tab("activity")
        val rows = kotlinx.coroutines.runBlocking {
            model.loadActivity(ActivityChain.CKB, false, null)
        }.rows()
        if (profile.getJSONObject("ckb").has("light_client")) {
            compose.onNodeWithTag("activity-filters-toggle").performClick()
            compose.onNodeWithTag("activity-filter-ckb").performClick()
            compose.onNodeWithTag("activity-filters-toggle").performClick()
            val tags = rows.map { "chain-CKB-${it.effect.id}" }.toSet()
            val verifiedRow = SemanticsMatcher("verified CKB activity row") {
                it.config.getOrElse(SemanticsProperties.TestTag) { "" } in tags
            }
            compose.waitUntil(conditionDescription = "verified CKB timeline rows", timeoutMillis = 30_000) {
                compose.onAllNodes(verifiedRow).fetchSemanticsNodes().isNotEmpty()
            }
            if (arguments.getString("stemCaptureHosted") == "1") {
                compose.runOnUiThread { compose.activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) }
                compose.waitForIdle()
                android.os.SystemClock.sleep(200)
                val device = InstrumentationRegistry.getInstrumentation()
                val image = device.uiAutomation.takeScreenshot()
                java.io.File(device.targetContext.cacheDir, "stemkey-activity.png").outputStream().use {
                    image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
            }
        }
        val interrupted = arguments.getString("stemCkbUnknownHistoryTx")
        if (interrupted == null) {
            assertTrue(rows.any { it.effect.change != null })
        } else {
            assertTrue(rows.any { it.effect.id == interrupted && it.effect.change == null })
            assertTrue(rows.any { it.effect.id != interrupted && it.effect.received != null })
        }
    }

    @Test
    fun dualNetworkPaymentsAndBridgeRoundTripThroughTheAndroidWallet() {
        val arguments = InstrumentationRegistry.getArguments()
        val application = instrumentation.targetContext
        val profile = connect()
        if (compose.runOnUiThread { model.accounts.selectedIndex } != 0) {
            tab("assets")
            openAccounts()
            selectAccount(0)
        }
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val beneficiary = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        assertEquals("0x196f6c1f21f7dbf0df814539b840059facbafc24", owner.getString("args"))
        assertNotEquals(owner.getString("args"), beneficiary.getString("args"))
        assertEquals(owner.getString("args"), compose.runOnUiThread { model.account?.getString("args") })
        val ckb = owner.getString("ckb")
        val stem = owner.getString("stem")
        tab("assets")
        showReceiveAddress("ckb", ckb)
        showReceiveAddress("stem", stem)
        val paymentLink = PaymentRequest.create(profile, RecipientChain.CKB, beneficiary.getString("ckb"), AMOUNT).link()
        openPaymentLinkWhileLocked(paymentLink, beneficiary.getString("ckb"))
        tab("assets")
        await("Funding 2000 CKB on each network. CKB $ckb and Stem $stem") {
            val threshold = 200_000_000_000L.toBigInteger()
            listOf(it.ckbBalance, it.stemBalance).all { balance ->
                (balance?.shannons?.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO) >= threshold
            }
        }

        balanceAction("ckb", "Send")
        fill("Amount in CKB", AMOUNT)
        fill("Fee in CKB", FEE)
        rejectForeignAddress(RecipientChain.CKB, stem)
        compose.runOnUiThread {
            val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("Test payment", paymentLink))
        }
        click("Paste", scroll = true)
        compose.onNodeWithText("Review payment request").assertIsDisplayed()
        click("Replace payment details")
        click("Review transaction")
        await("CKB payment review before editing") { !it.busy && it.plan?.action == Action.CKB }
        click("Edit transaction", scroll = true)
        compose.onNodeWithTag("wallet-field:CKB recipient").assertTextContains(beneficiary.getString("ckb"))
        compose.onNodeWithTag("wallet-field:Amount in CKB").assertTextContains(AMOUNT)
        compose.onNodeWithTag("wallet-field:Fee in CKB").assertTextContains(FEE)
        click("Review transaction")
        val ckbPayment = sign(Action.CKB, beneficiary.getString("ckb"))
        receipt(ckbPayment, "CKB payment confirmation") { it.ckbConfirmed }
        milestone("Submitted")
        milestone("Accepted")
        milestone("CKB confirmed")
        click("Pay again")
        compose.onNodeWithTag("wallet-field:CKB recipient").assertTextContains(beneficiary.getString("ckb"))
        compose.onNodeWithText("Review transaction").assertIsNotEnabled()
        assertTrue(compose.runOnUiThread { model.plan == null })
        click("Back", scroll = true)
        milestone("CKB confirmed")
        assertEquals(ckbPayment, compose.runOnUiThread { model.selectedReceipt })
        backFromTransfer()

        balanceAction("stem", "Send")
        fill("Amount in CKB", AMOUNT)
        fill("Fee in CKB", FEE)
        rejectForeignAddress(RecipientChain.STEM, ckb)
        val stemPaymentLink = PaymentRequest.create(profile, RecipientChain.STEM, beneficiary.getString("stem"), AMOUNT).link()
        fill("Stem recipient", stemPaymentLink)
        click("Review request")
        click("Replace payment details")
        click("Review transaction")
        val stemPayment = sign(Action.STEM, beneficiary.getString("stem"))
        val executed = receipt(stemPayment, "Stem payment certification") { it.certified != null }
        milestone("Submitted")
        milestone("Accepted")
        milestone("Certified", ongoing = true)
        backFromTransfer()
        tab("settings")
        compose.onNodeWithText("Verify a Stem Live Cell").assertDoesNotExist()
        compose.runOnUiThread { model.verifyCell(stemPayment, "0") }
        await("Live Cell verification") { !it.busy && it.proof?.getBoolean("live") == true }
        val live = compose.runOnUiThread { checkNotNull(model.proof) }
        assertEquals(SHANNONS, live.getString("capacity"))
        assertTrue(live.getLong("height") >= checkNotNull(executed.certified))
        compose.runOnUiThread { model.verifyCell(stemPayment, "4294967295") }
        await("Live Cell absence verification") { !it.busy && it.proof?.getBoolean("live") == false }

        tab("bridge")
        val native = bridgeRoundTrip(stem, beneficiary.getString("ckb"))
        val token = if (arguments.getString("stemWalletXudt") == "true") {
            val asset = compose.runOnUiThread { model.tokens.single() }
            assertEquals(0, asset.decimals)
            click("CKB capacity", scroll = true)
            click("${asset.symbol} · ${asset.id.take(10)}…${asset.id.takeLast(6)}")
            tokenBalances(asset, "1200", "0")
            val result = bridgeRoundTrip(stem, ckb, asset)
            tokenBalances(asset, "825", "375")
            watchedTokenBalances(profile, owner, asset)
            result
        } else null

        tab("activity")
        val checkpointed = receipt(stemPayment, "Stem payment covered by a confirmed CKB checkpoint") { it.checkpoint != null }
        val timeline = compose.onNodeWithTag("wallet-activity")
        val indexedPayment = "chain-STEM-$stemPayment"
        val savedPayment = "receipt-$stemPayment"
        val visiblePayment = hasTestTag(indexedPayment) or hasTestTag(savedPayment)
        compose.waitUntil(25_000) { runCatching { timeline.performScrollToNode(visiblePayment) }.isSuccess }
        val openFromIndex = compose.onAllNodesWithTag(indexedPayment).fetchSemanticsNodes().isNotEmpty()
        compose.onNodeWithTag(if (openFromIndex) indexedPayment else savedPayment).performClick()
        if (openFromIndex) click("View wallet receipt", scroll = true)
        assertEquals(ReceiptPhase.CHECKPOINTED, checkpointed.phase)
        assertTrue(checkNotNull(checkpointed.checkpoint) >= checkNotNull(executed.certified))
        milestone("Certified")
        milestone("Checkpointed")

        if (openFromIndex) {
            compose.navigateUp("On-chain activity", scroll = true)
            compose.navigateUp("Activity", scroll = true)
        } else click("Back", scroll = true)
        distinctSigningAccounts(profile, owner, ckbPayment, stemPayment)
        independentWalletRoundTrip(profile, owner)
        if (token != null) {
            val asset = compose.runOnUiThread { model.tokens.single() }
            directTokenTransfers(profile, beneficiary, asset)
            for (chain in RecipientChain.entries) {
                batchPayment(profile, chain, owner, beneficiary, PaymentAsset(PaymentAssetKind.TOKEN, asset.id), asset.symbol)
            }
        }
        capacityFundingControls(profile, owner, beneficiary)

        val stored = WalletFiles(application).receipts().associateBy(Receipt::id)
        for (round in listOfNotNull(native, token)) {
            assertEquals(round.payout, stored[round.withdrawal]?.releaseHash)
            assertEquals(round.withdrawal, stored[round.payout]?.sourceReceipt)
        }
        assertEquals(executed.certified, stored[stemPayment]?.certified)
        assertEquals(checkpointed.checkpoint, stored[stemPayment]?.checkpoint)
        val transactions = mutableListOf("CKB payment $ckbPayment", "Stem payment $stemPayment",
            "Deposit ${native.deposit}", "Withdrawal ${native.withdrawal}", "Payout ${native.payout}")
        token?.let { transactions.addAll(listOf("xUDT deposit ${it.deposit}", "xUDT withdrawal ${it.withdrawal}", "xUDT payout ${it.payout}")) }
        instrumentation.sendStatus(2, Bundle().apply { putString("walletDevnetTransactions", transactions.joinToString("\n")) })
    }

    private fun batchPayment(profile: JSONObject, chain: RecipientChain, owner: JSONObject, beneficiary: JSONObject,
        asset: PaymentAsset, label: String): String {
        val onCkb = chain == RecipientChain.CKB
        val address = beneficiary.getString(chain.profileKey)
        val owned = owner.getString(chain.profileKey)
        val token = asset.kind == PaymentAssetKind.TOKEN
        val recipientField = if (onCkb) "CKB recipient" else "Stem recipient"
        fun field(row: Int, label: String, value: String) {
            compose.onNode(hasTestTag("wallet-field:$label") and hasAnyAncestor(hasTestTag("batch-recipient-$row")))
                .performScrollTo().performTextReplacement(value)
        }
        fun addAsset(row: Int, units: String) {
            val picker = hasTestTag("wallet-payment-asset-picker")
            val add = compose.onNodeWithTag("batch-add-asset-$row")
            val assetTag = "payment-asset-${asset.id}"
            val option = hasTestTag(assetTag) and hasAnyAncestor(picker)
            val refresh = hasText("Refresh assets") and hasClickAction() and hasAnyAncestor(picker)
            try {
                compose.waitUntil(10_000) { runCatching { add.performScrollTo().isDisplayed() }.getOrDefault(false) }
                add.assertIsEnabled().performClick()
                compose.onNodeWithTag("wallet-payment-asset-picker").assertIsDisplayed()
                compose.onNodeWithText("${chain.label} · Recipient $row").assertIsDisplayed()
                for (attempt in 1..3) {
                    compose.waitUntil(conditionDescription = "$label or the reload action for ${chain.label} recipient $row",
                        timeoutMillis = 30_000) {
                        compose.onAllNodes(option or refresh).fetchSemanticsNodes().isNotEmpty()
                    }
                    if (compose.onAllNodes(option).fetchSemanticsNodes().isNotEmpty() || attempt == 3) break
                    compose.onNode(refresh).performSemanticsAction(SemanticsActions.OnClick)
                }
                compose.onNode(option).assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
            } catch (failure: Throwable) {
                captureConsolidation("${chain.profileKey}-recipient-$row-picker-failure")
                throw failure
            }
            compose.onNodeWithTag("wallet-payment-asset-picker").assertDoesNotExist()
            if (token) {
                field(row, "Amount in $label", units)
                compose.onNode(hasTestTag("wallet-field:Amount in $label") and hasAnyAncestor(hasTestTag("batch-recipient-$row")))
                    .performImeAction()
                compose.waitUntil(10_000) {
                    compose.runOnUiThread { compose.activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false }
                }
            }
        }
        tab("assets")
        balanceAction(chain.profileKey, "Send")
        fill(recipientField, address)
        fill("Amount in CKB", "200")
        fill("Fee in CKB", FEE)
        compose.onNodeWithTag("send-add-recipient").performScrollTo().performClick()
        field(2, recipientField, owned)
        addAsset(2, "25")
        if (token) addAsset(1, "12")
        click("Choose Cells", scroll = true)
        compose.waitUntil(30_000) { compose.onAllNodes(hasText("0 of 64 selected")).fetchSemanticsNodes().isNotEmpty() }
        click("Use automatic selection")
        click("Review transaction")
        val review = reviewedPlan(chain.batchPayment)
        val summary = review.getJSONObject("batch")
        val outputs = summary.getJSONArray("recipients").objects()
        assertEquals(listOf(address, owned), outputs.map { it.getString("recipient") })
        assertEquals("20000000000", outputs[0].getString("capacity"))
        val first = outputs[0].getJSONArray("outputs").getJSONObject(0)
        val second = outputs[1].getJSONArray("outputs").getJSONObject(0)
        assertEquals(0, first.getInt("index"))
        assertEquals(1, second.getInt("index"))
        assertEquals(asset.id, second.getString("id"))
        if (token) {
            assertEquals("12", first.getString("amount"))
            assertEquals("25", second.getString("amount"))
        } else assertEquals("capacity", first.getString("kind"))
        click("Edit transaction", scroll = true)
        compose.onNode(hasTestTag("wallet-field:$recipientField") and hasAnyAncestor(hasTestTag("batch-recipient-2")))
            .assertTextContains(owned)
        click("Review transaction")
        assertEquals(summary.toString(), reviewedPlan(chain.batchPayment).getJSONObject("batch").toString())
        val id = sign(chain.batchPayment, address, expectedAmount = review.getString("amount"))
        val confirmed = receipt(id, "confirmed batch payment on ${chain.label}") { if (onCkb) it.ckbConfirmed else it.certified != null }
        assertEquals(summary.toString(), confirmed.batch)
        milestone(if (onCkb) "CKB confirmed" else "Certified", ongoing = !onCkb)
        val ownerLedgers = Ledgers(profile, owner)
        val beneficiaryLedgers = Ledgers(profile, beneficiary)
        val rows = listOf(PaymentRecipient(assets = listOf(asset)))
        val firstKey = outPoint(id, 0).outPointBytes()
        val secondKey = outPoint(id, 1).outPointBytes()
        compose.waitUntil(conditionDescription = "both batch outputs are live on ${chain.label}", timeoutMillis = 30_000) {
            try {
                val recipientCells = if (token) beneficiaryLedgers.batchFundingCells(chain, rows, emptyList())
                    else beneficiaryLedgers.fundingCells(chain, emptyList())
                val senderCells = ownerLedgers.batchFundingCells(chain, rows, emptyList())
                recipientCells.cells.any { it.key == firstKey && it.capacity.toString() == "20000000000" &&
                    (!token || it.asset == "12 $label") } &&
                    senderCells.cells.any { it.key == secondKey && it.asset == if (token) "25 $label" else label }
            } catch (_: CkbIndexMoved) { false }
        }
        assertEquals(summary.toString(), WalletFiles(instrumentation.targetContext).receipts().single { it.id == id }.batch)
        backFromTransfer()
        if (token) {
            val change = summary.getJSONArray("token_change").getJSONObject(0)
            val changeKey = outPoint(id, change.getInt("index").toLong()).outPointBytes()
            val units = change.getString("amount").toBigInteger() + second.getString("amount").toBigInteger()
            consolidateAsset(chain, owner, ownerLedgers, asset, listOf(secondKey, changeKey), "$units $label")
        }
        return id
    }

    private fun consolidateSpore(profile: JSONObject, chain: RecipientChain, owner: JSONObject, route: SporeRoute) {
        val ledgers = Ledgers(profile, owner)
        val recipient = owner.getString(chain.profileKey)
        val field = if (chain == RecipientChain.CKB) "CKB recipient" else "Stem recipient"
        tab("assets")
        balanceAction(chain.profileKey, "Send")
        fill(field, recipient)
        fill("Amount in CKB", "150")
        fill("Fee in CKB", FEE)
        click("Review transaction")
        val plain = sign(chain.payment, recipient, expectedAmount = "15000000000")
        receipt(plain, "Consolidation capacity Cell confirmed") { if (chain == RecipientChain.CKB) it.ckbConfirmed else it.certified != null }
        backFromTransfer()
        val plainKey = outPoint(plain).outPointBytes()
        var typed: FundingCell? = null
        compose.waitUntil(conditionDescription = "Both consolidation inputs are live", timeoutMillis = 30_000) {
            try {
                val cells = ledgers.consolidationCells(chain, emptyList()).cells
                typed = cells.singleOrNull { it.assetKey == "spore:${route.id}" }
                typed != null && cells.any { it.key == plainKey }
            } catch (_: CkbIndexMoved) { false }
        }
        val identity = requireNotNull(ledgers.sporeHolding(route)).metadata
        consolidateAsset(chain, owner, ledgers, PaymentAsset(PaymentAssetKind.SPORE, route.id),
            listOf(plainKey, requireNotNull(typed).key), route.label)
        assertEquals(identity, requireNotNull(ledgers.sporeHolding(route)).metadata)
    }

    private fun consolidateAsset(chain: RecipientChain, owner: JSONObject, ledgers: Ledgers, asset: PaymentAsset,
        inputs: List<String>, label: String) {
        val assetKey = "${asset.kind.name.lowercase()}:${asset.id}"
        val onCkb = chain == RecipientChain.CKB
        val name = "${asset.kind.name.lowercase()}-${chain.profileKey}"
        val cells = ledgers.consolidationCells(chain, emptyList()).cells.filter { it.key in inputs }
        assertEquals(inputs.toSet(), cells.map(FundingCell::key).toSet())
        val capacity = (cells.sumOf(FundingCell::capacity) - 1_000_000.toBigInteger()).toString()
        click("Manage Cells", scroll = true)
        click(chain.label)
        compose.waitUntil(30_000) { compose.onAllNodes(hasText("0 of 64 selected")).fetchSemanticsNodes().isNotEmpty() }
        for (key in inputs) {
            val tag = "funding-cell:$key"
            compose.onNodeWithTag("combine-cell-list").performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).assertIsEnabled().performClick()
        }
        click("Change fee")
        compose.onNodeWithTag("wallet-field:Fee in CKB").performTextReplacement(FEE)
        captureConsolidation("$name-selection")
        click("Review consolidation")
        val review = reviewedPlan(chain.consolidation)
        val summary = review.getJSONObject("consolidation")
        val result = summary.getJSONArray("outputs").getJSONObject(0)
        assertEquals(inputs.toSet(), review.getJSONArray("inputs").objects().map { it.outPointBytes() }.toSet())
        assertEquals(2, summary.getInt("before"))
        assertEquals(1, summary.getInt("after"))
        assertEquals(label, paymentAssetLabel(result))
        assertEquals(capacity, result.getString("capacity"))
        val used = summary.getJSONArray("input_cells").objects()
        assertEquals(inputs.toSet(), used.map { it.getJSONObject("out_point").outPointBytes() }.toSet())
        assertEquals(cells.associate { it.key to it.capacity.toString() },
            used.associate { it.getJSONObject("out_point").outPointBytes() to it.getString("capacity") })
        click("Output Cells", scroll = true)
        compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        captureConsolidation("$name-review")
        val id = sign(chain.consolidation, owner.getString(chain.profileKey), expectedAmount = capacity)
        val confirmed = receipt(id, "Consolidation certified on ${chain.label}") { if (onCkb) it.ckbConfirmed else it.certified != null }
        assertEquals(summary.toString(), confirmed.consolidation)
        val stored = WalletFiles(instrumentation.targetContext).receipts().single { it.id == id }
        assertEquals(summary.toString(), stored.consolidation)
        assertEquals("[]", stored.inputs)
        click("Output Cells", scroll = true)
        compose.onNodeWithText("$id:0").performScrollTo().assertIsDisplayed()
        captureConsolidation("$name-receipt")
        val out = outPoint(id).outPointBytes()
        compose.waitUntil(conditionDescription = "Consolidated asset Cell is live on ${chain.label}", timeoutMillis = 30_000) {
            try {
                val live = ledgers.consolidationCells(chain, emptyList()).cells
                live.none { it.key in inputs } && live.any { it.key == out && it.assetKey == assetKey &&
                    it.asset == label && it.capacity.toString() == capacity }
            } catch (_: CkbIndexMoved) { false }
        }
        instrumentation.sendStatus(2, Bundle().apply { putString("walletConsolidation", "$name $id") })
        backFromTransfer()
        compose.navigateUp("Assets")
    }

    private fun captureConsolidation(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemConsolidationScreens") != "true") return
        captureArtworkFixture("consolidation100-$name")
    }

    private fun captureShowcase(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemShowcaseScreens") == "true") {
            captureArtworkFixture("showcase100-$name")
        }
    }

    private fun <T> withAppJournalWriteBlocked(block: () -> T): T {
        val location = WalletLibraryStore(instrumentation.targetContext).activeLocation().directory
        val blocked = File(location, "wallet-apps-sealed-v1.new")
        check(blocked.mkdir()) { "Acceptance fixture could not block the journal's temporary file" }
        val marker = File(blocked, "fixture")
        try {
            marker.writeText("Blocks AtomicFile's temporary write while preserving its committed base file.")
            return block()
        } finally {
            marker.delete()
            check(blocked.delete()) { "Acceptance fixture could not restore journal writes" }
        }
    }

    private fun captureArtworkFixture(filename: String, showScreen: () -> Unit = {}) {
        val secured = compose.runOnUiThread {
            val window = compose.activity.window
            val secured = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (android.os.Build.VERSION.SDK_INT >= 30) window.insetsController?.hide(WindowInsets.Type.ime())
            secured
        }
        try {
            showScreen()
            compose.waitForIdle()
            Thread.sleep(200)
            val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                File(instrumentation.targetContext.filesDir, "$filename.png").outputStream().use {
                    check(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { screenshot.recycle() }
        } finally {
            if (secured) compose.runOnUiThread { compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
    }

    @Test
    fun fundingControlsThroughRealAndroidPayments() {
        val profile = connect()
        if (compose.runOnUiThread { model.accounts.selectedIndex } != 0) {
            tab("assets")
            openAccounts()
            selectAccount(0)
        }
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val beneficiary = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        tab("assets")
        await("funding balances on CKB and Stem") {
            val minimum = 200_000_000_000L.toBigInteger()
            listOf(it.ckbBalance, it.stemBalance).all { balance ->
                (balance?.shannons?.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO) >= minimum
            }
        }
        val payments = capacityFundingControls(profile, owner, beneficiary)
        fixtureEvent("walletDevnetTransactions", payments.entries.joinToString("\n") { (chain, id) -> "${chain.label} maximum payment $id" })
    }

    private fun capacityFundingControls(profile: JSONObject, owner: JSONObject, beneficiary: JSONObject): Map<RecipientChain, String> {
        await("funding balances for the signing account") { it.ckbBalance != null && it.stemBalance != null }
        val ownerLedgers = Ledgers(profile, owner)
        val beneficiaryLedgers = Ledgers(profile, beneficiary)
        val payments = linkedMapOf<RecipientChain, String>()
        for (chain in RecipientChain.entries) {
            val onCkb = chain == RecipientChain.CKB
            val ownAddress = owner.getString(chain.profileKey)
            val recipient = beneficiary.getString(chain.profileKey)
            val recipientField = if (onCkb) "CKB recipient" else "Stem recipient"
            val combine = if (onCkb) Action.CKB_CONSOLIDATE else Action.STEM_CONSOLIDATE
            val milestone = if (onCkb) "CKB confirmed" else "Certified"
            fun confirmed(receipt: Receipt) = if (onCkb) receipt.ckbConfirmed else receipt.certified != null
            fun key(id: String) = outPoint(id).outPointBytes()
            fun waitForCells(ledgers: Ledgers, present: Set<String>, spent: Set<String>, amount: String) {
                compose.waitUntil(conditionDescription = "${chain.label} live funding Cells", timeoutMillis = 30_000) {
                    val cells = try { ledgers.fundingCells(chain, emptyList()).available }
                    catch (_: CkbIndexMoved) { return@waitUntil false }
                    val actual = cells.associate { it.key to it.capacity.toString() }
                    present.all { actual[it] == amount } && spent.none(actual::containsKey)
                }
            }
            fun reviewedInputs(action: Action): List<String> {
                await("${action.caption} funding review") { !it.busy && it.plan?.action == action }
                return compose.runOnUiThread { checkNotNull(model.plan).review.getJSONArray("inputs").objects().map { it.outPointBytes() } }
            }
            fun selectCell(list: String, key: String) {
                val tag = "funding-cell:$key"
                compose.onNodeWithTag(list).performScrollToNode(hasTestTag(tag))
                if (compose.onAllNodes(hasTestTag(tag) and isOff()).fetchSemanticsNodes().isNotEmpty()) {
                    compose.onNodeWithTag(tag).assertIsEnabled().performClick()
                }
            }
            tab("assets")
            val split = List(2) {
                balanceAction(chain.profileKey, "Send")
                fill(recipientField, ownAddress)
                fill("Amount in CKB", "150")
                fill("Fee in CKB", FEE)
                click("Review transaction")
                val id = sign(chain.payment, ownAddress, expectedAmount = "15000000000")
                receipt(id, "Funding Cell confirmed", ::confirmed)
                backFromTransfer()
                key(id)
            }.toSet()
            assertEquals(2, split.size)
            waitForCells(ownerLedgers, split, emptySet(), "15000000000")
            click("Manage Cells", scroll = true)
            click(chain.label)
            compose.waitUntil(30_000) { compose.onAllNodes(hasText("0 of 64 selected")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Review consolidation").assertIsNotEnabled()
            split.forEach { selectCell("combine-cell-list", it) }
            click("Change fee")
            compose.onNodeWithTag("wallet-field:Fee in CKB").performTextReplacement(FEE)
            click("Review consolidation")
            assertEquals(split, reviewedInputs(combine).toSet())
            compose.onNodeWithText("2 inputs → 1 output").performScrollTo().assertIsDisplayed()
            click("Input Cells", scroll = true)
            compose.onNodeWithText("Input 1 · 150 CKB").performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription("Copy input outpoint 1").assertIsDisplayed()
            captureArtworkFixture("consolidation-${chain.profileKey}-review-en")
            click("Edit transaction", scroll = true)
            compose.waitUntil(30_000) { compose.onAllNodes(hasText("2 of 64 selected")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("2 of 64 selected").assertIsDisplayed()
            click("Review consolidation")
            assertEquals(split, reviewedInputs(combine).toSet())
            val reviewedConsolidation = compose.runOnUiThread { checkNotNull(model.plan).review.getJSONObject("consolidation").toString() }
            val combined = sign(combine, ownAddress, expectedAmount = "29999000000")
            val combinedReceipt = receipt(combined, "Consolidation confirmed", ::confirmed)
            assertEquals("29999000000", combinedReceipt.amount)
            val archive = WalletFiles(instrumentation.targetContext).receipts().single { it.id == combined }
            assertEquals(reviewedConsolidation, archive.consolidation)
            assertEquals("[]", archive.inputs)
            // Stem certification can precede the bridge profile's CKB checkpoint.
            milestone(milestone, ongoing = !onCkb)
            click("Input Cells", scroll = true)
            compose.onNodeWithContentDescription("Copy input outpoint 2").performScrollTo().assertIsDisplayed()
            click("Input Cells", scroll = true)
            click("Output Cells", scroll = true)
            compose.onNodeWithText("$combined:0").performScrollTo().assertIsDisplayed()
            val consolidationLocale = AppCompatDelegate.getApplicationLocales()
            try {
                compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans")) }
                compose.onNodeWithText("输出 1 · 299.99 CKB").performScrollTo().assertIsDisplayed()
                captureArtworkFixture("consolidation-${chain.profileKey}-receipt-zh")
            } finally {
                compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(consolidationLocale) }
            }
            backFromTransfer()
            compose.navigateUp("Assets")
            val combinedKey = key(combined)
            waitForCells(ownerLedgers, setOf(combinedKey), split, "29999000000")

            balanceAction(chain.profileKey, "Send")
            fill(recipientField, recipient)
            fill("Fee in CKB", FEE)
            click("Max", scroll = true)
            fun choose(mode: CellSelectionMode) {
                compose.onNodeWithTag("choose-funding-cells").performScrollTo().performClick()
                click(instrumentation.targetContext.getString(mode.label))
                val label = if (mode == CellSelectionMode.EXCLUDE) "excluded" else "selected"
                compose.waitUntil(30_000) {
                    compose.onAllNodes(hasText(label, substring = true) and hasText("of 64", substring = true)).fetchSemanticsNodes().isNotEmpty()
                }
                selectCell("funding-cell-list", combinedKey)
                click("Apply selection")
            }
            choose(CellSelectionMode.EXCLUDE)
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasText("Review transaction") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            click("Review transaction")
            assertTrue(combinedKey !in reviewedInputs(chain.payment))
            val alternative = compose.runOnUiThread { checkNotNull(model.plan?.payment?.funding?.details) }
            assertEquals(CellSelectionMode.EXCLUDE, alternative.mode)
            assertTrue(alternative.maximum)
            assertEquals(listOf(combinedKey), alternative.excluded)
            click("Funding Cells", scroll = true)
            compose.onNodeWithText("Exclude selected").performScrollTo().assertIsDisplayed()
            click("Excluded Cells", scroll = true)
            compose.onNodeWithText("$combined:0").performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription("Copy excluded outpoint 1").assertIsDisplayed()
            captureArtworkFixture("payment-funding-${chain.profileKey}-excluded-en")
            click("Edit transaction", scroll = true)
            choose(CellSelectionMode.EXACT)
            compose.waitUntil(30_000) { compose.onAllNodes(hasText("299.98 CKB")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("1 Cell selected").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("299.98 CKB").performScrollTo().assertIsDisplayed()
            click("Review transaction")
            assertEquals(listOf(combinedKey), reviewedInputs(chain.payment))
            assertEquals("0", compose.runOnUiThread { checkNotNull(model.plan).review.getString("change") })
            val reviewed = compose.runOnUiThread { checkNotNull(model.plan?.payment?.funding) }
            val facts = checkNotNull(reviewed.details)
            assertEquals(CellSelectionMode.EXACT, facts.mode)
            assertTrue(facts.maximum)
            assertEquals("29999000000", facts.totalCapacity.toString())
            click("Funding Cells", scroll = true)
            compose.onNodeWithText("Capacity Cell · 299.99 CKB").performScrollTo().assertIsDisplayed()
            val transfer = sign(chain.payment, recipient, expectedAmount = "29998000000")
            val completed = receipt(transfer, "Maximum capacity payment confirmed", ::confirmed)
            assertEquals(reviewed, completed.paymentAccounting?.funding)
            val stored = WalletFiles(instrumentation.targetContext).receipts().single { it.id == transfer }
            assertEquals(reviewed, stored.paymentAccounting?.funding)
            assertFalse(stored.canRetry)
            milestone(milestone, ongoing = !onCkb)
            click("Funding Cells", scroll = true)
            compose.onNodeWithText("Use only selected").performScrollTo().assertIsDisplayed()
            val previousLocale = AppCompatDelegate.getApplicationLocales()
            try {
                compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans")) }
                compose.onNodeWithText("输入容量合计").performScrollTo().assertIsDisplayed()
                captureArtworkFixture("payment-funding-${chain.profileKey}-receipt-zh")
            } finally {
                compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(previousLocale) }
            }
            waitForCells(beneficiaryLedgers, setOf(key(transfer)), emptySet(), "29998000000")
            waitForCells(ownerLedgers, emptySet(), setOf(combinedKey), "29999000000")
            payments[chain] = transfer
            backFromTransfer()
        }
        return payments
    }

    private fun directTokenTransfers(profile: JSONObject, beneficiary: JSONObject, asset: BridgeToken) {
        tab("assets")
        compose.onNodeWithTag("asset-search-toggle").performScrollTo().performClick()
        fill("Asset name or ID", "not-a-configured-asset")
        val noMatches = compose.activity.getString(R.string.asset_library_no_match)
        compose.waitUntil(20_000) { compose.onAllNodes(hasText(noMatches)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(noMatches).performScrollTo().assertIsDisplayed()
        fill("Asset name or ID", asset.id)
        val assetTag = "wallet-library-token-${asset.id}"
        compose.onNodeWithTag(assetTag).performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("wallet-token-detail").assertIsDisplayed()
        click("Pin asset", scroll = true)
        await("token pinned in the current account") { asset.id in it.pinnedAssets(ShowcaseKind.TOKEN) }
        compose.navigateUp("Assets", scroll = true)
        compose.onNodeWithTag("wallet-field:Asset name or ID").assertTextContains(asset.id)
        compose.chooseAssetOption("asset-menu-pinned")
        compose.onNodeWithTag(assetTag).assertIsDisplayed()
        compose.onNodeWithTag("asset-search-toggle").assertContentDescriptionEquals("Close search").performClick()
        val balances = hasText(" ${asset.symbol}", substring = true) and hasAnyAncestor(hasTestTag(assetTag))
        compose.waitUntil(conditionDescription = "both balances in the pinned token row", timeoutMillis = 30_000) {
            compose.onAllNodes(balances, useUnmergedTree = true).fetchSemanticsNodes().size == 2
        }
        captureShowcase("pinned-token")
        compose.onNodeWithTag(assetTag).performScrollTo().performClick()
        click("Unpin asset", scroll = true)
        await("token pin removed") { asset.id !in it.pinnedAssets(ShowcaseKind.TOKEN) }

        fun tokenAction(chain: RecipientChain, label: String): SemanticsMatcher =
            hasText(label) and hasClickAction() and hasAnyAncestor(hasTestTag("wallet-token-${chain.profileKey}"))

        compose.onNode(tokenAction(RecipientChain.STEM, "Receive")).performScrollTo().performClick()
        compose.onNodeWithText("Receive ${asset.symbol}").assertIsDisplayed()
        val walletAddress = compose.runOnUiThread { model.account?.getString("stem") }
        compose.onNodeWithText(checkNotNull(walletAddress)).performScrollTo().assertIsDisplayed()
        click("${asset.symbol}", scroll = true)
        val sent = listOf(RecipientChain.CKB to "250", RecipientChain.STEM to "125").map { (chain, units) ->
            val source = tokenAction(chain, "Send")
            compose.onNode(source).performScrollTo()
            compose.waitUntil(20_000) { compose.onAllNodes(source).fetchSemanticsNodes().any { !it.config.contains(SemanticsProperties.Disabled) } }
            compose.onNode(source).assertIsEnabled().performClick()
            val recipient = beneficiary.getString(chain.profileKey)
            val recipientField = if (chain == RecipientChain.CKB) "CKB recipient" else "Stem recipient"
            fill(recipientField, recipient)
            fill("Amount in ${asset.symbol}", units)
            fill("Fee in CKB", FEE)
            click("Review transaction")
            await("direct ${chain.label} token review") { !it.busy && it.plan?.action == chain.payment }
            val review = compose.runOnUiThread { checkNotNull(model.plan).review }
            val carried = review.getString("amount")
            assertTrue(carried.toBigInteger().signum() > 0)
            // CKB holds 525 returned from the bridge plus a separate 300-unit Cell.
            val change = if (chain == RecipientChain.CKB) "275" else "250"
            val id = sign(chain.payment, recipient, asset, units, change, expectedAmount = carried)
            val receipt = receipt(id, "direct token transfer confirmed on ${chain.label}") {
                if (chain == RecipientChain.CKB) it.ckbConfirmed else it.certified != null
            }
            assertEquals(asset.id, receipt.token?.id)
            assertEquals(carried, receipt.amount)
            click("Pay again")
            compose.onNodeWithTag("wallet-field:$recipientField").assertTextContains(recipient)
            compose.onNodeWithTag("wallet-field:Amount in ${asset.symbol}").assertIsDisplayed()
            compose.onNodeWithText("Review transaction").assertIsNotEnabled()
            click("Back", scroll = true)
            assertEquals(id, compose.runOnUiThread { model.selectedReceipt })
            // The receipt reopened from the send form. Return to the asset's detail view.
            click("Back", scroll = true)
            compose.onNodeWithTag("wallet-token-detail").assertIsDisplayed()

            val watched = WatchSession(WatchAccount.create("Beneficiary", chain, recipient, profile), profile)
            compose.waitUntil(conditionDescription = "recipient ${asset.symbol} balance on ${chain.label}", timeoutMillis = 25_000) {
                try { watched.loadPortfolio().holdings[WatchedAssetKind.BRIDGE_TOKEN]?.singleOrNull { it.asset.id == asset.id }?.units == units }
                catch (_: CkbIndexMoved) { false }
            }
            val sender = compose.runOnUiThread { checkNotNull(model.account).getString(chain.profileKey) }
            val remaining = WatchSession(WatchAccount.create("Sender", chain, sender, profile), profile)
            val expectedTotal = if (chain == RecipientChain.CKB) "575" else "250"
            compose.waitUntil(conditionDescription = "sender ${asset.symbol} balance on ${chain.label}", timeoutMillis = 25_000) {
                try { remaining.loadPortfolio().holdings[WatchedAssetKind.BRIDGE_TOKEN]?.singleOrNull { it.asset.id == asset.id }?.units == expectedTotal }
                catch (_: CkbIndexMoved) { false }
            }
            id
        }
        assertEquals(sent.toSet(), compose.runOnUiThread { model.activeReceipts().filter { it.token?.id == asset.id &&
            it.action in setOf(Action.CKB, Action.STEM) }.map(Receipt::id).toSet() })
        click("View activity", scroll = true)
        val expectedCapacities = compose.runOnUiThread { sent.map { id ->
            val paid = checkNotNull(model.receipt(id)?.paymentAccounting).capacityDebit
            "${java.math.BigDecimal(paid.negate(), 8).stripTrailingZeros().toPlainString()} CKB"
        } }
        verifyAssetActivity(ActivityChain.CKB, sent[0], "-250 ${asset.symbol}", "+1200 ${asset.symbol}", "token-ckb",
            typeHash = asset.id, expectedCapacity = expectedCapacities[0])
        verifyAssetActivity(ActivityChain.STEM, sent[1], "-125 ${asset.symbol}", "+900 ${asset.symbol}", "token-stem",
            typeHash = asset.wrappedTypeHash, expectedCapacity = expectedCapacities[1])
        click("Asset", scroll = true)
        compose.navigateUp("Assets", scroll = true)
    }

    private fun independentWalletRoundTrip(profile: JSONObject, owner: JSONObject) {
        val original = checkNotNull(compose.runOnUiThread { model.walletLibrary.active })
        val originalWatched = compose.runOnUiThread { model.watchedAccounts }
        val phrase = NativeWallet.run("mnemonic") as String
        val seed = phrase.toByteArray()
        val receiving = try { NativeWallet.json("account", profile, seed) } finally { seed.fill(0) }
        val travelPassword = "Travel fixture password"
        fun openWallet(id: String, password: String, account: JSONObject) {
            tab("settings")
            click("Wallets", scroll = true)
            compose.onNodeWithTag("wallet-slot-$id").performScrollTo().performClick()
            await("selected wallet locked before unlock") { !it.busy && !it.unlocked && it.walletLibrary.active == id }
            fill("Password", password)
            click("Unlock")
            await("independent wallet unlocked") { !it.busy && it.unlocked && it.account?.getString("args") == account.getString("args") }
        }
        tab("settings")
        click("Wallets", scroll = true)
        click("Add wallet")
        click("Restore wallet")
        click("Use recovery phrase")
        fill("Recovery phrase", phrase)
        fill("Wallet name", "Travel")
        fill("Password · 12 characters minimum", travelPassword)
        fill("Confirm password", travelPassword)
        click("Restore wallet")
        await("second wallet created with both networks") {
            !it.busy && it.unlocked && it.walletLibrary.current?.name == "Travel" && it.account?.getString("args") == receiving.getString("args")
        }
        val travel = checkNotNull(compose.runOnUiThread { model.walletLibrary.active })
        assertNotEquals(original, travel)
        assertTrue(compose.runOnUiThread { model.receipts.isEmpty() && model.accounts == WalletAccounts.initial })
        openWallet(original, TEST_PASSWORD, owner)

        fun sendBoth(recipient: JSONObject, amount: String, shannons: String): List<String> {
            return listOf(Action.CKB to "ckb", Action.STEM to "stem").map { (action, chain) ->
                balanceAction(chain, "Send")
                val destination = recipient.getString(chain)
                fill(if (action.ckbSource) "CKB recipient" else "Stem recipient", destination)
                fill("Amount in CKB", amount)
                fill("Fee in CKB", FEE)
                click("Review transaction")
                val id = sign(action, destination, expectedAmount = shannons)
                receipt(id, "$chain payment from independent wallet") { if (action.ckbSource) it.ckbConfirmed else it.certified != null }
                backFromTransfer()
                id
            }
        }

        await("original wallet balances loaded") { it.ckbBalance != null && it.stemBalance != null }
        val funding = sendBoth(receiving, AMOUNT, SHANNONS)
        val (ckbWatch, stemWatch) = verifyWatchedAddresses(receiving, funding)
        openWallet(travel, travelPassword, receiving)
        await("second wallet funded on both networks") { it.ckbBalance?.shannons == SHANNONS && it.stemBalance?.shannons == SHANNONS }
        assertTrue(compose.runOnUiThread { funding.all { model.receipt(it) == null } && model.receipts.isEmpty() && model.watchedAccounts.isEmpty() })
        val returned = sendBoth(owner, "200", "20000000000")
        assertEquals(returned.toSet(), WalletFiles(instrumentation.targetContext).receipts().map(Receipt::id).toSet())
        openWallet(original, TEST_PASSWORD, owner)
        assertTrue(compose.runOnUiThread { funding.all { model.receipt(it) != null } && returned.all { model.receipt(it) == null } })
        assertEquals((originalWatched + listOf(ckbWatch, stemWatch)).toSet(), compose.runOnUiThread { model.watchedAccounts.toSet() })
        openAccounts()
        findWatchAccount(stemWatch.name)
        compose.onNodeWithContentDescription("Edit ${stemWatch.name}").performClick()
        val renamed = "Reserve monitor ${funding.last().takeLast(6)}"
        fill("Account name", renamed)
        click("Save name")
        await("renamed read-only account") { !it.busy && it.watchedAccounts.any { row -> row == stemWatch.copy(name = renamed) } }
        findWatchAccount(renamed)
        compose.onNodeWithContentDescription("Edit $renamed").performClick()
        click("Remove read-only account")
        compose.onNodeWithTag("watch-remove-confirm").performClick()
        val remaining = (originalWatched + ckbWatch).toSet()
        await("removed only the selected read-only address") { !it.busy && it.watchedAccounts.toSet() == remaining }
        compose.onNodeWithTag("wallet-account-sheet-close").performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun verifyWatchedAddresses(receiving: JSONObject, funding: List<String>): List<WatchAccount> {
        val signer = compose.runOnUiThread { model.account?.getString("args") }
        return RecipientChain.entries.zip(funding).map { (chain, transaction) ->
            val address = receiving.getString(chain.profileKey)
            val label = "Travel ${chain.label} ${transaction.takeLast(6)}"
            tab("assets")
            openAccounts()
            click("Add read-only account")
            if (chain == RecipientChain.STEM) {
                val chainOption = hasText(chain.label) and SemanticsMatcher.expectValue(SemanticsProperties.Selected, false)
                compose.onNode(chainOption).assertIsEnabled().performClick()
            }
            fill("Account name", label)
            if (chain == RecipientChain.CKB) {
                val before = compose.runOnUiThread { model.watchedAccounts }
                fill("Public address", receiving.getString("stem"))
                click("Save read-only account")
                await("other-chain address rejected", allowError = true) {
                    !it.busy && it.error?.contains("address", true) == true
                }
                assertEquals(before, compose.runOnUiThread { model.watchedAccounts })
            }
            fill("Public address", address)
            click("Save read-only account")
            await("saved $label read-only account") { !it.busy && it.watchedAccounts.any { row -> row.name == label } }
            val entry = compose.runOnUiThread { model.watchedAccounts.single { it.name == label } }
            findWatchAccount(label)
            val watchRow = hasTestTag("wallet-watch-${entry.key}") and hasClickAction() and isEnabled()
            compose.waitUntil(15_000) { compose.onAllNodes(watchRow, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            compose.onNode(watchRow, useUnmergedTree = true).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            await("watching $label") { !it.busy && it.watchSession?.entry == entry }
            compose.onNodeWithTag("read-only-wallet").assertIsDisplayed()
            compose.onNodeWithTag("wallet-tab-settings").assertDoesNotExist()
            compose.onNodeWithText("Send").assertDoesNotExist()
            val balance = hasTestTag("animated-balance-value") and hasText("$AMOUNT CKB")
            compose.waitUntil(25_000) { compose.onAllNodes(balance).fetchSemanticsNodes().isNotEmpty() }
            if (chain == RecipientChain.STEM) {
                compose.runOnUiThread { model.review(Action.STEM, address, "100", FEE) }
                await("watched address cannot sign", allowError = true) {
                    !it.busy && it.plan == null && it.error == "Read-only accounts cannot sign transactions"
                }
                compose.runOnUiThread { model.dismissError() }
            }
            click("Receive")
            compose.onNodeWithText(address).performScrollTo().assertIsDisplayed()
            compose.navigateUp("Assets", scroll = true)
            tab("activity")
            val row = "chain-${chain.name}-${checkNotNull(parseActivityId(transaction))}"
            compose.waitUntil(30_000) { compose.onAllNodesWithTag(row).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(row).assertTextContains("+$AMOUNT CKB")
            compose.onNodeWithTag("receipt-$transaction").assertDoesNotExist()
            compose.onNodeWithTag(row).performClick()
            compose.onNodeWithText("Capacity received").assertIsDisplayed()
            assertEquals(signer, compose.runOnUiThread { model.account?.getString("args") })
            openAccounts()
            compose.onNodeWithTag("wallet-account-0").performClick()
            await("returned to the signing account") { !it.busy && it.watchSession == null }
            entry
        }
    }

    private fun findWatchAccount(name: String) {
        val label = instrumentation.targetContext.getString(R.string.search_accounts)
        val tag = "wallet-field:$label"
        compose.waitUntil(15_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(tag).assertIsDisplayed().performTextReplacement(name)
    }

    private fun watchedTokenBalances(profile: JSONObject, owner: JSONObject, asset: BridgeToken) {
        for ((chain, units) in listOf(RecipientChain.CKB to "825", RecipientChain.STEM to "375")) {
            val entry = WatchAccount.create("Token monitor", chain, owner.getString(chain.profileKey), profile)
            val session = WatchSession(entry, profile)
            compose.waitUntil(20_000) {
                try {
                    assertEquals(units, session.loadPortfolio().holdings.getValue(WatchedAssetKind.BRIDGE_TOKEN)
                        .single { it.asset.id == asset.id }.units)
                    true
                } catch (_: CkbIndexMoved) { false }
            }
        }
    }

    private fun openPaymentLinkWhileLocked(link: String, recipient: String) {
        tab("settings")
        click("Lock wallet", scroll = true)
        compose.runOnUiThread {
            val activity = compose.activity
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(activity.packageName))
        }
        compose.waitUntil(12_000) { compose.runOnUiThread { model.pendingPaymentLink == link } }
        compose.onNodeWithText("Unlock to review a payment request.").assertIsDisplayed()
        compose.onNodeWithText(recipient).assertDoesNotExist()
        fill("Password", TEST_PASSWORD)
        click("Unlock")
        await("wallet unlocked for request") { it.unlocked && !it.busy }
        click("Review request")
        compose.onNodeWithText("Review payment request").assertIsDisplayed()
        click("Create payment draft")
        compose.onNodeWithTag("wallet-field:CKB recipient").assertTextContains(recipient)
        compose.onNodeWithTag("wallet-field:Amount in CKB").assertTextContains(AMOUNT)
        assertTrue(compose.runOnUiThread { model.pendingPaymentLink == null && model.plan == null })
        click("Back", scroll = true)
    }

    private fun openAccounts() {
        compose.onNodeWithTag("wallet-account-picker").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("wallet-account-sheet").assertIsDisplayed()
    }

    private fun selectAccount(index: Int) {
        compose.onNodeWithTag("wallet-account-$index").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        await("account ${index + 1} selected") { !it.busy && it.accounts.selectedIndex == index }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("wallet-account-sheet").fetchSemanticsNodes().isEmpty() }
    }

    private fun distinctSigningAccounts(profile: JSONObject, owner: JSONObject, firstCkb: String, firstStem: String) {
        val second = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", 1), TEST_PHRASE.toByteArray())
        tab("assets")
        openAccounts()
        if (compose.runOnUiThread { model.accounts.entries.size } == 1) {
            click("Add account")
            compose.onNodeWithTag("wallet-field:Account name").performTextReplacement("Savings")
            click("Save account")
            await("named account created") { !it.busy && it.accounts.selected.name == "Savings" }
            compose.onNodeWithTag("wallet-account-1").assertIsDisplayed()
        }
        selectAccount(1)
        showReceiveAddress("ckb", second.getString("ckb"))
        showReceiveAddress("stem", second.getString("stem"))
        tab("activity")
        compose.waitUntil(25_000) { compose.onAllNodesWithTag("activity-coverage-stem").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("No transactions yet.").assertIsDisplayed()
        assertTrue(compose.runOnUiThread { model.receipt(firstCkb) == null && model.receipt(firstStem) == null })

        tab("assets")
        openAccounts()
        selectAccount(0)
        val funded = listOf(Action.CKB to "ckb", Action.STEM to "stem").map { (action, chain) ->
            await("primary $chain balance") { (if (chain == "ckb") it.ckbBalance else it.stemBalance) != null }
            balanceAction(chain, "Send")
            val destination = second.getString(chain)
            saveAndChooseRecipient(if (chain == "ckb") RecipientChain.CKB else RecipientChain.STEM, destination,
                second.getString(if (chain == "ckb") "stem" else "ckb"))
            fill("Amount in CKB", AMOUNT)
            fill("Fee in CKB", FEE)
            click("Review transaction")
            val id = sign(action, destination)
            receipt(id, "funded savings $chain address") { if (chain == "ckb") it.ckbConfirmed else it.certified != null }
            backFromTransfer()
            id
        }

        openAccounts()
        selectAccount(1)
        await("both savings balances updated") {
            it.ckbBalance?.shannons == SHANNONS && it.stemBalance?.shannons == SHANNONS
        }
        incomingActivity(funded)
        val sent = listOf(Action.CKB to "ckb", Action.STEM to "stem").map { (action, chain) ->
            balanceAction(chain, "Send")
            val destination = owner.getString(chain)
            fill(if (chain == "ckb") "CKB recipient" else "Stem recipient", destination)
            fill("Amount in CKB", "200")
            fill("Fee in CKB", FEE)
            click("Review transaction")
            val id = sign(action, destination, expectedAmount = "20000000000")
            assertEquals(1, receipt(id, "savings $chain payment confirmed") {
                if (chain == "ckb") it.ckbConfirmed else it.certified != null
            }.accountIndex)
            backFromTransfer()
            id
        }
        assertEquals(sent.toSet(), compose.runOnUiThread { model.activeReceipts().map(Receipt::id).toSet() })
        tab("settings")
        click("Lock wallet", scroll = true)
        compose.onNodeWithTag("wallet-field:Password").performTextReplacement(TEST_PASSWORD)
        click("Unlock")
        await("reopened savings account") { it.unlocked && !it.busy && it.account?.getString("args") == second.getString("args") }
        assertEquals("Savings", WalletFiles(instrumentation.targetContext).accounts().selected.name)
        val currentNetwork = Ledgers(profile).identity
        val savedAddresses = WalletFiles(instrumentation.targetContext).contacts()
            .filter { it.network == currentNetwork }.map(SavedRecipient::address).toSet()
        assertEquals(setOf(second.getString("ckb"), second.getString("stem")), savedAddresses)
        tab("assets")
        openAccounts()
        selectAccount(0)
        assertTrue(compose.runOnUiThread {
            sent.all { model.receipt(it) == null } && (funded + firstCkb + firstStem).all { model.receipt(it) != null }
        })
        changePasswordAndReopen(owner.getString("args"))
    }

    private fun incomingActivity(funding: List<String>) {
        tab("activity")
        for ((chain, hash) in ActivityChain.entries.zip(funding)) {
            val id = checkNotNull(parseActivityId(hash))
            val tag = "chain-${chain.name}-$id"
            compose.chooseActivityFilter("activity-filter-${chain.name.lowercase()}")
            compose.waitUntil(30_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(tag).assertTextContains("+${AMOUNT} CKB")
            compose.onNodeWithTag(tag).performClick()
            compose.onNodeWithText("Capacity received").assertIsDisplayed()
            compose.onNodeWithText(id).performScrollTo().assertIsDisplayed()
            assertTrue(compose.runOnUiThread { model.receipt(hash) == null })
            compose.navigateUp("Activity", scroll = true)
        }
        compose.setActivityFiltersVisible(true)
        val id = checkNotNull(parseActivityId(funding.last()))
        compose.onNodeWithTag("wallet-field:Find activity").performTextReplacement(id.removePrefix("0x").uppercase())
        compose.onNodeWithTag("wallet-activity").performScrollToNode(hasTestTag("activity-search-transaction"))
        compose.onNodeWithTag("activity-search-transaction").performClick()
        compose.onNodeWithTag("chain-STEM-$id").assertIsDisplayed()
        compose.chooseActivityFilter("activity-scope-all")
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("chain-STEM-$id") and hasText("-$FEE CKB")).fetchSemanticsNodes().isNotEmpty()
        }
        val accountNames = compose.runOnUiThread { model.accounts.entries.joinToString { it.name } }
        val row = compose.onNodeWithTag("chain-STEM-$id")
        row.assertTextContains(accountNames).assertTextContains("Stem · Across your accounts")
        captureArtworkFixture("cross-account-activity-en")
        row.performClick()
        compose.onNodeWithText("Combined net capacity").assertIsDisplayed()
        val debit = (AMOUNT.toBigDecimal() + FEE.toBigDecimal()).toPlainString()
        compose.onNode(hasText("-$debit CKB") and hasAnyAncestor(hasTestTag("activity-account-change-0"))).assertIsDisplayed()
        compose.onNode(hasText("+$AMOUNT CKB") and hasAnyAncestor(hasTestTag("activity-account-change-1"))).assertIsDisplayed()
        val locale = AppCompatDelegate.getApplicationLocales()
        try {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans")) }
            compose.onNodeWithText("合计净容量变化").assertIsDisplayed()
            captureArtworkFixture("cross-account-detail-zh")
        } finally {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(locale) }
        }
        click("View wallet receipt", scroll = true)
        await("the transfer's own receipt opened") { it.selectedReceipt == id }
        compose.navigateUp("On-chain activity", scroll = true)
        compose.navigateUp("Activity", scroll = true)
        compose.chooseActivityFilter("activity-scope-current")
        compose.onNodeWithTag("activity-clear-transaction").performClick()
        compose.chooseActivityFilter("activity-direction-out")
        compose.onNodeWithTag("chain-STEM-$id").assertDoesNotExist()
        compose.chooseActivityFilter("activity-direction-any")
        tab("assets")
    }

    private fun changePasswordAndReopen(ownerArgs: String) {
        val replacement = "Parity test replacement password"
        fun change(current: String, next: String) {
            tab("settings")
            click("Change password", scroll = true)
            fill("Current password", current)
            fill("New password · 12 characters minimum", next)
            fill("Confirm new password", next)
            click("Save new password")
        }

        change("Wrong password for the fixture", replacement)
        await("incorrect current password rejected", allowError = true) { !it.busy && it.error?.contains("Incorrect password") == true }
        fill("Current password", TEST_PASSWORD)
        click("Save new password")
        await("new password committed") { !it.busy && it.passwordChanged }
        compose.onNodeWithText("Password changed").assertIsDisplayed()
        click("Done")
        click("Lock wallet", scroll = true)
        compose.onNodeWithTag("wallet-field:Password").performTextReplacement(replacement)
        click("Unlock")
        await("unlock under the new password") {
            it.unlocked && !it.busy && it.account?.getString("args") == ownerArgs && it.accounts.entries.size >= 2
        }
        change(replacement, TEST_PASSWORD)
        await("fixture password restored") { !it.busy && it.passwordChanged }
        click("Done")
    }

    private fun saveAndChooseRecipient(chain: RecipientChain, destination: String, otherChainAddress: String) {
        val name = "Savings on ${chain.label}"
        val tag = if (chain == RecipientChain.CKB) "wallet-field:CKB recipient" else "wallet-field:Stem recipient"
        click("Recipients", scroll = true)
        if (compose.runOnUiThread { model.savedRecipients(chain).none { it.address == destination } }) {
            compose.onNode(hasText("Add recipient") and hasClickAction() and !hasTestTag("send-add-recipient"))
                .assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
            fill("Recipient name", name)
            fill("Contact address", otherChainAddress)
            click("Save recipient")
            await("wrong-chain recipient rejected", allowError = true) { !it.busy && it.error != null }
            assertTrue(compose.runOnUiThread { model.savedRecipients(chain).none { it.name == name } })
            fill("Contact address", destination)
            click("Save recipient")
            await("new recipient saved") { !it.busy && it.savedRecipients(chain).any { row -> row.address == destination } }
        }
        click(name, scroll = true)
        compose.onNodeWithTag(tag).assertTextContains(destination)
        assertTrue(compose.runOnUiThread { model.plan == null })
    }

    @Test
    fun sporeRoundTripThroughTheAndroidWallet() {
        val picker = TestDocumentPicker()
        val profile = connect(picker = picker)
        val application = instrumentation.targetContext
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val ckb = owner.getString("ckb")
        val stem = owner.getString("stem")
        val route = compose.runOnUiThread { model.spores.single() }
        val beneficiary = NativeWallet.json("account", profile, BENEFICIARY_PHRASE.toByteArray())
        val paymentAsset = PaymentAsset(PaymentAssetKind.SPORE, route.id)
        val collectible = "wallet-library-spore-${route.id}"
        fun openHeldCollectible(chain: String) {
            compose.waitUntil(conditionDescription = "collectible owned on $chain", timeoutMillis = 25_000) {
                compose.onAllNodes(hasTestTag(collectible) and hasText(chain)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag(collectible).performScrollTo().performClick()
        }
        val ownerLedgers = Ledgers(profile, owner)
        fun sendFromDetails(chain: RecipientChain): String {
            val address = owner.getString(chain.profileKey)
            val identity = checkNotNull(ownerLedgers.sporeHolding(route)).metadata
            click("Send Spore on ${chain.label}", scroll = true)
            compose.onNodeWithText(route.label).performScrollTo().assertIsDisplayed()
            fill("${chain.label} recipient", address)
            fill("Fee in CKB", FEE)
            click("Review transaction")
            val review = reviewedPlan(chain.batchPayment)
            val batch = review.getJSONObject("batch")
            val output = batch.getJSONArray("recipients").getJSONObject(0).getJSONArray("outputs").objects().single()
            assertEquals("spore", output.getString("kind"))
            assertEquals(route.id, output.getString("id"))
            assertEquals(identity, SporeIdentity.read(output.getJSONObject("spore")))
            val id = sign(chain.batchPayment, address, expectedAmount = output.getString("capacity"))
            val result = receipt(id, "Spore detail transfer on ${chain.label}") {
                if (chain == RecipientChain.CKB) it.ckbConfirmed else it.certified != null
            }
            assertEquals(batch.toString(), result.batch)
            milestone(if (chain == RecipientChain.CKB) "CKB confirmed" else "Certified", ongoing = chain == RecipientChain.STEM)
            val point = outPoint(id).outPointBytes()
            val rows = listOf(PaymentRecipient(assets = listOf(paymentAsset)))
            compose.waitUntil(conditionDescription = "the transferred Spore is live on ${chain.label}", timeoutMillis = 30_000) {
                runCatching {
                    ownerLedgers.batchFundingCells(chain, rows, emptyList()).available.any {
                        it.key == point && it.assetKey == "spore:${route.id}" && it.capacity.toString() == output.getString("capacity")
                    } && ownerLedgers.sporeHolding(route)?.metadata == identity
                }.getOrDefault(false)
            }
            backFromTransfer()
            return id
        }
        tab("assets")
        val batchSpore = batchPayment(profile, RecipientChain.CKB, owner, beneficiary, paymentAsset, route.label)
        click("Collectibles", scroll = true)
        openHeldCollectible("CKB")
        custody("Held by this wallet on CKB")
        exerciseCollectibleShowcase(route, picker, collectible)
        openHeldCollectible("CKB")
        custody("Held by this wallet on CKB")
        val ckbTransfer = sendFromDetails(RecipientChain.CKB)
        fixtureEvent("walletDevnetSporeCkbTransfers", "$batchSpore $ckbTransfer")
        custody("Held by this wallet on CKB")
        click("Move across chains to Stem", scroll = true)
        click("Review transaction")
        val deposit = sign(Action.SPORE_DEPOSIT, stem, expectedAmount = "0")
        val held = receipt(deposit, "Spore custody on CKB") { it.ckbConfirmed && it.messageId != null }
        val identity = SporeIdentity.read(JSONObject(checkNotNull(held.spore)))
        assertEquals(route.id, identity.id)
        milestone("CKB confirmed", ongoing = true)
        backFromTransfer()
        custody("Original in CKB escrow")

        val mappedCapacity = maxOf(100, 80 + (identity.contentSize + 99) / 100)
        val votes = hostFile("spore", deposit)
        click("Import on Stem", scroll = true)
        fill("Mapped Cell capacity in CKB", mappedCapacity.toString())
        click("Paste transfer data", scroll = true)
        fill("Transfer data", votes)
        click("Review transaction")
        val imported = sign(Action.SPORE_IMPORT, stem,
            expectedAmount = (mappedCapacity * 100_000_000L).toString(), spore = identity)
        val minted = receipt(imported, "Spore certification on Stem") { it.certified != null && it.settled }
        assertEquals(held.messageId, minted.messageId)
        milestone("Certified")
        milestone("Settled")
        receipt(deposit, "linked CKB deposit") { it.settled && it.certified != null }
        backFromTransfer()
        custody("Held by this wallet on Stem")
        compose.navigateUp("Assets", scroll = true)
        batchPayment(profile, RecipientChain.STEM, owner, beneficiary, paymentAsset, route.label)
        consolidateSpore(profile, RecipientChain.STEM, owner, route)
        click("Collectibles", scroll = true)
        openHeldCollectible("Stem")
        custody("Held by this wallet on Stem")
        click("View artwork", scroll = true)
        click("On-chain artwork")
        assertEmbeddedArtwork("stem-artwork")
        click("Close")
        click("View activity", scroll = true)
        verifyAssetActivity(ActivityChain.CKB, deposit, "-1 collectible", "+1 collectible", "spore-ckb")
        verifyAssetActivity(ActivityChain.STEM, imported, "+1 collectible", null, "spore-stem")
        click("Asset", scroll = true)
        custody("Held by this wallet on Stem")

        val transfer = sendFromDetails(RecipientChain.STEM)
        custody("Held by this wallet on Stem")

        click("Move across chains to CKB", scroll = true)
        click("Review transaction")
        val returning = sign(Action.SPORE_RETURN, ckb, expectedAmount = "0", spore = identity)
        val certified = receipt(returning, "certified Spore return") { it.certified != null && it.messageId != null }
        milestone("Certified", ongoing = true)
        instrumentation.sendStatus(2, Bundle().apply {
            putString("walletDevnetSporeReturn", "$returning ${checkNotNull(certified.messageId)}")
        })
        val checkpoint = receipt(returning, "CKB checkpoint for the Spore return") { it.checkpoint != null }
        assertTrue(checkNotNull(checkpoint.checkpoint) >= checkNotNull(checkpoint.certified))
        milestone("Checkpointed", ongoing = true)
        val settled = receipt(returning, "original Spore restored on CKB") { it.settled && it.releaseHash != null }
        milestone("Settled")
        backFromTransfer()
        custody("Held by this wallet on CKB")
        assertEquals(settled.releaseHash, WalletFiles(application).receipts().single { it.id == returning }.releaseHash)
        compose.navigateUp("Assets", scroll = true)
        consolidateSpore(profile, RecipientChain.CKB, owner, route)
        val transactions = listOf("Spore CKB transfer $ckbTransfer", "Spore deposit $deposit", "Spore import $imported", "Spore transfer $transfer",
            "Spore return $returning", "Spore release ${checkNotNull(settled.releaseHash)}")
        instrumentation.sendStatus(2, Bundle().apply { putString("walletDevnetTransactions", transactions.joinToString("\n")) })
    }

    private fun exerciseCollectibleShowcase(route: SporeRoute, picker: TestDocumentPicker, tileTag: String) {
        click("View artwork", scroll = true)
        assertEmbeddedArtwork("ckb-artwork")
        click("Close")
        click("Pin to showcase", scroll = true)
        await("Spore pinned in the active account") { route.id in it.pinnedAssets(ShowcaseKind.SPORE) }
        val cover = File(instrumentation.targetContext.cacheDir, "devnet-artwork.png")
        try {
            writeSporeTestCover(cover)
            picker.result = Uri.fromFile(cover)
            click("Artwork options", scroll = true)
            click("Choose local cover", scroll = true)
            await("picked cover installed") { !it.busy && it.assetCover(ShowcaseKind.SPORE, route.id) != null }
            assertEquals(1, picker.launches)
            click("View artwork", scroll = true)
            compose.waitUntil(20_000) { compose.onAllNodes(hasText("Zoom in")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasContentDescription("Artwork for ${route.label}") and
                hasAnyAncestor(hasTestTag("wallet-artwork-viewer"))).assertIsDisplayed()
            click("Zoom in")
            click("Reset zoom")
            captureShowcase("local-cover")
            click("Close")
        } finally { cover.delete() }

        compose.navigateUp("Assets", scroll = true)
        compose.chooseAssetOption("asset-menu-pinned")
        compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag(tileTag)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(tileTag).assertIsDisplayed()
        captureShowcase("pinned-collectibles")
        click("Tokens", scroll = true)
        compose.onNodeWithText("Collectible showcase").performScrollTo().assertIsDisplayed()
        compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag(tileTag)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(tileTag).performScrollTo().assertIsDisplayed()
        captureShowcase("assets-showcase")
        compose.onNodeWithTag(tileTag).performClick()
        compose.navigateUp("Assets", scroll = true)

        compose.runOnUiThread { model.addAccount("Second showcase") }
        await("showcase test account opened") { !it.busy && it.accounts.selected.name == "Second showcase" }
        assertTrue(compose.runOnUiThread { model.pinnedAssets(ShowcaseKind.SPORE).isEmpty() })
        compose.onNodeWithText("Collectible showcase").assertDoesNotExist()
        compose.runOnUiThread { model.selectAccount(0) }
        await("original showcase restored") { !it.busy && route.id in it.pinnedAssets(ShowcaseKind.SPORE) }
        compose.runOnUiThread { model.lock() }
        fill("Password", TEST_PASSWORD)
        click("Unlock")
        await("showcase survived wallet unlock") {
            !it.busy && route.id in it.pinnedAssets(ShowcaseKind.SPORE) && it.assetCover(ShowcaseKind.SPORE, route.id) != null
        }
        click("Collectibles", scroll = true)
    }

    private fun assertEmbeddedArtwork(name: String) {
        val embedded = hasText("One Spore across two networks", substring = true) and hasAnyAncestor(hasTestTag("wallet-artwork-viewer"))
        compose.waitUntil(20_000) { compose.onAllNodes(embedded).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(embedded).assertIsDisplayed()
        captureShowcase(name)
    }

    private fun verifyAssetActivity(chain: ActivityChain, id: String, amount: String, incoming: String?, screen: String,
        typeHash: String? = null, expectedCapacity: String? = null) {
        val list = compose.onNodeWithTag("wallet-activity")
        val filter = "activity-filter-${chain.name.lowercase()}"
        compose.chooseActivityFilter(filter)
        val coverage = "activity-coverage-${chain.name.lowercase()}"
        compose.waitUntil(conditionDescription = "${chain.label} asset activity coverage", timeoutMillis = 45_000) {
            runCatching { list.performScrollToNode(hasTestTag(coverage)) }.isSuccess
        }
        if (incoming != null) {
            val indexedRow = SemanticsMatcher("indexed ${chain.label} activity row") { node ->
                node.config.contains(SemanticsProperties.TestTag) &&
                    node.config[SemanticsProperties.TestTag].startsWith("chain-${chain.name}-")
            }
            val mint = indexedRow and hasText(incoming)
            list.performScrollToNode(mint)
            compose.onNode(mint).assertIsDisplayed()
        }
        val key = "chain-${chain.name}-$id"
        list.performScrollToNode(hasTestTag(key))
        compose.onNodeWithTag(key).assertTextContains(amount)
        if (InstrumentationRegistry.getArguments().getString("stemAssetHistoryScreens") == "true") {
            captureArtworkFixture("asset-history100-$screen-list")
        }
        compose.onNodeWithTag(key).performClick()
        val primary = hasAnyAncestor(hasTestTag("activity-net-change"))
        compose.onNode(hasText("Net change") and primary).assertIsDisplayed()
        compose.onNode(hasText(amount) and primary).assertIsDisplayed()
        if (expectedCapacity != null) {
            val netCapacity = hasText(expectedCapacity) and hasAnyAncestor(hasTestTag("activity-net-capacity"))
            compose.waitUntil(30_000) { compose.onAllNodes(netCapacity).fetchSemanticsNodes().size == 1 }
            compose.onNode(netCapacity).assertIsDisplayed()
        }
        if (InstrumentationRegistry.getArguments().getString("stemAssetHistoryScreens") == "true") {
            captureArtworkFixture("asset-history100-$screen-detail-top")
        }
        compose.onNodeWithText(id).performScrollTo().assertIsDisplayed()
        typeHash?.let { compose.onNodeWithText(it).performScrollTo().assertIsDisplayed() }
        if (InstrumentationRegistry.getArguments().getString("stemAssetHistoryScreens") == "true") {
            captureArtworkFixture("asset-history100-$screen-detail")
        }
        compose.navigateUp("Activity", scroll = true)
    }

    @Test
    fun intercellMessagesCrossBothNetworksThroughTheAndroidWallet() {
        val profile = connect()
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val stem = owner.getString("stem")
        val stemLock = owner.getString("stem_lock_hash")
        val mailbox = compose.runOnUiThread { model.intercellMailboxes.single() }
        val inbound = "CKB wallet to Stem"
        val outbound = "Stem wallet to CKB"
        tab("bridge")
        click("Intercell messages", scroll = true)
        click("Send from CKB to Stem", scroll = true)
        fill("Stem recipient", stem)
        fill("Message", inbound)
        click("Review message")
        checkMessageReview(Action.INTERCELL_CKB, inbound, mailbox.typeHash, stemLock)
        val sent = sign(Action.INTERCELL_CKB, stem, expectedAmount = "0")
        val posted = receipt(sent, "committed CKB mailbox message") { it.ckbConfirmed && it.messageId != null }
        milestone("CKB confirmed")
        backFromTransfer()

        val votes = hostFile("intercell", sent)
        fun reviewInbound(bundle: String = votes) {
            click("Receive on Stem", scroll = true)
            click("Paste transfer data", scroll = true)
            fill("Transfer data", bundle)
            click("Review message")
        }
        val invalidVotes = JSONArray(votes).apply {
            getJSONObject(0).put("signature", "0x" + "00".repeat(64))
        }
        reviewInbound(invalidVotes.toString())
        messageReviewRejected("signature")
        click("Intercell", scroll = true)
        reviewInbound()
        checkMessageReview(Action.INTERCELL_RECEIVE, inbound, mailbox.typeHash, stemLock)
        val received = sign(Action.INTERCELL_RECEIVE, stem, expectedAmount = "0")
        val imported = receipt(received, "certified Stem inbox delivery") { it.certified != null && it.settled }
        assertEquals(posted.messageId, imported.messageId)
        assertEquals(posted.messageHash, imported.messageHash)
        milestone("Certified")
        milestone("Settled")
        receipt(sent, "certified receipt of the CKB message") { it.certified != null && it.settled }
        backFromTransfer()
        verifyIntercellMessage(checkNotNull(posted.messageId), true, inbound, mailbox.typeHash, stemLock)
        reviewInbound()
        messageReviewRejected("already reached the Stem inbox")
        click("Intercell", scroll = true)

        click("Send to CKB mailbox", scroll = true)
        fill("CKB mailbox Type hash or Script", mailbox.typeHash)
        fill("Message", outbound)
        click("Review transaction")
        val sentBack = sign(Action.INTERCELL, mailbox.typeHash, expectedAmount = "0")
        val exported = receipt(sentBack, "certified Stem outbox message") { it.certified != null && it.messageId != null }
        milestone("Certified")
        val messageId = checkNotNull(exported.messageId)
        instrumentation.sendStatus(2, Bundle().apply {
            putString("walletDevnetIntercellOutbox", "$sentBack $messageId ${checkNotNull(exported.certified)}")
        })
        val anchored = receipt(sentBack, "CKB checkpoint for the Stem outbox") { it.checkpoint != null }
        assertTrue(checkNotNull(anchored.checkpoint) >= checkNotNull(anchored.certified))
        milestone("Checkpointed")
        backFromTransfer()
        verifyIntercellMessage(messageId, false, outbound, stemLock, mailbox.typeHash)

        fun reviewOutbound() {
            click("Receive on CKB", scroll = true)
            fill("Stem message ID", messageId)
            click("Review message")
        }
        reviewOutbound()
        val reviewed = checkMessageReview(Action.INTERCELL_CKB_RECEIVE, outbound, stemLock, mailbox.typeHash)
        assertTrue(reviewed.getLong("source_proof_height") >= checkNotNull(exported.certified))
        assertTrue(reviewed.getLong("source_checkpoint") >= reviewed.getLong("source_proof_height"))
        val delivery = sign(Action.INTERCELL_CKB_RECEIVE, mailbox.typeHash, expectedAmount = "0")
        val relayed = receipt(delivery, "confirmed CKB mailbox delivery") { it.ckbConfirmed && it.settled }
        assertEquals(exported.messageId, relayed.messageId)
        assertEquals(exported.messageHash, relayed.messageHash)
        milestone("CKB confirmed")
        milestone("Certified")
        milestone("Checkpointed")
        milestone("Settled")
        receipt(sentBack, "verified CKB delivery from the sending wallet") { it.releaseHash == delivery && it.settled }
        backFromTransfer()
        reviewOutbound()
        messageReviewRejected("already delivered")

        val transactions = listOf("CKB message $sent", "Stem import $received", "Stem message $sentBack", "CKB delivery $delivery")
        instrumentation.sendStatus(2, Bundle().apply { putString("walletDevnetTransactions", transactions.joinToString("\n")) })
    }

    @Test
    fun ammAndClobExecuteAndCheckpointThroughTheAndroidWallet() {
        val profile = connect(requireBridge = false)
        assertNotNull(profile.optJSONObject("checkpoint") ?: profile.optJSONObject("bridge"))
        val owner = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray())
        val stem = owner.getString("stem")
        val amm = compose.runOnUiThread { model.markets.single { it.amm } }
        val clob = compose.runOnUiThread { model.markets.single { !it.amm } }
        val feeLock = compose.runOnUiThread { checkNotNull(model.marketFeeLockHash) }
        tab("assets")
        click("Asset tools", scroll = true)
        click("Stem markets", scroll = true)
        marketSnapshot(amm, "seeded AMM") {
            it.canTrade && it.inventory == listOf("20000", "20000") && it.pool == listOf("1000000", "1000000")
        }
        captureArtworkFixture("wallet-icons-market-en")
        click("Copy trading Lock hash", scroll = true)
        compose.onNodeWithText("Copy trading Lock hash").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Copied"))
        val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        assertEquals(feeLock, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        click("Fund trading fees", scroll = true)
        fill("CKB per fee Cell", "30")
        fill("Number of fee Cells", "4")
        click("Review transaction")
        val funded = sign(Action.MARKET_FUND, feeLock, expectedAmount = "12000000000")
        receipt(funded, "trading fee Cells certified") { it.certified != null }
        backFromMarketTrade()
        await("120 CKB available for trading fees") { it.cachedMarketFeeBalance?.shannons == "12000000000" }

        fun quoteSwap(): JSONObject {
            click("Review swap", scroll = true)
            fill("Sell amount in BASE atoms", "100")
            fill("Slippage limit in basis points", "0")
            click("Review transaction")
            val reviewed = reviewedPlan(Action.MARKET_SWAP)
            val terms = reviewed.getJSONObject("terms")
            assertEquals("100", terms.getString("amount"))
            assertEquals("99", terms.getString("expected"))
            assertEquals("99", terms.getString("minimum"))
            return reviewed
        }
        quoteSwap()
        val swap = sign(Action.MARKET_SWAP, amm.name)
        val applied = receipt(swap, "trade applied on Stem") { it.certified != null && it.marketOutcome == "applied" }
        milestone("Accepted")
        milestone("Certified")
        backFromMarketTrade()
        marketSnapshot(amm, "verified AMM after swap") {
            it.height >= checkNotNull(applied.certified) && it.inventory == listOf("19900", "20099") &&
                it.pool == listOf("1000100", "999901")
        }
        val quote = quoteSwap()
        val stale = quote.getString("id")
        marketEvent("walletDevnetMarketQuote", stale)
        val moved = hostFile("markets", stale).trim().toLong()
        await("competing swap finality") { (it.stemHead ?: 0) >= moved }
        assertEquals(stale, sign(Action.MARKET_SWAP, amm.name))
        val rejected = receipt(stale, "stale quote charged the fee and rejected the swap") {
            it.certified != null && it.marketOutcome == "rejected"
        }
        assertEquals(ReceiptPhase.CERTIFIED, rejected.phase)
        assertTrue(checkNotNull(rejected.certified) > moved)
        compose.onNodeWithText("The market command was rejected. The trading fee was charged.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Trade rejected").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("wallet-milestone:Certified").assertDoesNotExist()
        captureArtworkFixture("wallet-market-rejected-en")
        val previousLocale = AppCompatDelegate.getApplicationLocales()
        try {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans")) }
            compose.onNodeWithText("交易被拒绝").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("重新报价").assertIsDisplayed()
            captureArtworkFixture("wallet-market-rejected-zh")
        } finally {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(previousLocale) }
        }
        val previousReceipts = compose.runOnUiThread { model.activeReceipts().map(Receipt::id) }
        click("Start a fresh quote", scroll = true)
        compose.onNodeWithTag("wallet-field:Sell amount in BASE atoms").assertTextContains("100")
        compose.onNodeWithTag("wallet-field:Slippage limit in basis points").assertTextContains("0")
        compose.onNodeWithTag("wallet-field:Fee in CKB").assertTextContains("0.001")
        captureArtworkFixture("wallet-market-fresh-form-en")
        click("Review transaction")
        val fresh = reviewedPlan(Action.MARKET_SWAP)
        assertNotEquals(stale, fresh.getString("id"))
        val freshTerms = fresh.getJSONObject("terms")
        assertEquals("100", freshTerms.getString("amount"))
        assertEquals("96", freshTerms.getString("expected"))
        assertEquals("96", freshTerms.getString("minimum"))
        assertEquals(previousReceipts, compose.runOnUiThread { model.activeReceipts().map(Receipt::id) })
        click("Edit transaction", scroll = true)
        click("Receipt", scroll = true)
        assertEquals(stale, compose.runOnUiThread { model.displayedReceipt()?.id })
        marketEvent("walletDevnetMarketRejected", stale, rejected)
        backFromMarketTrade()
        marketSnapshot(amm, "rejected swap preserved the wallet inventory") {
            it.height >= checkNotNull(rejected.certified) && it.inventory == listOf("19900", "20099") &&
                it.pool.firstOrNull() == "1020100"
        }

        click(amm.name, scroll = true)
        click(clob.name)
        marketSnapshot(clob, "seeded CLOB") {
            it.canTrade && it.orders.any { order -> order.ask && order.price == "101" && order.size == "10" }
        }
        click("Place limit order", scroll = true)
        fill("Size in BASE atoms", "12")
        fill("Limit in QUOTE atoms per BASE atom", "105")
        click("Review transaction")
        val orderQuote = reviewedPlan(Action.MARKET_PLACE).getJSONObject("terms")
        assertEquals("1260", orderQuote.getString("collateral"))
        assertEquals("10", orderQuote.getString("filled"))
        assertEquals("2", orderQuote.getString("resting"))
        val placed = sign(Action.MARKET_PLACE, clob.name)
        val placedReceipt = receipt(placed, "certified partial fill and resting order") { it.certified != null && it.marketOutcome == "applied" }
        backFromMarketTrade()
        val book = marketSnapshot(clob, "two base atoms still resting after the partial fill") {
            it.inventory == listOf("10010", "98780") && it.orders.any { order -> order.mine && order.price == "105" && order.size == "2" }
        }
        val remainder = book.orders.single { it.mine }
        val bids = compose.onNodeWithTag("market-depth-bids").performScrollTo()
        val asks = compose.onNodeWithTag("market-depth-asks")
        val bidBounds = bids.fetchSemanticsNode().boundsInRoot
        val askBounds = asks.fetchSemanticsNode().boundsInRoot
        marketEvent("walletDevnetMarketDepth", placed, placedReceipt)
        var height = book.height
        compose.waitUntil(conditionDescription = "certified book updates without a shifted viewport", timeoutMillis = timeout) {
            val snapshot = compose.runOnUiThread { model.cachedMarket(clob) }
            if (snapshot == null || snapshot.height <= height) return@waitUntil false
            height = snapshot.height
            assertEquals(bidBounds, bids.fetchSemanticsNode().boundsInRoot)
            assertEquals(askBounds, asks.fetchSemanticsNode().boundsInRoot)
            val prices = snapshot.orders.map(MarketOrder::price)
            prices.containsAll(listOf("96", "95", "94"))
        }
        captureArtworkFixture("wallet-market-orderbook-en")
        click("Cancel open order", scroll = true)
        click("#${remainder.id} · 2 @ 105")
        click("Review transaction")
        val cancelTerms = reviewedPlan(Action.MARKET_CANCEL).getJSONObject("terms")
        assertEquals(remainder.id, cancelTerms.getString("order"))
        assertEquals("2", cancelTerms.getString("size"))
        val canceled = sign(Action.MARKET_CANCEL, clob.name)
        val cancelReceipt = receipt(canceled, "certified cancellation") { it.certified != null && it.marketOutcome == "applied" }
        milestone("Certified")
        marketEvent("walletDevnetMarketCheckpoint", canceled, cancelReceipt)
        receipt(canceled, "CKB checkpoint covers the market execution") { (it.checkpoint ?: 0) >= checkNotNull(cancelReceipt.certified) }
        milestone("Checkpointed")
        backFromMarketTrade()
        marketSnapshot(clob, "cancellation refunded only the unfilled order") {
            it.height >= checkNotNull(cancelReceipt.certified) && it.orders.none { order -> order.id == remainder.id } &&
                it.inventory == listOf("10010", "98990")
        }
        click("Return trading fees", scroll = true)
        fill("CKB to return to this wallet", "10")
        click("Review transaction")
        val swept = sign(Action.MARKET_SWEEP, stem, expectedAmount = "1000000000")
        receipt(swept, "fee capacity returned to the Stem Lock") { it.certified != null }
        backFromMarketTrade()
        await("trading fee debits and return") { it.cachedMarketFeeBalance?.shannons == "10999500000" }

        val anchoredRejection = receipt(stale, "CKB checkpoint covers the rejected swap") { it.checkpoint != null }
        assertEquals(ReceiptPhase.CHECKPOINTED, anchoredRejection.phase)
        assertEquals("rejected", anchoredRejection.marketOutcome)
        compose.navigateUp("Assets", scroll = true)
        tab("activity")
        compose.onNodeWithTag("wallet-activity").performScrollToNode(hasTestTag("receipt-$stale"))
        compose.onNodeWithTag("receipt-$stale").assertIsDisplayed()
            .assert(hasText("Checkpointed") and hasText("Trade rejected"))

        val actions = listOf("Fee funding $funded", "AMM swap $swap", "AMM rejected swap $stale",
            "CLOB place $placed", "CLOB cancel $canceled", "Fee return $swept")
        marketEvent("walletDevnetTransactions", actions.joinToString("\n"))
    }

    private fun marketSnapshot(market: MarketRoute, stage: String, predicate: (MarketSnapshot) -> Boolean): MarketSnapshot {
        await(stage) { it.cachedMarket(market)?.let(predicate) == true }
        return compose.runOnUiThread { checkNotNull(model.cachedMarket(market)) }
    }

    private fun reviewedPlan(action: Action): JSONObject {
        await("${action.caption} terms") { !it.busy && it.plan?.action == action }
        return compose.runOnUiThread { checkNotNull(model.plan).review }
    }

    private fun backFromMarketTrade() {
        click("Back", scroll = true)
    }

    private fun marketEvent(name: String, id: String, receipt: Receipt? = null) {
        val value = if (receipt == null) id else "$id ${checkNotNull(receipt.certified)}"
        fixtureEvent(name, value)
    }

    @Test
    fun stakingAndDelegationFollowCheckpointedRegistryApplications() {
        val profile = connect(requireBridge = false)
        assertNotNull(profile.optJSONObject("staking"))
        assertNotNull(profile.optJSONObject("checkpoint") ?: profile.optJSONObject("bridge"))
        val genesis = profile.getJSONObject("stem").getString("genesis")
        fixtureEvent("walletDevnetStakeReady", genesis)
        val parameters = JSONObject(hostFile("staking", genesis))
        val validator = parameters.getString("validator")
        val incumbent = parameters.getString("incumbent")
        val blocks = parameters.getLong("blocks_per_epoch")
        val beneficiary = NativeWallet.json("account", profile, TEST_PHRASE.toByteArray()).getString("ckb")
        tab("assets")
        await("CKB funding for the wallet") { it.ckbBalance?.shannons?.toLongOrNull()?.let { n -> n >= 600_000_000_000L } == true }
        compose.onNodeWithTag("wallet-balance-details-stem").performScrollTo().performClick()
        compose.onNodeWithTag("balance-details-stem").assertExists()
        compose.onNodeWithTag("balance-staking").assertDoesNotExist()
        click("Done")
        captureArtworkFixture("staking-entry-100-en") {
            compose.onNodeWithTag("wallet-balance-details-ckb").performScrollTo().performClick()
            compose.onNodeWithTag("balance-staking").performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithTag("balance-staking").performClick()
        expectSigningStake("0 CKB", "0 CKB", "0 CKB")
        waitForStakeText("250 / 0 CKB")

        click("Register validator", scroll = true)
        fill("Validator Ed25519 public key", validator)
        fill("Amount in CKB", "400")
        val activation = compose.runOnUiThread { checkNotNull(model.stemHead) / blocks + 2 }
        fill("Activation epoch", activation.toString())
        fill("Commission in basis points", "0")
        click("Prepare validator digest")
        await("the validator registration digest") { !it.busy && it.stakeChallenge?.request != null }
        val challenge = compose.runOnUiThread { checkNotNull(model.stakeChallenge) }
        val request = Base64.encodeToString(checkNotNull(challenge.request).toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP)
        fixtureEvent("walletDevnetStakeRequest", "${challenge.value} $request")
        fill("Validator signature", hostFile("staking", challenge.value).trim())
        val registered = submitStake(Action.STAKE_REGISTER, validator, beneficiary, 400)
        backFromStake()
        expectSigningStake("400 CKB", "0 CKB", "0 CKB")
        val increase = run {
            click("Increase validator bond", scroll = true)
            fill("Amount in CKB", "50")
            submitStake(Action.STAKE_INCREASE, validator, beneficiary, 50)
        }
        backFromStake()
        expectSigningStake("450 CKB", "0 CKB", "0 CKB")

        compose.onNode(hasClickAction() and hasAnyAncestor(hasTestTag("wallet-stake-validator-select")))
            .performScrollTo().performClick()
        val incumbentLabel = "${incumbent.take(10)}…${incumbent.takeLast(6)}"
        click(incumbentLabel)
        click("Delegate CKB", scroll = true)
        fill("Amount in CKB", "100")
        val delegated = submitStake(Action.DELEGATE, incumbent, beneficiary, 100)
        val identity = JSONObject(checkNotNull(delegated.stake)).getString("identity")
        backFromStake()
        expectSigningStake("450 CKB", "100 CKB", "0 CKB")
        val rewards = if (profile.getJSONObject("staking").optBoolean("rewards")) claimStakeRewards(delegated.id, beneficiary)
            else emptyList()
        val ownedDelegation = "wallet-owned-delegation-$identity"
        awaitStakePositionAction("Reduce this delegation", ownedDelegation)
        fill("Amount in CKB", "35")
        val reduced = submitStake(Action.DELEGATE_REDUCE, incumbent, beneficiary, 35, identity)
        backFromStake()
        expectSigningStake("450 CKB", "65 CKB", "35 CKB")
        compose.onNodeWithTag("wallet-stake-refresh").performScrollTo()
        val refresh = compose.onNodeWithTag("wallet-stake-refresh")
        compose.waitUntil(timeout) {
            runCatching { !refresh.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled) }.getOrDefault(false)
        }
        refresh.performClick()
        expectSigningStake("450 CKB", "65 CKB", "35 CKB")
        val unlock = hostFile("staking", "${reduced.id}-unlock").trim().toLong()
        expectStakeWithdrawal("Withdrawable at CKB block $unlock", ownedDelegation)
        compose.onNode(hasText("Withdraw unbonded delegation") and hasAnyAncestor(hasTestTag(ownedDelegation)))
            .performScrollTo().assertIsNotEnabled()
        captureArtworkFixture("staking-withdrawal-locked-100-en")
        compose.onNodeWithTag("wallet-stake-refresh").performScrollTo()
        captureArtworkFixture("staking-portfolio-100-en")
        val locale = AppCompatDelegate.getApplicationLocales()
        try {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("zh-Hans")) }
            compose.onNodeWithText("你的验证者保证金").performScrollTo().assertIsDisplayed()
            expectStakeWithdrawal("到 CKB 区块 $unlock 后可提取", ownedDelegation)
            compose.onNode(hasText("到 CKB 区块 $unlock 后可提取") and hasAnyAncestor(hasTestTag(ownedDelegation))).performScrollTo()
            captureArtworkFixture("staking-withdrawal-locked-100-zh")
            compose.onNodeWithTag("wallet-stake-refresh").performScrollTo()
            captureArtworkFixture("staking-portfolio-100-zh")
        } finally {
            compose.runOnUiThread { AppCompatDelegate.setApplicationLocales(locale) }
        }
        val rewardBalance = if (rewards.isEmpty()) null else "0 CKB"
        verifyWatchedStaking(beneficiary, "450 CKB", "65 CKB", "35 CKB", rewardBalance, "positions",
            withdrawalStatus = "Withdrawable at CKB block $unlock")
        val unrelated = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", 1),
            TEST_PHRASE.toByteArray()).getString("ckb")
        verifyWatchedStaking(unrelated, "0 CKB", "0 CKB", "0 CKB", rewardBalance)

        fun openUnbond() = awaitStakePositionAction("Withdraw unbonded delegation", ownedDelegation)
        compose.runOnUiThread {
            model.review(Action.DELEGATE_WITHDRAW, incumbent, "0", FEE, stakeForm = StakeForm(identity = identity))
        }
        await("CKB maturity is enforced before review", allowError = true) {
            !it.busy && it.plan == null && it.error?.contains("Position is locked until CKB block $unlock") == true
        }
        compose.runOnUiThread { model.dismissError() }
        fixtureEvent("walletDevnetStakeUnbond", reduced.id)
        val mature = hostFile("staking", reduced.id).trim().toLong()
        assertEquals(unlock, mature)
        await("the delegation has reached its CKB delay") { (it.ckbIndex?.height ?: 0) >= mature }
        expectStakeWithdrawal("Ready to withdraw · CKB block $mature", ownedDelegation)
        compose.onNode(hasText("Withdraw unbonded delegation") and hasAnyAncestor(hasTestTag(ownedDelegation)))
            .performScrollTo().assertIsEnabled()
        captureArtworkFixture("staking-withdrawal-ready-100-en")
        openUnbond()
        val returned = submitStake(Action.DELEGATE_WITHDRAW, incumbent, beneficiary, 0, identity)
        assertEquals("3500000000", JSONObject(checkNotNull(returned.stake)).getString("returned"))
        milestone("Settled")
        backFromStake()
        expectSigningStake("450 CKB", "65 CKB", "0 CKB")

        click("Request validator exit", scroll = true)
        val leave = compose.runOnUiThread { checkNotNull(model.stemHead) / blocks + 2 }
        fill("Exit epoch", leave.toString())
        val exited = submitStake(Action.STAKE_EXIT, validator, beneficiary, 0)
        backFromStake()
        val ownedValidator = "wallet-owned-validator-$validator"
        val bondUnlock = hostFile("staking", "${exited.id}-unlock").trim().toLong()
        expectStakeWithdrawal("Withdrawable at CKB block $bondUnlock", ownedValidator)
        compose.onNode(hasText("Withdraw validator bond") and hasAnyAncestor(hasTestTag(ownedValidator)))
            .performScrollTo().assertIsNotEnabled()
        fixtureEvent("walletDevnetStakeRetired", exited.id)
        val retired = hostFile("staking", exited.id).trim().toLong()
        assertEquals(bondUnlock, retired)
        await("the retired Stake Cell has reached its CKB delay") { (it.ckbIndex?.height ?: 0) >= retired }
        expectStakeWithdrawal("Ready to withdraw · CKB block $retired", ownedValidator)
        awaitStakePositionAction("Withdraw validator bond", ownedValidator)
        val withdrawn = submitStake(Action.STAKE_WITHDRAW, validator, beneficiary, 0)
        assertTrue(JSONObject(checkNotNull(withdrawn.stake)).getString("returned").toLong() > 45_000_000_000L)
        milestone("Settled")
        backFromStake()
        expectSigningStake("0 CKB", "65 CKB", "0 CKB")
        waitForStakeText("250 / 65 CKB")
        val transactions = listOf("Validator register ${registered.id}", "Validator increase ${increase.id}", "Delegate ${delegated.id}",
            "Reduce ${reduced.id}", "Unbond ${returned.id}", "Validator exit ${exited.id}", "Validator withdraw ${withdrawn.id}")
        fixtureEvent("walletDevnetTransactions", (transactions + rewards).joinToString("\n"))
    }

    private fun claimStakeRewards(delegation: String, ckb: String): List<String> {
        val epoch = JSONObject(hostFile("staking", delegation)).getLong("epoch")
        val amount = "35750000000"
        click("Stake rewards", scroll = true)
        click("Reward options", scroll = true)
        compose.onNodeWithText("Import a rewards file").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Find recent rewards").performScrollTo()
        captureArtworkFixture("wallet-icons-rewards-en")
        click("Find recent rewards", scroll = true)
        await("the certified validator and delegation rewards were discovered") {
            !it.busy && it.rewardDiscovery?.bundle?.positions == 2
        }
        val discovered = compose.runOnUiThread { checkNotNull(model.rewardBundle) }
        val epochs = JSONArray(discovered.encodedEpochs)
        assertEquals(1, epochs.length())
        assertEquals(epoch, epochs.getJSONObject(0).getLong("epoch"))
        val subjects = epochs.getJSONObject(0).getJSONArray("subjects")
        assertEquals(setOf("validator", "delegation"), (0 until subjects.length()).map { subjects.getJSONObject(it).getString("kind") }.toSet())

        click("Review accrual", scroll = true)
        val accruing = reviewedPlan(Action.STAKE_ACCRUE)
        assertEquals("0", accruing.getString("balance"))
        assertEquals(amount, accruing.getString("earnings"))
        assertEquals(amount, accruing.getString("amount"))
        assertEquals(ckb, accruing.getString("recipient"))
        click("Submit")
        val accrual = accruing.getString("id")
        receipt(accrual, "reward accrual execution") { it.certified != null }
        milestone("Accepted")
        milestone("Certified", ongoing = true)
        fixtureEvent("walletDevnetRewardAccrued", accrual)
        click("Back", scroll = true)
        await("the accrued reward balance includes both positions") { it.cachedStakeRewardBalance?.shannons == amount }
        verifyWatchedStaking(ckb, "450 CKB", "100 CKB", "0 CKB", "357.5 CKB", "rewards")

        compose.runOnUiThread { model.reviewRewards(Action.STAKE_ACCRUE, discovered.encodedEpochs) }
        await("a claimed proof cannot be reviewed again", allowError = true) {
            !it.busy && it.plan == null && it.error?.contains("already claimed", ignoreCase = true) == true
        }
        click("Find recent rewards", scroll = true)
        await("reward discovery excludes paid claims") { !it.busy && it.rewardDiscovery?.bundle == null && it.rewardDiscovery != null }
        compose.onNodeWithText("No unclaimed rewards in the checked epochs").performScrollTo().assertIsDisplayed()
        awaitStakePositionAction("Review accrued CKB payout")
        val plan = reviewedPlan(Action.STAKE_REDEEM)
        assertEquals(amount, plan.getString("balance"))
        assertEquals("0", plan.getString("earnings"))
        assertEquals(amount, plan.getString("amount"))
        assertEquals(ckb, plan.getString("recipient"))
        click("Submit")
        val redeem = plan.getString("id")
        val burned = receipt(redeem, "reward redemption execution") { it.certified != null && it.withdrawalTicket != null }
        fixtureEvent("walletDevnetRewardWithdrawal", "$redeem ${checkNotNull(burned.certified)}")
        val checkpointed = receipt(redeem, "checkpoint covers the reward redemption") { it.checkpoint != null }
        assertTrue(checkNotNull(checkpointed.checkpoint) >= checkNotNull(checkpointed.certified))
        milestone("Certified")
        milestone("Checkpointed", ongoing = true)
        click("Payout options", scroll = true)
        fill("CKB payout fee", FEE)
        click("Pay out on CKB")
        val payout = sign(Action.VAULT_PAYOUT, ckb, expectedAmount = amount)
        val delivered = receipt(payout, "confirmed CKB Vault reward payout") { it.ckbConfirmed && it.settled }
        assertEquals(redeem, delivered.sourceReceipt)
        assertEquals(burned.withdrawalTicket, delivered.withdrawalTicket)
        milestone("Settled")
        click("Open Stem withdrawal", scroll = true)
        receipt(redeem, "reward redemption linked to its CKB release") { it.releaseHash == payout && it.settled }
        milestone("Certified")
        milestone("Checkpointed")
        milestone("Settled")
        click("Back", scroll = true)
        compose.waitUntil(conditionDescription = "the authenticated accrued balance returns to zero", timeoutMillis = timeout) {
            compose.onAllNodes(hasTestTag("animated-balance-value") and hasText("0 CKB")).fetchSemanticsNodes().size == 1
        }
        click("Staking", scroll = true)
        return listOf("Reward accrual $accrual", "Reward redemption $redeem", "Reward payout $payout")
    }

    private fun submitStake(action: Action, validator: String, owner: String, ckb: Long, identity: String? = null): Receipt {
        click("Review transaction")
        val details = reviewedPlan(action).getJSONObject("stake")
        assertEquals(validator, details.getString("validator"))
        assertEquals(owner, details.getString("owner_address"))
        if (identity != null) assertEquals(identity, details.getString("identity"))
        val id = sign(action, validator, expectedAmount = (ckb * 100_000_000L).toString())
        val certified = receipt(id, "Registry transition certified and checkpointed") {
            it.ckbConfirmed && it.certified != null && (it.checkpoint ?: 0) >= checkNotNull(it.certified)
        }
        milestone("CKB confirmed")
        milestone("Certified")
        milestone("Checkpointed")
        return certified
    }

    private fun verifyWatchedStaking(address: String, bonded: String, delegated: String, unbonding: String,
        rewards: String?, screenshot: String? = null, withdrawalStatus: String? = null) {
        val name = if (bonded == "0 CKB") "Other CKB address" else "Watched treasury"
        fun watchedKey(wallet: WalletModel) = wallet.watchedAccounts.singleOrNull {
            it.address == address && it.belongsTo(wallet.profile)
        }?.key
        if (compose.runOnUiThread { watchedKey(model) == null }) {
            compose.runOnUiThread { model.addWatchedAccount(name, RecipientChain.CKB, address) }
            await("the read-only staking address is saved") { !it.busy && watchedKey(it) != null }
        }
        val key = compose.runOnUiThread { checkNotNull(watchedKey(model)) }
        compose.runOnUiThread { model.openWatchedAccount(key) }
        await("the read-only staking address opens") { !it.busy && it.watchSession?.entry?.key == key }
        try {
            click("CKB staking and delegation", scroll = true)
            for ((field, value) in listOf("bonded" to bonded, "delegated" to delegated, "unbonding" to unbonding)) {
                val amount = hasText(value) and hasAnyAncestor(hasTestTag("watch-stake-$field"))
                compose.waitUntil(conditionDescription = "watched staking $field shows $value", timeoutMillis = timeout) {
                    compose.onAllNodes(amount).fetchSemanticsNodes().size == 1
                }
                compose.onNode(amount).assertIsDisplayed()
            }
            if (rewards != null) {
                val amount = hasTestTag("watch-stake-rewards") and hasText(rewards)
                compose.waitUntil(conditionDescription = "the watched reward proof yields $rewards", timeoutMillis = timeout) {
                    compose.onAllNodes(amount).fetchSemanticsNodes().size == 1
                }
            }
            if (bonded == "0 CKB") {
                compose.onNodeWithText("No validator bonds at this address.").assertIsDisplayed()
                compose.onNodeWithText("No delegation positions at this address.").assertIsDisplayed()
            }
            compose.onNodeWithText("Register validator").assertDoesNotExist()
            compose.onNodeWithText("Reduce this delegation").assertDoesNotExist()
            compose.onNodeWithText("Review accrued CKB payout").assertDoesNotExist()
            compose.onNodeWithText("Withdraw unbonded delegation").assertDoesNotExist()
            if (withdrawalStatus != null) {
                compose.onNodeWithTag("watch-stake").performScrollToNode(hasText(withdrawalStatus))
                compose.onNodeWithText(withdrawalStatus).assertIsDisplayed()
            }
            screenshot?.let { captureArtworkFixture("watch-stake-$it") }
        } finally {
            compose.runOnUiThread { model.stopWatching() }
        }
        compose.onNodeWithTag("read-only-wallet").assertDoesNotExist()
    }

    private fun waitForStakeText(text: String) {
        compose.waitUntil(conditionDescription = text, timeoutMillis = timeout) {
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1
        }
    }

    private fun expectSigningStake(bonded: String, delegated: String, unbonding: String) {
        for ((field, value) in listOf("bonded" to bonded, "delegated" to delegated, "unbonding" to unbonding)) {
            val match = hasText(value) and hasAnyAncestor(hasTestTag("wallet-stake-$field"))
            compose.waitUntil(conditionDescription = "signing staking $field shows $value", timeoutMillis = timeout) {
                compose.onAllNodes(match).fetchSemanticsNodes().size == 1
            }
        }
    }

    private fun backFromStake() {
        click("Back", scroll = true)
    }

    private fun awaitStakePositionAction(label: String, ancestor: String? = null) {
        val action = hasText(label) and hasClickAction()
        val node = compose.onNode(if (ancestor == null) action else action and hasAnyAncestor(hasTestTag(ancestor)))
        compose.waitUntil(conditionDescription = label, timeoutMillis = timeout) {
            runCatching { !node.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled) }.getOrDefault(false)
        }
        node.performScrollTo().assertIsEnabled().performClick()
    }

    private fun expectStakeWithdrawal(label: String, ancestor: String) {
        val status = hasText(label) and hasAnyAncestor(hasTestTag(ancestor))
        compose.waitUntil(conditionDescription = label, timeoutMillis = timeout) {
            compose.onAllNodes(status).fetchSemanticsNodes().size == 1
        }
    }

    private fun fixtureEvent(name: String, value: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString(name, value) })
    }

    private fun hostFile(scenario: String, source: String): String {
        val file = File(instrumentation.targetContext.filesDir, "wallet-devnet-$scenario-$source.json")
        compose.waitUntil(conditionDescription = "fixture data for $scenario", timeoutMillis = timeout) { file.isFile }
        return file.readText().also { file.delete() }
    }

    private fun checkMessageReview(action: Action, payload: String, sender: String, receiver: String): JSONObject {
        await("authenticated ${action.caption} review") { !it.busy && it.plan?.action == action }
        val review = compose.runOnUiThread { checkNotNull(model.plan).review }
        val message = review.getJSONObject("intercell")
        assertEquals(payload, message.getString("payload"))
        assertEquals(sender, message.getString("sender"))
        assertEquals(receiver, message.getString("receiver"))
        return review
    }

    private fun verifyIntercellMessage(id: String, inbound: Boolean, payload: String, sender: String, receiver: String) {
        click(if (inbound) "Stem inbox" else "Stem outbox", scroll = true)
        fill("Intercell message ID", id)
        click("Verify message", scroll = true)
        await("certified message payload") {
            !it.busy && it.messageProof?.optBoolean("found") == true && it.messageProof?.getString("payload") == payload
        }
        val proof = compose.runOnUiThread { checkNotNull(model.messageProof) }
        assertEquals(sender, proof.getString("sender"))
        assertEquals(receiver, proof.getString("receiver"))
        compose.onNodeWithText("Certified message").performScrollTo().assertIsDisplayed()
    }

    private fun messageReviewRejected(reason: String) {
        await("Intercell review rejected", allowError = true) { !it.busy && it.error != null }
        compose.runOnUiThread {
            assertEquals(null, model.plan)
            assertTrue(checkNotNull(model.error).contains(reason, ignoreCase = true))
            model.dismissError()
        }
    }

    private fun connect(requireBridge: Boolean = true, picker: TestDocumentPicker? = null, language: State<String>? = null): JSONObject {
        val arguments = InstrumentationRegistry.getArguments()
        val encoded = arguments.getString("stemWalletProfile")
        assumeTrue(!encoded.isNullOrBlank())
        assertEquals("org.stem.wallet.dev.acceptance", instrumentation.targetContext.packageName)
        val profile = JSONObject(Base64.decode(checkNotNull(encoded), Base64.URL_SAFE).toString(Charsets.UTF_8))
        val ckbProfile = profile.getJSONObject("ckb")
        assertEquals("ckt", ckbProfile.getString("hrp"))
        val fixtureHosts = setOf("127.0.0.1", "10.0.2.2")
        assertTrue(URI(ckbProfile.getString("rpc")).host in fixtureHosts)
        assertTrue(profile.getJSONObject("stem").getString("host") in fixtureHosts)
        if (requireBridge) assertNotNull(profile.optJSONObject("bridge"))
        timeout = (arguments.getString("stemWalletTimeout")?.toLongOrNull() ?: 240L) * 1000
        val activity = compose.activity
        model = compose.runOnUiThread { ViewModelProvider(activity)[WalletModel::class.java] }
        compose.runOnUiThread {
            if (arguments.getString("stemShowcaseScreens") == "true") activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (picker != null) activity.setContent {
                val base = LocalConfiguration.current
                val tag = language?.value
                val configuration = remember(base, tag) {
                    if (tag == null) base else Configuration(base).apply { setLocales(LocaleList.forLanguageTags(tag)) }
                }
                val resources = if (tag == null) LocalResources.current
                    else remember(configuration) { activity.createConfigurationContext(configuration).resources }
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker,
                    LocalConfiguration provides configuration, LocalResources provides resources) {
                    StemTheme { Wallet(model) }
                }
            }
        }
        restoreAndConnect(profile)
        return profile
    }

    private fun custody(label: String) {
        compose.waitUntil(conditionDescription = label, timeoutMillis = timeout) {
            compose.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1
        }
    }

    private data class BridgeTransactions(val deposit: String, val withdrawal: String, val payout: String)

    private fun bridgeRoundTrip(stem: String, ckbRecipient: String, asset: BridgeToken? = null): BridgeTransactions {
        click("Deposit to Stem", scroll = true)
        fill("Stem recipient", stem)
        if (asset != null) fill("Amount in ${asset.symbol}", "900")
        val capacityLabel = if (asset == null) "Amount in CKB" else "Carried capacity in CKB"
        fill(capacityLabel, AMOUNT)
        fill("Fee in CKB", FEE)
        click("Review transaction")
        val deposit = sign(Action.DEPOSIT, stem, asset, "900", "300")
        receipt(deposit, "CKB deposit confirmation and authenticated Stem mint") {
            it.ckbConfirmed && it.certified != null && it.settled
        }
        milestone("CKB confirmed")
        milestone("Certified")
        milestone("Settled")
        backFromTransfer()
        if (asset != null) tokenBalances(asset, "300", "900")

        click("Withdraw to CKB", scroll = true)
        fill("CKB recipient", ckbRecipient)
        if (asset != null) fill("Amount in ${asset.symbol}", "525")
        fill(capacityLabel, AMOUNT)
        fill("Fee in CKB", FEE)
        click("Review transaction")
        val withdrawal = sign(Action.WITHDRAW, ckbRecipient, asset, "525", "375")
        receipt(withdrawal, "Stem burn certification") { it.certified != null && it.withdrawalTicket != null }
        milestone("Certified", ongoing = true)
        val anchored = receipt(withdrawal, "confirmed CKB checkpoint") { it.checkpoint != null }
        assertTrue(checkNotNull(anchored.checkpoint) >= checkNotNull(anchored.certified))
        milestone("Checkpointed", ongoing = true)
        click("Payout options", scroll = true)
        fill("CKB payout fee", FEE)
        click("Pay out on CKB")
        val payout = sign(Action.VAULT_PAYOUT, ckbRecipient, asset, "525")
        val paid = receipt(payout, "CKB Vault payout") { it.ckbConfirmed && it.settled }
        assertEquals(withdrawal, paid.sourceReceipt)
        assertEquals(anchored.withdrawalTicket, paid.withdrawalTicket)
        milestone("Settled")
        click("Open Stem withdrawal", scroll = true)
        val settled = receipt(withdrawal, "linked withdrawal settlement") { it.settled && it.releaseHash == payout }
        assertEquals(ReceiptPhase.SETTLED, settled.phase)
        milestone("Certified")
        milestone("Checkpointed")
        milestone("Settled")
        if (asset != null) assertEquals(asset.id, paid.token?.id)
        backFromTransfer()
        return BridgeTransactions(deposit, withdrawal, payout)
    }

    private fun tokenBalances(asset: BridgeToken, ckb: String, stem: String) {
        fun amount(chain: String, units: String) = compose.onAllNodes(hasText("$units ${asset.symbol}") and
            hasAnyAncestor(hasTestTag("wallet-bridge-asset-$chain")))
        compose.waitUntil(conditionDescription = "${asset.symbol} balances $ckb on CKB and $stem on Stem", timeoutMillis = timeout) {
            amount("ckb", ckb).fetchSemanticsNodes().size == 1 && amount("stem", stem).fetchSemanticsNodes().size == 1
        }
    }

    private fun restoreAndConnect(profile: JSONObject) {
        if (compose.runOnUiThread { model.exists }) {
            fill("Password", TEST_PASSWORD)
            click("Unlock")
        } else {
            click("Restore wallet")
            click("Use recovery phrase")
            fill("Recovery phrase", TEST_PHRASE)
            fill("Password · 12 characters minimum", TEST_PASSWORD)
            fill("Confirm password", TEST_PASSWORD)
            click("Restore wallet")
        }
        await("wallet restore") { it.unlocked && !it.busy }
        tab("settings")
        compose.onNodeWithTag("settings-network").performScrollTo().performClick()
        click("Import network profile", scroll = true)
        fill("Paste network profile", profile.toString())
        click("Verify and save profile", scroll = true)
        await("network identity checks") { !it.busy && it.account != null && it.profile?.toString() == profile.toString() }
        compose.navigateUp("More")
    }

    private fun rejectForeignAddress(chain: RecipientChain, address: String) {
        val original = compose.runOnUiThread { model.activeReceipts().map(Receipt::id) }
        val other = if (chain == RecipientChain.CKB) RecipientChain.STEM else RecipientChain.CKB
        fill("${chain.label} recipient", address)
        compose.onNodeWithText("Review transaction").assertIsNotEnabled()
        compose.onNodeWithText("This is a ${other.label} address. Enter a ${chain.label} address for this payment.")
            .performScrollTo().assertIsDisplayed()
        compose.runOnUiThread {
            assertEquals(null, model.plan)
            assertEquals(original, model.activeReceipts().map(Receipt::id))
        }
    }

    private fun sign(action: Action, recipient: String, asset: BridgeToken? = null, units: String? = null,
        change: String? = null, expectedAmount: String = SHANNONS, spore: SporeIdentity? = null): String {
        await("${action.caption} review") { !it.busy && it.plan?.action == action }
        val plan = compose.runOnUiThread { checkNotNull(model.plan) }
        assertEquals(recipient, plan.recipient)
        if (!action.marketTrade) assertEquals(expectedAmount, plan.review.getString("amount"))
        val devnetFee = if (action.spore || action.intercell || action.marketTrade || action.marketFunding || action.staking) "100000" else "1000000"
        assertEquals(devnetFee, plan.review.getString("fee"))
        if (spore != null) assertEquals(spore, SporeIdentity.read(plan.review.getJSONObject("spore")))
        if (asset != null) {
            val token = plan.review.optJSONObject("token")?.let(TokenTransfer::read) ?: checkNotNull(plan.vaultSource?.token)
            assertEquals(asset.id, token.id)
            assertEquals(units, token.amount)
            if (change != null) assertEquals(change, token.change)
        }
        val id = plan.review.getString("id")
        click(if (action.consolidation) "Sign and combine" else "Sign and submit")
        receipt(id, "${action.caption} submission") { it.submitted && model.selectedReceipt == id }
        instrumentation.sendStatus(2, Bundle().apply { putString("walletDevnetSubmission", "${action.caption} $id") })
        return id
    }

    private fun receipt(id: String, stage: String, predicate: (Receipt) -> Boolean): Receipt {
        var observed: Receipt? = null
        await(stage) { wallet ->
            val row = wallet.receipt(id)
            check(row?.rejected == null) { "$stage failed: ${row?.rejected}" }
            if (row != null && predicate(row)) observed = row
            observed != null
        }
        return checkNotNull(observed)
    }

    private fun await(stage: String, allowError: Boolean = false, predicate: (WalletModel) -> Boolean) {
        compose.waitUntil(conditionDescription = stage, timeoutMillis = timeout) {
            compose.runOnUiThread {
                check(allowError || model.error == null) { "$stage failed: ${model.error}" }
                predicate(model)
            }
        }
    }

    private fun tab(name: String) {
        if (name == "bridge") {
            compose.onNodeWithTag("wallet-tab-assets").performClick()
            click("Asset tools", scroll = true)
            click("Bridge", scroll = true)
        } else if (name == "spaces" || name == "apps") {
            compose.onNodeWithTag("wallet-tab-settings").performClick()
            compose.onNodeWithTag("wallet-open-$name").performScrollTo().performClick()
        } else compose.onNodeWithTag("wallet-tab-$name").performClick()
    }

    private fun showReceiveAddress(chain: String, address: String) {
        balanceAction(chain, "Receive")
        compose.onNodeWithText(address).performScrollTo().assertIsDisplayed()
        compose.navigateUp("Assets", scroll = true)
    }

    private fun balanceAction(chain: String, text: String) =
        compose.chooseAssetNetwork(text.lowercase(java.util.Locale.ROOT), chain)

    private fun fill(name: String, value: String) {
        val tag = "wallet-field:$name"
        if (name == "Fee in CKB" && compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty()) {
            click("Change fee", scroll = true)
        }
        compose.onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
    }

    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun backFromTransfer() {
        click("Back", scroll = true)
    }

    private fun milestone(label: String, ongoing: Boolean = false) {
        val complete = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Complete")
        val expected = if (ongoing) complete or SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "In progress")
            else complete
        val step = hasTestTag("wallet-milestone:$label")
        val collapsedHistory = hasText("Status history") and hasClickAction() and
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")
        compose.waitUntil(conditionDescription = "$label receipt milestone", timeoutMillis = 10_000) {
            if (compose.onAllNodes(step).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodes(collapsedHistory).fetchSemanticsNodes().size == 1) {
                val history = compose.onNode(collapsedHistory)
                runCatching { history.performScrollTo().performSemanticsAction(SemanticsActions.OnClick) }
            }
            runCatching { compose.onNode(step and expected).performScrollTo().isDisplayed() }.getOrDefault(false)
        }
    }

    private companion object {
        const val TEST_PHRASE = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val BENEFICIARY_PHRASE = "legal winner thank year wave sausage worth useful legal winner thank yellow"
        const val TEST_PASSWORD = "local-devnet-wallet"
        const val AMOUNT = "500"
        const val SHANNONS = "50000000000"
        const val FEE = "0.01"
    }
}
