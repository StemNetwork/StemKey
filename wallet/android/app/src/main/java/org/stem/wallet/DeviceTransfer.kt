package org.stem.wallet

import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal enum class TransferKind(val tag: Byte, val maxPayload: Int) {
    WALLET(1, 1024 * 1024), PROPOSAL(2, MAX_SPACE_FILE_BYTES), CONTRACT(3, 2 * MAX_APP_MESSAGE_BYTES + 2048);
}

internal data class TransferInvite(val kind: TransferKind, val relay: String, val code: String) {
    fun encode() = JSONObject().put("kind", kind.name).put("relay", relay).put("code", code)
    companion object {
        fun read(value: JSONObject) = TransferInvite(TransferKind.valueOf(value.getString("kind")), value.getString("relay"),
            value.getString("code"))
    }
}

internal data class TransferInbox(val invitation: TransferInvite, val frame: String? = null) {
    fun encode() = JSONObject().put("invite", invitation.encode()).put("frame", frame ?: JSONObject.NULL)
    companion object {
        fun read(value: JSONObject) = TransferInbox(TransferInvite.read(value.getJSONObject("invite")),
            if (value.isNull("frame")) null else value.getString("frame"))
    }
}

internal data class TransferDelivery(
    val invitation: TransferInvite,
    val subject: String?,
    val frame: String,
    val uploaded: Boolean = false,
    val received: Boolean = false,
) {
    // Keep the original journal key for wallet and proposal transfers.
    fun encode() = JSONObject().put("invite", invitation.encode()).put("proposal", subject ?: JSONObject.NULL)
        .put("frame", frame).put("uploaded", uploaded).put("received", received)
    companion object {
        fun read(value: JSONObject) = TransferDelivery(TransferInvite.read(value.getJSONObject("invite")),
            if (value.isNull("proposal")) null else value.getString("proposal"), value.getString("frame"),
            value.getBoolean("uploaded"), value.getBoolean("received"))
    }
}

internal data class TransferReceipt(val relay: String, val mailbox: String, val deadline: Long, val proof: String) {
    fun encode() = JSONObject().put("relay", relay).put("mailbox", mailbox).put("deadline", deadline).put("proof", proof)
    companion object {
        fun read(value: JSONObject) = TransferReceipt(value.getString("relay"), value.getString("mailbox"),
            value.getLong("deadline"), value.getString("proof"))
    }
}

internal data class TransferBook(
    val incoming: List<TransferInbox> = emptyList(),
    val outgoing: List<TransferDelivery> = emptyList(),
    val receipts: List<TransferReceipt> = emptyList(),
) {
    fun encode() = JSONObject().put("incoming", incoming.map(TransferInbox::encode).asJson())
        .put("outgoing", outgoing.map(TransferDelivery::encode).asJson()).put("receipts", receipts.map(TransferReceipt::encode).asJson())

    companion object {
        fun read(value: JSONObject) = TransferBook(value.getJSONArray("incoming").objects().map(TransferInbox::read),
            value.getJSONArray("outgoing").objects().map(TransferDelivery::read),
            value.getJSONArray("receipts").objects().map(TransferReceipt::read))
    }
}

internal object DeviceTransfer {
    private const val PREFIX = "STX1."
    private const val LIFETIME = 600L
    private const val TOLERANCE = 30L
    private const val AVAILABLE_RECEIPT = 86_400L
    private const val CONTEXT = 41
    private const val INVITE_BYTES = CONTEXT + 32
    internal const val OVERHEAD = 28
    private val codePattern = Regex("STX1\\.[A-Za-z0-9_-]{98}")
    private val random = SecureRandom()
    private val encoding = Base64.getUrlEncoder().withoutPadding()
    private val decoding = Base64.getUrlDecoder()

    fun encodeFrame(bytes: ByteArray) = encoding.encodeToString(bytes)
    fun decodeFrame(value: String) = decoding.decode(value)

    fun create(kind: TransferKind, relay: String, now: Long = peerNow()): TransferInvite {
        val raw = ByteBuffer.allocate(INVITE_BYTES).put(kind.tag).putLong(now + LIFETIME)
            .put(hash(relay.toByteArray())).put(ByteArray(32).also(random::nextBytes)).array()
        return try { TransferInvite(kind, relay, PREFIX + encodeFrame(raw)) } finally { raw.fill(0) }
    }

    fun parse(invite: TransferInvite, now: Long = peerNow(), receipt: Boolean = false): Channel {
        require(codePattern.matches(invite.code)) { "Enter a valid device transfer code." }
        val raw = decodeFrame(invite.code.removePrefix(PREFIX))
        try {
            require(raw.size == INVITE_BYTES && invite.code == PREFIX + encodeFrame(raw)) { "Invalid device transfer code." }
            val header = ByteBuffer.wrap(raw)
            require(header.get() == invite.kind.tag) { "This code is for a different type of transfer." }
            val expires = header.long
            val deadline = expires + AVAILABLE_RECEIPT
            require(expires in ((now - AVAILABLE_RECEIPT)..(now + LIFETIME + TOLERANCE)) &&
                (if (receipt) deadline else expires) > now) { "This transfer code has expired." }
            require(MessageDigest.isEqual(raw.copyOfRange(9, CONTEXT), hash(invite.relay.toByteArray()))) {
                "Use the same relay as the receiving device."
            }
            val context = raw.copyOf(CONTEXT)
            val secret = raw.copyOfRange(CONTEXT, raw.size)
            val extract = try { hmac(hash(context), secret) } finally { secret.fill(0) }
            return try {
                Channel(invite.kind, invite.relay, expires, deadline,
                    encodeFrame(expand(extract, "mailbox")), context, expand(extract, "payload"), expand(extract, "receipt"))
            } finally { extract.fill(0) }
        } finally { raw.fill(0) }
    }

    internal class Channel(
        val kind: TransferKind,
        val relay: String,
        val expires: Long,
        val receiptDeadline: Long,
        val mailbox: String,
        private val context: ByteArray,
        private val payloadKey: ByteArray,
        private val receiptKey: ByteArray,
    ) : AutoCloseable {
        fun seal(plain: ByteArray, now: Long = peerNow()): ByteArray {
            require(now < expires && plain.size in 1..kind.maxPayload) { "Transfer has expired or the document is too large." }
            val nonce = ByteArray(12).also(random::nextBytes)
            return nonce + cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(plain)
        }

        fun open(frame: ByteArray, now: Long = peerNow()): ByteArray {
            require(now < expires && frame.size in (OVERHEAD + 1)..(kind.maxPayload + OVERHEAD)) {
                "Transfer has expired or the document could not be verified."
            }
            return cipher(Cipher.DECRYPT_MODE, frame.copyOfRange(0, 12)).doFinal(frame, 12, frame.size - 12)
        }

        fun receipt(frame: ByteArray) =
            TransferReceipt(relay, mailbox, receiptDeadline, encodeFrame(hmac(receiptKey, hash(frame))))

        fun verifies(frame: ByteArray, proof: ByteArray) =
            MessageDigest.isEqual(decodeFrame(receipt(frame).proof), proof)

        private fun cipher(mode: Int, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(payloadKey, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(context)
        }

        override fun close() { payloadKey.fill(0); receiptKey.fill(0) }
    }

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun expand(key: ByteArray, use: String) = hmac(key, "Stem/transfer/1/$use".toByteArray() + 1.toByte())
    private fun hmac(key: ByteArray, bytes: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); doFinal(bytes)
    }
}
