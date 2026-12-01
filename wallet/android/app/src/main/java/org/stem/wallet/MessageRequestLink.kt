package org.stem.wallet

import java.net.URI
import java.nio.ByteBuffer
import java.util.Base64

internal const val MESSAGE_DOCUMENT_LIMIT = 32_768

internal object MessageRequestLink {
    private const val PREFIX = "stemwallet://message/v1?data="
    const val MAX_LENGTH = PREFIX.length + (MESSAGE_DOCUMENT_LIMIT * 4 + 2) / 3
    fun looksLike(value: String) = value.startsWith("stemwallet://message/", ignoreCase = true)

    fun document(link: String) = requestLinkDocument(link, "message", MESSAGE_DOCUMENT_LIMIT)
}

private val requestLinkPayload = Regex("[A-Za-z0-9_-]+")

internal fun requestLinkDocument(link: String, host: String, maxBytes: Int): String {
    val prefix = "stemwallet://$host/v1?data="
    require(link.length <= prefix.length + (maxBytes * 4 + 2) / 3) { "Request link is too large. Import the request file instead." }
    val uri = URI(link)
    require(uri.scheme == "stemwallet" && uri.rawAuthority == host && uri.rawPath == "/v1" &&
        uri.rawFragment == null && link.startsWith(prefix)) { "Invalid request link" }
    val encoded = link.removePrefix(prefix)
    require(requestLinkPayload.matches(encoded)) { "Invalid request data" }
    val bytes = Base64.getUrlDecoder().decode(encoded)
    require(bytes.size <= maxBytes && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == encoded) {
        "Use canonical request data"
    }
    return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
}

internal data class LinkedMessage(val signer: WalletAccount, val claims: MessageClaims)
