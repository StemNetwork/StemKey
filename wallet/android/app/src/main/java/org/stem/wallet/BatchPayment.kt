package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Locale

internal const val MAX_PAYMENT_RECIPIENTS = 8
internal const val MAX_PAYMENT_ASSETS = 16

internal enum class PaymentAssetKind(val quantity: Boolean) {
    TOKEN(true), SPORE(false), CAPPED(true), COLLECTIBLE(false);

    val native get() = this == CAPPED || this == COLLECTIBLE
    val uniqueLabel get() = if (this == COLLECTIBLE) R.string.activity_asset_collectible else R.string.payment_asset_spore
}

internal data class PaymentAsset(val kind: PaymentAssetKind, val id: String, val amount: String = "") {
    fun encode() = JSONObject().put("kind", kind.name.lowercase()).put("id", id).apply {
        if (kind.quantity) put("amount", amount)
    }

    companion object {
        fun read(value: JSONObject) = with(value) {
            PaymentAsset(PaymentAssetKind.valueOf(getString("kind").uppercase()), getString("id"), optString("amount"))
        }
    }
}

internal data class PaymentRecipient(val address: String = "", val amount: String = "", val assets: List<PaymentAsset> = emptyList(),
    val separateCapacity: Boolean = false) {
    private fun encode() = JSONObject().put("recipient", address).put("amount", amount)
        .put("assets", assets.map(PaymentAsset::encode).asJson())
        .apply { if (separateCapacity) put("separate_capacity", true) }

    companion object {
        fun encode(rows: List<PaymentRecipient>) = rows.map(PaymentRecipient::encode).asJson()

        fun read(rows: JSONArray) = rows.objects().map {
            PaymentRecipient(it.getString("recipient"), it.getString("amount"), it.getJSONArray("assets").objects().map(PaymentAsset::read),
                it.optBoolean("separate_capacity"))
        }
    }
}

internal data class PaymentDraftAsset(val kind: PaymentAssetKind, val id: String, val amount: DecimalInput = DecimalInput())

internal data class PaymentDraftRecipient(val address: String = "", val amount: DecimalInput = DecimalInput(),
    val assets: List<PaymentDraftAsset> = emptyList(), val separateCapacity: Boolean = false) {
    companion object {
        fun encode(rows: List<PaymentDraftRecipient>): String = rows.map { row ->
            JSONObject().put("recipient", row.address).putDraftAmount(row.amount)
                .apply { if (row.separateCapacity) put("separate_capacity", true) }
                .put("assets", row.assets.map { asset ->
                    PaymentAsset(asset.kind, asset.id).encode().apply {
                        if (asset.kind.quantity) putDraftAmount(asset.amount)
                    }
                }.asJson())
        }.asJson().toString()

        fun read(encoded: String): List<PaymentDraftRecipient> = JSONArray(encoded).objects().map { row ->
            PaymentDraftRecipient(row.getString("recipient"), row.draftAmount(), row.getJSONArray("assets").objects().map {
                val asset = PaymentAsset.read(it)
                PaymentDraftAsset(asset.kind, asset.id, it.draftAmount())
            }, row.optBoolean("separate_capacity"))
        }
    }
}

internal fun JSONObject.putDraftAmount(amount: DecimalInput) = put("amount", amount.text).put("amount_locale", amount.inputLocale)

internal fun JSONObject.draftAmount() = DecimalInput(optString("amount"), optString("amount_locale").ifEmpty { null })

internal data class PaymentAssetOption(val kind: PaymentAssetKind, val id: String, val label: String, val available: String?,
    val typeHash: String = id, val originalTypeHash: String = id, val decimals: Int? = null, val name: String = label) {
    fun draft() = PaymentAsset(kind, id)

    fun matches(query: String): Boolean {
        val text = query.trim()
        val hash = parseActivityId(text)
        val identifiers = listOf(id, typeHash, originalTypeHash)
        return if (hash != null) identifiers.any { hash.equals(it, true) }
        else label.contains(text, true) || name.contains(text, true) || identifiers.any { it.contains(text, true) }
    }
}

