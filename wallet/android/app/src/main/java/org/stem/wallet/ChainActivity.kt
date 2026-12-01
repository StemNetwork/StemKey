package org.stem.wallet

import org.json.JSONObject
import java.math.BigInteger
import java.util.Locale

internal enum class ActivityChain(val label: String) { CKB("CKB"), STEM("Stem") }
internal enum class ActivityDirection(val label: String) { ANY("All directions"), IN("Received"), OUT("Sent") }

internal val Receipt.activityChain get() = if (action.ckbSource) ActivityChain.CKB else ActivityChain.STEM

private fun JSONObject.recipientAssetOutputs(): Sequence<JSONObject> =
    optJSONArray("recipients")?.objects().orEmpty().asSequence().flatMap {
        it.optJSONArray("outputs")?.objects().orEmpty().asSequence()
    }

private fun Receipt.batchAssetOutputs(): Sequence<JSONObject> {
    val details = batch?.let(::JSONObject) ?: return emptySequence()
    return details.recipientAssetOutputs() + details.optJSONArray("token_change")?.objects().orEmpty()
}

internal data class RecordedAssetQuantity(val units: BigInteger, val decimals: Int?, val net: Boolean = false)

internal data class ActivitySubject(val index: Int, val name: String, val account: JSONObject, val defaultName: Boolean = false) {
    val displayAccount get() = WalletAccount(index, name, defaultName)
}
internal data class ActivityAnchor(val height: Long, val hash: String? = null)

