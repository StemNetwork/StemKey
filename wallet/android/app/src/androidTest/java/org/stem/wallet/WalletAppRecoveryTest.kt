package org.stem.wallet

import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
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
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID

class WalletAppRecoveryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun restoresAppWorkAndRequiresFreshWebsiteConsent() {
        val fixture = InstrumentationRegistry.getArguments().getString("stemRecoveryFixture")
        assumeTrue(!fixture.isNullOrBlank())
        val payload = JSONObject(Base64.decode(checkNotNull(fixture), Base64.URL_SAFE).toString(Charsets.UTF_8))
        val profile = payload.getJSONObject("profile")
        val request = payload.getJSONObject("request")
        val result = payload.getJSONObject("result").toString()
        profile.put("name", "Recovery devnet")
        profile.getJSONObject("ckb").put("rpc", "https://ckb.invalid")
        profile.getJSONObject("stem").put("host", "stem.invalid")
        val scope = "${profile.getJSONObject("ckb").getString("genesis")}/${profile.getJSONObject("stem").getString("genesis")}"
        val chain = RecipientChain.entries.single { it.profileKey == request.getString("chain") }
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "app-recovery").toFile()
        val source = isolatedApplication(context, File(root, "source"))
        val destination = isolatedApplication(context, File(root, "destination"))
        val sourceStore = ViewModelStore()
        val destinationStore = ViewModelStore()
        val file = File(root, "wallet.stembak")
        val incorrect = File(root, "different-transaction.stembak")
        val exported = File(root, "signed-result.json")
        val picker = TestDocumentPicker()
        val site = AppSite.read("https://studio.example/sign")
        val grant = AppGrant.create(site, scope, AppChoice(0, funding = true))
        val expires = Instant.now().epochSecond + 3600
        val contract = ExternalContract(UUID.randomUUID().toString(), scope, ContractRequestSource.FILE, chain,
            contractAppTitle(request), expires - 7200, request.toString(), null, result = result, account = 0)
        val pendingRequest = JSONObject(request.toString()).put("title", "Review workshop payout")
        val pending = contract.copy(id = UUID.randomUUID().toString(), title = contractAppTitle(pendingRequest), expires = expires,
            content = pendingRequest.toString(), result = null, account = null)
        val website = AppRequest(UUID.randomUUID().toString(), grant.id, AppRequestKind.CONTRACT,
            "Workshop credit signature", expires, request.toString(), signed = result)
        val websitePending = website.copy(id = UUID.randomUUID().toString(), title = "Pending website request", signed = null)
        val book = AppBook(listOf(grant), listOf(website, websitePending), listOf(contract, pending))

        try {
            val sourceFiles = WalletFiles(source)
            sourceFiles.create(phrase, PASSWORD)
            sourceFiles.profile(profile)
            sourceFiles.apps(book)
            lateinit var from: WalletModel
            lateinit var to: WalletModel
            compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                from = testWalletModel(source, sourceStore)
                to = testWalletModel(destination, destinationStore)
            }
            val active = mutableStateOf(from)
            compose.setContent {
                StemTheme { CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) { key(active.value) { Wallet(active.value) } } }
            }
            field("Password", PASSWORD)
            click("Unlock")
            expect { from.unlocked && !from.busy && from.appRequests.size == 2 }
            clickTag("wallet-tab-settings")
            click("Backups & recovery")
            click("Create encrypted backup")
            compose.runOnUiThread { picker.result = Uri.fromFile(file) }
            field("Wallet password", PASSWORD)
            click("Choose where to save")
            expect { from.backupSaved && !from.busy }
            val data = file.readBytes()
            assertTrue(data.toString(Charsets.US_ASCII).startsWith("STEM-WALLET-BACKUP-2\n"))
            assertFalse(data.toString(Charsets.US_ASCII).contains(site.origin))
            WalletBackup.read(data, PASSWORD) { mnemonic, contents, review ->
                assertEquals(2, review.contractRequests)
                assertEquals(1, review.websiteResults)
                assertEquals(listOf(contract, pending), contents.appHistory.contracts)
                assertEquals(website.id, contents.appHistory.websiteResults.single().id)
                assertTrue(contents.appHistory.restore().grants.isEmpty())
                assertTrue(contents.appHistory.restore().requests.isEmpty())
                val badResult = JSONObject(result).put("txId", testHash("7e")).toString()
                val broken = contents.appHistory.copy(contracts = listOf(contract.copy(result = badResult), pending))
                incorrect.writeBytes(WalletBackup.encode(mnemonic, contents.copy(appHistory = broken), PASSWORD))
            }

            compose.runOnUiThread { active.value = to }
            click("Restore wallet")
            click("Restore from backup file")
            compose.runOnUiThread { picker.result = Uri.fromFile(incorrect) }
            click("Choose backup file")
            field("Backup file password", PASSWORD)
            click("Open backup")
            expect { !to.busy && (to.error != null || to.backupReview != null) }
            val rejection = compose.runOnUiThread { to.error }
            assertTrue("Expected the changed transaction to be rejected, got: $rejection", rejection?.contains("different transaction") == true)
            assertFalse(to.exists)
            compose.runOnUiThread { picker.result = Uri.fromFile(file) }
            click("Choose a different file")
            field("Backup file password", PASSWORD)
            click("Open backup")
            expect { !to.busy && to.backupReview?.websiteResults == 1 }
            compose.onNodeWithText("2 contract requests · 1 signed website result").assertIsDisplayed()
            assertFalse(to.exists)
            capture("restore-review")
            field("New wallet password · 12 characters minimum", REPLACEMENT, scroll = true)
            field("Confirm new wallet password", REPLACEMENT, scroll = true)
            click("Restore this wallet")
            expect { to.unlocked && !to.busy && to.externalContracts.size == 2 }
            assertTrue(to.appGrants.isEmpty())
            assertTrue(to.appRequests.isEmpty())
            assertEquals(website.id, to.savedWebsiteResults.single().id)
            val blocked = runCatching {
                runBlocking { to.receiveAppCall(site, AppCall("restored", "request", JSONObject().put("id", website.id))) { _, _ ->
                    error("Unexpected consent")
                } }
            }.exceptionOrNull()
            assertEquals("Connect this app first", blocked?.message)
            var asked = false
            runBlocking { to.receiveAppCall(site, AppCall("new-connection", "connect", JSONObject().put("mode", "personal"))) { _, replaces ->
                assertFalse(replaces)
                asked = true
                AppChoice(0)
            } }
            assertTrue(asked)
            assertFalse(to.appGrants.single().funding)
            val archiveLookup = runCatching {
                runBlocking { to.receiveAppCall(site, AppCall("old-result", "request", JSONObject().put("id", website.id))) { _, _ ->
                    error("Unexpected consent")
                } }
            }.exceptionOrNull()
            assertEquals("App request is unavailable", archiveLookup?.message)

            clickTag("wallet-tab-settings")
            clickTag("wallet-open-apps")
            click("Website requests · 1")
            clickTag("wallet-request-filter-signed")
            compose.onNodeWithText("Saved from backup").assertIsDisplayed()
            compose.onNodeWithText(websitePending.title).assertDoesNotExist()
            capture("restored-inbox")
            clickTag("saved-app-result-${website.id}")
            exportResult("Save signed result", exported, result, picker)
            capture("restored-result")
            click("Done")
            click("Apps")
            click("Contract requests")
            compose.onNodeWithText(pending.title).assertIsDisplayed()
            capture("restored-contracts")
            clickTag("external-contract-${contract.id}")
            exported.delete()
            exportResult("Save signed transaction", exported, result, picker)
        } finally {
            compose.runOnUiThread { sourceStore.clear(); destinationStore.clear() }
            root.deleteRecursively()
        }
    }

    private fun exportResult(label: String, file: File, result: String, picker: TestDocumentPicker) {
        compose.runOnUiThread { picker.result = Uri.fromFile(file) }
        click(label, scroll = true)
        compose.waitUntil(15_000) { file.isFile && file.readText() == result }
    }

    private fun click(text: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(text) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.performClick()
    }

    private fun clickTag(tag: String) = compose.onNodeWithTag(tag).performClick()

    private fun field(label: String, value: String, scroll: Boolean = false) {
        val node = compose.onNodeWithTag("wallet-field:$label")
        if (scroll) node.performScrollTo()
        node.performTextReplacement(value)
    }

    private fun expect(condition: () -> Boolean) = compose.waitUntil(15_000) { compose.runOnUiThread(condition) }

    private fun capture(name: String) {
        compose.waitForIdle()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.filesDir, "app-recovery100-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private companion object {
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        const val PASSWORD = "Synthetic source recovery fixture"
        const val REPLACEMENT = "Synthetic destination recovery fixture"
    }
}
