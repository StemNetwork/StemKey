package org.stem.wallet

import org.json.JSONObject
import java.net.IDN
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.util.Locale
import java.util.UUID

@ConsistentCopyVisibility
internal data class AppSite private constructor(val url: String, val origin: String) {
    companion object {
        private val authority = Regex("""(\[[0-9a-fA-F:.]+]|[^:/?#@%]+)(?::([0-9]{1,5}))?""")

        fun read(input: String): AppSite {
            val text = input.trim()
            require(text.length in 1..4096 && text.none { it.isWhitespace() || it.isISOControl() || it == '\\' }) {
                "Enter a valid HTTPS app address"
            }
            val uri = URI(text)
            require(uri.scheme.equals("https", true) && uri.rawUserInfo == null) { "Use an HTTPS app address" }
            val hostPort = authority.matchEntire(uri.rawAuthority.orEmpty()) ?: error("Enter a valid HTTPS app address")
            val rawHost = hostPort.groupValues[1].lowercase(Locale.ROOT)
            val host = if (rawHost.startsWith("[")) {
                require(URI("https://$rawHost").host != null) { "Enter a valid HTTPS app address" }
                rawHost
            } else IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES)
            require(host.isNotEmpty() && host.length <= 253 && !host.endsWith('.')) { "Enter a valid HTTPS app address" }
            val port = hostPort.groups[2]?.value?.toInt()
            require(port == null || port in 1..65535) { "Invalid HTTPS port" }
            val origin = "https://$host" + if (port != null && port != 443) ":$port" else ""
            val url = origin + uri.rawPath.orEmpty().ifEmpty { "/" } +
                (uri.rawQuery?.let { "?$it" } ?: "") + (uri.rawFragment?.let { "#$it" } ?: "")
            return AppSite(url, origin)
        }

        fun looksLikeLink(value: String) = value.startsWith("stemwallet://app/", ignoreCase = true)

        fun fromLink(value: String): AppSite {
            require(value.length <= 8192) { "App link is too large" }
            val uri = URI(value)
            val query = uri.rawQuery.orEmpty()
            require(uri.scheme.equals("stemwallet", true) && uri.rawAuthority == "app" && uri.rawPath == "/v1" &&
                uri.rawFragment == null && query.startsWith("url=") && '&' !in query) { "Invalid wallet app link" }
            return read(URLDecoder.decode(query.removePrefix("url="), Charsets.UTF_8.name()))
        }
    }
}

internal data class AppCall(val id: String, val method: String, val params: JSONObject) {
    fun success(result: Any) = JSONObject().put("id", id).put("result", result)
    fun failure(message: String) = appError(id, message)

    companion object {
        fun read(value: String): AppCall {
            require(value.length <= MAX_APP_MESSAGE_BYTES && value.toByteArray(Charsets.UTF_8).size <= MAX_APP_MESSAGE_BYTES) {
                "App request is too large"
            }
            val json = JSONObject(value)
            json.appFields(setOf("id", "method"), setOf("params"))
            val id = json.appString("id", 64)
            require(Regex("[A-Za-z0-9_@.-]+").matches(id)) { "Invalid app request ID" }
            return AppCall(id, json.appString("method", 32), if (json.has("params")) json.getJSONObject("params") else JSONObject())
        }
    }
}

internal enum class AppMode(val wire: String) {
    ANY("any"), PERSONAL("personal"), SPACE("space"), COMMUNITY("community");

    fun permits(mode: AppMode) = this == ANY || this == mode

    companion object {
        fun read(value: String) = entries.firstOrNull { it.wire == value } ?: error("Unknown app connection type")
    }
}

internal data class AppChoice(val account: Int, val spaceId: String? = null, val communityId: String? = null,
    val funding: Boolean = false) {
    init {
        require(spaceId == null || communityId == null) { "Choose one connection scope" }
        require(!funding || mode == AppMode.PERSONAL) { "Funding access requires a personal account" }
    }
    val mode get() = appMode(spaceId, communityId)
}

private fun appMode(space: String?, community: String?) = when {
    community != null -> AppMode.COMMUNITY
    space != null -> AppMode.SPACE
    else -> AppMode.PERSONAL
}

