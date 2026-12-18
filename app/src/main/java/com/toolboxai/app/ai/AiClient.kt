package com.toolboxai.app.ai

import com.toolboxai.app.data.settings.AiProviderKind
import com.toolboxai.app.data.settings.SecureStore
import com.toolboxai.app.data.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface Part {
    data class Text(val text: String) : Part
    data class Image(val mediaType: String, val base64: String) : Part
}

data class Turn(val role: String, val parts: List<Part>) {
    companion object { fun text(role: String, t: String) = Turn(role, listOf(Part.Text(t))) }
}

class AiException(message: String) : Exception(message)

/**
 * Model-provider abstraction. Two transports:
 *  - GATEWAY (recommended): the app talks to your TOOLBOX AI backend, which holds provider keys server-side.
 *  - ANTHROPIC_DIRECT (developer mode): a user-supplied key stored encrypted on this device.
 * No key ships inside the APK.
 */
@Singleton
class AiClient @Inject constructor(
    private val http: OkHttpClient,
    private val settings: SettingsRepository,
    private val secure: SecureStore,
) {
    suspend fun isConfigured(): Boolean {
        val s = settings.current()
        return when (s.aiProvider) {
            AiProviderKind.GATEWAY -> s.gatewayUrl.startsWith("https://") || s.gatewayUrl.startsWith("http://10.0.2.2")
            AiProviderKind.ANTHROPIC_DIRECT -> secure.has(SecureStore.ANTHROPIC_KEY)
            AiProviderKind.NONE -> false
        }
    }

    suspend fun providerLabel(): String = when (settings.current().aiProvider) {
        AiProviderKind.GATEWAY -> "your TOOLBOX AI gateway"
        AiProviderKind.ANTHROPIC_DIRECT -> "Anthropic (direct)"
        AiProviderKind.NONE -> "no provider"
    }

    suspend fun complete(system: String, turns: List<Turn>, maxTokens: Int = 8000, temperature: Double = 0.2): String = withContext(Dispatchers.IO) {
        val s = settings.current()
        val body = buildJsonObject {
            put("model", s.aiModel)
            put("max_tokens", maxTokens)
            put("temperature", temperature)
            put("system", system)
            put("messages", buildJsonArray {
                turns.filter { it.role == "user" || it.role == "assistant" }.forEach { t ->
                    add(buildJsonObject {
                        put("role", t.role)
                        put("content", buildJsonArray {
                            t.parts.forEach { p ->
                                when (p) {
                                    is Part.Text -> add(buildJsonObject { put("type", "text"); put("text", p.text) })
                                    is Part.Image -> add(buildJsonObject {
                                        put("type", "image")
                                        put("source", buildJsonObject { put("type", "base64"); put("media_type", p.mediaType); put("data", p.base64) })
                                    })
                                }
                            }
                        })
                    })
                }
            })
        }.toString()

        val req = when (s.aiProvider) {
            AiProviderKind.GATEWAY -> Request.Builder().url(s.gatewayUrl.trimEnd('/') + "/v1/ai/messages")
                .header("Authorization", "Bearer " + (secure.getString(SecureStore.GATEWAY_TOKEN) ?: throw AiException("Gateway token missing — add it in Settings → AI")))
            AiProviderKind.ANTHROPIC_DIRECT -> Request.Builder().url("https://api.anthropic.com/v1/messages")
                .header("x-api-key", secure.getString(SecureStore.ANTHROPIC_KEY) ?: throw AiException("API key missing — add it in Settings → AI"))
                .header("anthropic-version", "2023-06-01")
            AiProviderKind.NONE -> throw AiException("No AI provider is configured. Open Settings → AI to connect one.")
        }.post(body.toRequestBody("application/json".toMediaType())).build()

        val resp = http.newCall(req).await()
        resp.use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val msg = runCatching { Json.parseToJsonElement(text).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content }.getOrNull()
                throw AiException(when (r.code) {
                    401, 403 -> "The AI provider rejected the credentials (${r.code})."
                    429 -> "Rate limited by the AI provider. Try again shortly."
                    else -> "AI request failed (${r.code}): ${msg ?: text.take(200)}"
                })
            }
            val o = Json.parseToJsonElement(text).jsonObject
            val content = o["content"] as? JsonArray ?: throw AiException("Unexpected AI response")
            content.mapNotNull { (it as? JsonObject)?.takeIf { b -> b["type"]?.jsonPrimitive?.content == "text" }?.get("text")?.jsonPrimitive?.content }.joinToString("")
        }
    }
}

suspend fun Call.await(): Response = suspendCancellableCoroutine { c ->
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { if (c.isActive) c.resumeWithException(AiException("Network error: ${e.message}")) }
        override fun onResponse(call: Call, response: Response) { c.resume(response) }
    })
    c.invokeOnCancellation { cancel() }
}

@Suppress("unused") private fun JsonObject.arr(k: String) = this[k]?.jsonArray
