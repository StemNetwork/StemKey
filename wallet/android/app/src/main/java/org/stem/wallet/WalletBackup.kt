package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant

internal data class BackupContents(val accounts: WalletAccounts, val contacts: List<SavedRecipient>, val profile: JSONObject?,
    val watchedAccounts: List<WatchAccount> = emptyList(), val spaces: List<SharedSpace> = emptyList(),
    val showcase: AssetShowcase = AssetShowcase(), val councilResults: List<CouncilResult> = emptyList(),
    val communities: List<GovernanceCommunity> = emptyList(), val appHistory: AppRecovery = AppRecovery())

internal data class BackupReview(
    val selectedAccount: WalletAccount,
    val accounts: Int,
    val recipients: Int,
    val network: String?,
    val savedAt: Instant,
    val fileDigest: String,
    val changedSections: List<BackupSection> = emptyList(),
    val watchedAccounts: Int = 0,
    val spaces: Int = 0,
    val pinnedAssets: Int = 0,
    val localCovers: Int = 0,
    val contractRequests: Int = 0,
    val websiteResults: Int = 0,
)

internal object WalletBackup {
    private const val LEGACY_MAX_BYTES = 512 * 1024
    const val MAX_BYTES = LEGACY_MAX_BYTES + MAX_APP_JOURNAL_BYTES
    const val MAX_PHRASE_BYTES = 512 - WalletEncryption.OVERHEAD
    private val legacyHeader = "STEM-WALLET-BACKUP-1\n".toByteArray(Charsets.US_ASCII)
    private val currentHeader = "STEM-WALLET-BACKUP-2\n".toByteArray(Charsets.US_ASCII)
    private val scopePattern = Regex("0x[0-9a-fA-F]{64}/0x[0-9a-fA-F]{64}")
    private val addressPattern = Regex("[a-z0-9]{1,1024}")

    fun encode(phrase: ByteArray, contents: BackupContents, password: String, savedAt: Instant = Instant.now()): ByteArray =
        encodePayload(phrase, contents, savedAt) { plain ->
            val total = plain.size + currentHeader.size + WalletEncryption.OVERHEAD
            val header = if (contents.appHistory.isEmpty && total <= LEGACY_MAX_BYTES) legacyHeader else currentHeader
            header + WalletEncryption.seal(plain, password, header)
        }

    fun <T> encodePayload(phrase: ByteArray, contents: BackupContents, savedAt: Instant = Instant.now(), use: (ByteArray) -> T): T {
        require(phrase.size in 1..MAX_PHRASE_BYTES) { "Invalid recovery phrase" }
        val metadata = JSONObject().put("saved_at", savedAt.toString())
            .put("accounts", contents.accounts.encode())
            .put("recipients", JSONArray(contents.contacts.map(SavedRecipient::encode)))
            .put("profile", contents.profile ?: JSONObject.NULL)
        if (contents.watchedAccounts.isNotEmpty()) metadata.put("watched_accounts", JSONArray(contents.watchedAccounts.map(WatchAccount::encode)))
        if (contents.spaces.isNotEmpty()) metadata.put("spaces", contents.spaces.map(SharedSpace::encode).asJson())
        if (contents.councilResults.isNotEmpty()) metadata.put("council_results", contents.councilResults.map(CouncilResult::encode).asJson())
        if (contents.communities.isNotEmpty()) metadata.put("communities", contents.communities.map(GovernanceCommunity::encode).asJson())
        if (contents.showcase != AssetShowcase()) metadata.put("asset_showcase", contents.showcase.encode())
        if (!contents.appHistory.isEmpty) {
            val archive = contents.appHistory.encode()
            require(contents.appHistory.restore().encode().toString().toByteArray(Charsets.UTF_8).size <= MAX_APP_JOURNAL_BYTES) {
                "Remove older saved app results to fit this backup"
            }
            metadata.put("app_history", archive)
        }
        val encodedMetadata = metadata.toString().toByteArray(Charsets.UTF_8)
        try {
            val size = Int.SIZE_BYTES + phrase.size + encodedMetadata.size
            val total = size + currentHeader.size + WalletEncryption.OVERHEAD
            require(total <= MAX_BYTES) { "Backup is too large" }
            val plain = ByteBuffer.allocate(size).putInt(phrase.size).put(phrase).put(encodedMetadata).array()
            return try { use(plain) } finally { plain.fill(0) }
        } finally { encodedMetadata.fill(0) }
    }