internal data class ActivityAsset(val id: String, val label: String, val decimals: Int,
    val collectible: Boolean, val ckbType: JSONObject?, val stemType: String,
    val title: String = label, val rawUnits: Boolean = false, val ckbTypeHash: String? = null,
    val protocolType: String? = null, val ckbCellCount: Boolean = false) {
    val unitSelector: Int get() = if (collectible) 2 else 1
    val fixedChain get() = when {
        ckbType != null && stemType.isEmpty() -> ActivityChain.CKB
        ckbType == null -> ActivityChain.STEM
        else -> null
    }
    val shortId get() = "${id.take(12)}…${id.takeLast(8)}"
    val searchKey get() = "$id/$stemType/$unitSelector"

    fun typeHash(chain: ActivityChain) = if (chain == ActivityChain.CKB) ckbTypeHash else stemType

    fun protocolCell(): Pair<String, ActivityProtocolRole>? = protocolType?.takeUnless { it == stemType }?.let {
        it to if (collectible) ActivityProtocolRole.COLLECTIBLE_CONTENT else ActivityProtocolRole.SUPPLY_CONTROLLER
    }

    private val receiptKind get() = when {
        collectible && fixedChain == ActivityChain.STEM -> PaymentAssetKind.COLLECTIBLE
        collectible -> PaymentAssetKind.SPORE
        fixedChain == ActivityChain.STEM -> PaymentAssetKind.CAPPED
        else -> PaymentAssetKind.TOKEN
    }

    fun receiptMatches(receipt: Receipt): Boolean {
        if (ckbCellCount) return false
        val kind = receiptKind
        fun matches(output: JSONObject) = output.optString("id") == id && output.optString("kind") == kind.name.lowercase()
        if (receipt.spaceAsset?.let { matches(JSONObject(it)) } == true) return true
        val single = when (kind) {
            PaymentAssetKind.COLLECTIBLE -> receipt.collectible?.let { JSONObject(it).optString("id") }
            PaymentAssetKind.CAPPED -> receipt.token?.id.takeIf { receipt.action.cappedToken }
            PaymentAssetKind.SPORE -> receipt.spore?.let { JSONObject(it).optString("note_id") }
            PaymentAssetKind.TOKEN -> receipt.token?.id.takeUnless { receipt.action.cappedToken }
        }
        if (single == id) return true
        return receipt.batchAssetOutputs().any(::matches) ||
            receipt.consolidation?.let { JSONObject(it).getJSONArray("outputs").objects().any(::matches) } == true
    }

    fun recordedQuantity(receipt: Receipt): RecordedAssetQuantity? {
        if (!receiptMatches(receipt)) return null
        val kind = receiptKind
        val key = kind to id
        val accounting = receipt.paymentAccounting
        accounting?.assets?.get(key)?.let { known ->
            val debit = accounting.assetDebits.firstOrNull { it.asset.kind == kind && it.asset.id == id }
            return RecordedAssetQuantity(debit?.units?.negate() ?: BigInteger.ZERO, debit?.decimals ?: known.decimals, net = true)
        }
        if (receipt.action.consolidation || receipt.action == Action.STEM_COLLECTIBLE_EDIT) {
            return RecordedAssetQuantity(BigInteger.ZERO, decimals.takeUnless { rawUnits }, net = true)
        }
        val lines = (receipt.batch?.let { JSONObject(it).recipientAssetOutputs() }.orEmpty() +
            listOfNotNull(receipt.spaceAsset?.let(::JSONObject)))
            .filter { it.optString("id") == id && it.optString("kind") == kind.name.lowercase() }.toList()
        if (lines.isNotEmpty()) {
            if (!kind.quantity) return RecordedAssetQuantity(lines.size.toBigInteger(), 0)
            val precision = lines.map { it.optInt("decimals", -1).takeIf { value -> value in 0..38 } }.distinct()
            if (precision.size != 1) return null
            val total = lines.fold(BigInteger.ZERO) { sum, line ->
                val units = line.optString("amount").toBigIntegerOrNull()?.takeIf { it.signum() >= 0 } ?: return null
                sum + units
            }
            return RecordedAssetQuantity(total, precision.single())
        }
        val direct = receipt.token
        if (kind.quantity && direct?.id == id) return direct.amount.toBigIntegerOrNull()?.takeIf { it.signum() >= 0 }
            ?.let { RecordedAssetQuantity(it, direct.decimals.takeIf { value -> value in 0..38 }) }
        if (kind == PaymentAssetKind.SPORE && receipt.spore?.let { JSONObject(it).optString("note_id") } == id ||
            kind == PaymentAssetKind.COLLECTIBLE && receipt.collectible?.let { JSONObject(it).optString("id") } == id) {
            return RecordedAssetQuantity(BigInteger.ONE, 0)
        }
        return null
    }

    companion object {
        fun token(token: BridgeToken) = ActivityAsset(token.id, token.symbol, token.decimals, false, token.l1Type, token.wrappedTypeHash,
            ckbTypeHash = token.id)
        fun ckbToken(token: CkbPaymentToken) = ActivityAsset(token.id, token.symbol, token.decimals, false, token.type, "",
            ckbTypeHash = token.id)
        fun spore(route: SporeRoute) = ActivityAsset(route.id, route.label, 0, true, route.originalType, route.nativeTypeHash,
            ckbTypeHash = route.originalTypeHash)
        fun ckbType(hash: String, script: JSONObject) =
            ActivityAsset(hash, shortAssetId(hash), 0, false, script, "", ckbTypeHash = hash, ckbCellCount = true)
        fun capped(token: CappedToken) = ActivityAsset(token.id, token.symbol, token.decimals, false, null, token.id,
            title = token.name, protocolType = token.controllerTypeHash)
        fun nativeCollectible(asset: NativeCollectible) = ActivityAsset(asset.id, asset.name, 0, true, null, asset.id,
            protocolType = asset.contentTypeHash)
        fun unidentifiedStem(id: String, collectible: Boolean) =
            ActivityAsset(id, "${id.take(12)}…${id.takeLast(8)}", 0, collectible, null, id, rawUnits = !collectible)

        fun previouslyUsed(receipt: Receipt): List<ActivityAsset> = buildList {
            archivedSingleAsset(receipt)?.let(::add)
            receipt.paymentAccounting?.assets?.values.orEmpty().mapNotNullTo(this, ::archivedNativeAsset)
            receipt.batchAssetOutputs().mapNotNull { runCatching { it.nativePaymentOption() }.getOrNull() }
                .mapNotNullTo(this, ::archivedNativeAsset)
            receipt.consolidation?.let { JSONObject(it).optJSONArray("outputs")?.objects() }.orEmpty()
                .mapNotNull { runCatching { it.nativePaymentOption() }.getOrNull() }.mapNotNullTo(this, ::archivedNativeAsset)
        }.distinctBy(ActivityAsset::searchKey)

        private fun archivedNativeAsset(asset: PaymentAssetOption): ActivityAsset? {
            if (!asset.kind.native) return null
            val id = parseActivityId(asset.id) ?: return null
            val decimals = asset.decimals?.takeIf { it in 0..38 }
            return ActivityAsset(id, asset.label, decimals ?: 0, !asset.kind.quantity, null, id,
                title = asset.name, rawUnits = asset.kind.quantity && decimals == null)
        }

        fun archivedSingleAsset(receipt: Receipt): ActivityAsset? {
            if (receipt.action.cappedToken) {
                val token = receipt.token ?: return null
                val id = parseActivityId(token.id) ?: return null
                val supply = receipt.supply?.let(::JSONObject)
                val name = supply?.optString("name").orEmpty().ifBlank { token.symbol }
                val protocolType = supply?.takeIf { parseActivityId(it.optString("id")) == id }
                    ?.let { parseActivityId(it.optString("controller_type_hash")) }
                return ActivityAsset(id, token.symbol, token.decimals, false, null, id, title = name, protocolType = protocolType)
            }
            if (!receipt.action.nativeCollectible) return null
            val saved = receipt.collectible?.let(::JSONObject) ?: return null
            val id = parseActivityId(saved.optString("id")) ?: return null
            return ActivityAsset(id, saved.optString("name").ifBlank { id }, 0, true, null, id,
                protocolType = parseActivityId(saved.optString("content_type_hash")))
        }
    }
}

