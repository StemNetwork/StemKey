package org.stem.wallet

import org.json.JSONObject
import java.util.Base64

internal object SpaceInvitationLink {
    private const val PREFIX = "stemwallet://space/v1?data="
    private const val DOCUMENT_LIMIT = 16_384
    const val MAX_LENGTH = PREFIX.length + (DOCUMENT_LIMIT * 4 + 2) / 3

    fun looksLike(value: String) = value.startsWith("stemwallet://space/", ignoreCase = true)

    fun encode(document: JSONObject): String {
        requirePublicDocument(document)
        val bytes = document.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= DOCUMENT_LIMIT) { "Invitation link is too large" }
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun document(link: String): String {
        val raw = try {
            requestLinkDocument(link, "space", DOCUMENT_LIMIT)
        } catch (failure: Exception) {
            throw IllegalArgumentException("Invalid space invitation link", failure)
        }
        val document = try {
            JSONObject(raw)
        } catch (failure: org.json.JSONException) {
            throw IllegalArgumentException("Invalid space invitation link", failure)
        }
        requirePublicDocument(document)
        return raw
    }

    private fun requirePublicDocument(document: JSONObject) {
        require(document.optString("format") in setOf(SPACE_FORMAT, STEM_SPACE_FORMAT, STEM_COMMUNITY_FORMAT, VAULT_SPEND_FORMAT)) {
            "Choose a vault policy or community invitation"
        }
    }
}
