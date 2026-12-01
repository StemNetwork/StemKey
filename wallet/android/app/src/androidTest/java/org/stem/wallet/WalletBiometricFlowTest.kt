package org.stem.wallet

import android.os.Bundle
import android.view.WindowManager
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
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.security.KeyStore

class WalletBiometricFlowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private lateinit var model: WalletModel

    @Test fun enrollCancelUnlockAndRevokeTheBiometricKey() {
        assumeTrue(args.getString("stemBiometricFixture") == "true")
        assertEquals("org.stem.wallet.dev.acceptance", instrumentation.targetContext.packageName)
        assertTrue("Enroll the emulator fingerprint before starting", BiometricWallet.available(compose.activity))
        compose.runOnUiThread {
            model = ViewModelProvider(compose.activity)[WalletModel::class.java]
            if (args.getString("stemBioScreens") == "true") compose.activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        assertFalse(compose.runOnUiThread { model.exists })
        click("Restore wallet")
        click("Use recovery phrase")
        field("Recovery phrase", PHRASE)
        field("Password · 12 characters minimum", PASSWORD)
        field("Confirm password", PASSWORD)
        click("Restore wallet")
        expect { model.unlocked && !model.busy }
        val file = WalletFiles(instrumentation.targetContext)

        setup()
        capture("setup")
        field("Wallet password", "wrong wallet password")
        click("Enable biometric unlock")
        expect { !model.busy && model.error?.contains("Incorrect password") == true }
        assertNull(file.biometric())
        field("Wallet password", PASSWORD)
        click("Enable biometric unlock")
        fingerprint("enroll")
        expect { !model.busy && model.biometricEnabled }
        val record = checkNotNull(file.biometric())
        assertTrue(keyExists(record.alias))
        compose.onNodeWithText("Enabled on this device").assertIsDisplayed()
        capture("enabled")

        compose.navigateUp("Settings", scroll = true)
        click("Lock wallet", scroll = true)
        expect { !model.unlocked }
        capture("unlock")
        click("Use biometric unlock")
        fingerprint("cancel")
        expect { !model.busy && !model.unlocked && model.error == null }
        assertTrue(keyExists(record.alias))
        click("Use biometric unlock")
        fingerprint("unlock")
        expect { !model.busy && model.unlocked }

        tabSettings()
        click("Change password", scroll = true)
        field("Current password", PASSWORD)
        field("New password · 12 characters minimum", NEW_PASSWORD)
        field("Confirm new password", NEW_PASSWORD)
        click("Save new password")
        expect { !model.busy && model.passwordChanged && !model.biometricEnabled }
        assertNull(file.biometric())
        assertFalse(keyExists(record.alias))
        click("Done")
        click("Lock wallet", scroll = true)
        expect { !model.unlocked }
        compose.onNodeWithText("Use biometric unlock").assertDoesNotExist()
        capture("after-password-change")
        field("Password", NEW_PASSWORD)
        click("Unlock")
        expect { model.unlocked && !model.busy }
        setup()
        field("Wallet password", NEW_PASSWORD)
        click("Enable biometric unlock")
        fingerprint("enroll-again")
        expect { !model.busy && model.biometricEnabled }
        val replacement = checkNotNull(file.biometric())
        assertNotEquals(record.alias, replacement.alias)
        click("Turn off biometric unlock")
        expect { !model.busy && !model.biometricEnabled }
        assertNull(file.biometric())
        assertFalse(keyExists(replacement.alias))
    }

    private fun setup() { tabSettings(); click("Biometric unlock", scroll = true) }
    private fun tabSettings() = compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
    private fun field(label: String, value: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(value)
    private fun click(title: String, scroll: Boolean = false) {
        val button = compose.onNode(hasText(title) and hasClickAction())
        if (scroll) button.performScrollTo()
        button.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }
    private fun expect(predicate: () -> Boolean) = compose.waitUntil(25_000) { compose.runOnUiThread(predicate) }
    private fun fingerprint(stage: String) {
        expect { model.busy }
        instrumentation.sendStatus(2, Bundle().apply { putString("stemBiometricPrompt", stage) })
    }
    private fun keyExists(alias: String): Boolean = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias)
    private fun capture(name: String) {
        if (args.getString("stemBioScreens") != "true") return
        compose.waitForIdle()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.filesDir, "bio100-$name.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }
    private companion object {
        val PHRASE = "abandon ".repeat(11) + "about"
        const val PASSWORD = "Synthetic biometric test wallet"
        const val NEW_PASSWORD = "Replacement biometric test wallet"
    }
}
