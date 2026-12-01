package org.stem.wallet

import org.json.JSONObject

internal const val APP_MESSAGE_METHOD = "submitMessage"
internal const val MESSAGE_REQUEST_FORMAT = "stem-wallet-message-request-v1"
internal const val MESSAGE_PROOF_FORMAT = "stem-wallet-message-proof-v1"
internal const val MESSAGE_MAX_BYTES = 4096
internal const val MESSAGE_MAX_LIFETIME = 300L

internal data class AppMessage(val title: String, val claims: JSONObject) {
    companion object {
        private val challenge = Regex("[A-Za-z0-9_-]{16,128}")

        fun read(params: JSONObject, grant: AppGrant, profile: JSONObject, signer: JSONObject, now: Long): AppMessage {
            require(grant.mode == AppMode.PERSONAL) { "Connect a personal account to request a message signature" }
            params.appFields(setOf("chain", "genesis", "message", "nonce"), setOf("title", "expiresAt"))
            val chain = RecipientChain.entries.firstOrNull { it.profileKey == params.appString("chain", 4) }
                ?: error("Unknown message network")
            val genesis = profile.getJSONObject(chain.profileKey).getString("genesis")
            require(params.opt("genesis") == genesis) { "This message uses a different network" }
            val message = params.appString("message", MESSAGE_MAX_BYTES)
            require(message.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(message) &&
                message.toByteArray(Charsets.UTF_8).size <= MESSAGE_MAX_BYTES) {
                "Enter a message of up to 4,096 UTF-8 bytes"
            }
            val nonce = params.appString("nonce", 128)
            require(challenge.matches(nonce)) { "Use a challenge of 16–128 URL-safe characters" }
            val expires = if (params.has("expiresAt")) {
                val value = params.get("expiresAt")
                require(value is Int || value is Long) { "Use an integer expiry in Unix seconds" }
                (value as Number).toLong().also {
                    require(it in (now + 1)..(now + MESSAGE_MAX_LIFETIME)) { "Message requests expire within five minutes" }
                }
            } else now + MESSAGE_MAX_LIFETIME
            val title = if (params.has("title")) params.appString("title", 80) else "Message signature"
            require(title.isNotBlank() && title == title.trim() &&
                title.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) { "Invalid request title" }
            val claims = JSONObject().put("format", MESSAGE_REQUEST_FORMAT).put("chain", chain.profileKey)
                .put("genesis", genesis).put("address", signer.getString(chain.profileKey)).put("origin", grant.origin)
                .put("nonce", nonce).put("issued_at", now).put("expires_at", expires).put("message", message)
            return AppMessage(title, claims)
        }
    }
}
