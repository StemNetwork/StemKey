package org.stem.wallet

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class BiometricRecord(val alias: String, val vault: String, val nonce: String, val ciphertext: String) {
    fun encode() = JSONObject().put("alias", alias).put("vault", vault).put("nonce", nonce).put("ciphertext", ciphertext)

    companion object {
        fun read(value: JSONObject) = BiometricRecord(value.getString("alias"), value.getString("vault"),
            value.getString("nonce"), value.getString("ciphertext"))
    }
}

internal class BiometricKeyMissing : IllegalStateException("Set up biometric unlock again using your wallet password.")

internal object BiometricWallet {
    private const val AUTHENTICATOR = BiometricManager.Authenticators.BIOMETRIC_STRONG
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun available(context: Context) = BiometricManager.from(context).canAuthenticate(AUTHENTICATOR) == BiometricManager.BIOMETRIC_SUCCESS

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun delete(alias: String) {
        store().deleteEntry(alias)
    }

    suspend fun enroll(activity: FragmentActivity, alias: String, fingerprint: String, phrase: ByteArray,
        aad: ByteArray): BiometricRecord? {
        require(available(activity)) { "Set up biometrics in Android settings first." }
        val sealed = withContext(Dispatchers.IO) {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true).setInvalidatedByBiometricEnrollment(true)
            if (Build.VERSION.SDK_INT >= 30) {
                spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            } else {
                @Suppress("DEPRECATION")
                spec.setUserAuthenticationValidityDurationSeconds(-1)
            }
            val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(spec.build())
                generateKey()
            }
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        }
        val authenticated = authenticate(activity, sealed, "Enable biometric unlock") ?: return null
        check(authenticated.iv.size == 12) { "Couldn't initialize biometric unlock." }
        authenticated.updateAAD(aad)
        val bytes = authenticated.doFinal(phrase)
        return BiometricRecord(alias, fingerprint, encoder.encodeToString(authenticated.iv), encoder.encodeToString(bytes))
    }

    suspend fun unlock(activity: FragmentActivity, record: BiometricRecord, aad: ByteArray): ByteArray? {
        require(available(activity)) { "Biometric authentication is unavailable. Use your wallet password." }
        val bytes = decoder.decode(record.ciphertext)
        val nonce = decoder.decode(record.nonce)
        require(nonce.size == 12 && bytes.size in 17..(WalletBackup.MAX_PHRASE_BYTES + 16)) { "Invalid biometric record." }
        val opened = withContext(Dispatchers.IO) {
            val key = store().getKey(record.alias, null) as? SecretKey ?: throw BiometricKeyMissing()
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce)) }
        }
        val authenticated = authenticate(activity, opened, "Unlock StemKey") ?: return null
        authenticated.updateAAD(aad)
        return authenticated.doFinal(bytes)
    }

    private suspend fun authenticate(activity: FragmentActivity, cipher: Cipher, title: String): Cipher? =
        suspendCancellableCoroutine { result ->
            val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(authentication: BiometricPrompt.AuthenticationResult) {
                    if (!result.isActive) return
                    val authorized = authentication.cryptoObject?.cipher
                    if (authorized != null) result.resume(authorized)
                    else result.resumeWithException(IllegalStateException("Biometric authentication returned no wallet key."))
                }

                override fun onAuthenticationError(errorCode: Int, error: CharSequence) {
                    if (!result.isActive) return
                    when (errorCode) {
                        BiometricPrompt.ERROR_CANCELED, BiometricPrompt.ERROR_USER_CANCELED, BiometricPrompt.ERROR_NEGATIVE_BUTTON ->
                            result.resume(null)
                        else -> result.resumeWithException(IllegalStateException(error.toString()))
                    }
                }
            })
            result.invokeOnCancellation { activity.runOnUiThread { prompt.cancelAuthentication() } }
            prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle(title)
                .setAllowedAuthenticators(AUTHENTICATOR).setNegativeButtonText("Cancel").build(), BiometricPrompt.CryptoObject(cipher))
        }
}
