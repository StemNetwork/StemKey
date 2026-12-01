package org.stem.wallet

import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Locale

internal fun canonicalRequestAmount(input: String, locale: Locale): String =
    normalizeDecimalText(input, locale) ?: error("Enter an amount with up to 8 decimal places")

internal data class PaymentLinkInput(val value: String, val problem: String? = null)

internal class PaymentRequestNetworkMismatch(chain: RecipientChain) :
    IllegalArgumentException("This request belongs to a different ${chain.label} network")

internal class PaymentRequestNetworkRequired : IllegalStateException("Connect the request's network before continuing")

internal class PaymentRequestLookupUnavailable(cause: Exception) : IllegalStateException("Couldn't check this payment request", cause)

internal data class RequestedPaymentToken(val typeHash: String, val units: BigInteger, val option: PaymentAssetOption? = null) {
    val amount get() = decimalUnits(units.toString(), checkNotNull(option?.decimals))
    fun matches(kind: PaymentAssetKind, id: String) = option?.kind == kind && option.id == id
    fun draft() = checkNotNull(option).let { PaymentDraftAsset(it.kind, it.id, DecimalInput(amount)) }
}

@ConsistentCopyVisibility
internal data class PaymentRequest private constructor(
    val chain: RecipientChain,
    val genesis: String,
    val recipient: String,
    private val capacity: ULong?,
    val token: RequestedPaymentToken? = null,
) {
    val shannons: ULong get() = checkNotNull(capacity)
    val amount: String get() = token?.amount ?: decimalUnits(shannons.toString(), 8)

    fun link(): String {
        val destination = "${chain.profileKey}&genesis=$genesis&recipient=$recipient"
        return if (token == null) "$PREFIX$destination&shannons=$shannons"
            else "$TOKEN_PREFIX$destination&type=${token.typeHash}&units=${token.units}"
    }

    fun bindToken(option: PaymentAssetOption): PaymentRequest {
        val requested = checkNotNull(token)
        val supported = option.kind == PaymentAssetKind.TOKEN ||
            option.kind == PaymentAssetKind.CAPPED && chain == RecipientChain.STEM
        require(supported && option.typeHash == requested.typeHash && option.decimals?.let { it in 0..38 } == true) {
            "This payment request uses an unavailable token Type"
        }
        return copy(token = requested.copy(option = option))
    }

    fun requireProfile(profile: JSONObject) {
        if (genesis != genesisFor(profile, chain)) throw PaymentRequestNetworkMismatch(chain)
    }

    fun newDraft(): PaymentDraft {
        val draft = PaymentDraft()
        return (if (token?.option?.kind == PaymentAssetKind.CAPPED) draft.copy(fee = DecimalInput("0.01")) else draft).withRequest(this)
    }

    companion object {
        const val SCHEME = "stemwallet"
        const val MAX_INPUT = 1300
        private const val PREFIX = "$SCHEME://pay/v1?chain="
        private const val TOKEN_PREFIX = "$SCHEME://pay/v2?chain="
        private val genesisFormat = Regex("0x[0-9a-f]{64}")
        private val recipientFormat = Regex("[a-z0-9]{1,1024}")
        private val amountFormat = Regex("[0-9]{1,20}(?:\\.[0-9]{0,8})?")
        private val linkFormat = Regex("${Regex.escape(PREFIX)}(ckb|stem)&genesis=(0x[0-9a-f]{64})&recipient=([a-z0-9]{1,1024})&shannons=([1-9][0-9]{0,19})")
        private val tokenFormat = Regex("${Regex.escape(TOKEN_PREFIX)}(ckb|stem)&genesis=(0x[0-9a-f]{64})&recipient=([a-z0-9]{1,1024})&type=(0x[0-9a-f]{64})&units=([1-9][0-9]{0,38})")

        fun looksLike(value: String) = value.trimStart().startsWith("$SCHEME:", ignoreCase = true)

        fun create(profile: JSONObject, chain: RecipientChain, address: String, amount: String): PaymentRequest {
            require(recipientFormat.matches(address)) { "This address cannot be used in a request" }
            val value = amount.trim()
            require(amountFormat.matches(value)) { "Enter an amount with up to 8 decimal places" }
            val exact = BigDecimal(value).movePointRight(8).toBigIntegerExact().toString().toULongOrNull()
                ?: error("Amount is out of range")
            require(exact > 0uL) { "Enter an amount greater than zero" }
            return PaymentRequest(chain, genesisFor(profile, chain), address, exact)
        }

        fun read(value: String): PaymentRequest {
            require(value.length <= MAX_INPUT) { "This payment request is too long" }
            val link = value.trim()
            if (link.startsWith(TOKEN_PREFIX)) {
                val match = tokenFormat.matchEntire(link) ?: error("Invalid payment request link")
                val (chain, genesis, address, type, raw) = match.destructured
                val units = raw.toBigInteger()
                require(units.bitLength() <= 128) { "Amount is out of range" }
                return PaymentRequest(if (chain == "ckb") RecipientChain.CKB else RecipientChain.STEM, genesis, address,
                    null, RequestedPaymentToken(type, units))
            }
            val match = linkFormat.matchEntire(link) ?: error("Invalid payment request link")
            val (_, chain, genesis, address, raw) = match.groupValues
            val amount = raw.toULongOrNull() ?: error("Amount is out of range")
            return PaymentRequest(if (chain == "ckb") RecipientChain.CKB else RecipientChain.STEM, genesis, address, amount)
        }

        fun createToken(profile: JSONObject, chain: RecipientChain, address: String, amount: String,
            option: PaymentAssetOption): PaymentRequest {
            require(recipientFormat.matches(address)) { "This address cannot be used in a request" }
            val decimals = checkNotNull(option.decimals)
            val canonical = DecimalInput(amount).token(decimals)
            val value = canonical.canonical ?: error(when (canonical.problem) {
                DecimalProblem.PRECISION -> "Enter at most $decimals decimal places."
                DecimalProblem.RANGE -> "Amount is out of range"
                DecimalProblem.POSITIVE -> "Enter an amount greater than zero"
                else -> "Invalid token amount"
            })
            val units = value.toBigDecimal().movePointRight(decimals).toBigIntegerExact()
            require(genesisFormat.matches(option.typeHash)) { "This payment request uses an unavailable token Type" }
            return PaymentRequest(chain, genesisFor(profile, chain), address, null, RequestedPaymentToken(option.typeHash, units))
                .bindToken(option)
        }

        private fun genesisFor(profile: JSONObject, chain: RecipientChain): String =
            profile.optJSONObject(chain.profileKey)?.optString("genesis").orEmpty().lowercase().also {
                if (!genesisFormat.matches(it)) throw PaymentRequestNetworkRequired()
            }
    }
}
