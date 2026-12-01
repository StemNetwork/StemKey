package org.stem.wallet

import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object WalletEncryption {
    const val OVERHEAD = 44
    private const val SALT_SIZE = 16
    private const val NONCE_END = 28

    fun seal(plaintext: ByteArray, password: String, domain: ByteArray): ByteArray {
        require(password.length >= 12) { "Use a password of at least 12 characters" }
        val salt = ByteArray(SALT_SIZE).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt))
        cipher.updateAAD(domain)
        check(cipher.iv.size == NONCE_END - SALT_SIZE) { "Invalid encryption nonce" }
        return salt + cipher.iv + cipher.doFinal(plaintext)
    }

    fun open(bytes: ByteArray, password: String, domain: ByteArray, damaged: String): ByteArray {
        require(bytes.size > OVERHEAD) { damaged }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(password, bytes.copyOfRange(0, SALT_SIZE)),
            GCMParameterSpec(128, bytes.copyOfRange(SALT_SIZE, NONCE_END)))
        cipher.updateAAD(domain)
        return try {
            cipher.doFinal(bytes, NONCE_END, bytes.size - NONCE_END)
        } catch (_: AEADBadTagException) {
            error(damaged)
        }
    }

    private fun key(password: String, salt: ByteArray): SecretKeySpec {
        val chars = password.toCharArray()
        val spec = try { PBEKeySpec(chars, salt, 600_000, 256) } finally { chars.fill('\u0000') }
        return try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try { SecretKeySpec(bytes, "AES") } finally { bytes.fill(0) }
        } finally {
            spec.clearPassword()
        }
    }
}
