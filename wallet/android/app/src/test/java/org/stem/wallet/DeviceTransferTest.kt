package org.stem.wallet

import org.junit.Assert.*
import org.junit.Test

class DeviceTransferTest {
    private val relay = "https://transfer.example"
    private val now = 1_900_000_000L

    @Test fun invitationIsScopedToItsPurposeAndRelay() {
        val invite = DeviceTransfer.create(TransferKind.WALLET, relay, now)
        assertEquals(103, invite.code.length)
        assertEquals(invite, TransferInvite.read(invite.encode()))
        DeviceTransfer.parse(invite, now).use { assertEquals(now + 600, it.expires) }
        assertTrue(runCatching { DeviceTransfer.parse(invite.copy(relay = "https://other.example"), now) }.isFailure)
        assertTrue(runCatching { DeviceTransfer.parse(invite.copy(kind = TransferKind.PROPOSAL), now) }.isFailure)
        assertTrue(runCatching { DeviceTransfer.parse(invite.copy(kind = TransferKind.CONTRACT), now) }.isFailure)
        assertTrue(runCatching { DeviceTransfer.parse(invite, now + 600) }.isFailure)
        assertTrue(runCatching { DeviceTransfer.parse(invite, now - 31) }.isFailure)
    }

    @Test fun contractTransferAcceptsBothDocumentsWithinTheRelayFrameLimit() {
        val kind = TransferKind.CONTRACT
        val invite = DeviceTransfer.create(kind, relay, now)
        assertTrue(runCatching { DeviceTransfer.parse(invite.copy(kind = TransferKind.PROPOSAL), now) }.isFailure)
        assertTrue(kind.maxPayload + DeviceTransfer.OVERHEAD <= 1024 * 1024 + 4096)
        DeviceTransfer.parse(invite, now).use { channel ->
            val packet = ByteArray(2 * MAX_APP_MESSAGE_BYTES + 120) { (it % 127).toByte() }
            assertArrayEquals(packet, channel.open(channel.seal(packet, now), now))
            assertTrue(runCatching { channel.seal(ByteArray(kind.maxPayload + 1), now) }.isFailure)
        }
    }

    @Test fun payloadAndReceiptBindTheExactCiphertext() {
        val offer = DeviceTransfer.create(TransferKind.PROPOSAL, relay, now)
        val bytes = "Synthetic proposal".toByteArray()
        val frame = DeviceTransfer.parse(offer, now).use { it.seal(bytes, now) }
        val receipt = DeviceTransfer.parse(offer, now).use {
            assertArrayEquals(bytes, it.open(frame, now))
            it.receipt(frame)
        }
        assertEquals(receipt, TransferReceipt.read(receipt.encode()))
        assertFalse(frame.toString(Charsets.UTF_8).contains("Synthetic proposal"))
        DeviceTransfer.parse(offer, now + 601, receipt = true).use {
            val proof = DeviceTransfer.decodeFrame(receipt.proof)
            assertTrue(it.verifies(frame, proof))
            assertTrue(runCatching { it.open(frame, now + 601) }.isFailure)
            frame[frame.lastIndex] = (frame.last().toInt() xor 1).toByte()
            assertFalse(it.verifies(frame, proof))
            assertTrue(runCatching { it.open(frame, now) }.isFailure)
        }
        assertTrue(runCatching { DeviceTransfer.parse(offer, receipt.deadline, receipt = true) }.isFailure)
    }
}