internal data class ActivityAssetResults(val assets: List<ActivityAsset>, val incomplete: Boolean)

internal class ActivityAssetSearch(
    val known: List<ActivityAsset>,
    val nativeTokens: Boolean,
    val nativeCollectibles: Boolean,
    val loadCkb: (suspend (allAccounts: Boolean) -> ActivityAssetResults)? = null,
    val loadNative: suspend (allAccounts: Boolean) -> ActivityAssetResults,
)

internal fun matchActivityAssets(assets: List<ActivityAsset>, query: String): List<ActivityAsset> {
    val phrase = query.trim()
    val id = parseActivityId(phrase)
    val matching = assets.distinctBy(ActivityAsset::searchKey).filter { asset ->
        if (id != null) asset.id.equals(id, true) || asset.stemType.equals(id, true)
        else sequenceOf(asset.id, asset.stemType, asset.label, asset.title).any { it.contains(phrase, ignoreCase = true) }
    }
    return matching.sortedWith(compareBy({ it.title.lowercase(Locale.ROOT) }, { it.id }))
}

internal fun activityTokenUnits(data: String): BigInteger? {
    val bytes = data.takeIf { it.startsWith("0x") && it.length == 34 }?.removePrefix("0x") ?: return null
    return try { BigInteger(1, bytes.hexToByteArray().reversedArray()) } catch (_: IllegalArgumentException) { null }
}

internal data class ActivityEffect(
    val id: String,
    val height: Long,
    val timestampMs: Long?,
    val spent: BigInteger?,
    val received: BigInteger?,
    val hasInput: Boolean,
    val hasOutput: Boolean,
) {
    val change: BigInteger? get() = spent?.let { input -> received?.subtract(input) }
    val directionUnresolved get() = change == null && hasInput == hasOutput
    val direction: ActivityDirection get() {
        val net = change?.signum()
        return when {
            net == 1 || (net == null && hasOutput && !hasInput) -> ActivityDirection.IN
            net == -1 || (net == null && hasInput && !hasOutput) -> ActivityDirection.OUT
            else -> ActivityDirection.ANY
        }
    }

    fun matchesDirection(filter: ActivityDirection) = filter == ActivityDirection.ANY || directionUnresolved || direction == filter
}

internal data class ActivityPage(
    val entries: List<ActivityEffect>,
    val firstHeight: Long?,
    val next: String?,
    val lastScannedHeight: Long? = entries.lastOrNull()?.height,
)

internal data class IndexedAccountEffect(val account: WalletAccount, val effect: ActivityEffect)

internal data class IndexedActivity(val chain: ActivityChain, val effect: ActivityEffect, val accounts: List<IndexedAccountEffect>,
    val accountScope: List<ActivitySubject> = emptyList())

internal enum class ActivityProtocolRole { SUPPLY_CONTROLLER, COLLECTIBLE_CONTENT }

internal data class ActivityTypeChange(val type: String, val asset: ActivityAsset?, val inputs: Long, val outputs: Long,
    val spent: BigInteger?, val received: BigInteger?, val protocolRole: ActivityProtocolRole? = null,
    val historyAsset: ActivityAsset? = asset)

internal data class ActivityAccountAssets(val account: WalletAccount, val changes: List<ActivityTypeChange>,
    val more: Long = 0, val covered: Boolean = true, val completeInputs: Boolean = true, val netCapacity: BigInteger? = null)

internal fun List<ActivityAccountAssets>.netCapacity(): BigInteger? {
    if (isEmpty()) return null
    var total = BigInteger.ZERO
    for (account in this) total += account.netCapacity ?: return null
    return total
}

