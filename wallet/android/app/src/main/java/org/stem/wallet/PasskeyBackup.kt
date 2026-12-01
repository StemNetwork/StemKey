package org.stem.wallet

import org.json.JSONObject
import java.nio.ByteBuffer
import java.time.Instant

internal object PasskeyBackup {
    private val header = "STEM-WALLET-PASSKEY-1\n".toByteArray(Charsets.US_ASCII)
    private const val MAX_BINDING = 2048
    const val MAX_BYTES = WalletBackup.MAX_BYTES + 4096

    fun matches(bytes: ByteArray): Boolean = bytes.size >= header.size && header.indices.all { bytes[it] == header[it] }

    fun matches(input: java.io.InputStream): Boolean = header.all { expected -> input.read() == expected.toInt() }

    data class Sealed(val binding: PasskeyBinding, val ciphertext: ByteArray)

    fun parse(data: ByteArray): Sealed {
        require(matches(data) && data.size in (header.size + Int.SIZE_BYTES + 18)..MAX_BYTES) { "Choose a StemKey passkey backup." }
        val sealed = ByteBuffer.wrap(data, header.size, data.size - header.size)
        val length = sealed.int
        require(length in 1..MAX_BINDING && sealed.remaining() - length > 16) { "The passkey backup is damaged." }
        val meta = ByteArray(length).also { sealed.get(it) }
        val binding = PasskeyBinding.read(JSONObject(meta.toString(Charsets.UTF_8)))
        return Sealed(binding, ByteArray(sealed.remaining()).also { sealed.get(it) })
    }

    fun encode(phrase: ByteArray, contents: BackupContents, binding: PasskeyBinding, material: ByteArray,
        savedAt: Instant = Instant.now()): ByteArray =
        WalletBackup.encodePayload(phrase, contents, savedAt) { plain ->
            val meta = binding.encode().toString().toByteArray(Charsets.UTF_8)
            val ciphertext = PasskeyWallet.seal(binding, material, header, plain)
            ByteBuffer.allocate(header.size + Int.SIZE_BYTES + meta.size + ciphertext.size)
                .put(header).putInt(meta.size).put(meta).put(ciphertext).array()
        }

    fun <T> read(sealed: Sealed, material: ByteArray, digest: String, use: (ByteArray, BackupContents, BackupReview) -> T): T {
        val plain = PasskeyWallet.open(sealed.binding, material, header, sealed.ciphertext)
        return try { WalletBackup.readPayload(plain, digest, use = use) } finally { plain.fill(0) }
    }
}
