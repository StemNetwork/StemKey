package org.stem.wallet

import android.app.Activity
import android.app.Application
import android.net.Uri
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

internal data class StakeChallenge(val title: Int, val value: String, val registrySequence: Long, val request: String? = null)
private data class ReceiptObservation(val wallet: WalletFiles, val receipt: Receipt)
private data class ReceiptSelection(val id: String, val allAccounts: Boolean)
private data class StoredProposal(val proposal: SpaceProposal, val addedApprovals: Boolean)
private data class PreparedBackup(val bytes: ByteArray, val copy: BackupCopy)
private data class BackupInspection(val review: BackupReview, val coverage: BackupCoverage?)
private data class BackupComparison(val wallet: WalletFiles, val copy: BackupCopy, val contents: BackupContents)
private typealias BackupReader<T> = (ByteArray, BackupContents, BackupReview) -> T

private val walletDraftJournal = Mutex()
// Persistence continues when Android tears down an activity or its ViewModel.
private val walletDraftStorageScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

internal class WalletModel(application: Application) : AndroidViewModel(application) {
    init { CkbLightRuntime.attach(application) }

    private val explorerPreferences = ExplorerPreferences(application)
    private val displaySettings = application.getSharedPreferences("wallet_display", Application.MODE_PRIVATE)
    var appearance by mutableStateOf(WalletAppearance.fromPreference(displaySettings.getString("appearance", null)))
        private set

    fun selectAppearance(value: WalletAppearance) {
        if (appearance == value) return
        displaySettings.edit().putString("appearance", value.preference).apply()
        appearance = value
    }

    private val libraryStore = WalletLibraryStore(application)
    private lateinit var files: WalletFiles
    private val ccc = CccCodec(application)
    private val journal = Mutex()
    private val appJournal = Mutex()
    private val spaceJournal = Mutex()
    private val receiptObservations = Channel<ReceiptObservation>(capacity = 64)
    private val ckbReceiptWake = Channel<Unit>(Channel.CONFLATED)
    private val stemReceiptWake = Channel<Unit>(Channel.CONFLATED)
    private var secret: ByteArray? = null
    internal var passkeys = PasskeyWallet()
    private var backupToSave: PreparedBackup? = null
    private var driveDownload: ByteArray? = null
    private var driveUpload: PreparedBackup? = null
    private var integration: Ledgers? = null
    private var refreshJob: Job? = null
    private var peerRefreshJob: Job? = null
    private var transferRefreshJob: Job? = null
    private var transferLoadJob: Job? = null
    private var inactivity: Job? = null
    private val marketSnapshots = mutableMapOf<String, MarketSnapshot>()
    var cachedMarketFeeBalance: Balance? = null
        private set
    var foreground by mutableStateOf(false)
        private set

    var walletLibrary by mutableStateOf(WalletLibrary(null, emptyList()))
        private set
    val exists get() = walletLibrary.current != null
    private enum class WalletEnrollment { ADD, RESTORE }
    private var enrollment by mutableStateOf<WalletEnrollment?>(null)
    val addingWallet get() = enrollment != null
    val restoringWallet get() = enrollment == WalletEnrollment.RESTORE
    var unlocked by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var networkCheck by mutableStateOf<NetworkCheck?>(null)
        private set
    var pendingPaymentLink by mutableStateOf<String?>(null)
        private set
    var pendingAppLink by mutableStateOf<String?>(null)
        private set
    var pendingMessageLink by mutableStateOf<String?>(null)
        private set
    var pendingContractLink by mutableStateOf<String?>(null)
        private set
    var profile by mutableStateOf<JSONObject?>(null)
        private set
    var account by mutableStateOf<JSONObject?>(null)
        private set
    var accounts by mutableStateOf(WalletAccounts.initial)
        private set
    private var contactBook by mutableStateOf<List<SavedRecipient>>(emptyList())
    private var paymentDrafts by mutableStateOf<Map<PaymentDraftScope, SavedPaymentDraft>>(emptyMap())
    private val pendingDraftWrites = mutableMapOf<WalletFiles, Any>()
    private var paymentDraftLoadFailed = false
    var paymentDraftStorageIssue by mutableStateOf(false)
        private set
    private var collectibleEdits by mutableStateOf<Map<CollectibleEditScope, CollectibleEditDraft>>(emptyMap())
    private val pendingCollectibleEditWrites = mutableMapOf<WalletFiles, Any>()
    private var collectibleEditsLoadFailed = false
    var collectibleEditStorageIssue by mutableStateOf(false)
        private set
    private val recipientAccountsLock = Mutex()
    private var recipientAccountAddresses by mutableStateOf<Map<Int, Map<RecipientChain, String>>>(emptyMap())
    private var showcase by mutableStateOf(AssetShowcase())
    var showcaseIssue by mutableStateOf<String?>(null)
        private set
    var watchedAccounts by mutableStateOf<List<WatchAccount>>(emptyList())
        private set
    var watchSession by mutableStateOf<WatchSession?>(null)
        private set
    var activityBrowser by mutableStateOf(ActivityBrowser())
        private set
    var assetActivityBrowser by mutableStateOf(ActivityBrowser())
        private set
    var watchedActivityBrowser by mutableStateOf(ActivityBrowser())
        private set
    fun resetAssetActivity() { assetActivityBrowser = ActivityBrowser() }
    var ckbBalance by mutableStateOf<Balance?>(null)
        private set
    var stemBalance by mutableStateOf<Balance?>(null)
        private set
    var ckbIndex by mutableStateOf<CkbIndexTip?>(null)
        private set
    private var ckbBalanceIndex: CkbIndexTip? = null
    var stemHead by mutableStateOf<Long?>(null)
        private set
    private var ckbWatchStatus by mutableStateOf<String?>(null)
    var ckbLightProgress by mutableStateOf<Pair<String, String>?>(null)
        private set
    private var ckbBalanceStatus by mutableStateOf<String?>(null)
    val ckbStatus get() = ckbWatchStatus ?: ckbBalanceStatus
    private var stemWatchStatus by mutableStateOf<String?>(null)
    private var stemBalanceStatus by mutableStateOf<String?>(null)
    val stemStatus get() = stemWatchStatus ?: stemBalanceStatus
    var plan by mutableStateOf<Plan?>(null)
        private set
    private var invalidatedPaymentReview by mutableStateOf<Plan?>(null)
    private var spaceBook by mutableStateOf(SpaceBook())
    private var appBook by mutableStateOf(AppBook())
    private var unsavedSigningResults by mutableStateOf<List<AppSigningRecovery>>(emptyList())
    var appStoreError by mutableStateOf<String?>(null)
        private set
    var openedExternalContract by mutableStateOf<String?>(null)
        private set
    var externalContractReview by mutableStateOf<ExternalContractReview?>(null)
        private set
    var externalContractMerge by mutableStateOf<ExternalContractMerge?>(null)
        private set
    private var browserCalls by mutableStateOf<List<PeerWebsiteCall>>(emptyList())
    var appReview by mutableStateOf<AppReview?>(null)
        private set
    var spaceReview by mutableStateOf<SpaceProposal?>(null)
        private set
    var spaceImport by mutableStateOf<SpaceImport?>(null)
        private set
    var communityImport by mutableStateOf<GovernanceInvitation?>(null)
        private set
    var pendingSpaceLink by mutableStateOf<String?>(null)
        private set
    private var spaceImportLink: String? = null
    var peerDevices by mutableStateOf<PeerDevices?>(null)
        private set
    var peerStoreError by mutableStateOf<String?>(null)
        private set
    var peerReview by mutableStateOf<PeerProposalReview?>(null)
        private set
    var peerContractReview by mutableStateOf<PeerContractReview?>(null)
        private set
    var peerInboxPreviews by mutableStateOf<Map<PeerInboxItem, PeerInboxPreview>>(emptyMap())
        private set
    var peerQueueNotice by mutableStateOf<String?>(null)
        private set
    var openedSpaceId by mutableStateOf<String?>(null)
        private set
    var openedGovernanceId by mutableStateOf<String?>(null)
        private set
    var stakeChallenge by mutableStateOf<StakeChallenge?>(null)
        private set
    var receipts by mutableStateOf<List<Receipt>>(emptyList())
        private set
    private var receiptSelection by mutableStateOf<ReceiptSelection?>(null)
    var selectedReceipt: String?
        get() = receiptSelection?.id
        private set(value) {
            if (receiptSelection?.id != value) clearReceiptRecheck()
            receiptSelection = value?.let { ReceiptSelection(it, allAccounts = false) }
        }
    var receiptRecheck by mutableStateOf<ReceiptRecheck?>(null)
        private set
    private var receiptRecheckJob: Job? = null
    var recovery by mutableStateOf<String?>(null)
        private set
    var passwordChanged by mutableStateOf(false)
        private set
    var passwordChangeOutcome by mutableStateOf<PasswordChangeOutcome?>(null)
        private set
    var biometricEnabled by mutableStateOf(false)
        private set
    var passkeyEnabled by mutableStateOf(false)
        private set
    var backupReady by mutableStateOf(false)
        private set
    var backupSaved by mutableStateOf(false)
        private set
    var recoveryCopy by mutableStateOf<BackupCopy?>(null)
        private set
    var recoveryChanges by mutableStateOf<List<BackupSection>?>(null)
        private set
    var backupReview by mutableStateOf<BackupReview?>(null)
        private set
    var googleBackups by mutableStateOf<List<DriveBackupEntry>?>(null)
        private set
    var googleNextPage by mutableStateOf<String?>(null)
        private set
    var googleBackupSelection by mutableStateOf<DriveBackupEntry?>(null)
        private set
    val googleBackupUsesPasskey get() = driveDownload?.let(PasskeyBackup::matches) == true
    var googleUploadReady by mutableStateOf(false)
        private set
    var transfers by mutableStateOf<TransferHub?>(null)
        private set
    var transferStoreError by mutableStateOf<String?>(null)
        private set
    var transferWalletReview by mutableStateOf<BackupReview?>(null)
        private set
    var transferProposalReview by mutableStateOf<SpaceProposal?>(null)
        private set
    var transferContractReview by mutableStateOf<TransferredContractReview?>(null)
        private set
    var transferWaiting by mutableStateOf(false)
        private set
    var proof by mutableStateOf<JSONObject?>(null)
        private set
    var messageProof by mutableStateOf<JSONObject?>(null)
        private set
    var rewardBundle by mutableStateOf<RewardBundle?>(null)
        private set
    var rewardDiscovery by mutableStateOf<RewardDiscovery?>(null)
        private set
    var cachedStakeRewardBalance by mutableStateOf<Balance?>(null)
        private set

    init {
        bindWallet(libraryStore.load())
        viewModelScope.launch { persistReceiptObservations() }
        viewModelScope.launch {
            snapshotFlow {
                recoveryCopy?.takeIf { unlocked && showcaseIssue == null && appStoreError == null }?.let {
                    BackupComparison(files, it, backupContents())
                }
            }.collectLatest { comparison ->
                recoveryChanges = null
                if (comparison != null) {
                    val changes = withContext(Dispatchers.Default) {
                        runCatching { BackupCoverage.capture(comparison.contents).changesSince(comparison.copy.coverage) }.getOrNull()
                    }
                    if (unlocked && files === comparison.wallet && recoveryCopy == comparison.copy) recoveryChanges = changes
                }
            }
        }
    }

