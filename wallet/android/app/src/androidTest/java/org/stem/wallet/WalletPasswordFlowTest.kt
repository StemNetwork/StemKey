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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.autofill.FillableData
import androidx.compose.ui.autofill.createFromText
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

@OptIn(ExperimentalComposeUiApi::class)
class WalletPasswordFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun separatesRestoreMethodsAndChecksThePhraseBeforeSaving() {
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "wallet-restore").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val store = ViewModelStore()
        val language = mutableStateOf("en")
        lateinit var unfocus: () -> Unit
        try {
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store).also { it.start() }
            }
            compose.setContent {
                val dark = language.value == "en"
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                val focus = LocalFocusManager.current
                SideEffect {
                    unfocus = { focus.clearFocus() }
                    val window = compose.activity.window
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    StemTheme(dark = dark) { Wallet(model) }
                }
            }
            click("Restore wallet")
            for (method in listOf("Restore from backup file", "Use recovery phrase", "Restore from Google Drive", "Receive wallet from another device")) {
                compose.onNode(hasText(method) and hasClickAction()).assertIsDisplayed().assertIsEnabled()
            }
            password("Recovery phrase").assertDoesNotExist()
            capture("restore-options-dark-en", dark = true)
            click("Use recovery phrase")
            compose.onNode(hasText("Restore wallet") and hasClickAction()).assertIsNotEnabled()
            password("Recovery phrase").performClick().performTextReplacement("sample words only")
            password("Password · 12 characters minimum").performScrollTo().performClick().performTextReplacement(PASSWORD)
            password("Confirm password").performScrollTo().performTextReplacement(PASSWORD)
            compose.onNodeWithText("Check the words and their order.").performScrollTo().assertIsDisplayed()
            compose.onNode(hasText("Restore wallet") and hasClickAction()).assertIsNotEnabled()
            compose.runOnUiThread { unfocus(); language.value = "zh-Hant" }
            compose.onNodeWithText("請檢查單字及其順序。").performScrollTo().assertIsDisplayed()
            capture("restore-phrase-light-hant", dark = false)

            compose.runOnUiThread { language.value = "en" }
            click("Back", scroll = true)
            click("Use recovery phrase")
            password("Recovery phrase").assertTextContains("", substring = false)
            password("Recovery phrase").performClick().performTextReplacement("abandon ".repeat(11) + "zoo")
            password("Password · 12 characters minimum").performScrollTo().performClick().performTextReplacement(PASSWORD)
            password("Confirm password").performScrollTo().performTextReplacement(PASSWORD)
            compose.onNodeWithText("Check the words and their order.").performScrollTo().assertIsDisplayed()
            compose.onNode(hasText("Restore wallet") and hasClickAction()).assertIsNotEnabled()
            assertFalse(compose.runOnUiThread { model.exists })

            val phrase = "abandon ".repeat(14) + "address"
            password("Recovery phrase").performScrollTo().performTextReplacement(phrase)
            compose.waitUntil(5_000) {
                runCatching { compose.onNode(hasText("Restore wallet") and hasClickAction()).assertIsEnabled() }.isSuccess
            }
            click("Restore wallet")
            expect { model.unlocked && model.exists && !model.busy }
            val restored = WalletLibraryStore(app).load().files.unlock(PASSWORD)
            try {
                assertTrue(restored.contentEquals(phrase.toByteArray()))
            } finally { restored.fill(0) }
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    @Test
    fun masksOnPauseAndCommitsAutofillOnlyAfterChangingThePassword() {
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "wallet-password").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val store = ViewModelStore()
        val disk = WalletFiles(app)
        val manager = RecordingAutofill()
        val language = mutableStateOf("zh-Hans")
        try {
            val account = WalletAccounts.initial.rename(0, "Workshop")
            disk.create(PHRASE, PASSWORD)
            disk.accounts(account)
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.dark(Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store)
            }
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
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources,
                    LocalAutofillManager provides manager) {
                    StemTheme(dark = dark) { Wallet(model) }
                }
            }
            password("密码").performTextReplacement(PASSWORD)
            assertFalse(displayedText("密码").contains(PASSWORD))
            toggle("显示密码")
            compose.onNodeWithContentDescription("隐藏密码").assertIsDisplayed()
            assertEquals(PASSWORD, displayedText("密码"))
            password("密码").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            assertFalse(password("密码").fetchSemanticsNode().config.contains(SemanticsActions.CopyText))
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithContentDescription("显示密码").assertIsDisplayed()
            assertFalse(displayedText("密码").contains(PASSWORD))
            capture("unlock-dark-zh", dark = true)
            password("密码").performImeAction()
            expect { model.unlocked && !model.busy }

            compose.runOnUiThread { language.value = "en" }
            compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
            click("Change password", scroll = true)
            compose.navigateUp("Settings")
            expect { manager.cancels == 1 }
            click("Change password", scroll = true)
            val current = "Current password"
            val replacement = "New password · 12 characters minimum"
            val confirmation = "Confirm new password"
            password(current).performTextReplacement("Wrong synthetic password")
            password(replacement).performTextReplacement(PASSWORD)
            password(confirmation).performTextReplacement("Mismatch synthetic password")
            compose.onNodeWithText("Passwords must match").assertIsDisplayed()
            compose.onNode(hasText("Save new password") and hasClickAction()).assertIsNotEnabled()
            capture("change-light-en", dark = false)
            autofill(current, ContentType.Password, "Wrong synthetic password")
            autofill(confirmation, ContentType.NewPassword, PASSWORD)
            password(confirmation).performImeAction()
            expect { !model.busy && model.error == WRONG_WALLET_PASSWORD }
            assertEquals(0, manager.commits)
            compose.onNodeWithText(WRONG_WALLET_PASSWORD).assertIsDisplayed()
            autofill(current, ContentType.Password, PASSWORD)
            compose.onNodeWithText("Choose a different password").assertIsDisplayed()
            compose.onNode(hasText("Save new password") and hasClickAction()).assertIsNotEnabled()
            autofill(replacement, ContentType.NewPassword, NEW_PASSWORD)
            autofill(confirmation, ContentType.NewPassword, NEW_PASSWORD)
            password(confirmation).performImeAction()
            expect { model.passwordChanged && !model.busy }
            compose.onNodeWithText("Password changed").assertIsDisplayed()
            assertEquals(1, manager.commits)
            assertEquals(account, disk.accounts())
            click("Done")
            assertEquals(1, manager.cancels)
            click("Lock wallet", scroll = true)
            password("Password").performTextReplacement(PASSWORD)
            password("Password").performImeAction()
            expect { !model.busy && !model.unlocked && model.error == WRONG_WALLET_PASSWORD }
            password("Password").performTextReplacement(NEW_PASSWORD)
            password("Password").performImeAction()
            expect { model.unlocked && !model.busy && model.accounts == account }
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    private fun password(label: String) = compose.onNodeWithTag("wallet-field:$label")

    @Test
    fun lockAndRecreationShowOnlyThePasswordThatActuallyCommitted() {
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "wallet-password-outcome").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val first = ViewModelStore()
        val restarted = ViewModelStore()
        val disk = WalletFiles(app)
        val journal = File(root, "wallet-password-change-v1")
        val account = WalletAccounts.initial.add("Print studio").select(1)
        val scope = PaymentDraftScope("unconfigured", 1, RecipientChain.CKB, null, null)
        val draft = SavedPaymentDraft(java.util.UUID.randomUUID().toString(), PaymentDraft(amount = DecimalInput("7.25")))
        val interrupted = "Password change interrupted. Unlock with your previous password."
        try {
            disk.create(PHRASE, PASSWORD)
            disk.accounts(account)
            disk.paymentDrafts(mapOf(scope to draft))
            journal.writeText(JSONObject().put("before", disk.vaultFingerprint()).put("after", "1".repeat(64)).toString())
            val model = compose.runOnUiThread { mutableStateOf(testWalletModel(app, first)) }
            val language = mutableStateOf("en")
            compose.setContent {
                val dark = language.value == "zh-Hans"
                val config = Configuration(compose.activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(language.value))
                }
                val resources = compose.activity.createConfigurationContext(config).resources
                val view = LocalView.current
                SideEffect {
                    val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                    WindowCompat.getInsetsController(compose.activity.window, view).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    key(model.value) { StemTheme(dark = dark) { Wallet(model.value) } }
                }
            }
            compose.onNodeWithText(interrupted).assertIsDisplayed()
            capture("interrupted-light-en", dark = false)
            password("Password").performTextReplacement(NEW_PASSWORD)
            click("Unlock")
            expect { !model.value.busy && model.value.error == WRONG_WALLET_PASSWORD }
            compose.onNodeWithText(interrupted).assertIsDisplayed()
            password("Password").performTextReplacement(PASSWORD)
            click("Unlock")
            expect { model.value.unlocked && !model.value.busy && model.value.passwordChangeOutcome == null }
            assertFalse(journal.exists())

            compose.runOnUiThread {
                model.value.changePassword(PASSWORD, NEW_PASSWORD, NEW_PASSWORD)
                assertTrue(model.value.busy)
                model.value.lock()
            }
            expect { !model.value.busy && !model.value.unlocked && model.value.passwordChangeOutcome == PasswordChangeOutcome.UPDATED }
            assertEquals(PasswordChangeOutcome.UPDATED, disk.passwordChangeOutcome())
            compose.runOnUiThread {
                first.clear()
                language.value = "zh-Hans"
                model.value = testWalletModel(app, restarted)
            }
            val notice = compose.onNodeWithText("密码已修改。请使用新密码解锁。")
            notice.assertIsDisplayed()
            compose.onNodeWithText("钱包 1").assertIsDisplayed()
            capture("committed-dark-hans", dark = true)
            password("密码").performTextReplacement(PASSWORD)
            click("解锁")
            expect { !model.value.busy && !model.value.unlocked && model.value.error == WRONG_WALLET_PASSWORD }
            notice.assertIsDisplayed()
            assertTrue(journal.exists())
            password("密码").performTextReplacement(NEW_PASSWORD)
            click("解锁")
            expect { model.value.unlocked && !model.value.busy && model.value.passwordChangeOutcome == null }
            assertFalse(journal.exists())
            compose.runOnUiThread {
                assertEquals(account, model.value.accounts)
                assertEquals(draft, model.value.paymentDraft(scope))
                model.value.lock()
            }
            notice.assertDoesNotExist()
        } finally {
            compose.runOnUiThread { first.clear(); restarted.clear() }
            root.deleteRecursively()
        }
    }
    private fun displayedText(label: String): String {
        val layouts = mutableListOf<TextLayoutResult>()
        password(label).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        return layouts.single().layoutInput.text.text
    }

    private fun autofill(label: String, content: ContentType, value: String) {
        val entry = checkNotNull(FillableData.createFromText(value))
        password(label).assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentType, content))
            .performSemanticsAction(SemanticsActions.OnFillData) { action -> assertTrue(action(entry)) }
    }

    private fun click(label: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(label) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun toggle(label: String) = compose.onNodeWithContentDescription(label).performSemanticsAction(SemanticsActions.OnClick)
    private fun expect(condition: () -> Boolean) = compose.waitUntil(20_000) { compose.runOnUiThread(condition) }

    private fun capture(name: String, dark: Boolean) {
        if (InstrumentationRegistry.getArguments().getString("stemPasswordScreens") != "true") return
        compose.runOnUiThread {
            val window = compose.activity.window
            WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
        compose.waitUntil(3_000) {
            compose.runOnUiThread {
                ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
        }
        compose.waitForIdle()
        assertEquals(1f, compose.activity.resources.configuration.fontScale)
        val deadline = SystemClock.uptimeMillis() + 3000
        do {
            val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
            try {
                assertEquals(1080, bitmap.width)
                assertEquals(2400, bitmap.height)
                if (dark == (Color.red(bitmap.getPixel(24, 400)) < 128) &&
                    dark == (Color.red(bitmap.getPixel(bitmap.width / 2, bitmap.height - 32)) > 128)) {
                    File(test.targetContext.filesDir, "wallet-password-$name.png").outputStream().use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    return
                }
            } finally { bitmap.recycle() }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Android did not apply the expected theme for the $name screenshot")
    }

    private companion object {
        val PHRASE = ("abandon ".repeat(11) + "about").toByteArray()
        const val PASSWORD = "Synthetic initial password"
        const val NEW_PASSWORD = "Synthetic replacement password"
    }
}
