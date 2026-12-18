package com.toolboxai.app.builder

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import com.toolboxai.app.ai.await
import com.toolboxai.app.data.settings.SecureStore
import com.toolboxai.app.data.settings.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class BuildStatus(
    val id: String,
    val status: String,                 // queued | running | succeeded | failed
    val stage: String? = null,          // validate | lint | test | assemble | verify
    val log: String = "",
    val error: String? = null,
    val artifacts: List<String> = emptyList(), // e.g. ["debug.apk", "release-unsigned.apk"]
    val sha256: Map<String, String> = emptyMap(),
)

/** Client for the TOOLBOX AI build service (see backend/). Projects are built in sandboxed containers. */
@Singleton
class BuildClient @Inject constructor(
    private val http: OkHttpClient,
    private val settings: SettingsRepository,
    private val secure: SecureStore,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun base(): String = settings.current().builderUrl.trimEnd('/').ifBlank { throw IllegalStateException("Set the build service URL in Settings → App Builder") }
    private fun auth(b: Request.Builder) = b.header("Authorization", "Bearer " + (secure.getString(SecureStore.BUILDER_TOKEN) ?: throw IllegalStateException("Build service token missing")))

    suspend fun submit(projectZip: File, spec: AppSpec): String {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("spec", json.encodeToString(AppSpec.serializer(), spec))
            .addFormDataPart("project", "project.zip", projectZip.asRequestBody("application/zip".toMediaType())).build()
        val r = http.newCall(auth(Request.Builder().url(base() + "/v1/builds")).post(body).build()).await()
        r.use { if (!it.isSuccessful) throw IllegalStateException("Build service: ${it.code} ${it.body?.string()?.take(300)}"); return json.decodeFromString(BuildStatus.serializer(), it.body!!.string()).id }
    }

    suspend fun status(id: String): BuildStatus {
        val r = http.newCall(auth(Request.Builder().url(base() + "/v1/builds/$id")).get().build()).await()
        r.use { if (!it.isSuccessful) throw IllegalStateException("Build service: ${it.code}"); return json.decodeFromString(BuildStatus.serializer(), it.body!!.string()) }
    }

    suspend fun download(id: String, artifact: String, target: File, expectedSha256: String?): File {
        val r = http.newCall(auth(Request.Builder().url(base() + "/v1/builds/$id/artifacts/$artifact")).get().build()).await()
        r.use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed: ${resp.code}")
            withContext(Dispatchers.IO) { target.parentFile?.mkdirs(); target.outputStream().use { resp.body!!.byteStream().copyTo(it) } }
        }
        val actual = ApkTools.sha256(target)
        if (expectedSha256 != null && !actual.equals(expectedSha256, true)) { target.delete(); throw SecurityException("Integrity check failed: checksum mismatch for $artifact") }
        return target
    }
}

data class VerifyResult(val verified: Boolean, val schemes: String, val certSha256: List<String>, val errors: List<String>, val packageName: String?, val versionName: String?)

/** On-device signing and verification (apksig). Signing keys never leave this device and are never shown to the AI. */
object ApkTools {
    fun sha256(f: File): String = MessageDigest.getInstance("SHA-256").let { md -> f.inputStream().use { s -> val b = ByteArray(1 shl 16); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }; md.digest().joinToString("") { "%02x".format(it) } }

    fun verify(ctx: Context, apk: File): VerifyResult {
        val r = ApkVerifier.Builder(apk).build().verify()
        val schemes = listOfNotNull("v1".takeIf { r.isVerifiedUsingV1Scheme }, "v2".takeIf { r.isVerifiedUsingV2Scheme }, "v3".takeIf { r.isVerifiedUsingV3Scheme }).joinToString("+")
        val certs = r.signerCertificates.map { c -> MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString(":") { "%02X".format(it) } }
        val info = if (Build.VERSION.SDK_INT >= 33) ctx.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.PackageInfoFlags.of(0))
            else @Suppress("DEPRECATION") ctx.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        return VerifyResult(r.isVerified, schemes, certs, r.errors.map { it.toString() }, info?.packageName, info?.versionName)
    }

    /** Import a PKCS#12 keystore (.p12/.pfx, or a .jks/.keystore created as PKCS12 by modern keytool). */
    fun checkKeystore(bytes: ByteArray, storePw: String, alias: String, keyPw: String): String {
        val ks = KeyStore.getInstance("PKCS12").apply { load(ByteArrayInputStream(bytes), storePw.toCharArray()) }
        val a = alias.ifBlank { ks.aliases().toList().firstOrNull() ?: throw IllegalArgumentException("Keystore has no keys") }
        ks.getKey(a, keyPw.ifBlank { storePw }.toCharArray()) as? PrivateKey ?: throw IllegalArgumentException("No private key for alias '$a'")
        val cert = ks.getCertificate(a) as X509Certificate
        return "${cert.subjectX500Principal.name} · valid until ${cert.notAfter}"
    }

    fun sign(secure: SecureStore, unsigned: File, out: File) {
        val bytes = secure.getFile(SecureStore.SIGNING_KEYSTORE) ?: throw IllegalStateException("No release key configured")
        val storePw = secure.getString(SecureStore.SIGNING_STORE_PW) ?: ""
        val keyPw = secure.getString(SecureStore.SIGNING_KEY_PW)?.ifBlank { null } ?: storePw
        val ks = KeyStore.getInstance("PKCS12").apply { load(ByteArrayInputStream(bytes), storePw.toCharArray()) }
        val alias = secure.getString(SecureStore.SIGNING_KEY_ALIAS)?.ifBlank { null } ?: ks.aliases().toList().first()
        val key = ks.getKey(alias, keyPw.toCharArray()) as PrivateKey
        val chain = ks.getCertificateChain(alias).map { it as X509Certificate }
        val signer = ApkSigner.SignerConfig.Builder("release", key, chain).build()
        ApkSigner.Builder(listOf(signer)).setInputApk(unsigned).setOutputApk(out).setV1SigningEnabled(true).setV2SigningEnabled(true).setV3SigningEnabled(true).setMinSdkVersion(26).build().sign()
    }
}