    private fun bindWallet(wallet: LocalWallet) {
        transferLoadJob?.cancel()
        transferRefreshJob?.cancel()
        transfers?.close()
        transfers = null
        transferStoreError = null
        files = wallet.files
        passwordChangeOutcome = files.passwordChangeOutcome()
        recoveryCopy = files.recoveryCopy()
        recoveryChanges = null
        profile = wallet.profile
        accounts = wallet.accounts
        contactBook = wallet.contacts
        watchedAccounts = wallet.watchedAccounts
        receipts = wallet.receipts
        spaceBook = wallet.files.spaces()
        biometricEnabled = wallet.files.biometric() != null
        passkeyEnabled = wallet.files.passkey() != null
        walletLibrary = wallet.library
        unsavedSigningResults = unsavedSigningResults.filter { result -> wallet.library.wallets.any { it.id == result.wallet } }
        transferLoadJob = viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) { runCatching { wallet.files.transfers() } }
            if (files === wallet.files) {
                transfers = loaded.getOrNull()?.let { TransferHub(wallet.files, it) }
                transferStoreError = loaded.exceptionOrNull()?.let { "Saved device transfers could not be opened." }
                restartTransferPolling()
            }
        }
    }

    private fun perform(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                block()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                error = failure.message?.take(340) ?: "Wallet operation failed"
            } finally {
                busy = false
            }
        }
    }

    fun generate() = perform {
        check(!exists || addingWallet) { "Use Add wallet to create another wallet" }
        recovery = withContext(Dispatchers.Default) { NativeWallet.run("mnemonic") as String }
    }

    fun discardRecovery() { recovery = null }

    fun beginWalletAdd() = beginWalletEnrollment(WalletEnrollment.ADD)

    fun beginWalletRestore() = beginWalletEnrollment(WalletEnrollment.RESTORE)

    private fun beginWalletEnrollment(intent: WalletEnrollment) {
        if (busy || !walletLibrary.canAdd) return
        lock()
        enrollment = intent
    }

    fun cancelWalletAdd() {
        if (!busy) lock()
    }

    fun selectWallet(id: String) = perform {
        if (id == walletLibrary.active) return@perform
        val active = walletLibrary.active
        journal.withLock {
            val selected = withContext(Dispatchers.IO) { libraryStore.select(active, id) }
            lock()
            bindWallet(selected)
        }
    }

    fun renameWallet(name: String) = perform {
        val active = walletLibrary.active
        walletLibrary = withContext(Dispatchers.IO) { libraryStore.rename(active, name) }
    }

    fun removeWallet(password: String, recoveryConfirmed: Boolean) = perform {
        check(unlocked) { "Unlock this wallet before removing it" }
        require(recoveryConfirmed) { "Confirm you have this wallet's recovery phrase or backup" }
        val active = walletLibrary.active
        journal.withLock {
            val remaining = walletDraftJournal.withLock {
                withContext(Dispatchers.IO) { libraryStore.remove(active, password) }.also {
                    pendingDraftWrites.remove(files)
                    pendingCollectibleEditWrites.remove(files)
                }
            }
            lock()
            bindWallet(remaining)
            if (remaining.library.pendingRemoval != null) error = "Restart StemKey to finish clearing the removed wallet."
        }
    }

    fun create(phrase: String, password: String, confirmation: String, name: String? = null, recoveryConfirmed: Boolean = false,
        addToLibrary: Boolean = false) = perform {
        checkRestoreAccess(password, confirmation, addToLibrary)
        require(recovery == null || recoveryConfirmed) { "Confirm you saved the recovery phrase" }
        val active = walletLibrary.active
        val target = files
        val inherited = profile?.let { BackupContents(WalletAccounts.initial, emptyList(), it) }
        val bytes = phrase.trim().toByteArray()
        try {
            journal.withLock {
                check(files === target) { "The selected wallet changed." }
                checkRestoreDestination(addToLibrary)
                withContext(NonCancellable) {
                    val created = withContext(Dispatchers.IO) {
                        NativeWallet.run("validate_mnemonic", secret = bytes)
                        libraryStore.create(active, bytes, password, name, inherited)
                    }
                    lock()
                    bindWallet(created)
                    open(bytes.copyOf())
                }
            }
        } finally {
            bytes.fill(0)
        }
    }

    fun unlock(password: String) = perform {
        check(exists && !addingWallet) { "Choose the wallet to unlock" }
        val bytes = withContext(Dispatchers.IO) { files.unlock(password) }
        open(bytes)
    }

    suspend fun viewRecoveryPhrase(password: String, show: (ByteArray) -> Unit) {
        check(unlocked && watchSession == null) { "Unlock a signing wallet first." }
        val wallet = files
        val unlockedSecret = secret ?: error("Unlock your wallet first.")
        var phrase: ByteArray? = null
        try {
            withContext(Dispatchers.IO) { phrase = wallet.unlock(password) }
            val verified = checkNotNull(phrase)
            check(unlocked && watchSession == null && files === wallet && secret === unlockedSecret &&
                MessageDigest.isEqual(verified, unlockedSecret)) { "Unlock a signing wallet first." }
            show(verified)
        } finally {
            phrase?.fill(0)
        }
    }

    fun enableBiometric(activity: FragmentActivity, password: String) = perform {
        check(unlocked && watchSession == null) { "Unlock a signing wallet first." }
        val wallet = files
        val unlockedSecret = secret ?: error("Unlock your wallet first.")
        val alias = wallet.biometricAlias()
        val (fingerprint, phrase) = withContext(Dispatchers.IO) {
            wallet.vaultFingerprint() to wallet.unlock(password)
        }
        var saved = false
        try {
            check(MessageDigest.isEqual(phrase, unlockedSecret)) { "Wallet changed during biometric setup." }
            val record = BiometricWallet.enroll(activity, alias, fingerprint, phrase, wallet.biometricDomain(fingerprint)) ?: return@perform
            check(unlocked && files === wallet && secret === unlockedSecret) { "Wallet changed during biometric setup." }
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { wallet.saveBiometric(record) }
                saved = true
                biometricEnabled = true
            }
        } finally {
            phrase.fill(0)
            if (!saved) withContext(NonCancellable + Dispatchers.IO) { runCatching { BiometricWallet.delete(alias) } }
        }
    }

    fun unlockBiometric(activity: FragmentActivity) = perform {
        check(exists && !addingWallet && !unlocked) { "Choose the wallet to unlock." }
        val wallet = files
        val record = withContext(Dispatchers.IO) { wallet.biometric() }
        if (record == null) {
            biometricEnabled = false
            error("Use your wallet password to unlock.")
        }
        val bytes = try {
            BiometricWallet.unlock(activity, record, wallet.biometricDomain(record.vault)) ?: return@perform
        } catch (failure: Exception) {
            if (failure is BiometricKeyMissing || failure is KeyPermanentlyInvalidatedException) {
                withContext(Dispatchers.IO) { wallet.clearBiometric() }
                biometricEnabled = false
                error("Biometric unlock was reset. Use your wallet password.")
            }
            throw failure
        }
        try {
            check(wallet === files && !addingWallet && !unlocked &&
                withContext(Dispatchers.IO) { wallet.biometric() == record }) { "Wallet changed during biometric unlock." }
            open(bytes.copyOf())
        } finally { bytes.fill(0) }
    }

    fun disableBiometric() = perform {
        check(unlocked) { "Unlock your wallet first." }
        withContext(Dispatchers.IO) { files.clearBiometric() }
        biometricEnabled = false
    }

    fun enablePasskey(activity: Activity, password: String) = perform {
        check(unlocked && watchSession == null) { "Unlock a signing wallet first." }
        val wallet = files
        val active = secret ?: error("Unlock your wallet first.")
        val (fingerprint, phrase) = withContext(Dispatchers.IO) { wallet.vaultFingerprint() to wallet.unlock(password) }
        try {
            check(MessageDigest.isEqual(phrase, active)) { "Wallet changed during passkey setup." }
            val record = passkeys.enroll(activity, fingerprint, phrase, wallet.passkeyScope(fingerprint)) ?: return@perform
            check(unlocked && files === wallet && secret === active) { "Wallet changed during passkey setup." }
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { wallet.savePasskey(record) }
                passkeyEnabled = true
            }
        } finally { phrase.fill(0) }
    }

    fun unlockPasskey(activity: Activity) = perform {
        check(exists && !addingWallet && !unlocked) { "Choose the wallet to unlock." }
        val wallet = files
        val record = withContext(Dispatchers.IO) { wallet.passkey() }
        if (record == null) {
            passkeyEnabled = false
            error("Use your wallet password to unlock.")
        }
        val phrase = passkeys.unlock(activity, record, wallet.passkeyScope(record.vault)) ?: return@perform
        try {
            check(!addingWallet && !unlocked && files === wallet &&
                withContext(Dispatchers.IO) { wallet.passkey() == record }) { "Wallet changed during passkey unlock." }
            open(phrase.copyOf())
        } finally { phrase.fill(0) }
    }

    fun disablePasskey() = perform {
        check(unlocked) { "Unlock your wallet first." }
        withContext(Dispatchers.IO) { files.clearPasskey() }
        passkeyEnabled = false
    }

    fun changePassword(current: String, replacement: String, confirmation: String) = perform {
        check(unlocked) { "Unlock your wallet first" }
        newWalletPasswordProblem(replacement)?.let { error(it) }
        require(replacement == confirmation) { "Passwords must match" }
        require(current != replacement) { "Choose a different password" }
        val wallet = files
        try {
            withContext(Dispatchers.IO) { wallet.changePassword(current, replacement) }
        } finally {
            val outcome = withContext(Dispatchers.IO) { wallet.passwordChangeOutcome() }
            if (files === wallet) passwordChangeOutcome = outcome
        }
        if (files !== wallet) return@perform
        biometricEnabled = false
        passkeyEnabled = false
        passwordChanged = unlocked
    }

    fun resetPasswordChange() {
        if (!busy) {
            passwordChanged = false
            dismissError()
        }
    }

    fun prepareBackup(password: String) = perform {
        val backup = encryptedBackup(password)
        backupToSave?.bytes?.fill(0)
        backupToSave = backup
        backupReady = true
        backupSaved = false
    }

    fun preparePasskeyBackup(activity: Activity) = perform {
        val backup = encryptedPasskeyBackup(activity) ?: return@perform
        backupToSave?.bytes?.fill(0)
        backupToSave = backup
        backupReady = true
        backupSaved = false
    }

    private suspend fun encryptedPasskeyBackup(activity: Activity): PreparedBackup? {
        check(unlocked && watchSession == null) { "Unlock a signing wallet first." }
        val wallet = files
        val active = secret ?: error("Unlock your wallet first.")
        val record = withContext(Dispatchers.IO) { wallet.passkey() } ?: error("Set up passkey unlock for this wallet first.")
        val binding = PasskeyBinding.fresh(record.binding.rp, record.binding.credential)
        val material = passkeys.evaluate(activity, binding) ?: return null
        val snapshot = active.copyOf()
        try {
            check(unlocked && files === wallet && secret === active &&
                withContext(Dispatchers.IO) { wallet.passkey() == record }) { "Wallet changed while creating the backup." }
            val contents = backupContents()
            val savedAt = Instant.now()
            val backup = withContext(Dispatchers.IO) {
                val copy = BackupCopy(savedAt, BackupCopyMethod.FILE, BackupCoverage.capture(contents))
                PreparedBackup(PasskeyBackup.encode(snapshot, contents, binding, material, savedAt), copy)
            }
            if (!unlocked || files !== wallet || secret !== active) {
                backup.bytes.fill(0)
                error("Wallet changed while creating the backup.")
            }
            return backup
        } finally {
            material.fill(0)
            snapshot.fill(0)
        }
    }

    private suspend fun encryptedBackup(password: String, forTransfer: Boolean = false): PreparedBackup {
        val expected = secret?.copyOf() ?: error("Unlock your wallet first")
        val wallet = files
        try {
            val contents = backupContents()
            val savedAt = Instant.now()
            val backup = withContext(Dispatchers.IO) {
                val phrase = wallet.unlock(password)
                try {
                    check(MessageDigest.isEqual(phrase, expected)) { "Wallet changed. Unlock it and try again." }
                    val copy = BackupCopy(savedAt, BackupCopyMethod.FILE, BackupCoverage.capture(contents))
                    PreparedBackup(WalletBackup.encode(phrase, contents, password, savedAt), copy)
                } finally {
                    phrase.fill(0)
                }
            }
            if (!unlocked || files !== wallet) {
                backup.bytes.fill(0)
                error("Wallet changed. Unlock it and try again.")
            }
            if (forTransfer && backup.bytes.size > TransferKind.WALLET.maxPayload) {
                backup.bytes.fill(0)
                error("This wallet is too large for a receiving code. Create an encrypted backup file to move it.")
            }
            return backup
        } finally {
            expected.fill(0)
        }
    }

    fun savePreparedBackup(uri: Uri?) = perform {
        val backup = backupToSave ?: return@perform
        backupToSave = null
        backupReady = false
        val wallet = files
        try {
            if (uri == null) return@perform
            check(unlocked) { "Unlock your wallet first" }
            try {
                withContext(Dispatchers.IO) {
                    val stream = getApplication<Application>().contentResolver.openOutputStream(uri, "wt")
                        ?: throw java.io.IOException()
                    stream.use { it.write(backup.bytes) }
                }
            } catch (failure: java.io.IOException) {
                throw IllegalStateException("Couldn't save the encrypted backup.", failure)
            } catch (failure: SecurityException) {
                throw IllegalStateException("Couldn't save the encrypted backup.", failure)
            }
            if (unlocked && files === wallet) {
                recordRecoveryCopy(wallet, backup.copy)
                if (unlocked && files === wallet) backupSaved = true
            }
        } finally {
            backup.bytes.fill(0)
        }
    }

    fun clearBackupReview() {
        if (!busy) {
            backupReview = null
            dismissError()
        }
    }

    fun resetBackup() {
        backupReview = null
        backupReady = false
        backupSaved = false
        backupToSave?.bytes?.fill(0)
        backupToSave = null
        googleBackups = null
        googleNextPage = null
        clearGoogleDownload()
        driveUpload?.bytes?.fill(0)
        driveUpload = null
        googleUploadReady = false
    }

    fun inspectBackup(uri: Uri, password: String, checkWallet: Boolean) = perform {
        inspectBackupContents(password, checkWallet) { readBackup(uri) }
    }

    suspend fun isPasskeyBackup(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        getApplication<Application>().contentResolver.openInputStream(uri)?.use { PasskeyBackup.matches(it) } == true
    }

    fun inspectPasskeyBackup(activity: Activity, uri: Uri, checkWallet: Boolean) = perform {
        inspectPasskeyBackupContents(activity, checkWallet) { readBackup(uri) }
    }

    private suspend fun inspectPasskeyBackupContents(activity: Activity, checkWallet: Boolean, read: () -> ByteArray) {
        backupReview = null
        val wallet = files
        val (sealed, digest) = withContext(Dispatchers.IO) { readPasskeyBackup(read) }
        val material = passkeys.evaluate(activity, sealed.binding) ?: return
        try {
            check(wallet === files) { "Wallet changed while opening the passkey backup." }
            inspectBackupWith(checkWallet) { use ->
                withContext(Dispatchers.IO) { PasskeyBackup.read(sealed, material, digest, use) }
            }
        } finally { material.fill(0) }
    }

    private suspend fun inspectBackupContents(password: String, checkWallet: Boolean, read: () -> ByteArray) {
        inspectBackupWith(checkWallet) { use ->
            withContext(Dispatchers.IO) {
                val data = read()
                try { WalletBackup.read(data, password, use) } finally { data.fill(0) }
            }
        }
    }

    private suspend fun inspectBackupWith(checkWallet: Boolean, decode: suspend (BackupReader<BackupInspection>) -> BackupInspection) {
        backupReview = null
        val wallet = files
        val active = secret
        val currentContents = if (checkWallet) backupContents() else null
        val current = if (checkWallet) active?.copyOf() ?: error("Unlock your wallet first") else null
        try {
            val inspection = decode { phrase, contents, preview ->
                validateBackup(phrase, contents)
                if (current != null) {
                    check(NativeWallet.run("wallet_identity", secret = current) == NativeWallet.run("wallet_identity", secret = phrase)) {
                        "This backup belongs to another wallet"
                    }
                }
                if (currentContents == null) BackupInspection(preview, null)
                else {
                    val coverage = BackupCoverage.capture(contents)
                    val changes = BackupCoverage.capture(currentContents).changesSince(coverage)
                    BackupInspection(preview.copy(changedSections = changes), coverage)
                }
            }
            if (checkWallet) {
                check(unlocked && files === wallet && secret === active) { "Unlock your wallet first" }
                val known = recoveryCopy
                val review = inspection.review
                if (known == null || review.savedAt >= known.savedAt || review.changedSections.isEmpty()) {
                    recordRecoveryCopy(wallet, BackupCopy(review.savedAt, BackupCopyMethod.CHECKED, checkNotNull(inspection.coverage)))
                }
            }
            if (files === wallet && (!checkWallet || (unlocked && secret === active))) backupReview = inspection.review
        } finally {
            current?.fill(0)
        }
    }

    private fun backupContents(): BackupContents {
        showcaseIssue?.let { error(it) }
        return BackupContents(accounts, contactBook, profile, watchedAccounts, spaceBook.spaces, showcase, spaceBook.councilResults,
            spaceBook.communities, AppRecovery.snapshot(appBook))
    }

    private suspend fun recordRecoveryCopy(wallet: WalletFiles, copy: BackupCopy) {
        val stored = withContext(Dispatchers.IO) { runCatching { wallet.saveRecoveryCopy(copy) }.isSuccess }
        if (stored && unlocked && files === wallet && recoveryCopy != copy) {
            recoveryChanges = null
            recoveryCopy = copy
        }
    }

    fun saveGoogleBackup(drive: GoogleDriveBackups, password: String) = perform {
        uploadGoogleBackup(drive) { encryptedBackup(password) }
    }

    fun saveGooglePasskeyBackup(activity: Activity, drive: GoogleDriveBackups) = perform {
        uploadGoogleBackup(drive) { encryptedPasskeyBackup(activity) }
    }

    private suspend fun uploadGoogleBackup(drive: GoogleDriveBackups, prepare: suspend () -> PreparedBackup?) {
        check(unlocked) { "Unlock your wallet first." }
        val backup = driveUpload ?: prepare()?.also { driveUpload = it } ?: return
        googleUploadReady = true
        val filesAtStart = files
        withContext(Dispatchers.IO) { drive.upload(backup.bytes) }
        check(unlocked && filesAtStart === files) { "Wallet changed while uploading its backup." }
        driveUpload = null
        backup.bytes.fill(0)
        googleUploadReady = false
        recordRecoveryCopy(filesAtStart, backup.copy.copy(method = BackupCopyMethod.DRIVE))
        if (unlocked && files === filesAtStart) backupSaved = true
    }

    fun listGoogleBackups(drive: GoogleDriveBackups, more: Boolean = false) = perform {
        val wallet = files
        val next = if (more) googleNextPage ?: return@perform else null
        val page = withContext(Dispatchers.IO) { drive.page(next) }
        check(files === wallet) { "Wallet changed while loading backups." }
        googleBackups = (if (more) googleBackups.orEmpty() + page.entries else page.entries).distinctBy { it.id }
        googleNextPage = page.next
    }

    fun getGoogleBackup(drive: GoogleDriveBackups, entry: DriveBackupEntry) = perform {
        val wallet = files
        val bytes = withContext(Dispatchers.IO) { drive.download(entry.id) }
        if (files !== wallet || entry.size != bytes.size) {
            bytes.fill(0)
            error("The Google Drive backup changed. Refresh the list and try again.")
        }
        clearGoogleDownload()
        driveDownload = bytes
        googleBackupSelection = entry
    }

    fun inspectGoogleBackup(password: String, checkWallet: Boolean) = perform {
        val bytes = driveDownload ?: error("Choose a Google Drive backup.")
        inspectBackupContents(password, checkWallet) { bytes.copyOf() }
    }

    fun inspectGooglePasskeyBackup(activity: Activity, checkWallet: Boolean) = perform {
        val bytes = driveDownload ?: error("Choose a Google Drive backup.")
        inspectPasskeyBackupContents(activity, checkWallet) { bytes.copyOf() }
    }

    fun restoreGoogleBackup(backupPassword: String, password: String, confirmation: String, name: String?,
        addToLibrary: Boolean = false) = perform {
        val reviewed = backupReview ?: error("Review the Google Drive backup first.")
        val bytes = driveDownload ?: error("Choose a Google Drive backup.")
        restoreBackupContents(backupPassword, password, confirmation, name, reviewed, addToLibrary = addToLibrary) { bytes.copyOf() }
    }

    fun restoreGooglePasskeyBackup(activity: Activity, password: String, confirmation: String, name: String?,
        addToLibrary: Boolean = false) = perform {
        val bytes = driveDownload ?: error("Choose a Google Drive backup.")
        restorePasskeyBackupContents(activity, password, confirmation, name, addToLibrary) { bytes.copyOf() }
    }

    fun clearGoogleDownload() {
        driveDownload?.fill(0)
        driveDownload = null
        googleBackupSelection = null
        backupReview = null
    }

    fun restoreBackup(uri: Uri, backupPassword: String, password: String, confirmation: String, name: String? = null,
        addToLibrary: Boolean = false) = perform {
        val approved = backupReview ?: error("Review the backup first")
        restoreBackupContents(backupPassword, password, confirmation, name, approved, addToLibrary = addToLibrary) { readBackup(uri) }
    }

    fun restorePasskeyBackup(activity: Activity, uri: Uri, password: String, confirmation: String, name: String?,
        addToLibrary: Boolean = false) = perform {
        restorePasskeyBackupContents(activity, password, confirmation, name, addToLibrary) { readBackup(uri) }
    }

    private suspend fun restorePasskeyBackupContents(activity: Activity, password: String, confirmation: String, name: String?,
        addToLibrary: Boolean, read: () -> ByteArray) {
        val approved = backupReview ?: error("Review the backup first")
        checkRestoreAccess(password, confirmation, addToLibrary)
        val target = files
        val (sealed, digest) = withContext(Dispatchers.IO) { readPasskeyBackup(read) }
        check(digest == approved.fileDigest) { "The backup file changed. Open it again to review." }
        val material = passkeys.evaluate(activity, sealed.binding) ?: return
        try {
            check(target === files && backupReview === approved) { "Review the backup again." }
            restoreReviewedBackup(password, confirmation, name, addToLibrary = addToLibrary) { use ->
                PasskeyBackup.read(sealed, material, digest, use)
            }
        } finally { material.fill(0) }
    }

    private suspend fun restoreBackupContents(backupPassword: String, password: String, confirmation: String, name: String?,
        approved: BackupReview, transferReceipt: TransferReceipt? = null, afterSave: suspend () -> Unit = {},
        addToLibrary: Boolean = false, read: () -> ByteArray) {
        restoreReviewedBackup(password, confirmation, name, transferReceipt, afterSave, addToLibrary) { use ->
            val file = read()
            try {
                check(WalletBackup.digest(file) == approved.fileDigest) { "The backup file changed. Open it again to review." }
                WalletBackup.read(file, backupPassword, use)
            } finally { file.fill(0) }
        }
    }

    private fun checkRestoreDestination(addToLibrary: Boolean) {
        if (addToLibrary) {
            check(exists && unlocked && watchSession == null) { "Unlock a signing wallet first." }
            check(walletLibrary.canAdd) { "You can save up to 16 wallets on this device" }
        } else {
            check(!exists || addingWallet) { "Use Add wallet to restore another wallet" }
        }
    }

    private fun checkRestoreAccess(password: String, confirmation: String, addToLibrary: Boolean) {
        checkRestoreDestination(addToLibrary)
        require(password == confirmation) { "Passwords must match" }
        newWalletPasswordProblem(password)?.let { error(it) }
    }

    private suspend fun restoreReviewedBackup(password: String, confirmation: String, name: String?, transferReceipt: TransferReceipt? = null,
        afterSave: suspend () -> Unit = {}, addToLibrary: Boolean = false, decode: (BackupReader<LocalWallet>) -> LocalWallet) {
        checkRestoreAccess(password, confirmation, addToLibrary)
        val active = walletLibrary.active
        val target = files
        var mnemonic: ByteArray? = null
        try {
            journal.withLock {
                check(files === target) { "Review the backup again." }
                checkRestoreAccess(password, confirmation, addToLibrary)
                withContext(NonCancellable) {
                    val restored = withContext(Dispatchers.IO) {
                        decode { phrase, contents, review ->
                            validateBackup(phrase, contents)
                            val copy = if (transferReceipt == null)
                                BackupCopy(review.savedAt, BackupCopyMethod.RESTORED, BackupCoverage.capture(contents)) else null
                            libraryStore.create(active, phrase, password, name, contents, transferReceipt, copy)
                                .also { mnemonic = phrase.copyOf() }
                        }
                    }
                    afterSave()
                    lock()
                    bindWallet(restored)
                    open(checkNotNull(mnemonic))
                    mnemonic = null
                }
            }
        } finally {
            mnemonic?.fill(0)
        }
    }

    private fun readPasskeyBackup(read: () -> ByteArray): Pair<PasskeyBackup.Sealed, String> {
        val data = read()
        return try { PasskeyBackup.parse(data) to WalletBackup.digest(data) } finally { data.fill(0) }
    }

    private fun readBackup(uri: Uri): ByteArray {
        val stream = getApplication<Application>().contentResolver.openInputStream(uri) ?: error("Couldn't open the backup file")
        return stream.use { input ->
            val bytes = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                require(count > 0) { "Couldn't read the backup file" }
                require(bytes.size() + count <= PasskeyBackup.MAX_BYTES) { "Backup file is too large" }
                bytes.write(chunk, 0, count)
            }
            bytes.toByteArray()
        }
    }

    private fun validateBackup(phrase: ByteArray, contents: BackupContents) {
        NativeWallet.run("validate_mnemonic", secret = phrase)
        var identity: String? = null
        contents.profile?.let { saved ->
            val candidate = deriveAccount(saved, contents.accounts.selectedIndex, phrase)
            identity = Ledgers(saved, candidate).identity
            for (space in contents.spaces.filter { it.belongsTo(saved) }) {
                val expected = SharedSpace.read(NativeWallet.json("space_policy", JSONObject().put("profile", saved)
                    .put("definition", space.definition)))
                require(expected == space) { "Shared space backup has a different Lock or address" }
            }
        }
        for (contract in contents.appHistory.contracts) {
            val signed = contract.result ?: continue
            val input = JSONObject().put("request", JSONObject(contract.content)).put("result", JSONObject(signed))
            if (contract.scope == identity) input.put("profile", checkNotNull(contents.profile))
            NativeWallet.run("contract_backup_check", input)
        }
    }

    private suspend fun open(bytes: ByteArray) {
        try {
            val wallet = files
            val entry = profile?.let { config ->
                withContext(Dispatchers.Default) {
                    val derived = deriveAccount(config, accounts.selectedIndex, bytes)
                    derived to Ledgers(config, derived)
                }
            }
            val devices = withContext(Dispatchers.IO) { runCatching { wallet.peers() } }
            val preferences = withContext(Dispatchers.IO) { runCatching { wallet.showcase() } }
            val apps = appJournal.withLock { withContext(Dispatchers.IO) { runCatching { wallet.apps() } } }
            val (drafts, edits) = walletDraftJournal.withLock {
                withContext(Dispatchers.IO) { runCatching { wallet.paymentDrafts() } to runCatching { wallet.collectibleEdits() } }
            }
            val consumedDrafts = receipts.mapNotNull(Receipt::paymentDraftId).toSet()
            val savedDrafts = drafts.getOrDefault(emptyMap())
            paymentDrafts = savedDrafts.filterValues { it.id !in consumedDrafts }
            paymentDraftLoadFailed = drafts.isFailure
            paymentDraftStorageIssue = paymentDraftLoadFailed
            val consumedEdits = receipts.mapNotNull(Receipt::collectibleEditDraftId).toSet()
            val savedEdits = edits.getOrDefault(emptyMap())
            collectibleEdits = savedEdits.filterValues { it.id !in consumedEdits }
            collectibleEditsLoadFailed = edits.isFailure
            collectibleEditStorageIssue = collectibleEditsLoadFailed
            showcase = preferences.getOrDefault(AssetShowcase())
            showcaseIssue = preferences.exceptionOrNull()?.let { "The saved asset showcase could not be opened." }
            peerDevices = devices.getOrNull()?.let { PeerDevices(wallet, it) }
            peerStoreError = devices.exceptionOrNull()?.let { "Saved device connections could not be opened." }
            appBook = apps.getOrDefault(AppBook())
            appStoreError = apps.exceptionOrNull()?.let { APP_STORE_UNAVAILABLE }
            secret?.fill(0)
            secret = bytes
            account = entry?.first
            integration = entry?.second
            unlocked = true
            if (passwordChangeOutcome != null) {
                passwordChangeOutcome = withContext(Dispatchers.IO) {
                    runCatching { wallet.acknowledgePasswordChange() }
                    wallet.passwordChangeOutcome()
                }
            }
            if (paymentDrafts.size != savedDrafts.size) queuePaymentDraftWrite()
            if (collectibleEdits.size != savedEdits.size) queueCollectibleEditWrite()
            restartRefresh()
            restartPeerPolling()
            restartTransferPolling()
        } catch (failure: Exception) {
            bytes.fill(0)
            throw failure
        }
    }

    private fun deriveAccount(config: JSONObject, index: Int, bytes: ByteArray): JSONObject =
        NativeWallet.json("account", JSONObject().put("profile", config).put("account_index", index), bytes)

    suspend fun signingPublicKey(index: Int): String {
        check(unlocked && watchSession == null && accounts.selectedIndex == index)
        val current = checkNotNull(secret)
        val seed = current.copyOf()
        try {
            val key = withContext(Dispatchers.Default) {
                NativeWallet.run("account_public_key", JSONObject().put("account_index", index), seed) as String
            }
            check(unlocked && watchSession == null && secret === current && accounts.selectedIndex == index)
            return key
        } finally {
            seed.fill(0)
        }
    }

    fun addAccount(name: String) = perform {
        updateAccounts(accounts.add(name))
        stopWatching()
    }
    fun renameAccount(index: Int, name: String) = perform { updateAccounts(accounts.rename(index, name)) }
    fun selectAccount(index: Int) = perform {
        val resumingSigner = watchSession != null && accounts.selectedIndex == index
        updateAccounts(accounts.select(index))
        if (resumingSigner) resetSigningActivity(preserveFilters = true)
        stopWatching()
    }

    fun addWatchedAccount(name: String, chain: RecipientChain, address: String) = perform {
        val config = profile ?: error("Connect a network before adding a read-only account")
        require(watchedAccounts.size < WatchAccount.LIMIT) { "You can save up to ${WatchAccount.LIMIT} read-only accounts" }
        val entry = withContext(Dispatchers.Default) { WatchAccount.create(name, chain, address, config) }
        require(watchedAccounts.none { it.key == entry.key }) { "This address is already watched" }
        saveWatchedAccounts(watchedAccounts + entry)
    }

    fun renameWatchedAccount(key: String, name: String) = perform {
        val previous = watchedAccounts.firstOrNull { it.key == key } ?: error("Read-only account is unavailable")
        val updated = previous.copy(name = WatchAccount.label(name))
        val current = watchSession
        val refreshed = current?.takeIf { it.entry.key == key }?.let {
            withContext(Dispatchers.Default) { WatchSession(updated, current.profile, current.openActivity) }
        }
        saveWatchedAccounts(watchedAccounts.map { if (it.key == key) updated else it })
        if (refreshed != null && watchSession === current) {
            watchedActivityBrowser = watchedActivityBrowser.forAccountChange(updated.activityChain)
            watchSession = refreshed
        }
    }

    fun removeWatchedAccount(key: String) = perform {
        val next = watchedAccounts.filterNot { it.key == key }
        saveWatchedAccounts(next)
        if (watchSession?.entry?.key == key) stopWatching()
    }

    private suspend fun saveWatchedAccounts(next: List<WatchAccount>) {
        check(unlocked) { "Unlock your wallet first" }
        if (next == watchedAccounts) return
        val wallet = files
        withContext(Dispatchers.IO) { wallet.watchedAccounts(next) }
        if (wallet === files) watchedAccounts = next
    }

    fun openWatchedAccount(key: String, keepActivity: Boolean = false) = perform {
        check(unlocked) { "Unlock your wallet first" }
        val entry = watchedAccounts.firstOrNull { it.key == key } ?: error("Read-only account is unavailable")
        val config = profile ?: error("Connect this address’s network first")
        val wallet = files
        val opened = withContext(Dispatchers.Default) { WatchSession(entry, config, openActivity = keepActivity) }
        check(unlocked && files === wallet && profile === config) { "Wallet or network changed" }
        refreshJob?.cancel()
        cancelReview()
        selectedReceipt = null
        watchedActivityBrowser = if (keepActivity) {
            val prior = if (watchSession == null) activityBrowser else watchedActivityBrowser
            activityBrowser.detail = null
            prior.forAccountChange(entry.activityChain)
        } else ActivityBrowser()
        watchSession = opened
    }

    fun stopWatching() {
        if (watchSession == null) return
        watchSession = null
        watchedActivityBrowser = ActivityBrowser()
        restartRefresh()
    }

    suspend fun watchedPortfolio(session: WatchSession): WatchedPortfolio {
        check(watchSession === session) { "Read-only account changed" }
        val result = withContext(Dispatchers.IO) { session.loadPortfolio() }
        check(watchSession === session) { "Read-only account changed" }
        return result
    }

    suspend fun watchedStake(session: WatchSession): StakePortfolio = readWatchedStake(session, session::loadStake)

    suspend fun watchedStakeRewards(session: WatchSession): Balance = readWatchedStake(session, session::loadStakeRewards)

    private suspend fun <T> readWatchedStake(session: WatchSession, read: () -> T): T {
        check(watchSession === session) { "Read-only account changed" }
        val result = withContext(Dispatchers.IO) { read() }
        check(watchSession === session) { "Read-only account changed" }
        return result
    }

    suspend fun recheckAccountBalances(): AccountRecheck = coroutineScope {
        val ledgers = integration ?: return@coroutineScope AccountRecheck.UNAVAILABLE
        fun current() = integration === ledgers && unlocked && watchSession == null
        val ckb = async {
            recheckBalance {
                val startingTip = ckbIndex
                val (at, balance) = withContext(Dispatchers.IO) {
                    val tip = ledgers.ckbIndexTip()
                    tip to ledgers.ckbBalance(tip)
                }
                val latest = ckbIndex
                val superseded = latest != null && (latest.height > at.height ||
                    (latest.height == at.height && latest != at && latest != startingTip))
                if (!current() || superseded || !publishCkbBalance(at, balance)) return@recheckBalance false
                if (ckbIndex != at) {
                    ckbIndex = at
                    ckbReceiptWake.trySend(Unit)
                }
                ckbWatchStatus = null
                true
            }
        }
        val stem = async {
            recheckBalance {
                val balance = withContext(Dispatchers.IO) { ledgers.stemBalance() }
                if (!current() || !publishStemBalance(balance)) return@recheckBalance false
                stemWatchStatus = null
                true
            }
        }
        val ckbChecked = ckb.await()
        val stemChecked = stem.await()
        when {
            ckbChecked && stemChecked -> AccountRecheck.CHECKED
            ckbChecked || stemChecked -> AccountRecheck.PARTIAL
            else -> AccountRecheck.UNAVAILABLE
        }
    }

    private suspend fun recheckBalance(load: suspend () -> Boolean): Boolean = try {
        load()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun publishCkbBalance(at: CkbIndexTip, balance: Balance): Boolean {
        if (ckbBalanceIndex?.let { at.height < it.height } == true) return false
        ckbBalanceIndex = at
        ckbBalance = balance
        ckbBalanceStatus = null
        return true
    }

    private fun publishStemBalance(balance: Balance): Boolean {
        val height = balance.height ?: return false
        if (stemBalance?.height?.let { height < it } == true) return false
        stemBalance = balance
        stemBalanceStatus = null
        return true
    }

    suspend fun watchedHistory(session: WatchSession, previous: ChainHistory?, asset: ActivityAsset? = null): ChainHistory {
        check(watchSession === session) { "Read-only account changed" }
        val result = withContext(Dispatchers.IO) { session.loadHistory(previous, asset) }
        check(watchSession === session) { "Read-only account changed" }
        return result
    }

    suspend fun indexedAssetDetails(selected: ActivitySelection, session: WatchSession? = null): List<ActivityAccountAssets> {
        if (session != null) {
            check(watchSession === session) { "Read-only account changed" }
            val result = withContext(Dispatchers.IO) { session.loadActivityAssetDetails(selected.row) }
            check(watchSession === session) { "Read-only account changed" }
            if (selected.row.chain == ActivityChain.CKB) watchedActivityBrowser.rememberCkbTypes(result)
            return result
        }
        val ledgers = signingLedgers()
        val scope = accounts
        val receipts = activityReceipts(selected.allAccounts)
        val archived = receipts.flatMap(ActivityAsset::previouslyUsed)
        val matched = receipts.firstOrNull(selected.row::matchesReceipt)
        val result = withContext(Dispatchers.IO) { ledgers.activityAssetDetails(selected.row, archived, matched) }
        check(unlocked && watchSession == null && integration === ledgers && accounts == scope) {
            "Wallet or network changed while loading transaction assets"
        }
        if (selected.row.chain == ActivityChain.CKB) activityBrowser.rememberCkbTypes(result)
        return result
    }

    fun watchedActivityAssetSearch(session: WatchSession): ActivityAssetSearch {
        val stem = session.entry.activityChain == ActivityChain.STEM
        suspend fun load(read: suspend () -> ActivityAssetResults): ActivityAssetResults {
            check(watchSession === session) { "Read-only account changed" }
            val result = withContext(Dispatchers.IO) { read() }
            check(watchSession === session) { "Read-only account changed" }
            return result
        }
        val ckb: (suspend (Boolean) -> ActivityAssetResults)? = if (stem) null else { _ -> load(session::loadCkbActivityAssets) }
        val known = session.activityAssets + watchedActivityBrowser.observedCkbTypes(0)
        return ActivityAssetSearch(known, stem && session.profile.optJSONObject("capped_token") != null,
            stem && session.profile.optJSONObject("collectible") != null, loadCkb = ckb) {
            load(session::loadActivityAssets)
        }
    }

    private suspend fun updateAccounts(updated: WalletAccounts) {
        check(unlocked) { "Unlock your wallet first" }
        if (updated == accounts) return
        val indexChanged = updated.selectedIndex != accounts.selectedIndex
        val config = profile
        val currentSecret = secret ?: error("Wallet is locked")
        val nextAccount = if (indexChanged && config != null) {
            val bytes = currentSecret.copyOf()
            try {
                withContext(Dispatchers.Default) { deriveAccount(config, updated.selectedIndex, bytes) }
            } finally {
                bytes.fill(0)
            }
        } else null
        val nextLedgers = if (nextAccount == null) null else Ledgers(checkNotNull(config), nextAccount)
        check(unlocked && secret === currentSecret) { "Wallet was locked" }
        withContext(Dispatchers.IO) { files.accounts(updated) }
        accounts = updated
        if (indexChanged && unlocked && secret === currentSecret) {
            refreshJob?.cancel()
            account = nextAccount
            integration = nextLedgers
            clearLedgerState(preserveActivityFilters = true)
            restartRefresh()
        } else resetSigningActivity(preserveFilters = true)
    }

    fun importProfile(text: String) = perform {
        networkCheck = null
        require(text.toByteArray().size <= 32 * 1024) { "Network profile exceeds 32 KiB" }
        val value = JSONObject(text)
        val bytes = secret?.copyOf() ?: error("Unlock first")
        val newAccount = try {
            withContext(Dispatchers.IO) {
                NativeWallet.run("profile", value)
                val newAccount = deriveAccount(value, accounts.selectedIndex, bytes)
                val ledgers = Ledgers(value, newAccount)
                ledgers.checkCkb()
                ledgers.checkStem()
                files.profile(value)
                newAccount
            }
        } finally { bytes.fill(0) }
        watchSession = null
        profile = value
        account = newAccount
        integration = Ledgers(value, newAccount)
        clearLedgerState()
        restartRefresh()
    }

    fun clearNetworkCheck() {
        if (!busy) networkCheck = null
    }

    fun checkNetworkEndpoints(config: JSONObject, endpoints: NodeEndpoints) = perform {
        val previous = signingLedgers()
        val owner = checkNotNull(account)
        val wallet = files
        fun current() = unlocked && profile === config && integration === previous && files === wallet
        check(current()) { "Wallet or network changed while editing node endpoints" }
        val edited = endpoints.changedFrom(config)
        val candidate = endpoints.applyTo(config)
        networkCheck = null
        val ledgers = withContext(Dispatchers.Default) {
            NativeWallet.run("profile", candidate)
            Ledgers(candidate, owner)
        }
        if (!current()) return@perform
        networkCheck = NetworkCheck()
        coroutineScope {
            launch {
                val result = probeEndpoint { ledgers.ckbIndexTip() }
                if (current()) networkCheck = checkNotNull(networkCheck).copy(ckb = result)
            }
            launch {
                val result = probeEndpoint { ledgers.checkStem() }
                if (current()) networkCheck = checkNotNull(networkCheck).copy(stem = result)
            }
        }
        if (!current() || networkCheck?.passed != true || !edited) return@perform
        journal.withLock {
            if (!current()) return@withLock
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { wallet.profile(candidate) }
                if (current()) {
                    profile = candidate
                    integration = ledgers
                    cancelReview()
                    restartRefresh()
                    networkCheck = checkNotNull(networkCheck).copy(saved = true)
                }
            }
        }
    }

    private suspend fun probeEndpoint(check: () -> Unit): NodeCheckStatus = withContext(Dispatchers.IO) {
        try {
            check()
            NodeCheckStatus.VERIFIED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val message = failure.message.orEmpty()
            if (message.endsWith("differs from the profile") || message == "This Stem deployment has no stake reward fund")
                NodeCheckStatus.DIFFERENT_DEPLOYMENT else NodeCheckStatus.UNAVAILABLE
        }
    }

    fun explorers(config: JSONObject? = profile): WalletExplorers = explorerPreferences.forProfile(config)

    fun saveExplorers(config: JSONObject, ckb: URI?, stem: URI?): Boolean {
        if (!unlocked || busy || profile !== config) return false
        explorerPreferences.save(config, ckb, stem)
        return true
    }

    private fun clearLedgerState(preserveActivityFilters: Boolean = false) {
        resetSigningActivity(preserveActivityFilters)
        watchedActivityBrowser = ActivityBrowser()
        recipientAccountAddresses = emptyMap()
        clearSpaceReview()
        clearAppReview()
        clearExternalContractReview()
        transferContractReview = null
        openedExternalContract = null
        clearPeerReview()
        peerInboxPreviews = emptyMap()
        browserCalls = emptyList()
        clearSpaceImport()
        openedSpaceId = null
        openedGovernanceId = null
        ckbBalance = null
        ckbIndex = null
        ckbBalanceIndex = null
        stemBalance = null
        stemHead = null
        ckbWatchStatus = null
        ckbLightProgress = null
        ckbBalanceStatus = null
        stemWatchStatus = null
        stemBalanceStatus = null
        cancelReview()
        stakeChallenge = null
        selectedReceipt = null
        proof = null
        messageProof = null
        rewardBundle = null
        rewardDiscovery = null
        cachedStakeRewardBalance = null
        marketSnapshots.clear()
        cachedMarketFeeBalance = null
    }

    private fun resetSigningActivity(preserveFilters: Boolean) {
        activityBrowser = if (preserveFilters) activityBrowser.forAccountChange() else ActivityBrowser()
        assetActivityBrowser = if (preserveFilters) assetActivityBrowser.forAccountChange() else ActivityBrowser()
    }

    private fun networkReceipts(): List<Receipt> = receipts.filter { it.network == integration?.identity }

    fun activeReceipts(): List<Receipt> = networkReceipts().filter { it.accountIndex == accounts.selectedIndex }

    fun activityReceipts(allAccounts: Boolean): List<Receipt> =
        if (allAccounts) networkReceipts() else activeReceipts()

    fun receipt(id: String): Receipt? = receipts.firstOrNull {
        it.id == id && it.network == integration?.identity && (it.accountIndex == accounts.selectedIndex || it.spaceProposal != null)
    }

    fun displayedReceipt(): Receipt? = receiptSelection?.let { selection ->
        if (selection.allAccounts) networkReceipts().firstOrNull { it.id == selection.id } else receipt(selection.id)
    }

    val displayingAllAccountReceipt get() = receiptSelection?.allAccounts == true

    fun receiptActivityAssets(item: Receipt): List<ActivityAsset> {
        val ledgers = integration ?: return emptyList()
        if (item.network != ledgers.identity) return emptyList()
        return (ledgers.activityAssets() + ActivityAsset.previouslyUsed(item)).distinctBy(ActivityAsset::searchKey)
            .filter { (it.fixedChain == null || it.fixedChain == item.activityChain) && it.receiptMatches(item) }
    }

    val sharedSpaces get() = spaceBook.spaces.filter { it.belongsTo(profile) }
    val sharedProposals get() = spaceBook.proposals.filter { it.space.belongsTo(profile) }
    val stemVaultAvailable get() = profile?.optJSONObject("shared_vault") != null
    val stemVaultApprovalLimit get() = profile?.optJSONObject("shared_vault")?.optInt("max_threshold") ?: 0
    val governanceAvailable get() = profile?.optJSONObject("governance") != null
    val governanceCommunities get() = spaceBook.communities.filter { it.belongsTo(profile) }

    fun openGovernance(community: GovernanceCommunity) { openedGovernanceId = community.id }
    fun closeOpenedGovernance() { openedGovernanceId = null }

    fun governanceReceipts(community: GovernanceCommunity): List<Receipt> =
        networkReceipts().filter { receipt ->
            receipt.action == Action.STEM_GOVERNANCE &&
                receipt.governance?.let(::JSONObject)?.optJSONObject("community")?.optString("id") == community.id
        }

    suspend fun governance(reference: JSONObject, walletAssets: Boolean = true): GovernanceSnapshot {
        val ledgers = signingLedgers()
        val result = withContext(Dispatchers.IO) { ledgers.governance(reference, walletAssets) }
        check(unlocked && integration === ledgers) { "Wallet or network changed while reading the community" }
        val entry = result.community
        if (spaceBook.communities.any { it.id == entry.id && it.name != entry.name }) {
            updateSpaces { it.withCommunity(entry) }
        }
        return result
    }

    suspend fun governanceWalletAssets(): List<GovernanceAsset> {
        val ledgers = signingLedgers()
        val result = withContext(Dispatchers.IO) { ledgers.governanceWalletAssets() }
        check(unlocked && integration === ledgers) { "Wallet or network changed while reading the voting assets" }
        return result
    }

    fun reviewGovernance(form: JSONObject) = perform {
        val ledgers = signingLedgers()
        if (form.getString("operation") == GovernanceOperation.CREATE.wire) {
            require(spaceBook.communities.size < 64) { "This wallet already has 64 communities" }
        }
        val history = networkReceipts()
        val reviewed = withContext(Dispatchers.IO) { ledgers.governancePlan(form, history) }
        check(unlocked && integration === ledgers) { "Wallet or network changed during governance review" }
        plan = reviewed
    }

    private fun spaceBody() = JSONObject().put("profile", profile ?: error("Connect a network first"))

    private suspend fun updateSpaces(change: suspend (SpaceBook) -> SpaceBook) = spaceJournal.withLock {
        val wallet = files
        val previous = spaceBook
        val updated = change(previous)
        check(wallet === files) { "Wallet changed while saving a space." }
        if (updated == previous) return@withLock
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { wallet.spaces(updated) }
            if (wallet === files) spaceBook = updated
        }
    }

    private suspend fun storeProposal(proposal: SpaceProposal, requireExisting: Boolean = false): StoredProposal? {
        val scope = profile ?: error("Connect this proposal’s network first.")
        var saved: StoredProposal? = null
        updateSpaces { current ->
            val existing = current.proposals.firstOrNull { it.id == proposal.id }
            if (requireExisting && existing == null) return@updateSpaces current
            val merged = mergeSpaceProposal(scope, existing, proposal)
            check(unlocked && profile === scope) { "Wallet or network changed while saving the proposal." }
            saved = StoredProposal(merged, merged.approvals > (existing?.approvals ?: 0))
            if (merged == existing) current else current.withProposal(merged)
        }
        return saved
    }

    private suspend fun mergeSpaceProposal(scope: JSONObject, existing: SpaceProposal?, proposed: SpaceProposal): SpaceProposal =
        if (existing == null || existing.packet == proposed.packet) proposed else withContext(Dispatchers.Default) {
            SpaceProposal.read(NativeWallet.json("space_merge", JSONObject().put("profile", scope)
                .put("packet", JSONObject(existing.packet)).put("other", JSONObject(proposed.packet))))
        }

    private fun spaceDefinition(name: String, members: List<String>, threshold: Int, unlockAt: Long, council: Boolean,
        chain: RecipientChain = RecipientChain.CKB): JSONObject {
        val config = profile ?: error("Connect a network first")
        val network = config.getJSONObject(chain.profileKey)
        val onStem = chain == RecipientChain.STEM
        require(!onStem || stemVaultAvailable) { "Choose a supported vault on this network" }
        return JSONObject().put("format", if (onStem) STEM_SPACE_FORMAT else SPACE_FORMAT)
            .put("genesis", network.getString("genesis").lowercase()).put("name", name)
            .put("threshold", threshold).put("members", JSONArray(members)).put("unlock_at", unlockAt)
            .apply {
                if (onStem || council) put(if (onStem) "namespace" else "council",
                    "0x" + ByteArray(32).also(java.security.SecureRandom()::nextBytes).toHexString())
                if (onStem) put("network", network.getString("network"))
                    .put("program", config.getJSONObject("shared_vault").getString("code_hash"))
                if (onStem && council) put("council", true)
            }
    }

    fun createSpace(name: String, members: List<String>, threshold: Int, unlockAt: Long, council: Boolean = false,
        chain: RecipientChain = RecipientChain.CKB) = perform {
        check(unlocked && watchSession == null) { "Unlock a signing wallet first" }
        val definition = spaceDefinition(name, members, threshold, unlockAt, council, chain)
        val input = spaceBody().put("definition", definition)
        val space = withContext(Dispatchers.Default) { SharedSpace.read(NativeWallet.json("space_policy", input)) }
        updateSpaces { it.withSpace(space) }
        openedSpaceId = space.id
    }

    fun closeOpenedSpace() { openedSpaceId = null }

    suspend fun sharedSpaceBalance(space: SharedSpace): SpaceBalance {
        val ledgers = signingLedgers()
        val result = withContext(Dispatchers.IO) { ledgers.spaceBalance(space) }
        check(unlocked && integration === ledgers) { "Wallet or network changed while loading this space" }
        return result
    }

    suspend fun spaceNetworkTime(chain: RecipientChain): Long {
        val ledgers = signingLedgers()
        val result = withContext(Dispatchers.IO) { ledgers.spaceNetworkTime(chain) }
        check(unlocked && integration === ledgers) { "Wallet or network changed while checking time" }
        return result
    }

    fun prepareSpaceProposal(space: SharedSpace, title: String, recipient: String, amount: String, fee: String, days: String,
        asset: PaymentAsset? = null, motion: JSONObject? = null) = perform {
        val ledgers = signingLedgers()
        val history = networkReceipts()
        val lifetime = days.trim().toIntOrNull() ?: error("Enter an approval period in days")
        val proposal = withContext(Dispatchers.IO) { ledgers.prepareSpaceProposal(space, title, recipient, amount, fee, lifetime, history, asset, motion) }
        check(unlocked && integration === ledgers) { "Wallet or network changed while preparing this proposal" }
        spaceReview = proposal
    }

    fun proposeCouncilRules(space: SharedSpace, title: String, details: String, members: List<String>, threshold: Int, fee: String, days: String) =
        prepareSpaceProposal(space, title, "", "", fee, days, motion = JSONObject().put("kind", "policy").put("details", details)
            .put("next", spaceDefinition(space.name, members, threshold, space.unlockAt, true, space.chain)))

    fun clearSpaceReview() { spaceReview = null; peerQueueNotice = null }

    fun openSpaceProposal(id: String) = perform {
        val saved = sharedProposals.firstOrNull { it.id == id } ?: error("Proposal is unavailable")
        val input = spaceBody().put("packet", JSONObject(saved.packet))
        spaceReview = withContext(Dispatchers.Default) { SpaceProposal.read(NativeWallet.json("space_inspect", input)) }
    }

    fun saveSpaceProposal() = perform {
        val proposal = spaceReview ?: error("Review a proposal first")
        spaceReview = checkNotNull(storeProposal(proposal)).proposal
    }

    fun queueSpaceLink(link: String?) {
        if (link != null && link.length <= SpaceInvitationLink.MAX_LENGTH && SpaceInvitationLink.looksLike(link)) {
            pendingSpaceLink = link
        }
    }

    fun clearSpaceLink(link: String) {
        if (pendingSpaceLink == link) pendingSpaceLink = null
    }

    fun previewSpaceLink(link: String) = perform {
        readSpaceImport(SpaceInvitationLink.document(link))
        spaceImportLink = link
    }

    fun previewSpaceImport(raw: String, communityOnly: Boolean = false) = perform {
        val input = raw.trim()
        val document = if (SpaceInvitationLink.looksLike(input)) SpaceInvitationLink.document(input) else input
        readSpaceImport(document, communityOnly)
    }

    fun previewVaultSpend(raw: String, chain: RecipientChain, block: String) = perform {
        val id = parseActivityId(raw.trim()) ?: error("Enter a complete transaction ID")
        val height = if (chain == RecipientChain.STEM && block.isNotBlank()) {
            val parsed = block.trim().toLongOrNull()
            require(parsed != null && parsed > 0L) { "Enter a valid Stem block height" }
            parsed
        } else null
        val genesis = profile?.optJSONObject(chain.profileKey)?.getString("genesis") ?: error("Import a network profile")
        readSpaceImport(VaultSpendReference(genesis, id, chain, height).encode().toString())
    }

    private suspend fun readSpaceImport(raw: String, communityOnly: Boolean = false) {
        clearSpaceImport()
        check(unlocked && watchSession == null) { "Unlock a signing wallet first" }
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_SPACE_FILE_BYTES) { "Space document is too large" }
        val document = parseActivityId(raw)?.let { id ->
            require(!communityOnly) { "Choose a community invitation" }
            val genesis = profile?.optJSONObject("ckb")?.getString("genesis") ?: error("Import a network profile")
            VaultSpendReference(genesis, id).encode()
        } ?: JSONObject(raw)
        val format = document.optString("format")
        if (format == STEM_COMMUNITY_FORMAT) {
            require(raw.toByteArray(Charsets.UTF_8).size <= 4096) { "Community reference is too large" }
            val ledgers = signingLedgers()
            val preview = withContext(Dispatchers.IO) { ledgers.governanceInvitation(document) }
            check(unlocked && integration === ledgers && watchSession == null) { "Wallet or network changed while reading the community" }
            communityImport = preview
            return
        }
        require(!communityOnly) { "Choose a community invitation" }
        if (format == VAULT_SPEND_FORMAT) {
            val reference = VaultSpendReference.read(document)
            val ledgers = signingLedgers()
            val wallet = files
            val spend = withContext(Dispatchers.IO) { ledgers.discoverVaultSpend(reference) }
            check(unlocked && integration === ledgers && files === wallet && watchSession == null) {
                "Wallet or network changed while opening the request."
            }
            spaceImport = SpaceImport(spend.spaces.first(), spend = spend)
            return
        }
        val scope = profile
        val wallet = files
        val input = spaceBody()
        val proposals = sharedProposals
        val preview = withContext(Dispatchers.Default) {
            when (format) {
                SPACE_FORMAT, STEM_SPACE_FORMAT -> SpaceImport(SharedSpace.read(NativeWallet.json("space_policy", input.put("definition", document))))
                SPACE_PROPOSAL_FORMAT, STEM_SPACE_PROPOSAL_FORMAT -> {
                    val read = SpaceProposal.read(NativeWallet.json("space_inspect", input.put("packet", document)))
                    val existing = proposals.firstOrNull { it.id == read.id }
                    val proposal = if (existing == null) read else SpaceProposal.read(NativeWallet.json("space_merge",
                        input.put("packet", JSONObject(existing.packet)).put("other", JSONObject(read.packet))))
                    SpaceImport(proposal.space, proposal)
                }
                else -> error("Choose a Stem space, proposal or community file")
            }
        }
        check(unlocked && watchSession == null && scope === profile && wallet === files) {
            "Wallet or network changed while opening the request."
        }
        spaceImport = preview
    }

    fun clearSpaceImport() {
        spaceImport = null
        communityImport = null
        spaceImportLink = null
    }

    fun selectImportedVault(id: String) {
        if (busy) return
        val preview = spaceImport ?: return
        val space = preview.spend?.spaces?.firstOrNull { it.id == id } ?: return
        spaceImport = preview.copy(space = space)
    }

    fun acceptSpaceImport() = perform {
        check(unlocked && watchSession == null) { "Unlock a signing wallet first" }
        val link = spaceImportLink
        val community = communityImport?.community
        if (community != null) {
            check(community.belongsTo(profile)) { "Wallet or network changed while opening the request." }
            updateSpaces { it.withCommunity(community) }
            openGovernance(community)
        } else {
            val item = spaceImport ?: error("Review the import first")
            check(item.space.belongsTo(profile)) { "Wallet or network changed while opening the request." }
            item.spend?.let { spend ->
                val ledgers = signingLedgers()
                val wallet = files
                withContext(Dispatchers.IO) { ledgers.requireVaultSpendCurrent(spend) }
                check(unlocked && integration === ledgers && files === wallet && spaceImport === item && watchSession == null) {
                    "Wallet or network changed while opening the request."
                }
            }
            val proposal = item.proposal
            if (proposal == null) updateSpaces { it.withSpace(item.space) } else storeProposal(proposal)
            openedSpaceId = item.space.id
        }
        link?.let(::clearSpaceLink)
        clearSpaceImport()
    }

    fun approveSpaceProposal() = signSpaceResponse()

    fun recordCouncilBallot(choice: String) = signSpaceResponse(choice)

    private fun signSpaceResponse(ballot: String? = null) = perform {
        val proposal = spaceReview ?: error("Review a proposal first")
        spaceReview = checkNotNull(storeProposal(signProposal(proposal, ballot))).proposal
    }

    private suspend fun signProposal(proposal: SpaceProposal, ballot: String? = null): SpaceProposal {
        check(watchSession == null && !proposal.expired && spaceReceipt(proposal) == null && councilResult(proposal) == null) {
            "This proposal no longer takes votes"
        }
        val input = spaceBody().put("packet", JSONObject(proposal.packet)).put("account_index", accounts.selectedIndex).put("choice", ballot)
        val bytes = secret?.copyOf() ?: error("Wallet is locked")
        return try {
            withContext(Dispatchers.Default) {
                SpaceProposal.read(NativeWallet.json(if (ballot == null) "space_approve" else "space_ballot", input, bytes))
            }
        } finally { bytes.fill(0) }
    }

    fun forgetSpaceProposal(id: String) = perform {
        updateSpaces { book -> book.copy(proposals = book.proposals.filterNot { it.id == id }) }
        if (spaceReview?.id == id) clearSpaceReview()
    }

    fun spaceReceipt(proposal: SpaceProposal): Receipt? = receipt(proposal.txId)?.takeIf { it.spaceProposal == proposal.id }

    fun councilResult(proposal: SpaceProposal): CouncilResult? = spaceBook.councilResults.firstOrNull { it.proposal == proposal.id }

    fun councilSuccessor(space: SharedSpace): SharedSpace? = spaceBook.councilResults
        .filter { it.space == space.id && it.successor != null }.maxByOrNull(CouncilResult::height)?.successor
        ?.let { id -> sharedSpaces.firstOrNull { it.id == id } }

    fun verifyCouncilResult() = perform {
        val proposal = spaceReview ?: error("Review a proposal first")
        check(sharedProposals.any { it.id == proposal.id }) { "Save the proposal first" }
        val ledgers = signingLedgers()
        val height = spaceReceipt(proposal)?.certified
        val (result, successor) = withContext(Dispatchers.IO) { ledgers.verifyCouncilResult(proposal, height) }
        check(unlocked && integration === ledgers && spaceReview?.id == proposal.id) { "Wallet, network or proposal changed during verification" }
        updateSpaces { it.withResult(result, successor) }
    }

    fun openCouncil(space: SharedSpace) {
        clearSpaceReview()
        openedSpaceId = space.id
    }

    fun submitSpaceProposal() = perform {
        val ledgers = signingLedgers()
        val proposal = spaceReview ?: error("Review a proposal first")
        check(councilResult(proposal) == null) { "This council decision is already confirmed" }
        val history = networkReceipts()
        if (history.any { it.id == proposal.txId }) {
            check(spaceReceipt(proposal) != null) { "A different proposal already submitted these outputs" }
            selectedReceipt = proposal.txId
            return@perform
        }
        val finalized = withContext(Dispatchers.IO) { ledgers.finalizeSpaceProposal(proposal, history) }
        if (finalized.action.ckbSource) {
            val assembled = withTimeout(10_000) { ccc.encode(JSONObject(finalized.transaction)) }
            check(assembled.getString("hash") == finalized.id) { "CCC transaction differs from the approved transaction" }
        }
        check(unlocked && integration === ledgers) { "Wallet or network changed before submission" }
        require(history.count { it.reservesInputs } < 128) { "Wait for pending transactions to finish" }
        val receipt = finalized.copy(accountIndex = accounts.selectedIndex)
        save(receipt, insert = true)
        selectedReceipt = receipt.id
        submit(ledgers, receipt)
    }

    private fun devices() = checkNotNull(peerDevices) { "Unlock your wallet to use paired devices." }

    fun configurePeerRelay(text: String) = perform { devices().configure(text) }
    fun startPeerPairing() = perform { devices().invite() }
    fun joinPeerPairing(code: String) = perform { devices().join(code) }
    fun cancelPeerPairing() = perform { devices().cancelPairing() }
    fun confirmPeerPairing() = perform { devices().confirm() }
    fun renamePeerDevice(id: String, name: String) = perform { devices().rename(id, name) }
    fun forgetPeerDevice(id: String) = perform { devices().forget(id) }

    fun sendPeerProposal(id: String) = perform {
        val proposal = spaceReview ?: error("Open a proposal first.")
        val hub = devices()
        val name = hub.peers.firstOrNull { it.id == id }?.name ?: error("This device is no longer paired.")
        hub.queue(id, proposal)
        if (peerDevices === hub) peerQueueNotice = name
    }

    fun clearPeerQueueNotice() { peerQueueNotice = null }

    fun sendPeerContract(contractId: String, peerId: String) = perform {
        val entry = externalContracts.firstOrNull { it.id == contractId } ?: error("Contract request is unavailable")
        check(entry.result != null || !entry.expired()) { "This contract request has expired." }
        val hub = devices()
        val name = hub.peers.firstOrNull { it.id == peerId }?.name ?: error("This device is no longer paired.")
        hub.queueContract(peerId, entry)
        if (peerDevices === hub) peerQueueNotice = name
    }

    fun clearPeerReview() {
        peerReview = null
        peerContractReview = null
    }

    fun openPeerRequest(item: PeerInboxItem) = perform {
        val hub = devices()
        when (val envelope = hub.fetch(item)) {
            is PeerProposalEnvelope -> {
                val proposal = reviewIncomingProposal(envelope.packet)
                check(peerDevices === hub) { "Wallet changed while opening the request." }
                peerReview = PeerProposalReview(item, proposal, envelope.replyTo != null)
            }
            is PeerContractEnvelope -> openPeerContract(hub, item, envelope)
        }
    }

    private suspend fun openPeerContract(hub: PeerDevices, item: PeerInboxItem, envelope: PeerContractEnvelope) {
        val ledgers = signingLedgers()
        val wallet = files
        val entry = withContext(Dispatchers.Default) {
            incomingContractEntry(ledgers, envelope, ContractRequestSource.PAIRED, item.message.expires)
        }
        val existing = externalContracts.firstOrNull { it.matchesRequest(entry) }
        val signatures = verifyIncomingContract(ledgers, entry, existing, envelope.result)
        requireAppSession(wallet, ledgers)
        check(peerDevices === hub) { "Wallet changed while opening the request." }
        peerContractReview = PeerContractReview(item, entry, existing, signatures)
    }

    fun savePeerContract() = perform {
        val review = peerContractReview ?: error("Review a request first.")
        val hub = devices()
        val wallet = files
        val ledgers = signingLedgers()
        check(review.entry.scope == ledgers.identity && (review.signatures != null || !review.entry.expired())) {
            "This contract request expired or its network changed."
        }
        var opened = review.entry.id
        hub.accept(review.item) {
            opened = storeIncomingContract(wallet, ledgers, review.entry, review.existing, review.signatures)
        }
        requireAppSession(wallet, ledgers)
        peerContractReview = null
        openedExternalContract = opened
    }

    private suspend fun reviewIncomingProposal(packet: String): SpaceProposal {
        val scope = profile ?: error("Connect this proposal’s network first.")
        val received = readIncomingProposal(scope, packet)
        val proposal = mergeSpaceProposal(scope, sharedProposals.firstOrNull { it.id == received.id }, received)
        check(unlocked && profile === scope) { "Wallet or network changed while opening the request." }
        return proposal
    }

    private suspend fun readIncomingProposal(scope: JSONObject, packet: String) = withContext(Dispatchers.Default) {
        val received = SpaceProposal.read(NativeWallet.json("space_inspect", JSONObject().put("profile", scope).put("packet", JSONObject(packet))))
        check(!received.expired) { "This proposal’s approval deadline has passed." }
        received
    }

    val pendingPeerApprovals: List<PeerInboxItem>
        get() {
            val now = peerNow()
            return peerDevices?.inbox.orEmpty().filter { it.message.expires > now }
        }

    private suspend fun syncPeerInbox(hub: PeerDevices) {
        val scope = profile ?: return
        fun current() = unlocked && watchSession == null && peerDevices === hub && profile === scope
        if (!current()) return
        val visible = hub.inbox.filter { it.message.expires > peerNow() }.toSet()
        val previews = peerInboxPreviews.filterKeys { it in visible }.toMutableMap()
        for (item in visible.filterNot(previews::containsKey).take(6)) {
            if (!current() || busy) break
            try {
                val envelope = hub.fetch(item)
                if (envelope is PeerContractEnvelope) {
                    val request = envelope.document.request
                    val chain = withContext(Dispatchers.Default) { validatedContractChain(request, scope) }
                    previews[item] = PeerInboxPreview(contractAppTitle(request), chain = chain,
                        reply = envelope.result != null, contract = true)
                    continue
                }
                check(envelope is PeerProposalEnvelope)
                val received = readIncomingProposal(scope, envelope.packet)
                if (!current() || busy) break
                val applied = received.approvals > 0 && hub.applyReply(item, envelope, received.id) {
                    if (!current() || busy) return@applyReply null
                    val stored = storeProposal(received, requireExisting = true) ?: return@applyReply null
                    if (!current()) return@applyReply null
                    if (spaceReview?.id == stored.proposal.id) spaceReview = stored.proposal
                    stored.addedApprovals
                }
                if (applied) continue
                if (!current() || busy) break
                val space = received.space
                previews[item] = PeerInboxPreview(received.title, space.name, space.chain, reply = envelope.replyTo != null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: java.io.IOException) {
                break
            } catch (_: Exception) {
                previews[item] = PeerInboxPreview()
            }
        }
        if (current()) peerInboxPreviews = previews.filterKeys { it in hub.inbox }
    }

    fun savePeerProposal() = perform {
        val review = peerReview ?: error("Review a request first.")
        val hub = devices()
        check(!review.proposal.expired && review.proposal.space.belongsTo(profile)) { "This proposal has expired or its network changed." }
        check(hub.peers.any { it.id == review.item.peerId }) { "This device is no longer paired." }
        storeProposal(review.proposal)
        hub.seen(review.item)
        peerReview = null
    }

    fun approveAndReturnPeerProposal() = perform {
        val review = peerReview ?: error("Review a request first.")
        val hub = devices()
        check(!review.reply && !review.proposal.expired && review.proposal.space.belongsTo(profile)) {
            "This request no longer takes approvals."
        }
        val current = sharedProposals.firstOrNull { it.id == review.proposal.id }
        val proposal = mergeSpaceProposal(profile ?: error("Connect this proposal’s network first."), current, review.proposal)
        val signer = proposal.member(account?.optString(proposal.space.chain.profileKey))
        check(signer != null && signer.isNull("ballot") && spaceReceipt(proposal) == null && councilResult(proposal) == null) {
            "This account cannot return an approval for this proposal."
        }
        val approved = if (signer.getBoolean("approved")) proposal else signProposal(proposal)
        val saved = checkNotNull(storeProposal(approved)).proposal
        check(peerDevices === hub) { "Wallet changed while approving the proposal." }
        peerReview = review.copy(proposal = saved)
        hub.queue(review.item.peerId, saved, review.item)
        peerReview = null
    }

    fun dismissPeerRequest(item: PeerInboxItem) = perform { devices().seen(item); clearPeerReview() }

    private fun transferHub() = transfers ?: error(transferStoreError ?: "Device transfers are still loading.")

    private fun requireReceiveTransfer(kind: TransferKind, addToLibrary: Boolean = false) {
        when (kind) {
            TransferKind.WALLET -> checkRestoreDestination(addToLibrary)
            TransferKind.PROPOSAL -> check(unlocked && watchSession == null) { "Unlock a signing wallet to receive a proposal." }
            TransferKind.CONTRACT -> requireAppSession(files, signingLedgers())
        }
    }

    fun resetTransferReview() {
        transferWalletReview = null
        transferProposalReview = null
        transferContractReview = null
        transferWaiting = false
    }

    fun createTransferInvitation(kind: TransferKind, address: String, addToLibrary: Boolean = false) = perform {
        requireReceiveTransfer(kind, addToLibrary)
        resetTransferReview()
        transferHub().invite(kind, address)
    }

    fun cancelTransferInvitation(kind: TransferKind, addToLibrary: Boolean = false) = perform {
        requireReceiveTransfer(kind, addToLibrary)
        transferHub().cancelReceive(kind)
        resetTransferReview()
    }

    fun checkTransfer(kind: TransferKind, addToLibrary: Boolean = false) = perform {
        requireReceiveTransfer(kind, addToLibrary)
        transferWaiting = !transferHub().check(kind)
        if (!transferWaiting) when (kind) {
            TransferKind.WALLET -> Unit
            TransferKind.PROPOSAL -> inspectTransferredProposal()
            TransferKind.CONTRACT -> inspectTransferredContract()
        }
    }

    fun inspectTransferredWallet(backupPassword: String, addToLibrary: Boolean = false) = perform {
        requireReceiveTransfer(TransferKind.WALLET, addToLibrary)
        transferWalletReview = null
        val hub = transferHub()
        val (bytes, _) = hub.open(TransferKind.WALLET)
        try {
            val review = withContext(Dispatchers.Default) {
                WalletBackup.read(bytes, backupPassword) { phrase, contents, preview ->
                    validateBackup(phrase, contents)
                    preview
                }
            }
            check(transfers === hub) { "Wallet changed during review." }
            transferWalletReview = review
        } finally { bytes.fill(0) }
    }

    fun restoreTransferredWallet(backupPassword: String, password: String, confirmation: String, name: String?,
        addToLibrary: Boolean = false) = perform {
        requireReceiveTransfer(TransferKind.WALLET, addToLibrary)
        val approved = transferWalletReview ?: error("Review the transferred wallet first.")
        val hub = transferHub()
        val (bytes, receipt) = hub.open(TransferKind.WALLET)
        try {
            check(transfers === hub) { "Wallet changed during review." }
            restoreBackupContents(backupPassword, password, confirmation, name, approved, receipt,
                afterSave = { runCatching { hub.cancelReceive(TransferKind.WALLET) } }, addToLibrary = addToLibrary, read = { bytes })
        } finally { bytes.fill(0) }
    }

    fun openTransferredProposal() = perform { inspectTransferredProposal() }

    private suspend fun inspectTransferredProposal() {
        requireReceiveTransfer(TransferKind.PROPOSAL)
        val hub = transferHub()
        val (bytes, _) = hub.open(TransferKind.PROPOSAL)
        try {
            val proposal = reviewIncomingProposal(bytes.toString(Charsets.UTF_8))
            check(transfers === hub) { "Wallet changed during review." }
            transferProposalReview = proposal
        } finally { bytes.fill(0) }
    }

    fun saveTransferredProposal() = perform {
        requireReceiveTransfer(TransferKind.PROPOSAL)
        val proposal = transferProposalReview ?: error("Review the transferred proposal first.")
        check(!proposal.expired && proposal.space.belongsTo(profile)) { "The proposal expired or its network changed." }
        val hub = transferHub()
        val (bytes, receipt) = hub.open(TransferKind.PROPOSAL)
        try {
            val checked = reviewIncomingProposal(bytes.toString(Charsets.UTF_8))
            check(checked.id == proposal.id && checked.txId == proposal.txId) { "The proposal changed. Review it again." }
            hub.accept(TransferKind.PROPOSAL, receipt) { storeProposal(checked) }
            transferProposalReview = null
            openedSpaceId = checked.space.id
        } finally { bytes.fill(0) }
    }

    fun sendTransfer(kind: TransferKind, address: String, code: String, password: String) = perform {
        check(unlocked && watchSession == null) { "Unlock a signing wallet to send a transfer." }
        check(kind != TransferKind.CONTRACT)
        val invite = TransferInvite(kind, peerRelayAddress(address), code.trim())
        val proposal = if (kind == TransferKind.PROPOSAL) {
            (spaceReview ?: error("Open a proposal first.")).also { check(!it.expired) { "This proposal has expired." } }
        } else null
        transferHub().send(invite, proposal?.id) {
            proposal?.packet?.toByteArray(Charsets.UTF_8) ?: encryptedBackup(password, forTransfer = true).bytes
        }
    }

    fun openTransferredContract() = perform { inspectTransferredContract() }

    private suspend fun inspectTransferredContract() {
        val ledgers = signingLedgers()
        val wallet = files
        requireAppSession(wallet, ledgers)
        val hub = transferHub()
        val (bytes, receipt) = hub.open(TransferKind.CONTRACT)
        try {
            val envelope = withContext(Dispatchers.Default) {
                PeerContractEnvelope.read(JSONObject(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()))
            }
            val entry = withContext(Dispatchers.Default) { incomingContractEntry(ledgers, envelope, ContractRequestSource.TRANSFER) }
            val existing = externalContracts.firstOrNull { it.matchesRequest(entry) }
            val signatures = verifyIncomingContract(ledgers, entry, existing, envelope.result)
            requireAppSession(wallet, ledgers)
            check(transfers === hub) { "Wallet changed during review." }
            transferContractReview = TransferredContractReview(entry, existing, signatures, receipt)
        } finally { bytes.fill(0) }
    }

    fun saveTransferredContract() = perform {
        val review = transferContractReview ?: error("Review the transferred contract first.")
        val ledgers = signingLedgers()
        val wallet = files
        val hub = transferHub()
        requireAppSession(wallet, ledgers)
        check(review.entry.scope == ledgers.identity && (review.signatures != null || !review.entry.expired())) {
            "This contract request expired or its network changed."
        }
        var opened = review.entry.id
        hub.accept(TransferKind.CONTRACT, review.receipt) {
            opened = storeIncomingContract(wallet, ledgers, review.entry, review.existing, review.signatures)
        }
        requireAppSession(wallet, ledgers)
        transferContractReview = null
        openedExternalContract = opened
    }

    fun contractForTransfer(id: String): ExternalContract? =
        signingRecovery.filterIsInstance<AppSigningRecovery.External>().firstOrNull { it.id == id }?.signed
            ?: externalContracts.firstOrNull { it.id == id }

    fun sendContractTransfer(id: String, subject: String, address: String, code: String) = perform {
        val ledgers = signingLedgers()
        val wallet = files
        check(unlocked && watchSession == null) { "Unlock a signing wallet to send a transfer." }
        val entry = contractForTransfer(id) ?: error("Contract request is unavailable")
        check(entry.scope == ledgers.identity && entry.transferSubject() == subject && (entry.result != null || !entry.expired())) {
            "This contract request expired or its network changed."
        }
        val invite = TransferInvite(TransferKind.CONTRACT, peerRelayAddress(address), code.trim())
        val hub = transferHub()
        hub.send(invite, subject) {
            val payload = withContext(Dispatchers.Default) { entry.envelope().encode().toString().toByteArray(Charsets.UTF_8) }
            if (files !== wallet || integration !== ledgers || transfers !== hub || !unlocked || watchSession != null) {
                payload.fill(0)
                error("Wallet changed during the transfer.")
            }
            payload
        }
    }

    fun clearSentTransfer(kind: TransferKind, subject: String? = null) = perform { transferHub().clearSent(kind, subject) }

    private val appScope get() = integration?.identity
    val appGrants get() = appBook.grants.filter { grant -> grant.scope == appScope &&
        (grant.peer == null || peerDevices?.peers?.any { it.id == grant.peer } == true) }
    val appRequests get() = appBook.requests.filter { request -> appGrants.any { it.id == request.grant } }
    val externalContracts get() = appBook.contracts.filter { it.scope == appScope }
    val savedWebsiteResults get() = appBook.savedResults.filter { it.scope == appScope }
    val signingRecovery get() = if (unlocked && watchSession == null) {
        unsavedSigningResults.filter { it.wallet == walletLibrary.active && it.scope == appScope }
    } else emptyList()
    fun canRetrySigningSave(result: AppSigningRecovery) = appStoreError == null && result in signingRecovery && result.canSave(appBook)
    fun retrySigningSave(result: AppSigningRecovery) = perform {
        check(canRetrySigningSave(result)) { "The saved request has changed." }
        updateApps(files, signingLedgers(), recovery = result, edit = result::save)
    }
    fun appGrant(request: AppRequest) = appGrants.firstOrNull { it.id == request.grant }
    fun appDevice(grant: AppGrant) = peerDevices?.peers?.firstOrNull { it.id == grant.peer }?.name
    fun appLabel(grant: AppGrant) = appCommunity(grant)?.name ?: appSpace(grant)?.name
        ?: accounts.entries.firstOrNull { it.index == grant.account }?.name.orEmpty()
    val appSpaces get() = sharedSpaces.filter { it.chain == RecipientChain.CKB }
    fun appSpace(grant: AppGrant) = appSpaces.firstOrNull { it.id == grant.spaceId }
    fun appCommunity(grant: AppGrant) = governanceCommunities.firstOrNull { it.id == grant.communityId }

    fun removeSavedWebsiteResult(id: String) = perform {
        val result = savedWebsiteResults.firstOrNull { it.id == id } ?: error("Saved result is unavailable")
        updateApps(files, signingLedgers()) { book -> book.copy(savedResults = book.savedResults - result) }
    }

    val browserConnections get() = browserCalls.filter { call ->
        call.item in peerDevices?.websiteInbox.orEmpty() && call.item.message.expires > peerNow()
    }

    private fun browserGrant(request: PeerWebsiteCall) = appScope?.let {
        appBook.grant(request.site.origin, it, request.item.peerId)
    }

    fun replacesBrowserConnection(request: PeerWebsiteCall) = browserGrant(request) != null

    fun answerBrowserConnection(request: PeerWebsiteCall, choice: AppChoice?) = perform {
        val hub = devices()
        check(request in browserConnections) { "This browser connection request has expired." }
        if (choice == null) hub.replyWebsite(request, request.call.failure("Connection declined"))
        else respondToBrowser(hub, request) { _, _ -> choice }
        browserCalls = browserCalls - request
    }

    private suspend fun respondToBrowser(hub: PeerDevices, request: PeerWebsiteCall,
        approve: suspend (AppConnectionRequest, Boolean) -> AppChoice) {
        val ledgers = signingLedgers()
        val wallet = files
        val call = request.call
        val reply = try {
            call.success(receiveAppCall(request.site, call, request, approve))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            call.failure(failure.message?.take(160) ?: "Wallet app request failed")
        }
        requireAppSession(wallet, ledgers)
        check(hub === peerDevices) { "Wallet changed while answering the browser." }
        hub.replyWebsite(request, reply)
    }

    private suspend fun syncBrowserInbox(hub: PeerDevices) {
        if (appStoreError != null) return
        val ledgers = integration ?: return
        fun current() = unlocked && watchSession == null && peerDevices === hub && integration === ledgers
        if (!current() || busy) return
        val peers = hub.peers.map(PairedPeer::id).toSet()
        if (appBook.grants.any { it.peer != null && it.peer !in peers }) {
            updateApps(files, ledgers) { book ->
                book.grants.filter { it.peer != null && it.peer !in peers }.fold(book) { state, grant -> state.disconnect(grant.id) }
            }
        }
        val pending = browserConnections.associateBy { it.item }.toMutableMap()
        val items = hub.websiteInbox.filter { it.message.expires > peerNow() }
        val actionable = items.filter { item ->
            val cached = pending[item] ?: return@filter true
            browserGrant(cached)?.let(cached.connection()::permits) == true
        }
        for (item in actionable.take(6)) {
            if (!current() || busy) break
            val request = pending[item] ?: try {
                hub.fetchWebsite(item)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: java.io.IOException) {
                break
            } catch (_: Exception) {
                if (current()) hub.discardWebsite(item)
                continue
            }
            if (!current() || busy) break
            val requested = if (request.call.method == "connect") runCatching(request::connection).getOrNull() else null
            val prior = browserGrant(request)
            if (requested != null && (prior == null || !requested.permits(prior))) {
                if (pending.size < 16) pending[item] = request
                else hub.replyWebsite(request, request.call.failure("Review earlier browser connections first."))
            } else {
                respondToBrowser(hub, request) { _, _ -> error("Approve this connection on the wallet.") }
                pending.remove(item)
            }
        }
        if (current()) browserCalls = pending.values.filter { it.item in hub.websiteInbox }
    }

    private fun requireAppSession(wallet: WalletFiles, ledgers: Ledgers) {
        check(wallet === files && ledgers === integration && unlocked && watchSession == null) {
            "Wallet or network changed. Reopen the app."
        }
        appStoreError?.let { error(it) }
    }

    private suspend fun updateApps(wallet: WalletFiles, ledgers: Ledgers, recovery: AppSigningRecovery? = null,
        edit: (AppBook) -> AppBook) {
        appJournal.withLock {
            requireAppSession(wallet, ledgers)
            val updated = edit(appBook)
            val others = if (recovery == null) emptyList() else
                unsavedSigningResults.filterNot { it.wallet == recovery.wallet && it.id == recovery.id }
            withContext(NonCancellable) {
                try {
                    if (updated != appBook) withContext(Dispatchers.IO) { wallet.apps(updated) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (recovery == null) throw failure
                    unsavedSigningResults = others + recovery
                    return@withContext
                }
                if (wallet === files && unlocked) appBook = updated
                if (recovery != null) unsavedSigningResults = others
            }
        }
    }

    private suspend fun appAccount(ledgers: Ledgers, index: Int): JSONObject {
        require(accounts.entries.any { it.index == index }) { "Choose a signing account" }
        val bytes = secret?.copyOf() ?: error("Wallet is locked")
        return try {
            withContext(Dispatchers.Default) { deriveAccount(ledgers.profile, index, bytes) }
        } finally { bytes.fill(0) }
    }

    suspend fun appSignerAddresses(): Map<Int, String> {
        val ledgers = signingLedgers()
        val wallet = files
        val indices = accounts.entries.map { it.index }
        val bytes = secret?.copyOf() ?: error("Wallet is locked")
        val addresses = try {
            withContext(Dispatchers.Default) {
                indices.associateWith { deriveAccount(ledgers.profile, it, bytes).getString("ckb") }
            }
        } finally { bytes.fill(0) }
        requireAppSession(wallet, ledgers)
        return addresses
    }

    private suspend fun appIdentity(grant: AppGrant, ledgers: Ledgers): JSONObject {
        val signer = appAccount(ledgers, grant.account)
        val accountAddress = signer.getString("ckb")
        val result = JSONObject().put("mode", grant.mode.wire)
        return when (grant.mode) {
            AppMode.SPACE -> {
                val space = appSpace(grant)
                require(space != null && accountAddress in space.members) { "This account cannot approve for the connected space" }
                result.put("spaceId", space.id).put("address", space.address).put("signer", accountAddress)
                    .put("threshold", space.threshold)
            }
            AppMode.COMMUNITY -> {
                val community = appCommunity(grant) ?: error("The connected community is unavailable")
                val location = withContext(Dispatchers.Default) {
                    NativeWallet.json("governance_location", JSONObject().put("profile", ledgers.profile).put("community", community.reference))
                }
                result.put("communityId", community.id).put("address", location.getString("treasury_address"))
                    .put("signer", signer.getString("stem")).put("genesis", community.reference.getString("genesis"))
            }
            else -> result.put("addresses", JSONObject().put("ckb", accountAddress).put("stem", signer.getString("stem"))).apply {
                if (grant.funding) put("funding", APP_FUNDING_PROTOCOL)
            }
        }
    }

    suspend fun receiveAppCall(site: AppSite, call: AppCall, browser: PeerWebsiteCall? = null,
        ask: suspend (AppConnectionRequest, Boolean) -> AppChoice): Any {
        val ledgers = signingLedgers()
        val wallet = files
        requireAppSession(wallet, ledgers)
        val params = call.params
        val peer = browser?.item?.peerId
        if (peer != null) check(peerDevices?.peers?.any { it.id == peer } == true) { "This browser is no longer paired." }
        if (call.method == "getCapabilities") {
            params.appFields(emptySet())
            val methods = JSONArray(listOf("getCapabilities", "getNetwork", "connect", "accounts", "submitPayment",
                "submitSpaceApproval", "submitTransaction", APP_MESSAGE_METHOD, APP_FUNDING_METHOD, "requests", "request", "cancelRequest", "disconnect"))
            return JSONObject().put("protocol", "stem-wallet-app/1").put("broadcast", false)
                .put("maxRequestBytes", MAX_APP_MESSAGE_BYTES).put("methods", methods)
                .put("funding", JSONObject().put("protocol", APP_FUNDING_PROTOCOL).put("method", APP_FUNDING_METHOD)
                    .put("mode", "personal").put("pageSize", APP_FUNDING_PAGE_SIZE))
                .put("messages", JSONObject().put("method", APP_MESSAGE_METHOD).put("format", MESSAGE_PROOF_FORMAT)
                    .put("mode", "personal").put("chains", JSONArray(listOf("stem", "ckb")))
                    .put("maxMessageBytes", MESSAGE_MAX_BYTES).put("maxLifetimeSeconds", MESSAGE_MAX_LIFETIME))
                .put("contracts", JSONObject().put("protocol", APP_CONTRACT_PROTOCOL).put("method", "submitTransaction")
                    .put("chain", "stem").put("chains", JSONArray(listOf("stem", "ckb")))
                    .put("mode", "personal").put("maxTransactionBytes", APP_CONTRACT_LIMIT)
                    .put("partialSign", true)).apply {
                    if (governanceAvailable) {
                        methods.put("getCommunity").put("submitGovernanceAction")
                        put("communityActions", JSONObject().put("protocol", APP_GOVERNANCE_PROTOCOL)
                            .put("mode", "community").put("method", "submitGovernanceAction")
                            .put("maxVotingCollectibles", MAX_VOTING_COLLECTIBLES))
                    }
                }
        }
        val prior = appBook.grant(site.origin, ledgers.identity, peer)
        if (call.method == "getNetwork") {
            params.appFields(emptySet())
            if (peer != null) check(prior != null) { "Connect this app first" }
            return JSONObject().put("ckb", ledgers.profile.getJSONObject("ckb").getString("genesis"))
                .put("stem", ledgers.profile.getJSONObject("stem").getString("genesis"))
        }
        if (call.method == "connect") {
            val requested = AppConnectionRequest.read(params)
            if (prior != null && requested.permits(prior)) {
                val result = appIdentity(prior, ledgers)
                requireAppSession(wallet, ledgers)
                check(appBook.grant(site.origin, ledgers.identity, peer) == prior) { "App connection changed" }
                return result
            }
            val selected = ask(requested, prior != null)
            requireAppSession(wallet, ledgers)
            require(requested.mode.permits(selected.mode) && selected.funding == requested.funding) {
                "This connection type is unavailable"
            }
            val grant = if (prior?.mode == AppMode.PERSONAL && selected.funding && prior.account == selected.account) {
                prior.copy(funding = true)
            } else AppGrant.create(site, ledgers.identity, selected, peer)
            val identity = appIdentity(grant, ledgers)
            updateApps(wallet, ledgers) { book ->
                check(book.grant(site.origin, ledgers.identity, peer) == prior) { "App connection changed" }
                book.connect(grant)
            }
            requireAppSession(wallet, ledgers)
            return identity
        }
        val grant = prior ?: error("Connect this app first")
        fun requireGrant(book: AppBook) {
            check(book.grant(site.origin, ledgers.identity, peer) == grant &&
                (peer == null || peerDevices?.peers?.any { it.id == peer } == true)) { "App connection changed" }
        }
        fun task(book: AppBook) = book.requests.firstOrNull { it.grant == grant.id && it.id == params.appString("id", 36) }
            ?: error("App request is unavailable")
        return when (call.method) {
            "accounts" -> {
                params.appFields(emptySet())
                val result = appIdentity(grant, ledgers)
                requireAppSession(wallet, ledgers)
                requireGrant(appBook)
                result
            }
            APP_FUNDING_METHOD -> {
                require(grant.funding) { "Approve funding access in the wallet first" }
                val query = AppFundingQuery.read(params, ledgers.profile)
                val signer = appAccount(ledgers, grant.account)
                val occupied = networkReceipts().filter { it.reservesInputs && it.action.ckbSource == (query.chain == RecipientChain.CKB) }
                val result = withContext(Dispatchers.IO) {
                    val (height, rows) = Ledgers(ledgers.profile, signer).websiteFunding(query.chain, occupied)
                    query.page(grant, signer.getString(query.chain.profileKey), height, rows)
                }
                requireAppSession(wallet, ledgers)
                requireGrant(appBook)
                check(occupied == networkReceipts().filter { it.reservesInputs && it.action.ckbSource == (query.chain == RecipientChain.CKB) }) {
                    "Funding Cells changed. Read the first page again."
                }
                result
            }
            "requests" -> {
                params.appFields(emptySet())
                appBook.requests.filter { it.grant == grant.id }.map { it.response() }.asJson()
            }
            "getCommunity" -> {
                params.appFields(emptySet())
                val community = appCommunity(grant) ?: error("Connect a community to read its governance")
                val view = withContext(Dispatchers.IO) { ledgers.governance(community.reference, walletAssets = false) }
                requireAppSession(wallet, ledgers)
                requireGrant(appBook)
                JSONObject().put("communityId", community.id).put("genesis", community.reference.getString("genesis"))
                    .put("statePoint", view.state.getJSONObject("state_point").outPointBytes())
                    .put("height", view.height).put("networkTimeMs", view.networkTime)
                    .put("address", view.treasuryAddress).put("charter", view.charter)
                    .put("proposals", view.state.getJSONArray("proposals"))
                    .put("treasury", JSONArray(view.treasury.map { asset ->
                        asset.paymentAsset().put("label", asset.label).put("decimals", asset.decimals).put("amount", asset.amount)
                    }))
            }
            "request" -> {
                params.appFields(setOf("id"))
                task(appBook).response(includeResult = true)
            }
            "cancelRequest" -> {
                params.appFields(setOf("id"))
                updateApps(wallet, ledgers) {
                    requireGrant(it)
                    val request = task(it)
                    check(request.state() == "pending") { "This request can no longer be cancelled" }
                    it.update(request.copy(declined = true))
                }
                task(appBook).response()
            }
            "disconnect" -> {
                params.appFields(emptySet())
                updateApps(wallet, ledgers) { requireGrant(it); it.disconnect(grant.id) }
                JSONObject().put("disconnected", true)
            }
            "submitPayment", "submitSpaceApproval", "submitGovernanceAction", "submitTransaction", APP_MESSAGE_METHOD -> {
                val priorRequest = browser?.let { source -> appBook.requests.firstOrNull { it.grant == grant.id && it.id == source.requestId } }
                if (priorRequest != null) return priorRequest.response()
                val created = when (call.method) {
                    "submitPayment" -> appPaymentRequest(grant, ledgers.profile, params)
                    "submitSpaceApproval" -> appSpaceRequest(grant, ledgers.profile, params)
                    "submitTransaction" -> appContractRequest(grant, ledgers.profile, params)
                    APP_MESSAGE_METHOD -> appMessageRequest(grant, ledgers, params)
                    else -> appGovernanceRequest(grant, ledgers, params)
                }
                val request = if (browser == null) created else created.copy(id = browser.requestId)
                updateApps(wallet, ledgers) { book ->
                    requireGrant(book)
                    if (book.requests.none { it.grant == grant.id && it.id == request.id }) book.add(request) else book
                }
                requireAppSession(wallet, ledgers)
                request.response()
            }
            else -> error("Unknown app method")
        }
    }

    private fun appContractRequest(grant: AppGrant, config: JSONObject, params: JSONObject): AppRequest {
        require(grant.mode == AppMode.PERSONAL) { "Connect a personal account to request a contract signature" }
        validatedContractChain(params, config)
        return AppRequest(UUID.randomUUID().toString(), grant.id, AppRequestKind.CONTRACT, contractAppTitle(params),
            params.appExpiry(Instant.now().epochSecond), params.toString())
    }

    private suspend fun appMessageRequest(grant: AppGrant, ledgers: Ledgers, params: JSONObject): AppRequest {
        require(grant.mode == AppMode.PERSONAL) { "Connect a personal account to request a message signature" }
        val signer = appAccount(ledgers, grant.account)
        val draft = AppMessage.read(params, grant, ledgers.profile, signer, Instant.now().epochSecond)
        val claims = reviewBoundMessage(ledgers, signer, draft.claims.toString())
        return AppRequest(UUID.randomUUID().toString(), grant.id, AppRequestKind.MESSAGE, draft.title, claims.expires, claims.document)
    }

    private suspend fun appPaymentRequest(grant: AppGrant, config: JSONObject, params: JSONObject): AppRequest {
        require(grant.mode == AppMode.PERSONAL) { "Connect a personal account to request a payment" }
        params.appFields(setOf("chain", "genesis", "recipient", "amount"), setOf("fee", "title", "expiresAt"))
        val chain = RecipientChain.entries.firstOrNull { it.profileKey == params.appString("chain", 4) }
            ?: error("Unknown payment network")
        val target = params.appString("recipient", 1024)
        val address = withContext(Dispatchers.Default) { normalizeAddress(config, chain, target) }
        require(address == target) { "Use the recipient's canonical address" }
        val value = PaymentRequest.create(config, chain, address, params.appString("amount", 30))
        require(value.genesis == params.appString("genesis", 66)) { "This payment uses a different network" }
        val fee = if (params.has("fee")) PaymentRequest.create(config, chain, address, params.appString("fee", 30)).amount else "0.01"
        val input = JSONObject().put("paymentLink", value.link()).put("fee", fee)
        val title = if (params.has("title")) params.appString("title", 80) else "Payment"
        require(title.isNotBlank() && title.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) {
            "Invalid app request title"
        }
        return AppRequest(UUID.randomUUID().toString(), grant.id, AppRequestKind.PAYMENT, title,
            params.appExpiry(Instant.now().epochSecond), input.toString())
    }

    private suspend fun appSpaceRequest(grant: AppGrant, config: JSONObject, params: JSONObject): AppRequest {
        val space = appSpace(grant) ?: error("Connect a shared space to request an approval")
        params.appFields(setOf("proposal"), setOf("expiresAt"))
        val input = JSONObject().put("profile", config).put("packet", params.getJSONObject("proposal"))
        val proposal = withContext(Dispatchers.Default) { SpaceProposal.read(NativeWallet.json("space_inspect", input)) }
        require(proposal.space == space && !proposal.expired) { "This proposal is unavailable for the connected space" }
        val now = Instant.now().epochSecond
        return AppRequest(UUID.randomUUID().toString(), grant.id, AppRequestKind.SPACE_APPROVAL, proposal.title,
            minOf(params.appExpiry(now), proposal.deadline), proposal.packet)
    }

    private suspend fun appGovernanceRequest(grant: AppGrant, ledgers: Ledgers, params: JSONObject): AppRequest {
        val community = appCommunity(grant) ?: error("Connect a community to request a governance action")
        val action = AppGovernanceAction.read(params)
        require(action.community == community.id && action.genesis == community.reference.getString("genesis")) {
            "This request uses a different community or network"
        }
        val expiry = params.appExpiry(Instant.now().epochSecond)
        val view = withContext(Dispatchers.IO) { ledgers.governance(community.reference, walletAssets = false) }
        action.form(community, view)
        val title = action.proposal?.let { number -> view.proposals.first { it.id == number }.title } ?: action.title
        return AppRequest(UUID.randomUUID().toString(), grant.id, AppRequestKind.GOVERNANCE, title, expiry, params.toString())
    }

    fun removeAppGrant(id: String) = perform {
        val grant = appGrants.firstOrNull { it.id == id } ?: error("App connection is unavailable")
        updateApps(files, signingLedgers()) { it.disconnect(grant.id) }
    }

    fun resetAppInbox() = perform {
        val wallet = files
        appJournal.withLock {
            check(wallet === files && unlocked && watchSession == null && appStoreError != null) { APP_INBOX_RESET_FAILED }
            val empty = AppBook()
            withContext(NonCancellable) {
                try {
                    withContext(Dispatchers.IO) { wallet.apps(empty) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    error(APP_INBOX_RESET_FAILED)
                }
                if (wallet === files && unlocked) {
                    appBook = empty
                    browserCalls = emptyList()
                    clearAppReview()
                    clearExternalContractReview()
                    appStoreError = null
                }
            }
        }
    }

    fun revokeAppFunding(id: String) = perform {
        val grant = appGrants.firstOrNull { it.id == id && it.funding } ?: error("Funding access is unavailable")
        updateApps(files, signingLedgers()) { book ->
            check(book.grant(grant.origin, grant.scope, grant.peer) == grant) { "App connection changed" }
            book.connect(grant.copy(funding = false))
        }
    }

    fun dismissAppRequest(id: String, remove: Boolean = false) = perform {
        val request = appRequests.firstOrNull { it.id == id } ?: error("App request is unavailable")
        updateApps(files, signingLedgers()) { book ->
            if (remove) {
                check(request.state() != "pending") { "Decline the request before removing it" }
                book.copy(requests = book.requests.filterNot { it.id == id })
            } else {
                check(request.state() == "pending") { "This request is no longer pending" }
                book.update(request.copy(declined = true))
            }
        }
        clearAppReview()
    }

    fun clearAppReview() { appReview = null }

    fun prepareAppRequest(id: String) = perform {
        val request = appRequests.firstOrNull { it.id == id && it.state() == "pending" } ?: error("App request is unavailable")
        val grant = appGrant(request) ?: error("App connection was removed")
        val ledgers = signingLedgers()
        val wallet = files
        requireAppSession(wallet, ledgers)
        check(accounts.selectedIndex == grant.account) { "Switch to the connected account first" }
        val review = when (request.kind) {
            AppRequestKind.PAYMENT -> {
                val params = JSONObject(request.content)
                val payment = readPaymentLink(params.getString("paymentLink"))
                require(payment.token == null) { "This website payment must use CKB capacity" }
                val history = networkReceipts()
                val plan = withContext(Dispatchers.IO) {
                    ledgers.prepare(payment.chain.payment, payment.recipient, payment.amount, params.getString("fee"), history)
                }
                if (payment.chain == RecipientChain.CKB) assembleCkb(plan)
                AppReview(id, payment = plan)
            }
            AppRequestKind.SPACE_APPROVAL -> {
                val input = spaceBody().put("packet", JSONObject(request.content))
                val proposal = withContext(Dispatchers.Default) { SpaceProposal.read(NativeWallet.json("space_inspect", input)) }
                val member = proposal.member(account?.getString("ckb"))
                check(appSpace(grant) == proposal.space && member?.getBoolean("approved") == false &&
                    spaceReceipt(proposal) == null && !proposal.expired) { "This account cannot give another approval for this proposal" }
                AppReview(id, proposal = proposal)
            }
            AppRequestKind.GOVERNANCE -> {
                val community = appCommunity(grant) ?: error("The connected community is unavailable")
                val action = AppGovernanceAction.read(JSONObject(request.content))
                val history = networkReceipts()
                val plan = withContext(Dispatchers.IO) {
                    val view = ledgers.governance(community.reference)
                    ledgers.governancePlan(action.form(community, view), history)
                }
                AppReview(id, payment = plan)
            }
            AppRequestKind.CONTRACT -> {
                val history = networkReceipts()
                val summary = withContext(Dispatchers.IO) { ledgers.reviewContract(JSONObject(request.content), history) }
                AppReview(id, contract = summary)
            }
            AppRequestKind.MESSAGE -> {
                val owner = checkNotNull(account) { "Unlock a signing account first" }
                val claims = reviewBoundMessage(ledgers, owner, request.content)
                check(claims.origin == grant.origin && claims.expires == request.expires) { "Message request details changed" }
                AppReview(id, message = claims)
            }
        }
        requireAppSession(wallet, ledgers)
        check(request in appRequests && request.state() == "pending") { "This request is no longer pending" }
        appReview = review
    }

    fun signAppRequest(id: String) = perform {
        check(signingRecovery.none { it.id == id }) { "A signed result is already ready to export." }
        val reviewed = appReview?.takeIf { it.requestId == id } ?: error("Review the app request first")
        val request = appRequests.firstOrNull { it.id == id && it.state() == "pending" } ?: error("This request is no longer pending")
        val grant = appGrant(request) ?: error("App connection was removed")
        val ledgers = signingLedgers()
        val wallet = files
        check(accounts.selectedIndex == grant.account) { "The connected account changed" }
        val bytes = secret?.copyOf() ?: error("Wallet is locked")
        val result = try {
            val plan = reviewed.payment
            val contract = reviewed.contract
            val message = reviewed.message
            if (message != null) {
                check(request.kind == AppRequestKind.MESSAGE && request.content == message.document && message.origin == grant.origin) {
                    "Message request changed. Review it again."
                }
                signBoundMessage(ledgers, grant.account, message, bytes)
            } else if (contract != null) {
                val history = networkReceipts()
                withContext(Dispatchers.IO) { ledgers.signContract(JSONObject(request.content), contract, bytes, history) }
            } else if (plan != null) {
                val height = ckbIndex?.height
                val signed = withContext(Dispatchers.IO) { ledgers.sign(plan, bytes, height) }
                JSONObject().put("chain", if (plan.action.ckbSource) "ckb" else "stem").put("txId", signed.id)
                    .put("transaction", if (plan.action.ckbSource) JSONObject(signed.transaction) else signed.transaction).apply {
                        if (request.kind == AppRequestKind.GOVERNANCE) {
                            val action = AppGovernanceAction.read(JSONObject(request.content))
                            put("protocol", APP_GOVERNANCE_PROTOCOL).put("communityId", action.community)
                                .put("genesis", action.genesis).put("statePoint", action.statePoint).put("operation", action.operation.wire)
                            val facts = JSONObject(checkNotNull(signed.governance))
                            facts.optJSONArray("voting_collectibles")?.let { put("collectibleTypes", it) }
                        }
                    }
            } else {
                val proposal = checkNotNull(reviewed.proposal)
                check(!proposal.expired && spaceReceipt(proposal) == null) { "This proposal no longer takes approvals" }
                val input = spaceBody().put("account_index", grant.account).put("packet", JSONObject(proposal.packet))
                val approved = withContext(Dispatchers.Default) { SpaceProposal.read(NativeWallet.json("space_approve", input, bytes)) }
                JSONObject().put("chain", "ckb").put("txId", approved.txId).put("proposal", JSONObject(approved.packet))
            }
        } finally { bytes.fill(0) }
        val staged = AppSigningRecovery.Website(checkNotNull(walletLibrary.active), grant, request, request.copy(signed = result.toString()))
        updateApps(wallet, ledgers, recovery = staged) { book ->
            check(request in book.requests && request.state() == "pending") { "This request is no longer pending" }
            staged.save(book)
        }
        clearAppReview()
    }

    private fun boundMessageInput(ledgers: Ledgers, owner: JSONObject) =
        JSONObject().put("profile", ledgers.profile).put("sender_args", owner.getString("args"))

    private suspend fun reviewBoundMessage(ledgers: Ledgers, owner: JSONObject, document: String): MessageClaims =
        withContext(Dispatchers.Default) {
            MessageClaims.read(NativeWallet.json("message_review", boundMessageInput(ledgers, owner).put("request", document)))
        }

    private suspend fun signBoundMessage(ledgers: Ledgers, index: Int, review: MessageClaims, bytes: ByteArray): JSONObject =
        withContext(Dispatchers.Default) {
            NativeWallet.json("message_sign", JSONObject().put("profile", ledgers.profile).put("account_index", index)
                .put("request", review.document), bytes)
        }

    suspend fun reviewMessage(chain: RecipientChain, message: String, imported: String?): MessageClaims {
        val ledgers = signingLedgers()
        val owner = checkNotNull(account) { "Unlock a signing account first." }
        val review = if (imported != null) reviewBoundMessage(ledgers, owner, imported) else withContext(Dispatchers.Default) {
            val input = boundMessageInput(ledgers, owner).put("chain", chain.profileKey).put("message", message)
            MessageClaims.read(NativeWallet.json("message_review", input))
        }
        check(unlocked && watchSession == null && integration === ledgers && account === owner) {
            "The wallet, account or network changed during review."
        }
        return review
    }

    suspend fun reviewMessageLink(link: String): LinkedMessage {
        val ledgers = signingLedgers()
        val wallet = files
        val localAccounts = accounts
        val owner = checkNotNull(account) { "Unlock a signing account first." }
        val (document, requested) = withContext(Dispatchers.Default) {
            val decoded = MessageRequestLink.document(link)
            decoded to MessageClaims.read(JSONObject(decoded))
        }
        requireAppSession(wallet, ledgers)
        check(accounts == localAccounts) { "The signing account changed. Open the request again." }
        val chain = requested.chain.profileKey
        require(requested.genesis == ledgers.profile.getJSONObject(chain).getString("genesis")) {
            "Message belongs to a different network genesis"
        }
        val signer = if (requested.address == owner.getString(chain)) localAccounts.selected to owner else {
            val bytes = secret?.copyOf() ?: error("Unlock a signing account first.")
            try {
                withContext(Dispatchers.Default) {
                    localAccounts.entries.asSequence().filter { it.index != localAccounts.selectedIndex }.map { candidate ->
                        candidate to deriveAccount(ledgers.profile, candidate.index, bytes)
                    }.firstOrNull { (_, identity) -> identity.getString(chain) == requested.address }
                } ?: error("This request is addressed to a different wallet.")
            } finally { bytes.fill(0) }
        }
        val claims = reviewBoundMessage(ledgers, signer.second, document)
        requireAppSession(wallet, ledgers)
        check(accounts == localAccounts) { "The signing account changed. Open the request again." }
        return LinkedMessage(signer.first, claims)
    }

    suspend fun signMessage(review: MessageClaims): String {
        val ledgers = signingLedgers()
        val owner = checkNotNull(account) { "Unlock a signing account first." }
        val unlockedSecret = secret ?: error("Unlock a signing wallet first.")
        val bytes = unlockedSecret.copyOf()
        val proof = try {
            signBoundMessage(ledgers, accounts.selectedIndex, review, bytes).toString()
        } finally { bytes.fill(0) }
        check(unlocked && secret === unlockedSecret && watchSession == null && integration === ledgers && account === owner) {
            "The wallet, account or network changed during signing."
        }
        return proof
    }

    suspend fun verifyMessage(document: String): CheckedMessage {
        val config = profile ?: error("Import the network profile for this proof.")
        val result = withContext(Dispatchers.Default) {
            val checked = NativeWallet.json("message_verify", JSONObject().put("profile", config).put("proof", document))
            CheckedMessage(MessageClaims.read(checked.getJSONObject("claims")), checked.getString("status"))
        }
        check(unlocked && profile === config) { "The wallet or network changed during verification." }
        return result
    }

    suspend fun loadActivity(chain: ActivityChain, allAccounts: Boolean, previous: ChainHistory?, asset: ActivityAsset? = null): ChainHistory {
        val ledgers = signingLedgers()
        val config = profile ?: error("Connect a network to load activity")
        val selected = accounts.selectedIndex
        val walletAccounts = accounts
        val active = checkNotNull(account)
        val available = if (allAccounts) walletAccounts.entries else listOf(walletAccounts.selected)
        val key = if (previous == null && available.size > 1) secret?.copyOf() ?: error("Unlock your wallet first") else null
        try {
            val result = withContext(Dispatchers.IO) {
                val subjects = previous?.accounts ?: available.map { row ->
                    val addresses = if (row.index == selected) active else deriveAccount(config, row.index, checkNotNull(key))
                    ActivitySubject(row.index, row.name, addresses, row.defaultName)
                }
                ledgers.activityHistory(chain, subjects, previous, asset)
            }
            check(unlocked && watchSession == null && integration === ledgers && accounts == walletAccounts) { "Wallet or network changed while loading activity" }
            return result
        } finally {
            key?.fill(0)
        }
    }

    fun activityAssetSearch(allAccounts: Boolean): ActivityAssetSearch? {
        val ledgers = integration ?: return null
        val config = ledgers.profile
        val known = ledgers.activityAssets() + activityReceipts(allAccounts).flatMap(ActivityAsset::previouslyUsed) +
            activityBrowser.observedCkbTypes(accounts.selectedIndex.takeUnless { allAccounts })
        return ActivityAssetSearch(known, config.optJSONObject("capped_token") != null,
            config.optJSONObject("collectible") != null,
            loadCkb = { loadActivityAssetOptions(it, Ledgers::ckbActivityAssets) },
            loadNative = { loadActivityAssetOptions(it, Ledgers::nativeActivityAssets) })
    }

    private suspend fun loadActivityAssetOptions(allAccounts: Boolean,
        load: suspend Ledgers.(List<JSONObject>) -> ActivityAssetResults): ActivityAssetResults {
        val ledgers = signingLedgers()
        val selected = accounts
        val owner = checkNotNull(account)
        val otherAccounts = if (allAccounts) selected.entries.filter { it.index != selected.selectedIndex } else emptyList()
        val phrase = if (otherAccounts.isNotEmpty()) secret?.copyOf() ?: error("Unlock your wallet first") else null
        try {
            val result = withContext(Dispatchers.IO) {
                val owners = listOf(owner) + otherAccounts.map { deriveAccount(ledgers.profile, it.index, checkNotNull(phrase)) }
                ledgers.load(owners)
            }
            check(unlocked && watchSession == null && integration === ledgers && accounts == selected) {
                "Wallet or network changed while loading activity"
            }
            return result
        } finally {
            phrase?.fill(0)
        }
    }

    fun savedRecipients(chain: RecipientChain): List<SavedRecipient> = contactBook.filter {
        it.network == integration?.identity && it.chain == chain
    }.sortedBy { it.name.lowercase() }

    fun ownRecipients(chain: RecipientChain): List<AccountRecipient> {
        if (watchSession != null) return emptyList()
        return accounts.entries.mapNotNull { entry ->
            signingAccountAddress(entry.index, chain)?.let { AccountRecipient(entry, it) }
        }
    }

    fun signingAccountAddress(index: Int, chain: RecipientChain): String? {
        val active = account ?: return null
        if (!unlocked || index !in accounts.entries.indices) return null
        val address = if (index == accounts.selectedIndex) active.optString(chain.profileKey)
            else recipientAccountAddresses[index]?.get(chain)
        return address?.takeIf(String::isNotEmpty)
    }

    suspend fun loadRecipientAccounts(allowWhileWatching: Boolean = false) = recipientAccountsLock.withLock {
        if (!unlocked || (!allowWhileWatching && watchSession != null)) return@withLock
        val ledgers = integration ?: return@withLock
        val selected = accounts
        val missing = selected.entries.filter { it.index != selected.selectedIndex && it.index !in recipientAccountAddresses }
        if (missing.isEmpty()) return@withLock
        val key = secret ?: return@withLock
        val phrase = key.copyOf()
        val addresses = try {
            withContext(Dispatchers.Default) {
                missing.associate { entry ->
                    ensureActive()
                    val owner = deriveAccount(ledgers.profile, entry.index, phrase)
                    entry.index to RecipientChain.entries.associateWith { chain -> owner.getString(chain.profileKey) }
                }
            }
        } finally {
            phrase.fill(0)
        }
        if (unlocked && (allowWhileWatching || watchSession == null) &&
            secret === key && integration === ledgers && accounts == selected) {
            recipientAccountAddresses += addresses
        }
    }

    fun recentRecipients(chain: RecipientChain): List<String> = activeReceipts().asSequence()
        .filter { it.accepted && it.rejected == null }
        .flatMap {
            when (it.action) {
                chain.payment -> listOf(it.recipient)
                chain.batchPayment -> it.batch?.let { batch -> JSONObject(batch).getJSONArray("recipients").objects() }
                    .orEmpty().map { row -> row.getString("recipient") }
                else -> emptyList()
            }
        }
        .distinct().take(8).toList()

    fun queuePaymentLink(value: String?) {
        if (value != null && value.length <= PaymentRequest.MAX_INPUT && PaymentRequest.looksLike(value)) {
            pendingPaymentLink = value
        }
    }

    fun clearPaymentLink() { pendingPaymentLink = null }

    fun queueAppLink(value: String?) {
        if (value != null && value.length <= 8192 && AppSite.looksLikeLink(value)) pendingAppLink = value
    }

    fun clearAppLink() { pendingAppLink = null }

    fun queueMessageLink(value: String?) {
        if (value != null && value.length <= MessageRequestLink.MAX_LENGTH && MessageRequestLink.looksLike(value)) pendingMessageLink = value
    }

    fun clearMessageLink(link: String) {
        if (pendingMessageLink == link) pendingMessageLink = null
    }

    fun queueContractLink(value: String?) {
        if (value != null && value.length <= ContractRequestLink.MAX_LENGTH && ContractRequestLink.looksLike(value)) pendingContractLink = value
    }

    fun clearContractLink(link: String) {
        if (pendingContractLink == link) pendingContractLink = null
    }

    fun importExternalContract(input: String, source: ContractRequestSource) = perform {
        val ledgers = signingLedgers()
        val wallet = files
        val entry = withContext(Dispatchers.Default) {
            val document = ExternalContractDocument.read(if (source == ContractRequestSource.LINK) ContractRequestLink.document(input) else input)
            externalContractEntry(ledgers, document, source, document.request.appExpiry(peerNow()))
        }
        var opened = entry.id
        updateApps(wallet, ledgers) { book ->
            val existing = book.contracts.firstOrNull { it.matchesRequest(entry) }
            if (existing != null) {
                opened = existing.id
                book
            } else book.withNewContract(entry)
        }
        requireAppSession(wallet, ledgers)
        if (source == ContractRequestSource.LINK) clearContractLink(input)
        openedExternalContract = opened
    }

    private fun incomingContractEntry(ledgers: Ledgers, envelope: PeerContractEnvelope, source: ContractRequestSource,
        deliveryExpiry: Long? = null): ExternalContract {
        val now = peerNow()
        val request = envelope.document.request
        val expires = envelope.expires
        val declared = request.opt("expiresAt")
        require(declared == null || (declared is Int || declared is Long) && (declared as Number).toLong() == expires) {
            "The contract expiry differs from the request."
        }
        require(expires in 1..(now + 604_800) && (envelope.result != null ||
            expires > now && (deliveryExpiry == null || deliveryExpiry <= expires))) { "This contract request has expired." }
        return externalContractEntry(ledgers, envelope.document, source, expires)
    }

    private suspend fun verifyIncomingContract(ledgers: Ledgers, entry: ExternalContract, existing: ExternalContract?,
        result: JSONObject?): JSONObject? = result?.let {
        withContext(Dispatchers.IO) {
            ledgers.inspectContractSignatures(JSONObject(entry.content), existing?.result?.let(::JSONObject), it)
        }
    }

    private suspend fun storeIncomingContract(wallet: WalletFiles, ledgers: Ledgers, entry: ExternalContract,
        existing: ExternalContract?, signatures: JSONObject?): String {
        var opened = entry.id
        updateApps(wallet, ledgers) { book ->
            val prior = book.contracts.firstOrNull { it.matchesRequest(entry) }
            val result = signatures?.getJSONObject("result")?.toString()
            opened = prior?.id ?: entry.id
            when {
                prior == null && existing == null -> book.withNewContract(entry.copy(result = result))
                prior != null && (result == null || prior.result == result) -> book
                prior != null && prior == existing -> book.copy(contracts = book.contracts.map {
                    if (it == prior) prior.copy(result = result) else it
                })
                else -> error("The saved result changed. Review the request again.")
            }
        }
        return opened
    }

    private fun externalContractEntry(ledgers: Ledgers, document: ExternalContractDocument,
        source: ContractRequestSource, expires: Long): ExternalContract {
        val request = document.request
        val chain = validatedContractChain(request, ledgers.profile)
        document.signer?.let {
            require(it == normalizeAddress(ledgers.profile, chain, it)) { "Use the signer’s canonical address" }
        }
        return ExternalContract(UUID.randomUUID().toString(), ledgers.identity, source, chain, contractAppTitle(request),
            expires, request.toString(), document.signer)
    }

    private fun ExternalContract.matchesRequest(other: ExternalContract) =
        scope == other.scope && signer == other.signer && content == other.content

    private fun AppBook.withNewContract(entry: ExternalContract): AppBook {
        require(contracts.size < MAX_EXTERNAL_CONTRACTS) { "Remove an older contract request first" }
        return copy(contracts = listOf(entry) + contracts)
    }

    fun clearOpenedExternalContract() { openedExternalContract = null }
    fun clearExternalContractReview() {
        externalContractReview = null
        externalContractMerge = null
    }

    fun prepareExternalContract(id: String) = perform {
        val entry = externalContracts.firstOrNull { it.id == id && it.account == null && !it.expired() }
            ?: error("This contract request is no longer active")
        val ledgers = signingLedgers()
        val wallet = files
        val index = accounts.selectedIndex
        require(entry.signer == null || entry.signer == account?.getString(entry.chain.profileKey)) {
            "Choose the signing account named in the request"
        }
        val history = networkReceipts()
        val summary = withContext(Dispatchers.IO) { ledgers.reviewContract(JSONObject(entry.content), history) }
        requireAppSession(wallet, ledgers)
        check(entry in externalContracts && !entry.expired() && accounts.selectedIndex == index) {
            "The request or account changed. Review it again."
        }
        externalContractReview = ExternalContractReview(id, index, summary)
    }

    fun signExternalContract(id: String) = perform {
        check(signingRecovery.none { it.id == id }) { "A signed result is already ready to export." }
        val review = externalContractReview?.takeIf { it.id == id && it.account == accounts.selectedIndex }
            ?: error("Review the contract request first")
        val entry = externalContracts.firstOrNull { it.id == id && it.account == null && !it.expired() }
            ?: error("This contract request is no longer active")
        val ledgers = signingLedgers()
        val wallet = files
        val bytes = secret?.copyOf() ?: error("Wallet is locked")
        val history = networkReceipts()
        val signed = try {
            withContext(Dispatchers.IO) {
                val request = JSONObject(entry.content)
                val own = ledgers.signContract(request, review.summary, bytes, history)
                val previous = entry.result?.let(::JSONObject)
                if (previous == null) own
                else ledgers.inspectContractSignatures(request, previous, own).getJSONObject("result")
            }
        } finally { bytes.fill(0) }
        val staged = AppSigningRecovery.External(checkNotNull(walletLibrary.active), entry,
            entry.copy(result = signed.toString(), account = review.account))
        updateApps(wallet, ledgers, recovery = staged) { book ->
            check(entry in book.contracts && !entry.expired() && accounts.selectedIndex == review.account) {
                "The request or account changed. Review it again."
            }
            staged.save(book)
        }
        clearExternalContractReview()
    }

    fun inspectExternalContractSignatures(id: String, document: String) = perform {
        val entry = externalContracts.firstOrNull { it.id == id } ?: error("Contract request is unavailable")
        val previous = entry.result
        val ledgers = signingLedgers()
        val wallet = files
        val preview = withContext(Dispatchers.IO) {
            require(document.length <= MAX_APP_MESSAGE_BYTES && document.toByteArray().size <= MAX_APP_MESSAGE_BYTES) {
                "The signature file exceeds 512 KiB"
            }
            ledgers.inspectContractSignatures(JSONObject(entry.content), previous?.let(::JSONObject), JSONObject(document))
        }
        requireAppSession(wallet, ledgers)
        check(entry in externalContracts) { "The saved result changed. Open the signature file again." }
        externalContractMerge = ExternalContractMerge(id, previous, preview)
    }

    fun mergeExternalContractSignatures(id: String) = perform {
        val merge = externalContractMerge?.takeIf { it.id == id } ?: error("Review the signature file first")
        val entry = externalContracts.firstOrNull { it.id == id && it.result == merge.previous }
            ?: error("The saved result changed. Open the signature file again.")
        check(merge.previous == null || merge.preview.getJSONArray("added").length() > 0) { "These signatures are already included" }
        val staged = AppSigningRecovery.External(checkNotNull(walletLibrary.active), entry,
            entry.copy(result = merge.preview.getJSONObject("result").toString()))
        updateApps(files, signingLedgers(), recovery = staged) { book ->
            check(entry in book.contracts) { "The saved result changed. Open the signature file again." }
            staged.save(book)
        }
        clearExternalContractReview()
    }

    fun removeExternalContract(id: String) = perform {
        val entry = externalContracts.firstOrNull { it.id == id } ?: error("Contract request is unavailable")
        updateApps(files, signingLedgers()) { book -> book.copy(contracts = book.contracts.filterNot { it == entry }) }
        clearExternalContractReview()
    }

    suspend fun readPaymentLink(value: String, expectedChain: RecipientChain? = null): PaymentRequest {
        val request = PaymentRequest.read(value)
        require(expectedChain == null || request.chain == expectedChain) {
            "This request uses ${request.chain.label}. Choose that network to pay."
        }
        val config = profile ?: throw PaymentRequestNetworkRequired()
        request.requireProfile(config)
        require(request.recipient == normalizeAddress(config, request.chain, request.recipient)) {
            "The payment request contains an invalid recipient format"
        }
        val token = request.token ?: return request
        val standalone = if (request.chain == RecipientChain.CKB) {
            ckbPaymentTokens.firstOrNull { it.id == token.typeHash }?.paymentOption()
        } else null
        val configured = standalone ?: tokens.asSequence().map { it.paymentOption(request.chain) }
            .singleOrNull { it.typeHash == token.typeHash }
        val option = configured ?: if (request.chain == RecipientChain.STEM && config.has("capped_token")) {
            val ledgers = signingLedgers()
            val result = try {
                withContext(Dispatchers.IO) { ledgers.requestedCappedToken(token.typeHash, request.recipient) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw PaymentRequestLookupUnavailable(failure)
            }
            check(unlocked && integration === ledgers && profile === config && watchSession == null) {
                "Wallet, account or network changed."
            }
            result?.paymentOption()
        } else null
        requireNotNull(option) { "This payment request uses an unavailable token Type" }
        return request.bindToken(option)
    }

    fun normalizeRecipient(chain: RecipientChain, value: String): String =
        normalizeAddress(profile ?: error("Connect a network first"), chain, value)

    private fun normalizeAddress(config: JSONObject, chain: RecipientChain, value: String): String =
        NativeWallet.run("normalize_recipient", JSONObject().put("profile", config)
            .put("chain", chain.profileKey).put("address", value)) as String

    fun saveRecipient(chain: RecipientChain, name: String, address: String, previous: SavedRecipient?) = perform {
        check(unlocked && watchSession == null) { "Unlock your wallet first" }
        val wallet = files
        val ledgers = integration ?: error("Connect a network first")
        val config = profile ?: error("Connect a network first")
        val label = SavedRecipient.validateName(name)
        val canonical = withContext(Dispatchers.Default) {
            try {
                normalizeAddress(config, chain, address)
            } catch (failure: IllegalStateException) {
                throw IllegalArgumentException("Invalid ${chain.name} recipient address", failure)
            }
        }
        check(unlocked && watchSession == null && files === wallet && integration === ledgers) { "Wallet or network changed while saving the address" }
        check(previous == null || previous.network == ledgers.identity && previous.chain == chain && previous in contactBook) {
            "This recipient is unavailable"
        }
        val contact = SavedRecipient(ledgers.identity, chain, canonical, label)
        require(contactBook.none { it != previous && it.network == contact.network && it.chain == contact.chain &&
            it.address == contact.address }) { "This address is already saved" }
        val next = contactBook.filterNot { it == previous } + contact
        require(next.size <= SavedRecipient.MAX_SAVED) { "Address book is full" }
        withContext(Dispatchers.IO) { wallet.contacts(next) }
        if (unlocked && files === wallet && integration === ledgers) contactBook = next
    }

    fun removeRecipient(contact: SavedRecipient) = perform {
        val wallet = files
        val ledgers = integration
        check(unlocked && watchSession == null && contact.network == ledgers?.identity && contact in contactBook) { "This recipient is unavailable" }
        val next = contactBook.filterNot { it == contact }
        withContext(Dispatchers.IO) { wallet.contacts(next) }
        if (unlocked && files === wallet && integration === ledgers) contactBook = next
    }

    val tokens: List<BridgeToken> get() = integration?.tokens.orEmpty()
    val ckbPaymentTokens: List<CkbPaymentToken> get() = integration?.ckbPaymentTokens.orEmpty()
    val spores: List<SporeRoute> get() = integration?.spores.orEmpty()
    val markets: List<MarketRoute> get() = integration?.markets.orEmpty()
    val marketFeeLockHash: String? get() = integration?.marketFeeLockHash
    val intercellMailboxes: List<IntercellMailbox> get() = integration?.intercellMailboxes.orEmpty()
    val canImportIntercell get() = integration?.canImportIntercell == true

    suspend fun sporeHolding(route: SporeRoute): SporeHolding? {
        val ledgers = integration ?: error("Import a network profile")
        val holding = withContext(Dispatchers.IO) { ledgers.sporeHolding(route) }
        check(unlocked && integration === ledgers && watchSession == null) { "Wallet, account or network changed." }
        return holding
    }

    suspend fun sporeArtwork(route: SporeRoute, holding: SporeHolding, maximumSide: Int): ArtworkContent {
        val ledgers = signingLedgers()
        val rendered = withContext(Dispatchers.IO) { readSporeArtwork(ledgers.sporeArtwork(route, holding.metadata, holding.stemOwned), maximumSide) }
        check(unlocked && integration === ledgers && watchSession == null) { "Wallet, account or network changed." }
        return rendered
    }

    fun pinnedAssets(kind: ShowcaseKind): Set<String> = integration?.identity?.let {
        showcase.pinned(it.lowercase(), accounts.selectedIndex, kind)
    }.orEmpty()

    fun assetCover(kind: ShowcaseKind, id: String): String? =
        integration?.identity?.let { showcase.cover(it.lowercase(), kind, id) }

    fun assetCoverScope(): String? = integration?.identity?.takeIf { unlocked && watchSession == null && account != null }?.let {
        "${walletLibrary.active}/${accounts.selectedIndex}/$it"
    }

    fun toggleAssetPin(kind: ShowcaseKind, id: String) = perform {
        val ledgers = signingLedgers()
        val available = when (kind) {
            ShowcaseKind.TOKEN -> ledgers.tokens.any { it.id == id }
            ShowcaseKind.SPORE -> ledgers.spores.any { it.id == id }
            ShowcaseKind.NATIVE_COLLECTIBLE -> id in pinnedAssets(kind) || withContext(Dispatchers.IO) { ledgers.collectibles().any { it.id == id } }
            ShowcaseKind.CAPPED_TOKEN -> id in pinnedAssets(kind) || withContext(Dispatchers.IO) { ledgers.cappedTokens().any { it.id == id } }
            ShowcaseKind.CKB_TYPE -> id in pinnedAssets(kind) || withContext(Dispatchers.IO) { ledgers.ckbTypedHoldings().any { it.hash == id } }
        }
        check(available) { "This asset is unavailable on the current network." }
        saveShowcase(ledgers, showcase.toggle(AssetPin(ledgers.identity.lowercase(), accounts.selectedIndex, kind, id)))
    }

    fun setAssetCover(kind: ShowcaseKind, id: String, uri: Uri?, scope: String) = perform {
        val ledgers = signingLedgers()
        check(assetCoverScope() == scope && parseActivityId(id) == id && when (kind) {
            ShowcaseKind.SPORE -> ledgers.spores.any { it.id == id }
            ShowcaseKind.NATIVE_COLLECTIBLE -> profile?.has("collectible") == true
            else -> false
        }) { "The collectible or account changed." }
        val image = uri?.let {
            withContext(Dispatchers.IO) { readLocalAssetCover(getApplication<Application>().contentResolver, it) }
        }
        check(assetCoverScope() == scope) { "The collectible or account changed." }
        saveShowcase(ledgers, showcase.updateCover(ledgers.identity.lowercase(), kind, id, image))
    }

    private suspend fun saveShowcase(ledgers: Ledgers, updated: AssetShowcase) {
        check(unlocked && watchSession == null && integration === ledgers) { "Wallet, account or network changed." }
        showcaseIssue?.let { error(it) }
        val wallet = files
        withContext(Dispatchers.IO) { wallet.showcase(updated) }
        if (unlocked && files === wallet) showcase = updated
    }

    suspend fun ckbTokenBalance(asset: BridgeToken, at: CkbIndexTip): String {
        val ledgers = integration ?: error("Import a network profile")
        return withContext(Dispatchers.IO) { ledgers.ckbTokenBalance(asset, at) }
    }

    suspend fun ckbTypedHoldings(): List<CkbTypedHolding> {
        val ledgers = signingLedgers()
        val scope = accounts.selectedIndex
        val holdings = withContext(Dispatchers.IO) { ledgers.ckbTypedHoldings() }
        check(unlocked && watchSession == null && integration === ledgers && accounts.selectedIndex == scope) {
            "Wallet or network changed while loading CKB holdings"
        }
        return holdings
    }

    suspend fun stemTokenBalance(asset: BridgeToken): StemTokenBalance {
        val ledgers = integration ?: error("Import a network profile")
        return withContext(Dispatchers.IO) { ledgers.stemTokenBalance(asset) }
    }

    suspend fun signingStake(): StakePortfolio {
        val ledgers = signingLedgers()
        val result = withContext(Dispatchers.IO) { ledgers.stakePortfolio() }
        check(unlocked && watchSession == null && integration === ledgers) { "Wallet, account or network changed while checking staking" }
        return result
    }

    suspend fun stakeRewardBalance(): Balance {
        val ledgers = integration ?: error("Import a network profile")
        val balance = withContext(Dispatchers.IO) { ledgers.stakeRewardBalance() }
        check(unlocked && integration === ledgers) { "Wallet or network changed while checking rewards" }
        return balance
    }

    fun cacheStakeRewardBalance(balance: Balance) { cachedStakeRewardBalance = balance }

    fun importRewardProof(uri: Uri) = perform {
        val ledgers = integration ?: error("Import a network profile")
        val loaded = withContext(Dispatchers.IO) {
            val reader = getApplication<Application>().contentResolver
            reader.openInputStream(uri)?.use(RewardBundle::read) ?: error("Can't read reward proof file")
        }
        check(unlocked && integration === ledgers) { "Wallet or network changed while importing the proof" }
        rewardBundle = loaded
        rewardDiscovery = null
    }

    fun findRewards(before: Long? = null) = perform {
        val ledgers = integration ?: error("Import a network profile")
        val discovered = withContext(Dispatchers.IO) { ledgers.discoverRewards(before) }
        check(unlocked && integration === ledgers) { "Wallet or network changed while finding rewards" }
        rewardBundle = discovered.bundle
        rewardDiscovery = discovered
    }

    fun clearRewardProof() {
        rewardBundle = null
        rewardDiscovery = null
    }

    fun reviewRewards(action: Action, pasted: String, includeProof: Boolean = true) = perform {
        val ledgers = signingLedgers()
        if (includeProof && pasted.isNotBlank()) {
            val parsed = withContext(Dispatchers.Default) { RewardBundle.parse(pasted) }
            check(unlocked && integration === ledgers) { "Wallet or network changed while importing the proof" }
            rewardBundle = parsed
            rewardDiscovery = null
        }
        val epochs = if (includeProof) rewardBundle?.encodedEpochs.orEmpty() else ""
        val reviewed = withContext(Dispatchers.IO) { ledgers.rewardPlan(action, epochs) }
        check(unlocked && integration === ledgers) { "Wallet or network changed during review" }
        plan = reviewed
    }

    suspend fun marketSnapshot(market: MarketRoute): MarketSnapshot {
        val ledgers = integration ?: error("Import a network profile")
        return withContext(Dispatchers.IO) { ledgers.marketSnapshot(market) }
    }

    fun cachedMarket(market: MarketRoute): MarketSnapshot? = marketSnapshots[market.id]

    fun cacheMarket(market: MarketRoute, snapshot: MarketSnapshot) {
        marketSnapshots[market.id] = snapshot
    }

    suspend fun marketFeeBalance(): Balance {
        val ledgers = integration ?: error("Import a network profile")
        return withContext(Dispatchers.IO) { ledgers.marketFeeBalance() }
    }

    fun cacheMarketFees(balance: Balance) { cachedMarketFeeBalance = balance }

    suspend fun nativeCollectibles(): List<NativeCollectible> {
        val ledgers = signingLedgers()
        val result = withContext(Dispatchers.IO) { ledgers.collectibles() }
        check(unlocked && integration === ledgers) { "Wallet, account or network changed." }
        return result
    }

    suspend fun collectibleContentHistory(content: CollectibleContent, previous: CollectibleContentHistory?,
        session: WatchSession? = null): CollectibleContentHistory {
        if (session != null) {
            check(watchSession === session)
            val result = withContext(Dispatchers.IO) { session.loadCollectibleContent(content, previous) }
            check(watchSession === session)
            return result
        }
        val ledgers = signingLedgers()
        val result = withContext(Dispatchers.IO) { ledgers.collectibleContentHistory(content, previous) }
        check(unlocked && watchSession == null && integration === ledgers)
        return result
    }

    fun collectibleEditScope(asset: NativeCollectible): CollectibleEditScope? =
        integration?.identity?.let { CollectibleEditScope(it, accounts.selectedIndex, asset.id) }

    fun collectibleEdit(scope: CollectibleEditScope) = collectibleEdits[scope]

    fun saveCollectibleEdit(scope: CollectibleEditScope, state: String, fields: CollectibleFields?): Boolean {
        if (!unlocked || watchSession != null || busy || scope.network != integration?.identity || scope.account != accounts.selectedIndex) return false
        val previous = collectibleEdit(scope)
        if (previous?.fields == fields) return true
        collectibleEdits = if (fields == null) collectibleEdits - scope else {
            collectibleEdits + (scope to CollectibleEditDraft(previous?.id ?: UUID.randomUUID().toString(), previous?.stateHash ?: state, fields))
        }
        queueCollectibleEditWrite()
        return true
    }

    private fun queueCollectibleEditWrite() {
        if (collectibleEditsLoadFailed) return
        val snapshot = collectibleEdits
        queueDraftWrite(pendingCollectibleEditWrites, { it.collectibleEdits(snapshot) }) { collectibleEditStorageIssue = it }
    }

    fun reviewCollectible(form: CollectibleForm, paymentDraftId: String? = null, collectibleEditDraftId: String? = null) = perform {
        val ledgers = signingLedgers()
        if (collectibleEditDraftId != null) {
            val scope = form.asset?.let(::collectibleEditScope)
            val draft = scope?.let(::collectibleEdit)
            check(form.operation == CollectibleOperation.EDIT && draft?.id == collectibleEditDraftId &&
                draft.stateHash == form.expectedState && draft.fields.fee.capacity().canonical == form.fee &&
                draft.fields.definition().toString() == form.definition?.toString()) {
                "The collectible edit draft changed. Review its content again."
            }
        }
        val history = networkReceipts()
        val reviewed = withContext(Dispatchers.IO) { ledgers.collectiblePlan(form, history) }
        check(unlocked && integration === ledgers) { "Wallet or network changed during review." }
        plan = reviewed.copy(paymentDraftId = paymentDraftId, collectibleEditDraftId = collectibleEditDraftId)
    }

    suspend fun cappedTokens(): List<CappedToken> = cappedTokens(null)

    suspend fun cappedTokens(address: String?): List<CappedToken> {
        val ledgers = signingLedgers()
        val result = withContext(Dispatchers.IO) {
            if (address == null) ledgers.cappedTokens() else ledgers.cappedTokensAt(address)
        }
        check(unlocked && integration === ledgers) { "Wallet, account or network changed." }
        return result
    }

    fun reviewCapped(form: CappedForm) = perform {
        val ledgers = signingLedgers()
        val history = networkReceipts()
        val reviewed = withContext(Dispatchers.IO) { ledgers.cappedPlan(form, history) }
        check(unlocked && integration === ledgers) { "Wallet, account or network changed during review." }
        plan = reviewed
    }

    fun reviewSwap(form: TokenSwapForm) = perform {
        val ledgers = signingLedgers()
        val history = networkReceipts()
        val reviewed = withContext(Dispatchers.IO) { ledgers.swapPlan(form, history) }
        check(unlocked && integration === ledgers) { "Wallet, account or network changed during review." }
        plan = reviewed
    }

    suspend fun swapOfferLive(point: JSONObject): Boolean {
        val ledgers = signingLedgers()
        return withContext(Dispatchers.IO) { ledgers.swapOfferLive(point) }
    }

    suspend fun signSwapOffer(id: String): String {
        val ledgers = signingLedgers()
        val receipt = receipt(id) ?: error("Token offer is unavailable")
        val bytes = secret?.copyOf() ?: error("Wallet is locked")
        val document = try {
            withContext(Dispatchers.IO) { ledgers.signSwapOffer(receipt, bytes) }
        } finally { bytes.fill(0) }
        check(unlocked && integration === ledgers) { "Wallet, account or network changed." }
        return document.toString()
    }

    fun reviewMarket(action: Action, market: MarketRoute, trade: JSONObject, fee: String) = perform {
        val ledgers = signingLedgers()
        val history = networkReceipts()
        val reviewed = withContext(Dispatchers.IO) { ledgers.marketPlan(action, market, trade, fee, history) }
        check(unlocked && integration === ledgers) { "Wallet or network changed during review" }
        plan = reviewed
    }

    fun clearStakeChallenge() { stakeChallenge = null }

    fun reviewVaultPayout(id: String, fee: String, witness: String) = perform {
        val ledgers = signingLedgers()
        val source = receipt(id) ?: error("Withdrawal receipt is unavailable")
        val pending = networkReceipts()
        val reviewed = withContext(Dispatchers.IO) { ledgers.vaultPayoutPlan(source, fee, witness, pending) }
        check(unlocked && integration === ledgers) { "Wallet or network changed during review" }
        assembleCkb(reviewed)
        check(unlocked && integration === ledgers && receipt(id)?.settled == false) { "Withdrawal changed during review" }
        plan = reviewed
    }

    suspend fun fundingCells(chain: RecipientChain, consolidation: Boolean = false): FundingSnapshot {
        check(unlocked) { "Unlock your wallet first" }
        val ledgers = signingLedgers()
        val history = networkReceipts()
        val result = withContext(Dispatchers.IO) {
            if (consolidation) ledgers.consolidationCells(chain, history) else ledgers.fundingCells(chain, history)
        }
        check(unlocked && watchSession == null && integration === ledgers) { "Wallet or network changed while loading Cells" }
        return result
    }

    fun balanceReservations(chain: RecipientChain): Set<String> =
        integration?.reservedInputs(chain == RecipientChain.CKB, networkReceipts()).orEmpty()

    suspend fun balanceDetails(chain: RecipientChain, reserved: Set<String>): CapacityBreakdown {
        check(unlocked) { "Unlock your wallet first" }
        val ledgers = signingLedgers()
        val details = withContext(Dispatchers.IO) { ledgers.balanceDetails(chain, reserved) }
        check(unlocked && watchSession == null && integration === ledgers && balanceReservations(chain) == reserved) {
            "Wallet, network or pending inputs changed while loading the balance"
        }
        return details
    }

    fun hasPaymentAssets(chain: RecipientChain) = tokens.isNotEmpty() || spores.isNotEmpty() ||
        (chain == RecipientChain.CKB && ckbPaymentTokens.isNotEmpty()) ||
        (chain == RecipientChain.STEM && (profile?.has("capped_token") == true || profile?.has("collectible") == true))

    suspend fun paymentAssets(chain: RecipientChain, onlyToken: BridgeToken? = null,
        nativeOnly: Set<PaymentAssetKind> = emptySet(), includeNative: Boolean = true, onlySpore: SporeRoute? = null,
        onlyCkbToken: CkbPaymentToken? = null): List<PaymentAssetOption> {
        check(unlocked) { "Unlock your wallet first" }
        val ledgers = signingLedgers()
        val reserved = balanceReservations(chain)
        val assets = withContext(Dispatchers.IO) {
            ledgers.paymentAssets(chain, reserved, onlyToken, nativeOnly, includeNative, onlySpore, onlyCkbToken)
        }
        check(unlocked && watchSession == null && integration === ledgers && balanceReservations(chain) == reserved) {
            "Wallet, network or pending inputs changed while loading assets"
        }
        return assets
    }

    suspend fun availablePaymentAsset(chain: RecipientChain, asset: PaymentAsset): String {
        val options = when (asset.kind) {
            PaymentAssetKind.TOKEN -> {
                val standalone = ckbPaymentTokens.firstOrNull { chain == RecipientChain.CKB && it.id == asset.id }
                if (standalone != null) paymentAssets(chain, onlyCkbToken = standalone)
                else paymentAssets(chain, onlyToken = tokens.first { it.id == asset.id })
            }
            PaymentAssetKind.SPORE -> paymentAssets(chain, onlySpore = spores.first { it.id == asset.id })
            PaymentAssetKind.CAPPED, PaymentAssetKind.COLLECTIBLE -> paymentAssets(chain, nativeOnly = setOf(asset.kind))
        }
        val option = options.firstOrNull { it.kind == asset.kind && it.id == asset.id }
        return when {
            option == null -> "0"
            asset.kind.quantity -> checkNotNull(option.available)
            else -> "1"
        }
    }

    suspend fun batchFundingCells(chain: RecipientChain, recipients: List<PaymentRecipient>): FundingSnapshot {
        check(unlocked) { "Unlock your wallet first" }
        val ledgers = signingLedgers()
        val history = networkReceipts()
        val reserved = balanceReservations(chain)
        val result = withContext(Dispatchers.IO) { ledgers.batchFundingCells(chain, recipients, history) }
        check(unlocked && watchSession == null && integration === ledgers && balanceReservations(chain) == reserved) {
            "Wallet, network or pending inputs changed while loading Cells"
        }
        return result
    }

    fun paymentDraftScope(chain: RecipientChain, asset: String? = null, fundingRecipient: String? = null, slot: PaymentDraftSlot? = null,
        assetKind: PaymentAssetKind? = null) =
        PaymentDraftScope(integration?.identity?.lowercase() ?: "unconfigured", accounts.selectedIndex, chain, asset, fundingRecipient, slot, assetKind)

    fun isCurrentPaymentDraft(scope: PaymentDraftScope): Boolean =
        scope == paymentDraftScope(scope.chain, scope.asset, scope.fundingRecipient, scope.slot, scope.assetKind)

    fun paymentDraft(scope: PaymentDraftScope) = paymentDrafts[scope]

    fun activePaymentDrafts(): List<Pair<PaymentDraftScope, SavedPaymentDraft>> {
        val current = paymentDraftScope(RecipientChain.CKB)
        return paymentDrafts.entries.mapNotNull { (scope, draft) ->
            if (scope.network == current.network && scope.account == current.account) scope to draft else null
        }.asReversed()
    }

    fun startPaymentDraft(chain: RecipientChain, asset: String?, form: PaymentDraft, origin: PaymentDraftOrigin,
        assetKind: PaymentAssetKind? = null): PaymentDraftScope? {
        val scope = paymentDraftScope(chain, asset, slot = PaymentDraftSlot(UUID.randomUUID().toString(), origin), assetKind = assetKind)
        return scope.takeIf { savePaymentDraft(it, form) }
    }

    fun canRepeatPayment(item: Receipt): Boolean = reusablePayment(item) != null

    private fun reusablePayment(item: Receipt): RepeatPaymentTemplate? {
        if (item.accountIndex != accounts.selectedIndex || item.network != integration?.identity) return null
        val template = item.repeatPaymentTemplate() ?: return null
        val configured = template.recipients.all { row ->
            row.assets.all { asset ->
                when (asset.kind) {
                    PaymentAssetKind.TOKEN -> tokens.any { it.id == asset.id } ||
                        (item.action.ckbSource && ckbPaymentTokens.any { it.id == asset.id })
                    PaymentAssetKind.CAPPED -> !item.action.ckbSource && profile?.has("capped_token") == true
                    else -> false
                }
            }
        }
        return template.takeIf { configured }
    }

    fun repeatPaymentDraft(receiptId: String): PaymentDraftScope? {
        if (displayedReceipt()?.id != receiptId || busy) return null
        val source = receipt(receiptId) ?: return null
        val template = reusablePayment(source) ?: return null
        val chain = if (source.action.ckbSource) RecipientChain.CKB else RecipientChain.STEM
        val rows = runCatching { template.recipients.map { it.copy(address = normalizeRecipient(chain, it.address)) } }.getOrElse {
            error = it.localizedMessage
            return null
        }
        val single = rows.singleOrNull()
        val asset = single?.assets?.singleOrNull()
        val kind = asset?.kind?.takeIf { it.native || (chain == RecipientChain.CKB && ckbPaymentTokens.any { token -> token.id == asset.id }) }
        val blank = paymentDraftScope(chain, asset?.id, assetKind = kind).emptyDraft()
        val form = if (single == null || kind != null || source.action.batchPayment && single.assets.isNotEmpty()) {
            blank.copy(recipients = rows)
        } else blank.copy(recipient = single.address)
        return startPaymentDraft(chain, asset?.id, form, PaymentDraftOrigin.RECEIPT, kind)
    }

    fun savePaymentDraft(scope: PaymentDraftScope, form: PaymentDraft?): Boolean {
        if (!unlocked || watchSession != null || busy || !isCurrentPaymentDraft(scope)) return false
        val previous = paymentDraft(scope)
        if (previous?.form == form) return true
        paymentDrafts = if (form == null) paymentDrafts - scope
            else paymentDrafts + (scope to SavedPaymentDraft(previous?.id ?: UUID.randomUUID().toString(), form))
        queuePaymentDraftWrite()
        return true
    }

    private fun queuePaymentDraftWrite() {
        if (paymentDraftLoadFailed) return
        val snapshot = paymentDrafts
        queueDraftWrite(pendingDraftWrites, { it.paymentDrafts(snapshot) }) { paymentDraftStorageIssue = it }
    }

    private fun queueDraftWrite(revisions: MutableMap<WalletFiles, Any>, save: (WalletFiles) -> Unit, storageIssue: (Boolean) -> Unit) {
        val wallet = files
        val revision = Any()
        revisions[wallet] = revision
        walletDraftStorageScope.launch {
            walletDraftJournal.withLock {
                if (revisions[wallet] !== revision) return@withLock
                val saved = withContext(Dispatchers.IO) { runCatching { save(wallet) }.isSuccess }
                if (revisions[wallet] === revision) {
                    revisions.remove(wallet)
                    if (unlocked && files === wallet) storageIssue(!saved)
                }
            }
        }
    }

    fun reviewBatch(chain: RecipientChain, recipients: List<PaymentRecipient>, fee: String, funding: FundingChoice?,
        paymentDraftId: String? = null) = perform {
        val ledgers = signingLedgers()
        val history = networkReceipts()
        val reviewed = withContext(Dispatchers.IO) { ledgers.prepareBatch(chain, recipients, fee, history, funding) }
        check(unlocked && watchSession == null && integration === ledgers) { "Wallet or network changed during review" }
        if (chain == RecipientChain.CKB) assembleCkb(reviewed)
        check(unlocked && watchSession == null && integration === ledgers) { "Wallet or network changed during review" }
        plan = reviewed.copy(paymentDraftId = paymentDraftId)
    }

    private suspend fun prepareMaximumPayment(request: MaximumPaymentRequest, ledgers: Ledgers): Plan {
        val history = networkReceipts()
        val reserved = balanceReservations(request.chain)
        val reviewed = withContext(Dispatchers.IO) {
            if (request.assets == null) ledgers.prepare(request.chain.payment, request.recipient, "0", request.fee, history,
                funding = request.funding)
            else ledgers.prepareBatch(request.chain, listOf(PaymentRecipient(request.recipient,
                assets = request.assets, separateCapacity = request.separateCapacity)),
                request.fee, history, request.funding)
        }
        check(unlocked && watchSession == null && integration === ledgers && balanceReservations(request.chain) == reserved) {
            "Wallet, network or pending inputs changed while calculating the maximum."
        }
        return reviewed
    }

    suspend fun previewMaximumPayment(request: MaximumPaymentRequest): MaximumPaymentQuote =
        MaximumPaymentQuote.read(prepareMaximumPayment(request, signingLedgers()))

    fun reviewMaximumPayment(request: MaximumPaymentRequest, preview: MaximumPaymentQuote, draftId: String?,
        updatePreview: (Result<MaximumPaymentQuote>) -> Unit) = perform {
        val ledgers = signingLedgers()
        val reviewed = try {
            prepareMaximumPayment(request, ledgers)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            updatePreview(Result.failure(failure))
            return@perform
        }
        val current = MaximumPaymentQuote.read(reviewed)
        if (current != preview) {
            updatePreview(Result.success(current))
            return@perform
        }
        if (request.chain == RecipientChain.CKB) assembleCkb(reviewed)
        check(unlocked && watchSession == null && integration === ledgers) { "Wallet or network changed during review" }
        plan = reviewed.copy(paymentDraftId = draftId)
    }

    fun review(action: Action, recipient: String, amount: String, fee: String, payload: String? = null,
        assetId: String? = null, tokenAmount: String? = null, sporeId: String? = null, stakeForm: StakeForm? = null,
        feeCellCount: Int = 1, mailboxId: String? = null, funding: FundingChoice? = null, paymentDraftId: String? = null) = perform {
        val ledgers = signingLedgers()
        val history = networkReceipts()
        val reviewed = withContext(Dispatchers.IO) {
            ledgers.prepare(action, recipient, amount, fee, history, payload, assetId, tokenAmount, sporeId, stakeForm,
                feeCellCount, mailboxId, funding)
        }
        check(unlocked && integration === ledgers) { "Wallet or network changed during review" }
        if (reviewed.review.has("validator_digest")) {
            stakeChallenge = StakeChallenge(R.string.stake_signing_digest, reviewed.review.getString("validator_digest"),
                reviewed.review.getLong("registry_sequence"), reviewed.review.getJSONObject("registration_request").toString())
            return@perform
        }
        if (reviewed.review.has("delegation_identity")) {
            stakeChallenge = StakeChallenge(R.string.stake_new_delegation, reviewed.review.getString("delegation_identity"),
                reviewed.review.getLong("registry_sequence"))
            return@perform
        }
        if (action.ckbSource) assembleCkb(reviewed)
        check(unlocked && integration === ledgers) { "Wallet or network changed during review" }
        plan = reviewed.copy(paymentDraftId = paymentDraftId)
    }

    private suspend fun assembleCkb(reviewed: Plan) {
        val assembled = withTimeout(10_000) { ccc.encode(reviewed.review.getJSONObject("ckb_template")) }
        check(assembled.getString("hash") == reviewed.review.getString("id")) { "CCC transaction differs from review" }
        reviewed.request.put("ccc_transaction", assembled.getString("molecule"))
    }

    fun paymentReviewNeedsRefresh(reviewed: Plan): Boolean = invalidatedPaymentReview === reviewed

    fun cancelReview() {
        if (invalidatedPaymentReview != null && invalidatedPaymentReview === plan) dismissError()
        invalidatedPaymentReview = null
        plan = null
    }

    private fun signingLedgers(): Ledgers {
        check(watchSession == null) { "Read-only accounts cannot sign transactions" }
        return integration ?: error("Import a network profile")
    }

    fun confirm() = perform {
        val ledgers = signingLedgers()
        val reviewed = plan ?: error("Review the transaction again")
        check(!paymentReviewNeedsRefresh(reviewed)) { "Review the transaction again" }
        val indexedCkbHeight = ckbIndex?.height
        val owner = reviewed.signer.accountIndex
        check(accounts.selectedIndex == owner) { "The signing account or network changed. Review the transaction again." }
        val bytes = secret?.copyOf() ?: error("Wallet is locked")
        val receipt = try {
            withContext(Dispatchers.IO) {
                ledgers.sign(reviewed, bytes, indexedCkbHeight).copy(accountIndex = owner,
                    paymentDraftId = reviewed.paymentDraftId, collectibleEditDraftId = reviewed.collectibleEditDraftId)
            }
        } catch (failure: PaymentReviewInputsChanged) {
            if (plan === reviewed) invalidatedPaymentReview = reviewed
            throw failure
        } finally { bytes.fill(0) }
        check(unlocked && integration === ledgers) { "Wallet locked before submission" }
        require(receipts.count { it.reservesInputs } < 128) { "Wait for pending transactions to finish" }
        // Record the exact signed bytes before the RPC call. Recovery always retries the same ID.
        save(receipt, insert = true)
        if (receipt.paymentDraftId != null) {
            paymentDrafts = paymentDrafts.filterValues { it.id != receipt.paymentDraftId }
            queuePaymentDraftWrite()
        }
        if (receipt.collectibleEditDraftId != null) {
            collectibleEdits = collectibleEdits.filterValues { it.id != receipt.collectibleEditDraftId }
            queueCollectibleEditWrite()
        }
        if (receipt.action == Action.STEM_GOVERNANCE) {
            val result = JSONObject(checkNotNull(receipt.governance))
            val community = GovernanceCommunity.read(result.getJSONObject("community"))
            if (result.getString("operation") == GovernanceOperation.CREATE.wire) {
                updateSpaces { it.withCommunity(community) }
                openGovernance(community)
            }
        }
        plan = null
        selectedReceipt = receipt.id
        submit(ledgers, receipt)
    }

    fun retry(id: String) = perform {
        val ledgers = signingLedgers()
        val receipt = receipt(id) ?: error("Transaction receipt is unavailable")
        check(receipt.pending && receipt.canRetry) { "This transaction cannot be resubmitted" }
        clearReceiptRecheck()
        submit(ledgers, receipt, resubmitting = true)
    }

    private suspend fun submit(ledgers: Ledgers, receipt: Receipt, resubmitting: Boolean = false) {
        val wallet = files
        val observation = withContext(Dispatchers.IO) { ledgers.checkSubmission(receipt, resubmitting) }
        if (observation != null) {
            save(listOf(observation), wallet = wallet)
            return
        }
        val sending = journal.withLock {
            if (wallet !== files || !unlocked || integration !== ledgers) return@withLock null
            val current = receipt(receipt.id)?.takeIf { it.accountIndex == receipt.accountIndex && it.pending && it.canRetry }
                ?: return@withLock null
            val number = Math.addExact(current.submissionAttempts.lastOrNull()?.number ?: 0L, 1L)
            val attempt = ReceiptSubmissionAttempt(number, System.currentTimeMillis())
            val updated = current.copy(submissionAttempts = (current.submissionAttempts + attempt).takeLast(RECEIPT_SUBMISSION_HISTORY_LIMIT))
            saveReceiptsLocked(wallet, listOf(updated))
            updated
        } ?: return
        if (wallet !== files || !unlocked || integration !== ledgers || receipt(receipt.id)?.canRetry != true) return
        val result = withContext(Dispatchers.IO) { ledgers.dispatchSubmission(sending) }
        val acknowledgment = sending.submissionAttempts.last().copy(acknowledged = true)
        save(listOf(result.copy(submissionAttempts = listOf(acknowledgment))), wallet = wallet)
    }

    private suspend fun save(receipt: Receipt, insert: Boolean = false) {
        val entry = if (insert && receipt.recordedAtMs == null) receipt.copy(recordedAtMs = System.currentTimeMillis()) else receipt
        save(listOf(entry), insert)
    }

    private suspend fun save(updates: List<Receipt>, insert: Boolean = false, wallet: WalletFiles = files) = journal.withLock {
        if (wallet === files) saveReceiptsLocked(wallet, updates, insert)
    }

    private suspend fun saveReceiptsLocked(wallet: WalletFiles, updates: List<Receipt>, insert: Boolean = false) {
        val updated = mergeReceiptUpdates(receipts, updates, insert)
        if (updated === receipts) return
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { wallet.receipts(updated) }
            receipts = updated
            ckbReceiptWake.trySend(Unit)
            stemReceiptWake.trySend(Unit)
        }
    }

    private suspend fun persistReceiptObservations() {
        val batchLimit = 32
        while (true) {
            val batch = ArrayList<ReceiptObservation>(batchLimit)
            batch += receiptObservations.receive()
            // Bound the delay even when more receipts keep arriving or a node probe stalls.
            delay(32)
            while (batch.size < batchLimit) {
                batch += receiptObservations.tryReceive().getOrNull() ?: break
            }
            while (true) {
                try {
                    for ((wallet, observations) in batch.groupBy(ReceiptObservation::wallet)) {
                        save(observations.map(ReceiptObservation::receipt), wallet = wallet)
                    }
                    break
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: java.io.IOException) {
                    delay(1000)
                }
            }
        }
    }

    fun showReceipt(id: String?) { if (id == null || watchSession == null) selectedReceipt = id }

    fun showActivityReceipt(id: String, allAccounts: Boolean) {
        if (watchSession == null) {
            val selection = ReceiptSelection(id, allAccounts)
            if (receiptSelection != selection) clearReceiptRecheck()
            receiptSelection = selection
        }
    }

    fun openPendingReceipt(id: String) {
        if (!unlocked || watchSession != null || receipt(id)?.accountIndex != accounts.selectedIndex) return
        error = null
        showReceipt(id)
        ckbReceiptWake.trySend(Unit)
        stemReceiptWake.trySend(Unit)
    }

    fun recheckReceipt(id: String) {
        val initial = receipt(id) ?: return
        val ledgers = integration ?: return
        if (!unlocked || busy || watchSession != null || selectedReceipt != id || !initial.canRecheck ||
            receiptRecheckJob?.isActive == true) return
        val wallet = files
        val activeAccount = accounts.selectedIndex
        val chains = if (initial.action.ckbSource) ReceiptChain.entries else ReceiptChain.entries.asReversed()
        receiptRecheck = ReceiptRecheck(id, ReceiptRecheckStatus.CHECKING)
        receiptRecheckJob = viewModelScope.launch {
            var completed = false
            var unavailable = false
            fun sameSelection() = unlocked && files === wallet && integration === ledgers && watchSession == null &&
                accounts.selectedIndex == activeAccount && selectedReceipt == id
            for (chain in chains) {
                if (!sameSelection()) return@launch
                val current = receipt(id) ?: return@launch
                val probe = current.nextCheck(chain) ?: continue
                try {
                    val observed = withContext(Dispatchers.IO) {
                        ledgers.observe(current, probe, stemTip = null) { ledgers.confirmedCheckpointHeight() }
                    }
                    if (!sameSelection()) return@launch
                    if (observed != current) save(listOf(observed), wallet = wallet)
                    completed = true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    unavailable = true
                }
            }
            if (sameSelection()) {
                receiptRecheck = ReceiptRecheck(id, when {
                    !unavailable -> ReceiptRecheckStatus.CHECKED
                    completed -> ReceiptRecheckStatus.PARTIAL
                    else -> ReceiptRecheckStatus.UNAVAILABLE
                })
            }
        }
    }

    private fun clearReceiptRecheck() {
        receiptRecheckJob?.cancel()
        receiptRecheckJob = null
        receiptRecheck = null
    }
    fun dismissError() { error = null }

    fun verifyCell(hash: String, index: String) = perform {
        val ledgers = integration ?: error("Import a network profile")
        val position = index.toLongOrNull() ?: error("Enter an output index")
        proof = null
        proof = withContext(Dispatchers.IO) { ledgers.proveCell(hash.trim(), position) }
    }

    fun verifyMessage(id: String, inbound: Boolean) = perform {
        val ledgers = integration ?: error("Import a network profile")
        messageProof = null
        messageProof = withContext(Dispatchers.IO) { ledgers.proveMessage(id.trim(), inbound) }
    }

    fun verifyDelivery(id: String, hash: String) = perform {
        val ledgers = integration ?: error("Import a network profile")
        val receipt = receipt(id) ?: error("Receipt is unavailable on this network")
        val verified = withContext(Dispatchers.IO) { ledgers.verifyCkbDelivery(receipt, hash.trim().lowercase()) }
        if (integration === ledgers) save(verified)
    }

    fun start() {
        foreground = true
        inactivity?.cancel()
        restartRefresh()
        restartPeerPolling()
        restartTransferPolling()
    }

    fun background() {
        foreground = false
        refreshJob?.cancel()
        peerRefreshJob?.cancel()
        transferRefreshJob?.cancel()
        inactivity?.cancel()
        inactivity = viewModelScope.launch {
            delay(45_000)
            snapshotFlow { busy }.first { !it }
            if (!foreground) lock()
        }
    }

    fun lock() {
        refreshJob?.cancel()
        peerRefreshJob?.cancel()
        transferRefreshJob?.cancel()
        peerDevices?.close()
        peerDevices = null
        peerStoreError = null
        secret?.fill(0)
        secret = null
        recovery = null
        enrollment = null
        resetBackup()
        resetTransferReview()
        passwordChanged = false
        account = null
        integration = null
        watchSession = null
        showcase = AssetShowcase()
        showcaseIssue = null
        paymentDrafts = emptyMap()
        paymentDraftLoadFailed = false
        paymentDraftStorageIssue = false
        collectibleEdits = emptyMap()
        collectibleEditsLoadFailed = false
        collectibleEditStorageIssue = false
        appBook = AppBook()
        appStoreError = null
        recoveryChanges = null
        networkCheck = null
        clearLedgerState()
        unlocked = false
        error = null
    }

    private fun restartPeerPolling() {
        peerRefreshJob?.cancel()
        val hub = peerDevices ?: return
        if (!foreground) return
        peerRefreshJob = viewModelScope.launch {
            while (foreground && peerDevices === hub) {
                try {
                    hub.poll()
                    syncPeerInbox(hub)
                    syncBrowserInbox(hub)
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { hub.showError(failure.message) }
                delay(2000)
            }
        }
    }

    private fun restartTransferPolling() {
        transferRefreshJob?.cancel()
        val hub = transfers ?: return
        if (!foreground || !unlocked) return
        transferRefreshJob = viewModelScope.launch {
            while (foreground && unlocked && transfers === hub) {
                hub.poll()
                delay(2000)
            }
        }
    }

    private fun restartRefresh() {
        refreshJob?.cancel()
        if (watchSession != null) return
        val ledgers = integration ?: return
        if (!foreground) return
        val wallet = files
        refreshJob = viewModelScope.launch {
            launch { watchCkbIndex(ledgers) }
            launch {
                refreshCkbState(snapshotFlow { ckbIndex }.filterNotNull(), ckbBalanceIndex, 1250,
                    load = { at -> withContext(Dispatchers.IO) { ledgers.ckbBalance(at) } },
                    update = { at, balance ->
                        if (integration === ledgers && ckbIndex == at) publishCkbBalance(at, balance)
                    },
                    reportFailure = { ckbBalanceStatus = it.message?.take(110) })
            }
            launch { watchStemHeight(ledgers) }
            launch {
                refreshStemState(snapshotFlow { stemHead }.filterNotNull(), stemBalance?.height, 1250,
                    load = { withContext(Dispatchers.IO) { ledgers.stemBalance() } },
                    heightOf = Balance::height,
                    update = {
                        if (integration === ledgers) publishStemBalance(it)
                    },
                    reportFailure = { stemBalanceStatus = it.message?.take(110) })
            }
            launch { observeReceipts(wallet, ledgers, ReceiptChain.CKB, ckbReceiptWake, 2500) }
            launch { observeReceipts(wallet, ledgers, ReceiptChain.STEM, stemReceiptWake, 1250) }
            launch { recoverPayoutReference(wallet, ledgers) }
        }
    }

    private suspend fun recoverPayoutReference(wallet: WalletFiles, ledgers: Ledgers) {
        snapshotFlow {
            selectedReceipt?.let(::receipt)?.takeIf { it.settled && it.needsVaultPayoutReference }?.let { it to ckbIndex }
        }.conflate().collect { selection ->
            val entry = selection?.first ?: return@collect
            try {
                val observed = withContext(Dispatchers.IO) { ledgers.verifyVaultPayout(entry) }
                if (integration === ledgers && observed != entry) receiptObservations.send(ReceiptObservation(wallet, observed))
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                // A new CKB tip or opening the receipt again retries the lookup.
            }
        }
    }

    private suspend fun observeReceipts(wallet: WalletFiles, ledgers: Ledgers, chain: ReceiptChain, wake: Channel<Unit>, interval: Long) {
        while (foreground && integration === ledgers) {
            val active = activeReceipts().filter { it.nextCheck(chain) != null }
            val attempted = mutableSetOf<String>()
            // All receipts checked in this pass can share the same confirmed CKB checkpoint proof.
            val checkpoint by lazy(LazyThreadSafetyMode.NONE) { runCatching { ledgers.confirmedCheckpointHeight() } }
            var catchingUp = false
            for (entry in active) {
                val current = receipt(entry.id) ?: continue
                val probe = current.nextCheck(chain) ?: continue
                val tip = stemHead
                try {
                    val observed = withContext(Dispatchers.IO) {
                        if (probe == ReceiptCheck.STEM_EXECUTION && tip != null) {
                            catchingUp = ledgers.prefetchStemExecutions(current, active, tip, attempted) || catchingUp
                        }
                        ledgers.observe(current, probe, tip) { checkpoint.getOrThrow() }
                    }
                    if (integration === ledgers && observed != current) receiptObservations.send(ReceiptObservation(wallet, observed))
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    // Each observation is retried independently on the next pass.
                }
            }
            val wait = when {
                active.isEmpty() -> 5000L
                catchingUp -> 150L
                else -> interval
            }
            withTimeoutOrNull(wait) { wake.receive() }
        }
    }

    private suspend fun watchCkbIndex(ledgers: Ledgers) {
        while (foreground && integration === ledgers) {
            try {
                val at = withContext(Dispatchers.IO) { ledgers.ckbIndexTip() }
                check(ckbBalanceIndex?.let { at.height >= it.height } != false) { NODE_CATCHING_UP }
                if (at != ckbIndex) {
                    ckbIndex = at
                    ckbReceiptWake.trySend(Unit)
                }
                ckbWatchStatus = null
                ckbLightProgress = null
            } catch (failure: CancellationException) {
                throw failure
            } catch (progress: CkbLightSyncing) {
                if (integration === ledgers) {
                    ckbLightProgress = progress.processed to progress.tip
                    ckbWatchStatus = null
                }
            } catch (failure: Exception) {
                ckbLightProgress = null
                ckbWatchStatus = failure.message?.take(110)
            }
            delay(5500)
        }
    }

    private suspend fun watchStemHeight(ledgers: Ledgers) {
        var watched: Long? = null
        var retryWatchAt = 0L
        while (foreground && integration === ledgers) {
            try {
                val now = android.os.SystemClock.elapsedRealtime()
                val previous = watched
                val canWatch = previous != null && now >= retryWatchAt
                val height = if (canWatch) {
                    try {
                        withContext(Dispatchers.IO) { ledgers.waitStemHeight(checkNotNull(previous)) }
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (_: Exception) {
                        retryWatchAt = android.os.SystemClock.elapsedRealtime() + 30_000
                        withContext(Dispatchers.IO) { ledgers.stemHeight() }
                    }
                } else {
                    withContext(Dispatchers.IO) { ledgers.stemHeight() }
                }
                check(stemHead?.let { height >= it } != false) { NODE_CATCHING_UP }
                stemWatchStatus = null
                if (height != previous) {
                    watched = height
                    stemHead = height
                    stemReceiptWake.trySend(Unit)
                }
                if (height == previous || height != watched || (previous != null && now < retryWatchAt)) delay(1250)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                stemWatchStatus = failure.message?.take(110)
                delay(1250)
            }
        }
    }

    override fun onCleared() {
        secret?.fill(0)
        backupToSave?.bytes?.fill(0)
        transfers?.close()
        driveUpload?.bytes?.fill(0)
        driveDownload?.fill(0)
    }
}
