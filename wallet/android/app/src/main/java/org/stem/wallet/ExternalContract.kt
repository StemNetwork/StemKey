package org.stem.wallet

import java.security.MessageDigest
import java.time.Instant
import androidx.annotation.StringRes
import org.json.JSONObject

internal const val EXTERNAL_CONTRACT_FORMAT = "stem-wallet-contract-request-v1"
internal const val MAX_EXTERNAL_CONTRACTS = 16

internal object ContractRequestLink {
    private const val DOCUMENT_LIMIT = 32_768
    private const val PREFIX = "stemwallet://contract/v1?data="
    const val MAX_LENGTH = PREFIX.length + (DOCUMENT_LIMIT * 4 + 2) / 3

    fun looksLike(value: String) = value.startsWith("stemwallet://contract/", ignoreCase = true)

    fun document(value: String) = requestLinkDocument(value, "contract", DOCUMENT_LIMIT)
}

internal enum class ContractRequestSource(@StringRes val res: Int) {
    LINK(R.string.contract_source_link),
    FILE(R.string.contract_source_file),
    PAIRED(R.string.contract_source_paired),
    TRANSFER(R.string.contract_source_transfer),
}

internal data class ExternalContractDocument(val request: JSONObject, val signer: String?) {
    fun encode() = JSONObject().put("format", EXTERNAL_CONTRACT_FORMAT).put("request", request).apply {
        signer?.let { put("signer", it) }
    }

    companion object {
        fun read(text: String): ExternalContractDocument {
            require(text.length <= MAX_APP_MESSAGE_BYTES && text.toByteArray().size <= MAX_APP_MESSAGE_BYTES) {
                "The contract request exceeds 512 KiB"
            }
            val packet = JSONObject(text)
            packet.appFields(setOf("format", "request"), setOf("signer"))
            require(packet.opt("format") == EXTERNAL_CONTRACT_FORMAT) { "Unknown contract request file format" }
            val signer = if (packet.has("signer")) packet.appString("signer", 1024) else null
            return ExternalContractDocument(packet.getJSONObject("request"), signer)
        }
    }
}

internal data class ExternalContract(
    val id: String,
    val scope: String,
    val source: ContractRequestSource,
    val chain: RecipientChain,
    val title: String,
    val expires: Long,
    val content: String,
    val signer: String?,
    val result: String? = null,
    val account: Int? = null,
) {
    fun expired(now: Long = Instant.now().epochSecond) = now >= expires

    fun envelope() = PeerContractEnvelope(ExternalContractDocument(JSONObject(content), signer), expires, result?.let(::JSONObject))

    fun transferSubject(): String {
        val signed = result ?: return "$id/request"
        val digest = MessageDigest.getInstance("SHA-256").digest(signed.toByteArray(Charsets.UTF_8))
        return "$id/${DeviceTransfer.encodeFrame(digest)}"
    }

    fun state(now: Long) = when {
        result != null -> "signed"
        expired(now) -> "expired"
        else -> "pending"
    }

    fun encode() = JSONObject().put("id", id).put("scope", scope).put("source", source.name).put("chain", chain.profileKey)
        .put("title", title).put("expires", expires).put("request", JSONObject(content)).apply {
            signer?.let { put("signer", it) }
            result?.let { put("result", JSONObject(it)) }
            account?.let { put("account", it) }
        }

    companion object {
        fun read(value: JSONObject): ExternalContract = with(value) {
            ExternalContract(getString("id"), getString("scope"), ContractRequestSource.valueOf(getString("source")),
                RecipientChain.entries.single { it.profileKey == getString("chain") }, getString("title"), getLong("expires"),
                getJSONObject("request").toString(), if (has("signer")) getString("signer") else null,
                optJSONObject("result")?.toString(), if (has("account")) getInt("account") else null)
        }
    }
}

internal data class ExternalContractReview(val id: String, val account: Int, val summary: JSONObject)

internal data class ExternalContractMerge(val id: String, val previous: String?, val preview: JSONObject)

internal data class TransferredContractReview(val entry: ExternalContract, val existing: ExternalContract?,
    val signatures: JSONObject?, val receipt: TransferReceipt)
