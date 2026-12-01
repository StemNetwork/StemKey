package org.stem.wallet

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AssetIdentityTest {
    @Test
    fun seedReadsTheCompleteOutPointAndHandlesHistoricOrMalformedRecords() {
        val hash = "0x" + "b9".repeat(32)
        val point = JSONObject().put("tx_hash", hash).put("index", "0xffffffff")
        assertEquals("$hash:4294967295", AssetSeed.read(point)?.reference)
        for (index in listOf("0x", "0x+1", "0x-1", "0x100000000", "14")) {
            assertNull(AssetSeed.read(point.put("index", index)))
        }
        assertNull(AssetSeed.read(point.put("index", "0x0").put("tx_hash", "0x1234")))
        assertNull(AssetSeed.read(null))
    }

    @Test
    fun metadataLinksKeepTheOriginalHttpsTargetAndRejectOtherSchemesAndCredentials() {
        val target = "https://metadata.example/original%20work?version=2#art"
        assertEquals(target, assetPublisherUrl(target)?.toASCIIString())
        assertEquals(target, assetPublisherUrl("HTTPS" + target.drop(5))?.toASCIIString())
        for (value in listOf("http://metadata.example", "ipfs://bafytest", "javascript:alert(1)",
            "https://person@metadata.example", "https://metadata.example:65536", "https:///path",
            "https://metadata.example/a b")) {
            assertNull(assetPublisherUrl(value))
        }
    }
}
