package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CouncilBookTest {
    @Test fun communityReferencesSurviveEncryptedBackupsAndStayScopedToTheirDeployment() {
        val ref = JSONObject().put("format", "stem-community-1").put("genesis", hash("01")).put("network", hash("02"))
            .put("program", hash("03")).put("seed", "0x" + "04".repeat(36))
        val imported = GovernanceCommunity.read(JSONObject().put("id", hash("05")).put("name", "Print studio").put("reference", ref))
        val profile = JSONObject().put("stem", JSONObject().put("genesis", hash("01")).put("network", hash("02")))
            .put("governance", JSONObject().put("code_hash", hash("03")))
        assertTrue(imported.belongsTo(profile))
        val book = SpaceBook().withCommunity(imported)
        assertEquals(book, SpaceBook.read(book.encode()))
        val saved = WalletBackup.encode("test fixture".toByteArray(),
            BackupContents(WalletAccounts.initial, emptyList(), null, communities = book.communities), "example backup password")
        WalletBackup.read(saved, "example backup password") { _, contents, preview ->
            assertEquals(1, preview.spaces)
            assertEquals(listOf(imported), contents.communities)
        }
        profile.getJSONObject("governance").put("code_hash", hash("06"))
        assertTrue(!imported.belongsTo(profile))
    }

    @Test fun verifiedSuccessorSurvivesLocalStorageAndEncryptedBackup() {
        val old = space("01", "10")
        val next = space("02", "10")
        val record = CouncilResult(hash("03"), hash("04"), old.id, 120, next.id)
        val book = SpaceBook(listOf(old)).withResult(record, next)
        assertEquals(book, SpaceBook.read(book.encode()))
        assertEquals(book, book.withResult(record, next))

        val saved = WalletBackup.encode("test fixture".toByteArray(), BackupContents(
            WalletAccounts.initial, emptyList(), null, spaces = book.spaces, councilResults = book.councilResults,
        ), "example backup password")
        WalletBackup.read(saved, "example backup password") { _, contents, preview ->
            assertEquals(2, preview.spaces)
            assertEquals(book.spaces.toSet(), contents.spaces.toSet())
            assertEquals(listOf(record), contents.councilResults)
        }
        val differentNetwork = space("02", "11")
        assertTrue(runCatching {
            CouncilResult.readList(JSONArray(listOf(record.encode())), listOf(old, differentNetwork))
        }.isFailure)
        assertTrue(runCatching {
            CouncilResult.readList(JSONArray(listOf(record.encode())), listOf(old, space("02", "10", STEM_SPACE_FORMAT)))
        }.isFailure)
    }

    private fun hash(byte: String) = "0x" + byte.repeat(32)

    private fun space(id: String, network: String, format: String = SPACE_FORMAT) = SharedSpace(hash(id), "ckt1test$id",
        JSONObject().put("format", format).put("genesis", hash(network)).put("council", hash(id)).toString())
}
