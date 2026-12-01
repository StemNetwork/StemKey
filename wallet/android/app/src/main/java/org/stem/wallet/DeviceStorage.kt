package org.stem.wallet

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class DeviceStorage(private val keyName: String, private val unavailable: String, private val maxBytes: Int) {
    @Synchronized private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyName, null) as? SecretKey)?.let { return it }
        check(create) { unavailable }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(keyName, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun seal(bytes: ByteArray, domain: ByteArray): ByteArray {
        require(bytes.size in 1..(maxBytes - OVERHEAD)) { unavailable }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        cipher.updateAAD(domain)
        check(cipher.iv.size == IV_BYTES)
        return cipher.iv + cipher.doFinal(bytes)
    }

    fun open(bytes: ByteArray, domain: ByteArray): ByteArray {
        require(bytes.size in (OVERHEAD + 1)..maxBytes) { unavailable }
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(TAG_BITS, bytes.copyOfRange(0, IV_BYTES)))
            updateAAD(domain)
            doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
        }
    }

    companion object {
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        const val OVERHEAD = IV_BYTES + TAG_BITS / 8
    }
}
