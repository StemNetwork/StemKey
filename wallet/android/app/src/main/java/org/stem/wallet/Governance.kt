package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger

internal const val STEM_COMMUNITY_FORMAT = "stem-community-1"

internal data class GovernanceCommunity(val id: String, val name: String, private val encoded: String) {
    val reference get() = JSONObject(encoded)

    fun belongsTo(profile: JSONObject?): Boolean {
        val stem = profile?.optJSONObject("stem") ?: return false
        val program = profile.optJSONObject("governance") ?: return false
        val community = reference
        return community.getString("genesis").equals(stem.optString("genesis"), true) &&
            community.getString("network").equals(stem.optString("network"), true) &&
            community.getString("program").equals(program.optString("code_hash"), true)
    }

    fun encode() = JSONObject().put("id", id).put("name", name).put("reference", reference)

    companion object {
        private val seed = Regex("0x[0-9a-f]{72}")

        fun read(item: JSONObject): GovernanceCommunity {
            val id = item.getString("id")
            val name = item.getString("name")
            val reference = item.getJSONObject("reference")
            require(parseActivityId(id) == id && name.isNotBlank() && name.length <= 96 &&
                reference.getString("format") == STEM_COMMUNITY_FORMAT && seed.matches(reference.getString("seed")) &&
                listOf("genesis", "network", "program").all { key ->
                    val hash = reference.getString(key)
                    parseActivityId(hash) == hash
                }) { "Invalid Stem community" }
            return GovernanceCommunity(id, name, reference.toString())
        }

        fun readList(value: JSONArray?) = value?.objects().orEmpty().map(::read).also { entries ->
            require(entries.size <= 64 && entries.distinctBy(GovernanceCommunity::id).size == entries.size) { "Invalid community list" }
        }

        fun reviewed(value: JSONObject) = read(JSONObject()
            .put("id", value.getString("community_id")).put("name", value.getJSONObject("charter").getString("name"))
            .put("reference", value.getJSONObject("community")))
    }
}

internal data class GovernanceInvitation(val data: JSONObject) {
    val community = GovernanceCommunity.reviewed(data)
    val charter get() = data.getJSONObject("charter")
    val treasuryAddress get() = data.getString("treasury_address")
    val certifiedHeight get() = data.getLong("height")
}

internal const val MAX_VOTING_COLLECTIBLES = 16

internal enum class GovernanceOperation(val wire: String, val label: String, val title: Int) {
    CREATE("create", "Create community", R.string.governance_create_community),
    PROPOSE("propose", "Submit proposal", R.string.governance_submit_proposal),
    VOTE("vote", "Cast vote", R.string.governance_action_vote),
    RELEASE("release", "Return voting assets", R.string.governance_action_release),
    EXECUTE("execute", "Execute proposal", R.string.governance_action_execute),
    ARCHIVE("archive", "Return proposal deposit", R.string.governance_action_archive);

    companion object {
        fun read(wire: String) = entries.first { it.wire == wire }
    }
}

internal enum class GovernanceProposalStatus(val label: Int) {
    EXECUTED(R.string.governance_status_executed),
    VOTE_RECORDED(R.string.governance_status_vote_recorded),
    VOTING_OPEN(R.string.governance_status_voting_open),
    NOT_PASSED(R.string.governance_status_not_passed),
    WAITING_FOR_UNLOCK(R.string.governance_status_waiting_unlock),
    PASSED(R.string.governance_status_passed),
}

internal data class GovernanceAsset(val type: String?, val label: String, val decimals: Int, val unique: Boolean, val amount: String) {
    fun paymentAsset() = JSONObject().put("kind", if (type == null) "capacity" else if (unique) "collectible" else "token")
        .put("type_hash", type)

    fun display(value: String = amount) = if (unique) value else decimalUnits(value, decimals)

