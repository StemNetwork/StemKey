package org.stem.wallet

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal data class WalletSlot(val id: String, val name: String, val defaultNumber: Int? = null)
internal data class WalletLocation(val directory: File, val id: String?)

internal data class WalletLibrary(val active: String?, val wallets: List<WalletSlot>, val pendingRemoval: String? = null) {
    val current get() = wallets.firstOrNull { it.id == active }
    val canAdd get() = wallets.size < LIMIT

    fun encode() = JSONObject().put("version", 1).put("active", active ?: JSONObject.NULL)
        .put("pending_removal", pendingRemoval ?: JSONObject.NULL)
        .put("wallets", JSONArray(wallets.map { JSONObject().put("id", it.id).put("name", it.name).put("default_number", it.defaultNumber) }))

    companion object {
        const val LEGACY = "legacy"
        private const val LIMIT = 16
        private val uuid = Regex("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")

        fun validId(id: String) = id == LEGACY || uuid.matches(id)

        fun label(name: String): String = name.trim().also {
            require(it.isNotEmpty() && it.codePointCount(0, it.length) <= 32 &&
                it.none { char -> char.isISOControl() || Character.getType(char) == Character.FORMAT.toInt() }) {
                "Use a wallet name of 1–32 visible characters"
            }
        }

        fun read(json: JSONObject): WalletLibrary {
            require(json.getInt("version") == 1) { "Unsupported wallet library" }
            val wallets = json.getJSONArray("wallets").objects().map {
                val name = label(it.getString("name"))
                val number = if (it.isNull("default_number")) null else it.getInt("default_number").also { n ->
                    require(n in 1..LIMIT && name == "Wallet $n") { "Invalid default wallet name" }
                }
                WalletSlot(it.getString("id"), name, number)
            }
            val active = if (json.isNull("active")) null else json.getString("active")
            val pending = if (json.isNull("pending_removal")) null else json.getString("pending_removal")
            val ids = wallets.map(WalletSlot::id).toSet()
            check(wallets.size <= LIMIT && ids.size == wallets.size && ids.all(::validId) &&
                (if (wallets.isEmpty()) active == null else active in ids) &&
                (pending == null || (validId(pending) && pending !in ids))) { "Wallet library is damaged" }
            return WalletLibrary(active, wallets, pending)
        }
    }
}

internal data class LocalWallet(
    val library: WalletLibrary,
    val files: WalletFiles,
    val profile: JSONObject?,
    val accounts: WalletAccounts,
    val contacts: List<SavedRecipient>,
    val watchedAccounts: List<WatchAccount>,
    val receipts: List<Receipt>,
)

internal class WalletLibraryStore(context: Context) {
    private val root = context.noBackupFilesDir
    private val slots = File(root, "wallets-v1")
    private val catalog = AtomicFile(File(root, "wallet-library-v1"))

    fun activeLocation(): WalletLocation = synchronized(monitor) { location(readLibrary().active) }

    fun load(): LocalWallet = synchronized(monitor) { loadWallet(cleanup(readLibrary())) }

    fun create(expected: String?, phrase: ByteArray, password: String, name: String?, contents: BackupContents?,
        transferReceipt: TransferReceipt? = null, recoveryCopy: BackupCopy? = null): LocalWallet = synchronized(monitor) {
        val before = checkedLibrary(expected)
        check(before.canAdd) { "You can save up to 16 wallets on this device" }
        val number = if (name == null) generateSequence(1) { it + 1 }.first { n -> before.wallets.none { it.name == "Wallet $n" } } else null
        val entry = WalletSlot(UUID.randomUUID().toString(), WalletLibrary.label(name ?: "Wallet $number"), number)
        val location = location(entry.id)
        check(location.directory.mkdirs()) { "Couldn't create the wallet directory" }
        val after = before.copy(active = entry.id, wallets = before.wallets + entry)
        val wallet = try {
            val files = WalletFiles(location)
            if (contents == null) files.create(phrase, password) else files.restore(phrase, password, contents, transferReceipt, recoveryCopy)
            loadWallet(after)
        } catch (failure: Exception) {
            location.directory.deleteRecursively()
            throw failure
        }
        commit(after)
        wallet
    }

