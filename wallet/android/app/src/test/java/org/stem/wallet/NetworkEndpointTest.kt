package org.stem.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkEndpointTest {
    @Test
    fun ckbRpcAcceptsHttpsAndPermitsHttpOnlyInDebug() {
        assertEquals("/rpc", ckbRpcUrl("https://ckb.example:443/rpc?chain=mainnet", false)?.path)
        assertNotNull(ckbRpcUrl("http://[::1]:8114/rpc", true))
        assertNull(ckbRpcUrl("http://127.0.0.1:8114", false))
        for (invalid in listOf("ftp://ckb.example", "https://user@ckb.example", "https://ckb.example#fragment",
            "https://ckb.example:0", "https://ckb.example:65536", "https://ckb.example:", "https://ckb.example// bad")) {
            assertNull(invalid, ckbRpcUrl(invalid, true))
        }
    }

    @Test
    fun stemHostAcceptsDnsAndIpWithoutAProtocolOrPort() {
        assertEquals("stem.example.net", stemNodeHost(" stem.example.net "))
        assertEquals("192.0.2.4", stemNodeHost("192.0.2.4"))
        assertEquals("2001:db8::4", stemNodeHost("[2001:db8::4]"))
        assertEquals("::1", stemNodeHost("::1"))
        for (invalid in listOf("https://stem.example", "stem.example:19400", "127.0.0.1:12", "name/path", "stem..example", "[::broken]")) {
            assertNull(invalid, stemNodeHost(invalid))
        }
    }
}
