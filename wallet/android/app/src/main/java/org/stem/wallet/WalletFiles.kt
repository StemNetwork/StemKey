package org.stem.wallet

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

internal enum class PasswordChangeOutcome { UPDATED, INTERRUPTED }

internal class WalletFiles(location: WalletLocation) {
    constructor(directory: File) : this(WalletLocation(directory, null))
    constructor(context: Context) : this(WalletLibraryStore(context).activeLocation())
    private val directory = location.directory
    private val domain = if (location.id == null || location.id == WalletLibrary.LEGACY) legacyDomain
        else legacyDomain + "\u0000${location.id}".toByteArray(Charsets.US_ASCII)
    private val vault = AtomicFile(File(directory, "wallet-v1"))
    private val passwordChange = AtomicFile(File(directory, "wallet-password-change-v1"))
    private val biometric = AtomicFile(File(directory, "wallet-biometric-v1"))
    private val passkey = AtomicFile(File(directory, "wallet-passkey-v1"))
    private val biometricPrefix = "STEM Wallet biometric/" + WalletBackup.digest(domain) + "/"
    private val accounts = AtomicFile(File(directory, "wallet-accounts-v1"))
    private val contacts = AtomicFile(File(directory, "wallet-contacts-v1"))
    private val paymentDrafts = AtomicFile(File(directory, "wallet-payment-drafts-v1"))
    private val draftDomain = domain + "\u0000payment-drafts-v1".toByteArray(Charsets.US_ASCII)
    private val collectibleEdits = AtomicFile(File(directory, "wallet-collectible-edits-v1"))
    private val collectibleEditDomain = domain + "\u0000collectible-edits-v1".toByteArray(Charsets.US_ASCII)
    private val watched = AtomicFile(File(directory, "wallet-watched-v1"))
    private val spaces = AtomicFile(File(directory, "wallet-spaces-v1"))
    private val showcase = AtomicFile(File(directory, "wallet-showcase-v1"))
    private val devices = AtomicFile(File(directory, "wallet-devices-v1"))
    private val deviceDomain = domain + "\u0000device-connections-v1".toByteArray(Charsets.US_ASCII)
    private val transfers = AtomicFile(File(directory, "wallet-transfers-v1"))
    private val transferDomain = domain + "\u0000device-transfers-v1".toByteArray(Charsets.US_ASCII)
    private val legacyApps = AtomicFile(File(directory, "wallet-apps-v1"))
    private val apps = AtomicFile(File(directory, "wallet-apps-sealed-v1"))
    private val appDomain = domain + byteArrayOf(0) + appHeader
    private val network = AtomicFile(File(directory, "network-v1"))
    private val recoveryCopy = AtomicFile(File(directory, "wallet-recovery-copy-v1"))
    private val restoreMarker = AtomicFile(File(directory, "wallet-restore-staged-v1"))
    private val activity = AtomicFile(File(directory, "activity-v1"))
    private val signedActivity = File(directory, "activity-signed-v1")

    init { recoverInterruptedRestore() }

    fun exists() = vault.baseFile.exists() || File(directory, "wallet-v1.bak").exists()

    fun create(phrase: ByteArray, password: String) {
        require(!exists()) { "This wallet already exists" }
        writeWalletFile(vault, WalletEncryption.seal(phrase, password, domain))
    }

    fun changePassword(current: String, replacement: String) {
        val original = readVault()
        val phrase = openVault(original, current)
        try {
            val updated = WalletEncryption.seal(phrase, replacement, domain)
            val record = JSONObject().put("before", WalletBackup.digest(original))
                .put("after", WalletBackup.digest(updated)).toString().toByteArray()
            synchronized(vaultFileLock) {
                check(readVault().contentEquals(original)) { "Wallet changed during password update" }
                writeWalletFile(passwordChange, record)
                check(readWalletFile(passwordChange)?.contentEquals(record) == true) { "Couldn't save the password change" }
                writeWalletFile(vault, updated)
                check(readVault().contentEquals(updated)) { "Couldn't save the password change" }
                clearBiometric()
                clearPasskey()
            }
        } finally {
            phrase.fill(0)
        }
    }

    fun passwordChangeOutcome(): PasswordChangeOutcome? = synchronized(vaultFileLock) {
        runCatching {
            val record = readWalletFile(passwordChange) ?: return@runCatching null
            if (record.size > 256) return@runCatching null
            val digests = JSONObject(record.toString(Charsets.UTF_8))
            when (vaultFingerprint()) {
                digests.getString("after") -> PasswordChangeOutcome.UPDATED
                digests.getString("before") -> PasswordChangeOutcome.INTERRUPTED
                else -> null
            }
        }.getOrNull()
    }

