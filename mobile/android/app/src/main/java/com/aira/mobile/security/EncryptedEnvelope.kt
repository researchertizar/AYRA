package com.aira.mobile.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Authenticated AES-256-GCM envelope encryption (Spec §3, §6.3, §10).
 *
 * - On Android runtime: uses a non-exportable 256-bit `SecretKey` inside `AndroidKeyStore`.
 * - On pure-JVM unit tests (where `AndroidKeyStore` provider is absent): accepts an injected
 *   or ephemeral in-memory `SecretKey` so authenticated AAD tamper tests run directly on JVM.
 * - Envelope format: `v1:<base64url(iv_12B)>:<base64url(ciphertext_with_128bit_tag)>`
 */
class EncryptedEnvelope(
    private val overrideKey: SecretKey? = null
) {
    private val secureRandom = SecureRandom()

    private fun resolveKey(): SecretKey {
        overrideKey?.let { return it }
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    fun encryptText(plaintext: String, associatedScope: String): String {
        val key = resolveKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        if (overrideKey != null) {
            val iv = ByteArray(12).also { secureRandom.nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        } else {
            // AndroidKeyStore enforces randomized IV generation internally
            cipher.init(Cipher.ENCRYPT_MODE, key)
        }
        if (associatedScope.isNotEmpty()) {
            cipher.updateAAD(associatedScope.toByteArray(Charsets.UTF_8))
        }
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(cipher.iv)
        val ctB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(ct)
        return "v1:$ivB64:$ctB64"
    }

    fun decryptText(envelope: String, associatedScope: String): String? {
        if (!envelope.startsWith("v1:")) return null
        val parts = envelope.split(':')
        if (parts.size != 3) return null
        return try {
            val iv = Base64.getUrlDecoder().decode(parts[1])
            val ct = Base64.getUrlDecoder().decode(parts[2])
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, resolveKey(), GCMParameterSpec(TAG_BITS, iv))
            if (associatedScope.isNotEmpty()) {
                cipher.updateAAD(associatedScope.toByteArray(Charsets.UTF_8))
            }
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    fun encryptBytes(raw: ByteArray, associatedScope: String): String {
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        return encryptText(b64, associatedScope)
    }

    fun decryptBytes(envelope: String, associatedScope: String): ByteArray? {
        val b64 = decryptText(envelope, associatedScope) ?: return null
        return try {
            Base64.getUrlDecoder().decode(b64)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "ayra_master_aes_gcm_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128

        fun newJvmTestInstance(): EncryptedEnvelope {
            val kg = KeyGenerator.getInstance("AES").apply { init(256) }
            return EncryptedEnvelope(overrideKey = kg.generateKey())
        }
    }
}
