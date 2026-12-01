package org.stem.wallet

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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

class WalletDeviceTransferTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val relay by lazy {
        val value = InstrumentationRegistry.getArguments().getString("stemTransferRelay")
        assumeTrue(!value.isNullOrBlank())
        checkNotNull(value)
    }

    @Test
    fun migratesAReviewedWalletAndAcknowledgesOnlyAfterCreatingTheDestination() = migrateWallet(addToLibrary = false)

    @Test
    fun receivesFromSettingsWithoutLockingOrReplacingTheExistingWallet() = migrateWallet(addToLibrary = true)

    private fun migrateWallet(addToLibrary: Boolean) = withWallets { source, destination, profile ->
        val accounts = WalletAccounts.initial.rename(0, "Everyday").add("Savings")
        val address = NativeWallet.json("account", profile, ORIGINAL.toByteArray()).getString("ckb")
        val contacts = listOf(SavedRecipient("${testHash("01")}/${testHash("04")}", RecipientChain.CKB, address, "Studio treasurer"))
        val watched = listOf(WatchAccount.create("Studio balance", RecipientChain.CKB, address, profile))
        val (space, _) = proposal(profile, "Migration reserve", "Equipment invoice")
        val archived = testPortableWebsiteResult()
        WalletFiles(source).apply {
            create(ORIGINAL.toByteArray(), PASSWORD)
            accounts(accounts)
            contacts(contacts)
            watchedAccounts(watched)
            spaces(SpaceBook(listOf(space)))
            profile(profile)
            apps(AppBook(savedResults = listOf(archived)))
        }
        val originalDestination = WalletFiles(destination)
        val originalVault = if (addToLibrary) {
            originalDestination.create(OTHER.toByteArray(), PASSWORD)
            originalDestination.accounts(WalletAccounts.initial.rename(0, "Existing account"))
            File(WalletLibraryStore(destination).activeLocation().directory, "wallet-v1")
        } else null
        val originalCiphertext = originalVault?.readBytes()
        var from = model(source)
        var to = model(destination)
        fun openWalletReceiver() {
            if (addToLibrary) {
                if (!to.unlocked) unlock(to)
                tab("settings")
                click("Backups & recovery", scroll = true)
            }
            click("Restore wallet", scroll = addToLibrary)
            click("Receive wallet from another device", scroll = true)
            assertEquals(addToLibrary, compose.runOnUiThread { to.unlocked })
        }
        show(to)
        openWalletReceiver()
        val code = createCode(to, TransferKind.WALLET)
        capture("wallet-invite")
        click("Check for transfer")
        expect { to.transferWaiting && !to.busy }

        // Construct a new model over the same receiving storage, as after an app restart.
        to = model(destination)
        show(to)
        openWalletReceiver()
        expect { to.transfers?.incoming(TransferKind.WALLET)?.invitation?.code == code }
        compose.onNodeWithContentDescription("Device transfer QR").assertIsDisplayed()

        show(from)
        unlock(from)
        sendWalletScreen()
        field("HTTPS relay address", relay)
        field("Receiving code", code)
        field("Current wallet password", "incorrect password")
        click("Send encrypted wallet")
        expect { !from.busy && from.error?.contains("Incorrect password") == true }
        assertNull(from.transfers?.outgoing(TransferKind.WALLET))
        field("Current wallet password", PASSWORD)
        click("Send encrypted wallet")
        expect { !from.busy && from.transfers?.outgoing(TransferKind.WALLET)?.uploaded == true }
        capture("wallet-sent")
        assertFalse(File(source.noBackupFilesDir, "wallet-transfers-v1").readBytes().toString(Charsets.UTF_8).contains(code))
        compose.runOnUiThread { from.lock() }

        show(to)
        openWalletReceiver()
        click("Check for transfer")
        expect { !to.busy && to.transfers?.incoming(TransferKind.WALLET)?.frame != null }
        field("Wallet password on old device", "incorrect password")
        click("Review wallet")
        expect { !to.busy && to.error?.contains("Incorrect backup password") == true }
        assertEquals(addToLibrary, WalletFiles(destination).exists())
        assertFalse(from.transfers?.outgoing(TransferKind.WALLET)?.received == true)

        field("Wallet password on old device", PASSWORD)
        click("Review wallet")
        expect { !to.busy && to.transferWalletReview?.selectedAccount?.name == "Savings" }
        assertEquals(addToLibrary, compose.runOnUiThread { to.unlocked })
        if (addToLibrary) assertEquals(WalletLibrary.LEGACY, to.walletLibrary.active)
        assertEquals(1, to.transferWalletReview?.watchedAccounts)
        assertEquals(1, to.transferWalletReview?.spaces)
        assertEquals(1, to.transferWalletReview?.websiteResults)
        capture("wallet-review")
        click("Continue to password")
        capture("wallet-password")
        if (addToLibrary) field("Wallet name", "Transferred wallet")
        field("New wallet password · 12 characters minimum", NEW_PASSWORD)
        field("Confirm new wallet password", "mismatched destination password")
        compose.onNode(hasText("Restore this wallet") and hasClickAction()).assertIsNotEnabled()
        compose.onNodeWithText("Passwords must match").assertIsDisplayed()
        assertEquals(addToLibrary, WalletFiles(destination).exists())
        field("Confirm new wallet password", NEW_PASSWORD)
        click("Restore this wallet")
        expect { to.unlocked && !to.busy && to.accounts == accounts }
        val restored = WalletFiles(destination)
        if (originalVault != null) {
            assertEquals(2, to.walletLibrary.wallets.size)
            assertEquals("Transferred wallet", to.walletLibrary.current?.name)
            assertEquals("Existing account", originalDestination.accounts().selected.name)
            assertArrayEquals(originalCiphertext, originalVault.readBytes())
        }
        assertEquals(contacts, restored.contacts())
        assertEquals(watched, restored.watchedAccounts())
        assertEquals(listOf(space), restored.spaces().spaces)
        assertEquals(listOf(archived), restored.apps().savedResults)
        assertEquals(profile.toString(), restored.profile()?.toString())
        assertFalse(runCatching { restored.unlock(PASSWORD).fill(0) }.isSuccess)
        val phrase = restored.unlock(NEW_PASSWORD)
        try { assertArrayEquals(ORIGINAL.toByteArray(), phrase) } finally { phrase.fill(0) }
        assertTrue(WalletFiles(source).exists())
        from = model(source)
        show(from)
        unlock(from)
        expect { from.transfers?.outgoing(TransferKind.WALLET)?.received == true }
        sendWalletScreen()
        compose.onNodeWithText("Received on the other device").assertIsDisplayed()
        capture("wallet-confirmed")
    }

    @Test
    fun exchangesReviewedProposalsAndTheirVerifiedApprovalsWithoutPairing() = withWallets { source, destination, profile ->
        val (space, initial) = proposal(profile, "Shared studio", "Equipment invoice")
        WalletFiles(source).apply {
            create(ORIGINAL.toByteArray(), PASSWORD)
            profile(profile)
            spaces(SpaceBook().withProposal(initial))
        }
        WalletFiles(destination).apply {
            create(OTHER.toByteArray(), PASSWORD)
            profile(profile)
        }
        val from = model(source)
        val to = model(destination)
        show(to)
        unlock(to)
        val requestCode = receiveProposalCode(to)
        capture("proposal-invite")
        show(from)
        unlock(from)
        sendProposal(from, space, initial, requestCode)
        show(to)
        openProposalReceiver()
        click("Check for transfer")
        expect { !to.busy && to.transferProposalReview?.id == initial.id }
        assertEquals(1, to.transferProposalReview?.approvals)
        assertTrue(to.sharedProposals.isEmpty())
        capture("proposal-review")
        click("Save to Spaces")
        expect { !to.busy && to.sharedProposals.singleOrNull()?.id == initial.id }
        compose.onNodeWithTag("space-proposal-${initial.id}").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        expect { to.spaceReview?.id == initial.id }
        click("Approve proposal")
        expect { !to.busy && to.spaceReview?.approvals == 2 }
        val approved = checkNotNull(to.spaceReview)
        val finalized = NativeWallet.json("space_finalize", JSONObject().put("profile", profile).put("packet", JSONObject(approved.packet)))
        assertEquals(initial.txId, NativeWallet.run("ckb_transaction_hash", finalized.getJSONObject("transaction")))
        expect { from.transfers?.outgoing(TransferKind.PROPOSAL)?.received == true }
        click("Back", scroll = true)

        show(from)
        val replyCode = receiveProposalCode(from)
        show(to)
        sendProposal(to, space, approved, replyCode)
        show(from)
        openProposalReceiver()
        click("Check for transfer")
        expect { !from.busy && from.transferProposalReview?.approvals == 2 }
        capture("proposal-return")
        click("Save to Spaces")
        expect { !from.busy && from.sharedProposals.singleOrNull()?.approvals == 2 }
        assertEquals(initial.txId, from.sharedProposals.single().txId)
        assertTrue(from.receipts.isEmpty() && to.receipts.isEmpty())
        expect { to.transfers?.outgoing(TransferKind.PROPOSAL)?.received == true }
    }

    private val stores = mutableListOf<ViewModelStore>()
    private val active = mutableStateOf<WalletModel?>(null)

    private fun withWallets(block: (Application, Application, JSONObject) -> Unit) {
        relay
        val context = instrumentation.targetContext
        val root = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "device-transfer").toFile()
        try {
            val source = isolatedApplication(context, File(root, "source"))
            val destination = isolatedApplication(context, File(root, "destination"))
            compose.runOnUiThread {
                val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                compose.activity.enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            compose.setContent {
                StemTheme {
                    active.value?.let { wallet -> key(wallet) { Wallet(wallet) } }
                }
            }
            block(source, destination, testWalletProfile("Studio networks"))
        } finally {
            compose.runOnUiThread { stores.forEach { it.clear() } }
            root.deleteRecursively()
        }
    }

    private fun model(application: Application) = compose.runOnUiThread {
        val store = ViewModelStore()
        stores += store
        testWalletModel(application, store).also(WalletModel::start)
    }

    private fun show(wallet: WalletModel) {
        compose.runOnUiThread { active.value = wallet }
        compose.waitForIdle()
        expect { wallet.transfers != null }
    }

    private fun unlock(wallet: WalletModel) {
        field("Password", PASSWORD)
        click("Unlock")
        expect { wallet.unlocked && !wallet.busy }
    }

    private fun receiveProposalCode(wallet: WalletModel): String {
        openProposalReceiver()
        return createCode(wallet, TransferKind.PROPOSAL)
    }

    private fun openProposalReceiver() {
        tab("spaces")
        click("Receive a proposal from another device", scroll = true)
    }

    private fun createCode(wallet: WalletModel, kind: TransferKind): String {
        field("HTTPS relay address", relay)
        click("Create receiving code")
        expect { !wallet.busy && wallet.transfers?.incoming(kind) != null }
        return checkNotNull(wallet.transfers?.incoming(kind)).invitation.code
    }

    private fun sendWalletScreen() {
        tab("settings")
        click("Backups & recovery", scroll = true)
        click("Send wallet to another device", scroll = true)
    }

    private fun sendProposal(wallet: WalletModel, space: SharedSpace, proposal: SpaceProposal, code: String) {
        tab("spaces")
        compose.onNodeWithTag("shared-space-${space.id}").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("space-proposal-${proposal.id}").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        expect { wallet.spaceReview?.id == proposal.id }
        click("Send proposal to another device", scroll = true)
        field("HTTPS relay address", relay)
        field("Receiving code", code)
        click("Send proposal")
        expect { !wallet.busy && wallet.transfers?.outgoing(TransferKind.PROPOSAL)?.uploaded == true }
        click("Proposal", scroll = true)
        click("Back", scroll = true)
    }

    private fun proposal(profile: JSONObject, name: String, title: String) =
        testOfflineVaultProposal(profile, name, title, ORIGINAL.toByteArray(), OTHER.toByteArray())

    private fun expect(condition: () -> Boolean) {
        compose.waitUntil(20_000) { compose.runOnUiThread(condition) }
    }
    private fun tab(name: String) {
        if (name == "spaces") {
            compose.onNodeWithTag("wallet-tab-settings").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithTag("wallet-open-spaces").performSemanticsAction(SemanticsActions.OnClick)
        } else compose.onNodeWithTag("wallet-tab-$name").performSemanticsAction(SemanticsActions.OnClick)
    }
    private fun field(label: String, text: String) = compose.onNodeWithTag("wallet-field:$label").performTextReplacement(text)
    private fun click(text: String, scroll: Boolean = false) {
        val node = compose.onNode(hasText(text) and hasClickAction())
        if (scroll) node.performScrollTo()
        node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("stemTransferScreens") != "true") return
        compose.waitForIdle()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.filesDir, "transfer100-$name.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private companion object {
        val ORIGINAL = "abandon ".repeat(11) + "about"
        const val OTHER = "legal winner thank year wave sausage worth useful legal winner thank yellow"
        const val PASSWORD = "Synthetic source wallet password"
        const val NEW_PASSWORD = "Synthetic destination password"
    }
}