    fun select(expected: String?, id: String): LocalWallet = synchronized(monitor) {
        val before = checkedLibrary(expected)
        require(before.wallets.any { it.id == id }) { "Wallet is unavailable" }
        val after = before.copy(active = id)
        val wallet = loadWallet(after)
        if (after != before) commit(after)
        wallet
    }

    fun rename(expected: String?, name: String): WalletLibrary = synchronized(monitor) {
        val before = checkedLibrary(expected)
        val current = before.current ?: error("Choose a wallet first")
        val renamed = current.copy(name = WalletLibrary.label(name), defaultNumber = null)
        val after = before.copy(wallets = before.wallets.map { if (it.id == current.id) renamed else it })
        if (after != before) commit(after)
        after
    }

    fun remove(expected: String?, password: String): LocalWallet = synchronized(monitor) {
        val before = checkedLibrary(expected)
        val current = before.current ?: error("Choose a wallet first")
        check(before.pendingRemoval == null) { "Couldn't finish removing the previous wallet. Try again." }
        WalletFiles(location(current.id)).unlock(password).fill(0)
        val remaining = before.wallets.filter { it.id != current.id }
        val after = WalletLibrary(remaining.firstOrNull()?.id, remaining, current.id)
        val wallet = loadWallet(after)
        commit(after)
        wallet.copy(library = cleanup(after))
    }

    private fun location(id: String?): WalletLocation {
        if (id == null || id == WalletLibrary.LEGACY) return WalletLocation(root, id)
        require(WalletLibrary.validId(id)) { "Invalid wallet ID" }
        return WalletLocation(File(slots, id), id)
    }

    private fun readLibrary(): WalletLibrary {
        val encoded = readWalletFile(catalog)
        if (encoded != null) return WalletLibrary.read(JSONObject(encoded.toString(Charsets.UTF_8)))
        if (WalletFiles(root).exists()) return WalletLibrary(WalletLibrary.LEGACY, listOf(WalletSlot(WalletLibrary.LEGACY, "Wallet 1", 1)))
        return WalletLibrary(null, emptyList())
    }

    private fun checkedLibrary(expected: String?): WalletLibrary = cleanup(readLibrary()).also {
        check(it.active == expected) { "The selected wallet changed. Open the wallet list again." }
    }

    private fun loadWallet(library: WalletLibrary): LocalWallet {
        val files = WalletFiles(location(library.active))
        if (library.active == null) return LocalWallet(library, files, null, WalletAccounts.initial, emptyList(), emptyList(), emptyList())
        check(files.exists()) { "The selected wallet file is missing" }
        return LocalWallet(library, files, files.profile(), files.accounts(), files.contacts(), files.watchedAccounts(), files.receipts())
    }

    private fun commit(library: WalletLibrary) {
        writeWalletFile(catalog, library.encode().toString().toByteArray(Charsets.UTF_8))
        check(readLibrary() == library) { "Couldn't save the wallet library" }
    }

    // Unpublish before deleting so an interrupted removal cannot reopen a partially erased wallet.
    private fun cleanup(library: WalletLibrary): WalletLibrary {
        val id = library.pendingRemoval ?: return library
        val target = location(id)
        val files = WalletFiles(target)
        val removed = if (id == WalletLibrary.LEGACY) files.erase() else {
            files.clearBiometric()
            target.directory.deleteRecursively()
        }
        if (!removed) return library
        val clean = library.copy(pendingRemoval = null)
        return try {
            commit(clean)
            clean
        } catch (_: Exception) { library }
    }

    private companion object { val monitor = Any() }
}
