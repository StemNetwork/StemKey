package org.stem.wallet

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.net.URI
import java.util.Locale

private val Hash = Regex("0x[0-9a-fA-F]{64}")
private val AddressPayload = Regex("[023456789acdefghjklmnpqrstuvwxyz]{7,1016}")
private val BasePath = Regex("(?:/[A-Za-z0-9_.~-]+)*/?")
private const val MainnetGenesis = "0x92b197aa1fba0f63633922c61c92375c9c074a93e85963554f5499fe1450d0e5"
private const val TestnetGenesis = "0x10639e0895502b5688a6be8cf69460d76541bfa4821629d86d62ba0aae3f9606"

internal fun explorerBase(input: String): URI? {
    val value = input.trim()
    if (value.isEmpty()) return null
    require(value.length <= 2048)
    val uri = URI.create(value)
    val path = uri.rawPath.orEmpty()
    require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() &&
        uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
        (uri.port == -1 || uri.port in 1..65535) &&
        BasePath.matches(path) && path.split('/').none { it == "." || it == ".." })
    return URI("https", null, uri.host, uri.port, path.trimEnd('/'), null, null)
}

internal fun defaultCkbExplorer(genesis: String?, hrp: String?): URI? = when {
    hrp == "ckb" && MainnetGenesis.equals(genesis, ignoreCase = true) -> URI.create("https://explorer.nervos.org")
    hrp == "ckt" && TestnetGenesis.equals(genesis, ignoreCase = true) -> URI.create("https://testnet.explorer.nervos.org")
    else -> null
}

internal data class WalletExplorers(val ckb: URI?, val stem: URI?, val ckbHrp: String?) {
    fun address(chain: RecipientChain, address: String): URI? {
        val hrp = if (chain == RecipientChain.CKB) ckbHrp else "stem"
        if (hrp == null) return null
        val prefix = "${hrp}1"
        val normalized = address.lowercase(Locale.ROOT)
        if (address != normalized && address != address.uppercase(Locale.ROOT)) return null
        if (!normalized.startsWith(prefix) || !AddressPayload.matches(normalized.removePrefix(prefix))) return null
        return when (chain) {
            RecipientChain.CKB -> ckb?.append("address", normalized)
            RecipientChain.STEM -> stem?.append("addresses", normalized)
        }
    }

    fun transaction(chain: RecipientChain, id: String): URI? {
        if (!Hash.matches(id)) return null
        val hash = id.lowercase(Locale.ROOT)
        return when (chain) {
            RecipientChain.CKB -> ckb?.append("transaction", hash)
            RecipientChain.STEM -> stem?.append("transactions", hash)
        }
    }

    fun receipt(receipt: Receipt): URI? {
        val chain = if (receipt.action.ckbSource) RecipientChain.CKB else RecipientChain.STEM
        val observed = if (chain == RecipientChain.CKB) receipt.ckbConfirmed else receipt.certified != null
        if (!(receipt.submitted || receipt.accepted || observed)) return null
        return transaction(chain, receipt.id)
    }

    fun asset(chain: RecipientChain, id: String): URI? {
        if (!Hash.matches(id)) return null
        val hash = id.lowercase(Locale.ROOT)
        return when (chain) {
            RecipientChain.CKB -> ckb?.append("xudt", hash)
            RecipientChain.STEM -> stem?.append("assets", hash)
        }
    }

}

private fun URI.append(vararg segments: String): URI =
    URI(scheme, null, host, port, path + "/" + segments.joinToString("/"), null, null)

internal class ExplorerPreferences(context: Context) {
    private val store = context.getSharedPreferences("wallet_explorers", Context.MODE_PRIVATE)
    private var overrides by mutableStateOf(store.all.mapNotNull { (key, value) ->
        (value as? String)?.let { key to it }
    }.toMap())

    fun forProfile(profile: JSONObject?): WalletExplorers {
        val ckb = profile?.optJSONObject("ckb")
        val hrp = ckb?.optString("hrp")?.takeIf { it == "ckb" || it == "ckt" }
        val default = defaultCkbExplorer(ckb?.optString("genesis"), hrp)
        return WalletExplorers(endpoint(profile, RecipientChain.CKB, default),
            endpoint(profile, RecipientChain.STEM), hrp)
    }

    fun save(profile: JSONObject, ckb: URI?, stem: URI?) {
        val ckbKey = checkNotNull(key(profile, RecipientChain.CKB))
        val stemKey = checkNotNull(key(profile, RecipientChain.STEM))
        val values = mapOf(ckbKey to ckb?.toASCIIString().orEmpty(), stemKey to stem?.toASCIIString().orEmpty())
        val editor = store.edit()
        values.forEach { (key, value) -> editor.putString(key, value) }
        editor.apply()
        overrides = overrides + values
    }

    private fun endpoint(profile: JSONObject?, chain: RecipientChain, default: URI? = null): URI? {
        val key = key(profile, chain) ?: return null
        val override = overrides[key] ?: return default
        return runCatching { explorerBase(override) }.getOrNull()
    }

    private fun key(profile: JSONObject?, chain: RecipientChain): String? =
        profile?.optJSONObject(chain.profileKey)?.optString("genesis")?.takeIf(Hash::matches)
            ?.let { "${chain.profileKey}:${it.lowercase(Locale.ROOT)}" }
}
