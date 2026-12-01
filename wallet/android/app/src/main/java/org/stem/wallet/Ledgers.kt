package org.stem.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URI
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

private class CkbRpcInterrupted(method: String, cause: IOException) :
    IOException("CKB RPC connection interrupted during $method", cause)

internal data class BridgeToken(val id: String, val symbol: String, val decimals: Int,
    val l1Type: JSONObject, val wrappedTypeHash: String, val wrappedDep: JSONObject, val wrappedCode: String, val vaultType: JSONObject) {
    companion object {
        fun read(value: JSONObject) = with(value) {
            BridgeToken(getString("id"), getString("symbol"), getInt("decimals"), getJSONObject("l1_type"),
                getString("wrapped_type_hash"), getJSONObject("wrapped_dep"), getString("wrapped_code"), getJSONObject("vault_type"))
        }
    }
}

internal data class CkbPaymentToken(val id: String, val symbol: String, val decimals: Int, val type: JSONObject, val dep: JSONObject) {
    fun paymentOption(available: String? = null) =
        PaymentAssetOption(PaymentAssetKind.TOKEN, id, symbol, available, decimals = decimals)

    companion object {
        fun read(value: JSONObject) = CkbPaymentToken(value.getString("id"), value.getString("symbol"),
            value.getInt("decimals"), value.getJSONObject("type"), value.getJSONObject("dep"))
    }
}

internal data class SporeRoute(val id: String, val label: String, val originalType: JSONObject,
    val nativeTypeHash: String, val bondLockHash: String, val mailboxType: JSONObject, val endpointDep: JSONObject,
    val mailboxCode: String, val escrowLock: JSONObject, val originalTypeHash: String) {
    companion object {
        fun read(value: JSONObject) = with(value) {
            SporeRoute(getString("id"), getString("label"), getJSONObject("original_type"), getString("native_type_hash"),
                getString("bond_lock_hash"), getJSONObject("mailbox_type"), getJSONObject("endpoint_dep"), getString("mailbox_code"),
                getJSONObject("escrow_lock"), getString("original_type_hash"))
        }
    }
}

internal data class SporeIdentity(val id: String, val typeHash: String, val contentType: String,
    val contentSize: Int, val contentHash: String, val clusterId: String?) {
    companion object {
        fun read(value: JSONObject) = with(value) {
            SporeIdentity(getString("note_id"), getString("type_hash"), getString("content_type"), getInt("content_size"),
                getString("content_hash"), if (isNull("cluster_id")) null else getString("cluster_id"))
        }
    }
}

internal data class SporeHolding(val metadata: SporeIdentity, val ckbOwned: Boolean, val stemOwned: Boolean, val escrowed: Boolean,
    val ckbTransaction: String?)

internal data class StakeForm(val epoch: Long? = null, val commissionBps: Int? = null,
    val signature: String? = null, val identity: String? = null, val proof: String? = null)

internal data class StakeValidator(val key: String, val bonded: String, val delegated: String,
    val activeHeight: Long, val retiredHeight: Long, val activationEpoch: Long, val exitEpoch: Long?,
    val frozen: Boolean, val owned: Boolean, val withdrawalBlock: Long? = null,
    val faultStartHeight: Long = 0, val faultHeight: Long = 0) {
    fun faultIn(start: Long, end: Long) = frozen && faultStartHeight >= start && faultHeight < end

    companion object {
        fun read(value: JSONObject) = with(value) {
            StakeValidator(getString("key"), getString("bonded"), getString("delegated"),
                getLong("active_height"), getLong("retired_height"), getLong("activation_epoch"),
                optLongOrNull("exit_epoch"), getBoolean("frozen"), getBoolean("owned"),
                faultStartHeight = getLong("fault_start_height"), faultHeight = getLong("fault_height"))
        }
    }
}

internal data class StakeDelegation(val identity: String, val validator: String, val owned: Boolean, val verified: Boolean,
    val active: String, val pending: String, val activated: Long, val cutoff: Long, val withdrawalBlock: Long? = null) {
    fun principal() = JSONObject().put("identity", identity).put("active", active)

    companion object {
        fun read(value: JSONObject) = with(value) {
            StakeDelegation(getString("identity"), getString("validator"), getBoolean("owned"), getBoolean("verified"),
                getString("active"), getString("pending"), getLong("activated_at"), getLong("cutoff"))
        }
    }
}

internal data class StakePortfolio(val height: Long, val validators: List<StakeValidator>, val delegations: List<StakeDelegation>?)

private data class CkbStakeOrigin(val height: Long, val hash: String)
private data class IndexedDelegation(val position: StakeDelegation, val origin: CkbStakeOrigin? = null)
private data class StakeRegistrySnapshot(val validators: List<StakeValidator>, val retirementCells: Map<String, JSONObject>)

internal data class MarketRoute(val id: String, val name: String, val base: String, val quote: String, val amm: Boolean) {
    companion object {
        fun read(value: JSONObject) = with(value) {
            MarketRoute(getString("id"), getString("name"), getString("base"), getString("quote"), getString("kind") == "amm")
        }
    }
}

internal data class MarketOrder(val id: String, val price: String, val size: String, val ask: Boolean, val mine: Boolean) {
    companion object {
        fun read(value: JSONObject) = with(value) {
            MarketOrder(getString("id"), getString("price"), getString("size"), getBoolean("ask"), getBoolean("mine"))
        }
    }
}

internal data class MarketSnapshot(val height: Long, val canTrade: Boolean, val inventory: List<String>,
    val pool: List<String>, val orders: List<MarketOrder>)
private data class ExecutionLocation(val height: Long, val index: Int)

private class VaultExecutionSearch(private val ids: Set<String>, through: Long) {
    private var last = through
    private var first = maxOf(1, last - 255)
    private var next = first
    val found = mutableMapOf<String, ExecutionLocation>()
    val complete get() = last < 1 || found.size == ids.size

    fun advance(lookup: (Long, Long, Set<String>) -> JSONObject) {
        repeat(8) {
            if (complete) return
            val result = lookup(next, last, ids - found.keys)
            val scanned = result.optLongOrNull("scanned_through") ?: error("Stem archive is still catching up")
            for (entry in result.getJSONArray("positions").objects()) {
                found[entry.getString("id")] = ExecutionLocation(entry.getLong("height"), entry.getInt("index"))
            }
            if (scanned < last) {
                next = scanned + 1
            } else {
                last = first - 1
                first = maxOf(1, last - 255)
                next = first
            }
        }
    }
}

private class StemVaultDiscovery(val reference: VaultSpendReference, tip: Long) {
    val spend = VaultExecutionSearch(setOf(reference.txId), tip)
    var location: ExecutionLocation? = null
    var originSearch: VaultExecutionSearch? = null
    val origins = mutableMapOf<String, String>()
}
internal data class IntercellMailbox(val id: String, val label: String, val type: JSONObject, val typeHash: String) {
    companion object {
        fun read(value: JSONObject) = IntercellMailbox(value.getString("id"), value.getString("label"),
            value.getJSONObject("type"), value.getString("type_hash"))
    }
}

internal data class Plan(val action: Action, val recipient: String, val request: JSONObject,
    val review: JSONObject, val height: Long, val signer: ReviewedSigner, val payment: PaymentAccounting? = null,
    val mailboxType: String? = null, val vaultSource: Receipt? = null, val paymentDraftId: String? = null,
    val collectibleEditDraftId: String? = null)

internal class PaymentReviewInputsChanged(message: String) : IllegalStateException(message)

private fun checkReviewedInput(valid: Boolean, payment: Boolean, message: String) {
    if (valid) return
    if (payment) throw PaymentReviewInputsChanged(message)
    error(message)
}

private data class MailboxScan(val from: Long, val through: Long? = null, val cursor: String? = null)

internal class Ledgers(val profile: JSONObject, private val account: JSONObject? = null) {
    private val ckb = profile.getJSONObject("ckb")
    private val ckbLight = CkbLightProfile.fromProfile(ckb)?.let(::CkbLightQueries)
    private val stem = profile.getJSONObject("stem")
    private val bridge = profile.optJSONObject("bridge")
    private val checkpointConfig = profile.optJSONObject("checkpoint") ?: bridge
    private val staking = profile.optJSONObject("staking")
    private val stakeRoute = staking?.let { NativeWallet.json("stake_routes", JSONObject().put("profile", profile)) }
    private val marketConfig = account?.let { NativeWallet.run("markets", base()) as? JSONObject }
    private val cappedConfig = profile.optJSONObject("capped_token")
    private val intentConfig = profile.optJSONObject("intent_lock")
    private val collectibleConfig = profile.optJSONObject("collectible")
    private val governanceConfig = profile.optJSONObject("governance")
    private val intercellConfig = account?.let { NativeWallet.run("intercell_routes", base()) as? JSONObject }
    val intercellMailboxes = intercellConfig?.getJSONArray("mailboxes")?.objects()?.map(IntercellMailbox::read).orEmpty()
    val canImportIntercell = intercellConfig?.optBoolean("can_import") == true
    val markets = marketConfig?.getJSONArray("venues")?.objects()?.map(MarketRoute::read).orEmpty()
    val marketFeeLockHash = marketConfig?.getString("fee_lock_hash")
    private val transactionPositions = linkedMapOf<Long, Map<String, Int>>()
    private val executionScan = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val executionLocations = java.util.concurrent.ConcurrentHashMap<String, ExecutionLocation>()
    private val mailboxScans = java.util.concurrent.ConcurrentHashMap<String, MailboxScan>()
    private val delegationHeads = java.util.concurrent.ConcurrentHashMap<String, IndexedDelegation>()
    private val genesis = stem.getString("genesis")
    private val ckbGenesis = ckb.getString("genesis")
    @Volatile private var walletScanSupported: Boolean? = null
    @Volatile private var walletExecutionScanSupported = false

    val identity = "$ckbGenesis/$genesis"
    val tokens = (NativeWallet.run("assets", profile) as JSONArray).objects().map(BridgeToken::read)
    val ckbPaymentTokens = if (ckb.has("payment_tokens")) {
        (NativeWallet.run("ckb_payment_tokens", profile) as JSONArray).objects().map(CkbPaymentToken::read)
    } else emptyList()
    val spores = (NativeWallet.run("spores", profile) as JSONArray).objects().map(SporeRoute::read)

    private fun rpc(method: String, vararg args: Any): Any {
        ckbLight?.takeIf { it.supports(method) }?.let { return it.get(method, args) }
        val url = requireNotNull(ckbRpcUrl(ckb.getString("rpc"), allowHttp = true)) { "Invalid CKB RPC URL" }
        require(BuildConfig.DEBUG || url.scheme == "https") { "CKB RPC requires HTTPS" }
        val request = JSONObject().put("jsonrpc", "2.0").put("id", 1)
            .put("method", method).put("params", JSONArray(args.toList())).toString().toByteArray()
        try {
            return ckbExchange(url, method, request, retry = false)
        } catch (failure: CkbRpcInterrupted) {
            if (!method.startsWith("get_")) throw failure
            return ckbExchange(url, method, request, retry = true)
        }
    }

