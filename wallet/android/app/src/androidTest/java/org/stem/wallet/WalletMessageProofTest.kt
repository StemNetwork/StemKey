package org.stem.wallet

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant

class WalletMessageProofTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun reviewsLiteralRequestAndVerifiesTheExportWithoutAChainTransaction() {
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "message-proof").toFile()
        val app = isolatedApplication(context, root)
        val store = ViewModelStore()
        val picker = TestDocumentPicker()
        val profile = testWalletProfile("Proof test network")
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val password = "Synthetic message proof password"
        try {
            WalletFiles(app).apply {
                create(phrase, password)
                profile(profile)
            }
            val signer = NativeWallet.json("account", profile, phrase)
            val literal = "Support the Paper Horizon exhibition.\n展览凭证 #247  "
            val now = Instant.now().epochSecond
            val request = JSONObject().put("format", "stem-wallet-message-request-v1").put("chain", "stem")
                .put("genesis", profile.getJSONObject("stem").getString("genesis")).put("address", signer.getString("stem"))
                .put("origin", "https://studio.example").put("nonce", "paper_horizon_challenge_247")
                .put("issued_at", now - 10).put("expires_at", now + 270).put("message", literal)
            val model = compose.runOnUiThread {
                val transparent = SystemBarStyle.dark(Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = transparent, navigationBarStyle = transparent)
                testWalletModel(app, store)
            }
            compose.setContent {
                StemTheme {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) { Wallet(model) }
                }
            }
            field("Password", password)
            click("Unlock")
            compose.waitUntil(15_000) { compose.runOnUiThread { model.unlocked && !model.busy } }
            compose.onNodeWithTag("wallet-tab-settings").performClick()
            click("Message proofs")
            compose.onNodeWithText("Review message").assertIsNotEnabled()
            click("Import request")

            val expired = JSONObject(request.toString()).put("issued_at", now - 240).put("expires_at", now - 1)
            field("Request JSON", expired.toString())
            click("Review request")
            waitFor(hasText("This message request has expired", substring = true))
            compose.onNodeWithTag("wallet-message-review").assertDoesNotExist()

            val input = File(root, "request.json").apply { writeText(request.toString()) }
            compose.runOnUiThread { picker.result = Uri.fromFile(input) }
            click("Open request file")
            waitFor(hasTestTag("wallet-message-review"))
            compose.onNodeWithText("https://studio.example").assertIsDisplayed()
            compose.onNodeWithText("The requester supplied this website. Its identity is unverified.").assertIsDisplayed()
            compose.onNodeWithText(literal).assertIsDisplayed()
            compose.onNodeWithText(signer.getString("stem")).performScrollTo().assertIsDisplayed()
            capture("review")
            click("Proof details", scroll = true)
            compose.onNodeWithText(request.getString("nonce")).performScrollTo().assertIsDisplayed()
            click("Sign message")
            waitFor(hasTestTag("wallet-message-signed"))
            capture("signed")

            val output = File(root, "proof.json")
            compose.runOnUiThread { picker.result = Uri.fromFile(output) }
            click("Save proof file", scroll = true)
            waitFor(hasText("File saved"))
            val proof = JSONObject(output.readText())
            assertEquals(literal, proof.getJSONObject("claims").getString("message"))
            click("Done")
            click("Verify proof")
            val altered = JSONObject(proof.toString())
            altered.getJSONObject("claims").put("message", literal.trimEnd())
            field("Proof JSON", altered.toString())
            click("Verify signature")
            waitFor(hasText("Invalid message signature", substring = true))

            compose.runOnUiThread { picker.result = Uri.fromFile(output) }
            click("Open proof file")
            waitFor(hasTestTag("wallet-message-verified"))
            compose.onNodeWithText(literal).assertIsDisplayed()
            capture("verified")
            click("Done")

            click("Write")
            click("CKB")
            field("Message", "Signing account ownership check")
            click("Review message")
            waitFor(hasTestTag("wallet-message-review"))
            compose.onNodeWithText(signer.getString("ckb")).assertIsDisplayed()
            capture("nervos-review")
            click("Sign message")
            waitFor(hasTestTag("wallet-message-signed"))
            assertTrue(compose.runOnUiThread { model.activeReceipts().isEmpty() })
        } finally {
            phrase.fill(0)
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    private fun field(label: String, text: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(text)

    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performClick()
    }

    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemMessageScreens") != "true") return
        compose.waitForIdle()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.filesDir, "message100-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }
}
