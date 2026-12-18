package com.toolboxai.app.ui.tools

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.toolboxai.app.data.JobRunner
import com.toolboxai.app.data.ToolRepository
import com.toolboxai.app.data.ValueCodec
import com.toolboxai.app.data.db.ToolEntity
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.Value
import com.toolboxai.app.miniapp.MiniApp
import com.toolboxai.app.miniapp.RunResult
import com.toolboxai.app.miniapp.StepLog
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

data class ConfirmRequest(val message: String, val preview: List<Pair<String, Value>>, val answer: CompletableDeferred<Boolean>)

@HiltViewModel
class ToolViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    val repo: ToolRepository,
    private val runner: JobRunner,
) : ViewModel() {
    var app by mutableStateOf<MiniApp?>(null); private set
    var entity by mutableStateOf<ToolEntity?>(null); private set
    var loadError by mutableStateOf<String?>(null); private set
    val inputs = mutableStateMapOf<String, Value>()
    var running by mutableStateOf(false); private set
    var progress by mutableStateOf(0f); private set
    var steps by mutableStateOf<List<StepLog>>(emptyList()); private set
    var result by mutableStateOf<RunResult?>(null); private set
    var confirm by mutableStateOf<ConfirmRequest?>(null)
    var permissionRequest by mutableStateOf<Set<Capability>?>(null)
    var message by mutableStateOf<String?>(null)
    var warnings by mutableStateOf<List<String>>(emptyList()); private set
    private var job: Job? = null
    private var autoJob: Job? = null
    private var loadedId: String? = null

    fun load(id: String) {
        if (loadedId == id) return
        loadedId = id
        viewModelScope.launch {
            val loaded = repo.load(id)
            if (loaded == null) { loadError = "Tool not found"; return@launch }
            app = loaded.first; entity = loaded.second
            warnings = repo.validate(loaded.first).warnings
            loaded.first.inputs.forEach { f -> f.default?.let { inputs[f.id] = Value.Text(it) } }
            ValueCodec.decodeMap(loaded.second?.savedConfigJson).forEach { (k, v) -> if (loaded.first.inputs.any { it.id == k && it.setting }) inputs[k] = v }
            repo.touch(id)
            if (loaded.first.autoRun) maybeAutoRun()
        }
    }

    private fun granted(a: MiniApp): Set<Capability> {
        val declared = a.permissions.mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet()
        // Built-ins (not saved) are trusted code paths reviewed in this app; saved tools use what the user approved.
        val e = entity ?: return declared
        return e.grantedPermissions.split(',').mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet()
    }

    fun missingPermissions(): Set<Capability> {
        val a = app ?: return emptySet()
        return a.permissions.mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet() - granted(a)
    }

    fun grant(caps: Set<Capability>) {
        val e = entity ?: return
        viewModelScope.launch {
            val all = granted(app!!) + caps
            repo.grant(e.id, all); entity = e.copy(grantedPermissions = all.joinToString(",") { it.name })
            permissionRequest = null; run()
        }
    }

    fun setInput(id: String, v: Value) {
        inputs[id] = v
        if (app?.autoRun == true) maybeAutoRun()
    }

    private fun maybeAutoRun() {
        autoJob?.cancel()
        autoJob = viewModelScope.launch {
            delay(350)
            val a = app ?: return@launch
            val ready = a.inputs.filter { it.required && it.default == null }.all { f -> inputs[f.id]?.asText()?.isNotBlank() == true }
            if (ready) execute(quiet = true)
        }
    }

    fun run() {
        val a = app ?: return
        val missing = missingPermissions()
        if (missing.isNotEmpty()) { permissionRequest = missing; return }
        job?.cancel()
        job = viewModelScope.launch { execute(quiet = false) }
        persistSettings(a)
    }

    private suspend fun execute(quiet: Boolean) {
        val a = app ?: return
        if (!quiet) { running = true; progress = 0f; result = null }
        try {
            val r = runner.runInteractive(a, inputs.toMap(), granted(a),
                confirm = { msg, preview -> val d = CompletableDeferred<Boolean>(); confirm = ConfirmRequest(msg, preview, d); d.await().also { confirm = null } },
                onStep = { steps = it }, onProgress = { progress = it })
            result = r
        } finally { running = false }
    }

    fun cancel() { job?.cancel(); running = false; message = "Cancelled" }

    fun runInBackground() {
        val a = app ?: return
        val missing = missingPermissions()
        if (missing.isNotEmpty()) { permissionRequest = missing; return }
        viewModelScope.launch {
            val needsConfirm = a.steps.any { s -> s.confirm || repo.registry[s.operation]?.requiresConfirmation == true }
            val pre = if (needsConfirm) {
                val d = CompletableDeferred<Boolean>()
                confirm = ConfirmRequest("This tool has steps that need your approval (for example saving files). Approve them now so it can run in the background?", emptyList(), d)
                d.await().also { confirm = null }
            } else false
            runner.enqueue(a, inputs.toMap(), granted(a), preApproved = pre)
            message = "Started in the background — follow it in Activity"
        }
        persistSettings(a)
    }

    private fun persistSettings(a: MiniApp) {
        val e = entity ?: return
        val settings = inputs.filterKeys { k -> a.inputs.any { it.id == k && it.setting } }
        if (settings.isNotEmpty()) viewModelScope.launch { repo.saveConfig(e.id, settings) }
    }

    fun toggleFavorite() { val e = entity ?: return; viewModelScope.launch { repo.setFavorite(e.id, !e.favorite); entity = e.copy(favorite = !e.favorite) } }

    fun install(onDone: (String) -> Unit) { val a = app ?: return; viewModelScope.launch { val e = repo.install(a); onDone(e.id) } }

    fun exportFile(): Uri? {
        val a = app ?: return null
        val f = File(ctx.cacheDir, "${a.id}.toolbox.json"); f.writeText(repo.export(a))
        return com.toolboxai.app.engine.FileIO.shareableUri(ctx, f)
    }

    fun delete(onDone: () -> Unit) { val e = entity ?: return; viewModelScope.launch { repo.delete(e.id); onDone() } }
}
