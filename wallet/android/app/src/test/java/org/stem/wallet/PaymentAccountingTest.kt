package org.stem.wallet

import java.math.BigInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentAccountingTest {
    @Test
    fun mixedRecipientCapacityComesFromTheActualOrdinaryAndTypedOutputs() {
        val plain = JSONObject().put("kind", "capacity").put("capacity", "20050000000")
        val xudt = JSONObject().put("kind", "token").put("id", "xudt").put("capacity", "14200000000")
        val spore = JSONObject().put("kind", "spore").put("id", "spore").put("capacity", "25000000000")
        val mixed = PaymentRecipientCapacity.read("59250000000", listOf(plain, xudt, spore))
        assertEquals(BigInteger("20050000000"), mixed.plain)
        assertEquals(BigInteger("39200000000"), mixed.carried)
        val mismatched = PaymentRecipientCapacity.read("59250000001", listOf(plain, xudt, spore))
        assertEquals(null, mismatched.plain)
        assertEquals(BigInteger("59250000001"), mismatched.total)
        assertEquals(null, PaymentRecipientCapacity.read("34250000000", listOf(plain, xudt.apply { remove("capacity") })).plain)
        assertEquals(BigInteger("14200000000"), PaymentRecipientCapacity.read("14200000000", listOf(xudt)).carried)
        assertEquals(BigInteger.ZERO, PaymentRecipientCapacity.read("20050000000", listOf(plain)).carried)
    }

    @Test
    fun fundingDetailsSurviveConfirmationAndCheckTheExactCapacity() {
        val point = outPoint("0x${"aa".repeat(32)}", 4)
        val excluded = outPoint("0x${"cb".repeat(32)}", 2).outPointBytes()
        val view = JSONObject().put("amount", "12000000000").put("fee", "500000").put("change", "6799500000")
            .put("inputs", listOf(point).asJson())
            .put("funding_details", JSONObject().put("selection", "exclude").put("maximum", false)
                .put("inputs", listOf(JSONObject().put("capacity", "18800000000").put("typed", true)).asJson())
                .put("excluded", JSONArray(listOf(excluded))))
        val payment = PaymentAccounting.read(view, "beneficiary", "signer", emptyList()) { it }
        val funding = checkNotNull(payment.funding)
        val facts = checkNotNull(funding.details)
        assertEquals(listOf("${point.getString("tx_hash")}:4"), funding.inputOutpoints)
        assertEquals(CellSelectionMode.EXCLUDE, facts.mode)
        assertEquals(listOf(excluded), facts.excluded)
        assertEquals(BigInteger("18800000000"), facts.totalCapacity)
        assertTrue(facts.inputs.single().typed)
        val receipt = Receipt("batch", Action.STEM_BATCH, "beneficiary", "12000000000", "500000", "network",
            "signature", view.getJSONArray("inputs").toString(), 1, paymentAccounting = payment)
        val confirmed = mergeReceiptUpdates(listOf(receipt), listOf(receipt.copy(certified = 2, paymentAccounting = null))).single()
        assertEquals("[]", confirmed.inputs)
        assertEquals(funding, Receipt.read(confirmed.encode()).paymentAccounting?.funding)
        assertThrows(IllegalArgumentException::class.java) { PaymentFunding.read(view.put("change", "6799500001")) }
    }

    @Test
    fun singlePaymentToASecondEncodingOfTheSignerDebitsOnlyTheFee() {
        val inputHash = "0x${"87".repeat(32)}"
        val review = JSONObject().put("amount", "18446744073700000000").put("fee", "120001").put("change", "8000")
            .put("inputs", JSONArray(listOf(JSONObject().put("tx_hash", inputHash).put("index", "0x1a"))))
        val payment = PaymentAccounting.read(review, "legacy-signer", "signer", emptyList()) { "signer" }
        assertEquals(BigInteger("120001"), payment.fee)
        assertEquals(payment.fee, payment.capacityDebit)
        assertEquals(setOf("legacy-signer"), payment.returnsToSigner)
        assertTrue(payment.assetDebits.isEmpty())
        assertEquals(PaymentFunding("8000", listOf("$inputHash:26")), payment.funding)
        val signed = Receipt("single", Action.STEM, "legacy-signer", review.getString("amount"), "120001", "devnet",
            "signed", review.getJSONArray("inputs").toString(), 1, paymentAccounting = payment)
        val confirmed = mergeReceiptUpdates(listOf(signed), listOf(signed.copy(certified = 2, paymentAccounting = null))).single()
        assertTrue(confirmed.transaction.isEmpty())
        assertEquals("[]", confirmed.inputs)
        assertEquals(payment, Receipt.read(confirmed.encode()).paymentAccounting)
    }

    @Test
    fun batchAccountsForExternalOutputsAndGroupsAssetDebitsByIdentity() {
        val first = PaymentAssetOption(PaymentAssetKind.TOKEN, "original-one", "TKN", null, "wrapped-one")
        val second = PaymentAssetOption(PaymentAssetKind.TOKEN, "original-two", "TKN", null, "wrapped-two")
        val spore = PaymentAssetOption(PaymentAssetKind.SPORE, "spore-one", "A cloud", null, "spore-type")
        fun token(asset: PaymentAssetOption, amount: String) = JSONObject()
            .put("kind", "token").put("id", asset.id).put("amount", amount).put("decimals", 2)
        fun row(address: String, capacity: String, vararg assets: JSONObject) = JSONObject()
            .put("recipient", address).put("capacity", capacity).put("outputs", JSONArray(assets.toList()))
        val review = JSONObject().put("fee", "500000").put("change", "0").put("inputs", JSONArray())
            .put("batch", JSONObject().put("recipients", JSONArray(listOf(
                row("destination-1", "20050000000", token(first, "120"), token(second, "50")),
                row("destination-2", "18050000000", token(first, "130"), JSONObject().put("kind", "spore").put("id", spore.id)),
                row("signer-alias", "95000000000", token(first, "2100")),
            ))))
        val payment = PaymentAccounting.read(review, "", "signer", listOf(first, second, spore)) {
            if (it == "signer-alias") "signer" else it
        }
        assertEquals(BigInteger("38100500000"), payment.capacityDebit)
        assertEquals(mapOf("wrapped-one" to "250", "wrapped-two" to "50", "spore-type" to "1"),
            payment.assetDebits.associate { it.asset.typeHash to it.units.toString() })
        assertEquals(first, payment.assets[PaymentAssetKind.TOKEN to first.id])
        assertEquals(setOf("signer-alias"), payment.returnsToSigner)
        val receipt = Receipt("batch", Action.STEM_BATCH, "destination-1", "133100000000", "500000", "devnet",
            "signed", "[]", 1, batch = review.getJSONObject("batch").toString(), paymentAccounting = payment)
        assertEquals(payment, Receipt.read(receipt.encode()).paymentAccounting)
        val older = receipt.encode().apply { getJSONObject("batch_accounting").remove("funding") }
        assertEquals(payment.copy(funding = null), Receipt.read(older).paymentAccounting)
        assertEquals(null, Receipt.read(older.apply { remove("batch_accounting") }).paymentAccounting)
    }
}
