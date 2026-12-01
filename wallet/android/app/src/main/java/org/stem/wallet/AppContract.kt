package org.stem.wallet

import org.json.JSONObject

internal const val APP_CONTRACT_PROTOCOL = "stem-wallet-contract/1"
internal const val APP_CONTRACT_LIMIT = 240 * 1024

internal fun contractAppTitle(request: JSONObject): String = request.optString("title").ifBlank { "Contract transaction" }

internal fun validatedContractChain(request: JSONObject, profile: JSONObject): RecipientChain {
    val chain = RecipientChain.entries.firstOrNull { it.profileKey == request.appString("chain", 4) }
        ?: error("Unknown contract network")
    validateAppContract(request, profile.getJSONObject(chain.profileKey).getString("genesis"))
    if (chain == RecipientChain.CKB) NativeWallet.json("contract_ckb_references", request.getJSONObject("transaction"))
    return chain
}

internal fun validateAppContract(request: JSONObject, genesis: String) {
    request.appFields(setOf("chain", "genesis", "transaction"), setOf("title", "expiresAt", "headers"))
    val chain = request.appString("chain", 4)
    require(chain in setOf("stem", "ckb") && request.appString("genesis", 66) == genesis) {
        "Use this wallet’s network for the contract transaction"
    }
    if (chain == "stem") {
        val wire = request.appString("transaction", APP_CONTRACT_LIMIT * 2 + 2)
        require(wire.startsWith("0x") && wire.length > 2 && wire.length % 2 == 0 &&
            wire.substring(2).all { it in '0'..'9' || it in 'a'..'f' }) { "Use canonical Stem transaction hex" }
    } else {
        require(!request.has("headers")) { "Include CKB Header Deps in the transaction itself" }
        request.getJSONObject("transaction").appFields(setOf("version", "cell_deps", "header_deps", "inputs",
            "outputs", "outputs_data", "witnesses"))
    }
    if (request.has("title")) {
        val title = request.appString("title", 96)
        require(title.isNotBlank() && title == title.trim() &&
            title.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) { "Invalid request title" }
    }
    if (request.has("headers")) {
        val headers = request.getJSONArray("headers")
        require(headers.length() <= 8) { "Too many Header Deps" }
        val hashes = mutableSetOf<String>()
        val hashFormat = Regex("0x[0-9a-f]{64}")
        headers.objects().forEach {
            it.appFields(setOf("hash", "height"))
            val hash = it.appString("hash", 66)
            val height = it.get("height")
            require(hashFormat.matches(hash) && hashes.add(hash) &&
                (height is Int || height is Long) && (height as Number).toLong() > 0) { "Invalid Header Dep locator" }
        }
    }
}
