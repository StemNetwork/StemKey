package org.stem.wallet

import android.graphics.Bitmap
import android.content.res.Configuration
import android.net.Uri
import android.os.LocaleList
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Instant
import java.util.UUID
import javax.crypto.AEADBadTagException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class WalletAppInboxTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun legacyInboxMigratesAfterUnlockAndSignedResultsStayAvailable() {
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "app-inbox").toFile()
        val source = isolatedApplication(context, File(root, "existing-wallet"))
        val modelStore = ViewModelStore()
        val picker = TestDocumentPicker()
        val disk = WalletFiles(source)
        val oldJournal = File(source.noBackupFilesDir, "wallet-apps-v1")
        val journal = File(source.noBackupFilesDir, "wallet-apps-sealed-v1")
        val export = File(root, "signed-result.json")
        val profile = testWalletProfile("Wallet inbox test")
        val scope = "${testHash("01")}/${testHash("04")}"
        val grant = AppGrant.create(AppSite.read("https://studio.example/sign"), scope, AppChoice(0))
        val expires = Instant.now().epochSecond + 3_600
        val signed = JSONObject().put("protocol", APP_CONTRACT_PROTOCOL).put("chain", "stem").put("genesis", testHash("04"))
            .put("txId", testHash("5f")).put("transaction", "0x0123").put("signedGroup", 0).put("broadcast", false).toString()
        val received = AppRequest(UUID.randomUUID().toString(), grant.id, AppRequestKind.CONTRACT, "Register workshop tickets",
            expires, "{}")
        val completed = received.copy(id = UUID.randomUUID().toString(), title = "Issue workshop credits", signed = signed)
        val imported = ExternalContract(UUID.randomUUID().toString(), scope, ContractRequestSource.FILE, RecipientChain.STEM,
            "Workshop payout contract", expires, "{}", null, result = signed, account = 0)
        val legacy = AppBook(listOf(grant), listOf(received, completed), listOf(imported))
        val plain = legacy.encode().toString().toByteArray()
        val language = mutableStateOf("en")
        val accounts = WalletAccounts.initial.rename(0, "Workshop")
        val payment = Receipt(testHash("68"), Action.CKB, "recipient", "12500000000", "100000", scope,
            "", "[]", 20, submitted = true, accepted = true, ckbConfirmed = true)
        try {
            disk.create(phrase, PASSWORD)
            disk.profile(profile)
            disk.accounts(accounts)
            disk.receipts(listOf(payment))
            oldJournal.writeBytes(plain)
            val model = compose.runOnUiThread {
                edgeToEdge(dark = false)
                testWalletModel(source, modelStore).also(WalletModel::start)
            }
            compose.setContent {
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources,
                    LocalActivityResultRegistryOwner provides picker) {
                    StemTheme(dark = language.value == "zh-Hans") { Wallet(model) }
                }
            }
            assertArrayEquals(plain, oldJournal.readBytes())
            unlock("Incorrect password fixture")
            expect { !model.busy && !model.unlocked && model.error != null }
            assertArrayEquals(plain, oldJournal.readBytes())
            assertFalse(journal.exists())
            unlock(PASSWORD)
            expect { !model.busy }
            compose.runOnUiThread {
                assertTrue(model.error.orEmpty(), model.unlocked)
                assertEquals(model.appStoreError.orEmpty(), 2, model.appRequests.size)
            }

            val encrypted = journal.readBytes()
            assertTrue(encrypted.toString(Charsets.US_ASCII).startsWith("STEM-WALLET-APPS-1\n"))
            assertFalse(encrypted.toString(Charsets.US_ASCII).contains(grant.origin))
            assertFalse(encrypted.toString(Charsets.US_ASCII).contains(signed))
            assertFalse(oldJournal.exists())
            assertEquals(legacy, disk.apps())
            assertArrayEquals(encrypted, journal.readBytes())

            clickTag("wallet-tab-settings")
            clickTag("wallet-open-apps")
            click("Website requests · 2")
            compose.onNodeWithText(received.title).assertIsDisplayed()
            compose.onNodeWithText(completed.title).assertIsDisplayed()
            capture("website-all")
            clickTag("wallet-request-filter-review")
            compose.onNodeWithText(received.title).assertIsDisplayed()
            compose.onNodeWithText(completed.title).assertDoesNotExist()
            clickTag("wallet-request-filter-signed")
            compose.onNodeWithText(received.title).assertDoesNotExist()
            compose.onNodeWithText(completed.title).assertIsDisplayed()
            capture("website-signed")
            clickTag("app-request-${completed.id}")
            compose.runOnUiThread { picker.result = Uri.fromFile(export) }
            click("Save signed result", scroll = true)
            compose.waitUntil(15_000) { export.isFile && export.readText() == signed }
            capture("website-export")
            compose.onNodeWithTag("contract-json-preview").assertDoesNotExist()
            compose.runOnUiThread {
                language.value = "zh-Hans"
                edgeToEdge(dark = true)
            }
            compose.onNodeWithText("合约交易").assertExists()
            compose.onNodeWithText("保存签名结果").assertExists()
            click("查看已签名数据", scroll = true)
            compose.onNodeWithTag("contract-json-preview").performScrollTo().assertIsDisplayed().assertTextContains("0x0123", substring = true)
            assertEquals(signed, export.readText())
            capture("website-signed-data-dark-zh")
            compose.runOnUiThread {
                language.value = "en"
                edgeToEdge(dark = false)
            }
            click("Requests", scroll = true)
            click("Apps")
            click("Contract requests")
            clickTag("wallet-request-filter-signed")
            compose.onNodeWithText(imported.title).assertIsDisplayed()
            capture("contract-signed")

            compose.runOnUiThread { model.lock() }
            expect { !model.unlocked && model.appGrants.isEmpty() && model.appRequests.isEmpty() && model.externalContracts.isEmpty() }
            disk.changePassword(PASSWORD, REPLACEMENT)
            assertArrayEquals(encrypted, journal.readBytes())
            unlock(REPLACEMENT)
            expect { !model.busy && model.unlocked && model.appRequests.any { it.signed == signed } }
            assertEquals(legacy, disk.apps())

            val other = File(root, "other-wallet").apply { mkdirs() }
            val otherJournal = File(other, journal.name)
            otherJournal.writeBytes(encrypted)
            val otherWallet = WalletFiles(WalletLocation(other, UUID.randomUUID().toString()))
            val failure = runCatching { otherWallet.apps() }.exceptionOrNull()
            assertTrue("Ciphertext must authenticate only in the original wallet", failure is AEADBadTagException)
            otherWallet.create(phrase, PASSWORD)
            otherWallet.apps(legacy)
            val otherEncrypted = otherJournal.readBytes()

            val corrupted = encrypted.clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            compose.runOnUiThread { model.lock() }
            journal.writeBytes(corrupted)
            oldJournal.writeBytes(plain)
            unlock(REPLACEMENT)
            expect { !model.busy && model.unlocked && model.appStoreError == APP_STORE_UNAVAILABLE }
            compose.onNodeWithText(APP_STORE_UNAVAILABLE).assertIsDisplayed()
            click("Apps")
            compose.onNodeWithText(APP_STORE_UNAVAILABLE).assertIsDisplayed()
            compose.onNodeWithText(completed.title).assertDoesNotExist()
            assertArrayEquals(corrupted, journal.readBytes())
            assertArrayEquals(plain, oldJournal.readBytes())

            click("Reset app inbox")
            compose.onNodeWithText("Reset the app inbox?").assertIsDisplayed()
            capture("reset-confirm-light-en")
            click("Cancel")
            compose.onNodeWithText("Reset the app inbox?").assertDoesNotExist()
            assertArrayEquals(corrupted, journal.readBytes())

            val blockedStage = File(journal.parentFile, "${journal.name}.new").apply {
                check(mkdir())
                File(this, "blocked").writeText("Block the staged replacement")
            }
            click("Reset app inbox")
            click("Reset inbox")
            expect { !model.busy && model.error == APP_INBOX_RESET_FAILED && model.appStoreError == APP_STORE_UNAVAILABLE }
            compose.onNodeWithText(APP_INBOX_RESET_FAILED).assertIsDisplayed()
            assertArrayEquals(corrupted, journal.readBytes())
            assertArrayEquals(plain, oldJournal.readBytes())
            check(blockedStage.deleteRecursively())

            compose.runOnUiThread {
                language.value = "zh-Hans"
                edgeToEdge(dark = true)
            }
            click("重置应用收件箱")
            compose.onNodeWithText("重置应用收件箱？").assertIsDisplayed()
            capture("reset-confirm-dark-zh")
            click("重置收件箱")
            expect { !model.busy && model.unlocked && model.appStoreError == null }
            compose.onNodeWithText("网站请求 · 0").assertIsDisplayed()
            compose.onNodeWithText("重置应用收件箱").assertDoesNotExist()
            compose.onNodeWithText("重置应用收件箱？").assertDoesNotExist()
            capture("reset-finished-dark-zh")
            assertEquals(AppBook(), disk.apps())
            assertTrue(journal.readBytes().toString(Charsets.US_ASCII).startsWith("STEM-WALLET-APPS-1\n"))
            assertFalse(oldJournal.exists())
            assertEquals(accounts, disk.accounts())
            assertEquals(listOf(payment), disk.receipts())
            assertArrayEquals(otherEncrypted, otherJournal.readBytes())
            assertEquals(legacy, otherWallet.apps())
            assertEquals(legacy.contracts.single().result, export.readText())

            compose.runOnUiThread {
                model.lock()
                language.value = "en"
            }
            unlock(REPLACEMENT)
            expect { !model.busy && model.unlocked && model.appStoreError == null && model.appRequests.isEmpty() }
            assertEquals(AppBook(), disk.apps())

            runBlocking(Dispatchers.Main) {
                val denied = runCatching {
                    model.receiveAppCall(grant.site, AppCall("old-account", "accounts", JSONObject())) { _, _ ->
                        error("Reading accounts must not request consent")
                    }
                }.exceptionOrNull()
                assertEquals("Connect this app first", denied?.message)
                model.receiveAppCall(grant.site, AppCall("fresh-connection", "connect", JSONObject().put("mode", "personal"))) { _, replaces ->
                    assertFalse(replaces)
                    AppChoice(0)
                }
            }
            val fresh = disk.apps().grants.single()
            assertEquals(grant.origin, fresh.origin)
            assertNotEquals(grant.id, fresh.id)
        } finally {
            compose.runOnUiThread { modelStore.clear() }
            root.deleteRecursively()
        }
    }

    private fun unlock(password: String) {
        compose.onNodeWithTag("wallet-field:Password").performTextReplacement(password)
        click("Unlock")
    }

    private fun click(text: String, scroll: Boolean = false) {
        val button = compose.onNode(hasText(text) and hasClickAction())
        if (scroll) button.performScrollTo()
        button.performClick()
    }

    private fun clickTag(tag: String) = compose.onNodeWithTag(tag).performClick()

    private fun expect(condition: () -> Boolean) = compose.waitUntil(15_000) { compose.runOnUiThread(condition) }

    private fun edgeToEdge(dark: Boolean) {
        val clear = android.graphics.Color.TRANSPARENT
        val bars = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
        compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemAppInboxScreens") != "true") return
        compose.waitForIdle()
        // Android window transitions can outlast Compose idleness.
        SystemClock.sleep(350)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            assertEquals(1f, compose.activity.resources.configuration.fontScale)
            File(instrumentation.targetContext.filesDir, "app-inbox100-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private companion object {
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        const val PASSWORD = "Synthetic wallet inbox fixture"
        const val REPLACEMENT = "Synthetic changed wallet inbox fixture"
    }
}
