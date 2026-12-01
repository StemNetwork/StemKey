package org.stem.wallet

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val passkeyDomain = Regex("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}")
private val urlBase64 = Regex("[a-zA-Z0-9_-]+")
private val encoder = Base64.getUrlEncoder().withoutPadding()
private val decoder = Base64.getUrlDecoder()
private val random = SecureRandom()

private fun encode64(value: ByteArray) = encoder.encodeToString(value)
private fun decode64(value: String, minimum: Int, maximum: Int = minimum): ByteArray {
    require(value.length <= (maximum * 4 + 2) / 3 && urlBase64.matches(value)) { "Invalid passkey data." }
    return decoder.decode(value).also {
        require(it.size in minimum..maximum && encode64(it) == value) { "Invalid passkey data." }
    }
}

private fun random64(size: Int) = encode64(ByteArray(size).also(random::nextBytes))
private fun sha256(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)

internal data class PasskeyBinding(val rp: String, val credential: String, val salt: String, val nonce: String) {
    init {
        require(rp.length <= 253 && passkeyDomain.matches(rp)) { "Invalid passkey domain." }
        decode64(credential, 1, 1024)
        decode64(salt, 32)
        decode64(nonce, 12)
    }

    fun encode(): JSONObject = JSONObject().put("rp", rp).put("credential", credential).put("salt", salt).put("nonce", nonce)

    companion object {
        fun read(value: JSONObject) = PasskeyBinding(value.getString("rp"), value.getString("credential"),
            value.getString("salt"), value.getString("nonce"))
        fun fresh(rp: String, credential: String) = PasskeyBinding(rp, credential, random64(32), random64(12))
    }
}

internal data class LocalPasskey(val binding: PasskeyBinding, val vault: String, val sealed: String) {
    init {
        require(Regex("[0-9a-f]{64}").matches(vault)) { "Invalid passkey wallet." }
        decode64(sealed, 17, WalletBackup.MAX_PHRASE_BYTES + 16)
    }
    fun encode(): JSONObject = JSONObject().put("version", 1).put("binding", binding.encode()).put("vault", vault).put("sealed", sealed)
    fun ciphertext() = decode64(sealed, 17, WalletBackup.MAX_PHRASE_BYTES + 16)

    companion object {
        fun read(value: JSONObject): LocalPasskey {
            require(value.getInt("version") == 1) { "Invalid passkey record." }
            return LocalPasskey(PasskeyBinding.read(value.getJSONObject("binding")), value.getString("vault"), value.getString("sealed"))
        }
    }
}

internal interface PasskeyProvider {
    suspend fun create(activity: Activity, options: JSONObject): JSONObject?
    suspend fun get(activity: Activity, options: JSONObject): JSONObject?
}

internal object AndroidPasskeys : PasskeyProvider {
    override suspend fun create(activity: Activity, options: JSONObject): JSONObject? = try {
        val credential = CredentialManager.create(activity).createCredential(activity,
            CreatePublicKeyCredentialRequest(options.toString())) as? CreatePublicKeyCredentialResponse
            ?: error("Credential Manager returned an unexpected passkey response.")
        JSONObject(credential.registrationResponseJson)
    } catch (_: CreateCredentialCancellationException) { null }

    override suspend fun get(activity: Activity, options: JSONObject): JSONObject? = try {
        val result = CredentialManager.create(activity).getCredential(activity,
            GetCredentialRequest(listOf(GetPublicKeyCredentialOption(options.toString())))).credential as? PublicKeyCredential
            ?: error("Choose the passkey for this wallet.")
        JSONObject(result.authenticationResponseJson)
    } catch (_: GetCredentialCancellationException) {
        null
    } catch (_: NoCredentialException) {
        error("This passkey isn't available from your credential provider.")
    }
}

internal class PasskeyWallet(private val provider: PasskeyProvider = AndroidPasskeys) {
    val rp: String get() = BuildConfig.WALLET_PASSKEY_RP_ID
    val configured: Boolean get() = rp.isNotEmpty()

    suspend fun enroll(activity: Activity, fingerprint: String, phrase: ByteArray, scope: ByteArray): LocalPasskey? {
        check(configured) { "This build needs a passkey domain." }
        val challenge = random64(32)
        val salt = random64(32)
        val identity = random64(32)
        val options = JSONObject().put("challenge", challenge)
            .put("rp", JSONObject().put("id", rp).put("name", "StemKey"))
            .put("user", JSONObject().put("id", identity).put("name", "StemKey ${identity.take(6)}")
                .put("displayName", "StemKey"))
            .put("pubKeyCredParams", JSONArray().put(JSONObject().put("type", "public-key").put("alg", -7)))
            .put("authenticatorSelection", JSONObject().put("residentKey", "required").put("userVerification", "required"))
            .put("attestation", "none").put("timeout", 60_000)
            .put("extensions", prf(salt))
        val response = provider.create(activity, options) ?: return null
        checkClient(response, challenge, "webauthn.create", origins(activity))
        val binding = PasskeyBinding(rp, response.getString("id"), salt, random64(12))
        checkCredential(response, binding)
        val material = evaluate(activity, binding) ?: return null
        return try { LocalPasskey(binding, fingerprint, encode64(seal(binding, material, scope, phrase))) }
        finally { material.fill(0) }
    }

