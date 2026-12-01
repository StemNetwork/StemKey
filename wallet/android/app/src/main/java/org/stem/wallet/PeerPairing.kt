package org.stem.wallet

import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal enum class PeerRole(val wire: String) {
    INVITER("inviter"), JOINER("joiner");

    val other get() = if (this == INVITER) JOINER else INVITER
}

internal data class PairSession(
    val role: PeerRole,
    val invitation: String,
    val privateKey: String,
    val reply: String?,
    val localApproved: Boolean = false,
) {
    fun encode() = JSONObject().put("role", role.name).put("invite", invitation).put("key", privateKey)
        .put("reply", reply ?: JSONObject.NULL).put("approved", localApproved)

    companion object {
        fun read(value: JSONObject) = PairSession(PeerRole.valueOf(value.getString("role")), value.getString("invite"),
            value.getString("key"), if (value.isNull("reply")) null else value.getString("reply"), value.getBoolean("approved"))
    }
}

internal data class PairInvite(val code: String, val bytes: ByteArray, val expires: Long, val mailbox: String, val publicKey: ByteArray)

internal data class PairCandidate(val id: String, val code: String, val root: String, val role: PeerRole)

internal class PairedPeer(val id: String, val name: String, val root: String, val role: PeerRole) {
    fun encode() = JSONObject().put("id", id).put("name", name).put("root", root).put("role", role.name)

    companion object {
        fun read(value: JSONObject) = PairedPeer(value.getString("id"), value.getString("name"), value.getString("root"),
            PeerRole.valueOf(value.getString("role")))
    }
}

internal data class PeerMessage(val id: String, val expires: Long) {
    fun encode() = JSONObject().put("id", id).put("expires", expires)

    companion object {
        private val idFormat = Regex("[0-9a-f]{32}")
        fun read(json: JSONObject) = PeerMessage(json.getString("id").also { require(idFormat.matches(it)) }, json.getLong("expires"))
    }
}

internal const val PEER_MESSAGE_LIFETIME = 86_400L
internal const val PEER_CLOSURE_LIFETIME = 30 * PEER_MESSAGE_LIFETIME
internal const val PEER_FRAME_LIMIT = MAX_SPACE_FILE_BYTES + 4096
internal fun peerNow() = Instant.now().epochSecond