    private fun ckbExchange(url: URI, method: String, request: ByteArray, retry: Boolean): Any {
        val socket = url.toURL().openConnection() as HttpURLConnection
        try {
            socket.instanceFollowRedirects = false
            socket.connectTimeout = 8000
            socket.readTimeout = if (method == "get_transaction") 25000 else 12000
            socket.requestMethod = "POST"
            socket.doOutput = true
            socket.setRequestProperty("Content-Type", "application/json")
            if (retry) socket.setRequestProperty("Connection", "close")
            socket.outputStream.use { it.write(request) }
            check(socket.responseCode in 200..299) { "CKB RPC HTTP ${socket.responseCode}" }
            val raw = socket.inputStream.use { input ->
                val sink = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val length = input.read(buffer)
                    if (length < 0) break
                    check(sink.size() + length <= 8 * 1024 * 1024) { "CKB RPC reply exceeds the size limit" }
                    sink.write(buffer, 0, length)
                }
                sink.toString("UTF-8")
            }
            val reply = JSONObject(raw)
            check(reply.optInt("id") == 1) { "Invalid CKB RPC response ID" }
            reply.optJSONObject("error")?.let { error(it.optString("message", "CKB RPC failed")) }
            return reply.get("result")
        } catch (failure: IOException) {
            if (failure is SSLHandshakeException || failure is SSLPeerUnverifiedException) throw failure
            throw CkbRpcInterrupted(method, failure)
        } finally {
            socket.disconnect()
        }
    }

    private fun stemRequest(): JSONObject = JSONObject().apply {
        if (stem.has("https_rpc")) put("https_rpc", stem.getString("https_rpc"))
        else put("host", stem.getString("host")).put("port", stem.getInt("port"))
    }

    fun stemQuery(path: String, data: String = "0x", height: Long = 0, prove: Boolean = false): JSONObject =
        NativeWallet.json("stem_query", stemRequest()
            .put("path", path).put("height", height).put("data", data).put("prove", prove))

    fun checkCkb() {
        check(rpc("get_block_hash", "0x0").toString().equals(ckbGenesis, true)) { "CKB genesis differs from the profile" }
    }

    private fun ckbTransaction(hash: String): JSONObject? {
        val reply = rpc("get_transaction", hash, "0x2") as? JSONObject ?: return null
        val reportedHash = reply.optJSONObject("transaction")?.remove("hash")
        check(reportedHash == null || (reportedHash is String && reportedHash.equals(hash, true))) {
            "CKB RPC returned a different transaction hash"
        }
        return reply
    }

    fun checkStem(): JSONObject {
        val node = stemIdentity().getJSONObject("value")
        if (bridge != null) {
            check(node.getString("bridge_burn_code").equals(bridge.getString("burn_code"), true)) {
                "Stem bridge Burn Lock differs from the profile"
            }
        }
        if (tokens.isNotEmpty()) {
            val code = node.optString("bridge_wrapped_code")
            check(tokens.all { it.wrappedCode.equals(code, true) }) { "Stem wrapped xUDT code differs from the profile" }
        }
        if (spores.isNotEmpty()) {
            val code = node.optString("intercell_mailbox_code")
            check(spores.all { it.mailboxCode.equals(code, true) }) { "Stem Intercell mailbox differs from the Spore profile" }
        }
        val intercellCode = bridge?.optString("intercell_mailbox_code").orEmpty().ifBlank {
            intercellConfig?.getString("code").orEmpty()
        }
        if (intercellCode.isNotBlank()) {
            check(intercellCode.equals(node.optString("intercell_mailbox_code"), true)) {
                "Stem Intercell mailbox differs from the profile"
            }
        }
        if (stakeRoute != null) {
            check(node.optString("stake_registry_id").equals(stakeRoute.getString("registry_id"), true)) {
                "Stem Stake Registry differs from the profile"
            }
            if (staking?.optBoolean("rewards") == true) check(node.optBoolean("stake_rewards")) {
                "This Stem deployment has no stake reward fund"
            }
        }
        if (marketConfig != null) {
            check(marketConfig.getString("marker_code").equals(node.optString("lineage_type"), true)) {
                "Stem market marker differs from the profile"
            }
        }
        return node
    }

    private fun search(script: JSONObject, type: String, plain: Boolean, assetType: JSONObject? = null): List<JSONObject> {
        val key = JSONObject().put("script", script).put("script_type", type).put("script_search_mode", "exact")
        if (plain) {
            key.put("filter", JSONObject().put("script_len_range", JSONArray(listOf("0x0", "0x1")))
                .put("output_data_len_range", JSONArray(listOf("0x0", "0x1"))))
        }
        if (assetType != null) {
            key.put("filter", JSONObject().put("script", assetType)
                .put("output_data_len_range", JSONArray(listOf("0x10", "0x11"))))
        }
        return ckbCellRows(key)
    }

    private fun ckbCellRows(key: JSONObject): List<JSONObject> {
        val objects = mutableListOf<JSONObject>()
        var cursor: String? = null
        repeat(64) {
            val page = if (cursor == null) rpc("get_cells", key, "asc", "0x80")
                else rpc("get_cells", key, "asc", "0x80", cursor)
            val rows = (page as JSONObject).getJSONArray("objects")
            objects.addAll(rows.objects())
            check(objects.size <= 4096) { "CKB wallet has more than 4,096 live Cells" }
            if (rows.length() < 128) return objects
            val next = page.getString("last_cursor")
            check(next != cursor) { "CKB indexer did not advance" }
            cursor = next
        }
        error("CKB Cell scan exceeded its page limit")
    }

    private fun signer() = checkNotNull(account) { "Read-only accounts cannot sign transactions" }
    private fun ckbCells() = search(signer().getJSONObject("ckb_lock"), "lock", true)
    private fun ckbTokenCells(asset: BridgeToken) = search(signer().getJSONObject("ckb_lock"), "lock", false, asset.l1Type)
    private fun ckbStandaloneTokenCells(asset: CkbPaymentToken) = search(signer().getJSONObject("ckb_lock"), "lock", false, asset.type)

    private fun checkCkbTokenDependency(asset: CkbPaymentToken, cell: JSONObject = ckbLive(asset.dep)) {
        NativeWallet.run("check_ckb_payment_token_dependency", JSONObject().put("profile", profile)
            .put("asset_id", asset.id).put("cell", cell))
    }

    private fun standaloneTokensIn(cells: List<JSONObject>): List<CkbPaymentToken> {
        val types = cells.mapNotNull { it.getJSONObject("output").optJSONObject("type") }
        return ckbPaymentTokens.filter { token -> types.any { it.similarScript(token.type) } }
    }

    private fun stemCells(asset: BridgeToken? = null): Pair<Long, JSONArray> {
        return stemCells(signer().getString("stem_lock_hash"), asset)
    }

    private fun stemCells(lock: String, asset: BridgeToken?): Pair<Long, JSONArray> {
        val key = lock + (asset?.wrappedTypeHash?.removePrefix("0x") ?: "")
        return stemCells(if (asset == null) "/stem/wallet-cells" else "/stem/wallet-asset-cells", key)
    }

    private fun stemCells(path: String, key: String): Pair<Long, JSONArray> {
        val supported = walletScanSupported ?: stemIdentity().getJSONObject("value").optBoolean("wallet_cell_scan_v1")
        if (supported) {
            val snapshot = NativeWallet.json("stem_wallet_cells", proof().put("path", path).put("key", key))
            return snapshot.getLong("height") to snapshot.getJSONArray("cells")
        }
        var height = 0L
        var cursor = ""
        val all = JSONArray()
        repeat(128) {
            val page = stemQuery(path, key + cursor, height)
            if (height == 0L) height = page.getLong("height")
            val value = page.getJSONObject("value")
            val cells = value.getJSONArray("cells")
            for (index in 0 until cells.length()) all.put(cells.getString(index))
            check(all.length() <= 4096) { "Stem wallet has more than 4,096 live Cells" }
            if (value.isNull("next")) return height to all
            val next = value.getString("next")
            check(next != cursor) { "Stem node did not advance the Cell cursor" }
            cursor = next
        }
        error("Stem Cell scan exceeded its page limit")
    }

    private fun base(owner: JSONObject = signer()) = JSONObject().put("profile", profile).put("sender_args", owner.getString("args"))
        .put("account_index", owner.optInt("account_index"))

    private fun reviewedSigner(action: Action): ReviewedSigner {
        val chain = if (action.ckbSource) RecipientChain.CKB else RecipientChain.STEM
        val owner = signer()
        return ReviewedSigner(owner.getInt("account_index"), owner.getString(chain.profileKey), chain,
            profile.getString("name"), identity, if (action.ckbSource) ckbGenesis else genesis)
    }

    private fun reviewedPlan(action: Action, recipient: String, request: JSONObject, review: JSONObject, height: Long,
        mailboxType: String? = null, vaultSource: Receipt? = null): Plan {
        val signer = reviewedSigner(action)
        val payment = if (action in setOf(Action.CKB, Action.STEM) || action.batchPayment) {
            val chain = signer.chain
            val native = review.optJSONObject("batch")?.getJSONArray("recipients")?.objects().orEmpty()
                .flatMap { it.getJSONArray("outputs").objects() }.mapNotNull { it.nativePaymentOption() }
            val standalone = if (chain == RecipientChain.CKB) ckbPaymentTokens.map { it.paymentOption() } else emptyList()
            val assets = tokens.map { it.paymentOption(chain) } + standalone + spores.map { it.paymentOption(chain) } + native
            PaymentAccounting.read(review, recipient, signer.address, assets) { address ->
                NativeWallet.run("normalize_recipient", proof().put("chain", chain.profileKey).put("address", address)) as String
            }
        } else null
        return Plan(action, recipient, request, review, height, signer, payment, mailboxType, vaultSource)
    }

    private fun proof() = JSONObject().put("profile", profile)
    private fun tip() = hexLong(rpc("get_tip_block_number").toString())

    fun ckbIndexTip(lock: JSONObject? = account?.optJSONObject("ckb_lock")): CkbIndexTip {
        checkCkb()
        return indexerTip(lock)
    }

    private fun indexerTip(lock: JSONObject? = account?.optJSONObject("ckb_lock")): CkbIndexTip {
        val tip = if (ckbLight != null && lock != null) ckbLight.indexerTip(lock)
            else rpc("get_indexer_tip") as? JSONObject ?: error("CKB indexer is catching up")
        return CkbIndexTip(hexLong(tip.getString("block_number")), tip.getString("block_hash").lowercase())
    }

    private fun <T> readCkbIndex(at: CkbIndexTip, lock: JSONObject? = account?.optJSONObject("ckb_lock"), read: () -> T): T {
        if (indexerTip(lock) != at) throw CkbIndexMoved()
        val result = read()
        if (indexerTip(lock) != at) throw CkbIndexMoved()
        return result
    }

    private fun <T> currentCkbIndex(read: () -> T): T = scanCkbIndex { read() }

    private fun <T> scanCkbIndex(read: (CkbIndexTip) -> T): T {
        fun attempt(): T {
            val at = ckbIndexTip()
            return readCkbIndex(at) { read(at) }
        }
        return try {
            attempt()
        } catch (_: CkbIndexMoved) {
            attempt()
        }
    }

    fun waitStemHeight(after: Long): Long = NativeWallet.json("stem_watch_height", stemRequest().put("height", after))
        .getLong("height")

    fun stemHeight(): Long = stemIdentity().getLong("height")

    fun activityAnchor(chain: ActivityChain, asset: ActivityAsset? = null,
        ckbLock: JSONObject? = account?.optJSONObject("ckb_lock")): ActivityAnchor = when (chain) {
        ActivityChain.CKB -> ckbIndexTip(ckbLock).let { ActivityAnchor(it.height, it.hash) }
        ActivityChain.STEM -> stemActivityAnchor(assetOnly = asset != null)
    }

    private fun stemActivityAnchor(assetOnly: Boolean): ActivityAnchor {
        val response = stemIdentity()
        val capability = if (assetOnly) "wallet_asset_activity_v1" else "wallet_activity_v1"
        check(response.getJSONObject("value").optBoolean(capability)) {
            if (assetOnly) "This replica does not provide Stem asset activity. Connect an updated archive replica."
            else "This replica does not provide Stem activity. Connect an updated archive replica."
        }
        return ActivityAnchor(response.getLong("height"))
    }

    fun activityPage(chain: ActivityChain, subject: ActivitySubject, anchor: ActivityAnchor, after: String?, asset: ActivityAsset? = null): ActivityPage = when (chain) {
        ActivityChain.CKB -> ckbActivity(subject.account.getJSONObject("ckb_lock"), anchor, after, asset)
        ActivityChain.STEM -> stemActivityPage(subject.account.getString("stem_lock_hash"), anchor, after,
            asset?.stemType, asset?.unitSelector)
    }

    private fun stemActivityPage(lock: String, anchor: ActivityAnchor, after: String?, type: String?, units: Int?): ActivityPage {
        val query = proof().put("lock", lock).put("through", anchor.height).put("limit", 16).put("after", after)
        if (type != null) query.put("type_hash", type).put("asset_units", checkNotNull(units))
        return readStemActivity(NativeWallet.json("stem_wallet_activity", query), anchor, after, type != null)
    }

    fun collectibleContentHistory(content: CollectibleContent, previous: CollectibleContentHistory?): CollectibleContentHistory {
        check(collectibleConfig != null) { "This asset is unavailable on the current network." }
        val anchor = previous?.anchor ?: stemActivityAnchor(assetOnly = true)
        val after = previous?.page?.next
        check(previous == null || after != null) { "Content history has reached its oldest entry" }
        // The deployed collectible keeps every content revision under its original editor lock.
        val page = stemActivityPage(content.editorLock, anchor, after, content.typeHash, units = 2)
        return CollectibleContentHistory.read(content, anchor, previous, page)
    }

    fun activityHistory(chain: ActivityChain, subjects: List<ActivitySubject>, previous: ChainHistory?, asset: ActivityAsset? = null): ChainHistory {
        if (asset != null) {
            val supported = when {
                asset.ckbCellCount -> chain == ActivityChain.CKB && asset.ckbType?.let {
                    NativeWallet.run("ckb_script_hash", it) == asset.id
                } == true
                asset.fixedChain == ActivityChain.CKB -> chain == ActivityChain.CKB && ckbPaymentTokens.any { ActivityAsset.ckbToken(it) == asset }
                asset.fixedChain != null -> chain == asset.fixedChain &&
                    (if (asset.collectible) collectibleConfig != null else cappedConfig != null) &&
                    parseActivityId(asset.stemType) == asset.id
                asset.collectible -> spores.any { ActivityAsset.spore(it) == asset }
                else -> tokens.any { ActivityAsset.token(it) == asset }
            }
            check(supported) { "This asset is unavailable on the current network." }
        }
        if (previous != null) {
            val pages = previous.nextAccounts().associate { subject ->
                subject.index to activityPage(chain, subject, previous.anchor, previous.pages.getValue(subject.index).next, asset)
            }
            return previous.advance(pages)
        }
        val anchor = activityAnchor(chain, asset, subjects.firstOrNull()?.account?.optJSONObject("ckb_lock"))
        val pages = subjects.associate { subject -> subject.index to activityPage(chain, subject, anchor, null, asset) }
        return ChainHistory(chain, anchor, subjects, pages)
    }

    fun activityAssets(): List<ActivityAsset> =
        tokens.map(ActivityAsset::token) + ckbPaymentTokens.map(ActivityAsset::ckbToken) + spores.map(ActivityAsset::spore)

    suspend fun activityAssetDetails(row: IndexedActivity, archived: List<ActivityAsset> = emptyList(),
        receipt: Receipt? = null): List<ActivityAccountAssets> {
        check(row.accountScope.isNotEmpty()) { "The selected transaction has no account scope" }
        return when (row.chain) {
            ActivityChain.CKB -> ckbAssetDetails(row)
            ActivityChain.STEM -> stemAssetDetails(row, archived, receipt?.takeIf(row::matchesReceipt))
        }
    }

    private suspend fun stemAssetDetails(row: IndexedActivity, archived: List<ActivityAsset>, receipt: Receipt?): List<ActivityAccountAssets> {
        val node = stemIdentity().getJSONObject("value")
        if (!node.optBoolean("wallet_asset_details_v1")) return row.accounts.map { account ->
            ActivityAccountAssets(account.account, emptyList(), covered = false)
        }
        val replies = row.accountScope.map { account ->
            currentCoroutineContext().ensureActive()
            val lock = account.account.getString("stem_lock_hash")
            NativeWallet.json("stem_wallet_asset_details", proof().put("lock", lock).put("id", row.effect.id)
                .put("height", row.effect.height))
        }
        val known = (activityAssets() + archived).associateBy(ActivityAsset::stemType)
        val receiptCell = receipt?.let(ActivityAsset::archivedSingleAsset)?.protocolCell()
        val missing = replies.flatMap { it.getJSONArray("assets").objects() }.any {
            val type = parseActivityId(it.getString("type"))
            type !in known && type != receiptCell?.first
        }
        val live = if (missing) nativeActivityAssets(row.accountScope.map(ActivitySubject::account)).assets else emptyList()
        val named = known + live.associateBy(ActivityAsset::stemType)
        val protocolRoles = (live.mapNotNull(ActivityAsset::protocolCell) + listOfNotNull(receiptCell))
            .groupBy({ it.first }, { it.second }).mapValues { (_, roles) -> roles.distinct().singleOrNull() }
        val indexedAccounts = row.accounts.map { it.account.index }.toSet()
        return row.accountScope.zip(replies).mapNotNull { (entry, reply) ->
            val covered = reply.getBoolean("covered")
            if (covered && !reply.getBoolean("touched")) {
                check(entry.index !in indexedAccounts) { "Stem transaction disappeared from this account" }
                return@mapNotNull null
            }
            val changes = reply.getJSONArray("assets").objects().map { value ->
                val ty = checkNotNull(parseActivityId(value.getString("type")))
                val inputs = value.getLong("inputs")
                val outputs = value.getLong("outputs")
                check(inputs >= 0 && outputs >= 0 && (inputs > 0 || outputs > 0)) { "Invalid Stem asset Cell counts" }
                fun units(key: String, count: Long): BigInteger? = if (value.isNull(key)) null else
                    value.getString(key).toBigInteger().also { check(it.signum() >= 0 && (count > 0 || it == BigInteger.ZERO)) }
                val asset = named[ty]
                ActivityTypeChange(ty, asset, inputs, outputs, units("spent", inputs), units("received", outputs),
                    protocolRole = protocolRoles[ty].takeIf { asset == null })
            }
            val netCapacity = reply.optJSONObject("capacity")?.let {
                it.getString("received").toBigInteger() - it.getString("spent").toBigInteger()
            }
            ActivityAccountAssets(entry.displayAccount, changes, more = reply.getLong("more"), covered = covered,
                netCapacity = netCapacity)
        }
    }

    private class CkbTypeEffect(val historyAsset: ActivityAsset) {
        var inputs = 0L
        var outputs = 0L
        var spent: BigInteger? = BigInteger.ZERO
        var received: BigInteger? = BigInteger.ZERO

        fun observe(input: Boolean, data: String) {
            val units = activityTokenUnits(data)
            if (input) {
                inputs++
                spent = spent?.let { total -> units?.let(total::add) }
            } else {
                outputs++
                received = received?.let { total -> units?.let(total::add) }
            }
        }
    }

    private suspend fun ckbAssetDetails(row: IndexedActivity): List<ActivityAccountAssets> {
        checkCkb()
        val id = row.effect.id
        fun transaction(hash: String) = ckbTransaction(hash)?.also { reply ->
            check(NativeWallet.run("ckb_transaction_hash", reply.getJSONObject("transaction")).toString().equals(hash, true)) {
                "CKB activity transaction ID differs"
            }
        }
        val reply = transaction(id) ?: error("CKB activity transaction is unavailable")
        val status = reply.getJSONObject("tx_status")
        check(status.getString("status") == "committed") { "CKB transaction is no longer confirmed" }
        val height = row.effect.height
        val block = status.getString("block_hash")
        fun verifyBlock() {
            val header = rpc("get_header_by_number", "0x${height.toString(16)}") as? JSONObject
            check(header != null && hexLong(header.getString("number")) == height && header.getString("hash").equals(block, true)) {
                "CKB activity block changed"
            }
        }
        verifyBlock()
        val body = reply.getJSONObject("transaction")
        val accounts = row.accountScope.associate { entry -> entry.displayAccount to entry.account.getJSONObject("ckb_lock") }
        val changes = accounts.keys.associateWith { sortedMapOf<String, CkbTypeEffect>() }
        val balances = accounts.keys.associateWith { BigInteger.ZERO }.toMutableMap()
        val known = activityAssets().mapNotNull { asset -> asset.ckbTypeHash?.let { it to asset } }.toMap()
        val typeHashes = mutableMapOf<String, String>()
        fun observe(output: JSONObject, data: String, input: Boolean) {
            val lock = output.getJSONObject("lock")
            val owner = accounts.entries.firstOrNull { (_, script) -> lock.similarScript(script) }?.key ?: return
            val amount = output.getString("capacity").removePrefix("0x").toBigInteger(16)
            balances[owner] = balances.getValue(owner) + if (input) amount.negate() else amount
            val type = output.optJSONObject("type") ?: return
            val hash = typeHashes.getOrPut(type.toString()) { NativeWallet.run("ckb_script_hash", type) as String }
            changes.getValue(owner).getOrPut(hash) { CkbTypeEffect(known[hash] ?: ActivityAsset.ckbType(hash, type)) }.observe(input, data)
        }
        val sources = mutableMapOf<String, JSONObject?>()
        var complete = true
        for (input in body.getJSONArray("inputs").objects()) {
            currentCoroutineContext().ensureActive()
            val point = input.getJSONObject("previous_output")
            val hash = point.getString("tx_hash")
            val index = hexLong(point.getString("index"))
            if (hash == "0x" + "0".repeat(64) && index == 0xffffffffL) continue
            val source = when {
                hash in sources -> sources[hash]
                sources.size < 128 -> transaction(hash)?.getJSONObject("transaction").also { sources[hash] = it }
                else -> null
            }
            if (source == null) complete = false
            else observe(source.getJSONArray("outputs").getJSONObject(Math.toIntExact(index)),
                source.getJSONArray("outputs_data").getString(Math.toIntExact(index)), input = true)
        }
        for ((index, output) in body.getJSONArray("outputs").objects().withIndex()) {
            observe(output, body.getJSONArray("outputs_data").getString(index), input = false)
        }
        verifyBlock()
        return changes.map { (account, assets) ->
            ActivityAccountAssets(account, assets.entries.take(16).map { (ty, effect) ->
                ActivityTypeChange(ty, known[ty], effect.inputs, effect.outputs, effect.spent, effect.received,
                    historyAsset = effect.historyAsset)
            }, more = (assets.size - 16).coerceAtLeast(0).toLong(), completeInputs = complete,
                netCapacity = balances.getValue(account).takeIf { complete })
        }
    }

    suspend fun nativeActivityAssets(owners: List<JSONObject>): ActivityAssetResults {
        val entries = mutableListOf<ActivityAsset>()
        var incomplete = false
        fun add(load: () -> List<ActivityAsset>) {
            try {
                entries += load()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                incomplete = true
            }
        }
        for (owner in owners) {
            currentCoroutineContext().ensureActive()
            if (cappedConfig != null) add { cappedTokens(owner).map(ActivityAsset::capped) }
            currentCoroutineContext().ensureActive()
            if (collectibleConfig != null) add { collectibles(owner).map(ActivityAsset::nativeCollectible) }
        }
        return ActivityAssetResults(entries.distinctBy(ActivityAsset::searchKey), incomplete)
    }

    suspend fun ckbActivityAssets(owners: List<JSONObject>): ActivityAssetResults {
        val context = currentCoroutineContext()
        return scanCkbIndex { at ->
            val entries = mutableListOf<ActivityAsset>()
            var incomplete = false
            for (owner in owners) {
                context.ensureActive()
                try {
                    entries += ckbTypedHoldings(owner.getJSONObject("ckb_lock"), at).map(CkbTypedHolding::asset)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    incomplete = true
                }
            }
            ActivityAssetResults(entries.distinctBy(ActivityAsset::searchKey), incomplete)
        }
    }

    private fun ckbActivity(lock: JSONObject, anchor: ActivityAnchor, after: String?, asset: ActivityAsset?): ActivityPage {
        val end = "0x${anchor.height.toString(16)}"
        fun verifyCoverage() {
            check(indexerTip(lock).height >= anchor.height) { "CKB activity index moved backwards" }
            check(rpc("get_block_hash", end).toString().equals(anchor.hash, true)) { "CKB changed its indexed block. Refresh to continue." }
        }
        verifyCoverage()
        val range = JSONArray(listOf("0x0", "0x${Math.addExact(anchor.height, 1).toString(16)}"))
        val filter = JSONObject().put("block_range", range)
        val assetType = asset?.let { checkNotNull(it.ckbType) { "This asset is only available on Stem" } }
        if (assetType != null) filter.put("script", assetType)
        val search = JSONObject().put("script", lock).put("script_type", "lock").put("script_search_mode", "exact")
            .put("group_by_transaction", true).put("filter", filter)
        val result = rpc("get_transactions", search, "desc", "0x10", after ?: JSONObject.NULL) as JSONObject
        val objects = result.getJSONArray("objects").objects()
        check(objects.size <= 16) { "CKB returned too many activity entries" }
        val headers = mutableMapOf<Long, Pair<String, Long>>()
        val transactions = mutableMapOf<String, JSONObject?>()
        fun transaction(hash: String): JSONObject? {
            if (!transactions.containsKey(hash)) {
                val reply = try {
                    ckbTransaction(hash)
                } catch (_: CkbRpcInterrupted) {
                    // The indexer can still identify the row while its amounts are unavailable.
                    null
                }
                reply?.optJSONObject("transaction")?.let { body ->
                    check(NativeWallet.run("ckb_transaction_hash", body).toString().equals(hash, true)) { "CKB activity transaction ID differs" }
                }
                transactions[hash] = reply
            }
            return transactions[hash]
        }
        fun matches(output: JSONObject): Boolean = output.getJSONObject("lock").similarScript(lock) &&
            (assetType == null || output.optJSONObject("type")?.similarScript(assetType) == true)
        fun units(transaction: JSONObject, index: Int, output: JSONObject): BigInteger? = when {
            asset == null -> output.getString("capacity").removePrefix("0x").toBigInteger(16)
            asset.collectible || asset.ckbCellCount -> BigInteger.ONE
            else -> activityTokenUnits(transaction.getJSONArray("outputs_data").getString(index))
        }
        val seen = mutableSetOf<String>()
        var lastHeight: Long? = null
        val entries = objects.mapNotNull { row ->
            val hash = parseActivityId(row.getString("tx_hash")) ?: error("Invalid CKB transaction ID")
            val height = hexLong(row.getString("block_number"))
            check(height in 0..(lastHeight ?: anchor.height) && seen.add(hash)) { "CKB returned activity out of order" }
            lastHeight = height
            val (blockHash, time) = headers.getOrPut(height) {
                val header = (rpc("get_header_by_number", "0x${height.toString(16)}") as? JSONObject)
                    ?: error("CKB activity block is unavailable")
                check(hexLong(header.getString("number")) == height) { "CKB activity returned a different block" }
                header.getString("hash") to hexLong(header.getString("timestamp"))
            }
            val cells = row.getJSONArray("cells")
            val touched = (0 until cells.length()).map { index ->
                val entry = cells.getJSONArray(index)
                val direction = entry.getString(0)
                check(direction == "input" || direction == "output") { "Invalid CKB activity direction" }
                direction to Math.toIntExact(hexLong(entry.getString(1)))
            }
            check(touched.isNotEmpty() && touched.distinct().size == touched.size) { "CKB activity has duplicate Cells" }
            val reply = transaction(hash)
            val body = reply?.optJSONObject("transaction")
            if (body == null) ActivityEffect(hash, height, time, null, null,
                touched.any { it.first == "input" }, touched.any { it.first == "output" })
            else {
                val status = reply.getJSONObject("tx_status")
                check(status.getString("status") == "committed" && status.getString("block_hash").equals(blockHash, true)) {
                    "CKB activity changed during loading"
                }
                val inputs = body.getJSONArray("inputs")
                val outputs = body.getJSONArray("outputs")
                var spent: BigInteger? = BigInteger.ZERO
                var hasInput = false
                for ((direction, index) in touched) {
                    if (direction == "input") {
                        val point = inputs.getJSONObject(index).getJSONObject("previous_output")
                        val source = transaction(point.getString("tx_hash"))?.optJSONObject("transaction")
                        if (source == null) {
                            spent = null
                            hasInput = true
                        }
                        else {
                            val sourceIndex = Math.toIntExact(hexLong(point.getString("index")))
                            val output = source.getJSONArray("outputs").getJSONObject(sourceIndex)
                            check(output.getJSONObject("lock").similarScript(lock)) { "CKB indexed an unrelated input" }
                            // Rich Indexer can match the Type argument prefix in a secondary filter.
                            if (!matches(output)) continue
                            hasInput = true
                            val amount = units(source, sourceIndex, output)
                            spent = spent?.let { total -> amount?.let(total::add) }
                        }
                    } else check(outputs.getJSONObject(index).getJSONObject("lock").similarScript(lock)) {
                        "CKB indexed an unrelated output"
                    }
                }
                var received: BigInteger? = BigInteger.ZERO
                var hasOutput = false
                for ((index, output) in outputs.objects().withIndex()) if (matches(output)) {
                    hasOutput = true
                    val amount = units(body, index, output)
                    received = received?.let { total -> amount?.let(total::add) }
                }
                if (hasInput || hasOutput) ActivityEffect(hash, height, time, spent, received, hasInput, hasOutput) else null
            }
        }
        verifyCoverage()
        val cursor = result.getString("last_cursor")
        val next = cursor.takeIf { objects.size == 16 }
        check(next == null || (next != "0x" && next != after)) { "CKB activity cursor did not advance" }
        return ActivityPage(entries, null, next, lastScannedHeight = lastHeight)
    }

    private fun stemIdentity(): JSONObject {
        val response = stemQuery("/stem/wallet-network")
        val node = response.getJSONObject("value")
        check(node.getString("genesis").equals(genesis, true) &&
            node.getString("network").equals(stem.getString("network"), true)) { "Stem genesis differs from the profile" }
        walletScanSupported = node.optBoolean("wallet_cell_scan_v1")
        walletExecutionScanSupported = node.optBoolean("wallet_execution_scan_v1")
        return response
    }

    fun ckbBalance(at: CkbIndexTip): Balance = readCkbIndex(at) {
        val result = NativeWallet.json("balance", base().put("ckb_cells", ckbCells().asJson()))
        Balance(result.getString("ckb"), at.height)
    }

    fun stemBalance(): Balance {
        val (height, cells) = stemCells()
        val result = NativeWallet.json("balance", base().put("stem_cells", cells))
        return Balance(result.getString("stem"), height)
    }

    fun balanceDetails(chain: RecipientChain, reserved: Set<String>): CapacityBreakdown {
        val request = base().put("chain", chain.profileKey)
        if (chain == RecipientChain.STEM) {
            val complete = checkStem().optBoolean("wallet_lock_snapshot_v1")
            val (height, cells) = if (complete) stemCells("/stem/wallet-lock-snapshot", signer().getString("stem_lock_hash"))
                else stemCells()
            val inventory = NativeWallet.json("balance_inventory", request.put("stem_cells", cells))
            return CapacityBreakdown.read(inventory, height, complete, reserved, emptySet())
        }
        return scanCkbIndex { at ->
            val lock = signer().getJSONObject("ckb_lock")
            val cells = search(lock, "lock", false)
            val plain = cells.filter {
                val output = it.getJSONObject("output")
                output.getJSONObject("lock").similarScript(lock) && output.isNull("type") && it.getString("output_data") == "0x"
            }
            val mature = matureCkbCells(at, plain)
            val immature = if (mature.size == plain.size) emptySet()
                else plain.map { it.getJSONObject("out_point").outPointBytes() }.toSet() -
                    mature.map { it.getJSONObject("out_point").outPointBytes() }.toSet()
            val inventory = NativeWallet.json("balance_inventory", request.put("ckb_cells", cells.asJson()))
            check(rpc("get_block_hash", "0x" + at.height.toString(16)).toString().equals(at.hash, true)) {
                "CKB changed the balance checkpoint"
            }
            CapacityBreakdown.read(inventory, at.height, true, reserved, immature)
        }
    }

    fun ckbTokenBalance(asset: BridgeToken, at: CkbIndexTip): String = readCkbIndex(at) {
        val body = base().put("asset_id", asset.id).put("ckb_cells", ckbTokenCells(asset).asJson())
        NativeWallet.json("xudt_balances", body).getString("ckb")
    }

    fun ckbTypedHoldings(): List<CkbTypedHolding> = scanCkbIndex { at ->
        ckbTypedHoldings(signer().getJSONObject("ckb_lock"), at)
    }

    private fun ckbTypedHoldings(lock: JSONObject, at: CkbIndexTip): List<CkbTypedHolding> {
        val known = (tokens.map(BridgeToken::id) + spores.map(SporeRoute::originalTypeHash)).map { it.lowercase() }.toSet()
        val groups = sortedMapOf<String, Pair<JSONObject, MutableList<CkbHoldingCell>>>()
        val hashes = mutableMapOf<Triple<String, String, String>, String>()
        val seen = mutableSetOf<String>()
        val filter = JSONObject().put("script_len_range", JSONArray(listOf("0x1", "0xffffffffffffffff")))
        val query = JSONObject().put("script", lock).put("script_type", "lock").put("script_search_mode", "exact")
            .put("with_data", false).put("filter", filter)
        for (row in ckbCellRows(query)) {
            val output = row.getJSONObject("output")
            val type = output.optJSONObject("type") ?: continue
            if (!output.getJSONObject("lock").similarScript(lock)) continue
            val identity = Triple(type.getString("code_hash"), type.getString("hash_type"), type.getString("args"))
            val hash = hashes.getOrPut(identity) { NativeWallet.run("ckb_script_hash", type) as String }
            if (hash in known) continue
            val height = hexLong(row.getString("block_number"))
            check(height in 0..at.height) { "CKB holding exceeds the indexed block" }
            val point = row.getJSONObject("out_point")
            val tx = checkNotNull(parseActivityId(point.getString("tx_hash"))) { "Invalid CKB holding transaction" }
            val index = hexLong(point.getString("index"))
            check(index in 0..0xffffffff) { "Invalid CKB holding Cell index" }
            val key = "$tx #$index"
            check(seen.add(key)) { "Duplicate CKB holding Cell" }
            val capacity = output.getString("capacity").removePrefix("0x").toULong(16).toString().toBigInteger()
            groups.getOrPut(hash) { type to mutableListOf() }.second.add(CkbHoldingCell(key, capacity))
        }
        check(rpc("get_block_hash", "0x" + at.height.toString(16)).toString().equals(at.hash, true)) {
            "CKB changed the holding checkpoint"
        }
        return groups.map { (hash, group) -> CkbTypedHolding(hash, group.first, group.second) }
    }

    fun stemTokenBalance(asset: BridgeToken): StemTokenBalance {
        checkStem()
        val (height, cells) = stemCells(asset)
        val body = base().put("asset_id", asset.id).put("stem_cells", cells)
        val result = NativeWallet.json("xudt_balances", body)
        return StemTokenBalance(result.getString("stem"), height)
    }

    fun watchedPortfolio(entry: WatchAccount, descriptor: JSONObject): WatchedPortfolio {
        val holdings = mutableMapOf<WatchedAssetKind, List<WatchedHolding>>()
        val unavailable = mutableSetOf<WatchedAssetKind>()
        var typed = emptyList<CkbTypedHolding>()
        fun read(kind: WatchedAssetKind, load: () -> Unit) {
            try {
                load()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                unavailable += kind
            }
        }
        fun readHoldings(kind: WatchedAssetKind, load: () -> List<WatchedHolding>) = read(kind) { holdings[kind] = load() }
        fun units(cells: JSONArray, assetId: String? = null): String {
            val request = entry.request().put("profile", profile).put("${entry.chain.profileKey}_cells", cells)
            if (assetId != null) request.put("asset_id", assetId)
            return NativeWallet.run("watch_balance", request) as String
        }
        val balance = when (entry.chain) {
            RecipientChain.CKB -> {
                val lock = descriptor.getJSONObject("ckb_lock")
                val at = ckbIndexTip(lock)
                readCkbIndex(at, lock) {
                    val capacity = units(search(lock, "lock", true).asJson())
                    readHoldings(WatchedAssetKind.BRIDGE_TOKEN) {
                        tokens.mapNotNull { token ->
                            val value = units(search(lock, "lock", false, token.l1Type).asJson(), token.id)
                            WatchedHolding(ActivityAsset.token(token), token.id, value).takeIf { value != "0" }
                        }
                    }
                    readHoldings(WatchedAssetKind.CKB_TOKEN) {
                        ckbPaymentTokens.mapNotNull { token ->
                            val value = units(search(lock, "lock", false, token.type).asJson(), token.id)
                            WatchedHolding(ActivityAsset.ckbToken(token), token.id, value).takeIf { value != "0" }
                        }
                    }
                    readHoldings(WatchedAssetKind.SPORE) {
                        spores.mapNotNull { route ->
                            val owned = ckbSporeCells(route, lock)
                            check(owned.size <= 1) { "Duplicate CKB Spore Cells" }
                            val row = owned.singleOrNull() ?: return@mapNotNull null
                            NativeWallet.json("spore_preview", proof().put("id", route.id).put("data", row.getString("output_data")))
                            WatchedHolding(ActivityAsset.spore(route), route.originalTypeHash, "1")
                        }
                    }
                    read(WatchedAssetKind.CKB_TYPED) { typed = ckbTypedHoldings(lock, at) }
                    Balance(capacity, at.height)
                }
            }
            RecipientChain.STEM -> {
                checkStem()
                val lock = descriptor.getString("stem_lock_hash")
                val (height, cells) = stemCells(lock, null)
                val capacity = units(cells)
                readHoldings(WatchedAssetKind.BRIDGE_TOKEN) {
                    tokens.mapNotNull { token ->
                        val value = units(stemCells(lock, token).second, token.id)
                        WatchedHolding(ActivityAsset.token(token), token.wrappedTypeHash, value).takeIf { value != "0" }
                    }
                }
                readHoldings(WatchedAssetKind.SPORE) {
                    spores.mapNotNull { route ->
                        val records = sporeCells(route, lock).second
                        check(records.length() <= 1) { "Duplicate Stem Spore Cells" }
                        if (records.length() == 0) return@mapNotNull null
                        NativeWallet.json("spore_preview", proof().put("id", route.id).put("lock_hash", lock)
                            .put("cell", records.getString(0)))
                        WatchedHolding(ActivityAsset.spore(route), route.nativeTypeHash, "1")
                    }
                }
                if (cappedConfig != null) readHoldings(WatchedAssetKind.CAPPED_TOKEN) {
                    cappedTokens(descriptor).filter { it.balance != "0" }.map {
                        WatchedHolding(ActivityAsset.capped(it), it.id, it.balance)
                    }
                }
                if (collectibleConfig != null) readHoldings(WatchedAssetKind.COLLECTIBLE) {
                    collectibles(descriptor).filter(NativeCollectible::held).map {
                        WatchedHolding(ActivityAsset.nativeCollectible(it), it.id, "1", it.contentHistory)
                    }
                }
                Balance(capacity, height)
            }
        }
        return WatchedPortfolio(balance, holdings, unavailable, typed)
    }

    private fun sporeCells(route: SporeRoute, lock: String = signer().getString("stem_lock_hash")): Pair<Long, JSONArray> =
        stemCells("/stem/wallet-spore-cells", lock + route.nativeTypeHash.removePrefix("0x"))

    fun sporeHolding(route: SporeRoute): SporeHolding? {
        val original = search(route.originalType, "type", false).singleOrNull()
        val native = sporeCells(route).second
        if (original == null && native.length() != 1) return null
        val body = proof().put("id", route.id)
        if (native.length() == 1) body.put("cell", native.getString(0))
        else body.put("data", requireNotNull(original).getString("output_data"))
        val lock = original?.getJSONObject("output")?.getJSONObject("lock")
        return SporeHolding(SporeIdentity.read(NativeWallet.json("spore_preview", body)),
            lock?.similarScript(signer().getJSONObject("ckb_lock")) == true, native.length() == 1,
            lock?.similarScript(route.escrowLock) == true, original?.optJSONObject("out_point")?.optString("tx_hash"))
    }

    fun sporeArtwork(route: SporeRoute, identity: SporeIdentity, onStem: Boolean): JSONObject {
        val body = proof().put("id", route.id).put("content_hash", identity.contentHash)
        if (onStem) {
            checkStem()
            val cells = sporeCells(route).second
            check(cells.length() == 1) { "The Stem collectible changed while loading." }
            body.put("cell", cells.getString(0))
        } else {
            val original = currentCkbIndex { search(route.originalType, "type", false).singleOrNull() }
                ?: error("The CKB collectible is unavailable.")
            val point = original.getJSONObject("out_point")
            val live = ckbLive(point)
            val output = live.getJSONObject("output")
            val content = live.getJSONObject("data").getString("content")
            check(output.similarOutput(original.getJSONObject("output")) && content == original.getString("output_data")) {
                "The CKB collectible changed while loading."
            }
            body.put("ckb_cell", JSONObject().put("out_point", point).put("output", output).put("output_data", content))
        }
        return NativeWallet.json("spore_artwork", body)
    }

    private fun ckbLive(point: JSONObject, paymentReview: Boolean = false): JSONObject {
        val cell = rpc("get_live_cell", point, true, true) as JSONObject
        checkReviewedInput(cell.getString("status") == "live", paymentReview, "CKB Cell is spent or unavailable")
        return cell.getJSONObject("cell")
    }

    private fun liveType(type: JSONObject, label: String): JSONObject {
        val row = search(type, "type", false).singleOrNull() ?: error("Live $label is unavailable")
        val point = row.getJSONObject("out_point")
        val live = ckbLive(point)
        return JSONObject().put("out_point", point).put("output", live.getJSONObject("output"))
            .put("output_data", live.getJSONObject("data").getString("content"))
    }

    private fun spacePolicy(space: SharedSpace): JSONObject {
        val result = NativeWallet.json("space_policy", proof().put("definition", space.definition))
        check(result.getString("id") == space.id) { "Space policy changed" }
        return result
    }

    private fun checkSpaceDependency(policy: JSONObject) {
        val data = ckbLive(policy.getJSONObject("dependency")).getJSONObject("data").getString("content")
        val points = (NativeWallet.run("space_dependency_points", JSONObject().put("data", data)) as JSONArray).objects()
        val programs = points.map { ckbLive(it).getJSONObject("output").optJSONObject("type") }
        check(programs.filterNotNull().any {
            NativeWallet.run("space_dependency_program", JSONObject().put("type", it)) == true
        }) { "The CKB genesis multisig program is unavailable" }
    }

    private fun ckbNetworkTime(): Long {
        val info = rpc("get_blockchain_info") as JSONObject
        return hexLong(info.getString("median_time")) / 1000
    }

    fun spaceNetworkTime(chain: RecipientChain): Long = when (chain) {
        RecipientChain.CKB -> {
            checkCkb()
            ckbNetworkTime()
        }
        RecipientChain.STEM -> {
            checkStem()
            stemVaultClock().getLong("timestamp_ms") / 1000
        }
    }

    private fun stemVaultHoldings(request: JSONObject, lock: String, network: JSONObject): JSONObject = request.apply {
        if (cappedConfig != null && network.optBoolean("wallet_capped_cells_v1")) {
            put("capped_cells", cappedCells(lock).second.getJSONArray("cells"))
        }
        if (collectibleConfig != null && network.optBoolean("wallet_collectible_cells_v1")) {
            put("collectible_cells", collectibleCells(lock).second.getJSONArray("cells"))
        }
        if (tokens.isNotEmpty()) put("token_cells", JSONObject().apply {
            for (asset in tokens) put(asset.id, stemCells(lock, asset).second)
        })
        if (spores.isNotEmpty()) put("spore_cells", JSONObject().apply {
            for (asset in spores) put(asset.id, sporeCells(asset, lock).second)
        })
    }

    fun spaceBalance(space: SharedSpace): SpaceBalance {
        if (space.chain == RecipientChain.STEM) {
            val network = checkStem()
            val policy = spacePolicy(space)
            val lock = policy.getString("lock_hash")
            val (_, cells) = stemCells(lock, null)
            val request = proof().put("definition", space.definition).put("cells", cells)
                .put("code", stemLive(policy.getJSONObject("dependency")))
            val result = NativeWallet.json("space_balance", stemVaultHoldings(request, lock, network))
            return SpaceBalance(result.getString("capacity"), stemVaultClock().getLong("timestamp_ms") / 1000, spaceAssets(result))
        }
        checkCkb()
        val policy = spacePolicy(space)
        checkSpaceDependency(policy)
        val cells = currentCkbIndex { search(policy.getJSONObject("lock"), "lock", false) }
        val result = NativeWallet.json("space_balance", proof().put("definition", space.definition).put("cells", cells.asJson()))
        return SpaceBalance(result.getString("capacity"), ckbNetworkTime(), spaceAssets(result))
    }

    private fun spaceAssets(result: JSONObject): List<PaymentAssetOption> = result.getJSONArray("assets").objects().map {
        val kind = PaymentAssetKind.valueOf(it.getString("kind").uppercase())
        if (kind.quantity) PaymentAssetOption(kind, it.getString("id"), it.getString("symbol"),
            decimalUnits(it.getString("amount"), it.getInt("decimals")))
        else PaymentAssetOption(kind, it.getString("id"), it.getString("label"), null)
    }

    private fun stemVaultClock(): JSONObject = NativeWallet.json("stem_header_time", stemRequest())

    private fun governanceNetwork(): JSONObject {
        check(governanceConfig != null) { "This profile has no STEM governance deployment" }
        return checkStem().also { check(it.optBoolean("wallet_lock_snapshot_v1")) {
            "Connect an updated Stem node to view community Cells"
        } }
    }

    private fun governanceCells(lock: String) = stemCells("/stem/wallet-lock-snapshot", lock).second

    private fun governanceAssets(lock: String, network: JSONObject, community: JSONObject?): List<GovernanceAsset> {
        val request = if (community == null) base() else proof().put("community", community)
        request.put("cells", stemCells(lock, null).second)
        val holdings = NativeWallet.json("governance_holdings", stemVaultHoldings(request, lock, network))
        return listOf(GovernanceAsset.capacity(holdings.getString("capacity"))) +
            holdings.getJSONArray("assets").objects().map(GovernanceAsset::read).sortedBy { it.label.lowercase() }
    }

    fun governanceWalletAssets(): List<GovernanceAsset> =
        governanceAssets(signer().getString("stem_lock_hash"), governanceNetwork(), null)

    private fun governanceState(reference: JSONObject, location: JSONObject, time: Long): JSONObject =
        NativeWallet.json("governance_inspect", proof().put("community", reference).put("network_time_ms", time)
            .put("state_cells", governanceCells(location.getString("state_lock"))))

    fun governance(reference: JSONObject, walletAssets: Boolean = true): GovernanceSnapshot {
        val network = governanceNetwork()
        val location = NativeWallet.json("governance_location", proof().put("community", reference))
        val clock = stemVaultClock()
        val time = clock.getLong("timestamp_ms")
        val state = governanceState(reference, location, time)
        val treasury = governanceAssets(location.getString("treasury_lock"), network, reference)
        val balance = if (walletAssets) governanceAssets(signer().getString("stem_lock_hash"), network, null) else emptyList()
        return GovernanceSnapshot(state, treasury, balance, clock.getLong("height"), time)
    }

    fun governanceInvitation(reference: JSONObject): GovernanceInvitation {
        governanceNetwork()
        val request = proof().put("community", reference)
        val location = NativeWallet.json("governance_location", request)
        return GovernanceInvitation(NativeWallet.json("governance_invitation",
            request.put("state_cells", governanceCells(location.getString("state_lock")))))
    }

    fun governancePlan(form: JSONObject, receipts: List<Receipt>): Plan {
        val network = governanceNetwork()
        val clock = stemVaultClock()
        val time = clock.getLong("timestamp_ms")
        val operation = GovernanceOperation.read(form.getString("operation"))
        val owner = signer().getString("stem_lock_hash")
        val request = JSONObject(form.toString()).put("profile", profile)
            .put("sender_args", signer().getString("args")).put("account_index", signer().optInt("account_index"))
            .put("network_time_ms", time).put("bond_per_byte", network.getLong("bond_per_byte"))
            .put("state_overhead", network.getLong("state_overhead"))
            .put("stem_code", stemLive(stem.getJSONObject("lock_dep")))
            .put("governance_code", stemLive(checkNotNull(governanceConfig).getJSONObject("dep")))
        fun available(cells: JSONArray) = availableStemCells(JSONObject().put("cells", cells), receipts)
        request.put("stem_cells", available(stemCells().second))
        var usesTypedAssets = false
        if (operation != GovernanceOperation.CREATE) {
            val reference = request.getJSONObject("community")
            val locationRequest = proof().put("community", reference)
            if (operation == GovernanceOperation.RELEASE) locationRequest.put("proposal", form.getLong("proposal")).put("owner", owner)
            val location = NativeWallet.json("governance_location", locationRequest)
            val state = governanceState(reference, location, time)
            val point = state.getJSONObject("state_point").outPointBytes()
            check(form.optString("expected_state") == point) { "The proposal changed. Refresh the community and review it again." }
            check(point !in reservedInputs(false, receipts)) { "Wait for the pending community transaction to confirm" }
            request.put("state_cell", state.getString("state_cell"))
            val proposal = state.getJSONArray("proposals").objects().firstOrNull { it.getLong("id") == form.optLong("proposal") }
            val rules = proposal?.getJSONObject("rules") ?: state.getJSONObject("charter").getJSONObject("rules")
            val power = rules.getJSONObject("power").getString("kind")
            when (operation) {
                GovernanceOperation.PROPOSE, GovernanceOperation.VOTE -> if (power != "capacity") {
                    request.put("stake_cells", available(governanceCells(owner)))
                    usesTypedAssets = true
                }
                GovernanceOperation.RELEASE -> {
                    request.put("escrow_cells", available(governanceCells(location.getString("escrow_lock"))))
                    usesTypedAssets = power != "capacity"
                }
                GovernanceOperation.EXECUTE -> {
                    val decision = proposal?.getJSONObject("decision")
                    if (decision?.getString("kind") == "payment") {
                        request.put("treasury_cells", available(governanceCells(location.getString("treasury_lock"))))
                        usesTypedAssets = decision.getJSONObject("asset").getString("kind") != "capacity"
                    }
                }
                else -> Unit
            }
        }
        if (usesTypedAssets) {
            val candidates = listOfNotNull(cappedConfig, collectibleConfig).map { it.getJSONObject("dep") } +
                tokens.map(BridgeToken::wrappedDep) + spores.map(SporeRoute::endpointDep)
            val material = candidates.distinctBy { it.outPointBytes() }.mapNotNull { point ->
                runCatching { point to stemLive(point) }.getOrNull()
            }
            request.put("asset_code", JSONArray(material.map { it.second }))
                .put("asset_code_points", material.map { it.first }.asJson())
        }
        val review = NativeWallet.json("governance_prepare", request)
        val reviewedTypes = review.getJSONObject("action_review").optJSONArray("voting_collectibles")
        request.optJSONArray("stake_types")?.let { requested ->
            fun JSONArray.hashes() = List(length(), ::getString).sorted()
            check(requested.hashes() == reviewedTypes?.hashes()) { "Reviewed voting collectibles differ from the request" }
        }
        reviewedTypes?.let { types ->
            val supplied = request.optJSONObject("voting_collectible_labels")
            val labels = JSONObject()
            val saved = if (operation == GovernanceOperation.RELEASE) receipts.mapNotNull { receipt ->
                receipt.governance?.let(::JSONObject)?.optJSONObject("voting_collectible_labels")
            } else emptyList()
            repeat(types.length()) { index ->
                val type = types.getString(index)
                val name = supplied?.optString(type)?.takeIf(String::isNotBlank) ?: saved.firstNotNullOfOrNull {
                    it.optString(type).takeIf(String::isNotBlank)
                }
                labels.put(type, name)
            }
            request.put("voting_collectible_labels", labels)
        }
        return reviewedPlan(Action.STEM_GOVERNANCE, review.getString("treasury_address"), request, review, clock.getLong("height"))
    }

    private fun signGovernance(plan: Plan, phrase: ByteArray): Receipt {
        val network = governanceNetwork()
        val request = plan.request
        check(network.getLong("bond_per_byte") == request.getLong("bond_per_byte") &&
            network.getLong("state_overhead") == request.getLong("state_overhead")) { "Stem storage bonds changed since review" }
        val originals = listOfNotNull(request.optString("state_cell").takeIf(String::isNotBlank)) +
            listOf("stem_cells", "stake_cells", "escrow_cells", "treasury_cells").flatMap { key ->
                request.optJSONArray(key)?.let { rows -> List(rows.length(), rows::getString) }.orEmpty()
            }
        val byPoint = originals.associateBy { "0x" + it.removePrefix("0x").take(72).lowercase() }
        val state = request.optString("state_cell").takeIf(String::isNotBlank)?.let { "0x" + it.removePrefix("0x").take(72).lowercase() }
        val points = plan.review.getJSONArray("inputs")
        points.objects().forEach { point ->
            val key = point.outPointBytes()
            val stale = if (key == state) GOVERNANCE_STALE_REVIEW else "A community Cell changed since review"
            check(stemLive(point, stale).equals(byPoint[key], true)) { stale }
        }
        check(stemLive(stem.getJSONObject("lock_dep")) == request.getString("stem_code") &&
            stemLive(checkNotNull(governanceConfig).getJSONObject("dep")) == request.getString("governance_code")) {
            "The Stem governance program changed since review"
        }
        request.optJSONArray("asset_code_points")?.objects()?.forEachIndexed { index, point ->
            check(stemLive(point) == request.getJSONArray("asset_code").getString(index)) { "An asset program changed since review" }
        }
        val operation = GovernanceOperation.read(request.getString("operation"))
        val action = plan.review.getJSONObject("action_review")
        val clock = stemVaultClock()
        val now = clock.getLong("timestamp_ms")
        if (operation == GovernanceOperation.PROPOSE) {
            val duration = plan.review.getJSONObject("charter").getJSONObject("rules").getLong("duration_ms")
            check(now - request.getLong("network_time_ms") <= minOf(120_000L, duration / 2)) { "The proposal review expired. Review it again." }
        }
        if (operation == GovernanceOperation.VOTE) check(now < action.getLong("closes_ms")) { "Voting has closed" }
        val signed = NativeWallet.json("governance_sign", request, phrase)
        check(signed.getString("id") == plan.review.getString("id") &&
            signed.getJSONObject("action_review").toString() == action.toString()) { "Signed governance action differs from review" }
        val summary = JSONObject(action.toString()).put("community", GovernanceCommunity.reviewed(signed).encode())
            .put("deposit_locked", signed.getString("deposit_locked")).put("deposit_returned", signed.getString("deposit_returned"))
            .put("asset_label", request.optString("asset_label")).put("asset_decimals", request.optInt("asset_decimals", 0))
            .put("payout_label", request.optString("payout_label")).put("payout_decimals", request.optInt("payout_decimals", 0))
            .put("charter_asset", request.optJSONObject("charter_asset"))
            .put("voting_collectible_labels", request.optJSONObject("voting_collectible_labels"))
        return Receipt(signed.getString("id"), plan.action, plan.recipient, "0", signed.getString("fee"),
            identity, signed.getString("transaction"), points.toString(), maxOf(1L, clock.getLong("height") + 1),
            governance = summary.toString())
    }

    private fun stemCouncilSnapshot(lock: String, network: JSONObject): JSONArray {
        check(network.optBoolean("wallet_lock_snapshot_v1")) { "Connect an updated Stem node to verify the full treasury" }
        return stemCells("/stem/wallet-lock-snapshot", lock).second
    }

    private fun stemTreasuryDependencies(space: SharedSpace, lock: String, plain: JSONArray, code: String, network: JSONObject): JSONArray {
        val request = stemVaultHoldings(proof().put("definition", space.definition).put("cells", plain).put("code", code), lock, network)
        val assets = spaceAssets(NativeWallet.json("space_balance", request))
        val programs = assets.map { asset ->
            when (asset.kind) {
                PaymentAssetKind.CAPPED -> checkNotNull(cappedConfig).getJSONObject("dep")
                PaymentAssetKind.COLLECTIBLE -> checkNotNull(collectibleConfig).getJSONObject("dep")
                PaymentAssetKind.TOKEN -> tokens.first { it.id == asset.id }.wrappedDep
                PaymentAssetKind.SPORE -> spores.first { it.id == asset.id }.endpointDep
            }
        }.distinctBy { it.outPointBytes() }.map(::stemLive)
        val metadata = listOfNotNull(request.optJSONArray("capped_cells"), request.optJSONArray("collectible_cells"))
            .flatMap { rows -> List(rows.length(), rows::getString) }
        return JSONArray((programs + metadata).distinctBy { it.removePrefix("0x").take(72).lowercase() })
    }

    private fun prepareStemSpace(space: SharedSpace, request: JSONObject, lifetimeDays: Int, receipts: List<Receipt>,
        asset: PaymentAsset?, motion: JSONObject?): SpaceProposal {
        val network = checkStem()
        val policy = spacePolicy(space)
        val lock = policy.getString("lock_hash")
        val plain = stemCells(lock, null).second
        val code = stemLive(policy.getJSONObject("dependency"))
        val rotate = motion?.optString("kind") == "policy"
        val cells = if (rotate) stemCouncilSnapshot(lock, network) else plain
        val available = availableStemCells(JSONObject().put("cells", cells), receipts)
        if (rotate) {
            check(available.length() == cells.length()) { "Wait for pending treasury transactions before changing rules" }
            request.put("treasury_dependencies", stemTreasuryDependencies(space, lock, plain, code, network))
        }
        if (asset != null) {
            val (dependency, assetCells) = when (asset.kind) {
                PaymentAssetKind.CAPPED -> checkNotNull(cappedConfig).getJSONObject("dep") to cappedCells(lock).second.getJSONArray("cells")
                PaymentAssetKind.COLLECTIBLE -> checkNotNull(collectibleConfig).getJSONObject("dep") to collectibleCells(lock).second.getJSONArray("cells")
                PaymentAssetKind.TOKEN -> {
                    val token = tokens.firstOrNull { it.id == asset.id } ?: error("This xUDT lane is unavailable")
                    token.wrappedDep to stemCells(lock, token).second
                }
                PaymentAssetKind.SPORE -> {
                    val spore = spores.firstOrNull { it.id == asset.id } ?: error("This Spore route is unavailable")
                    spore.endpointDep to sporeCells(spore, lock).second
                }
            }
            request.put("asset", asset.encode()).put("asset_cells", availableStemCells(JSONObject().put("cells", assetCells), receipts))
                .put("asset_code", stemLive(dependency))
        }
        val clock = stemVaultClock()
        val networkTime = clock.getLong("timestamp_ms") / 1000
        val deadline = maxOf(networkTime, java.time.Instant.now().epochSecond, space.unlockAt) + lifetimeDays * 86_400L
        if (motion != null) request.put("motion", motion).put("from_height", maxOf(1L, clock.getLong("height")))
        val result = NativeWallet.json("space_compose", request.put("approval_deadline", deadline)
            .put("bond_per_byte", network.getLong("bond_per_byte")).put("state_overhead", network.getLong("state_overhead"))
            .put("cells", available).put("code", code))
        return SpaceProposal.read(result)
    }

    fun prepareSpaceProposal(space: SharedSpace, title: String, recipient: String, amount: String, fee: String,
        lifetimeDays: Int, receipts: List<Receipt>, asset: PaymentAsset? = null, motion: JSONObject? = null): SpaceProposal {
        require(lifetimeDays in 1..30) { "Choose an approval period of 1–30 days" }
        val request = proof().put("definition", space.definition).put("title", title)
            .put("recipient", recipient).put("amount", amount.ifBlank { "0" }).put("fee", fee)
        if (space.chain == RecipientChain.STEM) {
            return prepareStemSpace(space, request, lifetimeDays, receipts, asset, motion)
        }
        checkCkb()
        val policy = spacePolicy(space)
        checkSpaceDependency(policy)
        val reserved = reservedInputs(true, receipts)
        val rotation = motion?.optString("kind") == "policy"
        val live = currentCkbIndex { search(policy.getJSONObject("lock"), "lock", asset == null && !rotation) }
        val cells = live.filterNot { it.getJSONObject("out_point").outPointBytes() in reserved }
        check(!rotation || cells.size == live.size) { "Wait for the pending treasury transaction before proposing a rule change" }
        val deadline = maxOf(ckbNetworkTime(), java.time.Instant.now().epochSecond, space.unlockAt) + lifetimeDays * 86_400L
        val draft = NativeWallet.json("space_compose",
            request.put("approval_deadline", deadline).put("cells", cells.asJson()).put("asset", asset?.encode()).put("motion", motion))
        val origins = draft.getJSONArray("inputs").objects().map { it.getString("tx_hash") }.distinct().map { hash ->
            val origin = ckbTransaction(hash) ?: error("A proposal input origin is unavailable")
            check(origin.getJSONObject("tx_status").getString("status") == "committed") { "Wait for the space funds to confirm" }
            origin.getJSONObject("transaction").put("witnesses", JSONArray())
        }
        val packet = draft.getJSONObject("packet").put("origins", origins.asJson())
        require(packet.toString().toByteArray(Charsets.UTF_8).size <= MAX_SPACE_FILE_BYTES) { "Proposal is too large to share" }
        return SpaceProposal.read(NativeWallet.json("space_inspect", proof().put("packet", packet)))
    }

    fun finalizeSpaceProposal(proposal: SpaceProposal, receipts: List<Receipt>): Receipt {
        if (proposal.space.chain == RecipientChain.STEM) return finalizeStemSpace(proposal, receipts)
        checkCkb()
        val policy = spacePolicy(proposal.space)
        checkSpaceDependency(policy)
        val packet = JSONObject(proposal.packet)
        val result = NativeWallet.json("space_finalize", proof().put("packet", packet))
        val summary = result.getJSONObject("summary")
        check(summary.getString("id") == proposal.id) { "The reviewed proposal changed" }
        val networkTime = ckbNetworkTime()
        check(networkTime >= summary.getLong("unlock_at")) { "CKB has not reached the unlock time" }
        check(networkTime < summary.getLong("approval_deadline") && !proposal.expired) { "Approval period has ended" }
        val points = summary.getJSONArray("inputs")
        val motion = summary.optJSONObject("motion")
        if (motion?.optString("kind") == "policy") {
            val reviewed = points.objects().map { it.outPointBytes() }.toSet()
            val live = currentCkbIndex { search(policy.getJSONObject("lock"), "lock", false) }
                .map { it.getJSONObject("out_point").outPointBytes() }.toSet()
            check(live == reviewed) { "The council balance changed. Start a new rule-change proposal." }
        }
        val reserved = reservedInputs(true, receipts)
        for (point in points.objects()) {
            check(point.outPointBytes() !in reserved) { "A selected Cell is reserved by a pending transaction" }
            val current = ckbLive(point)
            val output = current.getJSONObject("output")
            check(output.getJSONObject("lock").similarScript(policy.getJSONObject("lock"))) { "A selected space Cell changed" }
        }
        val asset = summary.optJSONObject("asset")
        val token = asset?.takeIf { it.getString("kind") == "token" }?.let(TokenTransfer::read)
        val spore = asset?.takeIf { it.getString("kind") == "spore" }
        return Receipt(summary.getString("tx_id"), Action.CKB_SPACE_PAYMENT, summary.getString("recipient"),
            summary.getString("amount"), summary.getString("fee"), identity, result.getJSONObject("transaction").toString(),
            points.toString(), 1, token = token, spore = spore?.toString(), spaceProposal = proposal.id,
            spaceMotion = motion?.put("title", proposal.title)?.toString())
    }

    private fun finalizeStemSpace(proposal: SpaceProposal, receipts: List<Receipt>): Receipt {
        val network = checkStem()
        val clock = stemVaultClock()
        val time = clock.getLong("timestamp_ms") / 1000
        val policy = spacePolicy(proposal.space)
        val packet = JSONObject(proposal.packet)
        check(time >= proposal.space.unlockAt) { "Stem has not reached the unlock time" }
        check(time < proposal.deadline && !proposal.expired) { "Approval period has ended" }
        check(network.getLong("bond_per_byte") == packet.getLong("bond_per_byte") &&
            network.getLong("state_overhead") == packet.getLong("state_overhead")) { "Stem storage bonds changed since review" }
        val result = NativeWallet.json("space_finalize", proof().put("packet", packet))
        val summary = result.getJSONObject("summary")
        check(summary.getString("id") == proposal.id && summary.getString("tx_id") == proposal.txId) { "The reviewed proposal changed" }
        val reserved = reservedInputs(false, receipts)
        val points = summary.getJSONArray("inputs")
        val originals = packet.getJSONArray("cells")
        val motion = summary.optJSONObject("motion")
        if (motion?.optString("kind") == "policy") {
            val snapshot = stemCouncilSnapshot(policy.getString("lock_hash"), network)
            val live = List(snapshot.length()) { "0x" + snapshot.getString(it).removePrefix("0x").take(72) }.toSet()
            check(live == points.objects().map { it.outPointBytes() }.toSet()) { "The council balance changed. Start a new rule-change proposal." }
            val material = packet.optJSONArray("treasury_dependencies") ?: JSONArray()
            val dependencies = motion.getJSONArray("dependencies")
            for ((index, point) in dependencies.objects().withIndex()) {
                val stale = "A treasury dependency changed. Start a new rule-change proposal."
                check(stemLive(point, stale).equals(material.getString(index), true)) { stale }
            }
        }
        for ((index, point) in points.objects().withIndex()) {
            check(point.outPointBytes() !in reserved) { "A selected Cell is reserved by a pending transaction" }
            check(stemLive(point).equals(originals.getString(index), true)) { "A selected Stem vault Cell changed" }
        }
        check(stemLive(policy.getJSONObject("dependency")).equals(packet.getString("code"), true)) { "The Stem vault Lock changed" }
        val asset = summary.optJSONObject("asset")
        if (asset != null) {
            val reviewed = packet.getJSONObject("asset")
            check(stemLive(asset.getJSONObject("dependency")).equals(reviewed.getString("code"), true)) { "The asset program changed" }
            asset.optJSONObject("reference")?.let { point ->
                val stale = "The asset metadata changed. Create a new proposal."
                check(stemLive(point, stale).equals(reviewed.getString("reference"), true)) { stale }
            }
        }
        return Receipt(proposal.txId, Action.STEM_SPACE_PAYMENT, summary.getString("recipient"), summary.getString("amount"),
            summary.getString("fee"), identity, result.getString("transaction"), points.toString(), maxOf(1, clock.getLong("height") + 1),
            spaceProposal = proposal.id, spaceAsset = asset?.toString(), spaceMotion = motion?.put("title", proposal.title)?.toString())
    }

    fun verifyCouncilResult(proposal: SpaceProposal, knownStemHeight: Long? = null): Pair<CouncilResult, SharedSpace?> {
        require(proposal.space.council) { "Choose a council proposal" }
        if (proposal.space.chain == RecipientChain.STEM) return verifyStemCouncilResult(proposal, knownStemHeight)
        checkCkb()
        val reply = ckbTransaction(proposal.txId) ?: error("This proposal has not been committed on CKB")
        val status = reply.getJSONObject("tx_status")
        check(status.getString("status") == "committed") { "This proposal has not been committed on CKB" }
        val (height, block) = confirmedBlock(status.getString("block_hash"))
        check(tip() - height + 1 >= (bridge?.getLong("confirmations") ?: 1)) { "The council transaction is awaiting confirmation depth" }
        val request = proof().put("packet", JSONObject(proposal.packet)).put("transaction", reply.getJSONObject("transaction"))
        val result = NativeWallet.json("space_confirm", ckbInclusion(request, proposal.txId, block))
        check(result.getString("id") == proposal.id && result.getString("tx_id") == proposal.txId &&
            rpc("get_block_hash", "0x" + height.toString(16)).toString().equals(block, true)) { "The council transaction was reorganized" }
        val successor = result.optJSONObject("motion")?.optJSONObject("successor")?.let(SharedSpace::read)
        return CouncilResult(proposal.id, proposal.txId, proposal.space.id, height, successor?.id) to successor
    }

    fun discoverVaultSpend(reference: VaultSpendReference): VaultSpendEvidence {
        if (reference.chain == RecipientChain.STEM) return discoverStemVaultSpend(reference)
        require(reference.genesis.equals(ckbGenesis, true)) { "Vault transaction belongs to a different network" }
        checkCkb()
        val reply = ckbTransaction(reference.txId) ?: error("The vault transaction is unavailable")
        val status = reply.getJSONObject("tx_status")
        check(status.getString("status") == "committed") { "The vault transaction is not confirmed" }
        val (height, block) = confirmedBlock(status.getString("block_hash"))
        check(tip() - height + 1 >= (bridge?.getLong("confirmations") ?: 1)) { "The vault transaction is awaiting confirmation depth" }
        val request = ckbInclusion(proof().put("tx_id", reference.txId).put("transaction", reply.getJSONObject("transaction")),
            reference.txId, block)
        val origins = NativeWallet.json("space_ckb_discover_spend", request).getJSONArray("origins")
        val transactions = JSONArray()
        for (index in 0 until origins.length()) {
            val tx = ckbTransaction(origins.getString(index))?.optJSONObject("transaction")
                ?: error("The node does not have the vault input transaction")
            transactions.put(tx)
        }
        val spaces = NativeWallet.json("space_ckb_discover_spend", request.put("origins", transactions))
            .getJSONArray("spaces").objects().map(SharedSpace::read)
        return VaultSpendEvidence(reference, height, block, spaces).also(::requireVaultSpendCurrent)
    }

    fun requireVaultSpendCurrent(evidence: VaultSpendEvidence) {
        if (evidence.reference.chain == RecipientChain.STEM) return // The committee certificate establishes finality.
        check(rpc("get_block_hash", "0x" + evidence.height.toString(16)).toString().equals(evidence.blockHash, true)) {
            "The vault transaction was reorganized"
        }
    }

    private var vaultDiscovery: StemVaultDiscovery? = null

    private fun discoverStemVaultSpend(reference: VaultSpendReference): VaultSpendEvidence {
        require(reference.genesis.equals(stem.getString("genesis"), true)) { "Vault transaction belongs to a different network" }
        require(profile.optJSONObject("shared_vault") != null) { "This profile has no Stem shared-vault deployment" }
        val node = checkStem()
        val tip = stemHeight()
        val lookup = { from: Long, through: Long, ids: Set<String> ->
            check(node.optBoolean("wallet_execution_scan_v1")) { "Connect a Stem archive to look up this vault transaction" }
            NativeWallet.json("stem_wallet_execution", proof().put("from", from).put("through", through).put("ids", JSONArray(ids.toList())))
        }
        val scan = vaultDiscovery?.takeIf { it.reference == reference } ?: StemVaultDiscovery(reference, tip)
            .also { vaultDiscovery = it }
        val location = scan.location ?: if (reference.height != null) {
            require(reference.height <= tip) { "The vault transaction is not confirmed" }
            val index = blockPosition(reference.height, reference.txId) ?: error("The transaction is missing from this Stem block")
            ExecutionLocation(reference.height, index)
        } else {
            scan.spend.advance(lookup)
            scan.spend.found[reference.txId] ?: if (scan.spend.complete) {
                vaultDiscovery = null
                error("The archive does not have the Stem vault transaction")
            } else error("More archived blocks remain. Review again to continue the search.")
        }
        scan.location = location
        val request = proof().put("height", location.height).put("index", location.index).put("id", reference.txId)
        val originSearch = scan.originSearch ?: run {
            val discovered = NativeWallet.json("space_stem_discover_spend", request)
            val ids = discovered.getJSONArray("origins").let { list -> (0 until list.length()).map(list::getString).toSet() }
            VaultExecutionSearch(ids, location.height).also { scan.originSearch = it }
        }
        originSearch.advance(lookup)
        for ((id, origin) in originSearch.found) {
            if (id in scan.origins) continue
            check(origin.height < location.height || origin.height == location.height && origin.index < location.index) {
                "The input transaction does not precede the vault spend"
            }
            val data = "0x" + leHex(origin.index.toLong(), 4)
            val result = stemQuery("/stem/execution", data, origin.height)
            check(result.getLong("height") == origin.height) { "The vault input block differs" }
            scan.origins[id] = result.getJSONObject("value").getString("transaction")
        }
        val result = try {
            NativeWallet.json("space_stem_discover_spend", request.put("origins", JSONArray(scan.origins.values.toList())))
        } catch (failure: Exception) {
            // Forget untrusted origin replies so a healthy archive can answer a retry.
            vaultDiscovery = null
            throw failure
        }
        val spaces = result.getJSONArray("spaces").objects().map(SharedSpace::read)
        if (!originSearch.complete && spaces.size < result.getInt("candidate_count")) {
            error("More archived blocks remain. Review again to continue the search.")
        }
        vaultDiscovery = null
        check(spaces.isNotEmpty()) { "The archive did not prove a supported Stem vault input" }
        return VaultSpendEvidence(reference.copy(height = location.height), location.height, result.getString("block"), spaces)
    }

    private val councilScan = mutableMapOf<String, Long>()

    private fun verifyStemCouncilResult(proposal: SpaceProposal, knownHeight: Long?): Pair<CouncilResult, SharedSpace?> {
        val node = checkStem()
        val location = if (knownHeight != null) {
            ExecutionLocation(knownHeight, blockPosition(knownHeight, proposal.txId) ?: error("The transaction is missing from this Stem block"))
        } else {
            check(node.optBoolean("wallet_activity_v1") && walletExecutionScanSupported) {
                "Connect a Stem archive to locate this council decision"
            }
            locateStemCouncilResult(proposal)
        }
        val evidence = NativeWallet.json("prove_execution", proof().put("height", location.height).put("index", location.index)
            .put("id", proposal.txId).put("council_packet", JSONObject(proposal.packet)))
        val result = evidence.getJSONObject("council")
        check(result.getString("id") == proposal.id && result.getString("tx_id") == proposal.txId) { "The certified motion differs" }
        val successor = result.optJSONObject("motion")?.optJSONObject("successor")?.let(SharedSpace::read)
        councilScan.remove(proposal.id)
        return CouncilResult(proposal.id, proposal.txId, proposal.space.id, location.height, successor?.id) to successor
    }

    private fun locateStemCouncilResult(proposal: SpaceProposal): ExecutionLocation {
        val tip = stemHeight()
        var start = councilScan[proposal.id] ?: proposal.summary.getLong("from_height")
        repeat(8) {
            check(start <= tip) { "This council decision has not been certified on Stem" }
            val found = NativeWallet.json("stem_wallet_execution", proof().put("from", start).put("through", tip)
                .put("ids", JSONArray(listOf(proposal.txId))))
            found.getJSONArray("positions").objects().firstOrNull()?.let {
                return ExecutionLocation(it.getLong("height"), it.getInt("index"))
            }
            val scanned = found.optLongOrNull("scanned_through") ?: error("No Stem execution records are available yet")
            start = scanned + 1L
            councilScan[proposal.id] = start
        }
        error("Checked through Stem block ${start - 1}. Check the on-chain result again to continue.")
    }

    private fun checkRegistryCode() {
        val config = staking ?: error("Import a Stake Registry profile")
        val code = ckbLive(config.getJSONObject("registry_dep")).getJSONObject("data").getString("hash")
        check(code.equals(config.getJSONObject("registry_type").getString("code_hash"), true)) {
            "CKB Stake Registry executable differs from the profile"
        }
    }

    private fun stakeObservation(watchAddress: String?) = if (watchAddress == null) base() else proof().put("watch_address", watchAddress)

    private fun stakeValidators(watchAddress: String?): StakeRegistrySnapshot {
        val config = stakeRoute ?: return StakeRegistrySnapshot(emptyList(), emptyMap())
        checkCkb()
        val registry = liveType(config.getJSONObject("registry_type"), "Stake Registry")
        val positions = stakingCells(config.getJSONObject("validator_lock"), config.getInt("validator_data_length"))
        val records = NativeWallet.json("stake_summary", stakeObservation(watchAddress).put("registry", registry)
            .put("validator_positions", positions.asJson()))
            .getJSONArray("validators").objects()
        val retirementCells = records.mapNotNull { record ->
            record.optJSONObject("retirement_cell")?.let { record.getString("key") to it }
        }.toMap()
        return StakeRegistrySnapshot(records.map(StakeValidator::read), retirementCells)
    }

    private fun stakingCells(lock: JSONObject, bytes: Int): List<JSONObject> {
        val range = JSONArray(listOf("0x" + bytes.toString(16), "0x" + (bytes + 1).toString(16)))
        val key = JSONObject().put("script", lock).put("script_type", "lock").put("script_search_mode", "exact")
            .put("filter", JSONObject().put("output_data_len_range", range))
        return ckbCellRows(key)
    }

    fun stakeDelegations(verifyOwn: Boolean, watchAddress: String? = null): List<StakeDelegation> {
        val route = stakeRoute ?: return emptyList()
        checkCkb()
        val rows = stakingCells(route.getJSONObject("delegation_lock"), route.getInt("delegation_data_length"))
        val candidates = rows.mapNotNull { row ->
            val point = row.getJSONObject("out_point")
            val identity = point.outPointBytes()
            val cached = if (watchAddress == null) delegationHeads[identity] else null
            if (cached != null && (!verifyOwn || !cached.position.owned || cached.origin?.let(::canonicalStakeOrigin) == true)) {
                return@mapNotNull cached.position
            }
            val hash = point.getString("tx_hash")
            val origin = ckbTransaction(hash) ?: error("Delegation transaction is unavailable")
            val status = origin.getJSONObject("tx_status")
            check(status.getString("status") == "committed") { "Delegation is awaiting CKB confirmation" }
            val request = stakeObservation(watchAddress).put("position", row).put("transaction", origin.getJSONObject("transaction"))
            val parsed = (NativeWallet.run("stake_delegation_position", request) as? JSONObject)
                ?.let(StakeDelegation::read) ?: return@mapNotNull null
            val observed = if (verifyOwn && parsed.owned) {
                val block = status.getString("block_hash")
                val evidence = NativeWallet.json("stake_delegation_position", ckbInclusion(request, hash, block))
                val verified = StakeDelegation.read(evidence)
                val anchor = CkbStakeOrigin(evidence.getLong("origin_height"), block)
                check(verified.verified && anchor.height == hexLong(row.getString("block_number")) && canonicalStakeOrigin(anchor)) {
                    "Delegation origin was reorganized"
                }
                val withdrawal = if (verified.pending != "0" && verified.cutoff > 0)
                    Math.addExact(anchor.height, route.getLong("unbonding_blocks")) else null
                IndexedDelegation(verified.copy(withdrawalBlock = withdrawal), anchor)
            } else IndexedDelegation(parsed)
            if (watchAddress == null) delegationHeads[identity] = observed
            observed.position
        }
        if (watchAddress == null) delegationHeads.keys.retainAll(rows.map { it.getJSONObject("out_point").outPointBytes() }.toSet())
        return candidates.sortedWith(compareBy(StakeDelegation::validator, StakeDelegation::identity))
    }

    private fun canonicalStakeOrigin(origin: CkbStakeOrigin) =
        rpc("get_block_hash", "0x" + origin.height.toString(16)).toString().equals(origin.hash, true)

    private fun stakeRetirementBlock(point: JSONObject, at: CkbIndexTip): Long? {
        return try {
            val live = ckbLive(point)
            val cell = JSONObject().put("out_point", point).put("output", live.getJSONObject("output"))
                .put("output_data", live.getJSONObject("data").getString("content"))
            val hash = point.getString("tx_hash")
            val origin = ckbTransaction(hash) ?: return null
            val status = origin.getJSONObject("tx_status")
            if (status.getString("status") != "committed") return null
            val block = status.getString("block_hash")
            val body = JSONObject().put("position", cell).put("transaction", origin.getJSONObject("transaction"))
            val result = NativeWallet.json("stake_position_origin", ckbInclusion(body, hash, block))
            val anchor = CkbStakeOrigin(result.getLong("origin_height"), block)
            if (anchor.height > at.height || !canonicalStakeOrigin(anchor)) return null
            Math.addExact(anchor.height, checkNotNull(stakeRoute).getLong("unbonding_blocks"))
        } catch (_: Exception) {
            null
        }
    }

    fun stakePortfolio(watchAddress: String? = null): StakePortfolio = scanCkbIndex { at ->
        val registry = stakeValidators(watchAddress)
        val delegations = try {
            stakeDelegations(verifyOwn = true, watchAddress = watchAddress).filter { it.owned && it.verified }
        } catch (moved: CkbIndexMoved) {
            throw moved
        } catch (failure: Exception) {
            if (watchAddress != null) throw failure
            null
        }
        val delegated = delegations.orEmpty().filter { it.pending == "0" && it.active != "0" }.mapTo(mutableSetOf(), StakeDelegation::validator)
        val validators = registry.validators.map { validator ->
            if (validator.owned || validator.key in delegated) {
                val cell = registry.retirementCells[validator.key]
                if (cell != null) validator.copy(withdrawalBlock = stakeRetirementBlock(cell, at)) else validator
            } else validator
        }
        StakePortfolio(at.height, validators, delegations)
    }

    fun stakeRewardBalance(watchAddress: String? = null): Balance {
        checkStem()
        val reply = NativeWallet.json("stake_reward_balance", stakeObservation(watchAddress))
        return Balance(reply.getString("balance"), reply.getLong("height"))
    }

    fun discoverRewards(before: Long?): RewardDiscovery {
        checkStem()
        val window = NativeWallet.json("stake_reward_epochs", base().put("before", before))
        val next = window.optLongOrNull("before")
        val replay = RewardRegistryReplay(window.getJSONArray("epochs"))
        if (replay.complete) return RewardDiscovery(null, next)
        checkCkb()
        val config = checkNotNull(stakeRoute) { "Import a Stake Registry profile" }
        val key = JSONObject().put("script", config.getJSONObject("registry_type")).put("script_type", "type")
            .put("script_search_mode", "exact").put("group_by_transaction", true)
        var cursor: String? = null
        repeat(128) {
            val after = cursor
            val page = (if (after == null) rpc("get_transactions", key, "asc", "0x20")
                else rpc("get_transactions", key, "asc", "0x20", after)) as JSONObject
            val rows = page.getJSONArray("objects").objects()
            for (row in rows) {
                val cells = row.getJSONArray("cells")
                val indices = (0 until cells.length()).map(cells::getJSONArray)
                val output = indices.singleOrNull { it.getString(0) == "output" }
                    ?: error("CKB archive is missing a Stake Registry successor")
                val input = indices.singleOrNull { it.getString(0) == "input" }
                val hash = row.getString("tx_hash")
                val reply = ckbTransaction(hash) ?: error("CKB Stake Registry history is unavailable")
                val status = reply.getJSONObject("tx_status")
                check(status.getString("status") == "committed") { "CKB Stake Registry history changed" }
                val event = NativeWallet.json("stake_reward_registry_event", proof()
                    .put("point", outPoint(hash, hexLong(output.getString(1))))
                    .put("input_index", input?.let { hexLong(it.getString(1)) })
                    .put("transaction", reply.getJSONObject("transaction")))
                replay.append(event)
                if (replay.complete) {
                    val found = NativeWallet.run("stake_reward_discover", base().put("history", replay.history)) as JSONArray
                    val bundle = if (found.length() == 0) null else RewardBundle.parse(found.toString())
                    return RewardDiscovery(bundle, next)
                }
            }
            if (rows.size < 32) error("CKB archive is missing the Registry for a certified reward epoch")
            cursor = page.getString("last_cursor")
            check(cursor != after) { "CKB Stake Registry history cursor did not advance" }
        }
        error("Stake Registry history exceeds the wallet limit. Import a closed-epoch proof.")
    }

    fun rewardPlan(action: Action, epochs: String): Plan {
        require(epochs.toByteArray().size <= 512 * 1024) { "Reward proof bundle exceeds 512 KiB" }
        checkStem()
        if (action == Action.STAKE_REDEEM) checkCkb()
        val request = base().put("redeem", action == Action.STAKE_REDEEM)
            .put("epochs", if (epochs.isBlank()) JSONArray() else JSONArray(epochs))
        val review = NativeWallet.json("stake_reward_plan", request)
        return reviewedPlan(action, review.getString("recipient"), request, review, review.getLong("height"))
    }

    private fun confirmedOrigin(tx: String): Pair<Long, String> {
        val reply = ckbTransaction(tx) ?: error("CKB origin transaction is unavailable")
        val status = reply.getJSONObject("tx_status")
        check(status.getString("status") == "committed") { "CKB position is awaiting confirmation" }
        return confirmedBlock(status.getString("block_hash"))
    }

    private fun confirmedBlock(hash: String): Pair<Long, String> {
        val header = rpc("get_header", hash) as? JSONObject ?: error("CKB position header is unavailable")
        val block = header.getString("number")
        check(rpc("get_block_hash", block).toString().equals(hash, true)) { "CKB position origin was reorganized" }
        return hexLong(block) to hash
    }

    private fun confirmedOrigin(cell: JSONObject) = confirmedOrigin(cell.getJSONObject("out_point").getString("tx_hash"))

    private fun stakeInputs(action: Action, validator: String, form: StakeForm, reserved: Set<String>): JSONObject {
        checkStem()
        checkRegistryCode()
        val route = NativeWallet.json("stake_routes", base().put("validator", validator).put("identity", form.identity))
        val registry = liveType(route.getJSONObject("registry_type"), "Stake Registry")
        val inputs = JSONObject().put("registry", registry).put("epoch", form.epoch).put("commission_bps", form.commissionBps)
            .put("identity", form.identity).put("signature", form.signature).put("registry_proof", form.proof)
        if (form.proof == null && (action == Action.DELEGATE || action == Action.DELEGATE_REDUCE || action == Action.DELEGATE_WITHDRAW_RETIRED)) {
            val validators = NativeWallet.json("stake_summary", base().put("registry", registry)).getJSONArray("validators").objects()
            val root = validators.firstOrNull { it.getString("key").equals(validator, true) }?.getString("delegation_root")
            if (root != null && root.removePrefix("0x").any { it != '0' }) {
                runCatching { stakeDelegations(verifyOwn = false) }.getOrNull()?.let { positions ->
                    inputs.put("delegations", JSONArray(positions.filter { it.validator.equals(validator, true) }.map(StakeDelegation::principal)))
                }
            }
        }
        var position: JSONObject? = null
        if (action != Action.STAKE_REGISTER && action != Action.DELEGATE) {
            val type = route.getJSONObject(if (action.usesDelegation) "delegation_type" else "validator_type")
            position = liveType(type, if (action.usesDelegation) "delegation Cell" else "validator Stake Cell")
            inputs.put("position", position)
        }
        val originCell = if (action == Action.DELEGATE_WITHDRAW_RETIRED) {
            liveType(route.getJSONObject("validator_type"), "retired validator Stake Cell").also { inputs.put("validator_stake", it) }
        } else position
        if (action.needsMaturity) {
            val (height, hash) = confirmedOrigin(checkNotNull(originCell))
            inputs.put("origin_height", height).put("origin_hash", hash).put("tip_height", tip())
        }
        for (cell in listOfNotNull(registry, position)) {
            check(cell.getJSONObject("out_point").outPointBytes() !in reserved) { "A staking input is already reserved by a pending transaction" }
        }
        return inputs
    }

    private fun stemLive(point: JSONObject, unavailable: String = "Stem Cell is spent or unavailable",
        paymentReview: Boolean = false): String {
        val cell = stemQuery("/stem/cell", point.outPointBytes()).getJSONObject("value")
        checkReviewedInput(!cell.isNull("cell"), paymentReview, unavailable)
        return cell.getString("cell")
    }

    private fun tradingFeeCells(): Pair<Long, JSONArray> =
        stemCells("/stem/wallet-cells", checkNotNull(marketFeeLockHash) { "No trading fee Lock configured" })

    private fun assetCells(config: JSONObject, capability: String, path: String, lock: String?): Pair<JSONObject, JSONObject> {
        val network = checkStem()
        check(network.optBoolean(capability)) { "Connect an updated Stem node for this asset" }
        val key = (lock ?: signer().getString("stem_lock_hash")) + config.getString("code_hash").removePrefix("0x")
        val snapshot = NativeWallet.json("stem_wallet_cells", proof().put("path", path).put("key", key))
        return network to snapshot
    }

    private fun cappedCells(lock: String? = null) = assetCells(checkNotNull(cappedConfig) { "This profile has no capped-token program" },
        "wallet_capped_cells_v1", "/stem/wallet-capped-cells", lock)

    private fun collectibleCells(lock: String? = null) = assetCells(checkNotNull(collectibleConfig) { "This profile has no collectible program" },
        "wallet_collectible_cells_v1", "/stem/wallet-collectible-cells", lock)

    private fun availableStemCells(snapshot: JSONObject, receipts: List<Receipt>): JSONArray {
        val reserved = reservedInputs(false, receipts)
        val cells = snapshot.getJSONArray("cells")
        return JSONArray(List(cells.length()) { cells.getString(it) }.filter { "0x" + it.removePrefix("0x").take(72) !in reserved })
    }

    fun cappedTokens(owner: JSONObject = signer()): List<CappedToken> {
        val (_, snapshot) = cappedCells(owner.getString("stem_lock_hash"))
        return (NativeWallet.run("capped_tokens", base(owner).put("stem_cells", snapshot.getJSONArray("cells"))) as JSONArray)
            .objects().map(CappedToken::read).sortedBy { it.name.lowercase() }
    }

    private fun cappedOwner(address: String) =
        NativeWallet.json("watch_address", proof().put("chain", "stem").put("address", address))

    fun cappedTokensAt(address: String) = cappedTokens(cappedOwner(address))

    fun requestedCappedToken(id: String, recipient: String): CappedToken? {
        if (cappedConfig == null) return null
        cappedTokens().firstOrNull { it.id == id }?.let { return it }
        if (recipient == signer().getString("stem")) return null
        return cappedTokensAt(recipient).firstOrNull { it.id == id }
    }

    fun cappedPlan(form: CappedForm, receipts: List<Receipt>): Plan {
        val (network, snapshot) = cappedCells()
        val dependency = checkNotNull(cappedConfig).getJSONObject("dep")
        val available = availableStemCells(snapshot, receipts)
        val recipient = if (form.operation == CappedOperation.SEND) form.recipient.trim() else signer().getString("stem")
        val request = base().put("kind", "stem").put("operation", form.operation.wire).put("recipient", recipient)
            .put("amount", "0").put("fee", form.fee).put("units", form.units).put("capped_id", form.id)
            .put("definition", form.definition).put("bond_per_byte", network.getLong("bond_per_byte"))
            .put("state_overhead", network.getLong("state_overhead")).put("stem_cells", available)
            .put("stem_code", stemLive(stem.getJSONObject("lock_dep"))).put("capped_code", stemLive(dependency))
        val review = NativeWallet.json("capped_token_prepare", request)
        return reviewedPlan(form.operation.action, recipient, request, review, snapshot.getLong("height"))
    }

    private fun swapRequest(network: JSONObject, height: Long, fee: String): JSONObject {
        val program = checkNotNull(cappedConfig) { "This profile has no capped-token program" }
        val intent = checkNotNull(intentConfig) { "This profile has no token swap deployment" }
        return base().put("kind", "stem").put("recipient", signer().getString("stem")).put("amount", "0").put("fee", fee)
            .put("bond_per_byte", network.getLong("bond_per_byte")).put("state_overhead", network.getLong("state_overhead"))
            .put("height", height).put("stem_code", stemLive(stem.getJSONObject("lock_dep")))
            .put("capped_code", stemLive(program.getJSONObject("dep"))).put("intent_code", stemLive(intent.getJSONObject("dep")))
    }

    fun swapPlan(form: TokenSwapForm, receipts: List<Receipt>): Plan {
        val (network, snapshot) = cappedCells()
        val height = snapshot.getLong("height")
        val request = swapRequest(network, height, form.fee).put("swap_operation", form.operation.wire)
        val cells = availableStemCells(snapshot, receipts)
        if (form.operation == TokenSwapOperation.POST) {
            val funding = form.wantedOwner?.let { address ->
                val lock = cappedOwner(address).getString("stem_lock_hash")
                mergeSwapCells(cells, cappedCells(lock).second.getJSONArray("cells"))
            } ?: cells
            request.put("capped_id", checkNotNull(form.give))
                .put("units", form.giveAmount).put("wanted_seed", checkNotNull(form.wantedSeed))
                .put("wanted_amount", form.wantedAmount).put("offer_salt", form.salt)
                .put("stem_cells", funding)
        } else {
            val point = checkNotNull(form.point)
            check(point.outPointBytes() !in reservedInputs(false, receipts)) { "This swap already has a pending transaction" }
            val offered = stemLive(point, "This offer was already accepted or cancelled")
            request.put("out_point", point).put("offered_cell", offered).put("offer", form.offer)
            val lock = NativeWallet.run("capped_swap_lock_hash", request).toString()
            val offeredSnapshot = cappedCells(lock).second
            val offeredCells = availableStemCells(offeredSnapshot, receipts)
            request.put("stem_cells", mergeSwapCells(cells, offeredCells, JSONArray().put(offered)))
        }
        val review = NativeWallet.json("capped_swap_prepare", request)
        return reviewedPlan(form.operation.action, request.getString("recipient"), request, review, height)
    }

    private fun mergeSwapCells(vararg sets: JSONArray) =
        JSONArray(sets.flatMap { rows -> List(rows.length(), rows::getString) }.distinctBy(::stemRecordKey))

    fun swapOfferLive(point: JSONObject): Boolean =
        !stemQuery("/stem/cell", point.outPointBytes()).getJSONObject("value").isNull("cell")

    fun signSwapOffer(post: Receipt, phrase: ByteArray): JSONObject {
        check(post.action == Action.STEM_TOKEN_OFFER && post.certified != null && post.rejected == null) {
            "Wait for the offer to confirm"
        }
        val saved = JSONObject(checkNotNull(post.swap))
        val point = saved.getJSONObject("out_point")
        val identity = stemIdentity()
        val height = identity.getLong("height")
        val request = swapRequest(identity.getJSONObject("value"), height, "0.01")
            .put("out_point", point).put("offered_cell", stemLive(point, "This offer was already accepted or cancelled"))
            .put("wanted_seed", saved.getJSONObject("wanted_seed"))
            .put("wanted_units", saved.getJSONObject("receive").getString("units"))
            .put("valid_before", Math.addExact(height, 1200L)).put("max_fee", "0.05")
        return NativeWallet.json("capped_swap_quote", request, phrase)
    }

    fun collectibles(owner: JSONObject = signer()): List<NativeCollectible> {
        val (_, snapshot) = collectibleCells(owner.getString("stem_lock_hash"))
        return (NativeWallet.run("collectibles", base(owner).put("stem_cells", snapshot.getJSONArray("cells"))) as JSONArray)
            .objects().map(NativeCollectible::read).sortedBy { it.name.lowercase() }
    }

    fun collectiblePlan(form: CollectibleForm, receipts: List<Receipt>): Plan {
        val (network, snapshot) = collectibleCells()
        val recipient = if (form.operation == CollectibleOperation.SEND) form.recipient.trim() else signer().getString("stem")
        val request = base().put("kind", "stem").put("operation", form.operation.wire).put("recipient", recipient)
            .put("amount", "0").put("fee", form.fee).put("editable", form.editable).put("collectible_id", form.asset?.id)
            .put("expected_state", form.expectedState).put("definition", form.definition)
            .put("bond_per_byte", network.getLong("bond_per_byte")).put("state_overhead", network.getLong("state_overhead"))
            .put("stem_cells", availableStemCells(snapshot, receipts)).put("stem_code", stemLive(stem.getJSONObject("lock_dep")))
            .put("collectible_code", stemLive(checkNotNull(collectibleConfig).getJSONObject("dep")))
        val review = NativeWallet.json("collectible_prepare", request)
        return reviewedPlan(form.operation.action, recipient, request, review, snapshot.getLong("height"))
    }

    fun marketSnapshot(market: MarketRoute): MarketSnapshot {
        val result = NativeWallet.json("market_snapshot", base().put("market", market.id))
        val state = result.getJSONObject("state")
        fun amounts(name: String): List<String> = state.optJSONArray(name)?.let { row ->
            List(row.length()) { row.getString(it) }
        }.orEmpty()
        return MarketSnapshot(result.getLong("height"), state.getBoolean("can_trade"), amounts("inventory"),
            amounts("pool"), state.optJSONArray("orders")?.objects()?.map(MarketOrder::read).orEmpty())
    }

    fun marketFeeBalance(): Balance {
        val (height, cells) = tradingFeeCells()
        val result = NativeWallet.json("market_fee_balance", base().put("stem_cells", cells))
        return Balance(result.getString("balance"), height)
    }

    fun marketPlan(action: Action, market: MarketRoute, trade: JSONObject, fee: String, receipts: List<Receipt>): Plan {
        val net = checkStem()
        val request = base().put("market", market.id).put("trade", trade).put("fee", fee)
        val snapshot = NativeWallet.json("market_snapshot", request)
        val programs = (NativeWallet.run("market_programs", request) as JSONArray).objects()
        val reserved = receipts.filter { it.network == identity && !it.action.ckbSource && it.reservesInputs }
            .flatMap { JSONArray(it.inputs).objects() }.map { it.outPointBytes() }.toSet()
        val cells = tradingFeeCells().second
        request.put("context", snapshot.getJSONObject("context"))
            .put("stem_cells", JSONArray((0 until cells.length()).map { cells.getString(it) }
                .filter { "0x" + it.removePrefix("0x").take(72) !in reserved }))
            .put("dependencies", JSONArray(programs.map { stemLive(it.getJSONObject("dep")) }))
            .put("bond_per_byte", net.getLong("bond_per_byte")).put("state_overhead", net.getLong("state_overhead"))
        val review = NativeWallet.json("market_prepare", request)
        return reviewedPlan(action, market.name, request, review, review.getLong("height"))
    }

    fun reservedInputs(ckbSource: Boolean, receipts: List<Receipt>): Set<String> = receipts.asSequence()
        .filter { it.network == identity && it.action.ckbSource == ckbSource && it.reservesInputs }
        .flatMap { JSONArray(it.inputs).objects() }.map { it.outPointBytes() }.toSet()

    fun reviewContract(request: JSONObject, receipts: List<Receipt>): JSONObject {
        val summary = NativeWallet.json("contract_review", contractBody(request))
        verifyContractFunding(summary, receipts)
        return summary
    }

    fun signContract(request: JSONObject, summary: JSONObject, phrase: ByteArray, receipts: List<Receipt>): JSONObject {
        verifyContractFunding(summary, receipts)
        return NativeWallet.json("contract_sign", contractBody(request).put("review_height", summary.getLong("height"))
            .put("review_commitment", summary.getString("commitment")), phrase)
    }

    fun inspectContractSignatures(request: JSONObject, saved: JSONObject?, imported: JSONObject): JSONObject {
        if (saved != null) request.put("transaction", saved.get("transaction"))
        val body = contractBody(request).put("saved", saved).put("imported", imported)
        return NativeWallet.json("contract_merge", body)
    }

    private fun contractBody(request: JSONObject): JSONObject {
        if (request.getString("chain") == "ckb") return ckbContractBody(request)
        val policy = checkStem()
        return base().put("request", request).put("bond_per_byte", policy.getLong("bond_per_byte"))
            .put("state_overhead", policy.getLong("state_overhead"))
    }

    private fun verifyContractFunding(summary: JSONObject, receipts: List<Receipt>) {
        val reserved = reservedInputs(summary.getString("chain") == "ckb", receipts)
        check(summary.getJSONArray("inputs").objects().none { it.getJSONObject("out_point").outPointBytes() in reserved }) {
            "A pending wallet transaction is using one of these inputs"
        }
    }

    private fun ckbContractBody(request: JSONObject): JSONObject {
        checkCkb()
        val tip = rpc("get_tip_header") as JSONObject
        val consensus = rpc("get_consensus") as JSONObject
        val refs = NativeWallet.json("contract_ckb_references", request.getJSONObject("transaction"))
        val cells = linkedMapOf<String, JSONObject>()
        val origins = linkedMapOf<String, JSONObject>()
        val headers = mutableMapOf<String, JSONObject>()

        fun canonicalHeader(hash: String): JSONObject = headers.getOrPut(hash) {
            val header = rpc("get_header", hash) as? JSONObject ?: error("A CKB Header is unavailable")
            check(header.getString("hash") == hash && rpc("get_block_hash", header.getString("number")) == hash) {
                "A CKB Header is outside the canonical chain"
            }
            header
        }

        fun loadOrigin(hash: String): JSONObject = origins.getOrPut(hash) {
            val reply = ckbTransaction(hash) ?: error("A CKB transaction origin is unavailable")
            val state = reply.getJSONObject("tx_status")
            check(state.getString("status") == "committed") { "Wait for the CKB transaction origin to confirm" }
            JSONObject().put("hash", hash).put("transaction", reply.getJSONObject("transaction"))
                .put("header", canonicalHeader(state.getString("block_hash")))
        }

        fun load(point: JSONObject, relativeTime: Boolean = false): JSONObject {
            val origin = loadOrigin(point.getString("tx_hash"))
            if (relativeTime && !origin.has("parent_median")) {
                val header = origin.getJSONObject("header")
                val parentTime = if (header.getString("number") == "0x0") "0x0"
                    else rpc("get_block_median_time", header.getString("parent_hash"))
                origin.put("parent_median", parentTime)
            }
            return cells.getOrPut(point.outPointBytes()) {
                require(cells.size < 51) { "The transaction references too many CKB Cells" }
                JSONObject().put("point", point).put("live", ckbLive(point))
            }.getJSONObject("live")
        }

        fun group(point: JSONObject) {
            val data = load(point).getJSONObject("data")
            NativeWallet.json("contract_ckb_group_points", data).getJSONArray("points").objects().forEach { load(it) }
        }

        val inputs = refs.getJSONArray("inputs").objects()
        val daoType = consensus.getString("dao_type_hash")
        inputs.forEach {
            val point = it.getJSONObject("point")
            val live = load(point, it.getBoolean("relative_timestamp"))
            val type = live.getJSONObject("output").optJSONObject("type")
            if (type?.optString("hash_type") == "type" && type.optString("code_hash") == daoType &&
                live.getJSONObject("data").getString("content") != "0x0000000000000000") {
                val prepare = loadOrigin(point.getString("tx_hash")).getJSONObject("transaction")
                val index = point.getString("index").removePrefix("0x").toIntOrNull(16)
                    ?: error("Invalid Nervos DAO preparation output index")
                val deposit = prepare.getJSONArray("inputs").optJSONObject(index)
                    ?.getJSONObject("previous_output") ?: error("Missing original Nervos DAO deposit input")
                loadOrigin(deposit.getString("tx_hash"))
            }
        }
        refs.getJSONArray("deps").objects().forEach {
            val point = it.getJSONObject("out_point")
            if (it.getString("dep_type") == "dep_group") group(point) else load(point)
        }
        group(ckb.getJSONObject("secp_dep"))
        val headerRefs = refs.getJSONArray("headers")
        val declared = List(headerRefs.length()) { canonicalHeader(headerRefs.getString(it)) }
        val body = base().put("request", request).put("tip", tip).put("consensus", consensus)
            .put("cells", JSONArray(cells.values.toList())).put("origins", JSONArray(origins.values.toList()))
            .put("headers", JSONArray(declared))
        if (inputs.any { it.getBoolean("timestamp") }) {
            body.put("median_time", rpc("get_block_median_time", tip.getString("hash")))
        }
        check(rpc("get_block_hash", tip.getString("number")) == tip.getString("hash")) {
            "The CKB tip changed while resolving the transaction. Review again."
        }
        return body
    }

    fun fundingCells(chain: RecipientChain, receipts: List<Receipt>): FundingSnapshot {
        val request = base().put("chain", chain.profileKey)
        val ckbSource = chain == RecipientChain.CKB
        if (ckbSource) {
            val cells = scanCkbIndex { at -> matureCkbCells(at, ckbCells()) }
            request.put("ckb_cells", cells.asJson())
        } else {
            checkStem()
            request.put("stem_cells", stemCells().second)
        }
        val reserved = reservedInputs(ckbSource, receipts)
        return FundingSnapshot.read(NativeWallet.json("funding_cells", request), reserved)
    }

    fun consolidationCells(chain: RecipientChain, receipts: List<Receipt>): FundingSnapshot {
        val action = chain.consolidation
        val request = consolidationRequest(action, "", "0")
        if (action.ckbSource) {
            val cells = scanCkbIndex { at -> matureCkbCells(at, search(signer().getJSONObject("ckb_lock"), "lock", false)) }
            request.put("ckb_cells", cells.asJson())
        } else {
            val network = checkStem()
            val native = buildList {
                if (cappedConfig != null && network.optBoolean("wallet_capped_cells_v1")) add(PaymentAssetKind.CAPPED)
                if (collectibleConfig != null && network.optBoolean("wallet_collectible_cells_v1")) add(PaymentAssetKind.COLLECTIBLE)
            }
            val plain = stemCells().second
            request.put("stem_cells", JSONArray(stemFundingRecords(plain, BatchSources(tokens, spores, native), emptySet())))
        }
        return FundingSnapshot.read(NativeWallet.json("consolidation_cells", request), reservedInputs(action.ckbSource, receipts))
    }

    fun websiteFunding(chain: RecipientChain, receipts: List<Receipt>): Pair<Long, List<JSONObject>> {
        val ckbSource = chain == RecipientChain.CKB
        val request = consolidationRequest(chain.consolidation, "", "0")
        val height = if (ckbSource) {
            val checkpoint = ckbIndexTip()
            val cells = readCkbIndex(checkpoint) {
                val rows = search(signer().getJSONObject("ckb_lock"), "lock", false)
                val eligible = matureCkbCells(checkpoint, rows)
                check(rpc("get_block_hash", "0x" + checkpoint.height.toString(16)) == checkpoint.hash) {
                    "The funding checkpoint is outside the CKB chain"
                }
                eligible
            }
            request.put("ckb_cells", cells.asJson())
            checkpoint.height
        } else {
            check(checkStem().optBoolean("wallet_lock_snapshot_v1")) { "Connect an updated Stem node to read funding Cells" }
            val (height, cells) = stemCells("/stem/wallet-lock-snapshot", signer().getString("stem_lock_hash"))
            request.put("stem_cells", cells)
            height
        }
        val reserved = reservedInputs(ckbSource, receipts)
        val rows = NativeWallet.json("website_funding_cells", request).getJSONArray("cells").objects()
            .filterNot { it.getJSONObject("out_point").outPointBytes() in reserved }
        return height to rows
    }

    private fun matureCkbCells(checkpoint: CkbIndexTip, rows: List<JSONObject>): List<JSONObject> {
        fun cellbaseHeight(cell: JSONObject) = if (cell.getString("tx_index") == "0x0") hexLong(cell.getString("block_number")) else 0
        val origins = rows.map(::cellbaseHeight).filter { it != 0L }.distinct().sorted()
        if (origins.isEmpty()) return rows
        val tip = rpc("get_header", checkpoint.hash) as? JSONObject ?: error("Funding checkpoint is unavailable")
        val consensus = rpc("get_consensus") as JSONObject
        check(consensus.getString("genesis_hash") == ckbGenesis) { "CKB genesis differs from the profile" }
        val review = JSONObject().put("tip", tip).put("maturity", consensus.getString("cellbase_maturity"))
        var low = 0
        var high = origins.size
        while (low < high) {
            val mid = (low + high) / 2
            val origin = rpc("get_header_by_number", "0x" + origins[mid].toString(16)) as? JSONObject
                ?: error("Funding Cell origin is unavailable")
            if (NativeWallet.run("ckb_cellbase_mature", review.put("origin", origin)) == true) low = mid + 1 else high = mid
        }
        val firstImmature = origins.getOrNull(low) ?: return rows
        return rows.filter { cellbaseHeight(it) < firstImmature }
    }

    private fun consolidationRequest(action: Action, recipient: String, fee: String) = base().put("kind", action.name.lowercase())
        .put("recipient", recipient).put("amount", "0").put("fee", fee)

    private fun prepareConsolidation(action: Action, recipient: String, fee: String, receipts: List<Receipt>, funding: FundingChoice): Plan {
        val selected = funding.inputs.orEmpty()
        require(funding.maximum && funding.mode == CellSelectionMode.EXACT && selected.size in 2..64 &&
            selected.toSet().size == selected.size) { "Select at least two available Cells to combine" }
        val reserved = reservedInputs(action.ckbSource, receipts)
        val points = selected.map { cell ->
            require(cell.length == 74 && cell.startsWith("0x")) { "Invalid Cell outpoint" }
            check(cell !in reserved) { "A selected Cell has a pending transaction" }
            val index = cell.takeLast(8).chunked(2).asReversed().joinToString("").toLong(16)
            outPoint(cell.take(66), index)
        }
        val request = consolidationRequest(action, recipient, fee).put("funding", funding.encode())
        val height = if (action.ckbSource) {
            checkCkb()
            val inputs = points.map { point ->
                val live = ckbLive(point)
                JSONObject().put("out_point", point).put("output", live.getJSONObject("output"))
                    .put("output_data", live.getJSONObject("data").getString("content"))
            }
            standaloneTokensIn(inputs).forEach { checkCkbTokenDependency(it) }
            request.put("ckb_cells", inputs.asJson())
            0L
        } else {
            val start = stemHeight()
            val net = checkStem()
            val inputs = JSONArray(points.map(::stemLive))
            request.put("stem_cells", inputs)
                .put("bond_per_byte", net.getLong("bond_per_byte")).put("state_overhead", net.getLong("state_overhead"))
                .put("stem_code", stemLive(stem.getJSONObject("lock_dep")))
            val kinds = NativeWallet.run("consolidation_native_requirements", request) as JSONArray
            val native = List(kinds.length()) { PaymentAssetKind.valueOf(kinds.getString(it).uppercase()) }
            if (native.isNotEmpty()) {
                request.put("stem_cells", JSONArray(stemFundingRecords(inputs, BatchSources(emptyList(), emptyList(), native), emptySet())))
            }
            val inventory = NativeWallet.json("consolidation_cells", request)
            check(inventory.getJSONArray("cells").objects().none { row ->
                row.optJSONObject("asset_reference")?.outPointBytes()?.let { it in reserved } == true
            }) { "A selected asset's metadata has a pending transaction" }
            val programs = inventory.getJSONArray("programs").objects()
            request.put("consolidation_code", JSONArray(programs.map(::stemLive)))
            start
        }
        return reviewedPlan(action, recipient, request, NativeWallet.json("prepare", request), height)
    }

    private fun ckbSporeCells(spore: SporeRoute, lock: JSONObject = signer().getJSONObject("ckb_lock")): List<JSONObject> {
        return search(spore.originalType, "type", false).filter {
            val output = it.getJSONObject("output")
            output.getJSONObject("lock").similarScript(lock) &&
                output.optJSONObject("type")?.similarScript(spore.originalType) == true
        }
    }

    suspend fun paymentAssets(chain: RecipientChain, reserved: Set<String>, onlyToken: BridgeToken?,
        nativeOnly: Set<PaymentAssetKind>, includeNative: Boolean, onlySpore: SporeRoute? = null,
        onlyCkbToken: CkbPaymentToken? = null): List<PaymentAssetOption> {
        val requestContext = currentCoroutineContext()
        fun read(at: CkbIndexTip?): List<PaymentAssetOption> {
            fun ckbAvailable(cells: List<JSONObject>) = matureCkbCells(checkNotNull(at),
                cells.filterNot { it.getJSONObject("out_point").outPointBytes() in reserved })
            fun stemAvailable(cells: JSONArray) =
                (0 until cells.length()).map(cells::getString).filterNot { stemRecordKey(it) in reserved }
            val standaloneOptions = if (at != null && onlyToken == null && onlySpore == null) {
                (onlyCkbToken?.let(::listOf) ?: ckbPaymentTokens).mapNotNull { token ->
                    requestContext.ensureActive()
                    val request = base().put("asset_id", token.id).put("ckb_cells", ckbAvailable(ckbStandaloneTokenCells(token)).asJson())
                    val units = NativeWallet.run("ckb_payment_token_balance", request) as String
                    token.paymentOption(decimalUnits(units, token.decimals)).takeIf { units != "0" }
                }
            } else emptyList()
            if (onlyCkbToken != null) return standaloneOptions
            val tokensToRead = if (onlySpore == null) onlyToken?.let(::listOf) ?: tokens else emptyList()
            val tokenOptions = tokensToRead.mapNotNull { token ->
                requestContext.ensureActive()
                val request = base().put("asset_id", token.id)
                if (at != null) request.put("ckb_cells", ckbAvailable(ckbTokenCells(token)).asJson())
                else request.put("stem_cells", JSONArray(stemAvailable(stemCells(token).second)))
                val units = NativeWallet.json("xudt_balances", request).getString(chain.profileKey)
                token.paymentOption(chain, decimalUnits(units, token.decimals)).takeIf { units != "0" }
            }
            if (onlyToken != null) return tokenOptions
            val sporeOptions = (onlySpore?.let(::listOf) ?: spores).mapNotNull { spore ->
                requestContext.ensureActive()
                val available = if (at != null) {
                    val owned = ckbSporeCells(spore)
                    owned.size == 1 && ckbAvailable(owned).isNotEmpty()
                } else {
                    val owned = sporeCells(spore).second
                    owned.length() == 1 && stemAvailable(owned).isNotEmpty()
                }
                spore.paymentOption(chain).takeIf { available }
            }
            return tokenOptions + standaloneOptions + sporeOptions
        }
        if (chain == RecipientChain.CKB) return if (nativeOnly.isEmpty()) scanCkbIndex(::read) else emptyList()
        val network = checkStem()
        val native = if (onlyToken == null && onlySpore == null && includeNative) {
            nativePaymentAssets(network, reserved, nativeOnly.ifEmpty { setOf(PaymentAssetKind.CAPPED, PaymentAssetKind.COLLECTIBLE) })
        } else emptyList()
        return if (nativeOnly.isEmpty()) read(null) + native else native
    }

    private fun nativePaymentAssets(network: JSONObject, reserved: Set<String>, kinds: Set<PaymentAssetKind>): List<PaymentAssetOption> {
        val request = base().put("reserved", JSONArray(reserved))
        if (PaymentAssetKind.CAPPED in kinds && cappedConfig != null && network.optBoolean("wallet_capped_cells_v1")) {
            request.put("capped_cells", cappedCells().second.getJSONArray("cells"))
        }
        if (PaymentAssetKind.COLLECTIBLE in kinds && collectibleConfig != null && network.optBoolean("wallet_collectible_cells_v1")) {
            request.put("collectible_cells", collectibleCells().second.getJSONArray("cells"))
        }
        if (!request.has("capped_cells") && !request.has("collectible_cells")) return emptyList()
        return (NativeWallet.run("native_payment_assets", request) as JSONArray).objects().mapNotNull { it.nativePaymentOption() }
    }

    private data class BatchSources(val tokens: List<BridgeToken>, val spores: List<SporeRoute>,
        val native: List<PaymentAssetKind> = emptyList(), val nativePrograms: List<JSONObject> = emptyList(),
        val ckbTokens: List<CkbPaymentToken> = emptyList()) {
        val programPoints get() = (tokens.map(BridgeToken::wrappedDep) + spores.map(SporeRoute::endpointDep) + nativePrograms)
            .distinctBy { it.outPointBytes() }
    }

    private fun batchSources(chain: RecipientChain, recipients: List<PaymentRecipient>): BatchSources {
        require(recipients.size in 1..MAX_PAYMENT_RECIPIENTS) { "Enter one to $MAX_PAYMENT_RECIPIENTS recipients" }
        val assets = recipients.flatMap(PaymentRecipient::assets)
        require(assets.size <= MAX_PAYMENT_ASSETS) { "Use up to $MAX_PAYMENT_ASSETS asset lines" }
        val selected = assets.distinctBy { it.kind to it.id }
        val native = selected.map { it.kind }.filter { it.native }.distinct().sorted()
        require(native.isEmpty() || chain == RecipientChain.STEM) { "Native Stem assets must be sent on Stem" }
        val nativePrograms = native.map { kind ->
            val program = if (kind == PaymentAssetKind.CAPPED) cappedConfig else collectibleConfig
            checkNotNull(program) { "No program is configured for this native asset" }.getJSONObject("dep")
        }
        val selectedTokens = selected.filter { it.kind == PaymentAssetKind.TOKEN }.map { it.id }
        val localTokens = if (chain == RecipientChain.CKB) ckbPaymentTokens.filter { it.id in selectedTokens } else emptyList()
        val localIds = localTokens.map(CkbPaymentToken::id).toSet()
        return BatchSources(
            selectedTokens.filterNot(localIds::contains).map { id ->
                tokens.firstOrNull { it.id == id } ?: error("This xUDT is unavailable on this network")
            },
            selected.filter { it.kind == PaymentAssetKind.SPORE }.map { asset ->
                spores.firstOrNull { it.id == asset.id } ?: error("This Spore is unavailable")
            },
            native, nativePrograms, localTokens,
        )
    }

    private fun batchRequest(chain: RecipientChain, recipients: List<PaymentRecipient>, fee: String, reserved: Set<String>,
        forReview: Boolean): Pair<JSONObject, Long> {
        val sources = batchSources(chain, recipients)
        val batch = JSONObject().put("recipients", PaymentRecipient.encode(recipients.map { it.copy(amount = it.amount.ifBlank { "0" }) }))
        val request = base().put("kind", chain.batchPayment.name.lowercase())
            .put("recipient", "").put("amount", "0").put("fee", fee).put("batch", batch)
        if (chain == RecipientChain.CKB) {
            val cells = scanCkbIndex { at ->
                if (forReview) sources.ckbTokens.forEach { checkCkbTokenDependency(it) }
                matureCkbCells(at, ckbCells() + sources.tokens.flatMap(::ckbTokenCells) +
                    sources.ckbTokens.flatMap(::ckbStandaloneTokenCells) + sources.spores.flatMap(::ckbSporeCells))
            }.distinctBy { it.getJSONObject("out_point").outPointBytes() }
                .filterNot { it.getJSONObject("out_point").outPointBytes() in reserved }
            request.put("ckb_cells", cells.asJson())
            return request to 0L
        }
        val net = checkStem()
        val (height, plain) = stemCells()
        request.put("stem_cells", JSONArray(stemFundingRecords(plain, sources, reserved))).put("bond_per_byte", net.getLong("bond_per_byte"))
            .put("state_overhead", net.getLong("state_overhead"))
        if (forReview) {
            request.put("stem_code", stemLive(stem.getJSONObject("lock_dep")))
            batch.put("code_cells", JSONArray(sources.programPoints.map(::stemLive)))
        }
        return request to height
    }

    private fun stemFundingRecords(plain: JSONArray, sources: BatchSources, reserved: Set<String>): List<String> {
        val nativeRows = sources.native.map { kind ->
            (if (kind == PaymentAssetKind.CAPPED) cappedCells() else collectibleCells()).second.getJSONArray("cells")
        }
        val assetRows = sources.tokens.map { stemCells(it).second } + sources.spores.map { sporeCells(it).second } + nativeRows
        return (listOf(plain) + assetRows).flatMap { rows -> List(rows.length(), rows::getString) }
            .distinctBy(::stemRecordKey).filterNot { stemRecordKey(it) in reserved }
    }

    private fun stemRecordKey(record: String) = "0x" + record.removePrefix("0x").take(72)

    fun batchFundingCells(chain: RecipientChain, recipients: List<PaymentRecipient>, receipts: List<Receipt>): FundingSnapshot {
        val (request, _) = batchRequest(chain, recipients, "0", emptySet(), forReview = false)
        return FundingSnapshot.read(NativeWallet.json("batch_funding_cells", request), reservedInputs(chain == RecipientChain.CKB, receipts))
    }

    fun prepareBatch(chain: RecipientChain, recipients: List<PaymentRecipient>, fee: String, receipts: List<Receipt>,
        funding: FundingChoice?): Plan {
        val action = chain.batchPayment
        val (request, height) = batchRequest(chain, recipients, fee, reservedInputs(action.ckbSource, receipts), forReview = true)
        if (funding != null) request.put("funding", funding.encode())
        val review = NativeWallet.json("prepare", request)
        return reviewedPlan(action, recipients.first().address.trim(), request, review, height)
    }

    fun prepare(action: Action, recipient: String, amount: String, fee: String, receipts: List<Receipt>,
        payload: String? = null, assetId: String? = null, tokenAmount: String? = null, sporeId: String? = null,
        stakeForm: StakeForm? = null, feeCellCount: Int = 1, mailboxId: String? = null, funding: FundingChoice? = null): Plan {
        if (action.consolidation) return prepareConsolidation(action, recipient, fee, receipts,
            requireNotNull(funding) { "Select the Cells to combine" })
        val spore = sporeId?.let { id -> spores.firstOrNull { it.id == id } ?: error("This Spore route is unavailable") }
        check(action.spore == (spore != null)) { "Select the original Spore" }
        val asset = assetId?.let { id -> tokens.find { it.id == id } ?: error("This xUDT lane is unavailable") }
        val reserved = reservedInputs(action.ckbSource, receipts)
        val mailbox = if (action == Action.INTERCELL) intercellDestination(recipient.trim()) else null
        val destination = mailbox?.getString("hash") ?: if (action == Action.INTERCELL) recipient.trim().lowercase() else recipient
        val request = base().put("kind", action.name.lowercase())
            .put("recipient", destination).put("amount", amount).put("fee", fee)
        if (funding != null) request.put("funding", funding.encode())
        if (asset != null) request.put("asset_id", asset.id).put("token_amount", tokenAmount)
        if (action.ckbSource || action.bridge || action == Action.SPORE_IMPORT) checkCkb()
        if (action == Action.INTERCELL) {
            request.put("payload", payload).put("message_nonce", java.security.SecureRandom().nextLong().ushr(1))
        }
        if (action == Action.INTERCELL_CKB || action == Action.INTERCELL_CKB_RECEIVE) {
            if (action == Action.INTERCELL_CKB) checkStem()
            checkIntercellCode()
            val mailbox = intercellMailboxes.firstOrNull { it.id == mailboxId } ?: error("Select a configured CKB mailbox")
            val live = liveType(mailbox.type, "Intercell mailbox")
            check(live.getJSONObject("out_point").outPointBytes() !in reserved) { "The mailbox has a pending transaction" }
            val material = JSONObject().put("mailbox_id", mailbox.id).put("mailbox", live)
            if (action == Action.INTERCELL_CKB_RECEIVE) {
                material.put("delivery", ckbDeliveryMaterial(mailbox, live, checkNotNull(payload)))
            } else request.put("payload", payload)
            request.put("intercell_material", material)
        }
        if (action == Action.INTERCELL_RECEIVE) {
            val votes = requireNotNull(payload)
            require(votes.toByteArray().size <= 768 * 1024) { "Intercell guardian votes exceed 768 KiB" }
            request.put("intercell_material", JSONObject().put("votes", JSONArray(votes)))
        }
        check(action.staking == (stakeForm != null)) { "Incomplete staking request" }
        var height = 0L
        if (!action.ckbSource || action.bridge) {
            val net = checkStem()
            request.put("bond_per_byte", net.getLong("bond_per_byte")).put("state_overhead", net.getLong("state_overhead"))
        }
        if (action.ckbSource) {
            val cells = scanCkbIndex { at ->
                matureCkbCells(at, ckbCells() + asset?.let(::ckbTokenCells).orEmpty())
            }
            request.put("ckb_cells", cells.distinctBy { it.getJSONObject("out_point").outPointBytes() }
                .filter { it.getJSONObject("out_point").outPointBytes() !in reserved }.asJson())
        } else {
            val cells = if (action == Action.MARKET_SWEEP) tradingFeeCells() else stemCells(asset)
            height = cells.first
            request.put("stem_cells", JSONArray((0 until cells.second.length()).map { cells.second.getString(it) }
                .filter { "0x" + it.removePrefix("0x").take(72) !in reserved }))
            request.put("stem_code", stemLive(stem.getJSONObject("lock_dep")))
            if (action.marketFunding) {
                val config = checkNotNull(marketConfig)
                request.put("trade_fee_code", stemLive(config.getJSONObject("fee_lock_dep"))).put("fee_cells_count", feeCellCount)
            }
            if (asset != null) request.put("wrapped_cell", stemLive(asset.wrappedDep))
        }
        if (stakeForm != null) {
            request.put("staking", stakeInputs(action, recipient, stakeForm, reserved))
        } else if (spore != null) {
            val material = JSONObject().put("id", spore.id)
            if (action.bridge || action == Action.SPORE_IMPORT) {
                val original = search(spore.originalType, "type", false).singleOrNull() ?: error("Original CKB Spore is unavailable")
                check(original.getJSONObject("out_point").outPointBytes() !in reserved) { "Spore is already in a pending transaction" }
                material.put("ckb_object", original)
            }
            if (action == Action.SPORE_DEPOSIT || action == Action.SPORE_IMPORT) {
                val mailbox = search(spore.mailboxType, "type", false).singleOrNull() ?: error("Spore mailbox is unavailable")
                check(mailbox.getJSONObject("out_point").outPointBytes() !in reserved) { "Spore mailbox is already in use" }
                val bond = stemCells("/stem/wallet-cells", spore.bondLockHash).second
                check(bond.length() == 1) { "Spore route has no unique live endpoint bond" }
                material.put("mailbox", mailbox).put("code", stemLive(spore.endpointDep)).put("bond", bond.getString(0))
                if (action == Action.SPORE_IMPORT) {
                    val votes = requireNotNull(payload)
                    require(votes.toByteArray().size <= 768 * 1024) { "Spore guardian vote bundle is too large" }
                    material.put("votes", JSONArray(votes))
                    check("0x" + bond.getString(0).removePrefix("0x").take(72) !in reserved) { "Spore endpoint is already in use" }
                }
            } else {
                val held = sporeCells(spore)
                check(held.second.length() == 1) { "Wallet has no mapped Spore on Stem" }
                val objectRecord = held.second.getString(0)
                check("0x" + objectRecord.removePrefix("0x").take(72) !in reserved) { "Spore is already in a pending transaction" }
                material.put("native_object", objectRecord).put("code", stemLive(spore.endpointDep))
                if (action == Action.SPORE_RETURN) {
                    val bond = stemCells("/stem/wallet-cells", spore.bondLockHash).second
                    check(bond.length() == 1) { "Spore route has no unique live endpoint bond" }
                    check("0x" + bond.getString(0).removePrefix("0x").take(72) !in reserved) { "Spore endpoint is already in use" }
                    material.put("bond", bond.getString(0))
                }
            }
            request.put("spore", material)
        } else if (action.bridge) {
            val lane = NativeWallet.json("prove_lane", proof().put("asset_id", asset?.id))
            if (action == Action.DEPOSIT) {
                val point = lane.getJSONObject("vault")
                ckbLive(point)
                val vault = ckbTransaction(point.getString("tx_hash")) ?: error("CKB Vault transaction is unavailable")
                check(vault.getJSONObject("tx_status").getString("status") == "committed") { "CKB vault is awaiting confirmation" }
                request.put("vault_point", point).put("vault_tx", vault.getJSONObject("transaction"))
            } else {
                val shannons = amount.toBigDecimal().movePointRight(8).toBigIntegerExact()
                check(shannons <= BigInteger(lane.getString("available"))) { "Insufficient unreserved bridge capacity" }
                if (asset != null) {
                    val units = requireNotNull(tokenAmount).trim().toBigDecimal().movePointRight(asset.decimals).toBigIntegerExact()
                    check(units <= BigInteger(lane.getString("available_units"))) { "Insufficient unreserved bridge xUDT" }
                }
            }
        }
        val review = NativeWallet.json("prepare", request)
        if (action == Action.INTERCELL_CKB_RECEIVE) {
            request.getJSONObject("intercell_material").getJSONObject("delivery").put("input_type", review.getString("delivery_witness"))
        }
        if (action == Action.INTERCELL_RECEIVE) {
            val messageId = review.getString("message_id")
            check(receipts.none { it.action == action && it.messageId == messageId && it.pending }) { "This message has a pending receive" }
            check(!proveMessage(messageId, inbound = true).getBoolean("found")) { "This message has already reached the Stem inbox" }
        }
        return reviewedPlan(action, destination, request, review, height, mailbox?.getJSONObject("type")?.toString())
    }

    private fun intercellDestination(value: String): JSONObject? {
        require(value.length <= 4096) { "CKB mailbox destination is too long" }
        val script = if (value.startsWith("{")) JSONObject(value)
            else intercellMailboxes.firstOrNull { it.typeHash.equals(value, true) }?.type
        return script?.let { NativeWallet.json("intercell_destination", proof().put("type", it)) }
    }

    fun sign(plan: Plan, phrase: ByteArray, indexedCkbHeight: Long?): Receipt {
        check(plan.signer == reviewedSigner(plan.action)) { "The signing account or network changed. Review the transaction again." }
        if (plan.action == Action.STEM_GOVERNANCE) return signGovernance(plan, phrase)
        if (plan.action == Action.VAULT_PAYOUT) return signVaultPayout(plan, phrase)
        if (plan.action.marketTrade) {
            checkStem()
            val expires = plan.review.getLong("expires")
            check(stemHeight() < expires - 1) { "Market quote expired. Review a fresh quote." }
            val inputs = plan.review.getJSONArray("inputs")
            val raw = stemLive(inputs.getJSONObject(0))
            val reviewed = plan.request.getJSONArray("stem_cells")
            check((0 until reviewed.length()).any { reviewed.getString(it).removePrefix("0x") == raw.removePrefix("0x") }) {
                "Trading fee Cell changed since review"
            }
            val programs = (NativeWallet.run("market_programs", plan.request) as JSONArray).objects()
            val deps = plan.request.getJSONArray("dependencies")
            check(programs.withIndex().all { (index, program) -> stemLive(program.getJSONObject("dep")) == deps.getString(index) }) {
                "Market code changed since review"
            }
            val signed = NativeWallet.json("market_sign", plan.request, phrase)
            check(signed.getString("id") == plan.review.getString("id")) { "Signed market command differs from review" }
            val market = JSONObject().put("venue", signed.getJSONObject("market")).put("terms", signed.getJSONObject("terms"))
            return Receipt(signed.getString("id"), plan.action, plan.recipient, "0", signed.getString("fee"),
                identity, signed.getString("transaction"), inputs.toString(), plan.height + 1,
                market = market.toString(), marketExpires = expires, tracksCheckpoint = checkpointConfig != null)
        }
        if (plan.action.rewards) {
            val review = NativeWallet.json("stake_reward_plan", plan.request)
            check(review.getString("id") == plan.review.getString("id") &&
                review.getString("earnings") == plan.review.getString("earnings") &&
                review.getString("balance") == plan.review.getString("balance")) {
                "Reward balance changed since review"
            }
            return Receipt(review.getString("id"), plan.action, plan.recipient, review.getString("amount"), "0",
                identity, review.getString("transaction"), "[]", maxOf(1L, review.getLong("height")),
                tracksCheckpoint = checkpointConfig != null)
        }
        val points = plan.review.getJSONArray("inputs").objects()
        val paymentReview = plan.payment != null
        if (plan.action.ckbSource) {
            checkCkb()
            val spore = plan.request.optJSONObject("spore")
            val stake = plan.request.optJSONObject("staking")
            val intercell = plan.request.optJSONObject("intercell_material")
            val mailbox = intercell?.optJSONObject("mailbox")
            val reviewed = plan.request.getJSONArray("ckb_cells").objects() +
                listOfNotNull(spore?.optJSONObject("ckb_object"), spore?.optJSONObject("mailbox"),
                    stake?.optJSONObject("registry"), stake?.optJSONObject("position"), mailbox)
            points.forEach { point ->
                val live = ckbLive(point, paymentReview)
                val original = reviewed.first {
                    it.getJSONObject("out_point").outPointBytes() == point.outPointBytes()
                }
                checkReviewedInput(live.getJSONObject("output").similarOutput(original.getJSONObject("output")) &&
                    live.getJSONObject("data").getString("content") == original.getString("output_data"),
                    paymentReview, "CKB input data changed since review")
            }
            plan.request.optJSONObject("vault_point")?.let(::ckbLive)
            if (plan.action.batchPayment || plan.action.consolidation) {
                val standalone = when (plan.action) {
                    Action.CKB_BATCH -> {
                        val recipients = PaymentRecipient.read(plan.request.getJSONObject("batch").getJSONArray("recipients"))
                        batchSources(RecipientChain.CKB, recipients).ckbTokens
                    }
                    Action.CKB_CONSOLIDATE -> standaloneTokensIn(reviewed)
                    else -> emptyList()
                }.groupBy { it.dep.outPointBytes() }
                plan.review.getJSONObject("ckb_template").getJSONArray("cell_deps").objects()
                    .forEach { dep ->
                        val point = dep.getJSONObject("out_point")
                        val cell = ckbLive(point)
                        standalone[point.outPointBytes()].orEmpty().forEach { checkCkbTokenDependency(it, cell) }
                    }
            }
            if (mailbox != null) checkIntercellCode()
            intercell?.optJSONObject("delivery")?.getJSONObject("checkpoint")?.let { checkpoint ->
                checkReviewedCheckpoint(checkpoint)
            }
            if (stake != null) {
                checkStem()
                checkRegistryCode()
                val dep = stake.optJSONObject("validator_stake")
                if (dep != null) {
                    val live = ckbLive(dep.getJSONObject("out_point"))
                    check(live.getJSONObject("output").similarOutput(dep.getJSONObject("output")) &&
                        live.getJSONObject("data").getString("content") == dep.getString("output_data")) { "Retired Stake Cell changed" }
                }
                if (plan.action.needsMaturity) {
                    val (height, hash) = confirmedOrigin(dep ?: stake.getJSONObject("position"))
                    check(height == stake.getLong("origin_height") && hash == stake.getString("origin_hash")) {
                        "CKB position origin changed since review"
                    }
                }
            }
            if (spore != null) {
                checkStem()
                val route = spores.first { it.id == spore.getString("id") }
                val bond = spore.getString("bond")
                val bondCells = stemCells("/stem/wallet-cells", route.bondLockHash).second
                check(bondCells.length() == 1 && bondCells.getString(0) == bond &&
                    stemLive(route.endpointDep) == spore.getString("code")) { "Stem Spore custody endpoint changed" }
            }
        } else {
            checkStem()
            val reviewed = plan.request.getJSONArray("stem_cells")
            val spore = plan.request.optJSONObject("spore")
            val originals = (0 until reviewed.length()).map { reviewed.getString(it) } +
                listOfNotNull(spore?.optString("native_object"), spore?.optString("bond"))
            for (point in points) {
                val live = stemLive(point, paymentReview = paymentReview).removePrefix("0x")
                checkReviewedInput(originals.any { it.removePrefix("0x") == live }, paymentReview,
                    "Stem input data changed since review")
            }
            check(stemLive(stem.getJSONObject("lock_dep")) == plan.request.getString("stem_code")) { "Stem Lock code changed" }
            if (plan.action.cappedToken || plan.action.tokenSwap) {
                check(stemLive(checkNotNull(cappedConfig).getJSONObject("dep")) == plan.request.getString("capped_code")) {
                    "Stem capped-token code changed since review"
                }
            }
            if (plan.action.tokenSwap) {
                check(stemLive(checkNotNull(intentConfig).getJSONObject("dep")) == plan.request.getString("intent_code")) {
                    "Stem Intent Lock changed since review"
                }
                if (plan.action == Action.STEM_TOKEN_SWAP) {
                    check(Math.addExact(stemHeight(), 1L) < plan.review.getJSONObject("swap").getLong("expires")) {
                        "Swap offer has expired"
                    }
                }
            }
            if (plan.action.nativeCollectible) {
                check(stemLive(checkNotNull(collectibleConfig).getJSONObject("dep")) == plan.request.getString("collectible_code")) {
                    "Stem collectible code changed since review"
                }
            }
            if (plan.action.marketFunding) {
                check(stemLive(checkNotNull(marketConfig).getJSONObject("fee_lock_dep")) == plan.request.getString("trade_fee_code")) {
                    "Trading fee Lock code changed since review"
                }
            }
            if (spore != null) {
                val route = spores.first { it.id == spore.getString("id") }
                check(stemLive(route.endpointDep) == spore.getString("code")) { "Stem Spore code changed" }
                val sourceCells = listOfNotNull(spore.optJSONObject("ckb_object"), spore.optJSONObject("mailbox"))
                if (sourceCells.isNotEmpty()) checkCkb()
                for (source in sourceCells) {
                    val live = ckbLive(source.getJSONObject("out_point"))
                    check(live.getJSONObject("output").similarOutput(source.getJSONObject("output")) &&
                        live.getJSONObject("data").getString("content") == source.getString("output_data")) { "CKB escrow changed" }
                }
            }
            if (!plan.request.isNull("asset_id")) {
                val asset = tokens.first { it.id == plan.request.getString("asset_id") }
                check(stemLive(asset.wrappedDep) == plan.request.getString("wrapped_cell")) { "Stem xUDT code changed" }
            }
            if (plan.action.batchPayment) {
                val batch = plan.request.getJSONObject("batch")
                val sources = batchSources(RecipientChain.STEM, PaymentRecipient.read(batch.getJSONArray("recipients")))
                val programs = batch.getJSONArray("code_cells")
                check(sources.programPoints.size == programs.length() && sources.programPoints.withIndex().all { (index, point) ->
                    stemLive(point) == programs.getString(index)
                }) {
                    "Stem asset code changed since review"
                }
            }
            if (plan.action.consolidation) {
                val programs = NativeWallet.json("consolidation_cells", plan.request).getJSONArray("programs").objects()
                val reviewedCode = plan.request.getJSONArray("consolidation_code")
                check(programs.size == reviewedCode.length() && programs.withIndex().all { (index, point) ->
                    stemLive(point) == reviewedCode.getString(index)
                }) { "Stem asset code changed since review" }
            }
            val assetSummary = plan.review.optJSONObject("batch") ?: plan.review.optJSONObject("consolidation")
            val references = assetSummary?.optJSONArray("asset_references")?.objects().orEmpty()
            if (references.isNotEmpty()) {
                val records = originals.associateBy(::stemRecordKey)
                for (point in references) {
                    val saved = records[point.outPointBytes()] ?: error("Missing reviewed asset metadata")
                    check(stemLive(point).removePrefix("0x") == saved.removePrefix("0x")) { "Stem asset metadata changed since review" }
                }
            }
        }
        val operation = when {
            plan.action.tokenSwap -> "capped_swap_sign"
            plan.action.cappedToken -> "capped_token_sign"
            plan.action.nativeCollectible -> "collectible_sign"
            else -> "sign"
        }
        val signed = NativeWallet.json(operation, plan.request, phrase)
        val id = signed.getString("id")
        check(id == plan.review.getString("id")) { "Signed transaction differs from review" }
        plan.payment?.let { accounting ->
            check(accounting.funding == PaymentFunding.read(signed)) { "Signed transaction differs from review" }
        }
        if (plan.action.cappedToken) {
            check(signed.getJSONObject("supply").toString() == plan.review.getJSONObject("supply").toString()) {
                "Signed transaction differs from review"
            }
        }
        if (plan.action.tokenSwap) {
            check(signed.getJSONObject("swap").toString() == plan.review.getJSONObject("swap").toString()) {
                "Signed swap differs from review"
            }
        }
        if (plan.action.nativeCollectible) {
            check(signed.getJSONObject("collectible").toString() == plan.review.getJSONObject("collectible").toString()) {
                "Signed collectible content differs from review"
            }
        }
        if (plan.action.consolidation) {
            check(signed.getJSONObject("consolidation").toString() == plan.review.getJSONObject("consolidation").toString() &&
                signed.getString("amount") == plan.review.getString("amount") && signed.getString("fee") == plan.review.getString("fee")) {
                "Signed transaction differs from review"
            }
        }
        val mailboxSearchFrom = if (plan.mailboxType == null) null
            else indexedCkbHeight?.let { maxOf(0L, it - checkNotNull(bridge).getLong("confirmations")) }
        val recipient = if (plan.action == Action.INTERCELL_CKB_RECEIVE) signed.getJSONObject("intercell").getString("receiver") else plan.recipient
        return Receipt(id, plan.action, recipient, signed.getString("amount"), signed.getString("fee"),
            identity, signed.get("transaction").toString(), signed.getJSONArray("inputs").toString(), maxOf(1L, plan.height),
            certified = signed.optLongOrNull("source_proof_height"), checkpoint = signed.optLongOrNull("source_checkpoint"),
            messageId = if (signed.isNull("message_id")) null else signed.getString("message_id"),
            token = signed.optJSONObject("token")?.let(TokenTransfer::read),
            spore = signed.optJSONObject("spore")?.toString(),
            escrowInput = signed.optJSONObject("escrow_input")?.toString(),
            messageHash = if (signed.isNull("message_hash")) null else signed.getString("message_hash"),
            stake = signed.optJSONObject("stake")?.toString(),
            tracksCheckpoint = checkpointConfig != null && (!plan.action.ckbSource || plan.action.staking),
            mailboxType = plan.mailboxType, mailboxSearchFrom = mailboxSearchFrom,
            batch = signed.optJSONObject("batch")?.toString(), consolidation = signed.optJSONObject("consolidation")?.toString(),
            supply = signed.optJSONObject("supply")?.toString(), collectible = signed.optJSONObject("collectible")?.toString(),
            paymentAccounting = plan.payment, swap = signed.optJSONObject("swap")?.toString())
    }

    fun checkSubmission(receipt: Receipt, resubmitting: Boolean): Receipt? {
        if (receipt.action.ckbSource) {
            checkCkb()
            if (resubmitting) return observeCkbSource(receipt)
        } else {
            checkStem()
        }
        return null
    }

    fun dispatchSubmission(receipt: Receipt): Receipt {
        if (receipt.action.ckbSource) {
            val hash = rpc("send_transaction", JSONObject(receipt.transaction), "passthrough").toString()
            check(hash.equals(receipt.id, true)) { "CKB receipt hash differs" }
        } else {
            NativeWallet.json("stem_submit", stemRequest().put("transaction", receipt.transaction))
        }
        return receipt.copy(submitted = true, accepted = !receipt.action.ckbSource || receipt.accepted)
    }

    fun observe(receipt: Receipt, check: ReceiptCheck, stemTip: Long?, confirmedCheckpoint: () -> Long?): Receipt = when (check) {
        ReceiptCheck.CKB_SOURCE -> {
            checkCkb()
            observeCkbSource(receipt) ?: receipt
        }
        ReceiptCheck.STEM_EXECUTION -> observeExecution(receipt, stemTip ?: stemHeight())
        ReceiptCheck.BRIDGE_MINT -> {
            val credit = NativeWallet.json("prove_deposit", proof().put("point", outPoint(receipt.id))).optLongOrNull("height")
            if (credit == null) receipt else receipt.copy(certified = credit, settled = true)
        }
        ReceiptCheck.MESSAGE_DELIVERY -> {
            val imported = proveMessage(checkNotNull(receipt.messageId), inbound = true)
            if (!imported.getBoolean("found")) receipt else {
                check(imported.getString("record_hash") == receipt.messageHash) { "Certified mailbox delivery contains different content" }
                receipt.copy(certified = imported.getLong("height"), settled = true)
            }
        }
        ReceiptCheck.STAKE_REGISTRY -> {
            val details = JSONObject(checkNotNull(receipt.stake))
            val effective = certifiedRegistryHeight(receipt.id, details.getLong("registry_sequence"))
            if (effective == null) receipt else receipt.copy(certified = effective)
        }
        ReceiptCheck.STAKE_RELEASE -> receipt.copy(settled = true)
        ReceiptCheck.CHECKPOINT -> {
            val covered = confirmedCheckpoint()?.takeIf { it >= checkNotNull(receipt.certified) }
            if (covered == null) receipt else receipt.copy(checkpoint = covered)
        }
        ReceiptCheck.VAULT_RELEASE -> {
            val lane = NativeWallet.json("prove_lane", proof().put("asset_id", receipt.token?.id))
            val nextNonce = lane.getLong("next_nonce")
            val nonce = checkNotNull(receipt.nonce)
            if (nextNonce <= nonce) receipt else {
                val output = lane.getJSONObject("vault").takeIf { nextNonce - 1 == nonce }
                receipt.copy(settled = true, vaultOutputHint = output?.toString())
            }
        }
        ReceiptCheck.VAULT_CKB_RELEASE -> verifyVaultPayout(receipt)
        ReceiptCheck.SPORE_RELEASE -> sporeRelease(receipt)?.let { hash ->
            receipt.copy(settled = true, releaseHash = hash)
        } ?: receipt
        ReceiptCheck.INTERCELL_CKB_DELIVERY -> observeCkbDelivery(receipt)
    }

    private fun observeCkbSource(receipt: Receipt): Receipt? {
        val response = ckbTransaction(receipt.id) ?: return null
        val status = response.getJSONObject("tx_status")
        return when (status.getString("status")) {
            "rejected" -> {
                val reason = status.optString("reason", "CKB rejected the transaction")
                if (receipt.action == Action.CKB_SPACE_PAYMENT && reason.contains("Immature", ignoreCase = true) &&
                    reason.contains("since", ignoreCase = true)) null
                else receipt.copy(rejected = reason)
            }
            "pending", "proposed" -> receipt.copy(submitted = true, accepted = true)
            "committed" -> {
                val (origin, block) = confirmedBlock(status.getString("block_hash"))
                val depth = bridge?.getLong("confirmations") ?: 1
                val confirmed = tip() - origin + 1 >= depth
                if (confirmed && receipt.action == Action.INTERCELL_CKB_RECEIVE) {
                    val request = deliveryRequest(receipt)
                        .put("tx_hash", receipt.id).put("transaction", response.getJSONObject("transaction"))
                    val inputs = NativeWallet.json("intercell_delivery", request).getJSONArray("inputs")
                    verifyDeliveryProof(request, inputs, receipt.id, block, "0x" + origin.toString(16))
                    return receipt.copy(submitted = true, accepted = true, ckbConfirmed = true, settled = true)
                }
                if (confirmed && receipt.action == Action.VAULT_PAYOUT) {
                    val request = proof().put("asset_id", receipt.token?.id).put("withdrawal_ticket", receipt.withdrawalTicket)
                        .put("point", outPoint(receipt.id, 1)).put("transaction", response.getJSONObject("transaction"))
                    val evidence = NativeWallet.json("vault_release", ckbInclusion(request, receipt.id, block))
                    check(evidence.getBoolean("verified") &&
                        rpc("get_block_hash", "0x" + origin.toString(16)).toString().equals(block, true)) {
                        "CKB Vault payout was reorganized or differs from the withdrawal"
                    }
                    return receipt.copy(submitted = true, accepted = true, ckbConfirmed = true, settled = true)
                }
                receipt.copy(submitted = true, accepted = true, ckbConfirmed = confirmed)
            }
            else -> null
        }
    }

    private fun executionCursor(receipt: Receipt) = maxOf(receipt.nextHeight, executionScan[receipt.id] ?: receipt.nextHeight)

    private fun executionEnd(receipt: Receipt, tip: Long) = minOf(tip, receipt.marketExpires?.minus(1) ?: Long.MAX_VALUE)

    fun prefetchStemExecutions(selected: Receipt, pending: List<Receipt>, tip: Long, attempted: MutableSet<String>): Boolean {
        if (!walletExecutionScanSupported || !attempted.add(selected.id) || executionLocations.containsKey(selected.id)) return false
        val from = executionCursor(selected)
        val selectedEnd = executionEnd(selected, tip)
        if (from > selectedEnd) return false
        val windows = linkedMapOf(selected.id to from..selectedEnd)
        for (other in pending) {
            if (windows.size == 16) break
            if (other.id in attempted || executionLocations.containsKey(other.id) ||
                other.nextCheck(ReceiptChain.STEM) != ReceiptCheck.STEM_EXECUTION) continue
            val start = executionCursor(other)
            val end = executionEnd(other, tip)
            if (start < from || start - from >= 256 || start > end) continue
            windows[other.id] = start..end
            attempted.add(other.id)
        }
        val through = windows.values.maxOf { it.last }
        val request = proof().put("from", from).put("through", through).put("ids", JSONArray(windows.keys.toList()))
        val result = NativeWallet.json("stem_wallet_execution", request)
        val scanned = result.optLongOrNull("scanned_through") ?: return false
        for (entry in result.getJSONArray("positions").objects()) {
            val id = entry.getString("id")
            val height = entry.getLong("height")
            if (height in windows.getValue(id)) executionLocations[id] = ExecutionLocation(height, entry.getInt("index"))
        }
        for ((id, window) in windows) {
            if (!executionLocations.containsKey(id) && scanned >= window.first) executionScan[id] = minOf(scanned, window.last) + 1
        }
        return windows.any { (id, window) -> !executionLocations.containsKey(id) && scanned < window.last }
    }

    private fun observeExecution(receipt: Receipt, tip: Long): Receipt {
        executionLocations[receipt.id]?.let { return certifiedExecution(receipt, it) }
        if (!walletExecutionScanSupported) {
            val cursor = executionCursor(receipt)
            val last = minOf(executionEnd(receipt, tip), cursor + 15)
            for (height in cursor..last) {
                val index = blockPosition(height, receipt.id)
                if (index != null) return certifiedExecution(receipt, ExecutionLocation(height, index))
                executionScan[receipt.id] = height + 1
            }
        }
        val expiry = receipt.marketExpires
        val cursor = executionCursor(receipt)
        if (expiry != null && cursor >= expiry && tip >= expiry) {
            // Applied and fee-only Lineage outcomes both consume the exact signed fee Cell.
            // Its certified survival proves expiry even if an archive omitted transaction IDs.
            val fee = JSONArray(receipt.inputs).objects().single()
            val evidence = NativeWallet.json("prove_live", proof().put("point", fee))
            val expired = receipt.expireIfFeeLive(evidence.getLong("height"), evidence.getBoolean("live"))
            if (expired != receipt || !evidence.getBoolean("live")) executionScan.remove(receipt.id)
            return expired
        }
        return receipt
    }

    private fun certifiedExecution(receipt: Receipt, location: ExecutionLocation): Receipt {
        val evidence = try {
            NativeWallet.json("prove_execution", proof().put("height", location.height)
                .put("id", receipt.id).put("index", location.index).put("withdrawal", receipt.action.paysVault)
                .put("asset_id", receipt.token?.id).put("market_trade", receipt.action.marketTrade)
                .put("message_id", receipt.messageId))
        } catch (failure: Exception) {
            executionLocations.remove(receipt.id)
            synchronized(transactionPositions) { transactionPositions.remove(location.height) }
            throw failure
        }
        executionLocations.remove(receipt.id)
        executionScan.remove(receipt.id)
        return receipt.copy(submitted = true, accepted = true, certified = evidence.getLong("height"),
            nextHeight = location.height + 1, nonce = evidence.optLongOrNull("nonce"),
            settled = receipt.action == Action.SPORE_IMPORT || receipt.action == Action.INTERCELL_RECEIVE,
            marketOutcome = evidence.optJSONObject("market")?.getString("outcome"),
            withdrawalTicket = if (evidence.isNull("withdrawal_ticket")) null else evidence.getString("withdrawal_ticket"))
    }

    private fun blockPosition(height: Long, id: String): Int? {
        val key = id.removePrefix("0x")
        synchronized(transactionPositions) { transactionPositions[height]?.let { return it[key] } }
        val entries = stemQuery("/stem/transactions", height = height).getJSONArray("value")
        val positions = (0 until entries.length()).associateBy { entries.getString(it).removePrefix("0x") }
        synchronized(transactionPositions) {
            transactionPositions[height] = positions
            if (transactionPositions.size > 64) transactionPositions.remove(transactionPositions.keys.first())
        }
        return positions[key]
    }

    private fun certifiedRegistryHeight(id: String, sequence: Long): Long? {
        val progress = NativeWallet.run("prove_registry_progress", proof().put("sequence", sequence)) as? JSONObject ?: return null
        val (origin, _) = confirmedOrigin(id)
        val anchor = progress.getLong("anchor_height")
        val hash = progress.getString("anchor_hash")
        if (anchor < origin || !rpc("get_block_hash", "0x" + anchor.toString(16)).toString().equals(hash, true)) return null
        return progress.getLong("effective_height")
    }

    fun vaultPayoutPlan(source: Receipt, fee: String, imported: String, receipts: List<Receipt>): Plan {
        check(source.action.paysVault && source.checkpoint != null && !source.settled && source.withdrawalTicket != null) {
            "This withdrawal needs a confirmed checkpoint before CKB payout"
        }
        checkCkb()
        val config = checkNotNull(bridge)
        val asset = source.token?.let { tag ->
            tokens.firstOrNull { it.id == tag.id } ?: error("This xUDT lane is unavailable")
        }
        val vault = liveType(asset?.vaultType ?: config.getJSONObject("vault_type"), "CKB Vault")
        val reserved = receipts.filter { it.action.ckbSource && it.reservesInputs }
            .flatMap { JSONArray(it.inputs).objects() }.map { it.outPointBytes() }.toSet()
        val vaultPoint = vault.getJSONObject("out_point")
        check(vaultPoint.outPointBytes() !in reserved) { "This Vault has a pending payout in the wallet" }
        val request = base().put("asset_id", asset?.id).put("vault", vault)
            .put("withdrawal_ticket", source.withdrawalTicket).put("fee", fee)
            .put("checkpoint", liveCkbCheckpoint())
            .put("ckb_cells", ckbCells().filter { it.getJSONObject("out_point").outPointBytes() !in reserved }.asJson())
        val route = NativeWallet.json("vault_payout_route", request)
        val vaultDeps by lazy { transactionCodeDeps(vaultPoint) }
        val vaultCandidates = route.optJSONObject("vault_dep")?.let(::listOf) ?: vaultDeps
        val vaultCode = findVaultCode(route.getString("vault_code"), vaultCandidates)
            ?: error("Live Vault code is unavailable. Check the network profile.")
        request.put("vault_code", vaultCode)
        route.optJSONObject("escrow")?.let { routeEscrow ->
            val token = checkNotNull(asset)
            val escrow = search(routeEscrow.getJSONObject("lock"), "lock", false, token.l1Type)
                .filter { it.getJSONObject("out_point").outPointBytes() !in reserved }
            val hash = routeEscrow.getString("gate_code")
            val explicit = routeEscrow.optJSONObject("gate_dep")
            val gate = if (explicit != null) findVaultCode(hash, listOf(explicit)) else {
                findVaultCode(hash, vaultDeps)
                    ?: findVaultCode(hash, escrow.take(8).flatMap { transactionCodeDeps(it.getJSONObject("out_point")) })
            }
            checkNotNull(gate) { "Live xUDT gate code is unavailable. Check the network profile." }
            request.put("gate_code", gate).put("escrow", escrow.asJson())
        }
        if (imported.isNotBlank()) {
            require(imported.length <= 128 * 1024) { "Vault payout witness is too large" }
            val value = imported.trim()
            val witness = if (value.startsWith('"')) org.json.JSONTokener(value).nextValue() as String else value
            request.put("withdrawal_witness", witness)
        }
        val review = NativeWallet.json("vault_payout_prepare", request)
        request.put("withdrawal_witness", review.getString("withdrawal_witness"))
        return reviewedPlan(Action.VAULT_PAYOUT, review.getString("recipient"), request, review, review.getLong("height"), vaultSource = source)
    }

    private fun transactionCodeDeps(point: JSONObject): List<JSONObject> {
        val origin = ckbTransaction(point.getString("tx_hash")) ?: return emptyList()
        return origin.optJSONObject("transaction")?.getJSONArray("cell_deps")?.objects().orEmpty()
            .filter { it.getString("dep_type") == "code" }.map { it.getJSONObject("out_point") }
    }

    private fun findVaultCode(hash: String, candidates: List<JSONObject>): JSONObject? {
        for (point in candidates.distinctBy { it.outPointBytes() }) {
            val data = runCatching { ckbLive(point).getJSONObject("data") }.getOrNull() ?: continue
            if (data.getString("hash").equals(hash, true)) return JSONObject().put("point", point).put("code", data.getString("content"))
        }
        return null
    }

    private fun signVaultPayout(plan: Plan, phrase: ByteArray): Receipt {
        checkCkb()
        val request = plan.request
        val vault = request.getJSONObject("vault")
        val reviewed = listOf(vault) + request.getJSONArray("ckb_cells").objects() +
            request.optJSONArray("escrow")?.objects().orEmpty()
        for (point in plan.review.getJSONArray("inputs").objects()) {
            val live = ckbLive(point)
            val expected = reviewed.first { it.getJSONObject("out_point").outPointBytes() == point.outPointBytes() }
            check(live.getJSONObject("output").similarOutput(expected.getJSONObject("output")) &&
                live.getJSONObject("data").getString("content") == expected.getString("output_data")) {
                "Vault payout input changed since review"
            }
        }
        for (code in listOfNotNull(request.optJSONObject("gate_code"), request.getJSONObject("vault_code"))) {
            val live = ckbLive(code.getJSONObject("point")).getJSONObject("data").getString("content")
            check(live == code.getString("code")) { "Vault payout code changed since review" }
        }
        checkReviewedCheckpoint(request.getJSONObject("checkpoint"))
        val signed = NativeWallet.json("vault_payout_sign", request, phrase)
        check(signed.getString("id") == plan.review.getString("id")) { "Signed payout differs from review" }
        val source = checkNotNull(plan.vaultSource)
        return Receipt(signed.getString("id"), Action.VAULT_PAYOUT, plan.recipient, signed.getString("amount"),
            signed.getString("fee"), identity, signed.getJSONObject("transaction").toString(), signed.getJSONArray("inputs").toString(), 1,
            certified = source.certified, checkpoint = plan.height, token = source.token,
            withdrawalTicket = source.withdrawalTicket, sourceReceipt = source.id)
    }

    fun verifyVaultPayout(receipt: Receipt): Receipt = vaultRelease(receipt)?.let { hash ->
        receipt.copy(settled = true, releaseHash = hash)
    } ?: receipt

    private fun vaultRelease(receipt: Receipt): String? {
        val config = bridge ?: return null
        val asset = receipt.token?.id
        val script = if (asset == null) config.getJSONObject("vault_type")
            else tokens.firstOrNull { it.id == asset }?.vaultType ?: return null
        checkCkb()
        val confirmedThrough = tip() - config.getLong("confirmations") + 1
        if (confirmedThrough < 0) return null
        val hintedOutput = receipt.vaultOutputHint?.let(::JSONObject)
        if (hintedOutput != null) {
            confirmedVaultRelease(receipt, hintedOutput, confirmedThrough)?.let { return it }
        }
        val range = JSONArray(listOf("0x0", "0x" + (confirmedThrough + 1).toString(16)))
        val searchKey = JSONObject().put("script", script).put("script_type", "type").put("script_search_mode", "exact")
            .put("group_by_transaction", false).put("filter", JSONObject().put("block_range", range))
        val page = rpc("get_transactions", searchKey, "desc", "0x20") as JSONObject
        for (row in page.getJSONArray("objects").objects()) {
            if (row.getString("io_type") != "output") continue
            val point = outPoint(row.getString("tx_hash"), hexLong(row.getString("io_index")))
            if (hintedOutput != null && hintedOutput.outPointBytes() == point.outPointBytes()) continue
            confirmedVaultRelease(receipt, point, confirmedThrough, row.getString("block_number"))?.let { return it }
        }
        return null
    }

    private fun confirmedVaultRelease(receipt: Receipt, point: JSONObject, confirmedThrough: Long, indexedBlock: String? = null): String? {
        val hash = point.getString("tx_hash")
        val reply = ckbTransaction(hash) ?: return null
        val status = reply.getJSONObject("tx_status")
        if (status.getString("status") != "committed") return null
        val request = proof().put("asset_id", receipt.token?.id).put("withdrawal_ticket", receipt.withdrawalTicket)
            .put("point", point).put("transaction", reply.optJSONObject("transaction") ?: return null)
        if (!NativeWallet.json("vault_release", request).getBoolean("candidate")) return null
        val block = status.getString("block_hash")
        val included = indexedBlock ?: (rpc("get_header", block) as? JSONObject)?.getString("number") ?: return null
        if (hexLong(included) > confirmedThrough || !rpc("get_block_hash", included).toString().equals(block, true)) return null
        val verified = NativeWallet.json("vault_release", ckbInclusion(request, hash, block)).getBoolean("verified")
        return hash.takeIf { verified && rpc("get_block_hash", included).toString().equals(block, true) }
    }

    private fun sporeRelease(receipt: Receipt): String? {
        val metadata = receipt.spore?.let(::JSONObject) ?: return null
        val route = spores.firstOrNull { it.id == metadata.getString("note_id") } ?: return null
        val escrow = receipt.escrowInput?.let(::JSONObject) ?: return null
        val messageId = receipt.messageId ?: return null
        val messageHash = receipt.messageHash ?: return null
        val confirmations = bridge?.getLong("confirmations") ?: return null
        checkCkb()
        val searchKey = JSONObject().put("script", route.originalType).put("script_type", "type")
            .put("script_search_mode", "exact").put("group_by_transaction", false)
        var cursor: String? = null
        repeat(8) {
            val page = (if (cursor == null) rpc("get_transactions", searchKey, "desc", "0x20")
                else rpc("get_transactions", searchKey, "desc", "0x20", cursor)) as JSONObject
            val rows = page.getJSONArray("objects").objects()
            for (row in rows.filter { it.getString("io_type") == "input" }.distinctBy { it.getString("tx_hash") }) {
                val hash = row.getString("tx_hash")
                val transaction = ckbTransaction(hash) ?: continue
                val status = transaction.getJSONObject("tx_status")
                if (status.getString("status") != "committed") continue
                val tx = transaction.optJSONObject("transaction") ?: continue
                if (tx.getJSONArray("inputs").objects().none { it.getJSONObject("previous_output").outPointBytes() == escrow.outPointBytes() }) continue
                val included = row.getString("block_number")
                val block = status.getString("block_hash")
                if (tip() - hexLong(included) + 1 < confirmations ||
                    !rpc("get_block_hash", included).toString().equals(block, true)) continue
                val origin = (ckbTransaction(escrow.getString("tx_hash")) ?: continue).getJSONObject("transaction")
                val request = proof().put("id", route.id).put("escrow_input", escrow)
                    .put("message_id", messageId).put("message_hash", messageHash).put("recipient", receipt.recipient)
                    .put("content_hash", metadata.getString("content_hash"))
                    .put("tx_hash", hash).put("transaction", tx).put("escrow_transaction", origin)
                val result = NativeWallet.json("spore_release", ckbInclusion(request, hash, block))
                if (result.getBoolean("matches") && rpc("get_block_hash", included).toString().equals(block, true)) return hash
            }
            val nextCursor = page.getString("last_cursor")
            if (rows.size < 32 || nextCursor == cursor || rows.any { it.getString("tx_hash") == escrow.getString("tx_hash") }) return null
            cursor = nextCursor
        }
        return null
    }

    fun confirmedCheckpointHeight(): Long? {
        val config = checkpointConfig ?: return null
        checkCkb()
        val confirmedThrough = tip() - config.getLong("confirmations") + 1
        if (confirmedThrough < 0) return null
        val script = config.getJSONObject("checkpoint_type")
        val range = JSONArray(listOf("0x0", "0x" + (confirmedThrough + 1).toString(16)))
        val searchKey = JSONObject().put("script", script).put("script_type", "type").put("script_search_mode", "exact")
            .put("group_by_transaction", false).put("filter", JSONObject().put("block_range", range))
        val page = rpc("get_transactions", searchKey, "desc", "0x10") as JSONObject
        val row = page.getJSONArray("objects").objects().firstOrNull { it.getString("io_type") == "output" } ?: return null
        val hash = row.getString("tx_hash")
        val reply = ckbTransaction(hash) ?: return null
        val status = reply.getJSONObject("tx_status")
        if (status.getString("status") != "committed") return null
        val block = status.getString("block_hash")
        val (included, _) = confirmedBlock(block)
        check(included == hexLong(row.getString("block_number")) && included <= confirmedThrough) {
            "CKB checkpoint index is stale"
        }
        val point = outPoint(hash, hexLong(row.getString("io_index")))
        val evidence = ckbInclusion(proof().put("point", point).put("transaction", reply.getJSONObject("transaction")), hash, block)
        val covered = NativeWallet.json("checkpoint", evidence).getLong("height")
        check(rpc("get_block_hash", row.getString("block_number")).toString().equals(block, true)) {
            "CKB checkpoint block was reorganized"
        }
        return covered
    }

    private fun ckbInclusion(body: JSONObject, hash: String, block: String): JSONObject = body
        .put("block", block).put("header", rpc("get_header", block))
        .put("inclusion", rpc("get_transaction_and_witness_proof", JSONArray(listOf(hash)), block))

    fun proveMessage(id: String, inbound: Boolean): JSONObject {
        checkStem()
        require(id.matches(Regex("0x[0-9a-fA-F]{64}"))) { "Enter a complete Intercell message ID" }
        return NativeWallet.json("prove_intercell", proof().put("id", id).put("inbound", inbound))
    }

    private fun ckbDeliveryMaterial(mailbox: IntercellMailbox, live: JSONObject, text: String): JSONObject {
        require(text.length <= 64 * 1024) { "Intercell delivery proof exceeds 64 KiB" }
        val value = text.trim()
        val imported = if (value.startsWith("{")) JSONObject(value) else null
        val id = imported?.getString("id") ?: value
        require(id.matches(Regex("0x[0-9a-fA-F]{64}"))) { "Enter a complete Stem Intercell message ID" }
        val material = JSONObject().put("id", id.lowercase()).put("checkpoint", liveCkbCheckpoint())
        if (imported != null) {
            material.put("input_type", imported.getString("input_type"))
            if (!imported.isNull("successor_root")) material.put("successor_root", imported.getString("successor_root"))
        } else {
            material.put("consumed", JSONArray(ckbConsumedMessages(mailbox, live)))
        }
        return material
    }

    private fun liveCkbCheckpoint(): JSONObject {
        val config = checkNotNull(bridge)
        val current = liveType(config.getJSONObject("checkpoint_type"), "CKB checkpoint")
        val point = current.getJSONObject("out_point")
        val hash = point.getString("tx_hash")
        val reply = ckbTransaction(hash) ?: error("CKB checkpoint transaction is unavailable")
        val status = reply.getJSONObject("tx_status")
        check(status.getString("status") == "committed") { "CKB checkpoint is awaiting confirmation" }
        val (height, block) = confirmedBlock(status.getString("block_hash"))
        check(tip() - height + 1 >= config.getLong("confirmations")) { "Live CKB checkpoint is awaiting confirmation depth" }
        val checkpoint = ckbInclusion(JSONObject().put("point", point).put("transaction", reply.getJSONObject("transaction")), hash, block)
        check(rpc("get_block_hash", "0x" + height.toString(16)).toString().equals(block, true)) {
            "CKB checkpoint was reorganized"
        }
        return checkpoint
    }

    private fun checkReviewedCheckpoint(checkpoint: JSONObject) {
        val config = checkNotNull(bridge)
        val live = ckbLive(checkpoint.getJSONObject("point"))
        check(live.getJSONObject("output").getJSONObject("type").similarScript(config.getJSONObject("checkpoint_type"))) {
            "CKB checkpoint changed since review"
        }
        val (height, _) = confirmedBlock(checkpoint.getString("block"))
        check(tip() - height + 1 >= config.getLong("confirmations")) {
            "CKB checkpoint is awaiting confirmation depth"
        }
    }

    private fun ckbConsumedMessages(mailbox: IntercellMailbox, live: JSONObject): List<String> {
        // 0x prefix, eight-byte nonce, then the 32-byte replay root.
        if (live.getString("output_data").substring(18, 82).all { it == '0' }) return emptyList()
        val key = JSONObject().put("script", mailbox.type).put("script_type", "type")
            .put("script_search_mode", "exact").put("group_by_transaction", true)
        val consumed = mutableListOf<String>()
        var cursor: String? = null
        repeat(64) {
            val after = cursor
            val page = (if (after == null) rpc("get_transactions", key, "desc", "0x20")
                else rpc("get_transactions", key, "desc", "0x20", after)) as JSONObject
            val rows = page.getJSONArray("objects").objects()
            for (row in rows) {
                val cells = row.getJSONArray("cells")
                val indices = (0 until cells.length()).map(cells::getJSONArray)
                val input = indices.singleOrNull { it.getString(0) == "input" }
                val output = indices.singleOrNull { it.getString(0) == "output" }
                    ?: error("The archive is missing a mailbox successor")
                if (input == null) return consumed
                val hash = row.getString("tx_hash")
                val reply = ckbTransaction(hash) ?: error("CKB mailbox history is unavailable")
                val status = reply.getJSONObject("tx_status")
                check(status.getString("status") == "committed") { "CKB mailbox history changed" }
                val result = NativeWallet.json("intercell_consumed_message", proof().put("type", mailbox.type).put("hash", hash)
                    .put("input_index", hexLong(input.getString(1))).put("output_index", hexLong(output.getString(1)))
                    .put("transaction", reply.getJSONObject("transaction")))
                if (!result.isNull("id")) consumed += result.getString("id")
            }
            if (rows.size < 32) return consumed
            cursor = page.getString("last_cursor")
            check(cursor != after) { "CKB mailbox history cursor did not advance" }
        }
        error("Mailbox history exceeds the wallet limit. Import a delivery proof.")
    }

    private fun deliveryRequest(receipt: Receipt): JSONObject {
        val messageId = checkNotNull(receipt.messageId) { "Receipt has no Intercell message ID" }
        val recordHash = receipt.messageHash ?: proveMessage(messageId, inbound = false).let { message ->
            check(message.getBoolean("found")) { "The signed message was not found in the certified Stem outbox" }
            message.getString("record_hash")
        }
        return proof().put("mailbox", receipt.recipient).put("message_id", messageId).put("record_hash", recordHash)
    }

    private fun verifyDeliveryProof(request: JSONObject, inputs: JSONArray, hash: String, block: String, height: String) {
        val origins = inputs.objects().map { point ->
            val source = ckbTransaction(point.getString("tx_hash"))
                ?: error("CKB mailbox input transaction is unavailable")
            source.getJSONObject("transaction")
        }
        val verified = NativeWallet.json("intercell_delivery", ckbInclusion(request.put("origins", JSONArray(origins)), hash, block))
        check(verified.getBoolean("matches")) { "Delivery does not match this receipt" }
        check(rpc("get_block_hash", height).toString().equals(block, true)) { "CKB delivery block was reorganized" }
    }

    private fun observeCkbDelivery(receipt: Receipt): Receipt {
        checkCkb()
        val config = checkNotNull(bridge) { "Intercell requires a bridged profile" }
        val indexedThrough = hexLong((rpc("get_indexer_tip") as JSONObject).getString("block_number"))
        val confirmedThrough = minOf(indexedThrough, tip() - config.getLong("confirmations") + 1)
        val scan = mailboxScans[receipt.id] ?: MailboxScan(receipt.mailboxSearchFrom ?: 0)
        val through = scan.through ?: confirmedThrough
        if (through < scan.from || through > confirmedThrough) return receipt
        val range = JSONArray(listOf("0x" + scan.from.toString(16), "0x" + (through + 1).toString(16)))
        val key = JSONObject().put("script", JSONObject(checkNotNull(receipt.mailboxType)))
            .put("script_type", "type").put("script_search_mode", "exact").put("group_by_transaction", false)
            .put("filter", JSONObject().put("block_range", range))
        val cursor = scan.cursor
        val page = (if (cursor == null) rpc("get_transactions", key, "asc", "0x20")
            else rpc("get_transactions", key, "asc", "0x20", cursor)) as JSONObject
        val rows = page.getJSONArray("objects").objects()
        if (rows.any { it.getString("io_type") == "output" }) {
            val request = deliveryRequest(receipt).put("search", true)
            for (row in rows.filter { it.getString("io_type") == "output" }.distinctBy { it.getString("tx_hash") }) {
                val hash = row.getString("tx_hash")
                val height = row.getString("block_number")
                check(hexLong(height) in scan.from..through) { "CKB mailbox index is stale" }
                val delivery = ckbTransaction(hash) ?: error("Indexed mailbox transaction is unavailable")
                val status = delivery.getJSONObject("tx_status")
                check(status.getString("status") == "committed") { "CKB mailbox index is stale" }
                request.put("tx_hash", hash).put("transaction", delivery.getJSONObject("transaction"))
                val inputs = NativeWallet.json("intercell_delivery", request).getJSONArray("inputs")
                if (inputs.length() == 0) continue
                val block = status.getString("block_hash")
                check(rpc("get_block_hash", height).toString().equals(block, true)) { "CKB mailbox index is stale" }
                verifyDeliveryProof(request, inputs, hash, block, height)
                mailboxScans.remove(receipt.id)
                return receipt.copy(settled = true, releaseHash = hash)
            }
        }
        mailboxScans[receipt.id] = if (rows.size < 32) MailboxScan(through + 1) else {
            val next = page.getString("last_cursor")
            check(next != cursor) { "CKB mailbox index did not advance" }
            scan.copy(through = through, cursor = next)
        }
        return receipt
    }

    fun verifyCkbDelivery(receipt: Receipt, hash: String): Receipt {
        check(receipt.action == Action.INTERCELL && receipt.checkpoint != null) { "Awaiting the confirmed CKB checkpoint" }
        require(hash.matches(Regex("0x[0-9a-fA-F]{64}"))) { "Enter the complete CKB delivery transaction ID" }
        checkCkb()
        val config = checkNotNull(bridge) { "Intercell requires a bridged profile" }
        val delivery = ckbTransaction(hash) ?: error("CKB delivery transaction is unavailable")
        val status = delivery.getJSONObject("tx_status")
        check(status.getString("status") == "committed") { "CKB delivery is awaiting confirmation" }
        val block = status.getString("block_hash")
        val (origin, _) = confirmedBlock(block)
        check(tip() - origin + 1 >= config.getLong("confirmations")) { "CKB delivery is awaiting confirmation depth" }
        val request = deliveryRequest(receipt)
            .put("tx_hash", hash).put("transaction", delivery.getJSONObject("transaction"))
        val inputs = NativeWallet.json("intercell_delivery", request).getJSONArray("inputs")
        verifyDeliveryProof(request, inputs, hash, block, "0x" + origin.toString(16))
        mailboxScans.remove(receipt.id)
        return receipt.copy(settled = true, releaseHash = hash)
    }

    private fun checkIntercellCode() {
        val config = checkNotNull(intercellConfig) { "No Intercell mailbox configured" }
        val code = ckbLive(config.getJSONObject("dep")).getJSONObject("data").getString("hash")
        check(code.equals(config.getString("code"), true)) { "CKB Intercell code differs from the profile" }
    }

    fun proveCell(hash: String, index: Long): JSONObject {
        checkStem()
        require(hash.matches(Regex("0x[0-9a-fA-F]{64}")) && index in 0..0xffffffffL) { "Enter a complete outpoint" }
        return NativeWallet.json("prove_live", proof().put("point", outPoint(hash.lowercase(), index)))
    }
}

private fun JSONObject.similarOutput(other: JSONObject): Boolean {
    val type = optJSONObject("type")
    val otherType = other.optJSONObject("type")
    return getString("capacity") == other.getString("capacity") &&
        getJSONObject("lock").similarScript(other.getJSONObject("lock")) &&
        if (type == null || otherType == null) type == otherType else type.similarScript(otherType)
}

private fun JSONObject.similarScript(other: JSONObject) =
    getString("code_hash") == other.getString("code_hash") &&
        getString("hash_type") == other.getString("hash_type") && getString("args") == other.getString("args")
