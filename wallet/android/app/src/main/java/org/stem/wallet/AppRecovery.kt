package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject

internal const val MAX_APP_JOURNAL_BYTES = 8 * MAX_APP_MESSAGE_BYTES
private val recoverableId = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

private fun recoveryScope(scope: String): Pair<String, String> {
    val ckb = scope.substringBefore('/')
    val stem = scope.substringAfter('/', "")
    require(parseActivityId(ckb) == ckb && parseActivityId(stem) == stem) { "Invalid app history network" }
    return ckb to stem
}

internal data class SavedWebsiteResult(val id: String, val scope: String, val origin: String, val account: Int,
    val kind: AppRequestKind, val title: String, val result: String) {
    fun encode() = JSONObject().put("id", id).put("scope", scope).put("origin", origin).put("account", account)
        .put("kind", kind.wire).put("title", title).put("result", JSONObject(result))

    companion object {
        fun read(value: JSONObject): SavedWebsiteResult = with(value) {
            appFields(setOf("id", "scope", "origin", "account", "kind", "title", "result"))
            val id = getString("id")
            val scope = getString("scope")
            val origin = appString("origin", 301)
            val account = getInt("account")
            val kind = AppRequestKind.read(getString("kind"))
            val title = appString("title", 256)
            val result = getJSONObject("result")
            val (ckb, stem) = recoveryScope(scope)
            require(recoverableId.matches(id) && account >= 0 && AppSite.read(origin).origin == origin && title.isNotBlank() &&
                title.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) { "Invalid saved website result" }
            when (kind) {
                AppRequestKind.MESSAGE -> {
                    val claims = MessageClaims.read(result.getJSONObject("claims"))
                    require(result.opt("format") == MESSAGE_PROOF_FORMAT && claims.origin == origin &&
                        claims.genesis == if (claims.chain == RecipientChain.CKB) ckb else stem) { "Invalid saved website proof" }
                    result.appString("signature", 132)
                }
                else -> {
                    val chain = RecipientChain.entries.single { it.profileKey == result.getString("chain") }
                    val tx = result.getString("txId")
                    val genesis = if (chain == RecipientChain.CKB) ckb else stem
                    require(parseActivityId(tx) == tx && (!result.has("genesis") || result.opt("genesis") == genesis)) {
                        "Invalid saved website transaction"
                    }
                    if (kind == AppRequestKind.SPACE_APPROVAL) result.getJSONObject("proposal")
                    else if (chain == RecipientChain.CKB) result.getJSONObject("transaction")
                    else result.appString("transaction", MAX_APP_JOURNAL_BYTES)
                    if (kind == AppRequestKind.GOVERNANCE) result.appVotingCollectibleTypes()
                }
            }
            SavedWebsiteResult(id, scope, origin, account, kind, title, result.toString())
        }
    }
}

internal data class AppRecovery(val contracts: List<ExternalContract> = emptyList(), val websiteResults: List<SavedWebsiteResult> = emptyList()) {
    val isEmpty get() = contracts.isEmpty() && websiteResults.isEmpty()
    fun restore() = AppBook(contracts = contracts, savedResults = websiteResults)
    fun encode() = JSONObject().put("contracts", contracts.map(ExternalContract::encode).asJson())
        .put("website_results", websiteResults.map(SavedWebsiteResult::encode).asJson())

    companion object {
        fun snapshot(book: AppBook): AppRecovery {
            val grants = book.grants.associateBy(AppGrant::id)
            val signed = book.requests.mapNotNull { request ->
                val grant = grants[request.grant] ?: return@mapNotNull null
                val result = request.signed ?: return@mapNotNull null
                SavedWebsiteResult(request.id, grant.scope, grant.origin, grant.account, request.kind, request.title, result)
            }
            return AppRecovery(book.contracts, (signed + book.savedResults).distinctBy(SavedWebsiteResult::id))
        }

        fun read(value: JSONObject, indexes: Set<Int>): AppRecovery {
            value.appFields(setOf("contracts", "website_results"))
            val records = value.getJSONArray("contracts")
            require(records.length() <= MAX_EXTERNAL_CONTRACTS) { "Too many saved contract requests" }
            val contracts = records.objects().map { row ->
                val contract = ExternalContract.read(row)
                val (ckb, stem) = recoveryScope(contract.scope)
                val genesis = if (contract.chain == RecipientChain.CKB) ckb else stem
                val request = JSONObject(contract.content)
                validateAppContract(request, genesis)
                require(recoverableId.matches(contract.id) && contract.title == contractAppTitle(request) &&
                    request.getString("chain") == contract.chain.profileKey && contract.expires > 0 &&
                    (!request.has("expiresAt") || request.getLong("expiresAt") == contract.expires) &&
                    (contract.signer == null || contract.signer.matches(Regex("[a-z0-9]{1,1024}"))) &&
                    (contract.account == null || contract.result != null && contract.account in indexes)) {
                    "Invalid saved contract request"
                }
                contract
            }
            val website = value.getJSONArray("website_results").objects().map(SavedWebsiteResult::read)
            require(contracts.distinctBy(ExternalContract::id).size == contracts.size &&
                website.distinctBy(SavedWebsiteResult::id).size == website.size && website.all { it.account in indexes }) {
                "Invalid saved app history"
            }
            val history = AppRecovery(contracts, website)
            require(history.restore().encode().toString().toByteArray(Charsets.UTF_8).size <= MAX_APP_JOURNAL_BYTES) {
                "Saved app history is too large"
            }
            return history
        }
    }
}
