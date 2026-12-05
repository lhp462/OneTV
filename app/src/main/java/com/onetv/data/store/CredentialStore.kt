package com.onetv.data.store

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
internal data class ServerSecretRecord(
    val password: String = "",
    val accessToken: String = ""
)

@Serializable
internal data class CredentialVaultPayload(
    val servers: Map<String, ServerSecretRecord> = emptyMap(),
    val tmdbApiKey: String = ""
)

/**
 * Hardware-backed Android Keystore (AES-256-GCM) credential vault.
 * Keeps passwords, access tokens, and TMDB API keys encrypted at rest separately from
 * `servers.json` / `player_settings.json`, while gracefully migrating legacy plaintext configs.
 */
internal class CredentialStore(private val storeDir: File) {

    private val vaultFile = File(storeDir, "credentials.vault")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private var cachedVault: CredentialVaultPayload? = null

    @Volatile
    var lastLoadFailed: Boolean = false
        private set

    @Synchronized
    fun loadVault(): CredentialVaultPayload {
        cachedVault?.let { return it }
        if (!vaultFile.exists()) {
            val empty = CredentialVaultPayload()
            cachedVault = empty
            lastLoadFailed = false
            return empty
        }
        val result = runCatching {
            val raw = vaultFile.readBytes()
            val hasEncMagic = raw.size >= MAGIC_ENC.size &&
                raw.sliceArray(0 until MAGIC_ENC.size).contentEquals(MAGIC_ENC)
            val plainBytes = if (hasEncMagic) {
                require(raw.size > MAGIC_ENC.size + GCM_IV_LEN) { "Truncated encrypted vault" }
                val key = getExistingAesKey() ?: error("AndroidKeyStore key unavailable")
                val iv = raw.copyOfRange(MAGIC_ENC.size, MAGIC_ENC.size + GCM_IV_LEN)
                val cipherText = raw.copyOfRange(MAGIC_ENC.size + GCM_IV_LEN, raw.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.doFinal(cipherText)
            } else {
                // Fallback for pure-JVM unit tests or devices without AndroidKeyStore
                raw
            }
            json.decodeFromString<CredentialVaultPayload>(String(plainBytes, Charsets.UTF_8))
        }
        val loaded = result.getOrElse {
            // Do NOT permanently cache empty secrets on a transient Keystore failure;
            // mark lastLoadFailed so unrelated setting saves will not clobber credentials.vault!
            lastLoadFailed = true
            return CredentialVaultPayload()
        }
        lastLoadFailed = false
        cachedVault = loaded
        return loaded
    }

    @Synchronized
    fun saveVault(payload: CredentialVaultPayload, forceOverwriteCorrupt: Boolean = false): Boolean {
        if (lastLoadFailed && !forceOverwriteCorrupt) {
            return false
        }
        return runCatching {
            storeDir.mkdirs()
            if (lastLoadFailed && forceOverwriteCorrupt && vaultFile.exists()) {
                runCatching { vaultFile.copyTo(File(storeDir, "credentials.vault.bak"), overwrite = true) }
            }
            val plainBytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
            val outBytes = runCatching {
                val key = getOrCreateAesKey()
                if (key != null) {
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.ENCRYPT_MODE, key)
                    val iv = cipher.iv
                    require(iv != null && iv.size == GCM_IV_LEN) { "Unexpected GCM IV length: ${iv?.size}" }
                    val encrypted = cipher.doFinal(plainBytes)
                    ByteArray(MAGIC_ENC.size + iv.size + encrypted.size).apply {
                        System.arraycopy(MAGIC_ENC, 0, this, 0, MAGIC_ENC.size)
                        System.arraycopy(iv, 0, this, MAGIC_ENC.size, iv.size)
                        System.arraycopy(encrypted, 0, this, MAGIC_ENC.size + iv.size, encrypted.size)
                    }
                } else {
                    plainBytes
                }
            }.getOrDefault(plainBytes)

            val tmp = File(storeDir, "${vaultFile.name}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(outBytes)
                fos.fd.sync()
            }
            if (!tmp.renameTo(vaultFile)) {
                FileOutputStream(vaultFile).use { fos ->
                    fos.write(outBytes)
                    fos.fd.sync()
                }
                tmp.delete()
            }
            cachedVault = payload
            lastLoadFailed = false
            true
        }.getOrDefault(false)
    }

    private fun getExistingAesKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        ks.getKey(KEY_ALIAS, null) as? SecretKey
    }.getOrNull()

    private fun getOrCreateAesKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@runCatching it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        gen.generateKey()
    }.getOrNull()

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "onetv_cred_aes_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LEN = 12
        private const val GCM_TAG_BITS = 128
        private val MAGIC_ENC = byteArrayOf('O'.code.toByte(), 'T'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
    }
}
