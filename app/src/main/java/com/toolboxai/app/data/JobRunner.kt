package com.toolboxai.app.data

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.toolboxai.app.R
import com.toolboxai.app.ToolboxApp
import com.toolboxai.app.data.db.JobDao
import com.toolboxai.app.data.db.JobEntity
import com.toolboxai.app.data.settings.SettingsRepository
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.Value
import com.toolboxai.app.miniapp.MiniApp
import com.toolboxai.app.miniapp.RunResult
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Runs tools in the foreground (interactive) or via WorkManager (persistent background jobs), recording every run in Activity. */
@Singleton
class JobRunner @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val tools: ToolRepository,
    private val jobs: JobDao,
    private val settings: SettingsRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun kindOf(app: MiniApp): String = when {
        app.kind == "workflow" -> "workflow"
        app.steps.any { it.operation.startsWith("video.") || it.operation.startsWith("audio.") || it.operation.startsWith("media.") } -> "media"
        app.steps.any { it.operation.startsWith("doc.") || it.operation.startsWith("pdf.") || it.operation.startsWith("image.convert") } -> "conversion"
        else -> "tool"
    }

    suspend fun runInteractive(
        app: MiniApp, inputs: Map<String, Value>, granted: Set<Capability>,
        confirm: suspend (String, List<Pair<String, Value>>) -> Boolean,
        onStep: (List<com.toolboxai.app.miniapp.StepLog>) -> Unit, onProgress: (Float) -> Unit,
    ): RunResult {
        val jobId = UUID.randomUUID().toString()
        val job = JobEntity(jobId, app.name, kindOf(app), "running", toolId = app.id, inputJson = ValueCodec.encodeMap(inputs))
        jobs.upsert(job)
        var last = 0L
        val result = try {
            tools.runtime.run(app, inputs, granted, tools.limits(), jobId, settings.current().defaultFolderUri?.let(Uri::parse), confirm, onStep) { p ->
                onProgress(p)
                val now = System.currentTimeMillis()
                if (now - last > 750) { last = now; scope.launch { jobs.progress(jobId, p) } }
            }
        } catch (e: CancellationException) {
            jobs.upsert(job.copy(status = "cancelled", finishedAt = System.currentTimeMillis())); throw e
        }
        jobs.upsert(job.copy(status = if (result.ok) "succeeded" else "failed", progress = 1f, finishedAt = System.currentTimeMillis(),
            outputUris = result.producedFiles.joinToString("\n"), error = result.error))
        return result
    }

    /** Enqueue a persistent background job. Confirmation steps must have been approved by the user beforehand. */
    suspend fun enqueue(app: MiniApp, inputs: Map<String, Value>, granted: Set<Capability>, preApproved: Boolean, retryOf: String? = null): String {
        val jobId = UUID.randomUUID().toString()
        val req = OneTimeWorkRequestBuilder<ToolWorker>()
            .setInputData(workDataOf("jobId" to jobId, "toolId" to app.id, "preApproved" to preApproved, "granted" to granted.joinToString(",") { it.name }))
            .addTag("tool-job").build()
        jobs.upsert(JobEntity(jobId, app.name, kindOf(app), "queued", toolId = app.id, inputJson = ValueCodec.encodeMap(inputs), workId = req.id.toString()))
        // store the definition for the worker (built-ins aren't in the DB)
        java.io.File(ctx.filesDir, "jobs").mkdirs()
        java.io.File(ctx.filesDir, "jobs/$jobId.json").writeText(tools.toJson(app))
        WorkManager.getInstance(ctx).enqueueUniqueWork(jobId, ExistingWorkPolicy.KEEP, req)
        return jobId
    }

    suspend fun cancel(job: JobEntity) {
        job.workId?.let { WorkManager.getInstance(ctx).cancelWorkById(UUID.fromString(it)) }
        jobs.upsert(job.copy(status = "cancelled", finishedAt = System.currentTimeMillis()))
    }

    suspend fun retry(job: JobEntity): String? {
        val (app, entity) = job.toolId?.let { tools.load(it) } ?: return null
        val granted = entity?.grantedPermissions?.split(',')?.mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }?.toSet()
            ?: app.permissions.mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet()
        return enqueue(app, ValueCodec.decodeMap(job.inputJson), granted, preApproved = false, retryOf = job.id)
    }
}

@HiltWorker
class ToolWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val tools: ToolRepository,
    private val jobs: JobDao,
    private val settings: SettingsRepository,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val jobId = inputData.getString("jobId") ?: return Result.failure()
        val job = jobs.get(jobId) ?: return Result.failure()
        val defFile = java.io.File(applicationContext.filesDir, "jobs/$jobId.json")
        val app = runCatching { tools.parse(defFile.readText()) }.getOrElse { jobs.upsert(job.copy(status = "failed", error = "Tool definition missing")); return Result.failure() }
        val granted = inputData.getString("granted").orEmpty().split(',').mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet()
        val preApproved = inputData.getBoolean("preApproved", false)
        runCatching { setForeground(foregroundInfo(job.name, 0f)) }
        jobs.upsert(job.copy(status = "running", startedAt = System.currentTimeMillis()))
        var last = 0L
        val result = try {
            tools.runtime.run(app, ValueCodec.decodeMap(job.inputJson), granted, tools.limits(), jobId,
                settings.current().defaultFolderUri?.let(Uri::parse), confirm = { _, _ -> preApproved }) { p ->
                val now = System.currentTimeMillis()
                if (now - last > 1000) { last = now; setProgressAsync(workDataOf("p" to p)); runCatching { setForegroundAsync(foregroundInfo(job.name, p)) } }
            }
        } catch (e: CancellationException) {
            jobs.upsert(job.copy(status = "cancelled", finishedAt = System.currentTimeMillis())); throw e
        } finally { defFile.delete() }
        jobs.upsert(job.copy(status = if (result.ok) "succeeded" else "failed", progress = 1f, finishedAt = System.currentTimeMillis(),
            outputUris = result.producedFiles.joinToString("\n"), error = result.error))
        return if (result.ok) Result.success() else Result.failure()
    }

    private fun foregroundInfo(name: String, p: Float): ForegroundInfo {
        val n: Notification = NotificationCompat.Builder(applicationContext, ToolboxApp.JOB_CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground).setContentTitle(name).setContentText("${(p * 100).toInt()}%")
            .setProgress(100, (p * 100).toInt(), p == 0f).setOngoing(true).setSilent(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(id.hashCode(), n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(id.hashCode(), n)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo("Processing", 0f)
}
