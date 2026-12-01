package org.stem.wallet

import java.security.MessageDigest
import org.json.JSONObject

internal const val APP_FUNDING_PROTOCOL = "stem-wallet-funding/1"
internal const val APP_FUNDING_METHOD = "getFundingCells"
internal const val APP_FUNDING_PAGE_SIZE = 32

internal class AppFundingQuery private constructor(
    val chain: RecipientChain, private val genesis: String, private val after: String?, private val scope: String?,
) {
    fun page(grant: AppGrant, address: String, height: Long, rows: List<JSONObject>): JSONObject {
        val ordered = rows.map { it.getJSONObject("out_point").outPointBytes() to it }.sortedBy { it.first }
        check(ordered.zipWithNext().none { (first, second) -> first.first == second.first }) { "Duplicate funding Cell" }
        val snapshot = MessageDigest.getInstance("SHA-256")
        snapshot.update("${grant.id}/${chain.profileKey}/$genesis/$address\n".toByteArray())
        ordered.forEach { (_, row) ->
            snapshot.update(row.toString().toByteArray())
            snapshot.update(10.toByte())
        }
        val root = snapshot.digest().joinToString("") { "%02x".format(it) }
        val start = if (after == null) 0 else {
            val index = ordered.binarySearchBy(after) { it.first }
            check(scope == root && index >= 0) { "Funding Cells changed. Read the first page again." }
            index + 1
        }
        val end = minOf(start + APP_FUNDING_PAGE_SIZE, ordered.size)
        val next = if (end < ordered.size) JSONObject().put("after", ordered[end - 1].first).put("scope", root) else JSONObject.NULL
        return JSONObject().put("protocol", APP_FUNDING_PROTOCOL).put("chain", chain.profileKey).put("genesis", genesis)
            .put("address", address).put("height", height)
            .put("cells", ordered.subList(start, end).map { it.second }.asJson()).put("next", next)
    }

    companion object {
        private val pointFormat = Regex("0x[0-9a-f]{72}")
        private val scopeFormat = Regex("[0-9a-f]{64}")

        fun read(params: JSONObject, profile: JSONObject): AppFundingQuery {
            params.appFields(setOf("chain", "genesis"), setOf("cursor"))
            val chain = RecipientChain.entries.firstOrNull { it.profileKey == params.appString("chain", 4) }
                ?: error("Unknown funding network")
            val genesis = profile.getJSONObject(chain.profileKey).getString("genesis")
            require(params.opt("genesis") == genesis) { "Funding request uses a different network" }
            if (!params.has("cursor")) return AppFundingQuery(chain, genesis, null, null)
            val cursor = params.getJSONObject("cursor")
            cursor.appFields(setOf("after", "scope"))
            val after = cursor.appString("after", 74)
            val scope = cursor.appString("scope", 64)
            require(pointFormat.matches(after) && scopeFormat.matches(scope)) { "Invalid funding cursor" }
            return AppFundingQuery(chain, genesis, after, scope)
        }
    }
}
