package org.stem.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class DecimalAmountsTest {
    @Test
    fun exactAmountsKeepTheirMeaningAcrossLocales() {
        val input = DecimalInput.edited("128,50000001", Locale.FRANCE)
        assertEquals("128.50000001", input.capacity().canonical)
        assertEquals("128.50000001", input.display(Locale.ENGLISH))
        assertEquals("128,50000001", input.display(Locale.GERMANY))
        assertEquals("128,50000001", input.display(Locale.FRANCE))
        val arabic = Locale.forLanguageTag("ar-EG")
        assertEquals("128.50000001", DecimalInput.edited(input.display(arabic), arabic).capacity().canonical)
        assertEquals("1.25", DecimalInput.edited("１．２５", Locale.SIMPLIFIED_CHINESE).capacity().canonical)
        assertEquals("10", DecimalInput("10.").capacity().canonical)
    }

    @Test
    fun invalidGroupingStaysInvalidAfterLanguageChange() {
        val ambiguous = DecimalInput.edited("1.234", Locale.GERMANY)
        assertEquals("1.234", ambiguous.display(Locale.ENGLISH))
        assertEquals(DecimalProblem.FORMAT, ambiguous.capacity().problem)
        assertNull(ambiguous.capacity().canonical)
        assertEquals(DecimalProblem.FORMAT, DecimalInput.edited("1 250,25", Locale.FRANCE).capacity().problem)
        assertEquals(DecimalProblem.FORMAT, DecimalInput("1e3").capacity().problem)
        assertEquals(DecimalProblem.FORMAT, DecimalInput("1..50").capacity().problem)
    }

    @Test
    fun nativeAndTokenAmountsEnforceTheirExactBoundsAndPrecision() {
        assertEquals("184467440737.09551615", DecimalInput("184467440737.09551615").capacity().canonical)
        assertEquals(DecimalProblem.RANGE, DecimalInput("184467440737.09551616").capacity().problem)
        assertEquals(DecimalProblem.PRECISION, DecimalInput("0.000000001").capacity().problem)
        assertEquals(DecimalProblem.POSITIVE, DecimalInput("0.00").capacity().problem)
        assertEquals("0", DecimalInput("0").capacity(allowZero = true).canonical)
        assertEquals(DecimalValue(), DecimalInput().capacity(allowZero = true))
        assertEquals("3.40282366920938463463374607431768211455",
            DecimalInput("3.40282366920938463463374607431768211455").token(38).canonical)
        assertEquals(DecimalProblem.RANGE, DecimalInput("3.40282366920938463463374607431768211456").token(38).problem)
        assertEquals(DecimalProblem.PRECISION, DecimalInput("1.25").token(0).problem)
        assertEquals(DecimalProblem.RANGE, DecimalInput.edited("1".repeat(400), Locale.ENGLISH).capacity().problem)
    }

    @Test
    fun batchDraftStoresInputLocalesWithoutAddingThemToLedgerRequests() {
        val id = "0x" + "f2".repeat(32)
        val capacity = DecimalInput.edited("200,5", Locale.FRANCE)
        val quantity = DecimalInput.edited("１．２５", Locale.SIMPLIFIED_CHINESE)
        val row = PaymentDraftRecipient("address", capacity, listOf(PaymentDraftAsset(PaymentAssetKind.TOKEN, id, quantity)),
            separateCapacity = true)
        val restored = PaymentDraftRecipient.read(PaymentDraftRecipient.encode(listOf(row))).single()
        assertEquals(row, restored)
        assertEquals("200.5", restored.amount.capacity().canonical)
        assertEquals("1.25", restored.assets.single().amount.token(2).canonical)
        val oldDraft = PaymentRecipient.encode(listOf(PaymentRecipient("address", "12.3",
            listOf(PaymentAsset(PaymentAssetKind.TOKEN, id, "5.25"))))).toString()
        val legacy = PaymentDraftRecipient.read(oldDraft).single()
        assertEquals(DecimalInput("12.3"), legacy.amount)
        assertEquals(DecimalInput("5.25"), legacy.assets.single().amount)
        assertFalse(legacy.separateCapacity)
        val request = PaymentRecipient("address", "200.5", listOf(PaymentAsset(PaymentAssetKind.TOKEN, id, "1.25")),
            separateCapacity = true)
        assertEquals(request, PaymentRecipient.read(PaymentRecipient.encode(listOf(request))).single())
        assertFalse(oldDraft.contains("amount_locale"))
        assertEquals(DecimalInput("0.001"), DecimalInput.Saver.restore("0.001"))
    }
}