    fun digest(file: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(file)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun <T> read(file: ByteArray, password: String, use: (ByteArray, BackupContents, BackupReview) -> T): T {
        val header = listOf(legacyHeader, currentHeader).firstOrNull { candidate ->
            val limit = if (candidate === legacyHeader) LEGACY_MAX_BYTES else MAX_BYTES
            file.size in (candidate.size + WalletEncryption.OVERHEAD + 1)..limit && candidate.indices.all { file[it] == candidate[it] }
        } ?: error("Choose a StemKey backup file")
        val plain = WalletEncryption.open(file.copyOfRange(header.size, file.size), password, header,
            WRONG_BACKUP_PASSWORD)
        return try { readPayload(plain, digest(file), header === currentHeader, use) } finally { plain.fill(0) }
    }

    fun <T> readPayload(plain: ByteArray, digest: String, includeAppHistory: Boolean = true,
        use: (ByteArray, BackupContents, BackupReview) -> T): T {
        var phrase: ByteArray? = null
        try {
            val payload = ByteBuffer.wrap(plain)
            require(payload.remaining() >= Int.SIZE_BYTES) { "Invalid backup contents" }
            val length = payload.int
            require(length in 1..MAX_PHRASE_BYTES && payload.remaining() > length) { "Invalid backup contents" }
            val mnemonic = ByteArray(length).also { payload.get(it) }
            phrase = mnemonic
            val metadata = JSONObject(String(plain, payload.position(), payload.remaining(), Charsets.UTF_8))
            val accounts = WalletAccounts.read(metadata.getJSONObject("accounts"))
            val recipients = SavedRecipient.read(metadata.getJSONArray("recipients"))
            require(recipients.all { scopePattern.matches(it.network) && addressPattern.matches(it.address) } &&
                recipients.distinctBy { Triple(it.network, it.chain, it.address) }.size == recipients.size) { "Invalid saved recipients" }
            val profile = if (metadata.isNull("profile")) null else metadata.getJSONObject("profile").also {
                require(it.toString().toByteArray(Charsets.UTF_8).size <= 32 * 1024) { "Invalid network profile" }
            }
            val watched = if (metadata.has("watched_accounts")) WatchAccount.read(metadata.getJSONArray("watched_accounts")) else emptyList()
            val spaces = metadata.optJSONArray("spaces")?.objects().orEmpty().map(SharedSpace::read)
            require(spaces.size <= 64 && spaces.distinctBy { it.genesis to it.id }.size == spaces.size && spaces.all {
                parseActivityId(it.genesis) == it.genesis && parseActivityId(it.id) == it.id && addressPattern.matches(it.address)
            }) { "Invalid shared space backup" }
            val councilResults = CouncilResult.readList(metadata.optJSONArray("council_results"), spaces)
            val communities = GovernanceCommunity.readList(metadata.optJSONArray("communities"))
            val showcase = if (metadata.has("asset_showcase")) AssetShowcase.read(metadata.getJSONObject("asset_showcase")) else AssetShowcase()
            val indexes = accounts.entries.map(WalletAccount::index).toSet()
            require(showcase.pins.all { it.account in indexes }) { "An asset pin refers to an unknown account." }
            val appHistory = if (includeAppHistory && metadata.has("app_history"))
                AppRecovery.read(metadata.getJSONObject("app_history"), indexes) else AppRecovery()
            val savedAt = Instant.parse(metadata.getString("saved_at"))
            val preview = BackupReview(accounts.selected, accounts.entries.size, recipients.size,
                profile?.getString("name"), savedAt, digest, watchedAccounts = watched.size, spaces = spaces.size + communities.size,
                pinnedAssets = showcase.pins.size, localCovers = showcase.covers.size, contractRequests = appHistory.contracts.size,
                websiteResults = appHistory.websiteResults.size)
            return use(mnemonic, BackupContents(accounts, recipients, profile, watched, spaces, showcase, councilResults, communities, appHistory), preview)
        } finally {
            phrase?.fill(0)
        }
    }
}