    companion object {
        fun capacity(amount: String = "0") = GovernanceAsset(null, "CKB", 8, false, amount)

        fun read(value: JSONObject) = with(value) {
            val unique = getString("kind") in setOf("collectible", "spore")
            GovernanceAsset(optString("native_type_hash").ifBlank { getString("id") }, getString("label"),
                if (unique) 0 else getInt("decimals"), unique, getString("amount"))
        }
    }
}

internal data class GovernanceProposal(val data: JSONObject) {
    val id get() = data.getLong("id")
    val title get() = data.getString("title")
    val rules get() = data.getJSONObject("rules")
    val decision get() = data.getJSONObject("decision")
    val closed get() = data.getBoolean("closed")
    val executed get() = data.getBoolean("executed")
    val passed get() = data.getBoolean("passed")
    val closes get() = data.getLong("closes_ms")
    val unlock get() = data.getLong("unlock_at_ms")
    val archivedReady get() = data.getBoolean("can_archive")
    val totals get() = data.getJSONArray("totals").let { totals -> List(3) { totals.getString(it) } }
    fun ballot(owner: String?) = data.getJSONArray("ballots").objects().firstOrNull { it.getString("owner") == owner }

    fun action(owner: String?): GovernanceOperation? = when {
        closed && ballot(owner) != null -> GovernanceOperation.RELEASE
        data.getBoolean("can_execute") -> GovernanceOperation.EXECUTE
        archivedReady -> GovernanceOperation.ARCHIVE
        !closed && ballot(owner) == null && owner != null -> GovernanceOperation.VOTE
        else -> null
    }

    fun status(owner: String?): GovernanceProposalStatus = when {
        executed -> GovernanceProposalStatus.EXECUTED
        !closed && ballot(owner) != null -> GovernanceProposalStatus.VOTE_RECORDED
        !closed -> GovernanceProposalStatus.VOTING_OPEN
        !passed -> GovernanceProposalStatus.NOT_PASSED
        !data.getBoolean("can_execute") -> GovernanceProposalStatus.WAITING_FOR_UNLOCK
        else -> GovernanceProposalStatus.PASSED
    }

    fun deadline(networkTime: Long): Long? = when {
        !closed -> closes
        passed && !executed && unlock > networkTime -> unlock
        else -> null
    }
}

internal data class GovernanceAgendaItem(val proposal: GovernanceProposal, val action: GovernanceOperation?, val deadline: Long?) {
    val priority get() = when (action) {
        GovernanceOperation.RELEASE -> 0
        GovernanceOperation.EXECUTE -> 1
        GovernanceOperation.VOTE -> 2
        GovernanceOperation.ARCHIVE -> 3
        else -> 4
    }
}

internal data class GovernanceSnapshot(val state: JSONObject, val treasury: List<GovernanceAsset>,
    val walletAssets: List<GovernanceAsset>, val height: Long, val networkTime: Long) {
    val community get() = GovernanceCommunity.reviewed(state)
    val charter get() = state.getJSONObject("charter")
    val proposals get() = state.getJSONArray("proposals").objects().map(::GovernanceProposal)
    val treasuryAddress get() = state.getString("treasury_address")
    val treasuryCapacity get() = treasury.first().amount

    fun agenda(owner: String?): List<GovernanceAgendaItem> = proposals.map { proposal ->
        GovernanceAgendaItem(proposal, proposal.action(owner), proposal.deadline(networkTime))
    }.sortedWith(compareBy<GovernanceAgendaItem> { it.priority }
        .thenBy { it.deadline ?: it.proposal.closes }.thenBy { it.proposal.id })
}

internal fun governanceUnits(value: String, decimals: Int): String = try {
    require(value.trim().matches(Regex("[0-9]+(?:\\.[0-9]+)?"))) { "Enter a number" }
    value.trim().toBigDecimal().movePointRight(decimals).toBigIntegerExact().also {
        require(it >= BigInteger.ZERO && it.bitLength() <= 128) { "Quantity is outside the supported range" }
    }.toString()
} catch (_: ArithmeticException) {
    throw IllegalArgumentException("Use at most $decimals decimal places")
}
