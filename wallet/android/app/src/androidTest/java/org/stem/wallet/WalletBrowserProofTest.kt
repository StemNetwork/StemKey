package org.stem.wallet

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID

class WalletBrowserProofTest {
    @Test
    fun nativeWalletVerifiesBothBrowserProofsAndReturnsCompatibleProofs() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val encoded = InstrumentationRegistry.getArguments().getString("stemBrowserProofs")
        assumeTrue(!encoded.isNullOrBlank())
        val fixture = JSONObject(Base64.decode(checkNotNull(encoded), Base64.URL_SAFE).toString(Charsets.UTF_8))
        val profile = fixture.getJSONObject("profile")
        val index = fixture.getInt("account")
        val secret = ("abandon ".repeat(11) + "about").toByteArray()
        val android = JSONArray()
        try {
            val account = NativeWallet.json("account", JSONObject().put("profile", profile).put("account_index", index), secret)
            val proofs = fixture.getJSONArray("proofs").objects()
            assertEquals(setOf("ckb", "stem"), proofs.map { it.getJSONObject("claims").getString("chain") }.toSet())
            for (proof in proofs) {
                val claims = proof.getJSONObject("claims")
                val chain = claims.getString("chain")
                assertEquals("Browser and Android signer address on $chain", account.getString(chain), claims.getString("address"))
                val now = Instant.now().epochSecond
                val fresh = JSONObject(claims.toString()).put("issued_at", now).put("expires_at", now + 300)
                    .put("nonce", UUID.randomUUID().toString())
                val result = NativeWallet.json("message_sign", JSONObject().put("profile", profile)
                    .put("account_index", index).put("request", fresh.toString()), secret)
                android.put(result)
            }
            File(instrumentation.targetContext.filesDir, "browser-compatible-android-proofs.json").writeText(android.toString())
            for (proof in proofs) {
                val claims = proof.getJSONObject("claims")
                val input = JSONObject().put("profile", profile).put("proof", proof.toString())
                val verified = NativeWallet.json("message_verify", input).getJSONObject("claims")
                assertEquals(claims.getString("message"), verified.getString("message"))
                assertEquals(claims.optString("origin"), verified.optString("origin"))
                val edited = JSONObject(proof.toString())
                edited.getJSONObject("claims").put("message", claims.getString("message") + " Edited.")
                assertTrue(runCatching { NativeWallet.run("message_verify", input.put("proof", edited.toString())) }.isFailure)
            }
        } finally { secret.fill(0) }
    }
}