internal data class AppGrant(val id: String, val origin: String, val launchPath: String, val scope: String,
    val account: Int, val spaceId: String?, val communityId: String? = null, val peer: String? = null,
    val funding: Boolean = false) {
    init {
        require(spaceId == null || communityId == null) { "Invalid app connection scope" }
        require(!funding || mode == AppMode.PERSONAL) { "Funding access requires a personal account" }
    }
    val mode get() = appMode(spaceId, communityId)
    val site get() = AppSite.read(origin + launchPath).also { check(it.origin == origin) }

    fun encode() = JSONObject().put("id", id).put("origin", origin).put("scope", scope)
        .put("path", launchPath).put("account", account).put("space", spaceId ?: JSONObject.NULL).apply {
            if (communityId != null) put("community", communityId)
            if (peer != null) put("peer", peer)
            if (funding) put("funding", true)
        }

    companion object {
        fun create(site: AppSite, scope: String, choice: AppChoice, peer: String? = null) =
            AppGrant(UUID.randomUUID().toString(), site.origin, URI(site.url).rawPath, scope,
                choice.account, choice.spaceId, choice.communityId, peer, choice.funding)

        fun read(json: JSONObject) = AppGrant(json.getString("id"), json.getString("origin"), json.optString("path", "/"), json.getString("scope"),
            json.getInt("account"), if (json.isNull("space")) null else json.getString("space"),
            if (json.isNull("community")) null else json.getString("community"), json.optString("peer").ifBlank { null },
            json.opt("funding") == true)
    }
}

internal data class AppConnectionRequest(val mode: AppMode, val funding: Boolean) {
    fun permits(grant: AppGrant) = mode.permits(grant.mode) && (!funding || grant.funding)

    companion object {
        fun read(params: JSONObject): AppConnectionRequest {
            params.appFields(emptySet(), setOf("mode", "funding"))
            val mode = AppMode.read(if (params.has("mode")) params.appString("mode", 16) else "any")
            val funding = params.has("funding")
            require(!funding || (mode == AppMode.PERSONAL && params.opt("funding") == APP_FUNDING_PROTOCOL)) {
                "Use a personal connection to request funding access"
            }
            return AppConnectionRequest(mode, funding)
        }
    }
}

internal enum class AppRequestKind(val wire: String, val label: String) {
    PAYMENT("payment", "Payment"), SPACE_APPROVAL("spaceApproval", "Space approval"),
    GOVERNANCE("governanceAction", "Community governance"), CONTRACT("contract", "Contract transaction"),
    MESSAGE("message", "Message signature");

    companion object {
        fun read(value: String) = entries.firstOrNull { it.wire == value } ?: error("Unknown app request type")
    }
}

internal data class AppRequest(
    val id: String,
    val grant: String,
    val kind: AppRequestKind,
    val title: String,
    val expires: Long,
    val content: String,
    val declined: Boolean = false,
    val signed: String? = null,
) {
    fun state(now: Long = Instant.now().epochSecond): String = when {
        declined -> "declined"
        signed != null -> "signed"
        expires <= now -> "expired"
        else -> "pending"
    }

    fun response(includeResult: Boolean = false) = JSONObject().put("id", id).put("kind", kind.wire)
        .put("title", title).put("state", state()).put("expiresAt", expires).apply {
            if (includeResult && signed != null) put("signed", JSONObject(signed))
        }

    fun encode() = JSONObject().put("id", id).put("grant", grant).put("kind", kind.wire).put("title", title)
        .put("expires", expires).put("content", JSONObject(content)).put("declined", declined).apply {
            if (signed != null) put("signed", JSONObject(signed))
        }

    companion object {
        fun read(json: JSONObject) = AppRequest(json.getString("id"), json.getString("grant"),
            AppRequestKind.read(json.getString("kind")), json.getString("title"), json.getLong("expires"),
            json.getJSONObject("content").toString(), json.getBoolean("declined"), json.optJSONObject("signed")?.toString())
    }
}

