package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.util.UUID

internal data class DriveBackupEntry(val id: String, val created: Instant, val size: Int)
internal data class DriveBackupPage(val entries: List<DriveBackupEntry>, val next: String?)

internal class GoogleDriveBackups(private val bearer: String, private val endpoint: URI = URI("https://www.googleapis.com")) {
    init {
        require(bearer.isNotBlank() && bearer.length <= 4096 && bearer.none { it.isWhitespace() || it.isISOControl() }) {
            "Google Drive did not return a valid access token."
        }
        require(endpoint.scheme == "https" && endpoint.host != null && endpoint.rawUserInfo == null &&
            endpoint.rawPath.isEmpty() && endpoint.rawQuery == null && endpoint.rawFragment == null) { "Google Drive requires an HTTPS origin." }
    }

    fun page(next: String? = null): DriveBackupPage {
        val result = list(next, null)
        val entries = result.getJSONArray("files")
        require(entries.length() <= 100) { "Invalid Google Drive backup list." }
        return DriveBackupPage(entries.objects().mapNotNull { file ->
            val id = file.optString("id")
            val size = file.optString("size").toIntOrNull() ?: return@mapNotNull null
            if (!idPattern.matches(id) || size !in 1..PasskeyBackup.MAX_BYTES) return@mapNotNull null
            val created = runCatching { Instant.parse(file.getString("createdTime")) }.getOrNull() ?: return@mapNotNull null
            DriveBackupEntry(id, created, size)
        }, result.optString("nextPageToken").takeIf { it.isNotBlank() && it.length <= 2048 })
    }

    fun upload(backup: ByteArray): String {
        require(backup.size in 1..PasskeyBackup.MAX_BYTES) { "Invalid encrypted wallet backup." }
        val hash = WalletBackup.digest(backup)
        val existing = list(null, hash).getJSONArray("files").optJSONObject(0)?.getString("id")
        val id = existing ?: run {
            val boundary = "stem-${UUID.randomUUID()}"
            val metadata = JSONObject().put("name", "StemKey ${Instant.now()}.stembak")
                .put("mimeType", "application/octet-stream").put("parents", JSONArray(listOf("appDataFolder")))
                .put("appProperties", JSONObject().put("stemWalletBackup", "1").put("sha256", hash))
            val opening = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata" +
                "\r\n--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n"
            val body = opening.toByteArray() + backup + "\r\n--$boundary--\r\n".toByteArray()
            val response = exchange("/upload/drive/v3/files?uploadType=multipart&fields=id",
                limit = 4096, upload = body, contentType = "multipart/related; boundary=$boundary")
            JSONObject(response.toString(Charsets.UTF_8)).getString("id")
        }
        require(download(id).contentEquals(backup)) { "Google Drive returned a different encrypted backup." }
        return id
    }

    fun download(id: String): ByteArray {
        require(idPattern.matches(id)) { "Invalid Google Drive backup ID." }
        return exchange("/drive/v3/files/$id?alt=media", PasskeyBackup.MAX_BYTES)
    }

    private fun list(next: String?, hash: String?): JSONObject {
        val digest = if (hash != null) " and appProperties has { key='sha256' and value='$hash' }" else ""
        val filter = "trashed = false and appProperties has { key='stemWalletBackup' and value='1' }$digest"
        val page = next?.also { require(it.length <= 2048) }?.let { "&pageToken=${url(it)}" }.orEmpty()
        val fields = url("nextPageToken,files(id,createdTime,size)")
        val bytes = exchange("/drive/v3/files?spaces=appDataFolder&pageSize=100&orderBy=createdTime%20desc" +
            "&fields=$fields&q=${url(filter)}$page", 256 * 1024)
        return JSONObject(bytes.toString(Charsets.UTF_8))
    }

    private fun exchange(path: String, limit: Int, upload: ByteArray? = null, contentType: String = "application/json"): ByteArray {
        val connection = endpoint.resolve(path).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 20_000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Authorization", "Bearer $bearer")
        try {
            if (upload != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(upload.size)
                connection.setRequestProperty("Content-Type", contentType)
                connection.outputStream.use { it.write(upload) }
            }
            val status = connection.responseCode
            when (status) {
                401 -> error("Google Drive authorization expired. Reconnect to continue.")
                403 -> error("Google Drive did not grant access to wallet backups.")
                404 -> error("This Google Drive backup is no longer available.")
            }
            check(status in 200..299) { "Google Drive returned HTTP $status." }
            require(connection.contentLength <= limit) { "Google Drive response is too large." }
            return connection.inputStream.use { stream ->
                val bytes = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val count = stream.read(chunk)
                    if (count == -1) break
                    require(count > 0 && bytes.size() + count <= limit) { "Google Drive response is too large." }
                    bytes.write(chunk, 0, count)
                }
                bytes.toByteArray()
            }
        } finally { connection.disconnect() }
    }

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/drive.appdata"
        private val idPattern = Regex("[A-Za-z0-9_-]{1,200}")
        private fun url(text: String) = URLEncoder.encode(text, Charsets.UTF_8.name())
    }
}
