package com.jass.ferry

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

@Serializable data class DeviceInfo(val id: String, val name: String, val platform: String, val online: Boolean = false, val lastSeen: Long = 0)
@Serializable data class TransferInfo(val id: String, val from: String, val to: List<String> = emptyList(), val size: Long, val meta: String, val createdAt: Long, val expiresAt: Long = 0)
@Serializable private data class DevicesResponse(val me: String, val devices: List<DeviceInfo>)
@Serializable private data class TransfersResponse(val transfers: List<TransferInfo>)
@Serializable private data class TransferResponse(val transfer: TransferInfo)
@Serializable private data class PairDevice(val id: String, val token: String, val groupId: String)
@Serializable private data class PairResponse(val device: PairDevice)

class RelayException(val status: Int, message: String) : Exception(message)

/** Parsed `ferry://pair?s=&p=&c=&k=` link from the PC's QR code. */
data class PairLink(val server: String, val pairId: String, val code: String, val groupKey: String) {
    companion object {
        fun parse(text: String): PairLink? {
            val u = runCatching { Uri.parse(text.trim()) }.getOrNull() ?: return null
            if (u.scheme != "ferry" || u.host != "pair") return null
            val s = u.getQueryParameter("s"); val p = u.getQueryParameter("p"); val c = u.getQueryParameter("c"); val k = u.getQueryParameter("k")
            if (s.isNullOrBlank() || p.isNullOrBlank() || c.isNullOrBlank() || k.isNullOrBlank()) return null
            if (!s.startsWith("https://") && !s.startsWith("http://")) return null
            return PairLink(s.trimEnd('/'), p, c, k)
        }
    }
}

class Relay(private val pairingProvider: () -> Pairing?) {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(5, TimeUnit.MINUTES).writeTimeout(5, TimeUnit.MINUTES)
        .pingInterval(25, TimeUnit.SECONDS).build()
    private val jsonType = "application/json".toMediaType()

    private fun p() = pairingProvider() ?: throw RelayException(0, "Not paired")
    private fun req(path: String) = Request.Builder().url(p().server + path).header("Authorization", "Bearer ${p().token}")

    private fun Response.check(): Response {
        if (!isSuccessful) {
            val msg = runCatching { json.decodeFromString<JsonObject>(body!!.string())["error"]?.jsonPrimitive?.content }.getOrNull()
            close(); throw RelayException(code, msg ?: "Relay error $code")
        }
        return this
    }

    suspend fun completePairing(link: PairLink, deviceName: String): Pairing = withContext(Dispatchers.IO) {
        val body = json.encodeToString(mapOf("pairId" to link.pairId, "code" to link.code, "deviceName" to deviceName, "platform" to "android")).toRequestBody(jsonType)
        http.newCall(Request.Builder().url(link.server + "/v1/pair/complete").post(body).build()).execute().check().use { r ->
            val d = json.decodeFromString<PairResponse>(r.body!!.string()).device
            Pairing(link.server, d.id, d.token, link.groupKey)
        }
    }

    suspend fun devices(): Pair<String, List<DeviceInfo>> = withContext(Dispatchers.IO) {
        http.newCall(req("/v1/devices").build()).execute().check().use { r -> json.decodeFromString<DevicesResponse>(r.body!!.string()).let { it.me to it.devices } }
    }

    suspend fun pending(): List<TransferInfo> = withContext(Dispatchers.IO) {
        http.newCall(req("/v1/transfers").build()).execute().check().use { r -> json.decodeFromString<TransfersResponse>(r.body!!.string()).transfers }
    }

    suspend fun ack(id: String) = withContext(Dispatchers.IO) { http.newCall(req("/v1/transfers/$id").delete().build()).execute().check().close() }
    suspend fun unpair(id: String) = withContext(Dispatchers.IO) { http.newCall(req("/v1/devices/$id").delete().build()).execute().check().close() }
    suspend fun rename(name: String) = withContext(Dispatchers.IO) {
        http.newCall(req("/v1/devices/me").patch(json.encodeToString(mapOf("name" to name)).toRequestBody(jsonType)).build()).execute().check().close()
    }

    /** Encrypts while uploading; plaintext never touches disk. */
    fun upload(to: String, sealedMeta: String, plainSize: Long, open: () -> InputStream, onProgress: (Long) -> Unit): TransferInfo {
        val key = groupKey()
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = FerryCrypto.encryptedSize(plainSize)
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { open().use { FerryCrypto.encrypt(key, it, sink.outputStream(), onPlainBytes = onProgress) } }
        }
        val r = http.newCall(req("/v1/transfers?to=${Uri.encode(to)}").header("X-Ferry-Meta", sealedMeta).post(body).build()).execute().check()
        return r.use { json.decodeFromString<TransferResponse>(it.body!!.string()).transfer }
    }

    /** Downloads and decrypts into [out]. */
    fun download(t: TransferInfo, out: OutputStream, onProgress: (Long) -> Unit) {
        http.newCall(req("/v1/transfers/${t.id}/content").build()).execute().check().use { r ->
            r.body!!.byteStream().use { FerryCrypto.decrypt(groupKey(), it, out, onProgress) }
        }
    }

    fun openMeta(t: TransferInfo): Meta = json.decodeFromString(FerryCrypto.openMeta(groupKey(), t.meta))
    fun sealMeta(m: Meta): String = FerryCrypto.sealMeta(groupKey(), json.encodeToString(m))
    private fun groupKey(): ByteArray = java.util.Base64.getUrlDecoder().decode(p().groupKey)

    fun socket(listener: WebSocketListener): WebSocket {
        val ws = p().server.replaceFirst("http", "ws") + "/v1/ws"
        return http.newWebSocket(Request.Builder().url(ws).header("Authorization", "Bearer ${p().token}").build(), listener)
    }
}
