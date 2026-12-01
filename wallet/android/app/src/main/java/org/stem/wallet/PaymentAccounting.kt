package org.stem.wallet

import java.math.BigInteger
import org.json.JSONArray
import org.json.JSONObject

internal data class ReviewedSigner(
    val accountIndex: Int,
    val address: String,
    val chain: RecipientChain,
    val networkName: String,
    val networkIdentity: String,
    val genesis: String,
)

internal data class ReviewedAssetDebit(val asset: PaymentAssetOption, val units: BigInteger, val decimals: Int)

internal data class PaymentRecipientCapacity(val total: BigInteger, val plain: BigInteger?) {
    val carried: BigInteger? get() = plain?.let(total::subtract)

    companion object {
        fun read(total: String, outputs: List<JSONObject>): PaymentRecipientCapacity {
            val capacity = total.toBigInteger()
            val ordinary = outputs.map { it.optString("kind") == "capacity" }
            if (ordinary.all { it }) return PaymentRecipientCapacity(capacity, capacity)
            if (outputs.indices.any { !ordinary[it] && outputs[it].paymentAssetKey() == null }) {
                return PaymentRecipientCapacity(capacity, null)
            }
            if (ordinary.none { it }) return PaymentRecipientCapacity(capacity, BigInteger.ZERO)

            var plain = BigInteger.ZERO
            var accounted = BigInteger.ZERO
            for ((index, output) in outputs.withIndex()) {
                val units = output.optString("capacity").toBigIntegerOrNull()?.takeIf { it.signum() > 0 }
                    ?: return PaymentRecipientCapacity(capacity, null)
                accounted += units
                if (ordinary[index]) plain += units
            }
            return PaymentRecipientCapacity(capacity, plain.takeIf { accounted == capacity })
        }
    }
}

internal data class PaymentInputCell(val capacity: BigInteger, val typed: Boolean)

internal data class PaymentFundingDetails(val mode: CellSelectionMode?, val maximum: Boolean,
    val inputs: List<PaymentInputCell>, val excluded: List<String>) {
    val totalCapacity: BigInteger get() = inputs.sumOf(PaymentInputCell::capacity)

    fun encode() = JSONObject().put("maximum", maximum)
        .put("selection", when (mode) {
            CellSelectionMode.EXACT -> "exact"
            CellSelectionMode.EXCLUDE -> "exclude"
            null -> "automatic"
        })
        .put("inputs", inputs.map { JSONObject().put("capacity", it.capacity.toString()).put("typed", it.typed) }.asJson())
        .put("excluded", JSONArray(excluded))

    companion object {
        private val packedOutpoint = Regex("0x[0-9a-f]{72}")

        fun read(value: JSONObject, inputCount: Int): PaymentFundingDetails {
            val mode = when (value.getString("selection")) {
                "exact" -> CellSelectionMode.EXACT
                "exclude" -> CellSelectionMode.EXCLUDE
                "automatic" -> null
                else -> error("Unknown payment Cell selection")
            }
            val cells = value.getJSONArray("inputs").objects().map { row ->
                PaymentInputCell(row.getString("capacity").toBigInteger(), row.getBoolean("typed"))
            }
            require(cells.size == inputCount && cells.all { it.capacity.signum() > 0 }) { "Payment input capacity is unavailable" }
            val exclusions = value.getJSONArray("excluded")
            val excluded = List(exclusions.length(), exclusions::getString)
            require(excluded.isNotEmpty() == (mode == CellSelectionMode.EXCLUDE) &&
                excluded.size <= 64 && excluded.all(packedOutpoint::matches)) { "Payment exclusions differ from the selection" }
            return PaymentFundingDetails(mode, value.getBoolean("maximum"), cells, excluded)
        }
    }
}

internal data class PaymentFunding(val change: String, val inputOutpoints: List<String>, val details: PaymentFundingDetails? = null) {
    fun encode() = JSONObject().put("change", change).put("inputs", JSONArray(inputOutpoints)).put("details", details?.encode())

    companion object {
        fun read(transaction: JSONObject): PaymentFunding {
            val outpoints = transaction.getJSONArray("inputs").objects().map { point ->
                "${point.getString("tx_hash")}:${hexLong(point.getString("index"))}"
            }
            val change = transaction.getString("change")
            val details = transaction.optJSONObject("funding_details")?.let { PaymentFundingDetails.read(it, outpoints.size) }
            if (details != null) {
                val outputs = transaction.getString("amount").toBigInteger() + change.toBigInteger()
                require(details.totalCapacity == outputs + transaction.getString("fee").toBigInteger()) { "Payment input and output capacity differ" }
            }
            return PaymentFunding(change, outpoints, details)
        }

        fun decode(value: JSONObject): PaymentFunding {
            val inputs = value.getJSONArray("inputs")
            return PaymentFunding(value.getString("change"), (0 until inputs.length()).map(inputs::getString),
                value.optJSONObject("details")?.let { PaymentFundingDetails.read(it, inputs.length()) })
        }
    }
}

