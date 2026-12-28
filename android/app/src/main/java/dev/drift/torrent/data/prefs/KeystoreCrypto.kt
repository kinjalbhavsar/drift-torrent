package dev.drift.torrent.data.prefs

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Thread-safe Android Keystore AES-256-GCM encryption for sensitive settings.
 */
object KeystoreCrypto {
    private const val KEY_ALIAS = "drift_secrets_key_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encryptResult(plaintext: String, aad: String = ""): Result<String> {
        if (plaintext.isEmpty()) return Result.success("")
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            if (aad.isNotEmpty()) {
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
            }
            val iv = cipher.iv
            val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
            "$ivB64:$ctB64"
        }
    }

    data class DecryptOutcome(
        val plaintext: String,
        val usedLegacyFallback: Boolean
    )

    fun decryptWithLegacyFlag(encoded: String, aad: String = ""): Result<DecryptOutcome> {
        if (encoded.isEmpty()) return Result.success(DecryptOutcome("", false))
        if (!encoded.contains(':')) {
            return Result.failure(IllegalArgumentException("Malformed keystore ciphertext"))
        }
        val primary = runCatching {
            val (ivB64, ctB64) = encoded.split(':', limit = 2)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            if (aad.isNotEmpty()) {
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
            }
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }
        if (primary.isSuccess) {
            return Result.success(DecryptOutcome(primary.getOrThrow(), usedLegacyFallback = false))
        }
        val err = primary.exceptionOrNull()
        if (aad.isEmpty() || err !is javax.crypto.AEADBadTagException) {
            return Result.failure(err ?: IllegalStateException("Decryption failed"))
        }
        // Legacy fallback strictly on AEADBadTagException for ciphertexts written before per-field AAD.
        return decryptWithLegacyFlag(encoded, aad = "").map {
            DecryptOutcome(it.plaintext, usedLegacyFallback = true)
        }
    }

    fun decryptResult(encoded: String, aad: String = ""): Result<String> =
        decryptWithLegacyFlag(encoded, aad).map { it.plaintext }

    fun encrypt(plaintext: String, aad: String = ""): String = encryptResult(plaintext, aad).getOrDefault("")
    fun decrypt(encoded: String, aad: String = ""): String = decryptResult(encoded, aad).getOrDefault("")
}
