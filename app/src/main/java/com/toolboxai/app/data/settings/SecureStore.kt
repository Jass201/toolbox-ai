package com.toolboxai.app.data.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Encrypted storage for secrets (gateway tokens, direct API keys, signing keystore + passwords).
 * Values are encrypted with AES-256-GCM using a non-exportable key held in the Android Keystore.
 * Secrets are never placed in prompts, logs, tool definitions or crash reports.
 */
@Singleton
class SecureStore @Inject constructor(@ApplicationContext private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("secure_store", Context.MODE_PRIVATE)
    private val alias = "toolbox_secure_store_v1"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return c.iv + c.doFinal(plain) // 12-byte IV prefix
    }

    fun decrypt(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return c.doFinal(blob.copyOfRange(12, blob.size))
    }

    fun putString(name: String, value: String?) {
        if (value.isNullOrEmpty()) { prefs.edit().remove(name).apply(); return }
        prefs.edit().putString(name, Base64.getEncoder().encodeToString(encrypt(value.toByteArray()))).apply()
    }

    fun getString(name: String): String? = prefs.getString(name, null)?.let {
        runCatching { String(decrypt(Base64.getDecoder().decode(it))) }.getOrNull()
    }

    fun has(name: String) = prefs.contains(name)

    /** Encrypted file blob (used for the PKCS#12 signing keystore). */
    fun putFile(name: String, bytes: ByteArray) {
        val dir = File(ctx.filesDir, "signing").apply { mkdirs() }
        File(dir, "$name.enc").writeBytes(encrypt(bytes))
    }

    fun getFile(name: String): ByteArray? =
        File(ctx.filesDir, "signing/$name.enc").takeIf { it.exists() }?.let { runCatching { decrypt(it.readBytes()) }.getOrNull() }

    fun deleteFile(name: String) { File(ctx.filesDir, "signing/$name.enc").delete() }

    fun wipe() {
        prefs.edit().clear().apply()
        File(ctx.filesDir, "signing").deleteRecursively()
    }

    companion object {
        const val GATEWAY_TOKEN = "gateway_token"
        const val ANTHROPIC_KEY = "anthropic_key"
        const val BUILDER_TOKEN = "builder_token"
        const val SIGNING_KEYSTORE = "release_keystore"
        const val SIGNING_STORE_PW = "release_store_pw"
        const val SIGNING_KEY_ALIAS = "release_key_alias"
        const val SIGNING_KEY_PW = "release_key_pw"
    }
}
