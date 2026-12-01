package org.stem.wallet

import org.json.JSONObject
import java.util.Base64

internal enum class ShowcaseKind { TOKEN, SPORE, NATIVE_COLLECTIBLE, CAPPED_TOKEN, CKB_TYPE }

internal data class AssetPin(val network: String, val account: Int, val kind: ShowcaseKind, val id: String) {
    fun encode() = JSONObject().put("network", network).put("account", account).put("kind", kind.name).put("id", id)
}

internal data class AssetCover(val network: String, val kind: ShowcaseKind, val id: String, val image: String) {
    init {
        require(kind == ShowcaseKind.SPORE || kind == ShowcaseKind.NATIVE_COLLECTIBLE) { "Invalid cover asset kind." }
    }

    fun encode() = JSONObject().put("network", network).put("id", id).put("image", image).apply {
        if (kind != ShowcaseKind.SPORE) put("kind", kind.name)
    }
}

internal data class AssetShowcase(val pins: List<AssetPin> = emptyList(), val covers: List<AssetCover> = emptyList()) {
    fun pinned(network: String, account: Int, kind: ShowcaseKind): Set<String> = pins.asSequence()
        .filter { it.network == network && it.account == account && it.kind == kind }.map(AssetPin::id).toSet()

    fun cover(network: String, kind: ShowcaseKind, id: String) =
        covers.find { it.network == network && it.kind == kind && it.id == id }?.image

    fun toggle(pin: AssetPin): AssetShowcase = copy(pins = if (pin in pins) pins - pin else {
        require(pins.size < MAX_PINS) { "Remove a pin before adding another asset." }
        pins + pin
    })

    fun updateCover(network: String, kind: ShowcaseKind, id: String, image: String?): AssetShowcase {
        val next = covers.filterNot { it.network == network && it.kind == kind && it.id == id } +
            listOfNotNull(image?.let { AssetCover(network, kind, id, it) })
        require(next.size <= MAX_COVERS && next.sumOf { it.image.length } <= MAX_COVER_TEXT) {
            "Remove a local cover to make room for this image."
        }
        return copy(covers = next)
    }

    fun encode() = JSONObject().put("pins", pins.map(AssetPin::encode).asJson()).put("covers", covers.map(AssetCover::encode).asJson())

    companion object {
        private const val MAX_PINS = 256
        private const val MAX_COVERS = 24
        const val MAX_COVER_BYTES = 48 * 1024
        private const val MAX_COVER_TEXT = 160 * 1024
        const val MAX_STORAGE_BYTES = 240 * 1024

        fun read(value: JSONObject): AssetShowcase {
            val pins = value.getJSONArray("pins").objects().map { row ->
                AssetPin(scope(row.getString("network")), row.getInt("account"), ShowcaseKind.valueOf(row.getString("kind")),
                    identifier(row.getString("id")))
            }
            require(pins.size <= MAX_PINS && pins.toSet().size == pins.size && pins.all { it.account >= 0 }) { "Invalid asset pins." }
            val covers = value.getJSONArray("covers").objects().map { row ->
                val kind = if (row.has("kind")) ShowcaseKind.valueOf(row.getString("kind")) else ShowcaseKind.SPORE
                AssetCover(scope(row.getString("network")), kind, identifier(row.getString("id")), row.getString("image"))
            }
            require(covers.size <= MAX_COVERS && covers.sumOf { it.image.length } <= MAX_COVER_TEXT &&
                covers.distinctBy { Triple(it.network, it.kind, it.id) }.size == covers.size) {
                "Invalid local covers."
            }
            covers.forEach { cover ->
                val bytes = Base64.getDecoder().decode(cover.image)
                require(bytes.size in 12..MAX_COVER_BYTES && Base64.getEncoder().encodeToString(bytes) == cover.image &&
                    bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
                    bytes.copyOfRange(8, 12).contentEquals("WEBP".toByteArray())) { "Invalid local cover image." }
            }
            return AssetShowcase(pins, covers)
        }

        private fun scope(value: String): String {
            val chain = value.split('/')
            require(chain.size == 2 && chain.all { parseActivityId(it) == it }) { "Invalid asset network." }
            return value
        }

        private fun identifier(value: String): String = value.also {
            require(parseActivityId(it) == it) { "Invalid asset ID." }
        }
    }
}