internal fun paymentQuantityLimits(rows: List<PaymentDraftRecipient>, quantities: List<List<DecimalValue?>>,
    catalog: Map<Pair<PaymentAssetKind, String>, PaymentAssetOption>, fundedUnits: Map<String, BigInteger>?,
    automaticSelection: Boolean): List<List<String?>> {
    val allocated = mutableMapOf<Pair<PaymentAssetKind, String>, BigDecimal>()
    for ((rowIndex, row) in rows.withIndex()) {
        for ((assetIndex, asset) in row.assets.withIndex()) {
            val amount = quantities[rowIndex][assetIndex]?.canonical ?: continue
            val key = asset.kind to asset.id
            allocated[key] = (allocated[key] ?: BigDecimal.ZERO) + amount.toBigDecimal()
        }
    }
    return rows.mapIndexed { rowIndex, row ->
        row.assets.mapIndexed assetLoop@{ assetIndex, asset ->
            val key = asset.kind to asset.id
            val option = catalog[key]
            val decimals = option?.decimals ?: return@assetLoop null
            val cellKey = "${asset.kind.name.lowercase()}:${asset.id}"
            val fromCells = fundedUnits?.let { (it[cellKey] ?: BigInteger.ZERO).toBigDecimal().movePointLeft(decimals) }
            val nativeLimit = option.available?.toBigDecimal()
            val available = when {
                asset.kind.native && nativeLimit != null && fromCells != null -> minOf(nativeLimit, fromCells)
                asset.kind.native && automaticSelection -> nativeLimit
                !asset.kind.native -> fromCells
                else -> null
            } ?: return@assetLoop null
            val entered = quantities[rowIndex][assetIndex]?.canonical?.toBigDecimal() ?: BigDecimal.ZERO
            val elsewhere = (allocated[key] ?: BigDecimal.ZERO) - entered
            (available - elsewhere).max(BigDecimal.ZERO).stripTrailingZeros().toPlainString()
        }
    }
}

internal fun BridgeToken.paymentOption(chain: RecipientChain, available: String? = null) =
    PaymentAssetOption(PaymentAssetKind.TOKEN, id, symbol, available, if (chain == RecipientChain.CKB) id else wrappedTypeHash,
        decimals = decimals)

internal fun CappedToken.paymentOption(available: String? = null) =
    PaymentAssetOption(PaymentAssetKind.CAPPED, id, symbol, available, decimals = decimals, name = name)

internal fun SporeRoute.paymentOption(chain: RecipientChain) =
    PaymentAssetOption(PaymentAssetKind.SPORE, id, label, null,
        if (chain == RecipientChain.CKB) originalTypeHash else nativeTypeHash, originalTypeHash)

internal fun JSONObject.paymentAssetKey(): Pair<PaymentAssetKind, String>? = when (optString("kind")) {
    "token" -> PaymentAssetKind.TOKEN to getString("id")
    "spore" -> PaymentAssetKind.SPORE to getString("id")
    "capped" -> PaymentAssetKind.CAPPED to getString("id")
    "collectible" -> PaymentAssetKind.COLLECTIBLE to getString("id")
    else -> null
}

internal fun JSONObject.nativePaymentOption(): PaymentAssetOption? {
    val (kind, id) = paymentAssetKey()?.takeIf { it.first.native } ?: return null
    val decimals = if (kind.quantity) getInt("decimals") else null
    val available = decimals?.let { optString("amount").takeIf(String::isNotEmpty)?.let { units -> decimalUnits(units, it) } }
    val label = getString("label")
    return PaymentAssetOption(kind, id, label, available, decimals = decimals, name = optString("name", label))
}

internal fun paymentAssetLabel(asset: JSONObject, locale: Locale = Locale.ROOT): String? = when (asset.getString("kind")) {
    "token", "capped" -> {
        val amount = decimalUnits(asset.getString("amount"), asset.getInt("decimals"))
        "${localizedDecimal(amount, locale)} ${asset.getString("symbol")}"
    }
    "spore", "collectible" -> asset.getString("label")
    else -> null
}
