package org.stem.wallet

import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class WalletPasskeyFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test fun unlockAndRestoreThroughTheMatchingPasskey() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stemPasskeyFixture") == "true")
        check(BuildConfig.WALLET_PASSKEY_RP_ID == "passkey.wallet.example.org")
        val ctx = test.targetContext
        assertEquals("org.stem.wallet.dev.acceptance", ctx.packageName)
        assertEquals(1f, ctx.resources.configuration.fontScale, 0f)
        val root = kotlin.io.path.createTempDirectory(ctx.cacheDir.toPath(), "passkey-wallet").toFile()
        val source = isolatedApplication(ctx, File(root, "source"))
        val destination = isolatedApplication(ctx, File(root, "destination"))
        val disk = WalletFiles(source)
        val sourceStore = ViewModelStore()
        val restartedStore = ViewModelStore()
        val destinationStore = ViewModelStore()
        val cloudStore = ViewModelStore()
        val chooser = TestDocumentPicker()
        val provider = TestPasskeyProvider()
        val drive = InstrumentationRegistry.getArguments().getString("stemPasskeyDrive")?.let {
            GoogleDriveBackups("stem-drive-fixture-token", URI(it))
        }
        var cloudEntry: DriveBackupEntry? = null
        val snapshot = File(root, "snapshot.stembak")
        val profile = testWalletProfile("Workshop devnet")
        val accounts = WalletAccounts.initial.rename(0, "Workshop").add("Savings")
        val phrase = ("abandon ".repeat(11) + "about").toByteArray()
        val walletName = "Savings"
        try {
            disk.create(phrase, password)
            disk.accounts(accounts)
            disk.profile(profile)
            lateinit var first: WalletModel
            lateinit var other: WalletModel
            compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                first = testWalletModel(source, sourceStore).also { it.passkeys = PasskeyWallet(provider) }
                other = testWalletModel(destination, destinationStore).also { it.passkeys = PasskeyWallet(provider) }
            }
            val active = mutableStateOf(first)
            compose.setContent {
                StemTheme {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides chooser) {
                        key(active.value) { Wallet(active.value) }
                    }
                }
            }
            field("Password", password)
            click("Unlock")
            expect { first.unlocked && !first.busy }
            val signer = compose.runOnUiThread { first.account?.getString("stem") }
            assertNotNull(signer)
            settings()
            click("Passkey unlock", scroll = true)
            capture("setup")
            field("Wallet password", "An incorrect fixture password")
            click("Create passkey")
            expect { !first.busy && first.error?.contains("Incorrect password") == true }
            assertEquals(0, provider.created)
            assertNull(disk.passkey())

            field("Wallet password", password)
            provider.mode = Mode.CANCEL
            click("Create passkey")
            expect { !first.busy && provider.created == 1 }
            assertNull(disk.passkey())
            provider.mode = Mode.NO_PRF
            click("Create passkey")
            expect { !first.busy && first.error?.contains("does not support") == true }
            assertNull(disk.passkey())
            provider.mode = Mode.OK
            click("Create passkey")
            expect { !first.busy && first.passkeyEnabled }
            val record = checkNotNull(disk.passkey())
            assertFalse(record.encode().toString().contains(phrase.toString(Charsets.UTF_8)))
            capture("enabled")

            compose.navigateUp("Settings")
            click("Backups & recovery")
            click("Create passkey backup")
            capture("export")
            chooser.result = Uri.fromFile(snapshot)
            click("Use passkey")
            expect { first.backupSaved && !first.busy }
            assertEquals(BackupCopyMethod.FILE, disk.recoveryCopy()?.method)
            val archived = snapshot.readBytes()
            assertTrue(PasskeyBackup.matches(archived))
            val archivedBinding = PasskeyBackup.parse(archived).binding
            assertEquals(record.binding.credential, archivedBinding.credential)
            assertNotEquals(record.binding.salt, archivedBinding.salt)
            assertFalse(archived.toString(Charsets.UTF_8).contains(phrase.toString(Charsets.UTF_8)))
            assertFalse(archived.toString(Charsets.UTF_8).contains(walletName))

            if (drive != null) {
                click("Done")
                click("Save to Google Drive", scroll = true)
                compose.runOnUiThread { first.saveGooglePasskeyBackup(compose.activity, drive) }
                expect { !first.busy && first.googleUploadReady && first.error?.contains("503") == true }
                val sent = drive.page().entries.single()
                val encrypted = drive.download(sent.id)
                assertTrue(PasskeyBackup.matches(encrypted))
                assertNotEquals(archivedBinding.salt, PasskeyBackup.parse(encrypted).binding.salt)
                val attempts = provider.assertions
                compose.runOnUiThread { first.saveGoogleBackup(drive, "") }
                expect { !first.busy && first.backupSaved && !first.googleUploadReady }
                assertEquals(BackupCopyMethod.DRIVE, disk.recoveryCopy()?.method)
                assertEquals(attempts, provider.assertions)
                assertEquals(sent, drive.page().entries.single())
                cloudEntry = sent
            }

            lateinit var restarted: WalletModel
            compose.runOnUiThread {
                first.lock()
                sourceStore.clear()
                restarted = testWalletModel(source, restartedStore).also { it.passkeys = PasskeyWallet(provider) }
                active.value = restarted
            }
            expect { restarted.passkeyEnabled && !restarted.unlocked }
            capture("unlock")
            provider.mode = Mode.WRONG_ORIGIN
            click("Use passkey")
            expect { !restarted.busy && restarted.error?.contains("verification failed") == true }
            provider.mode = Mode.NO_UV
            click("Use passkey")
            expect { !restarted.busy && restarted.error?.contains("did not verify the user") == true }
            provider.mode = Mode.WRONG_MATERIAL
            click("Use passkey")
            expect { !restarted.busy && restarted.error?.contains("did not unlock") == true }
            assertFalse(compose.runOnUiThread { restarted.unlocked })
            assertEquals(record, disk.passkey())
            provider.mode = Mode.OK
            click("Use passkey")
            expect { !restarted.busy && restarted.unlocked }
            assertEquals(signer, compose.runOnUiThread { restarted.account?.getString("stem") })
            settings()
            click("Change password", scroll = true)
            field("Current password", password)
            field("New password · 12 characters minimum", replacement)
            field("Confirm new password", replacement)
            click("Save new password")
            expect { restarted.passwordChanged && !restarted.busy }
            assertNull(disk.passkey())
            compose.runOnUiThread { restarted.lock() }
            compose.onNodeWithText("Use passkey").assertDoesNotExist()

            compose.runOnUiThread { active.value = other }
            click("Restore wallet")
            click("Restore from backup file")
            chooser.result = Uri.fromFile(snapshot)
            click("Choose backup file")
            compose.waitUntil(5000) { compose.onAllNodes(hasText("Open with passkey")).fetchSemanticsNodes().isNotEmpty() }
            capture("open")
            click("Open with passkey")
            expect { !other.busy && other.backupReview?.accounts == 2 }
            compose.onNodeWithText(walletName).assertIsDisplayed()
            capture("review")
            field("New wallet password · 12 characters minimum", replacement)
            field("Confirm new wallet password", replacement)
            val attempts = provider.assertions
            snapshot.writeBytes(archived.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() })
            click("Restore this wallet")
            expect { !other.busy && other.error?.contains("backup file changed") == true }
            assertFalse(compose.runOnUiThread { other.exists })
            assertEquals(attempts, provider.assertions)
            snapshot.writeBytes(archived)
            click("Restore this wallet")
            expect { other.unlocked && !other.busy }
            assertEquals(BackupCopyMethod.RESTORED, WalletFiles(destination).recoveryCopy()?.method)
            assertEquals(accounts, compose.runOnUiThread { other.accounts })
            assertEquals(signer, compose.runOnUiThread { other.account?.getString("stem") })
            compose.runOnUiThread { other.lock() }
            field("Password", replacement)
            click("Unlock")
            expect { other.unlocked && !other.busy }

            if (drive != null && cloudEntry != null) {
                val target = isolatedApplication(ctx, File(root, "cloud"))
                val cloud = compose.runOnUiThread {
                    testWalletModel(target, cloudStore).also {
                        it.passkeys = PasskeyWallet(provider)
                        active.value = it
                    }
                }
                click("Restore wallet")
                click("Restore from Google Drive", scroll = true)
                compose.runOnUiThread { cloud.listGoogleBackups(drive) }
                expect { !cloud.busy && cloud.googleBackups == listOf(cloudEntry) }
                compose.runOnUiThread { cloud.getGoogleBackup(drive, checkNotNull(cloudEntry)) }
                expect { !cloud.busy && cloud.googleBackupUsesPasskey }
                click("Open with passkey")
                expect { !cloud.busy && cloud.backupReview?.accounts == 2 }
                capture("drive-review")
                field("New wallet password · 12 characters minimum", replacement)
                field("Confirm new wallet password", replacement)
                click("Restore this wallet")
                expect { cloud.unlocked && !cloud.busy }
                assertEquals(BackupCopyMethod.RESTORED, WalletFiles(target).recoveryCopy()?.method)
                assertEquals(signer, compose.runOnUiThread { cloud.account?.getString("stem") })
            }
        } finally {
            phrase.fill(0)
            compose.runOnUiThread { sourceStore.clear(); restartedStore.clear(); destinationStore.clear(); cloudStore.clear() }
            root.deleteRecursively()
        }
    }

    private fun settings() = compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
    private fun field(label: String, value: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(value)
    private fun click(title: String, scroll: Boolean = false) {
        val action = compose.onNode(hasText(title) and hasClickAction())
        if (scroll) action.performScrollTo()
        action.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }
    private fun expect(predicate: () -> Boolean) = compose.waitUntil(25_000) { compose.runOnUiThread(predicate) }
    private fun capture(label: String) {
        if (InstrumentationRegistry.getArguments().getString("stemPasskeyScreens") != "true") return
        compose.waitForIdle()
        val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            File(test.targetContext.filesDir, "passkey100-$label.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private enum class Mode { OK, CANCEL, NO_PRF, WRONG_ORIGIN, NO_UV, WRONG_MATERIAL }

    private class TestPasskeyProvider : PasskeyProvider {
        private val b64 = Base64.getUrlEncoder().withoutPadding()
        private val credential = b64.encodeToString(ByteArray(32) { 41 })
        private val usedChallenges = mutableSetOf<String>()
        var mode = Mode.OK
        var created = 0
            private set
        var assertions = 0
            private set

        private fun response(activity: Activity, options: JSONObject, type: String): JSONObject {
            val challenge = options.getString("challenge")
            check(usedChallenges.add(challenge))
            val origin = if (mode == Mode.WRONG_ORIGIN) "https://another-wallet.example.org" else PasskeyWallet.origins(activity).single()
            val client = JSONObject().put("challenge", challenge).put("origin", origin).put("type", type)
            return JSONObject().put("id", credential).put("rawId", credential).put("type", "public-key")
                .put("response", JSONObject().put("clientDataJSON", b64.encodeToString(client.toString().toByteArray())))
        }

        override suspend fun create(activity: Activity, options: JSONObject): JSONObject? {
            created++
            if (mode == Mode.CANCEL) return null
            assertEquals(BuildConfig.WALLET_PASSKEY_RP_ID, options.getJSONObject("rp").getString("id"))
            assertEquals("required", options.getJSONObject("authenticatorSelection").getString("userVerification"))
            return response(activity, options, "webauthn.create")
        }

        override suspend fun get(activity: Activity, options: JSONObject): JSONObject {
            assertions++
            assertEquals("required", options.getString("userVerification"))
            assertEquals(credential, options.getJSONArray("allowCredentials").getJSONObject(0).getString("id"))
            val rpHash = MessageDigest.getInstance("SHA-256").digest(options.getString("rpId").toByteArray())
            val authenticator = rpHash + byteArrayOf(if (mode == Mode.NO_UV) 1 else 5) + ByteArray(4)
            val result = response(activity, options, "webauthn.get")
            result.getJSONObject("response").put("authenticatorData", b64.encodeToString(authenticator))
            if (mode == Mode.NO_PRF) return result
            val salt = options.getJSONObject("extensions").getJSONObject("prf").getJSONObject("eval").getString("first")
            val key = ByteArray(32) { if (mode == Mode.WRONG_MATERIAL) 7 else 42 }
            val prf = Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal(Base64.getUrlDecoder().decode(salt))
            }
            return result.put("clientExtensionResults", JSONObject().put("prf",
                JSONObject().put("results", JSONObject().put("first", b64.encodeToString(prf)))))
        }
    }

    private companion object {
        const val password = "Synthetic source wallet password"
        const val replacement = "Synthetic restored wallet password"
    }
}
