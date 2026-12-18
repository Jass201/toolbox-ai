package com.jass.ferry

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

data class AppUpdate(val versionCode: Int, val apkUrl: String, val sizeBytes: Long, val sha256: String?)

/** Checks the GitHub "latest" release for a newer build. Every build uses the same signing key, so updates keep data. */
class Updates(private val ctx: Context, private val relay: Relay) {
    suspend fun check(): AppUpdate? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/tags/latest").header("Accept", "application/vnd.github+json").build()
        relay.http.newCall(req).execute().use { r ->
            if (r.code == 404) return@withContext null
            if (!r.isSuccessful) throw IllegalStateException("Update server returned ${r.code}")
            val o = json.decodeFromString<JsonObject>(r.body!!.string())
            val body = o["body"]?.jsonPrimitive?.content.orEmpty()
            val version = Regex("versionCode:\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toIntOrNull() ?: return@withContext null
            if (version <= BuildConfig.VERSION_CODE) return@withContext null
            val asset = (o["assets"] as? JsonArray)?.map { it.jsonObject }?.firstOrNull { it["name"]?.jsonPrimitive?.content?.endsWith(".apk") == true } ?: return@withContext null
            AppUpdate(version, asset["browser_download_url"]!!.jsonPrimitive.content, asset["size"]?.jsonPrimitive?.long ?: -1, asset["digest"]?.jsonPrimitive?.content?.removePrefix("sha256:"))
        }
    }

    suspend fun downloadAndInstall(u: AppUpdate, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val dir = File(ctx.filesDir, "updates").apply { deleteRecursively(); mkdirs() }
        val f = File(dir, "Ferry-${u.versionCode}.apk")
        relay.http.newCall(Request.Builder().url(u.apkUrl).build()).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("Download failed (${r.code})")
            val total = r.body!!.contentLength().takeIf { it > 0 } ?: u.sizeBytes
            val md = MessageDigest.getInstance("SHA-256")
            f.outputStream().use { out -> r.body!!.byteStream().use { input ->
                val buf = ByteArray(1 shl 16); var done = 0L
                while (true) { val n = input.read(buf); if (n < 0) break; out.write(buf, 0, n); md.update(buf, 0, n); done += n; if (total > 0) onProgress(done.toFloat() / total) }
            } }
            val digest = md.digest().joinToString("") { "%02x".format(it) }
            if (u.sha256 != null && !digest.equals(u.sha256, true)) { f.delete(); throw SecurityException("Update failed its integrity check") }
        }
        withContext(Dispatchers.Main) { install(f) }
    }

    fun canInstall() = ctx.packageManager.canRequestPackageInstalls()
    fun openInstallSettings() = ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    private fun install(f: File) = ctx.startActivity(Intent(Intent.ACTION_VIEW)
        .setDataAndType(FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f), "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
}
