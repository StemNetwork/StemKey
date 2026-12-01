package org.stem.wallet

import org.json.JSONObject
import org.json.JSONArray

internal const val APP_GOVERNANCE_PROTOCOL = "stem-wallet-community-action/1"
internal const val APP_GOVERNANCE_STALE = "The community state changed. Ask the website for a new request."
internal const val GOVERNANCE_STALE_REVIEW = "The community state changed since review"
internal const val GOVERNANCE_COLLECTIBLES_RULE = "This action does not use collectible voting rules"
internal const val GOVERNANCE_COLLECTIBLES_INELIGIBLE = "A requested collectible is not eligible for this ballot"

internal fun JSONObject.appVotingCollectibleTypes(): JSONArray? = if (has("collectibleTypes"))
    governanceTypeHashes("collectibleTypes", MAX_VOTING_COLLECTIBLES) else null

private fun JSONObject.governanceTypeHashes(name: String, limit: Int): JSONArray {
    val hashes = optJSONArray(name)
    require(hashes != null && hashes.length() in 1..limit) { "Choose 1–$limit collectible Types" }
    val types = List(hashes.length()) { hashes.opt(it) as? String }
    require(types.distinct().size == types.size && types.all { it != null && parseActivityId(it) == it }) { "Invalid collectible Types" }
    return JSONArray(types)
}

internal fun AppRequest.governanceOperation(): GovernanceOperation? = if (kind == AppRequestKind.GOVERNANCE)
    GovernanceOperation.read(JSONObject(content).getString("operation")) else null