    fun acknowledgePasswordChange() = synchronized(vaultFileLock) { passwordChange.delete() }

    fun restore(phrase: ByteArray, password: String, contents: BackupContents, transferReceipt: TransferReceipt? = null,
        copy: BackupCopy? = null) {
        require(!exists()) { "This wallet already exists" }
        val encrypted = WalletEncryption.seal(phrase, password, domain)
        writeWalletFile(restoreMarker, byteArrayOf(1))
        check(restoreMarker.baseFile.exists()) { "Couldn't start restoring the wallet" }
        try {
            accounts(contents.accounts)
            contacts(contents.contacts)
            watchedAccounts(contents.watchedAccounts)
            val book = SpaceBook(contents.spaces, councilResults = contents.councilResults, communities = contents.communities)
            spaces(book)
            showcase(contents.showcase)
            val appBook = contents.appHistory.restore()
            if (!contents.appHistory.isEmpty) apps(appBook)
            if (transferReceipt != null) transfers(TransferBook(receipts = listOf(transferReceipt)))
            if (copy != null) saveRecoveryCopy(copy)
            val savedProfile = contents.profile
            if (savedProfile == null) network.delete() else profile(savedProfile)
            check(accounts() == contents.accounts && contacts() == contents.contacts && watchedAccounts() == contents.watchedAccounts &&
                spaces() == book && showcase() == contents.showcase && profile()?.toString() == savedProfile?.toString() && apps() == appBook) {
                "Couldn't save the wallet settings"
            }
            // The vault commits last. Before it exists, the staged preferences can be discarded.
            writeWalletFile(vault, encrypted)
            check(exists()) { "Couldn't save the restored wallet" }
        } finally {
            recoverInterruptedRestore()
        }
    }

    private fun recoverInterruptedRestore() {
        if (!restoreMarker.baseFile.exists()) return
        if (!exists()) {
            vault.delete()
            passwordChange.delete()
            accounts.delete()
            contacts.delete()
            watched.delete()
            spaces.delete()
            showcase.delete()
            apps.delete()
            legacyApps.delete()
            transfers.delete()
            network.delete()
            recoveryCopy.delete()
        }
        restoreMarker.delete()
    }

    private fun readVault(): ByteArray = synchronized(vaultFileLock) {
        readWalletFile(vault) ?: error("Wallet is missing")
    }

    private fun openVault(bytes: ByteArray, password: String): ByteArray {
        require(bytes.size in 45..512) { "Wallet file is damaged" }
        return WalletEncryption.open(bytes, password, domain, WRONG_WALLET_PASSWORD)
    }

    fun unlock(password: String): ByteArray = openVault(readVault(), password)

    fun vaultFingerprint(): String = WalletBackup.digest(readVault())

    fun passkeyScope(fingerprint: String): ByteArray =
        domain + "\u0000passkey-v1\u0000$fingerprint".toByteArray(Charsets.US_ASCII)

    fun passkey(): LocalPasskey? = runCatching {
        val bytes = readWalletFile(passkey) ?: return@runCatching null
        require(bytes.size <= 4096)
        LocalPasskey.read(JSONObject(bytes.toString(Charsets.UTF_8))).takeIf {
            exists() && it.vault == vaultFingerprint() && it.binding.rp == BuildConfig.WALLET_PASSKEY_RP_ID
        }
    }.getOrNull()

    fun savePasskey(record: LocalPasskey) {
        check(record.vault == vaultFingerprint() && record.binding.rp == BuildConfig.WALLET_PASSKEY_RP_ID) {
            "Wallet changed during passkey setup."
        }
        writeWalletFile(passkey, record.encode().toString().toByteArray(Charsets.UTF_8))
        check(passkey() == record) { "Couldn't save the passkey for this wallet." }
    }

    fun clearPasskey() { passkey.delete() }

    fun biometricAlias(): String = biometricPrefix + java.util.UUID.randomUUID()

    fun biometricDomain(fingerprint: String): ByteArray =
        domain + "\u0000biometric-v1\u0000$fingerprint".toByteArray(Charsets.US_ASCII)

