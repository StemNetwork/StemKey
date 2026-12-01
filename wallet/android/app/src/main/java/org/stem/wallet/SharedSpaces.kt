package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal const val SPACE_FORMAT = "stem-space-1"
internal const val SPACE_PROPOSAL_FORMAT = "stem-space-proposal-1"
internal const val STEM_SPACE_FORMAT = "stem-native-space-1"
internal const val STEM_SPACE_PROPOSAL_FORMAT = "stem-native-space-proposal-1"
internal const val VAULT_SPEND_FORMAT = "stem-vault-spend-1"
internal const val MAX_SPACE_FILE_BYTES = 1024 * 1024

internal data class SharedSpace(val id: String, val address: String, private val form: String) {
    val definition get() = JSONObject(form)
    val genesis get() = definition.getString("genesis")
    val name get() = definition.getString("name")
    val threshold get() = definition.getInt("threshold")
    val unlockAt get() = definition.getLong("unlock_at")
    val council get() = definition.has("council")
    val chain get() = if (definition.getString("format") == STEM_SPACE_FORMAT) RecipientChain.STEM else RecipientChain.CKB
    val members get() = definition.getJSONArray("members").let { array -> List(array.length(), array::getString) }

    fun encode() = JSONObject().put("id", id).put("address", address).put("definition", definition)

    fun belongsTo(profile: JSONObject?): Boolean {
        val chainConfig = profile?.optJSONObject(chain.profileKey) ?: return false
        if (!genesis.equals(chainConfig.optString("genesis"), true)) return false
        return chain == RecipientChain.CKB || (definition.getString("network").equals(chainConfig.optString("network"), true) &&
            definition.getString("program").equals(profile.optJSONObject("shared_vault")?.optString("code_hash"), true))
    }

    companion object {
        fun read(result: JSONObject) = SharedSpace(result.getString("id"), result.getString("address"), result.getJSONObject("definition").toString())
    }
}

internal data class SpaceProposal(val space: SharedSpace, val packet: String, private val reviewed: String) {
    val summary get() = JSONObject(reviewed)
    val id get() = summary.getString("id")
    val txId get() = summary.getString("tx_id")
    val title get() = summary.getString("title")
    val deadline get() = summary.getLong("approval_deadline")
    val expired get() = Instant.now().epochSecond >= deadline
    val approvals get() = summary.getInt("approved")
    val ready get() = summary.getBoolean("ready")
    val motion get() = summary.optJSONObject("motion")
    fun member(address: String?) = summary.getJSONArray("members").objects().firstOrNull { it.getString("address") == address }

    fun encode() = JSONObject().put("space", space.encode()).put("packet", JSONObject(packet)).put("summary", summary)

    companion object {
        fun read(result: JSONObject): SpaceProposal {
            val packet = result.getJSONObject("packet").toString()
            require(packet.toByteArray(Charsets.UTF_8).size <= MAX_SPACE_FILE_BYTES) { "Proposal is too large to share" }
            return SpaceProposal(SharedSpace.read(result.getJSONObject("space")), packet, result.getJSONObject("summary").toString())
        }
    }
}

internal data class CouncilResult(val proposal: String, val tx: String, val space: String, val height: Long, val successor: String?) {
    fun encode() = JSONObject().put("proposal", proposal).put("tx", tx).put("space", space).put("height", height).put("successor", successor)

    companion object {
        fun readList(data: JSONArray?, spaces: List<SharedSpace>): List<CouncilResult> {
            val results = data?.objects().orEmpty().map {
                CouncilResult(it.getString("proposal"), it.getString("tx"), it.getString("space"),
                    it.getLong("height"), it.optString("successor").ifBlank { null })
            }
            val councils = spaces.filter(SharedSpace::council).associateBy(SharedSpace::id)
            require(results.size <= 64 && results.distinctBy(CouncilResult::proposal).size == results.size && results.all {
                val origin = councils[it.space]
                val successor = it.successor?.let(councils::get)
                origin != null && it.height > 0 && parseActivityId(it.proposal) == it.proposal && parseActivityId(it.tx) == it.tx &&
                    (it.successor == null || it.successor != it.space && successor?.genesis == origin.genesis && successor.chain == origin.chain)
            }) { "Invalid council history" }
            return results
        }
    }
}