internal class ChainHistory(
    val chain: ActivityChain,
    val anchor: ActivityAnchor,
    val accounts: List<ActivitySubject>,
    val pages: Map<Int, ActivityPage>,
) {
    val coveredFrom: Long? = if (pages.values.any { it.firstHeight == null }) null else pages.values.mapNotNull { it.firstHeight }.maxOrNull()
    private val frontier = pages.values.filter { it.next != null }.mapNotNull(ActivityPage::lastScannedHeight).maxOrNull()
    val hasMore get() = pages.values.any { it.next != null }

    // Two accounts can touch the same transaction. Hold its entire final block
    // until each account has read past that height, so totals never reflect half a transfer.
    private val indexedRows: List<IndexedActivity> by lazy {
        accounts.flatMap { account ->
            val owner = account.displayAccount
            pages.getValue(account.index).entries.map { IndexedAccountEffect(owner, it) }
        }.groupBy { it.effect.id }.values.mapNotNull { parts ->
            val first = parts.first().effect
            check(parts.all { it.effect.height == first.height && it.effect.timestampMs == first.timestampMs }) {
                "Accounts disagree about this transaction's block"
            }
            if (accounts.size > 1 && frontier != null && first.height <= frontier) return@mapNotNull null
            fun total(amount: (ActivityEffect) -> BigInteger?): BigInteger? {
                val values = parts.map { amount(it.effect) }
                return if (values.any { it == null }) null else values.filterNotNull().fold(BigInteger.ZERO, BigInteger::add)
            }
            IndexedActivity(chain, first.copy(spent = total(ActivityEffect::spent), received = total(ActivityEffect::received),
                hasInput = parts.any { it.effect.hasInput }, hasOutput = parts.any { it.effect.hasOutput }), parts, accounts)
        }
    }

    fun rows(): List<IndexedActivity> = indexedRows

    fun nextAccounts(): List<ActivitySubject> = accounts.filter { account ->
        val page = pages.getValue(account.index)
        page.next != null && (frontier == null || page.lastScannedHeight == frontier)
    }

    fun advance(additions: Map<Int, ActivityPage>): ChainHistory {
        check(additions.keys == nextAccounts().map(ActivitySubject::index).toSet()) { "Wallet activity page scope changed" }
        val updated = pages.toMutableMap()
        for ((index, next) in additions) {
            val previous = pages.getValue(index)
            check(previous.next != next.next && previous.firstHeight == next.firstHeight) { "Wallet activity coverage changed. Refresh to continue." }
            val known = previous.entries.mapTo(hashSetOf(), ActivityEffect::id)
            val boundary = previous.lastScannedHeight ?: anchor.height
            check((next.lastScannedHeight ?: boundary) <= boundary && next.entries.none { it.id in known } &&
                next.entries.all { it.height <= boundary }) {
                "Wallet activity pages overlap"
            }
            updated[index] = next.copy(entries = previous.entries + next.entries)
        }
        return ChainHistory(chain, anchor, accounts, updated)
    }
}

private val transactionHash = Regex("0[xX][0-9a-fA-F]{64}")

internal fun parseActivityId(input: String): String? = input.trim().let { text ->
    text.takeIf { transactionHash.matches(it) } ?: "0x$text".takeIf { transactionHash.matches(it) }
}?.lowercase()

internal fun readStemActivity(result: JSONObject, anchor: ActivityAnchor, previous: String?, asset: Boolean = false): ActivityPage {
    check(result.getLong("through") == anchor.height) { "Stem activity anchor changed" }
    val first = result.optLongOrNull("first")
    val entries = result.getJSONArray("entries").objects().map { row ->
        val id = parseActivityId(row.getString("id")) ?: error("Invalid Stem transaction ID")
        val height = row.getLong("height")
        val spent = if (asset && row.has("spent") && row.isNull("spent")) null else row.getString("spent").toBigInteger()
        val received = if (asset && row.has("received") && row.isNull("received")) null else row.getString("received").toBigInteger()
        val hasInput = if (asset) row.getBoolean("has_input") else spent?.signum() == 1
        val hasOutput = if (asset) row.getBoolean("has_output") else received?.signum() == 1
        check(first != null && height in first..anchor.height && (spent == null || spent.signum() >= 0) &&
            (received == null || received.signum() >= 0) && (hasInput || spent == BigInteger.ZERO) &&
            (hasOutput || received == BigInteger.ZERO) && (!asset || hasInput || hasOutput)) { "Invalid Stem activity row" }
        ActivityEffect(id, height, row.getLong("timestamp_ms"), spent, received, hasInput, hasOutput)
    }
    val next = result.opt("next") as? String
    check(entries.distinctBy(ActivityEffect::id).size == entries.size && entries.zipWithNext().all { (a, b) ->
        a.height > b.height || (a.height == b.height && a.id < b.id)
    }) { "Stem returned activity out of order" }
    check(next == null || (next.length == 80 && next != previous && entries.isNotEmpty())) { "Stem activity cursor did not advance" }
    return ActivityPage(entries, first, next)
}