    private fun storedBiometric(): BiometricRecord? = runCatching {
        val bytes = readWalletFile(biometric) ?: return@runCatching null
        require(bytes.size <= 2048)
        BiometricRecord.read(JSONObject(bytes.toString(Charsets.UTF_8))).takeIf { it.alias.startsWith(biometricPrefix) }
    }.getOrNull()

    fun biometric(): BiometricRecord? = storedBiometric()?.takeIf { exists() && it.vault == vaultFingerprint() }

    fun saveBiometric(value: BiometricRecord) {
        check(value.alias.startsWith(biometricPrefix) && value.vault == vaultFingerprint()) { "Wallet changed during biometric setup." }
        val previous = storedBiometric()
        writeWalletFile(biometric, value.encode().toString().toByteArray(Charsets.UTF_8))
        if (previous != null && previous.alias != value.alias) runCatching { BiometricWallet.delete(previous.alias) }
    }

    fun clearBiometric() {
        val record = storedBiometric()
        biometric.delete()
        if (record != null) runCatching { BiometricWallet.delete(record.alias) }
    }

    fun profile(): JSONObject? = readWalletFile(network)?.let { JSONObject(it.toString(Charsets.UTF_8)) }
    fun profile(value: JSONObject) = writeWalletFile(network, value.toString().toByteArray())
    fun recoveryCopy(): BackupCopy? = runCatching {
        val bytes = readWalletFile(recoveryCopy) ?: return@runCatching null
        require(bytes.size <= 2048)
        BackupCopy.read(JSONObject(bytes.toString(Charsets.UTF_8)))
    }.getOrNull()

    fun saveRecoveryCopy(copy: BackupCopy) {
        writeWalletFile(recoveryCopy, copy.encode().toString().toByteArray(Charsets.UTF_8))
        check(recoveryCopy() == copy) { "Couldn't record the recovery copy" }
    }
    fun accounts(): WalletAccounts = readWalletFile(accounts)?.let { WalletAccounts.read(JSONObject(it.toString(Charsets.UTF_8))) }
        ?: WalletAccounts.initial
    fun accounts(value: WalletAccounts) = writeWalletFile(accounts, value.encode().toString().toByteArray(Charsets.UTF_8))
    fun contacts(): List<SavedRecipient> = readWalletFile(contacts)?.let { SavedRecipient.read(JSONArray(it.toString(Charsets.UTF_8))) }.orEmpty()
    fun contacts(value: List<SavedRecipient>) = writeWalletFile(contacts, JSONArray(value.map { it.encode() }).toString().toByteArray(Charsets.UTF_8))
    private fun <K, V> readDrafts(file: AtomicFile, scope: ByteArray, read: (JSONObject) -> Pair<K, V>): Map<K, V> = readWalletFile(file)?.let { data ->
        val plain = draftStorage.open(data, scope)
        try { JSONArray(plain.toString(Charsets.UTF_8)).objects().associate(read) }
        finally { plain.fill(0) }
    }.orEmpty()

    private fun writeDrafts(file: AtomicFile, scope: ByteArray, records: List<JSONObject>) {
        val plain = JSONArray(records).toString().toByteArray(Charsets.UTF_8)
        try {
            val sealed = draftStorage.seal(plain, scope)
            writeWalletFile(file, sealed)
            check(readWalletFile(file)?.contentEquals(sealed) == true) { "Couldn't save wallet drafts" }
        } finally { plain.fill(0) }
    }

    fun paymentDrafts(): Map<PaymentDraftScope, SavedPaymentDraft> = readDrafts(paymentDrafts, draftDomain, SavedPaymentDraft::read)

    fun paymentDrafts(value: Map<PaymentDraftScope, SavedPaymentDraft>) =
        writeDrafts(paymentDrafts, draftDomain, value.map { (scope, draft) -> draft.encode(scope) })

    fun collectibleEdits(): Map<CollectibleEditScope, CollectibleEditDraft> = readDrafts(collectibleEdits, collectibleEditDomain, CollectibleEditDraft::read)

    fun collectibleEdits(value: Map<CollectibleEditScope, CollectibleEditDraft>) =
        writeDrafts(collectibleEdits, collectibleEditDomain, value.map { (scope, draft) -> draft.encode(scope) })
    fun watchedAccounts(): List<WatchAccount> = readWalletFile(watched)?.let {
        WatchAccount.read(JSONArray(it.toString(Charsets.UTF_8)))
    }.orEmpty()
    fun watchedAccounts(value: List<WatchAccount>) = writeWalletFile(watched, JSONArray(value.map(WatchAccount::encode)).toString().toByteArray(Charsets.UTF_8))
    fun showcase(): AssetShowcase = readWalletFile(showcase)?.let { bytes ->
        require(bytes.size <= AssetShowcase.MAX_STORAGE_BYTES) { "Asset showcase is too large." }
        AssetShowcase.read(JSONObject(bytes.toString(Charsets.UTF_8)))
    } ?: AssetShowcase()