internal data class SpaceBook(val spaces: List<SharedSpace> = emptyList(), val proposals: List<SpaceProposal> = emptyList(),
    val councilResults: List<CouncilResult> = emptyList(), val communities: List<GovernanceCommunity> = emptyList()) {
    fun withSpace(space: SharedSpace) = if (spaces.any { it.id == space.id && it.genesis == space.genesis }) this else
        copy(spaces = spaces + space).also { require(it.spaces.size <= 64) { "This wallet already has 64 spaces" } }

    fun withProposal(proposal: SpaceProposal): SpaceBook = withSpace(proposal.space).copy(
        proposals = listOf(proposal) + proposals.filterNot { it.id == proposal.id },
    ).also { require(it.proposals.size <= 64) { "Remove a saved proposal before adding another" } }

    fun withResult(result: CouncilResult, successor: SharedSpace?): SpaceBook {
        val book = successor?.let(::withSpace) ?: this
        val recent = listOf(result) + councilResults.filterNot { it.proposal == result.proposal }
        val changes = recent.filter { it.successor != null }.take(64)
        return book.copy(councilResults = changes + recent.filter { it.successor == null }.take(64 - changes.size))
    }

    fun withCommunity(community: GovernanceCommunity) = copy(communities =
        listOf(community) + communities.filterNot { it.id == community.id }).also {
        require(it.communities.size <= 64) { "This wallet already has 64 communities" }
    }

    fun encode() = JSONObject().put("spaces", spaces.map(SharedSpace::encode).asJson())
        .put("proposals", proposals.map(SpaceProposal::encode).asJson())
        .put("council_results", councilResults.map(CouncilResult::encode).asJson())
        .put("communities", communities.map(GovernanceCommunity::encode).asJson())

    companion object {
        fun read(data: JSONObject): SpaceBook {
            val spaces = data.getJSONArray("spaces").objects().map(SharedSpace::read)
            return SpaceBook(spaces, data.getJSONArray("proposals").objects().map(SpaceProposal::read),
                CouncilResult.readList(data.optJSONArray("council_results"), spaces),
                GovernanceCommunity.readList(data.optJSONArray("communities")))
        }
    }
}

internal data class VaultSpendReference(val genesis: String, val txId: String,
    val chain: RecipientChain = RecipientChain.CKB, val height: Long? = null) {
    fun encode() = JSONObject().put("format", VAULT_SPEND_FORMAT).put("chain", chain.profileKey)
        .put("genesis", genesis).put("tx_id", txId).put("height", height)

    companion object {
        fun read(document: JSONObject): VaultSpendReference {
            val chain = RecipientChain.entries.singleOrNull { it.profileKey == document.optString("chain") }
                ?: error("Invalid vault transaction reference")
            val fields = setOf("format", "chain", "genesis", "tx_id")
            val height = if (document.has("height")) {
                require(chain == RecipientChain.STEM && document.get("height") is Number) { "Enter a valid Stem block height" }
                val height = document.get("height").toString().toLongOrNull()
                require(height != null && height > 0L) { "Enter a valid Stem block height" }
                height
            } else null
            require(document.keys().asSequence().toSet() == if (height == null) fields else fields + "height") {
                "Invalid vault transaction reference"
            }
            require(document.optString("format") == VAULT_SPEND_FORMAT) { "Invalid vault transaction reference" }
            return VaultSpendReference(
                parseActivityId(document.getString("genesis")) ?: error("Invalid vault network genesis"),
                parseActivityId(document.getString("tx_id")) ?: error("Enter a complete transaction ID"),
                chain, height,
            )
        }
    }
}

internal data class VaultSpendEvidence(val reference: VaultSpendReference, val height: Long, val blockHash: String,
    val spaces: List<SharedSpace>)

internal data class SpaceImport(val space: SharedSpace, val proposal: SpaceProposal? = null, val spend: VaultSpendEvidence? = null)
internal data class SpaceBalance(val capacity: String, val networkTime: Long, val assets: List<PaymentAssetOption>)
