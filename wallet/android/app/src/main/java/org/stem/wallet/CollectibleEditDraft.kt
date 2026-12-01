package org.stem.wallet

import androidx.compose.runtime.saveable.Saver
import org.json.JSONArray
import org.json.JSONObject

internal data class CollectibleEditScope(val network: String, val account: Int, val asset: String)

internal data class CollectibleFields(val name: String, val description: String, val artworkLink: String,
    val relatedLink: String, val properties: String, val image: String? = null, val fee: DecimalInput = DecimalInput("0.01")) {
    fun definition() = JSONObject().put("name", name.trim()).put("description", description)
        .put("artwork_link", artworkLink.trim()).put("related_link", relatedLink.trim())
        .put("properties", JSONArray(properties)).put("image", image)

    fun encode() = JSONObject().put("name", name).put("description", description).put("artwork_link", artworkLink)
        .put("related_link", relatedLink).put("properties", JSONArray(properties)).put("image", image)
        .put("fee", fee.text).put("fee_locale", fee.inputLocale)

    companion object {
        fun initial(asset: NativeCollectible?) = CollectibleFields(asset?.name.orEmpty(), asset?.description.orEmpty(),
            asset?.artworkLink.orEmpty(), asset?.relatedLink.orEmpty(), asset?.properties ?: "[]")

        val StateSaver = Saver<CollectibleFields, String>(save = { it.encode().toString() }, restore = { read(JSONObject(it)) })

        fun read(json: JSONObject) = with(json) {
            CollectibleFields(getString("name"), getString("description"), getString("artwork_link"), getString("related_link"),
                getJSONArray("properties").toString(), optString("image").ifBlank { null },
                DecimalInput(getString("fee"), optString("fee_locale").ifBlank { null }))
        }
    }
}

internal data class CollectibleEditDraft(val id: String, val stateHash: String, val fields: CollectibleFields) {
    fun encode(scope: CollectibleEditScope) = JSONObject().put("network", scope.network).put("account", scope.account)
        .put("asset", scope.asset).put("id", id).put("state", stateHash).put("fields", fields.encode())

    companion object {
        fun read(json: JSONObject) = with(json) {
            val scope = CollectibleEditScope(getString("network"), getInt("account"), getString("asset"))
            scope to CollectibleEditDraft(getString("id"), getString("state"), CollectibleFields.read(getJSONObject("fields")))
        }
    }
}
