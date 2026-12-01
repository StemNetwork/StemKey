package org.stem.wallet

import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatchPaymentAvailabilityTest {
    @Test
    fun remainingAmountsUseExactAssetIdentityAndSubtractOtherRecipients() {
        val first = PaymentDraftAsset(PaymentAssetKind.TOKEN, "first")
        val sameSymbol = PaymentDraftAsset(PaymentAssetKind.TOKEN, "different")
        val rows = listOf(
            PaymentDraftRecipient(assets = listOf(first, sameSymbol)),
            PaymentDraftRecipient(assets = listOf(first)),
        )
        val quantities = listOf(listOf(DecimalValue("8"), DecimalValue("20")), listOf(DecimalValue("7")))
        val catalog = listOf(first, sameSymbol).associate { asset ->
            (asset.kind to asset.id) to PaymentAssetOption(asset.kind, asset.id, "TKN", null, decimals = 2)
        }
        val units = mapOf("token:first" to BigInteger.valueOf(1250), "token:different" to BigInteger.valueOf(2600))
        assertEquals(listOf(listOf("5.5", "26"), listOf("4.5")),
            paymentQuantityLimits(rows, quantities, catalog, units, automaticSelection = true))
        assertEquals(listOf(listOf(null, null), listOf(null)),
            paymentQuantityLimits(rows, quantities, catalog, fundedUnits = null, automaticSelection = true))
    }

    @Test
    fun manualCellsRespectReservationsAndTheNativeAssetCatalog() {
        val key = "capped:credit"
        val cells = FundingSnapshot(64, listOf(
            FundingCell("a", "a", BigInteger.ONE, reserved = false, assetKey = key, assetUnits = BigInteger.valueOf(1500)),
            FundingCell("b", "b", BigInteger.ONE, reserved = false, assetKey = key, assetUnits = BigInteger.valueOf(400)),
            FundingCell("pending", "pending", BigInteger.ONE, reserved = true, assetKey = key, assetUnits = BigInteger.valueOf(8000)),
        ))
        val asset = PaymentDraftAsset(PaymentAssetKind.CAPPED, "credit")
        val rows = listOf(PaymentDraftRecipient(assets = listOf(asset)))
        val amounts = listOf(listOf(DecimalValue("3")))
        val catalog = mapOf((asset.kind to asset.id) to PaymentAssetOption(asset.kind, asset.id, "STUDIO", "18", decimals = 2))
        assertEquals(listOf(listOf("18")), paymentQuantityLimits(rows, amounts, catalog,
            cells.paymentAssetUnits(emptyList(), CellSelectionMode.EXACT), automaticSelection = true))
        assertEquals(listOf(listOf("15")), paymentQuantityLimits(rows, amounts, catalog,
            cells.paymentAssetUnits(listOf("a"), CellSelectionMode.EXACT), automaticSelection = false))
        assertEquals(listOf(listOf("4")), paymentQuantityLimits(rows, amounts, catalog,
            cells.paymentAssetUnits(listOf("a"), CellSelectionMode.EXCLUDE), automaticSelection = false))
        assertNull(cells.paymentAssetUnits(listOf("pending"), CellSelectionMode.EXACT))
    }
}
