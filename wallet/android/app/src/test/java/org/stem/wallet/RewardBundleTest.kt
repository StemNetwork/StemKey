package org.stem.wallet

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RewardBundleTest {
    @Test
    fun importsTheCliRequestOrItsStandaloneEpochArray() {
        val epochs = """[{"epoch":4,"registry":"0x01","committee":"0x02","subjects":[{"kind":"validator"}]}]"""
        val request = """{"recipient":{"args":"0x77"},"payout":42,"epochs":$epochs}"""
        val file = RewardBundle.read(request.byteInputStream())
        assertEquals(file, RewardBundle.parse(epochs))
        assertEquals(1, file.epochs)
        assertEquals(1, file.positions)
        assertEquals(4, JSONArray(file.encodedEpochs).getJSONObject(0).getInt("epoch"))
    }

    @Test
    fun rejectsUnboundedAndEmptyProofInputs() {
        assertThrows(IllegalArgumentException::class.java) { RewardBundle.parse("[]") }
        assertThrows(IllegalArgumentException::class.java) { RewardBundle.parse("""[{"subjects":[]}]""") }
        assertThrows(IllegalArgumentException::class.java) { RewardBundle.parse("""[{"subjects":[{}]}] trailing""") }
        assertThrows(IllegalArgumentException::class.java) {
            RewardBundle.read(ByteArray(512 * 1024 + 1).inputStream())
        }
    }

    @Test
    fun capturesExactRegistryCommitmentsIncludingPositionsRemovedLater() {
        val replay = RewardRegistryReplay(JSONArray("""[
            {"epoch":2,"committee":"first","registry_commitment":"after-bond"},
            {"epoch":3,"committee":"second","registry_commitment":"after-withdraw"},
            {"epoch":4,"committee":"third","registry_commitment":"after-withdraw"}
        ]"""))
        val skipped = JSONObject().put("sequence", 1).put("registry_commitment", "unknown")
        assertThrows(IllegalStateException::class.java) { replay.append(skipped) }
        replay.append(JSONObject("""{"sequence":0,"registry_commitment":"genesis"}"""))
        replay.append(JSONObject("""{
            "sequence":1, "registry_commitment":"after-bond", "registry":"0x12",
            "delegation":{"identity":"position","active":"100"}
        }"""))
        assertFalse(replay.complete)
        replay.append(JSONObject("""{
            "sequence":2, "registry_commitment":"after-withdraw", "registry":"0x13",
            "delegation":{"identity":"position","active":"0"}
        }"""))
        assertTrue(replay.complete)
        assertEquals(3, replay.history.length())
        assertEquals("100", replay.history.getJSONObject(0).getJSONArray("delegations").getJSONObject(0).getString("active"))
        assertEquals(0, replay.history.getJSONObject(1).getJSONArray("delegations").length())
        assertEquals("third", replay.history.getJSONObject(2).getString("committee"))
    }
}
