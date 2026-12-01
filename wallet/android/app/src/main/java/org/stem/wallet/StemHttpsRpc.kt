package org.stem.wallet

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import javax.net.ssl.HttpsURLConnection

internal object StemHttpsRpc {
    private const val MAX_REQUEST = 512 * 1024
    private const val MAX_REPLY = 24 * 1024 * 1024

    @JvmStatic
    fun exchange(endpoint: String, kind: Int, packet: ByteArray): String = try {
        request(endpoint, kind, packet)
    } catch (failure: Exception) {
        JSONObject().put("error", "Stem HTTPS: ${failure.message ?: "Request failed"}").toString()
    }

    private fun request(endpoint: String, kind: Int, packet: ByteArray): String {
        val url = ckbRpcUrl(endpoint, allowHttp = false) ?: error("Enter a valid HTTPS RPC URL")
        check(kind in 0..255 && packet.size < MAX_REQUEST) { "Request exceeds the size limit" }
        val connection = url.toURL().openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            connection.useCaches = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty("Accept", "application/json")
            connection.setFixedLengthStreamingMode(packet.size + 1)
            connection.outputStream.use { output ->
                output.write(kind)
                output.write(packet)
            }
            val status = connection.responseCode
            check(status == 200) { "Gateway returned HTTP $status" }
            check(connection.contentType?.substringBefore(';') == "application/json") { "Gateway reply is not JSON" }
            check(connection.contentLengthLong <= MAX_REPLY) { "Reply exceeds the size limit" }
            return connection.inputStream.use { input ->
                val response = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val length = input.read(buffer)
                    if (length < 0) break
                    check(response.size() + length <= MAX_REPLY) { "Reply exceeds the size limit" }
                    response.write(buffer, 0, length)
                }
                response.toString("UTF-8")
            }
        } finally {
            connection.disconnect()
        }
    }
}
