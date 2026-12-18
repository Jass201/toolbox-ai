package com.toolboxai.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.toolboxai.app.BuildConfig
import com.toolboxai.app.ai.await
import com.toolboxai.app.engine.FileIO
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

data class AppUpdate(val versionCode: Int, val notes: String, val apkUrl: String, val sizeBytes: Long, val sha256: String?)

/**
 * Checks the GitHub "latest" release of this app's repository for a newer build and installs it.
 * Android always asks the user to confirm the install; updates keep data because every build is
 * signed with the same key.
 */
@Singleton
class UpdateChecker @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val http: OkHttpClient,
) {
    val currentVersion: Int get() = BuildConfig.VERSION_CODE

    suspend fun check(): AppUpdate? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/tags/latest")
            .header("Accept", "application/vnd.github+json").build()
        http.newCall(req).await().use { r ->
            if (r.code == 404) return@withContext null
            if (!r.isSuccessful) throw IllegalStateException("Update server returned ${r.code}")
            val o = Json.parseToJsonElement(r.body!!.string()).jsonObject
            val body = o["body"]?.jsonPrimitive?.content.orEmpty()
            val version = Regex("versionCode:\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toIntOrNull() ?: return@withContext null
            if (version <= currentVersion) return@withContext null
            val asset = (o["assets"] as? JsonArray)?.map { it.jsonObject }?.firstOrNull { it["name"]?.jsonPrimitive?.content?.endsWith(".apk") == true }
                ?: return@withContext null
            AppUpdate(
                versionCode = version,
                notes = body.lines().drop(1).joinToString("\n").trim(),
                apkUrl = asset["browser_download_url"]!!.jsonPrimitive.content,
                sizeBytes = asset["size"]?.jsonPrimitive?.long ?: -1,
                sha256 = asset["digest"]?.jsonPrimitive?.content?.removePrefix("sha256:"),
            )
        }
    }

    /** Downloads the APK into app storage, verifying size and (when GitHub provides it) the SHA-256 digest. */
    suspend fun download(u: AppUpdate, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.filesDir, "updates").apply { deleteRecursively(); mkdirs() }
        val f = File(dir, "ToolboxAI-${u.versionCode}.apk")
        http.newCall(Request.Builder().url(u.apkUrl).build()).await().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("Download failed (${r.code})")
            val body = r.body!!; val total = body.contentLength().takeIf { it > 0 } ?: u.sizeBytes
            val md = MessageDigest.getInstance("SHA-256")
            f.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(1 shl 16); var done = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); md.update(buf, 0, n); done += n
                        if (total > 0) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
            val digest = md.digest().joinToString("") { "%02x".format(it) }
            if (u.sizeBytes > 0 && f.length() != u.sizeBytes) { f.delete(); throw IllegalStateException("Download incomplete") }
            if (u.sha256 != null && !digest.equals(u.sha256, ignoreCase = true)) { f.delete(); throw SecurityException("Downloaded file failed its integrity check") }
        }
        f
    }

    fun canInstall(): Boolean = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings() {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun install(apk: File) {
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(FileIO.shareableUri(ctx, apk), "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