internal data class PaymentAccounting(
    val fee: BigInteger,
    val capacityDebit: BigInteger,
    val assetDebits: List<ReviewedAssetDebit>,
    val assets: Map<Pair<PaymentAssetKind, String>, PaymentAssetOption>,
    val returnsToSigner: Set<String>,
    val funding: PaymentFunding? = null,
) {
    fun encode(): JSONObject {
        val debits = assetDebits.associateBy { it.asset.kind to it.asset.id }
        return JSONObject().put("fee", fee.toString()).put("capacity_debit", capacityDebit.toString())
            .put("returns_to_signer", JSONArray(returnsToSigner.toList()))
            .put("funding", funding?.encode())
            .put("assets", assets.map { (key, asset) ->
                val debit = debits[key]
                JSONObject().put("kind", asset.kind.name).put("id", asset.id).put("label", asset.label)
                    .put("type_hash", asset.typeHash).put("original_type_hash", asset.originalTypeHash)
                    .put("decimals", asset.decimals).put("name", asset.name).put("available", asset.available)
                    .put("debit", debit?.units?.toString()).put("debit_decimals", debit?.decimals)
            }.asJson())
    }

    companion object {
        fun decode(value: JSONObject): PaymentAccounting {
            val assets = linkedMapOf<Pair<PaymentAssetKind, String>, PaymentAssetOption>()
            val debits = mutableListOf<ReviewedAssetDebit>()
            for (row in value.getJSONArray("assets").objects()) {
                val asset = PaymentAssetOption(PaymentAssetKind.valueOf(row.getString("kind")), row.getString("id"),
                    row.getString("label"), row.optString("available").ifEmpty { null }, row.getString("type_hash"),
                    row.getString("original_type_hash"), row.optLongOrNull("decimals")?.toInt(), row.getString("name"))
                assets[asset.kind to asset.id] = asset
                if (row.has("debit")) debits.add(ReviewedAssetDebit(asset, row.getString("debit").toBigInteger(), row.getInt("debit_decimals")))
            }
            val returns = value.getJSONArray("returns_to_signer")
            return PaymentAccounting(value.getString("fee").toBigInteger(), value.getString("capacity_debit").toBigInteger(),
                debits, assets, (0 until returns.length()).map(returns::getString).toSet(),
                value.optJSONObject("funding")?.let(PaymentFunding::decode))
        }

        fun read(review: JSONObject, recipient: String, signerAddress: String, assets: List<PaymentAssetOption>,
            normalize: (String) -> String): PaymentAccounting {
            val fee = review.getString("fee").toBigInteger()
            var debit = fee
            val catalog = assets.associateBy { it.kind to it.id }
            val used = linkedMapOf<Pair<PaymentAssetKind, String>, PaymentAssetOption>()
            val assetDebits = linkedMapOf<Pair<PaymentAssetKind, String>, ReviewedAssetDebit>()
            val returns = mutableSetOf<String>()

            fun output(address: String, capacity: String, lines: List<JSONObject>) {
                val external = normalize(address) != signerAddress
                if (external) debit += capacity.toBigInteger()
                else returns.add(address)
                for (line in lines) {
                    val key = line.paymentAssetKey() ?: continue
                    val asset = checkNotNull(catalog[key]) { "Reviewed asset is unavailable" }
                    used[key] = asset
                    if (external) {
                        val units = if (asset.kind.quantity) line.getString("amount").toBigInteger() else BigInteger.ONE
                        val total = (assetDebits[key]?.units ?: BigInteger.ZERO) + units
                        assetDebits[key] = ReviewedAssetDebit(asset, total, line.optInt("decimals"))
                    }
                }
            }

            val batch = review.optJSONObject("batch")
            if (batch == null) {
                val token = review.optJSONObject("token")?.let { JSONObject(it.toString()).put("kind", "token") }
                output(recipient, review.getString("amount"), listOfNotNull(token))
            } else {
                for (row in batch.getJSONArray("recipients").objects()) {
                    output(row.getString("recipient"), row.getString("capacity"), row.getJSONArray("outputs").objects())
                }
            }
            return PaymentAccounting(fee, debit, assetDebits.values.toList(), used.toMap(), returns.toSet(), PaymentFunding.read(review))
        }
    }
}
