package com.jass.ferry

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

@Serializable
data class Pairing(val server: String, val deviceId: String, val token: String, val groupKey: String)

@Serializable
data class Meta(val kind: String, val name: String, val mime: String, val size: Long, val text: String? = null, val sentAt: Long)

@Serializable
data class HistoryItem(
    val id: String,
    val direction: String,          // in | out
    val kind: String,               // file | text | app
    val name: String,
    val size: Long,
    val peer: String,
    val at: Long,
    val status: String,             // queued | transferring | done | failed
    val progress: Float = 0f,
    val uri: String? = null,        // where a received file was saved
    val mime: String? = null,
    val error: String? = null,
)

/**
 * App state: pairing credentials (encrypted with an Android Keystore key), settings and history.
 */
class Store(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("ferry", Context.MODE_PRIVATE)
    private val historyFile = File(ctx.filesDir, "history.json")
    private val alias = "ferry_secrets_v1"

    private val _pairing = MutableStateFlow(loadPairing())
    val pairing: StateFlow<Pairing?> = _pairing
    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<HistoryItem>> = _history

    var deviceName: String
        get() = prefs.getString("device_name", null) ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim()
        set(v) = prefs.edit().putString("device_name", v).apply()
    var instantReceive: Boolean
        get() = prefs.getBoolean("instant", true)
        set(v) = prefs.edit().putBoolean("instant", v).apply()
    var checkUpdates: Boolean
        get() = prefs.getBoolean("check_updates", true)
        set(v) = prefs.edit().putBoolean("check_updates", v).apply()

    val groupKey: ByteArray? get() = _pairing.value?.let { Base64.getUrlDecoder().decode(it.groupKey) }

    fun savePairing(p: Pairing?) {
        if (p == null) prefs.edit().remove("pairing").apply()
        else prefs.edit().putString("pairing", Base64.getEncoder().encodeToString(encrypt(json.encodeToString(p).toByteArray()))).apply()
        _pairing.value = p
    }

    private fun loadPairing(): Pairing? = prefs.getString("pairing", null)?.let {
        runCatching { json.decodeFromString<Pairing>(String(decrypt(Base64.getDecoder().decode(it)))) }.getOrNull()
    }

    @Synchronized
    fun upsert(item: HistoryItem) {
        val list = _history.value.toMutableList()
        val i = list.indexOfFirst { it.id == item.id }
        if (i >= 0) list[i] = item else list.add(0, item)
        _history.value = list.take(300)
        if (item.status == "done" || item.status == "failed") persistHistory()
    }

    fun clearHistory() { _history.value = _history.value.filter { it.status == "transferring" || it.status == "queued" }; persistHistory() }

    private fun persistHistory() = runCatching {
        historyFile.writeText(json.encodeToString(_history.value.filter { it.status == "done" || it.status == "failed" }))
    }

    private fun loadHistory(): List<HistoryItem> = runCatching { json.decodeFromString<List<HistoryItem>>(historyFile.readText()) }.getOrDefault(emptyList())

    // ---- Keystore-backed encryption for the pairing secrets ----
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }
    private fun encrypt(b: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, key()); iv + doFinal(b) }
    private fun decrypt(b: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b.copyOfRange(0, 12))); doFinal(b, 12, b.size - 12) }
}
