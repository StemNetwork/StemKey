package org.stem.wallet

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
import androidx.compose.ui.test.assertIsNotEnabled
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
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class WalletLibraryFlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun legacyWalletAndRestoredWalletStaySeparateThroughSwitchRestartAndRemoval() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "wallet-library").toFile()
        val app = isolatedApplication(context, root)
        val picker = TestDocumentPicker()
        val legacy = WalletFiles(root)
        val initialStore = ViewModelStore()
        val restartedStore = ViewModelStore()
        val original = (NativeWallet.run("mnemonic") as String).toByteArray()
        val reserve = (NativeWallet.run("mnemonic") as String).toByteArray()
        val legacyProfile = testWalletProfile("Treasury network")
        val restoredProfile = testWalletProfile("Reserve network")
        val legacyAccounts = WalletAccounts.initial.add("Operating account")
        val restoredAccounts = WalletAccounts.initial.rename(0, "Reserve account")
        val originalAddress = account(legacyProfile, legacyAccounts.selectedIndex, original)
        val reserveAddress = account(restoredProfile, restoredAccounts.selectedIndex, reserve)
        assertNotEquals(originalAddress, reserveAddress)
        val network = "${testHash("01")}/${testHash("04")}"
        val contact = SavedRecipient(network, RecipientChain.CKB, originalAddress, "Treasury counterparty")
        val reserveContact = SavedRecipient(network, RecipientChain.CKB, reserveAddress, "Reserve counterparty")
        val legacyWatch = WatchAccount.create("Treasury monitor", RecipientChain.CKB, originalAddress, legacyProfile)
        val reserveWatch = WatchAccount.create("Reserve monitor", RecipientChain.CKB, reserveAddress, restoredProfile)
        val pending = Receipt(testHash("18"), Action.CKB, reserveAddress, "6500000000", "10000", network,
            "0x0123", "[]", 0, accountIndex = legacyAccounts.selectedIndex)
        val backup = File(root, "reserve-test.stembak")

        try {
            legacy.create(original, TREASURY_PASSWORD)
            legacy.accounts(legacyAccounts)
            legacy.contacts(listOf(contact))
            legacy.watchedAccounts(listOf(legacyWatch))
            legacy.receipts(listOf(pending))
            legacy.profile(legacyProfile)
            val originalVault = File(root, "wallet-v1").readBytes()
            backup.writeBytes(WalletBackup.encode(reserve,
                BackupContents(restoredAccounts, listOf(reserveContact), restoredProfile, listOf(reserveWatch)), FILE_PASSWORD))
            lateinit var model: WalletModel
            compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                model = testWalletModel(app, initialStore)
            }
            val current = mutableStateOf(model)
            compose.setContent {
                StemTheme {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                        key(current.value) { Wallet(current.value) }
                    }
                }
            }

            unlock(TREASURY_PASSWORD, model)
            openLibrary()
            click("Rename wallet")
            field("Wallet name", "Treasury")
            click("Save name")
            expect { !model.busy && model.walletLibrary.current?.name == "Treasury" }
            click("Add wallet")
            compose.onNodeWithText("Add wallet").assertIsDisplayed()
            assertFalse(model.unlocked)
            click("Cancel")
            compose.onNodeWithText("Unlock wallet").assertIsDisplayed()
            click("Wallets")
            click("Add wallet")
            click("Restore wallet")
            click("Restore from backup file")
            picker.result = Uri.fromFile(backup)
            click("Choose backup file")
            field("Backup file password", FILE_PASSWORD)
            click("Open backup")
            expect { !model.busy && model.backupReview?.selectedAccount?.name == "Reserve account" }
            capture("restore-review")
            val library = WalletLibraryStore(app).load().library
            assertEquals(1, library.wallets.size)
            assertNull(library.current?.defaultNumber)
            field("Wallet name", "Reserve")
            field("New wallet password · 12 characters minimum", RESERVE_PASSWORD)
            field("Confirm new wallet password", RESERVE_PASSWORD)
            click("Restore this wallet")
            expect { model.unlocked && !model.busy && model.walletLibrary.current?.name == "Reserve" }
            val reserveId = checkNotNull(model.walletLibrary.active)
            assertNotEquals(WalletLibrary.LEGACY, reserveId)
            assertEquals(reserveAddress, model.account?.getString("ckb"))
            assertEquals(restoredAccounts, model.accounts)
            assertEquals(restoredProfile.toString(), model.profile.toString())
            assertTrue(model.receipts.isEmpty())
            assertEquals(listOf(reserveContact), WalletFiles(app).contacts())
            assertEquals(listOf(reserveWatch), WalletFiles(app).watchedAccounts())
            assertArrayEquals(originalVault, File(root, "wallet-v1").readBytes())

            openLibrary()
            capture("wallets")
            select(WalletLibrary.LEGACY)
            expect { !model.unlocked && !model.busy && model.walletLibrary.active == WalletLibrary.LEGACY }
            capture("unlock")
            assertNull(model.account)
            assertNull(model.selectedReceipt)
            field("Password", RESERVE_PASSWORD)
            click("Unlock")
            expect { !model.busy && model.error?.contains("Incorrect password") == true }
            unlock(TREASURY_PASSWORD, model)
            assertEquals(originalAddress, model.account?.getString("ckb"))
            assertEquals(legacyAccounts, model.accounts)
            assertEquals(listOf(contact), WalletFiles(app).contacts())
            assertEquals(listOf(legacyWatch), WalletFiles(app).watchedAccounts())
            assertEquals(listOf(pending), model.receipts)

            compose.runOnUiThread {
                initialStore.clear()
                model = testWalletModel(app, restartedStore)
                current.value = model
            }
            assertFalse(model.unlocked)
            assertEquals("Treasury", model.walletLibrary.current?.name)
            click("Wallets")
            select(reserveId)
            expect { !model.busy && model.walletLibrary.active == reserveId }
            unlock(RESERVE_PASSWORD, model)
            openLibrary()
            click("Remove wallet")
            capture("remove")
            field("Wallet password", "Incorrect removal password")
            compose.onNodeWithText("Remove from device").assertIsNotEnabled()
            click("I saved this wallet’s recovery phrase or backup")
            click("Remove from device")
            expect { !model.busy && model.error?.contains("Incorrect password") == true }
            assertTrue(File(root, "wallets-v1/$reserveId/wallet-v1").exists())
            assertEquals(2, model.walletLibrary.wallets.size)
            field("Wallet password", RESERVE_PASSWORD)
            click("Remove from device")
            expect { !model.unlocked && !model.busy && model.walletLibrary.wallets.size == 1 }
            assertFalse(File(root, "wallets-v1/$reserveId").exists())
            assertArrayEquals(originalVault, File(root, "wallet-v1").readBytes())
            unlock(TREASURY_PASSWORD, model)
            assertEquals(listOf(pending), model.receipts)
        } finally {
            original.fill(0)
            reserve.fill(0)
            compose.runOnUiThread {
                initialStore.clear()
                restartedStore.clear()
            }
            root.deleteRecursively()
        }
    }

    @Test
    fun creationRequiresRecoveryConfirmationBeforePersisting() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "wallet-generate").toFile()
        val app = isolatedApplication(context, root)
        val store = ViewModelStore()
        try {
            val model = compose.runOnUiThread { testWalletModel(app, store) }
            compose.setContent { StemTheme { Wallet(model) } }
            click("Create wallet")
            expect { !model.busy && model.recovery != null }
            field("Password · 12 characters minimum", TREASURY_PASSWORD)
            field("Confirm password", TREASURY_PASSWORD)
            compose.onNodeWithText("Save wallet").assertIsNotEnabled()
            assertFalse(WalletFiles(app).exists())
            compose.onNode(hasText("I saved this recovery phrase") and hasClickAction()).performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            click("Save wallet")
            expect { model.unlocked && !model.busy && model.recovery == null }
            val library = WalletLibraryStore(app).load().library
            assertEquals(1, library.wallets.size)
            assertEquals(1, library.current?.defaultNumber)
            assertTrue(WalletFiles(app).exists())
        } finally {
            compose.runOnUiThread { store.clear() }
            root.deleteRecursively()
        }
    }

    @Test
    fun interruptedLegacyRemovalFinishesWithoutErasingOtherData() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "wallet-cleanup").toFile()
        val app = isolatedApplication(context, root)
        val phrase = (NativeWallet.run("mnemonic") as String).toByteArray()
        try {
            WalletFiles(root).create(phrase, TREASURY_PASSWORD)
            WalletFiles(root).profile(testWalletProfile("Legacy network"))
            val other = WalletLibraryStore(app).create(WalletLibrary.LEGACY, phrase, RESERVE_PASSWORD, "Reserve", null)
            val id = checkNotNull(other.library.active)
            val otherVault = File(root, "wallets-v1/$id/wallet-v1")
            val original = otherVault.readBytes()
            otherVault.writeBytes(File(root, "wallet-v1").readBytes())
            assertTrue(runCatching { other.files.unlock(TREASURY_PASSWORD).fill(0) }.isFailure)
            otherVault.writeBytes(original)
            val remainder = WalletLibrary(id, other.library.wallets.filter { it.id == id }, WalletLibrary.LEGACY)
            File(root, "wallet-library-v1").writeText(remainder.encode().toString())
            val unrelated = File(root, "unrelated-app-data").apply { writeText("retain") }

            val reopened = WalletLibraryStore(app).load()
            assertEquals(remainder.copy(pendingRemoval = null), reopened.library)
            assertFalse(File(root, "wallet-v1").exists())
            assertFalse(File(root, "network-v1").exists())
            assertEquals("retain", unrelated.readText())
            val unlocked = reopened.files.unlock(RESERVE_PASSWORD)
            try { assertArrayEquals(phrase, unlocked) } finally { unlocked.fill(0) }
        } finally {
            phrase.fill(0)
            root.deleteRecursively()
        }
    }

    private fun unlock(password: String, model: WalletModel) {
        field("Password", password)
        click("Unlock")
        expect { model.unlocked && !model.busy }
    }

    private fun openLibrary() {
        compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
        click("Wallets")
        compose.onNodeWithTag("wallet-library").assertIsDisplayed()
    }

    private fun select(id: String) = compose.onNodeWithTag("wallet-slot-$id").performScrollTo().assertIsEnabled()
        .performSemanticsAction(SemanticsActions.OnClick)

    private fun field(name: String, value: String) = compose.onNodeWithTag("wallet-field:$name").performScrollTo()
        .performTextReplacement(value)

    private fun click(label: String) = compose.onNode(hasText(label) and hasClickAction()).assertIsEnabled()
        .performSemanticsAction(SemanticsActions.OnClick)

    private fun expect(condition: () -> Boolean) = compose.waitUntil(20_000) { compose.runOnUiThread { condition() } }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemLibraryScreens") != "true") return
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.filesDir, "stem-library-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun account(profile: org.json.JSONObject, index: Int, phrase: ByteArray) = NativeWallet.json("account",
        org.json.JSONObject().put("profile", profile).put("account_index", index), phrase).getString("ckb")

    private companion object {
        const val TREASURY_PASSWORD = "Treasury test password"
        const val RESERVE_PASSWORD = "Reserve local test password"
        const val FILE_PASSWORD = "Reserve portable test password"
    }
}