    suspend fun unlock(activity: Activity, record: LocalPasskey, scope: ByteArray): ByteArray? {
        val material = evaluate(activity, record.binding) ?: return null
        return try { open(record.binding, material, scope, record.ciphertext()) }
        finally { material.fill(0) }
    }

    suspend fun evaluate(activity: Activity, binding: PasskeyBinding): ByteArray? {
        check(configured && binding.rp == rp) { "This file needs the wallet build for its passkey domain." }
        val challenge = random64(32)
        val option = JSONObject().put("rpId", binding.rp).put("challenge", challenge)
            .put("allowCredentials", JSONArray().put(JSONObject().put("type", "public-key").put("id", binding.credential)))
            .put("userVerification", "required").put("timeout", 60_000)
            .put("extensions", prf(binding.salt))
        val response = provider.get(activity, option) ?: return null
        return assertion(response, binding, challenge, origins(activity))
    }

    companion object {
        private fun prf(salt: String) = JSONObject().put("prf", JSONObject().put("eval", JSONObject().put("first", salt)))

        @Suppress("DEPRECATION")
        internal fun origins(context: Context): Set<String> {
            val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            return checkNotNull(info.signingInfo?.apkContentsSigners).mapTo(linkedSetOf()) { signer ->
                "android:apk-key-hash:" + encode64(sha256(signer.toByteArray()))
            }
        }

        private fun checkCredential(result: JSONObject, binding: PasskeyBinding) {
            require(result.getString("type") == "public-key" && result.getString("id") == binding.credential &&
                result.optString("rawId", binding.credential) == binding.credential) { "Choose the passkey for this wallet." }
        }

        private fun checkClient(result: JSONObject, challenge: String, type: String, allowedOrigins: Set<String>) {
            val client = JSONObject(decode64(result.getJSONObject("response").getString("clientDataJSON"), 1, 4096)
                .toString(Charsets.UTF_8))
            require(client.getString("type") == type && client.getString("challenge") == challenge &&
                client.getString("origin") in allowedOrigins && !client.optBoolean("crossOrigin")) { "Passkey verification failed." }
        }

        internal fun assertion(result: JSONObject, binding: PasskeyBinding, challenge: String, origins: Set<String>): ByteArray {
            checkCredential(result, binding)
            checkClient(result, challenge, "webauthn.get", origins)
            val authenticator = decode64(result.getJSONObject("response").getString("authenticatorData"), 37, 8192)
            require(authenticator[32].toInt() and 0x05 == 0x05 && MessageDigest.isEqual(
                authenticator.copyOfRange(0, 32), sha256(binding.rp.toByteArray(Charsets.US_ASCII)))) {
                "The passkey did not verify the user for this wallet."
            }
            val first = result.optJSONObject("clientExtensionResults")?.optJSONObject("prf")
                ?.optJSONObject("results")?.optString("first")?.takeIf(String::isNotEmpty)
                ?: error("This passkey provider does not support encrypted wallet recovery (PRF).")
            return decode64(first, 32)
        }

        fun seal(binding: PasskeyBinding, material: ByteArray, scope: ByteArray, bytes: ByteArray): ByteArray =
            cipher(binding, material, scope, Cipher.ENCRYPT_MODE).doFinal(bytes)

        fun open(binding: PasskeyBinding, material: ByteArray, scope: ByteArray, bytes: ByteArray): ByteArray =
            try { cipher(binding, material, scope, Cipher.DECRYPT_MODE).doFinal(bytes) }
            catch (_: AEADBadTagException) { error("The passkey did not unlock this wallet data.") }

        private fun cipher(binding: PasskeyBinding, material: ByteArray, scope: ByteArray, mode: Int): Cipher {
            require(material.size == 32) { "Invalid passkey encryption material." }
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(decode64(binding.salt, 32), "HmacSHA256"))
            val prk = mac.doFinal(material)
            val key = try {
                mac.init(SecretKeySpec(prk, "HmacSHA256"))
                mac.doFinal("STEM Wallet Passkey Wrap v1\u0001".toByteArray(Charsets.US_ASCII))
            } finally { prk.fill(0) }
            return try {
                Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, decode64(binding.nonce, 12)))
                    updateAAD(scope)
                    updateAAD(JSONArray(listOf(binding.rp, binding.credential, binding.salt)).toString().toByteArray(Charsets.UTF_8))
                }
            } finally { key.fill(0) }
        }
    }
}