    fun showcase(value: AssetShowcase) {
        val bytes = value.encode().toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= AssetShowcase.MAX_STORAGE_BYTES) { "Asset showcase is too large." }
        writeWalletFile(showcase, bytes)
    }
    fun spaces(): SpaceBook = readWalletFile(spaces)?.let { SpaceBook.read(JSONObject(it.toString(Charsets.UTF_8))) } ?: SpaceBook()
    fun spaces(value: SpaceBook) {
        val bytes = value.encode().toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 8 * MAX_SPACE_FILE_BYTES) { "Remove a saved proposal to free up space" }
        writeWalletFile(spaces, bytes)
    }
    fun apps(): AppBook = synchronized(appStorage) {
        val encrypted = readWalletFile(apps)
        if (encrypted != null) {
            require(encrypted.size <= appHeader.size + MAX_APP_JOURNAL_BYTES + DeviceStorage.OVERHEAD &&
                encrypted.size > appHeader.size && appHeader.indices.all { encrypted[it] == appHeader[it] }) { APP_STORE_UNAVAILABLE }
            val plain = appStorage.open(encrypted.copyOfRange(appHeader.size, encrypted.size), appDomain)
            try {
                AppBook.read(JSONObject(plain.toString(Charsets.UTF_8))).also { legacyApps.delete() }
            } finally { plain.fill(0) }
        } else {
            check(!apps.baseFile.exists()) { APP_STORE_UNAVAILABLE }
            val plain = readWalletFile(legacyApps) ?: return@synchronized AppBook()
            try {
                require(plain.size in 1..MAX_APP_JOURNAL_BYTES) { APP_STORE_UNAVAILABLE }
                AppBook.read(JSONObject(plain.toString(Charsets.UTF_8))).also { saveApps(plain) }
            } finally { plain.fill(0) }
        }
    }

    fun apps(value: AppBook) = synchronized(appStorage) {
        val bytes = value.encode().toString().toByteArray(Charsets.UTF_8)
        try {
            require(bytes.size <= MAX_APP_JOURNAL_BYTES) { "Remove older app requests to free up space" }
            saveApps(bytes)
        } finally { bytes.fill(0) }
    }

    private fun saveApps(bytes: ByteArray) {
        val encrypted = appHeader + appStorage.seal(bytes, appDomain)
        writeWalletFile(apps, encrypted)
        check(readWalletFile(apps)?.contentEquals(encrypted) == true) { "Couldn't save app requests and connections." }
        legacyApps.delete()
    }

    fun peers(): PeerBook = readWalletFile(devices)?.let { data ->
        val plain = peerStorage.open(data, deviceDomain)
        try { PeerBook.read(JSONObject(plain.toString(Charsets.UTF_8))) }
        finally { plain.fill(0) }
    } ?: PeerBook()

    fun peers(value: PeerBook) {
        val plain = value.encode().toString().toByteArray(Charsets.UTF_8)
        try {
            require(plain.size + DeviceStorage.OVERHEAD <= MAX_PEER_BOOK_BYTES) { "Wait for older device requests to finish." }
            writeWalletFile(devices, peerStorage.seal(plain, deviceDomain))
        } finally { plain.fill(0) }
    }
    fun transfers(): TransferBook = readWalletFile(transfers)?.let { data ->
        val plain = peerStorage.open(data, transferDomain)
        try { TransferBook.read(JSONObject(plain.toString(Charsets.UTF_8))) }
        finally { plain.fill(0) }
    } ?: TransferBook()

    fun transfers(value: TransferBook) {
        if (value == TransferBook()) {
            transfers.delete()
            return
        }
        val plain = value.encode().toString().toByteArray(Charsets.UTF_8)
        try {
            require(plain.size < 6 * MAX_SPACE_FILE_BYTES) { "Too many saved device transfers." }
            writeWalletFile(transfers, peerStorage.seal(plain, transferDomain))
        } finally { plain.fill(0) }
    }
    private fun signedFile(receipt: Receipt): AtomicFile {
        val key = MessageDigest.getInstance("SHA-256")
            .digest("${receipt.network}\u0000${receipt.id}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return AtomicFile(File(signedActivity, key))
    }

    fun receipts(): List<Receipt> = readWalletFile(activity)?.let {
        JSONArray(it.toString(Charsets.UTF_8)).objects().map(Receipt::read).map { receipt ->
            when {
                !receipt.reservesInputs -> receipt.withoutRetryData()
                receipt.transaction.isNotEmpty() -> receipt
                else -> receipt.copy(transaction = readWalletFile(signedFile(receipt))?.toString(Charsets.UTF_8).orEmpty())
            }
        }
    }.orEmpty()

    fun receipts(value: List<Receipt>) {
        val pending = value.filter { it.reservesInputs }
        val signed = pending.map { receipt ->
            val file = signedFile(receipt)
            if (receipt.transaction.isNotEmpty() && !file.baseFile.exists()) {
                writeWalletFile(file, receipt.transaction.toByteArray(Charsets.UTF_8))
            }
            file.baseFile.name
        }.toSet()
        val metadata = value.map { it.copy(transaction = "").encode() }
        writeWalletFile(activity, JSONArray(metadata).toString().toByteArray())
        signedActivity.listFiles()?.forEach { file ->
            val name = file.name.removeSuffix(".new").removeSuffix(".bak")
            if (name !in signed) file.delete()
        }
    }

    fun erase(): Boolean {
        clearBiometric()
        val files = listOf(vault, passwordChange, biometric, passkey, accounts, contacts, paymentDrafts, collectibleEdits, watched, spaces, showcase, devices, transfers, legacyApps, apps,
            network, recoveryCopy, restoreMarker, activity)
        for (file in files) file.delete()
        return signedActivity.deleteRecursively() && files.none { file ->
            listOf("", ".new", ".bak").any { suffix -> File(file.baseFile.path + suffix).exists() }
        }
    }

    private companion object {
        val vaultFileLock = Any()
        val legacyDomain = "STEM Wallet Android vault v1".toByteArray(Charsets.US_ASCII)
        val appHeader = "STEM-WALLET-APPS-1\n".toByteArray(Charsets.US_ASCII)
        val appStorage = DeviceStorage("STEM Wallet app requests v1", APP_STORE_UNAVAILABLE, MAX_APP_JOURNAL_BYTES + DeviceStorage.OVERHEAD)
        val peerStorage = DeviceStorage("STEM Wallet device connections v1", "Saved device connections could not be opened.", MAX_PEER_BOOK_BYTES)
        val draftStorage = DeviceStorage("STEM Wallet payment drafts v1", "Saved payment drafts are unavailable.", 4 * 1024 * 1024)
    }
}

