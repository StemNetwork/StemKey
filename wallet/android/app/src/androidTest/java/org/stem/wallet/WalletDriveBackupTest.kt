package org.stem.wallet

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.URI
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

class WalletDriveBackupTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun retriesTheSameOpaqueBackupAndRestoresTheSelectedDriveSnapshot() {
        val arguments = InstrumentationRegistry.getArguments()
        val fixture = arguments.getString("stemDriveEndpoint")
        assumeTrue(!fixture.isNullOrBlank())
        val drive = GoogleDriveBackups("stem-drive-fixture-token", URI(fixture))
        val defaultTls = HttpsURLConnection.getDefaultSSLSocketFactory()
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "drive-backup").toFile()
        val source = isolatedApplication(context, File(root, "source"))
        val target = isolatedApplication(context, File(root, "target"))
        val sources = ViewModelStore()
        val targets = ViewModelStore()
        val profile = testWalletProfile("Studio network")
        val accounts = WalletAccounts.initial.rename(0, "Everyday").add("Savings")
        val recipient = NativeWallet.json("account", profile, PHRASE).getString("ckb")
        val contacts = listOf(SavedRecipient("${testHash("01")}/${testHash("04")}", RecipientChain.CKB, recipient, "Studio treasury"))
        val sample = testPortableWebsiteResult()
        val document = JSONObject(sample.result).put("transaction", "0x${"12".repeat(150_000)}").toString()
        val archived = listOf(sample.copy(result = document), sample.copy(id = "b076fc70-2ddc-4c88-9d5d-01ec95f8c670",
            title = "Second workshop payment", result = document))
        try {
            arguments.getString("stemDriveFixtureCa")?.let { encoded ->
                val certificate = Base64.getDecoder().decode(encoded).inputStream().use {
                    CertificateFactory.getInstance("X.509").generateCertificate(it)
                }
                val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null)
                    setCertificateEntry("drive-fixture", certificate)
                }
                val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
                val fixtureTls = SSLContext.getInstance("TLS").apply { init(null, managers.trustManagers, null) }
                HttpsURLConnection.setDefaultSSLSocketFactory(fixtureTls.socketFactory)
            }
            WalletFiles(source).apply {
                create(PHRASE, PASSWORD)
                profile(profile)
                accounts(accounts)
                contacts(contacts)
                apps(AppBook(savedResults = archived))
            }
            val (from, to) = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(source, sources) to testWalletModel(target, targets)
            }
            val active = mutableStateOf(from)
            compose.setContent { StemTheme { key(active.value) { Wallet(active.value) } } }
            field("Password", PASSWORD)
            click("Unlock")
            expect { from.unlocked && !from.busy }
            compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
            click("Backups & recovery", scroll = true)
            click("Save to Google Drive", scroll = true)
            compose.onNodeWithText("Connect Google Drive").assertIsDisplayed()
            capture("connect")

            compose.runOnUiThread { from.saveGoogleBackup(drive, "incorrect password") }
            expect { !from.busy && from.error?.contains("Incorrect password") == true }
            assertEquals(emptyList<DriveBackupEntry>(), drive.page().entries)
            compose.runOnUiThread { from.saveGoogleBackup(drive, PASSWORD) }
            expect { !from.busy && from.googleUploadReady && from.error?.contains("503") == true }
            assertNull(WalletFiles(source).recoveryCopy())
            val first = drive.page().entries.single()
            assertTrue(first.size > 512 * 1024)
            compose.runOnUiThread { from.saveGoogleBackup(drive, "") }
            expect { !from.busy && from.backupSaved && !from.googleUploadReady }
            assertEquals(BackupCopyMethod.DRIVE, WalletFiles(source).recoveryCopy()?.method)
            assertEquals(first.id, drive.page().entries.single().id)
            compose.onNodeWithText("Google Drive backup saved").assertIsDisplayed()
            capture("saved")

            compose.runOnUiThread { from.renameAccount(1, "Reserve") }
            expect { !from.busy && from.accounts.selected.name == "Reserve" }
            compose.runOnUiThread { from.saveGoogleBackup(drive, PASSWORD) }
            expect { !from.busy && from.backupSaved }
            val latest = drive.page().entries.single()

            compose.runOnUiThread { active.value = to }
            click("Restore wallet")
            click("Restore from Google Drive", scroll = true)
            compose.onNodeWithText("Connect Google Drive").assertIsDisplayed()
            capture("restore-connect")
            compose.runOnUiThread { to.listGoogleBackups(drive) }
            expect { !to.busy && to.googleBackups?.size == 1 && to.googleNextPage != null }
            assertNotEquals(first.id, to.googleBackups?.single()?.id)
            compose.runOnUiThread { to.listGoogleBackups(drive, more = true) }
            expect { !to.busy && to.googleBackups?.size == 2 && to.googleNextPage == null }
            compose.runOnUiThread { to.getGoogleBackup(drive, first) }
            expect { !to.busy && to.googleBackupSelection == first }
            compose.onNodeWithText("Open encrypted backup").assertIsDisplayed()
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
            expect { !to.busy && to.googleBackupSelection == null && to.googleBackups?.size == 2 }
            compose.onNodeWithText("Connect Google Drive").assertIsDisplayed()
            compose.runOnUiThread { to.getGoogleBackup(drive, first) }
            expect { !to.busy && to.googleBackupSelection == first }
            field("Backup password", "incorrect password")
            click("Review encrypted backup")
            expect { !to.busy && to.error?.contains("Incorrect backup password") == true }
            assertFalse(WalletFiles(target).exists())
            field("Backup password", PASSWORD)
            click("Review encrypted backup")
            expect { !to.busy && to.backupReview?.selectedAccount?.name == "Savings" }
            assertEquals(2, to.backupReview?.websiteResults)
            compose.onNodeWithText("Review Google Drive backup").assertIsDisplayed()
            capture("review")
            assertFalse(WalletFiles(target).exists())
            field("New wallet password · 12 characters minimum", NEW_PASSWORD)
            field("Confirm new wallet password", NEW_PASSWORD)
            click("Restore this wallet")
            expect { !to.busy && to.unlocked }
            assertEquals(accounts, WalletFiles(target).accounts())
            assertEquals(contacts, WalletFiles(target).contacts())
            assertEquals(archived, WalletFiles(target).apps().savedResults)
            assertEquals(BackupCopyMethod.RESTORED, WalletFiles(target).recoveryCopy()?.method)
            val recovered = WalletFiles(target).unlock(NEW_PASSWORD)
            try { assertArrayEquals(PHRASE, recovered) } finally { recovered.fill(0) }

            val firstRestore = WalletFiles(target)
            val firstSlot = to.walletLibrary.active
            compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
            click("Backups & recovery", scroll = true)
            click("Restore wallet", scroll = true)
            click("Restore from Google Drive")
            compose.onNodeWithText("Connect Google Drive").assertIsDisplayed()
            compose.runOnUiThread { to.getGoogleBackup(drive, latest) }
            expect { !to.busy && to.googleBackupSelection == latest }
            field("Backup password", PASSWORD)
            click("Review encrypted backup")
            expect { !to.busy && to.backupReview?.selectedAccount?.name == "Reserve" }
            field("Wallet name", "Drive snapshot")
            field("New wallet password · 12 characters minimum", NEW_PASSWORD)
            field("Confirm new wallet password", NEW_PASSWORD)
            click("Restore this wallet")
            expect { !to.busy && to.unlocked && to.walletLibrary.current?.name == "Drive snapshot" }
            assertEquals(2, to.walletLibrary.wallets.size)
            assertTrue(to.walletLibrary.wallets.any { it.id == firstSlot })
            assertEquals("Savings", firstRestore.accounts().selected.name)
            assertEquals("Reserve", WalletFiles(target).accounts().selected.name)
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(defaultTls)
            compose.runOnUiThread { sources.clear(); targets.clear() }
            root.deleteRecursively()
        }
    }

    private fun expect(block: () -> Boolean) = compose.waitUntil(25_000) { compose.runOnUiThread(block) }
    private fun field(label: String, value: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(value)
    private fun click(title: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(title) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }
    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemDriveScreens") != "true") return
        compose.waitForIdle()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.filesDir, "drive100-$name.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private companion object {
        val PHRASE = ("abandon ".repeat(11) + "about").toByteArray()
        const val PASSWORD = "Synthetic Drive test password"
        const val NEW_PASSWORD = "Synthetic Drive restored wallet"
    }
}
