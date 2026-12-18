package com.toolboxai.app.ui.update

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewModelScope
import com.toolboxai.app.data.AppUpdate
import com.toolboxai.app.data.UpdateChecker
import com.toolboxai.app.data.settings.SettingsRepository
import com.toolboxai.app.ui.common.humanSize
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class UpdateViewModel @Inject constructor(private val checker: UpdateChecker, private val settings: SettingsRepository) : ViewModel() {
    var available by mutableStateOf<AppUpdate?>(null); private set
    var downloading by mutableStateOf(false); private set
    var progress by mutableFloatStateOf(0f); private set
    var error by mutableStateOf<String?>(null); private set
    var status by mutableStateOf<String?>(null); private set
    var dismissedVersion by mutableIntStateOf(0)
    private var downloaded: File? = null
    private var checkedThisLaunch = false
    val currentVersion get() = checker.currentVersion

    fun autoCheck() {
        if (checkedThisLaunch) return
        checkedThisLaunch = true
        viewModelScope.launch { if (settings.current().checkUpdates) runCatching { checker.check() }.onSuccess { available = it } }
    }

    fun checkNow() = viewModelScope.launch {
        status = "Checking…"; error = null
        runCatching { checker.check() }
            .onSuccess { available = it; dismissedVersion = 0; status = if (it == null) "You're on the latest version (build $currentVersion)" else null }
            .onFailure { status = null; error = "Couldn't check for updates: ${it.message}" }
    }

    fun install() {
        val u = available ?: return
        if (!checker.canInstall()) { checker.openInstallPermissionSettings(); error = "Allow TOOLBOX AI to install apps, then tap Update again."; return }
        downloaded?.takeIf { it.exists() && it.name.contains("-${u.versionCode}.") }?.let { checker.install(it); return }
        viewModelScope.launch {
            downloading = true; error = null; progress = 0f
            runCatching { checker.download(u) { progress = it } }
                .onSuccess { downloaded = it; checker.install(it) }
                .onFailure { error = it.message }
            downloading = false
        }
    }

    /** Called when returning from the "install unknown apps" settings screen. */
    fun onResume() { if (error?.startsWith("Allow") == true && checker.canInstall()) { error = null; install() } }
}

/** Shows "Update available" once per launch when a newer build is on the release page. */
@Composable
fun UpdatePrompt(vm: UpdateViewModel = hiltViewModel()) {
    LaunchedEffect(Unit) { vm.autoCheck() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.onResume() }
    val u = vm.available ?: return
    if (vm.dismissedVersion == u.versionCode) return
    AlertDialog(
        onDismissRequest = { if (!vm.downloading) vm.dismissedVersion = u.versionCode },
        icon = { Icon(Icons.Outlined.SystemUpdate, null) },
        title = { Text("Update available") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Build ${u.versionCode} is ready (you have build ${vm.currentVersion})." + if (u.sizeBytes > 0) " Download size ${humanSize(u.sizeBytes)}." else "")
                if (u.notes.isNotBlank()) Text(u.notes, style = MaterialTheme.typography.bodySmall)
                Text("Your tools, files and settings are kept.", style = MaterialTheme.typography.bodySmall)
                if (vm.downloading) LinearProgressIndicator(progress = { vm.progress }, modifier = Modifier.fillMaxWidth())
                vm.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(enabled = !vm.downloading, onClick = vm::install) { Text(if (vm.downloading) "Downloading…" else "Update") } },
        dismissButton = { TextButton(enabled = !vm.downloading, onClick = { vm.dismissedVersion = u.versionCode }) { Text("Later") } },
    )
}