internal object PeerPairing {
    private const val PREFIX = "STP1."
    private const val LIFETIME = 600L
    private const val KEY_BYTES = 91
    private const val CODE_BYTES = 8 + 32 + 32 + KEY_BYTES
    private val invalid = "Check the pairing code and relay address."
    private val random = SecureRandom()
    private val base64 = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
    private val codePattern = Regex("STP1\\.[A-Za-z0-9_-]{218}")
    private val p256 by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
    }

    fun start(relay: String, now: Long = peerNow()): PairSession {
        val keys = keys()
        val bytes = ByteBuffer.allocate(CODE_BYTES).putLong(now + LIFETIME).put(randomBytes(32))
            .put(digest(relay.toByteArray())).put(keys.public.encoded).array()
        return PairSession(PeerRole.INVITER, PREFIX + base64.encodeToString(bytes), base64.encodeToString(keys.private.encoded), null)
    }

    fun invite(code: String, relay: String, now: Long = peerNow()): PairInvite {
        require(codePattern.matches(code)) { invalid }
        val bytes = decoder.decode(code.removePrefix(PREFIX))
        require(bytes.size == CODE_BYTES && code == PREFIX + base64.encodeToString(bytes)) { invalid }
        val expires = ByteBuffer.wrap(bytes).long
        require(expires in (now + 1)..(now + LIFETIME + 30)) { "This pairing code has expired." }
        require(MessageDigest.isEqual(bytes.copyOfRange(40, 72), digest(relay.toByteArray()))) { invalid }
        val secret = bytes.copyOfRange(8, 40)
        val mailbox = try { base64.encodeToString(expand(secret, "invite-mailbox")) } finally { secret.fill(0) }
        return PairInvite(code, bytes, expires, mailbox, bytes.copyOfRange(72, bytes.size))
    }

    fun join(code: String, relay: String, now: Long = peerNow()): PairSession {
        val invite = invite(code, relay, now)
        val keys = keys()
        val reply = base64.encodeToString(keys.public.encoded)
        val session = PairSession(PeerRole.JOINER, invite.code, base64.encodeToString(keys.private.encoded), reply)
        candidate(session, invite)
        return session
    }

    fun candidate(session: PairSession, invite: PairInvite): PairCandidate? {
        val reply = session.reply?.let(decoder::decode) ?: return null
        require(reply.size == KEY_BYTES && !reply.contentEquals(invite.publicKey)) { invalid }
        val factory = KeyFactory.getInstance("EC")
        val peerBytes = if (session.role == PeerRole.INVITER) reply else invite.publicKey
        val peer = factory.generatePublic(X509EncodedKeySpec(peerBytes)) as ECPublicKey
        val params = peer.params
        require(peer.encoded.contentEquals(peerBytes) && params.curve == p256.curve && params.order == p256.order &&
            params.generator == p256.generator && params.cofactor == p256.cofactor) { invalid }
        val encoded = decoder.decode(session.privateKey)
        val privateKey = try { factory.generatePrivate(PKCS8EncodedKeySpec(encoded)) } finally { encoded.fill(0) }
        val secret = KeyAgreement.getInstance("ECDH").apply { init(privateKey); doPhase(peer, true) }.generateSecret()
        val extract = try { hmac(digest(invite.bytes + reply), secret) } finally { secret.fill(0) }
        return try {
            PairCandidate(hex(expand(extract, "identity").copyOf(16)),
                hex(expand(extract, "compare").copyOf(4)).uppercase().chunked(4).joinToString(" "),
                base64.encodeToString(expand(extract, "channel-root")), session.role)
        } finally { extract.fill(0) }
    }

    fun approval(candidate: PairCandidate, side: PeerRole) = fromRoot(candidate.root, "approval/${side.wire}")
    fun inbox(peer: PairedPeer, receiver: PeerRole) = base64.encodeToString(fromRoot(peer.root, "mailbox/${receiver.wire}"))
    fun websiteInbox(peer: PairedPeer, receiver: PeerRole) =
        base64.encodeToString(fromRoot(peer.root, "website-mailbox/${receiver.wire}"))
    fun closure(peer: PairedPeer, receiver: PeerRole) = fromRoot(peer.root, "closure/${receiver.wire}")

    fun newMessage(now: Long = peerNow()) = PeerMessage(hex(randomBytes(16)), now + PEER_MESSAGE_LIFETIME)

    fun seal(peer: PairedPeer, message: PeerMessage, plain: ByteArray, website: Boolean = false): ByteArray {
        require(plain.size in 1..(PEER_FRAME_LIMIT - 28)) { "This document is too large to send." }
        val nonce = randomBytes(12)
        return nonce + crypt(Cipher.ENCRYPT_MODE, peer, peer.role.other, message, nonce, plain, website)
    }

    fun open(peer: PairedPeer, message: PeerMessage, frame: ByteArray, now: Long = peerNow(), website: Boolean = false): ByteArray {
        require(message.expires in (now + 1)..(now + PEER_MESSAGE_LIFETIME + 30)) { "This request has expired." }
        require(frame.size in 29..PEER_FRAME_LIMIT) { "Invalid encrypted device request." }
        return crypt(Cipher.DECRYPT_MODE, peer, peer.role, message, frame.copyOfRange(0, 12), frame.copyOfRange(12, frame.size), website)
    }

    private fun keys() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun crypt(mode: Int, peer: PairedPeer, receiver: PeerRole, message: PeerMessage, nonce: ByteArray, bytes: ByteArray,
        website: Boolean): ByteArray {
        val purpose = if (website) "website-message" else "message"
        val domain = if (website) "website/" else ""
        val key = fromRoot(peer.root, "$purpose/${receiver.wire}")
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD("Stem/peer/1/$domain${peer.id}/${receiver.wire}/${message.id}/${message.expires}".toByteArray())
            }.doFinal(bytes)
        } finally { key.fill(0) }
    }

    private fun fromRoot(root: String, purpose: String): ByteArray {
        val raw = decoder.decode(root)
        return try { expand(raw, purpose) } finally { raw.fill(0) }
    }

    private fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)
    private fun digest(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
    private fun expand(key: ByteArray, purpose: String) = hmac(key, "Stem/peer/1/$purpose".toByteArray() + 1.toByte())
    private fun hmac(key: ByteArray, value: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); doFinal(value)
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
