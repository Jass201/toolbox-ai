package com.jass.ferry

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** One thing to send: a content/file URI, an app's APK files, or text. */
@Serializable
data class Outgoing(val uri: String? = null, val text: String? = null, val appPackage: String? = null)

object Transfers {
    const val CH_TRANSFERS = "transfers"
    const val CH_RECEIVED = "received"
    const val CH_CONNECTION = "connection"

    fun send(ctx: Context, items: List<Outgoing>) {
        if (items.isEmpty()) return
        val batch = File(ctx.cacheDir, "outgoing").apply { mkdirs() }.let { File(it, "${UUID.randomUUID()}.json") }
        batch.writeText(json.encodeToString(items))
        val req = OneTimeWorkRequestBuilder<SendWorker>()
            .setInputData(workDataOf("batch" to batch.absolutePath))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueue(req)
    }

    fun receiveNow(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<ReceiveWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("receive", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    /** Fallback when instant receive is off: look for waiting files every 15 minutes. */
    fun schedulePeriodicCheck(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<ReceiveWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("periodic-receive", ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun displayName(ctx: Context, uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"; var size = -1L
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { i -> c.getString(i)?.let { name = it } }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                }
            }
        }
        return name to size
    }

    fun mimeOf(ctx: Context, uri: Uri, name: String): String =
        ctx.contentResolver.getType(uri) ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    fun peerLabel(devices: List<DeviceInfo>, me: String): String =
        devices.filter { it.id != me }.map { it.name }.ifEmpty { listOf("your PC") }.joinToString(", ")

    fun progressNotification(ctx: Context, id: Int, title: String, text: String, progress: Float?): Notification =
        NotificationCompat.Builder(ctx, CH_TRANSFERS).setSmallIcon(R.drawable.ic_notification).setContentTitle(title).setContentText(text)
            .setOnlyAlertOnce(true).setOngoing(true).setSilent(true)
            .setProgress(100, ((progress ?: 0f) * 100).toInt(), progress == null).build()

    fun notifyDone(ctx: Context, title: String, text: String, intent: Intent? = null, action: Pair<String, Intent>? = null) {
        val b = NotificationCompat.Builder(ctx, CH_RECEIVED).setSmallIcon(R.drawable.ic_notification).setContentTitle(title).setContentText(text).setAutoCancel(true)
        val open = intent ?: Intent(ctx, MainActivity::class.java)
        b.setContentIntent(PendingIntent.getActivity(ctx, title.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        action?.let { (label, i) -> b.addAction(0, label, PendingIntent.getActivity(ctx, label.hashCode() + text.hashCode(), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)) }
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify((System.nanoTime() % Int.MAX_VALUE).toInt(), b.build()) }
    }

    fun openIntent(uri: Uri, mime: String?): Intent =
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime ?: "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
}

class SendWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val app get() = applicationContext as FerryApp
    private val notifId = 1001

    override suspend fun getForegroundInfo() = foreground("Sending…", null)
    private fun foreground(text: String, p: Float?) = ForegroundInfo(notifId, Transfers.progressNotification(applicationContext, notifId, "Ferry", text, p), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun doWork(): Result {
        val batch = inputData.getString("batch")?.let(::File) ?: return Result.failure()
        val items = runCatching { json.decodeFromString<List<Outgoing>>(batch.readText()) }.getOrElse { return Result.failure() }
        runCatching { setForeground(foreground("Preparing…", null)) }
        val (me, devices) = runCatching { app.relay.devices() }.getOrElse { me0 -> return failAll(items, me0.message ?: "Can't reach the relay") }
        if (devices.none { it.id != me }) return failAll(items, "No computer is paired")
        val peer = Transfers.peerLabel(devices, me)
        var sent = 0
        for (item in items) {
            val prepared = runCatching { prepare(item) }.getOrElse { e -> record(item, e.message ?: "Can't read this item", peer); continue }
            val h = HistoryItem(UUID.randomUUID().toString(), "out", prepared.meta.kind, prepared.label, prepared.meta.size, peer, System.currentTimeMillis(), "transferring", mime = prepared.meta.mime)
            app.store.upsert(h)
            var last = 0L
            try {
                app.relay.upload("all", app.relay.sealMeta(prepared.meta), prepared.meta.size, prepared.open) { done ->
                    val now = System.currentTimeMillis()
                    if (now - last > 400) {
                        last = now
                        val p = if (prepared.meta.size > 0) done.toFloat() / prepared.meta.size else 1f
                        app.store.upsert(h.copy(progress = p))
                        setForegroundAsync(foreground("Sending ${prepared.label}", p))
                    }
                }
                app.store.upsert(h.copy(status = "done", progress = 1f)); sent++
            } catch (e: Exception) {
                app.store.upsert(h.copy(status = "failed", error = e.message ?: "Upload failed"))
            } finally { prepared.cleanup() }
        }
        batch.delete()
        if (sent > 0) Transfers.notifyDone(applicationContext, "Sent to $peer", if (sent == 1) "1 item delivered to the relay" else "$sent items delivered to the relay")
        return Result.success()
    }

    private class Prepared(val meta: Meta, val label: String, val open: () -> java.io.InputStream, val cleanup: () -> Unit = {})

    private fun prepare(item: Outgoing): Prepared {
        val ctx = applicationContext
        item.text?.let { t ->
            val bytes = t.toByteArray()
            return Prepared(Meta("text", "Text", "text/plain", bytes.size.toLong(), sentAt = System.currentTimeMillis()), if (t.length > 80) t.take(80) + "…" else t, { bytes.inputStream() })
        }
        item.appPackage?.let { pkg -> return AppPackager.prepare(ctx, pkg).let { a -> Prepared(Meta("app", a.fileName, a.mime, a.file.length(), sentAt = System.currentTimeMillis()), a.label, { a.file.inputStream() }, { a.cleanup() }) } }
        val uri = Uri.parse(item.uri ?: throw IllegalArgumentException("Nothing to send"))
        val (name, size0) = Transfers.displayName(ctx, uri)
        val size = if (size0 >= 0) size0 else ctx.contentResolver.openInputStream(uri)!!.use { s -> var n = 0L; val b = ByteArray(65536); while (true) { val r = s.read(b); if (r < 0) break; n += r }; n }
        val mime = Transfers.mimeOf(ctx, uri, name)
        val kind = if (name.endsWith(".apk", true)) "app" else "file"
        return Prepared(Meta(kind, name, mime, size, sentAt = System.currentTimeMillis()), name,
            { ctx.contentResolver.openInputStream(uri) ?: throw IllegalStateException("$name is no longer available") },
            { runCatching { ctx.revokeUriPermission(ctx.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } })
    }

    private fun record(item: Outgoing, error: String, peer: String) {
        app.store.upsert(HistoryItem(UUID.randomUUID().toString(), "out", if (item.text != null) "text" else "file", item.text?.take(80) ?: item.appPackage ?: item.uri?.substringAfterLast('/') ?: "item", 0, peer, System.currentTimeMillis(), "failed", error = error))
    }

    private fun failAll(items: List<Outgoing>, error: String): Result { items.forEach { record(it, error, "your PC") }; return Result.failure() }
}

class ReceiveWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val app get() = applicationContext as FerryApp
    private val notifId = 1002

    override suspend fun getForegroundInfo() = ForegroundInfo(notifId, Transfers.progressNotification(applicationContext, notifId, "Ferry", "Receiving…", null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun doWork(): Result {
        if (app.store.pairing.value == null) return Result.success()
        val pending = runCatching { app.relay.pending() }.getOrElse { e ->
            if ((e as? RelayException)?.status == 401) app.onUnpaired()
            return Result.retry()
        }
        if (pending.isEmpty()) return Result.success()
        val devices = runCatching { app.relay.devices().second }.getOrDefault(emptyList())
        for (t in pending) {
            if (!app.claim(t.id)) continue
            try { receiveOne(t, devices.firstOrNull { it.id == t.from }?.name ?: "your PC") } finally { app.release(t.id) }
        }
        return Result.success()
    }

    private suspend fun receiveOne(t: TransferInfo, peer: String) {
        val meta = runCatching { app.relay.openMeta(t) }.getOrElse {
            Transfers.notifyDone(applicationContext, "Couldn't read a transfer", "It was encrypted with a different key. Pair again from your PC."); return
        }
        val h = HistoryItem(t.id, "in", meta.kind, meta.name, meta.size, peer, System.currentTimeMillis(), "transferring", mime = meta.mime)
        app.store.upsert(h)
        try {
            if (meta.kind == "text") {
                val out = java.io.ByteArrayOutputStream()
                app.relay.download(t, out) {}
                val text = out.toString(Charsets.UTF_8.name())
                runCatching { applicationContext.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Ferry", text)) }
                app.store.upsert(h.copy(name = text, status = "done", progress = 1f))
                Transfers.notifyDone(applicationContext, "Text from $peer", text.take(200))
            } else {
                runCatching { setForeground(getForegroundInfo()) }
                val uri = saveToDownloads(t, meta) { p -> app.store.upsert(h.copy(progress = p)) }
                app.store.upsert(h.copy(status = "done", progress = 1f, uri = uri.toString()))
                val open = Transfers.openIntent(uri, meta.mime)
                if (meta.kind == "app") Transfers.notifyDone(applicationContext, "App from $peer", meta.name, open, "Install" to open)
                else Transfers.notifyDone(applicationContext, "File from $peer", "${meta.name} · saved to Downloads/Ferry", open)
            }
            app.relay.ack(t.id)
        } catch (e: Exception) {
            app.store.upsert(h.copy(status = "failed", error = e.message ?: "Download failed"))
        }
    }

    /** Decrypts straight into Downloads/Ferry through MediaStore; the entry stays hidden until complete. */
    private fun saveToDownloads(t: TransferInfo, meta: Meta, onProgress: (Float) -> Unit): Uri {
        val resolver = applicationContext.contentResolver
        val safe = meta.name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").take(180).ifBlank { "file" }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safe)
            put(MediaStore.MediaColumns.MIME_TYPE, meta.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Ferry")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("Couldn't create the file in Downloads")
        try {
            var last = 0L
            resolver.openOutputStream(uri, "w")!!.use { out ->
                app.relay.download(t, out) { read ->
                    val now = System.currentTimeMillis()
                    if (now - last > 400) { last = now; onProgress(if (t.size > 0) read.toFloat() / t.size else 0f) }
                }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) { resolver.delete(uri, null, null); throw e }
    }
}
