package org.stem.wallet

import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI

internal fun peerRelayAddress(input: String): String {
    val value = input.trim()
    require(value.length in 1..301) { "Enter your HTTPS relay address." }
    if (BuildConfig.DEBUG) {
        val local = Regex("""http://(127\.0\.0\.1|localhost|10\.0\.2\.2)(?::([0-9]{1,5}))?/?""").matchEntire(value)
        if (local != null) {
            val port = local.groups[2]?.value?.toInt()
            require(port == null || port in 1..65535) { "Invalid relay port." }
            return "http://${local.groupValues[1]}" + if (port != null && port != 80) ":$port" else ""
        }
    }
    val site = AppSite.read(value)
    require(site.url == site.origin + "/") { "Enter the relay’s HTTPS origin without a path." }
    return site.origin
}

internal class PeerRelay(private val origin: String) {
    fun pairing(invite: PairInvite, slot: String, data: ByteArray? = null) =
        request("/v1/pair/$slot", invite.mailbox, 128, data, invite.expires)

    fun list(mailbox: String): List<PeerMessage> {
        val bytes = request("/v1/device-inbox", mailbox, 8192) ?: return emptyList()
        val list = JSONArray(bytes.toString(Charsets.UTF_8))
        require(list.length() <= 64) { "Invalid relay inbox." }
        val now = peerNow()
        return list.objects().map(PeerMessage::read).filter { it.expires in (now + 1)..(now + PEER_MESSAGE_LIFETIME + 30) }
            .distinctBy { it.id }
    }

    fun message(mailbox: String, message: PeerMessage, data: ByteArray? = null) =
        request("/v1/device-inbox/${message.id}", mailbox, PEER_FRAME_LIMIT, data, message.expires)

    fun acknowledge(mailbox: String, id: String) {
        request("/v1/device-inbox/$id", mailbox, 0, delete = true)
    }

    fun closure(mailbox: String, data: ByteArray? = null, expires: Long = 0L) =
        request("/v1/device-inbox/closure", mailbox, 32, data, expires)

    fun transfer(channel: DeviceTransfer.Channel, data: ByteArray? = null) =
        request("/v1/transfer/payload", channel.mailbox, channel.kind.maxPayload + DeviceTransfer.OVERHEAD, data, channel.expires)

    fun transferReceipt(mailbox: String) = request("/v1/transfer/receipt", mailbox, 32)

    fun sendTransferReceipt(receipt: TransferReceipt) {
        request("/v1/transfer/receipt", receipt.mailbox, 32, DeviceTransfer.decodeFrame(receipt.proof), receipt.deadline)
    }

    private fun request(path: String, mailbox: String, max: Int, data: ByteArray? = null, expires: Long = 0L,
        delete: Boolean = false): ByteArray? {
        val connection = URI(origin + path).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 4000
        connection.readTimeout = 4000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Authorization", "Bearer $mailbox")
        try {
            if (delete) connection.requestMethod = "DELETE"
            if (data != null) {
                require(data.size in 1..max && expires > peerNow()) { "This request has expired or is too large." }
                connection.requestMethod = "PUT"
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(data.size)
                connection.setRequestProperty("Content-Type", "application/octet-stream")
                connection.setRequestProperty("X-Expires-At", expires.toString())
                connection.outputStream.use { it.write(data) }
            }
            return when (val status = connection.responseCode) {
                204 -> if (data != null || delete) null else error("Unexpected relay response.")
                404 -> if (data == null) null else error("The relay could not store the request.")
                200 -> {
                    require(!delete && data == null && connection.contentLength <= max) { "Invalid relay response." }
                    connection.inputStream.use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            require(read > 0 && output.size() + read <= max) { "Relay response is too large." }
                            output.write(buffer, 0, read)
                        }
                        output.toByteArray()
                    }
                }
                409 -> error("This request slot is already in use.")
                else -> error("The relay returned HTTP $status.")
            }
        } finally { connection.disconnect() }
    }
}
