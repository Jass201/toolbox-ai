package com.toolboxai.app.builder

import com.toolboxai.app.ai.AiClient
import com.toolboxai.app.ai.Orchestrator
import com.toolboxai.app.ai.Turn
import com.toolboxai.app.di.AppJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class ScreenSpec(val name: String, val purpose: String)

@Serializable
data class AppSpec(
    val appName: String,
    val packageName: String,
    val description: String,
    val screens: List<ScreenSpec> = listOf(ScreenSpec("Home", "Main screen")),
    val permissions: List<String> = emptyList(), // android.permission.* names
    val features: List<String> = emptyList(),
    val versionName: String = "1.0.0",
    val versionCode: Int = 1,
    val template: String = "compose-single-activity",
)

data class Inspection(val errors: List<String>, val warnings: List<String>) { val ok get() = errors.isEmpty() }

/**
 * Generated-code inspection. Generated projects may only use the fixed template dependencies; code that
 * loads/execs code, uses reflection tricks, accesses other apps' data or declares undeclared permissions is rejected.
 */
object CodeInspector {
    private val forbidden = listOf(
        "Runtime.getRuntime" to "executes shell commands", "ProcessBuilder" to "executes processes", "DexClassLoader" to "loads code at runtime",
        "PathClassLoader" to "loads code at runtime", "InMemoryDexClassLoader" to "loads code at runtime", "System.loadLibrary" to "loads native code",
        "System.load(" to "loads native code", "Class.forName" to "reflection", "setAccessible(true)" to "reflection", "su\"" to "root access",
        "AccessibilityService" to "accessibility services are not allowed", "DevicePolicyManager" to "device admin is not allowed",
        "READ_SMS" to "SMS access is not allowed", "SEND_SMS" to "SMS access is not allowed", "READ_CALL_LOG" to "call-log access is not allowed",
        "MANAGE_EXTERNAL_STORAGE" to "broad storage access is not allowed", "WebView.addJavascriptInterface" to "JS bridges are not allowed",
        "addJavascriptInterface" to "JS bridges are not allowed", "TelephonyManager.getDeviceId" to "device identifiers are not allowed",
    )
    val allowedPermissions = setOf("android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE", "android.permission.CAMERA",
        "android.permission.VIBRATE", "android.permission.POST_NOTIFICATIONS", "android.permission.RECORD_AUDIO", "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_FINE_LOCATION", "android.permission.READ_MEDIA_IMAGES", "android.permission.WAKE_LOCK")
    private val pkgRe = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*){1,}$")

    fun inspect(spec: AppSpec, files: Map<String, String>): Inspection {
        val e = mutableListOf<String>(); val w = mutableListOf<String>()
        if (!pkgRe.matches(spec.packageName)) e += "Package name '${spec.packageName}' is invalid"
        if (spec.appName.isBlank() || spec.appName.length > 40) e += "App name must be 1–40 characters"
        spec.permissions.filter { it !in allowedPermissions }.forEach { e += "Permission $it is not allowed in generated apps" }
        files.forEach { (path, content) ->
            if (path.contains("..") || path.startsWith("/")) e += "Unsafe path $path"
            if (path.endsWith(".jar") || path.endsWith(".so") || path.endsWith(".dex")) e += "Binary file $path is not allowed"
            if (path.endsWith(".kt")) {
                forbidden.forEach { (needle, why) -> if (content.contains(needle)) e += "$path: uses $needle ($why)" }
                if (!content.trimStart().startsWith("package ${spec.packageName}")) e += "$path: wrong package declaration"
                val usesNet = Regex("java\\.net\\.|HttpURLConnection|URL\\(").containsMatchIn(content)
                if (usesNet && "android.permission.INTERNET" !in spec.permissions) e += "$path uses the network but INTERNET is not declared"
                if (content.length > 120_000) e += "$path is too large"
            }
            if (path.endsWith(".gradle.kts") && path != "app/build.gradle.kts" && path != "build.gradle.kts" && path != "settings.gradle.kts") e += "Unexpected build script $path"
        }
        if (files.keys.none { it.startsWith("app/src/test/") }) w += "No unit tests generated"
        return Inspection(e.distinct(), w)
    }
}

@Singleton
class ProjectGenerator @Inject constructor(private val ai: AiClient) {

    suspend fun specFrom(description: String, packagePrefix: String): AppSpec {
        val raw = ai.complete("""You design small native Android apps (Kotlin + Jetpack Compose, Material 3, single module, no third-party libraries).
Reply with ONE JSON object: {"appName":"…","packageName":"$packagePrefix.something","description":"…","screens":[{"name":"PascalCase","purpose":"…"}],
"permissions":["android.permission.…"],"features":["…"]}. Allowed permissions: ${CodeInspector.allowedPermissions.joinToString()}. Use 1–5 screens. Request no permission you don't need.""",
            listOf(Turn.text("user", description)), maxTokens = 2000)
        val json = Orchestrator.extractJson(raw) ?: throw IllegalStateException("The AI didn't return a specification")
        return AppJson.decodeFromString(AppSpec.serializer(), json)
    }

    /** Template files (deterministic, known-good) + AI-written screen code. */
    suspend fun generate(spec: AppSpec, onProgress: (String) -> Unit): Map<String, String> {
        val pkgPath = spec.packageName.replace('.', '/')
        val files = LinkedHashMap(Templates.base(spec))
        spec.screens.forEachIndexed { i, s ->
            onProgress("Writing ${s.name} screen (${i + 1}/${spec.screens.size})…")
            val raw = ai.complete("""You write one Jetpack Compose screen file for an Android app. Rules: package ${spec.packageName}.ui; only androidx.compose.*, androidx.compose.material3.*,
androidx.compose.material.icons.*, androidx.lifecycle.*, kotlinx.coroutines.*, java.time.*, kotlin.* imports; no reflection, no networking unless INTERNET is in ${spec.permissions};
state with remember/rememberSaveable or a ViewModel in the same file. The file must define `@Composable fun ${s.name}Screen()`. Make it fully functional, not a mock.
Reply with ONE JSON object: {"code":"<the complete Kotlin file>","test":"<a JUnit4 unit test file for any pure logic in package ${spec.packageName}, or empty>"}""",
                listOf(Turn.text("user", "App: ${spec.appName} — ${spec.description}\nFeatures: ${spec.features.joinToString()}\nScreen ${s.name}: ${s.purpose}")), maxTokens = 12000)
            val o = Orchestrator.extractJson(raw)?.let { AppJson.parseToJsonElement(it).jsonObject } ?: throw IllegalStateException("No code returned for ${s.name}")
            files["app/src/main/java/$pkgPath/ui/${s.name}Screen.kt"] = o.str("code") ?: throw IllegalStateException("No code for ${s.name}")
            o.str("test")?.takeIf { it.isNotBlank() && it.contains("@Test") }?.let { files["app/src/test/java/$pkgPath/${s.name}Test.kt"] = it }
        }
        return files
    }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content

    companion object {
        fun zip(files: Map<String, String>, out: OutputStream) = ZipOutputStream(out).use { z ->
            files.forEach { (p, c) -> z.putNextEntry(ZipEntry(p)); z.write(c.toByteArray()); z.closeEntry() }
        }
        fun writeTo(dir: File, files: Map<String, String>) { dir.deleteRecursively(); files.forEach { (p, c) -> File(dir, p).apply { parentFile?.mkdirs(); writeText(c) } } }
        fun readFrom(dir: File): Map<String, String> = dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).path to it.readText() }
    }
}
