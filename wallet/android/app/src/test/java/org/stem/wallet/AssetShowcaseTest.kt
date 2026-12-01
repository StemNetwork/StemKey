package org.stem.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class AssetShowcaseTest {
    private val primary = "${id("01")}/${id("02")}"
    private val secondary = "${id("01")}/${id("03")}"
    private val asset = id("04")

    @Test
    fun pinsSurviveRoundTripAndStayInTheirAccountNetworkAndAssetKind() {
        val spore = AssetPin(primary, 0, ShowcaseKind.SPORE, asset)
        val token = spore.copy(kind = ShowcaseKind.TOKEN)
        val otherAccount = spore.copy(account = 1)
        val otherNetwork = spore.copy(network = secondary)
        val before = AssetShowcase().toggle(spore).toggle(token).toggle(otherAccount).toggle(otherNetwork)
        val restored = AssetShowcase.read(before.encode())
        assertEquals(before, restored)

        val after = restored.toggle(spore)
        assertEquals(emptySet<String>(), after.pinned(primary, 0, ShowcaseKind.SPORE))
        assertEquals(setOf(asset), after.pinned(primary, 0, ShowcaseKind.TOKEN))
        assertEquals(setOf(asset), after.pinned(primary, 1, ShowcaseKind.SPORE))
        assertEquals(setOf(asset), after.pinned(secondary, 0, ShowcaseKind.SPORE))
    }

    @Test
    fun legacySporeCoversKeepTheirEncodingAndNewCoversHaveAnIndependentKind() {
        fun webpHeader(marker: Byte) = Base64.getEncoder().encodeToString(
            byteArrayOf(82, 73, 70, 70, 5, 0, 0, 0, 87, 69, 66, 80, marker))
        val spore = webpHeader(1)
        val native = webpHeader(2)
        val original = AssetShowcase().updateCover(primary, ShowcaseKind.SPORE, asset, spore)
        val encoded = original.encode()
        assertFalse(encoded.getJSONArray("covers").getJSONObject(0).has("kind"))
        val migrated = AssetShowcase.read(encoded).updateCover(primary, ShowcaseKind.NATIVE_COLLECTIBLE, asset, native)
        val restored = AssetShowcase.read(migrated.encode())
        assertEquals(spore, restored.cover(primary, ShowcaseKind.SPORE, asset))
        assertEquals(native, restored.cover(primary, ShowcaseKind.NATIVE_COLLECTIBLE, asset))
        assertNull(restored.cover(secondary, ShowcaseKind.NATIVE_COLLECTIBLE, asset))

        val removed = restored.updateCover(primary, ShowcaseKind.NATIVE_COLLECTIBLE, asset, null)
        assertEquals(original, removed)
        assertEquals(encoded.toString(), removed.encode().toString())
    }

    @Test
    fun corruptShowcasePreferencesAreRejected() {
        val pin = AssetPin(primary, 0, ShowcaseKind.SPORE, asset)
        assertThrows(IllegalArgumentException::class.java) { AssetShowcase.read(AssetShowcase(listOf(pin, pin)).encode()) }
        assertThrows(IllegalArgumentException::class.java) {
            AssetShowcase.read(AssetShowcase(covers = listOf(AssetCover(primary, ShowcaseKind.SPORE, asset, "Y29ycnVwdA=="))).encode())
        }
    }

    private fun id(byte: String) = "0x" + byte.repeat(32)
}
