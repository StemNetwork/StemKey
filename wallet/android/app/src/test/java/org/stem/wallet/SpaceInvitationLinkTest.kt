package org.stem.wallet

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SpaceInvitationLinkTest {
    @Test
    fun roundTripsPublicVaultPoliciesAndCommunityReferences() {
        for (format in listOf(SPACE_FORMAT, STEM_SPACE_FORMAT, STEM_COMMUNITY_FORMAT)) {
            val document = JSONObject().put("format", format).put("name", "Atelier 上海")
            assertEquals(document.toString(), SpaceInvitationLink.document(SpaceInvitationLink.encode(document)))
        }
    }

    @Test
    fun roundTripsScopedVaultSpendsAndOnlyAllowsHeightsForStem() {
        val ckb = VaultSpendReference("0x" + "01".repeat(32), "0x" + "02".repeat(32))
        val stem = ckb.copy(chain = RecipientChain.STEM, height = 1234)
        for (reference in listOf(ckb, stem, stem.copy(height = null))) {
            val link = SpaceInvitationLink.encode(reference.encode())
            assertEquals(reference, VaultSpendReference.read(JSONObject(SpaceInvitationLink.document(link))))
        }
        assertTrue(!ckb.encode().has("height"))
        assertTrue(runCatching { VaultSpendReference.read(ckb.encode().put("height", 1)) }.isFailure)
        for (bad in listOf(0, -1, "1234", 1.25, JSONObject.NULL)) {
            assertTrue(runCatching { VaultSpendReference.read(stem.encode().put("height", bad)) }.isFailure)
        }
    }

    @Test
    fun rejectsPrivateProposalsAndAmbiguousLinks() {
        val valid = SpaceInvitationLink.encode(JSONObject().put("format", SPACE_FORMAT))
        for (format in listOf(SPACE_PROPOSAL_FORMAT, STEM_SPACE_PROPOSAL_FORMAT)) {
            val document = JSONObject().put("format", format)
            val payload = Base64.getUrlEncoder().withoutPadding().encodeToString(document.toString().toByteArray())
            assertTrue(runCatching { SpaceInvitationLink.encode(document) }.isFailure)
            assertTrue(runCatching { SpaceInvitationLink.document("stemwallet://space/v1?data=$payload") }.isFailure)
        }
        assertTrue(runCatching { SpaceInvitationLink.document("$valid#other") }.isFailure)
        assertTrue(runCatching { SpaceInvitationLink.document("$valid&data=a") }.isFailure)
    }
}
