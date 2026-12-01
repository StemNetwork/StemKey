package org.stem.wallet

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Locale

class PaymentRequestTest {
    @Test
    fun roundTripsEachNetworkWithExactEightDecimalAmounts() {
        for (chain in RecipientChain.entries) {
            val request = PaymentRequest.create(profile, chain, "address1example", "184467440737.09551615")
            val decoded = PaymentRequest.read(request.link())
            assertEquals(request, decoded)
            assertEquals(ULong.MAX_VALUE, decoded.shannons)
            assertEquals("184467440737.09551615", decoded.amount)
            decoded.requireProfile(profile)
        }
        val tiny = PaymentRequest.create(profile, RecipientChain.STEM, "address1example", "0.00000001")
        assertEquals(1uL, PaymentRequest.read(tiny.link()).shannons)
        assertEquals("0.00000001", tiny.amount)
    }

    @Test
    fun rejectsInvalidAmountsAndAmbiguousUriFields() {
        for (amount in listOf("0", "-1", "1e-2", "1,25", "0.000000001", "184467440737.09551616")) {
            assertFalse(runCatching { PaymentRequest.create(profile, RecipientChain.CKB, "addr", amount) }.isSuccess)
        }
        val link = PaymentRequest.create(profile, RecipientChain.CKB, "addr", "1").link()
        for (invalid in listOf("$link&shannons=1", "$link#fragment", link.replace("recipient=addr", "recipient=%61ddr"),
            link.replace("/v1?", "/v0?"), link.replace("shannons=100000000", "shannons=0100000000"))) {
            assertFalse(runCatching { PaymentRequest.read(invalid) }.isSuccess)
        }
    }

    @Test
    fun tokenLinksKeepExactUnitsAndResolveTheTypeBeforeGivingItAnAmount() {
        val ckbType = "0x" + "33".repeat(32)
        val stemType = "0x" + "44".repeat(32)
        val maximum = java.math.BigInteger.ONE.shiftLeft(128).subtract(java.math.BigInteger.ONE)
        for ((chain, type) in listOf(RecipientChain.CKB to ckbType, RecipientChain.STEM to stemType)) {
            val option = PaymentAssetOption(PaymentAssetKind.TOKEN, ckbType, "DUO", null, type, decimals = 18)
            val amount = decimalUnits(maximum.toString(), 18)
            val request = PaymentRequest.createToken(profile, chain, "addr", amount, option)
            val wire = request.link()
            val decoded = PaymentRequest.read(wire)
            assertEquals(type, decoded.token?.typeHash)
            assertEquals(maximum, decoded.token?.units)
            assertEquals(wire, decoded.link())
            assertEquals(request, decoded.bindToken(option))
            assertEquals(amount, decoded.bindToken(option).amount)
            assertFalse(runCatching { decoded.bindToken(option.copy(typeHash = if (type == ckbType) stemType else ckbType)) }.isSuccess)
            assertFalse(runCatching { PaymentRequest.read(wire.replace(maximum.toString(), maximum.add(java.math.BigInteger.ONE).toString())) }.isSuccess)
            assertFalse(runCatching { PaymentRequest.read("$wire&symbol=DUO") }.isSuccess)
        }
    }

    @Test
    fun aRequestUsesTheGenesisOfItsOwnLedger() {
        val ckb = PaymentRequest.create(profile, RecipientChain.CKB, "addr", "1")
        val stem = PaymentRequest.create(profile, RecipientChain.STEM, "addr", "1")
        val anotherStem = JSONObject(profile.toString()).put("stem", network("33"))
        ckb.requireProfile(anotherStem)
        assertFalse(runCatching { stem.requireProfile(anotherStem) }.isSuccess)
        val anotherCkb = JSONObject(profile.toString()).put("ckb", network("44"))
        stem.requireProfile(anotherCkb)
        assertFalse(runCatching { ckb.requireProfile(anotherCkb) }.isSuccess)
    }

    @Test
    fun readsLocalizedInputWithoutChangingTheExactWireAmount() {
        val french = Locale.forLanguageTag("fr-FR")
        val chinese = Locale.forLanguageTag("zh-Hans")
        val arabic = Locale.forLanguageTag("ar-EG")
        val text = "184467440737,09551615"
        val canonical = canonicalRequestAmount(text, french)
        assertEquals(text, localizedDecimal(canonical, french))
        val amount = PaymentRequest.create(profile, RecipientChain.CKB, "addr", canonical)
        assertEquals(ULong.MAX_VALUE, PaymentRequest.read(amount.link()).shannons)
        assertEquals("1.25", canonicalRequestAmount("１．２５", chinese))
        assertEquals("1.25", canonicalRequestAmount(localizedDecimal("1.25", arabic), arabic))
        assertFalse(runCatching { canonicalRequestAmount("1.234", Locale.GERMANY) }.isSuccess)
        assertFalse(runCatching { canonicalRequestAmount("1 250,5", french) }.isSuccess)
    }

    private fun network(byte: String) = JSONObject().put("genesis", "0x" + byte.repeat(32))
    private val profile = JSONObject().put("ckb", network("11")).put("stem", network("22"))
}