internal fun readWalletFile(file: AtomicFile): ByteArray? = try {
    file.readFully()
} catch (_: FileNotFoundException) {
    null
}

internal fun writeWalletFile(file: AtomicFile, bytes: ByteArray) {
    val output = file.startWrite()
    try {
        output.write(bytes)
        file.finishWrite(output)
    } catch (failure: Exception) {
        file.failWrite(output)
        throw failure
    }
}

internal object NativeWallet {
    init { System.loadLibrary("stem_wallet_android") }
    private external fun call(operation: String, request: String, secret: ByteArray): String

    fun run(operation: String, body: JSONObject = JSONObject(), secret: ByteArray = byteArrayOf()): Any {
        val response = JSONObject(call(operation, body.toString(), secret))
        if (response.has("error")) error(response.getString("error"))
        return response.get("result")
    }

    fun json(operation: String, body: JSONObject, secret: ByteArray = byteArrayOf()) =
        run(operation, body, secret) as JSONObject
}

internal fun JSONArray.objects() = List(length()) { getJSONObject(it) }
internal fun List<JSONObject>.asJson() = JSONArray(this)
internal fun outPoint(hash: String, index: Long = 0) =
    JSONObject().put("tx_hash", hash).put("index", "0x" + index.toString(16))

internal fun JSONObject.outPointBytes() =
    getString("tx_hash") + leHex(getString("index").removePrefix("0x").toLong(16), 4)

internal fun leHex(value: Long, bytes: Int) = (0 until bytes).joinToString("") {
    ((value ushr (it * 8)) and 255).toString(16).padStart(2, '0')
}

internal fun hexLong(value: String) = value.removePrefix("0x").toLong(16)