@ConsistentCopyVisibility
internal data class AppGovernanceAction private constructor(
    val operation: GovernanceOperation,
    val community: String,
    val genesis: String,
    val statePoint: String,
    val fee: String,
    val proposal: Long?,
    private val details: String,
) {
    val payload get() = JSONObject(details)
    val title get() = payload.optString("title").ifBlank { operation.label }

    fun form(entry: GovernanceCommunity, view: GovernanceSnapshot): JSONObject {
        require(entry.id == community && entry.reference.getString("genesis") == genesis &&
            view.community.id == community && view.state.getJSONObject("state_point").outPointBytes() == statePoint) {
            APP_GOVERNANCE_STALE
        }
        val form = payload.put("operation", operation.wire).put("fee", fee)
            .put("proposal", proposal).put("community", entry.reference).put("expected_state", statePoint)
        val row = proposal?.let { number ->
            view.proposals.firstOrNull { it.id == number } ?: error("The proposal is unavailable")
        }
        val power = (row?.rules ?: view.charter.getJSONObject("rules")).getJSONObject("power")
        form.optJSONArray("stake_types")?.let { types ->
            require(power.getString("kind") == "collectibles") { GOVERNANCE_COLLECTIBLES_RULE }
            val eligible = power.getJSONArray("type_hashes").let { hashes ->
                List(hashes.length(), hashes::getString).toSet()
            }
            val requested = List(types.length(), types::getString).toSet()
            require(eligible.containsAll(requested)) { GOVERNANCE_COLLECTIBLES_INELIGIBLE }
            val labels = JSONObject()
            view.walletAssets.forEach { asset ->
                if (asset.unique && asset.type in requested) labels.put(checkNotNull(asset.type), asset.label)
            }
            form.put("voting_collectible_labels", labels)
        }
        val voteAsset = when (power.getString("kind")) {
            "capacity" -> GovernanceAsset.capacity()
            "collectibles" -> GovernanceAsset(null, "collectibles", 0, true, "0")
            else -> (view.walletAssets + view.treasury).firstOrNull { it.type == power.getString("type_hash") }
        }
        if (voteAsset != null) form.put("asset_label", voteAsset.label).put("asset_decimals", voteAsset.decimals)
        val decision = form.optJSONObject("decision") ?: row?.decision
        val payment = decision?.optJSONObject("asset")
        if (payment != null) {
            val asset = if (payment.getString("kind") == "capacity") GovernanceAsset.capacity()
                else (view.treasury + view.walletAssets).firstOrNull { it.type == payment.getString("type_hash") }
            if (asset != null) form.put("payout_label", asset.label).put("payout_decimals", asset.decimals)
        }
        val charterAsset = decision?.optJSONObject("charter")?.getJSONObject("rules")?.getJSONObject("power")
        if (charterAsset?.optString("kind") == "token") {
            val hash = charterAsset.getString("type_hash")
            (view.walletAssets + view.treasury).firstOrNull { it.type == hash }?.let { asset ->
                form.put("charter_asset", JSONObject().put("id", hash).put("kind", "token").put("label", asset.label)
                    .put("decimals", asset.decimals).put("amount", "0"))
            }
        }
        return form
    }

    companion object {
        private val hash = Regex("0x[0-9a-f]{64}")
        private val point = Regex("0x[0-9a-f]{72}")
        private val units = Regex("[1-9][0-9]*")
        private val common = setOf("communityId", "genesis", "statePoint", "operation")

        fun read(value: JSONObject): AppGovernanceAction {
            val operation = GovernanceOperation.read(value.appString("operation", 16))
            val usesStake = operation == GovernanceOperation.PROPOSE || operation == GovernanceOperation.VOTE
            val required = when (operation) {
                GovernanceOperation.PROPOSE -> setOf("title", "decision")
                GovernanceOperation.VOTE -> setOf("proposal", "choice")
                GovernanceOperation.RELEASE, GovernanceOperation.EXECUTE, GovernanceOperation.ARCHIVE -> setOf("proposal")
                GovernanceOperation.CREATE -> error("Create communities in Spaces")
            }
            val optional = setOf("fee", "expiresAt") +
                (if (usesStake) setOf("weight", "collectibleTypes") else emptySet()) +
                (if (operation == GovernanceOperation.PROPOSE) setOf("details") else emptySet())
            value.appFields(common + required, optional)
            val community = value.appHash("communityId")
            val genesis = value.appHash("genesis")
            val statePoint = value.appString("statePoint", 74).also { require(point.matches(it)) { "Invalid community state OutPoint" } }
            val fee = if (value.has("fee")) value.appString("fee", 30) else "0.01"
            require(governanceUnits(fee, 8).toBigInteger().let { it.signum() > 0 && it.bitLength() <= 64 }) { "Invalid network fee" }
            val proposal = if (operation == GovernanceOperation.PROPOSE) null else value.integer("proposal", 1L..Long.MAX_VALUE)
            val body = JSONObject()
            if (usesStake) {
                val types = value.appVotingCollectibleTypes()
                val weight = if (value.has("weight")) value.quantity("weight") else types?.length()?.toString()
                require(weight != null) { "Specify a voting weight or collectible Types" }
                require(types == null || weight == types.length().toString()) { "Voting weight must match the selected collectibles" }
                body.put("stake_amount", weight).put("stake_types", types)
            }
            if (operation == GovernanceOperation.PROPOSE) {
                body.put("title", value.text("title", 96, false))
                body.put("details", if (value.has("details")) value.text("details", 1000, true) else "")
                body.put("decision", value.getJSONObject("decision").also(::validateDecision))
            }
            if (operation == GovernanceOperation.VOTE) {
                val choice = value.appString("choice", 8)
                require(choice in setOf("for", "against", "abstain")) { "Unknown vote choice" }
                body.put("choice", choice)
            }
            return AppGovernanceAction(operation, community, genesis, statePoint, fee, proposal, body.toString())
        }

        private fun validateDecision(value: JSONObject) {
            when (value.appString("kind", 16)) {
                "resolution" -> value.appFields(setOf("kind"))
                "payment" -> {
                    value.appFields(setOf("kind", "recipient", "asset", "amount"))
                    value.appString("recipient", 128)
                    val amount = value.quantity("amount")
                    val asset = value.getJSONObject("asset")
                    when (asset.appString("kind", 16)) {
                        "capacity" -> { asset.appFields(setOf("kind")); require(amount.toBigInteger().bitLength() <= 64) { "Payment is too large" } }
                        "token", "collectible" -> {
                            asset.appFields(setOf("kind", "type_hash"))
                            asset.appHash("type_hash")
                            require(asset.getString("kind") != "collectible" || amount == "1") { "Choose one collectible" }
                        }
                        else -> error("Unknown treasury asset")
                    }
                }
                "rules" -> {
                    value.appFields(setOf("kind", "charter"))
                    val charter = value.getJSONObject("charter")
                    charter.appFields(setOf("name", "rules"), setOf("purpose"))
                    charter.text("name", 96, false)
                    if (charter.has("purpose")) charter.text("purpose", 512, true)
                    val rules = charter.getJSONObject("rules")
                    rules.appFields(setOf("power", "quorum", "proposal_power", "support_bps", "duration_ms",
                        "unlock_at_ms", "proposal_bond", "vote_bond"))
                    val power = rules.getJSONObject("power")
                    when (power.appString("kind", 16)) {
                        "capacity" -> power.appFields(setOf("kind"))
                        "token" -> { power.appFields(setOf("kind", "type_hash")); power.appHash("type_hash") }
                        "collectibles" -> {
                            power.appFields(setOf("kind", "type_hashes"))
                            power.governanceTypeHashes("type_hashes", 32)
                        }
                        else -> error("Unknown voting asset")
                    }
                    rules.quantity("quorum")
                    rules.quantity("proposal_power")
                    rules.integer("support_bps", 1L..10_000L)
                    rules.integer("duration_ms", 60_000L..7_776_000_000L)
                    rules.integer("unlock_at_ms", 0L..253_402_300_799_999L)
                    for (name in listOf("proposal_bond", "vote_bond")) {
                        require(rules.quantity(name).toBigInteger().bitLength() <= 64) { "Invalid storage deposit" }
                    }
                }
                else -> error("Unknown governance decision")
            }
        }

        private fun JSONObject.appHash(name: String) = appString(name, 66).also { require(hash.matches(it)) { "Invalid $name" } }

        private fun JSONObject.quantity(name: String): String = appString(name, 39).also {
            require(units.matches(it) && it.toBigInteger().bitLength() <= 128) { "Invalid $name" }
        }

        private fun JSONObject.integer(name: String, bounds: LongRange): Long {
            val value = get(name)
            require(value is Int || value is Long) { "Invalid $name" }
            return (value as Number).toLong().also { require(it in bounds) { "Invalid $name" } }
        }

        private fun JSONObject.text(name: String, max: Int, multiline: Boolean): String =
            (get(name) as? String)?.also { text ->
                require(text.toByteArray(Charsets.UTF_8).size <= max &&
                    (multiline || text.isNotBlank() && text.trim() == text) &&
                    text.none { (it.isISOControl() && !(multiline && it == '\n')) || Character.getType(it) == Character.FORMAT.toInt() }) {
                    "Invalid $name"
                }
            } ?: error("Invalid $name")
    }
}
