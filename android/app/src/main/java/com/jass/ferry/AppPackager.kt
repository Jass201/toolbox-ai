package com.jass.ferry

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class InstalledApp(val packageName: String, val label: String, val versionName: String?, val sizeBytes: Long, val isSplit: Boolean, val icon: Drawable?)

@Suppress("DEPRECATION") // int-flag PackageManager overloads: needed for Android 10–12 (minSdk 29)
/** Lists installed apps and packages one for sending: a single .apk, or an .apks bundle for split apps. */
object AppPackager {
    class Packaged(val file: File, val fileName: String, val label: String, val mime: String, val cleanup: () -> Unit)

    fun list(ctx: Context, includeSystem: Boolean): List<InstalledApp> {
        val pm = ctx.packageManager
        val launchable = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName }.toSet()
        return pm.getInstalledApplications(0)
            .filter { it.packageName in launchable && it.packageName != ctx.packageName }
            .filter { includeSystem || (it.flags and ApplicationInfo.FLAG_SYSTEM == 0) || (it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0) }
            .map { ai ->
                val splits = ai.splitSourceDirs.orEmpty()
                val size = (listOf(ai.sourceDir) + splits).sumOf { File(it).length() }
                val version = runCatching { pm.getPackageInfo(ai.packageName, 0).versionName }.getOrNull()
                InstalledApp(ai.packageName, pm.getApplicationLabel(ai).toString(), version, size, splits.isNotEmpty(), runCatching { pm.getApplicationIcon(ai) }.getOrNull())
            }
            .sortedBy { it.label.lowercase() }
    }

    fun prepare(ctx: Context, pkg: String): Packaged {
        val pm = ctx.packageManager
        val ai = pm.getApplicationInfo(pkg, 0)
        val label = pm.getApplicationLabel(ai).toString()
        val version = runCatching { pm.getPackageInfo(pkg, 0).versionName }.getOrNull()
        val base = "${label.replace(Regex("[^\\p{L}\\p{N} ._-]"), "")}${version?.let { " $it" } ?: ""}".trim().ifBlank { pkg }
        val splits = ai.splitSourceDirs.orEmpty()
        if (splits.isEmpty()) {
            // Read the installed APK in place; no copy needed.
            return Packaged(File(ai.sourceDir), "$base.apk", label, "application/vnd.android.package-archive", {})
        }
        // Split APKs: bundle base + splits as .apks (installable with a split-APK installer such as SAI).
        val out = File(ctx.cacheDir, "apps").apply { mkdirs() }.let { File(it, "$base.apks") }
        ZipOutputStream(out.outputStream().buffered()).use { z ->
            (listOf(ai.sourceDir) + splits).forEach { path ->
                val f = File(path)
                z.putNextEntry(ZipEntry(if (path == ai.sourceDir) "base.apk" else f.name))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        return Packaged(out, out.name, label, "application/zip", { out.delete() })
    }
}
