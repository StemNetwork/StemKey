package org.stem.wallet

import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal data class RewardBundle(val encodedEpochs: String, val epochs: Int, val positions: Int) {
    companion object {
        private const val MAX_BYTES = 512 * 1024

        fun read(input: InputStream): RewardBundle {
            val bytes = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                require(bytes.size() + count <= MAX_BYTES) { "Reward proof bundle exceeds 512 KiB" }
                bytes.write(chunk, 0, count)
            }
            return parse(bytes.toString("UTF-8"))
        }

        fun parse(raw: String): RewardBundle {
            require(raw.toByteArray().size <= MAX_BYTES) { "Reward proof bundle exceeds 512 KiB" }
            val parser = JSONTokener(raw)
            val value = parser.nextValue()
            require(parser.nextClean() == '\u0000') { "Unexpected text after reward proof bundle" }
            val epochs = when (value) {
                is JSONArray -> value
                is JSONObject -> value.getJSONArray("epochs")
                else -> error("Expected a reward request or an array of epochs")
            }
            require(epochs.length() in 1..8) { "A reward proof bundle needs one to eight closed epochs" }
            var positions = 0
            for (index in 0 until epochs.length()) {
                val subjects = epochs.getJSONObject(index).getJSONArray("subjects").length()
                require(subjects in 1..32) { "Each reward epoch needs at least one position" }
                positions += subjects
            }
            require(positions <= 32) { "A reward proof bundle can contain up to 32 positions" }
            return RewardBundle(epochs.toString(), epochs.length(), positions)
        }
    }
}

internal data class RewardDiscovery(val bundle: RewardBundle?, val before: Long?)

internal class RewardRegistryReplay(epochs: JSONArray) {
    private val pending = List(epochs.length()) { epochs.getJSONObject(it) }
        .groupBy { it.getString("registry_commitment") }.toMutableMap()
    private val validators = linkedMapOf<String, JSONObject>()
    private val delegations = linkedMapOf<String, JSONObject>()
    private var sequence = 0L
    val history = JSONArray()
    val complete get() = pending.isEmpty()

    fun append(event: JSONObject) {
        check(event.getLong("sequence") == sequence) { "CKB archive is missing Stake Registry sequence $sequence" }
        sequence++
        if (!event.isNull("removed_validator")) validators.remove(event.getString("removed_validator"))
        event.optJSONObject("validator")?.let { validators[it.getString("validator")] = it }
        event.optJSONObject("delegation")?.let { position ->
            val identity = position.getString("identity")
            if (position.getString("active") == "0") delegations.remove(identity)
            else delegations[identity] = position
        }
        val matched = pending.remove(event.getString("registry_commitment")).orEmpty()
        for (epoch in matched) {
            history.put(JSONObject().put("epoch", epoch.getLong("epoch")).put("committee", epoch.getString("committee"))
                .put("registry", event.getString("registry")).put("validators", JSONArray(validators.values))
                .put("delegations", JSONArray(delegations.values)))
        }
    }
}
