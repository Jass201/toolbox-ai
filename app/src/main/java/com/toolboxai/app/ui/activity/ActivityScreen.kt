package com.toolboxai.app.ui.activity

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.toolboxai.app.data.JobRunner
import com.toolboxai.app.data.db.JobDao
import com.toolboxai.app.data.db.JobEntity
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

@HiltViewModel
class ActivityViewModel @Inject constructor(private val dao: JobDao, private val runner: JobRunner) : ViewModel() {
    val jobs = dao.observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    fun cancel(j: JobEntity) = viewModelScope.launch { runner.cancel(j) }
    fun retry(j: JobEntity) = viewModelScope.launch { runner.retry(j) }
    fun remove(j: JobEntity) = viewModelScope.launch { dao.delete(j.id) }
    fun clearFinished() = viewModelScope.launch { dao.clearFinished() }
}

private val kinds = listOf("conversion" to "Conversions", "export" to "Exports", "ai" to "AI", "apk_build" to "APK builds", "workflow" to "Workflows", "media" to "Media", "tool" to "Tools")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActivityScreen(nav: Nav, vm: ActivityViewModel = hiltViewModel()) {
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    var filter by remember { mutableStateOf<String?>(null) }
    var errorsOnly by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<JobEntity?>(null) }
    val shown = jobs.filter { (filter == null || it.kind == filter) && (!errorsOnly || it.status == "failed") }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Activity") }, actions = {
            TextButton(onClick = vm::clearFinished, enabled = jobs.any { it.status in setOf("succeeded", "failed", "cancelled") }) { Text("Clear finished") }
            IconButton(onClick = { nav.settings() }) { Icon(Icons.Outlined.Settings, "Settings") }
        })
    }) { pad ->
        Column(Modifier.padding(pad)) {
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item { FilterChip(filter == null && !errorsOnly, { filter = null; errorsOnly = false }, { Text("All") }) }
                item { FilterChip(errorsOnly, { errorsOnly = !errorsOnly }, { Text("Errors") }) }
                items(kinds) { (k, l) -> FilterChip(filter == k, { filter = if (filter == k) null else k }, { Text(l) }) }
            }
            if (shown.isEmpty()) EmptyState(Icons.Outlined.History, "Nothing here yet", "Conversions, AI generations, workflow runs, media jobs and APK builds appear here.")
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(shown, key = { it.id }) { j ->
                    val outputs = j.outputUris.lines().filter { it.isNotBlank() }
                    ListItem(
                        leadingContent = {
                            when (j.status) {
                                "running", "queued" -> CircularProgressIndicator(progress = { j.progress }, Modifier.size(28.dp))
                                "succeeded" -> Icon(Icons.Outlined.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                                "failed" -> Icon(Icons.Outlined.Error, null, tint = MaterialTheme.colorScheme.error)
                                else -> Icon(Icons.Outlined.Block, null, tint = MaterialTheme.colorScheme.outline)
                            }
                        },
                        headlineContent = { Text(j.name) },
                        supportingContent = {
                            Column {
                                val dur = (j.finishedAt ?: System.currentTimeMillis()) - j.startedAt
                                Text("${j.status} · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(j.startedAt))} · ${formatDuration(dur)}" +
                                    (if (outputs.isNotEmpty()) " · ${outputs.size} file(s)" else ""), style = MaterialTheme.typography.bodySmall)
                                j.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 2) }
                            }
                        },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (j.status in setOf("running", "queued")) IconButton(onClick = { vm.cancel(j) }) { Icon(Icons.Outlined.Stop, "Cancel") }
                                if (j.status in setOf("failed", "cancelled") && j.toolId != null) IconButton(onClick = { vm.retry(j) }) { Icon(Icons.Outlined.Replay, "Retry") }
                                if (outputs.isNotEmpty()) IconButton(onClick = { if (outputs.size == 1) nav.view(Uri.parse(outputs[0])) else details = j }) { Icon(Icons.Outlined.FolderOpen, "Open output") }
                                IconButton(onClick = { details = j }) { Icon(Icons.Outlined.Info, "Details") }
                            }
                        },
                    )
                }
            }
        }
    }
    details?.let { j ->
        AlertDialog(onDismissRequest = { details = null }, title = { Text(j.name) }, text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item { Text("Status: ${j.status}\nKind: ${j.kind}\nStarted: ${Date(j.startedAt)}\n${j.finishedAt?.let { "Finished: ${Date(it)}" } ?: ""}") }
                j.error?.let { item { Text("Error: $it", color = MaterialTheme.colorScheme.error) } }
                items(j.outputUris.lines().filter { it.isNotBlank() }) { FileRow(Uri.parse(it)) { u -> details = null; nav.view(u) } }
            }
        }, confirmButton = { TextButton(onClick = { details = null }) { Text("Close") } },
            dismissButton = { TextButton(onClick = { vm.remove(j); details = null }) { Text("Remove entry") } })
    }
}

fun formatDuration(ms: Long): String = when {
    ms < 1000 -> "${ms} ms"
    ms < 60_000 -> "%.1f s".format(ms / 1000.0)
    else -> "${ms / 60_000} min ${(ms / 1000) % 60} s"
}
