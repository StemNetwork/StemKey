package org.stem.wallet

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WalletAppsTest {
    @Test fun originAndLaunchLinkBindSchemeHostAndEffectivePort() {
        val normal = AppSite.read(" HTTPS://BÜCHER.example:443/products?mode=pay#top ")
        assertEquals("https://xn--bcher-kva.example", normal.origin)
        assertEquals("https://xn--bcher-kva.example/products?mode=pay#top", normal.url)
        assertNotEquals(normal.origin, AppSite.read("https://bücher.example:444").origin)
        val fromLink = AppSite.fromLink("stemwallet://app/v1?url=https%3A%2F%2Fshop.example%2Fp%3Fx%3D1%26y%3D2")
        assertEquals("https://shop.example/p?x=1&y=2", fromLink.url)
        listOf("http://shop.example/", "https://shop.example@other.example/",
            "https://shop.example./", "https://shop.example:0/", "https://shop.example\\@other.example").forEach {
            assertTrue(it, runCatching { AppSite.read(it) }.isFailure)
        }
        assertTrue(runCatching { AppSite.fromLink("stemwallet://app/v1?url=https%3A%2F%2Fshop.example&extra=1") }.isFailure)
    }

    @Test fun rejectAmbiguousRequestFieldsTypesAndExpiry() {
        assertEquals("connect", AppCall.read("""{"id":"req-1","method":"connect","params":{}}""").method)
        listOf("""{"id":"r","origin":"https://other.example","method":"connect"}""",
            """{"id":1,"method":"connect"}""", """{"id":"r","method":"connect","params":[]}""").forEach {
            assertTrue(runCatching { AppCall.read(it) }.isFailure)
        }
        assertEquals(87_400L, JSONObject().appExpiry(1000L))
        assertEquals(1030L, JSONObject().put("expiresAt", 1030).appExpiry(1000L))
        for (invalid in listOf(1029, 605_801, "1100", 1100.0)) {
            assertTrue(runCatching { JSONObject().put("expiresAt", invalid).appExpiry(1000L) }.isFailure)
        }
    }

    @Test fun restoringInboxAndReplacingOneOriginInvalidatesItsOldRequests() {
        val site = AppSite.read("https://shop.example/checkout?token=private#session")
        val grant = AppGrant.create(site, "network", AppChoice(0, null))
        val other = AppGrant.create(site, "another-network", AppChoice(0, null))
        val request = AppRequest("request", grant.id, AppRequestKind.PAYMENT, "CKB invoice", Long.MAX_VALUE, "{}")
        val signed = request.copy(signed = """{"chain":"ckb","txId":"signed"}""")
        val book = AppBook().connect(grant).connect(other).add(request).update(signed)
        assertEquals(book, AppBook.read(book.encode()))
        assertEquals("https://shop.example/checkout", grant.site.url)
        assertFalse(signed.response().has("signed"))
        assertEquals("signed", signed.response(includeResult = true).getJSONObject("signed").getString("txId"))
        val updated = book.connect(AppGrant.create(site, "network", AppChoice(1, "shared")))
        assertEquals(other, updated.grant(site.origin, "another-network"))
        assertEquals(1, updated.grant(site.origin, "network")?.account)
        assertTrue(updated.requests.isEmpty())
    }

    @Test fun fundingPermissionIsSeparateFromTheIdentityAndExistingRequests() {
        val site = AppSite.read("https://shop.example")
        val grant = AppGrant.create(site, "network", AppChoice(0))
        val saved = AppRequest("payment", grant.id, AppRequestKind.PAYMENT, "Invoice", Long.MAX_VALUE, "{}")
        assertFalse(AppGrant.read(grant.encode()).funding)
        val params = JSONObject().put("mode", "personal").put("funding", APP_FUNDING_PROTOCOL)
        val access = AppConnectionRequest.read(params)
        assertFalse(access.permits(grant))
        assertTrue(runCatching { AppConnectionRequest.read(params.put("mode", "community")) }.isFailure)
        val allowed = grant.copy(funding = true)
        assertTrue(access.permits(allowed))
        val book = AppBook().connect(grant).add(saved).connect(allowed)
        assertEquals(book, AppBook.read(book.encode()))
        val revoked = book.connect(grant)
        assertFalse(access.permits(checkNotNull(revoked.grant(site.origin, "network"))))
        assertEquals(listOf(saved), revoked.requests)
    }

    @Test fun websiteMessageBindsOriginAndPreservesExactUtf8() {
        val site = AppSite.read("https://shop.example/checkout")
        val grant = AppGrant.create(site, "network", AppChoice(0))
        val genesis = "0x" + "ab".repeat(32)
        val profile = JSONObject().put("ckb", JSONObject().put("genesis", genesis))
        val owner = JSONObject().put("ckb", "theSignerAddress")
        val message = "  Line one\n确认付款 🧾\t  "
        val params = JSONObject().put("chain", "ckb").put("genesis", genesis).put("message", message)
            .put("nonce", "studio-message-2026")
        fun parse() = AppMessage.read(params, grant, profile, owner, 1000)
        val claims = parse().claims
        assertEquals(site.origin, claims.getString("origin"))
        assertEquals(message, claims.getString("message"))
        assertEquals("theSignerAddress", claims.getString("address"))
        assertEquals(1300, claims.getLong("expires_at"))
        params.put("origin", "https://other.example")
        assertTrue(runCatching { parse() }.isFailure)
        params.remove("origin")
        params.put("expiresAt", 1301)
        assertTrue(runCatching { parse() }.isFailure)
        params.remove("expiresAt")
        params.put("message", "文".repeat(1366))
        assertTrue(runCatching { parse() }.isFailure)
        params.put("message", "Invalid UTF-16: \uD800")
        assertTrue(runCatching { parse() }.isFailure)
    }

    @Test fun fundingCursorTracksTheAccountGrantAndExactCellSet() {
        val genesis = "0x" + "ab".repeat(32)
        val profile = JSONObject().put("stem", JSONObject().put("genesis", genesis))
        val params = JSONObject().put("chain", "stem").put("genesis", genesis)
        val grant = AppGrant.create(AppSite.read("https://shop.example"), "network", AppChoice(0, funding = true))
        val rows = (0..32).map { index ->
            JSONObject().put("out_point", outPoint("0x" + "01".repeat(32), index.toLong())).put("capacity", "123")
        }
        val first = AppFundingQuery.read(params, profile).page(grant, "account", 7, rows.reversed())
        assertEquals(32, first.getJSONArray("cells").length())
        val next = AppFundingQuery.read(params.put("cursor", first.getJSONObject("next")), profile)
        val second = next.page(grant, "account", 8, rows)
        assertEquals(1, second.getJSONArray("cells").length())
        assertTrue(second.isNull("next"))
        assertTrue(runCatching { next.page(grant, "different-account", 8, rows) }.isFailure)
        assertTrue(runCatching { next.page(grant, "account", 8, rows.drop(1)) }.isFailure)
        val otherGrant = AppGrant.create(AppSite.read("https://other.example"), "network", AppChoice(0, funding = true))
        assertTrue(runCatching { next.page(otherGrant, "account", 8, rows) }.isFailure)
    }

    @Test fun governanceRequestsRequireExactCommunityStateAndGovernanceFields() {
        val vote = JSONObject().put("communityId", "0x" + "ab".repeat(32)).put("genesis", "0x" + "cd".repeat(32))
            .put("statePoint", "0x" + "ef".repeat(36)).put("operation", "vote").put("proposal", 1)
            .put("choice", "abstain").put("weight", "4000000000")
        val request = AppGovernanceAction.read(vote)
        assertEquals(GovernanceOperation.VOTE, request.operation)
        assertEquals(1L, request.proposal)
        assertEquals("4000000000", request.payload.getString("stake_amount"))
        assertEquals("abstain", request.payload.getString("choice"))
        listOf(
            "statePoint" to vote.getString("statePoint").dropLast(2), "proposal" to "1", "operation" to "create",
            "weight" to "1.5", "weight" to "01", "choice" to "yes", "communityId" to vote.getString("communityId").uppercase(),
            "fee" to "0", "code" to "0x",
        ).forEach { (field, invalid) ->
            assertTrue(field, runCatching { AppGovernanceAction.read(JSONObject(vote.toString()).put(field, invalid)) }.isFailure)
        }
        val site = AppSite.read("https://gov.example/")
        val grant = AppGrant.create(site, "network", AppChoice(1, communityId = request.community))
        assertEquals(AppMode.COMMUNITY, grant.mode)
        assertFalse(AppMode.PERSONAL.permits(grant.mode))
        assertEquals(grant, AppGrant.read(grant.encode()))
        val ambiguous = grant.encode().put("space", "space")
        assertTrue(runCatching { AppGrant.read(ambiguous) }.isFailure)
    }

    @Test fun oneWebsiteHasSeparateGrantsForItsBuiltInBrowserAndEachPairedDevice() {
        val site = AppSite.read("https://shop.example")
        val local = AppGrant.create(site, "network", AppChoice(0))
        val first = AppGrant.create(site, "network", AppChoice(1), "11".repeat(16))
        val second = AppGrant.create(site, "network", AppChoice(2), "22".repeat(16))
        val restored = AppBook.read(AppBook().connect(local).connect(first).connect(second).encode())
        assertEquals(local, restored.grant(site.origin, "network"))
        assertEquals(first, restored.grant(site.origin, "network", first.peer))
        assertEquals(second, restored.grant(site.origin, "network", second.peer))
        assertNull(restored.grant("https://other.example", "network", first.peer))
        assertNull(restored.grant(site.origin, "foreign-network", first.peer))
        assertEquals(listOf(second, local), restored.disconnect(first.id).grants)
        val item = PeerInboxItem(checkNotNull(first.peer), "Browser", PeerMessage("33".repeat(16), Long.MAX_VALUE))
        val body = JSONObject().put("format", PEER_WEBSITE_CALL).put("origin", site.origin)
            .put("call", JSONObject().put("id", "test").put("method", "accounts"))
        val call = PeerWebsiteCall.read(item, body)
        assertEquals(call.requestId, PeerWebsiteCall.read(item, body).requestId)
        assertNotEquals(call.requestId, PeerWebsiteCall.read(item.copy(peerId = checkNotNull(second.peer)), body).requestId)
        assertTrue(runCatching { PeerWebsiteCall.read(item, body.put("origin", site.url)) }.isFailure)
    }

    @Test fun websiteCollectibleBallotUsesTheProposalRulesAndDerivesWeightFromExactTypes() {
        fun hash(byte: String) = "0x" + byte.repeat(32)
        val first = hash("42")
        val second = hash("38")
        val communityId = hash("ab")
        val genesis = hash("cd")
        val state = JSONObject().put("tx_hash", hash("ef")).put("index", "0x0")
        val vote = JSONObject().put("communityId", communityId).put("genesis", genesis).put("statePoint", state.outPointBytes())
            .put("operation", "vote").put("proposal", 1).put("choice", "for")
            .put("collectibleTypes", org.json.JSONArray(listOf(first, second)))
        val parsed = AppGovernanceAction.read(vote)
        assertEquals("2", parsed.payload.getString("stake_amount"))
        assertEquals(vote.getJSONArray("collectibleTypes").toString(), parsed.payload.getJSONArray("stake_types").toString())
        assertEquals(parsed, AppGovernanceAction.read(JSONObject(vote.toString()).put("weight", "2")))
        val overflow = org.json.JSONArray((1..17).map { hash(it.toString(16).padStart(2, '0')) })
        for (value in listOf(org.json.JSONArray(), org.json.JSONArray(listOf(first, first)),
            org.json.JSONArray(listOf(first.uppercase())), org.json.JSONArray(listOf(42)), overflow, "not an array")) {
            assertTrue(runCatching { AppGovernanceAction.read(JSONObject(vote.toString()).put("collectibleTypes", value)) }.isFailure)
        }
        assertTrue(runCatching { AppGovernanceAction.read(JSONObject(vote.toString()).put("weight", "1")) }.isFailure)
        assertTrue(runCatching { AppGovernanceAction.read(JSONObject(vote.toString()).apply { remove("collectibleTypes") }) }.isFailure)
        val release = JSONObject(vote.toString()).put("operation", "release").apply { remove("choice") }
        assertTrue(runCatching { AppGovernanceAction.read(release) }.isFailure)

        val reference = JSONObject().put("format", STEM_COMMUNITY_FORMAT).put("genesis", genesis)
            .put("network", hash("11")).put("program", hash("22")).put("seed", "0x" + "01".repeat(36))
        val charter = JSONObject().put("name", "Print studio").put("rules", JSONObject().put("power", JSONObject().put("kind", "capacity")))
        val types = org.json.JSONArray(listOf(first, second))
        val power = JSONObject().put("kind", "collectibles").put("type_hashes", types)
        val proposal = JSONObject().put("id", 1).put("rules", JSONObject().put("power", power))
            .put("decision", JSONObject().put("kind", "resolution"))
        val view = GovernanceSnapshot(JSONObject().put("community_id", communityId).put("community", reference)
            .put("state_point", state).put("charter", charter).put("proposals", org.json.JSONArray(listOf(proposal))), emptyList(),
            listOf(GovernanceAsset(first, "Artist's print", 0, true, "1")), 1, 0)
        val form = parsed.form(view.community, view)
        assertEquals("Artist's print", form.getJSONObject("voting_collectible_labels").getString(first))
        assertFalse(form.getJSONObject("voting_collectible_labels").has(second))
        val want = JSONObject(vote.toString()).put("collectibleTypes", org.json.JSONArray(listOf(hash("99"))))
        assertEquals(GOVERNANCE_COLLECTIBLES_INELIGIBLE,
            runCatching { AppGovernanceAction.read(want).form(view.community, view) }.exceptionOrNull()?.message)
        val propose = JSONObject(vote.toString()).put("operation", "propose").put("title", "Choose art")
            .put("decision", JSONObject().put("kind", "resolution")).apply { remove("proposal"); remove("choice") }
        assertEquals(GOVERNANCE_COLLECTIBLES_RULE,
            runCatching { AppGovernanceAction.read(propose).form(view.community, view) }.exceptionOrNull()?.message)

        val signed = JSONObject().put("chain", "stem").put("genesis", genesis).put("txId", first)
            .put("transaction", "0x12").put("collectibleTypes", types)
        val saved = SavedWebsiteResult("c9ae62be-a621-4460-95a7-bad5a708ed1d", "$second/$genesis", "https://gov.example", 0,
            AppRequestKind.GOVERNANCE, "Choose art", signed.toString())
        val recovered = SavedWebsiteResult.read(saved.encode())
        assertEquals(types.toString(), JSONObject(recovered.result).appVotingCollectibleTypes().toString())
        assertTrue(runCatching {
            val duplicate = signed.put("collectibleTypes", org.json.JSONArray(listOf(first, first)))
            SavedWebsiteResult.read(saved.copy(result = duplicate.toString()).encode())
        }.isFailure)
    }

    @Test fun contractRequestsCarryExactNetworkAndCanonicalWireWithoutSiteResolvedCells() {
        val genesis = "0x" + "ab".repeat(32)
        val header = JSONObject().put("hash", "0x" + "cd".repeat(32)).put("height", 1)
        val valid = JSONObject().put("chain", "stem").put("genesis", genesis).put("transaction", "0x1230")
            .put("headers", org.json.JSONArray().put(header))
        validateAppContract(valid, genesis)
        listOf("chain" to "ckb", "genesis" to ("0x" + "ab".repeat(31) + "cd"), "transaction" to "0x0",
            "transaction" to "0xAB", "cells" to org.json.JSONArray(), "title" to " Spoofed").forEach { (name, value) ->
            assertTrue(runCatching { validateAppContract(JSONObject(valid.toString()).put(name, value), genesis) }.isFailure)
        }
        val duplicate = JSONObject(valid.toString()).put("headers", org.json.JSONArray().put(header).put(header))
        assertTrue(runCatching { validateAppContract(duplicate, genesis) }.isFailure)
    }
}
