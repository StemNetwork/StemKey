package org.stem.wallet

import org.junit.Assert.*
import org.junit.Test

class PeerPairingTest {
    private val relay = "https://relay.example"
    private val now = 1900000000L

    @Test fun resumeExchangeAndConfirmTheSameTranscript() {
        val inviter = PeerPairing.start(relay, now)
        val invite = PeerPairing.invite(inviter.invitation, relay, now)
        val joiner = PeerPairing.join(inviter.invitation, relay, now)
        val first = PairSession.read(inviter.copy(reply = joiner.reply).encode())
        val second = PairSession.read(joiner.encode())
        val origin = checkNotNull(PeerPairing.candidate(first, invite))
        val partner = checkNotNull(PeerPairing.candidate(second, invite))
        assertEquals(origin.code, partner.code)
        assertEquals(origin.id, partner.id)
        assertEquals(origin.root, partner.root)
        assertTrue(Regex("[0-9A-F]{4} [0-9A-F]{4}").matches(origin.code))
        assertArrayEquals(PeerPairing.approval(origin, PeerRole.INVITER), PeerPairing.approval(partner, PeerRole.INVITER))
        assertFalse(PeerPairing.approval(origin, PeerRole.INVITER).contentEquals(PeerPairing.approval(partner, PeerRole.JOINER)))
        val replacement = PeerPairing.join(inviter.invitation, relay, now)
        assertNotEquals(origin.id, PeerPairing.candidate(replacement, invite)?.id)
        assertTrue(runCatching { PeerPairing.invite(inviter.invitation, "https://other.example", now) }.isFailure)
        assertTrue(runCatching { PeerPairing.invite(inviter.invitation, relay, now + 600) }.isFailure)
    }

    @Test fun mailboxEnvelopeAuthenticatesDirectionExpiryAndMessageId() {
        val inviter = PeerPairing.start(relay, now)
        val invite = PeerPairing.invite(inviter.invitation, relay, now)
        val joiner = PeerPairing.join(inviter.invitation, relay, now)
        val origin = checkNotNull(PeerPairing.candidate(inviter.copy(reply = joiner.reply), invite))
        val partner = checkNotNull(PeerPairing.candidate(joiner, invite))
        val first = PairedPeer(origin.id, "Partner", origin.root, origin.role)
        val second = PairedPeer(partner.id, "Origin", partner.root, partner.role)
        assertEquals(PeerPairing.inbox(first, first.role.other), PeerPairing.inbox(second, second.role))
        assertNotEquals(PeerPairing.inbox(first, first.role), PeerPairing.inbox(first, first.role.other))
        assertArrayEquals(PeerPairing.closure(first, first.role.other), PeerPairing.closure(second, second.role))
        val message = PeerPairing.newMessage(now)
        val plain = "Proposal contents".toByteArray()
        val wire = PeerPairing.seal(first, message, plain)
        assertArrayEquals(plain, PeerPairing.open(second, message, wire, now))
        assertFalse(wire.toString(Charsets.UTF_8).contains("Proposal contents"))
        assertTrue(runCatching { PeerPairing.open(first, message, wire, now) }.isFailure)
        assertTrue(runCatching { PeerPairing.open(second, message.copy(expires = message.expires - 1), wire, now) }.isFailure)
        assertTrue(runCatching { PeerPairing.open(second, PeerPairing.newMessage(now), wire, now) }.isFailure)
        assertTrue(runCatching { PeerPairing.open(second, message, wire, message.expires) }.isFailure)
        wire[wire.lastIndex] = (wire.last().toInt() xor 1).toByte()
        assertTrue(runCatching { PeerPairing.open(second, message, wire, now) }.isFailure)
    }
}
