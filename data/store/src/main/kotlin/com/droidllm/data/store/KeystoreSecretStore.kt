package com.droidllm.data.store

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * A [SecretStore] backed by the Android Keystore (`docs/09-remote-providers.md` §4, decision R7).
 *
 * A 256-bit AES key is generated once and kept inside the Keystore — it never leaves it. The secrets
 * are written to a private file as a single AES-GCM blob laid out `[version][12-byte IV][ciphertext]`.
 * GCM authenticates the ciphertext, and a fresh IV is drawn on every write.
 *
 * If the Keystore key becomes unusable (for example the user resets the lock screen and the key is
 * invalidated), the blob can no longer be decrypted. The store then reads as empty rather than
 * crashing: the only thing lost is a re-enterable credential.
 *
 * Reads go through an in-memory cache, so the decrypt happens once per process, not per lookup.
 */
class KeystoreSecretStore(
    context: Context,
    private val file: File = File(context.filesDir, FILE_NAME),
) : SecretStore {

    private val lock = Any()
    private var cache: MutableMap<String, String>? = null

    override fun put(key: String, secret: String?): Unit = synchronized(lock) {
        val map = loaded()
        if (secret.isNullOrBlank()) map.remove(key) else map[key] = secret
        persist(map)
    }

    override fun get(key: String): String? = synchronized(lock) { loaded()[key] }

    private fun loaded(): MutableMap<String, String> = cache ?: read().also { cache = it }

    private fun read(): MutableMap<String, String> {
        if (!file.exists() || file.length() <= HEADER) return mutableMapOf()
        return try {
            val bytes = file.readBytes()
            val iv = bytes.copyOfRange(HEADER - IV_LENGTH, HEADER)
            val message = bytes.copyOfRange(HEADER, bytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
            SecretCodec.decode(String(cipher.doFinal(message), Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "secrets.bin present but could not be decrypted; reading as empty", e)
            mutableMapOf()
        }
    }

    private fun persist(map: Map<String, String>) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val body = cipher.doFinal(SecretCodec.encode(map).toByteArray(Charsets.UTF_8))
        val blob = byteArrayOf(VERSION) + cipher.iv + body
        file.parentFile?.mkdirs()
        // Write to a sibling temp file, flush it to disk, then rename it over secrets.bin. The rename
        // is atomic on the same filesystem, so a crash or a full disk mid-write leaves the previous
        // secrets intact instead of truncating them — a torn write would otherwise lose every stored
        // key at once. Mirrors the downloader's `.part` → move pattern.
        val temp = File(file.parentFile, "$FILE_NAME.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(blob)
                out.flush()
                out.fd.sync()
            }
            if (!temp.renameTo(file)) {
                throw IOException("Could not move the new secret blob into place.")
            }
        } finally {
            // A failed write must not leave the temp file behind to confuse the next run.
            if (temp.exists()) temp.delete()
        }
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        if (file.exists()) {
            Log.w(TAG, "Keystore alias '$ALIAS' missing but secrets.bin exists; generating a new key")
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "KeystoreSecretStore"
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "droidllm_secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val IV_LENGTH = 12
        const val HEADER = 1 + IV_LENGTH
        const val VERSION: Byte = 1
        const val FILE_NAME = "secrets.bin"
    }
}
