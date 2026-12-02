package org.stem.wallet

import android.content.ClipboardManager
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import java.io.File

class WalletAccountManagementTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun managesAccountsAndWebsitePermissionsFromSettings() {
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "manage-accounts").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val store = ViewModelStore()
        val profile = testWalletProfile("Workshop network")
        val first = identity(profile, 0)
        val second = identity(profile, 1)
        val site = AppSite.read("https://studio.invalid/workspace")
        val grant = AppGrant.create(site, Ledgers(profile, first).identity, AppChoice(0, funding = true))
        val disk = WalletFiles(app)
        try {
            disk.create(PHRASE, PASSWORD)
            disk.accounts(WalletAccounts.initial.rename(0, "Workshop"))
            disk.profile(profile)
            disk.apps(AppBook(grants = listOf(grant)))
            val model = compose.runOnUiThread { testWalletModel(app, store) }
            val language = mutableStateOf("en")
            compose.runOnUiThread {
                val bars = SystemBarStyle.dark(Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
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
                CompositionLocalProvider(LocalConfiguration provides config, LocalResources provides resources) {
                    StemTheme(dark = dark) { Wallet(model) }
                }
            }
            field("Password", PASSWORD)
            click("Unlock")
            expect { model.unlocked && !model.busy }
            compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("settings-accounts").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            click("Account details")
            awaitText(publicKey(0))
            compose.onNodeWithText(first.getString("ckb")).assertIsDisplayed()
            compose.onNodeWithText(first.getString("stem")).assertIsDisplayed()
            click("Rename account", scroll = true)
            field("Account name", "Studio")
            click("Save account")
            expect { !model.busy && model.accounts.selected.name == "Studio" }
            click("Add account", scroll = true)
            field("Account name", "Reserve")
            click("Save account")
            expect { !model.busy && model.accounts.selectedIndex == 1 }
            awaitText(publicKey(1))
            compose.onNodeWithText(publicKey(0)).assertDoesNotExist()
            compose.onNodeWithText(second.getString("ckb")).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(second.getString("stem")).performScrollTo().assertIsDisplayed()

            compose.runOnUiThread { language.value = "zh-Hans" }
            compose.onNodeWithText("管理账户").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("签名公钥").assertIsDisplayed()
            capture("accounts-dark-zh", dark = true)
            click("选择账户", scroll = true)
            capture("choose-account-dark-zh", dark = true)
            compose.onNodeWithTag("wallet-account-0").performSemanticsAction(SemanticsActions.OnClick)
            expect { !model.busy && model.accounts.selectedIndex == 0 }
            awaitPickerClosed()
            awaitText(publicKey(0))
            compose.runOnUiThread { language.value = "en" }
            click("More", scroll = true)
            compose.onNodeWithTag("wallet-open-apps").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            click("Connected apps · 1", scroll = true)
            compose.onNodeWithText(site.origin).assertIsDisplayed()
            compose.onNodeWithText("Personal account · Studio").assertIsDisplayed()
            capture("connected-apps-light-en", dark = false)
            click(site.origin)
            compose.onNodeWithTag("wallet-app-origin").assertIsDisplayed()
            click("Connections")
            click("Stop sharing funding")
            expect { !model.busy && model.appGrants.singleOrNull()?.funding == false }
            click("Disconnect ${site.origin}")
            click("Disconnect")
            expect { !model.busy && model.appGrants.isEmpty() }
            assertEquals(emptyList<AppGrant>(), disk.apps().grants)
            click("More")
            compose.onNodeWithTag("settings-accounts").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            click("Account details")
            awaitText(publicKey(0))
            compose.onNodeWithContentDescription("Copy Signing public key").performSemanticsAction(SemanticsActions.OnClick)
            assertEquals(publicKey(0), clipboard())
            compose.onNodeWithContentDescription("Copy Stem address").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            assertEquals(first.getString("stem"), clipboard())
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    @Test
    fun searchesSigningAddressesAcrossBothChainsAndReturnsToTheActivePage() {
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "account-lookup").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val store = ViewModelStore()
        val profile = InstrumentationRegistry.getArguments().getString("stemWatchHoldingsFixture")
            ?.let(::testPaymentAssetProfile) ?: testWalletProfile("Workshop network")
        val first = identity(profile, 0)
        val second = identity(profile, 1)
        val trackedAddress = identity(profile, 2).getString("ckb")
        val watched = WatchAccount.create("Market monitor", RecipientChain.CKB, trackedAddress, profile)
        val network = "${testHash("01")}/${testHash("04")}"
        fun receipt(id: String, action: Action, recipient: String, index: Int = 0) =
            Receipt(testHash(id), action, recipient, "6500000000", "10000", network, "", "[]", 0, accountIndex = index)
        val ckbPending = receipt("61", Action.CKB, second.getString("ckb"))
        val stemPending = receipt("62", Action.STEM, second.getString("stem")).copy(submitted = true)
        val finished = receipt("63", Action.CKB, second.getString("ckb")).copy(ckbConfirmed = true)
        val otherAccountPending = receipt("64", Action.CKB, first.getString("ckb"), index = 1)
        try {
            WalletFiles(app).apply {
                create(PHRASE, PASSWORD)
                accounts(WalletAccounts.initial.rename(0, "Treasury").add("Treasury").select(0))
                profile(profile)
                watchedAccounts(listOf(watched))
                receipts(listOf(ckbPending, stemPending, finished, otherAccountPending))
            }
            val model = compose.runOnUiThread {
                val bars = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                testWalletModel(app, store)
            }
            compose.setContent { StemTheme(dark = false) { Wallet(model) } }
            field("Password", PASSWORD)
            click("Unlock")
            expect { model.unlocked && !model.busy }

            fun tap(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
            fun waitForOnly(tag: String, excluded: String) {
                compose.waitUntil(15_000) {
                    compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 &&
                        compose.onAllNodes(hasTestTag(excluded)).fetchSemanticsNodes().isEmpty()
                }
            }
            fun shortened(owner: JSONObject, chain: RecipientChain): String {
                val address = owner.getString(chain.profileKey)
                return "${chain.label} · ${address.take(12)}…${address.takeLast(6)}"
            }

            tap("wallet-tab-activity")
            compose.chooseActivityFilter("activity-filter-ckb", keepOpen = true)
            compose.chooseActivityFilter("activity-scope-all")
            tap("wallet-tab-assets")
            val pending = compose.onNodeWithTag("wallet-pending-activity").performScrollTo()
            pending.assertTextContains("2 pending transactions").assertTextContains("1 submission unconfirmed").assertIsDisplayed()
            capture("pending-home-light-en", dark = false)
            tap("wallet-pending-activity")
            compose.onNodeWithText("Pending transactions").assertIsDisplayed()
            compose.onNodeWithTag("activity-search-toggle").assertDoesNotExist()
            val activity = compose.onNodeWithTag("wallet-activity")
            for (entry in listOf(ckbPending, stemPending)) {
                activity.performScrollToNode(hasTestTag("receipt-${entry.id}"))
                compose.onNodeWithTag("receipt-${entry.id}").assertIsDisplayed()
            }
            compose.onNodeWithTag("receipt-${finished.id}").assertDoesNotExist()
            compose.onNodeWithTag("receipt-${otherAccountPending.id}").assertDoesNotExist()
            capture("pending-activity-light-en", dark = false)
            activity.performScrollToNode(hasTestTag("receipt-${ckbPending.id}"))
            tap("receipt-${ckbPending.id}")
            assertEquals(ckbPending.id, compose.runOnUiThread { model.displayedReceipt()?.id })
            compose.navigateUp("Pending transactions")
            compose.onNodeWithTag("activity-open").performScrollTo().assertTextContains("Open activity")
            tap("activity-open")
            compose.onNodeWithTag("activity-filter-summary").assertTextContains("CKB · All accounts", substring = true)
            compose.onNodeWithTag("receipt-${stemPending.id}").assertDoesNotExist()
            compose.onNodeWithTag("activity-clear-filters").assertIsDisplayed()
            capture("activity-filtered-light-en", dark = false)
            activity.performScrollToNode(hasTestTag("receipt-${finished.id}"))
            compose.onNodeWithTag("receipt-${finished.id}").assertIsDisplayed()
            tap("wallet-tab-assets")
            compose.onNodeWithTag("wallet-pending-activity").performScrollTo()
            tap("wallet-pending-activity")
            tap("wallet-tab-activity")
            compose.setActivityFiltersVisible(false)
            compose.onNodeWithTag("activity-filter-summary").assertTextContains("CKB · All accounts", substring = true)
            tap("activity-clear-filters")
            compose.onNodeWithTag("activity-filter-summary").assertTextContains("All chains · All accounts", substring = true)
            compose.onNodeWithTag("activity-clear-filters").assertDoesNotExist()
            capture("activity-cleared-light-en", dark = false)
            for (entry in listOf(ckbPending, stemPending, otherAccountPending, finished)) {
                activity.performScrollToNode(hasTestTag("receipt-${entry.id}"))
                compose.onNodeWithTag("receipt-${entry.id}").assertIsDisplayed()
            }
            tap("wallet-tab-assets")

            tap("wallet-account-picker")
            awaitText(shortened(second, RecipientChain.STEM))
            val firstRow = compose.onNodeWithTag("wallet-account-0")
            val secondRow = compose.onNodeWithTag("wallet-account-1")
            firstRow.assertTextContains("Treasury").assertTextContains(shortened(first, RecipientChain.CKB))
                .assertTextContains(shortened(first, RecipientChain.STEM))
            secondRow.assertTextContains("Treasury").assertTextContains(shortened(second, RecipientChain.CKB))
                .assertTextContains(shortened(second, RecipientChain.STEM))
            compose.onNodeWithTag("wallet-picker-library").assertIsDisplayed()
            capture("choose-account-light-en", dark = false)
            field("Search accounts", second.getString("ckb"))
            waitForOnly("wallet-account-1", "wallet-account-0")
            tap("wallet-account-1")
            expect { !model.busy && model.accounts.selectedIndex == 1 }
            awaitPickerClosed()
            assertEquals(second.getString("ckb"), compose.runOnUiThread { model.account?.getString("ckb") })

            tap("wallet-tab-activity")
            tap("wallet-account-picker")
            field("Search accounts", trackedAddress)
            waitForOnly("wallet-watch-${watched.key}", "wallet-account-1")
            tap("wallet-watch-${watched.key}")
            expect { !model.busy && model.watchSession?.entry == watched }
            awaitPickerClosed()
            compose.onNodeWithTag("read-only-wallet").assertIsDisplayed()
            compose.chooseActivityFilter("activity-direction-in")
            val history = compose.runOnUiThread { model.watchedActivityBrowser }
            val session = compose.runOnUiThread { model.watchSession }
            tap("wallet-account-picker")
            tap("wallet-picker-library")
            awaitPickerClosed()
            compose.onNodeWithTag("wallet-library").assertIsDisplayed()
            compose.navigateUp("Activity")
            compose.onNodeWithTag("read-only-wallet").assertIsDisplayed()
            compose.onNodeWithTag("activity-filter-summary").assertTextContains("CKB · Read-only account", substring = true)
            compose.runOnUiThread {
                assertSame(session, model.watchSession)
                assertSame(history, model.watchedActivityBrowser)
                assertEquals(ActivityDirection.IN, history.direction)
            }
            tap("wallet-account-picker")
            field("Search accounts", first.getString("stem"))
            waitForOnly("wallet-account-0", "wallet-watch-${watched.key}")
            tap("wallet-account-0")
            expect { !model.busy && model.watchSession == null && model.accounts.selectedIndex == 0 }
            awaitPickerClosed()
            compose.onNodeWithTag("wallet-activity").assertIsDisplayed()

            tap("wallet-account-picker")
            tap("wallet-picker-library")
            awaitPickerClosed()
            compose.onNodeWithTag("wallet-library").assertIsDisplayed()
            compose.navigateUp("Activity")
            compose.onNodeWithTag("wallet-activity").assertIsDisplayed()
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    @Test
    fun showsTheSigningKeyWithoutANetworkProfile() {
        val root = kotlin.io.path.createTempDirectory(test.targetContext.cacheDir.toPath(), "offline-account").toFile()
        val app = isolatedApplication(test.targetContext, root)
        val store = ViewModelStore()
        try {
            WalletFiles(app).create(PHRASE, PASSWORD)
            val model = compose.runOnUiThread { testWalletModel(app, store) }
            compose.setContent { StemTheme { Wallet(model) } }
            field("Password", PASSWORD)
            click("Unlock")
            expect { model.unlocked && !model.busy }
            compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("settings-accounts").performSemanticsAction(SemanticsActions.OnClick)
            click("Account details")
            awaitText(publicKey(0))
            compose.onNodeWithText("Set up a network to view the CKB and Stem addresses.").assertIsDisplayed()
            compose.onNode(hasText("Add read-only account") and hasClickAction()).assertIsNotEnabled()
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    private fun identity(profile: JSONObject, index: Int) = NativeWallet.json("account",
        JSONObject().put("profile", profile).put("account_index", index), PHRASE)

    private fun publicKey(index: Int) = NativeWallet.run("account_public_key", JSONObject().put("account_index", index), PHRASE) as String

    private fun clipboard() = compose.runOnUiThread {
        compose.activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
    }

    private fun expect(condition: () -> Boolean) = compose.waitUntil(15_000) { compose.runOnUiThread(condition) }

    private fun awaitText(label: String) = compose.waitUntil(15_000) { compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty() }

    private fun awaitPickerClosed() = compose.waitUntil(15_000) {
        compose.onAllNodes(hasTestTag("wallet-account-sheet")).fetchSemanticsNodes().isEmpty()
    }

    private fun click(text: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(text) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun field(label: String, value: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(value)

    private fun capture(name: String, dark: Boolean) {
        if (InstrumentationRegistry.getArguments().getString("stemAccountManagementScreens") != "true") return
        compose.waitForIdle()
        assertEquals(1f, compose.activity.resources.configuration.fontScale)
        val deadline = SystemClock.uptimeMillis() + 3_000
        do {
            val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
            try {
                assertEquals(1080, bitmap.width)
                assertEquals(2400, bitmap.height)
                val background = bitmap.getPixel(24, 400)
                val gestureHandle = bitmap.getPixel(bitmap.width / 2, bitmap.height - 32)
                if (dark == (Color.red(background) < 128) && dark == (Color.red(gestureHandle) > 128)) {
                    File(test.targetContext.filesDir, "account-management-$name.png").outputStream().use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    return
                }
            } finally {
                bitmap.recycle()
            }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Android did not apply both system bar colors for the $name screenshot")
    }

    private companion object {
        val PHRASE = ("abandon ".repeat(11) + "about").toByteArray()
        const val PASSWORD = "Synthetic account fixture"
    }
}