internal data class AppBook(val grants: List<AppGrant> = emptyList(), val requests: List<AppRequest> = emptyList(),
    val contracts: List<ExternalContract> = emptyList(), val savedResults: List<SavedWebsiteResult> = emptyList()) {
    fun grant(origin: String, scope: String, peer: String? = null) =
        grants.firstOrNull { it.origin == origin && it.scope == scope && it.peer == peer }

    fun connect(grant: AppGrant): AppBook {
        val previous = grant(grant.origin, grant.scope, grant.peer)
        if (previous?.id == grant.id) return copy(grants = grants.map { if (it.id == grant.id) grant else it })
        val book = if (previous == null) this else disconnect(previous.id)
        require(book.grants.size < 64) { "Disconnect an app before connecting another" }
        return book.copy(grants = listOf(grant) + book.grants)
    }

    fun disconnect(grant: String) = copy(grants = grants.filterNot { it.id == grant }, requests = requests.filterNot { it.grant == grant })

    fun add(request: AppRequest): AppBook {
        require(requests.size < 48 && requests.count { it.grant == request.grant } < 16 &&
            requests.count { it.grant == request.grant && it.state() == "pending" } < 8) {
            "Remove older requests before adding another"
        }
        return copy(requests = listOf(request) + requests)
    }

    fun update(request: AppRequest) = copy(requests = requests.map { if (it.id == request.id) request else it })

    fun encode() = JSONObject().put("grants", grants.map(AppGrant::encode).asJson())
        .put("requests", requests.map(AppRequest::encode).asJson())
        .put("contracts", contracts.map(ExternalContract::encode).asJson()).apply {
            if (savedResults.isNotEmpty()) put("saved_results", savedResults.map(SavedWebsiteResult::encode).asJson())
        }

    companion object {
        fun read(value: JSONObject) = AppBook(value.getJSONArray("grants").objects().map(AppGrant::read),
            value.getJSONArray("requests").objects().map(AppRequest::read),
            value.optJSONArray("contracts")?.objects()?.map(ExternalContract::read).orEmpty(),
            value.optJSONArray("saved_results")?.objects()?.map(SavedWebsiteResult::read).orEmpty())
    }
}

internal data class AppReview(val requestId: String, val payment: Plan? = null, val proposal: SpaceProposal? = null,
    val contract: JSONObject? = null, val message: MessageClaims? = null)

internal const val MAX_APP_MESSAGE_BYTES = 512 * 1024
internal const val APP_STORE_UNAVAILABLE = "Saved app requests and connections could not be opened."
internal const val APP_INBOX_RESET_FAILED = "The app inbox could not be reset. Try again."
internal const val PEER_WEBSITE_CALL = "stem-peer-website-call-1"
internal const val PEER_WEBSITE_REPLY = "stem-peer-website-reply-1"

internal data class PeerWebsiteCall(val item: PeerInboxItem, val site: AppSite, val call: AppCall) {
    val requestId get() = UUID.nameUUIDFromBytes("${item.peerId}/${site.origin}/${item.message.id}".toByteArray()).toString()
    fun connection() = AppConnectionRequest.read(call.params)

    companion object {
        fun read(item: PeerInboxItem, json: JSONObject): PeerWebsiteCall {
            json.appFields(setOf("format", "origin", "call"))
            require(json.getString("format") == PEER_WEBSITE_CALL) { "Unknown browser request." }
            val origin = json.appString("origin", 301)
            val site = AppSite.read(origin)
            require(site.origin == origin) { "Use the website's HTTPS origin." }
            return PeerWebsiteCall(item, site, AppCall.read(json.getJSONObject("call").toString()))
        }
    }
}

internal fun appError(id: String?, message: String) =
    JSONObject().put("id", id ?: JSONObject.NULL).put("error", message)

internal fun JSONObject.appFields(required: Set<String>, optional: Set<String> = emptySet()) {
    val actual = keys().asSequence().toSet()
    require(actual.containsAll(required) && actual.all { it in required || it in optional }) { "Unexpected app request fields" }
}

internal fun JSONObject.appString(key: String, max: Int): String =
    (get(key) as? String)?.also { require(it.length in 1..max) { "Invalid $key" } } ?: error("Invalid $key")

internal fun JSONObject.appExpiry(now: Long): Long {
    if (!has("expiresAt")) return now + 86_400
    val value = get("expiresAt")
    require(value is Int || value is Long) { "Use an integer expiry in Unix seconds" }
    return (value as Number).toLong().also { require(it in (now + 30)..(now + 604_800)) { "Invalid request expiry" } }
}
