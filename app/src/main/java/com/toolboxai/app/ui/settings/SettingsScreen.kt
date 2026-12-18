package com.toolboxai.app.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.toolboxai.app.data.db.AppDatabase
import com.toolboxai.app.data.db.ChatDao
import com.toolboxai.app.data.db.ToolDao
import com.toolboxai.app.data.settings.AiProviderKind
import com.toolboxai.app.data.settings.AppSettings
import com.toolboxai.app.data.settings.SecureStore
import com.toolboxai.app.data.settings.SettingsRepository
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.ConfirmDialog
import com.toolboxai.app.ui.common.SectionHeader
import com.toolboxai.app.ui.common.humanSize
import com.toolboxai.app.ui.common.toast
import com.toolboxai.app.ui.theme.ThemeMode
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repo: SettingsRepository,
    val secure: SecureStore,
    private val chat: ChatDao,
    private val tools: ToolDao,
    private val db: AppDatabase,
) : ViewModel() {
    val settings = repo.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    val toolList = tools.observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    var storage by mutableStateOf<List<Pair<String, Long>>>(emptyList()); private set

    fun update(t: (AppSettings) -> AppSettings) = viewModelScope.launch { repo.update(t) }
    fun setSecret(name: String, v: String) { secure.putString(name, v.trim()) }

    fun refreshStorage() = viewModelScope.launch {
        storage = withContext(Dispatchers.IO) {
            fun size(f: File): Long = if (!f.exists()) 0 else if (f.isFile) f.length() else f.listFiles()?.sumOf { size(it) } ?: 0
            val st = StatFs(ctx.filesDir.absolutePath)
            listOf("Results (outputs)" to size(File(ctx.filesDir, "outputs")), "Generated projects" to size(File(ctx.filesDir, "projects")),
                "APK builds" to size(File(ctx.filesDir, "builds")), "Cache & temporary files" to size(ctx.cacheDir),
                "Database" to size(ctx.getDatabasePath("toolbox.db")), "Free device space" to st.availableBytes)
        }
    }
    fun clearCache() = viewModelScope.launch { withContext(Dispatchers.IO) { ctx.cacheDir.listFiles()?.forEach { it.deleteRecursively() } }; refreshStorage() }
    fun clearOutputs() = viewModelScope.launch { withContext(Dispatchers.IO) { File(ctx.filesDir, "outputs").deleteRecursively() }; refreshStorage() }
    fun deleteHistory() = viewModelScope.launch { chat.deleteAllMessages(); chat.deleteAllConversations() }
    fun deleteAll() = viewModelScope.launch {
        withContext(Dispatchers.IO) {
            db.clearAllTables()
            listOf("outputs", "projects", "builds", "jobs").forEach { File(ctx.filesDir, it).deleteRecursively() }
            ctx.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        }
        secure.wipe(); refreshStorage()
    }
    fun revoke(toolId: String) = viewModelScope.launch { tools.get(toolId)?.let { tools.upsert(it.copy(grantedPermissions = "")) } }

    /** Exports tools as one JSON bundle (no secrets). */
    fun exportBundle(target: Uri) = viewModelScope.launch {
        val list = tools.observeAll().first()
        val json = "[" + list.joinToString(",") { it.definitionJson } + "]"
        withContext(Dispatchers.IO) { ctx.contentResolver.openOutputStream(target, "wt")?.use { it.write(json.toByteArray()) } }
        ctx.toast("Exported ${list.size} tools")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(nav: Nav, vm: SettingsViewModel = hiltViewModel()) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val tools by vm.toolList.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    var confirmWipe by remember { mutableStateOf(false) }
    var confirmHistory by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.refreshStorage() }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            vm.update { it.copy(defaultFolderUri = uri.toString()) }
        }
    }
    val bundleExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { it?.let(vm::exportBundle) }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Settings") }, navigationIcon = { IconButton(onClick = { nav.back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } })
    }) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            SectionHeader("General")
            Choice("Theme", ThemeMode.entries.map { it.name.lowercase().replaceFirstChar(Char::uppercase) }, s.themeMode.ordinal) { i -> vm.update { it.copy(themeMode = ThemeMode.entries[i]) } }
            Toggle("Dynamic colours (Android 12+)", s.dynamicColor) { v -> vm.update { it.copy(dynamicColor = v) } }
            Choice("Language", listOf("System", "English"), if (s.language == "en") 1 else 0) { i -> vm.update { it.copy(language = if (i == 1) "en" else "system") } }
            ListItem(headlineContent = { Text("Default output folder") }, supportingContent = { Text(s.defaultFolderUri?.let { Uri.parse(it).lastPathSegment } ?: "Not set — results stay in the app until you save them") },
                modifier = Modifier.clickable { folderPicker.launch(null) })
            Choice("Default image format", listOf("jpg", "png", "webp"), listOf("jpg", "png", "webp").indexOf(s.defaultImageFormat).coerceAtLeast(0)) { i -> vm.update { it.copy(defaultImageFormat = listOf("jpg", "png", "webp")[i]) } }
            Choice("Default document export", listOf("pdf", "docx"), if (s.defaultDocFormat == "docx") 1 else 0) { i -> vm.update { it.copy(defaultDocFormat = listOf("pdf", "docx")[i]) } }

            SectionHeader("AI")
            Choice("Provider", listOf("Not connected", "TOOLBOX AI gateway (recommended)", "Anthropic API key (developer)"),
                when (s.aiProvider) { AiProviderKind.NONE -> 0; AiProviderKind.GATEWAY -> 1; AiProviderKind.ANTHROPIC_DIRECT -> 2 }) { i ->
                vm.update { it.copy(aiProvider = listOf(AiProviderKind.NONE, AiProviderKind.GATEWAY, AiProviderKind.ANTHROPIC_DIRECT)[i]) }
            }
            if (s.aiProvider == AiProviderKind.GATEWAY) {
                TextSetting("Gateway URL", s.gatewayUrl, "https://toolbox.example.com") { v -> vm.update { it.copy(gatewayUrl = v) } }
                SecretSetting("Gateway token", vm.secure.has(SecureStore.GATEWAY_TOKEN)) { vm.setSecret(SecureStore.GATEWAY_TOKEN, it) }
            }
            if (s.aiProvider == AiProviderKind.ANTHROPIC_DIRECT) {
                SecretSetting("Anthropic API key", vm.secure.has(SecureStore.ANTHROPIC_KEY)) { vm.setSecret(SecureStore.ANTHROPIC_KEY, it) }
                Text("Stored encrypted with the Android Keystore on this device only. Prefer the gateway for production.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
            }
            TextSetting("Model", s.aiModel, "claude-sonnet-5-5") { v -> vm.update { it.copy(aiModel = v) } }
            Toggle("Prefer on-device processing", s.preferLocal) { v -> vm.update { it.copy(preferLocal = v) } }
            Toggle("Ask before sending any file to the AI", s.askBeforeUpload) { v -> vm.update { it.copy(askBeforeUpload = v) } }
            Toggle("Keep conversation history", s.keepHistory) { v -> vm.update { it.copy(keepHistory = v) } }
            Choice("Delete conversations after", listOf("7 days", "30 days", "90 days", "1 year", "Never"), listOf(7, 30, 90, 365, 0).indexOf(s.retentionDays).coerceAtLeast(2)) { i ->
                vm.update { it.copy(retentionDays = listOf(7, 30, 90, 365, 0)[i]) }
            }
            ListItem(headlineContent = { Text("Delete all conversations") }, modifier = Modifier.clickable { confirmHistory = true })

            SectionHeader("Tools")
            Choice("Max file size", listOf("50 MB", "200 MB", "500 MB", "1 GB"), listOf(50, 200, 500, 1024).indexOf(s.maxFileMb).coerceAtLeast(1)) { i -> vm.update { it.copy(maxFileMb = listOf(50, 200, 500, 1024)[i]) } }
            Choice("Max files per batch", listOf("20", "100", "300"), listOf(20, 100, 300).indexOf(s.maxBatch).coerceAtLeast(1)) { i -> vm.update { it.copy(maxBatch = listOf(20, 100, 300)[i]) } }
            Choice("Time limit per step", listOf("2 min", "10 min", "30 min"), listOf(120, 600, 1800).indexOf(s.opTimeoutSec).coerceAtLeast(1)) { i -> vm.update { it.copy(opTimeoutSec = listOf(120, 600, 1800)[i]) } }
            Text("Tool permissions", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(16.dp, 8.dp))
            tools.filter { it.grantedPermissions.isNotBlank() }.forEach { t ->
                ListItem(headlineContent = { Text(t.name) }, supportingContent = { Text(t.grantedPermissions.split(',').joinToString { c -> runCatching { Capability.valueOf(c).label }.getOrDefault(c) }) },
                    trailingContent = { TextButton(onClick = { vm.revoke(t.id) }) { Text("Revoke") } })
            }
            if (tools.none { it.grantedPermissions.isNotBlank() }) Text("No saved tool has extra permissions.", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
            ListItem(headlineContent = { Text("Default apps for unsupported files") }, supportingContent = { Text("Android asks which app to use; manage defaults in system settings") },
                modifier = Modifier.clickable { runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) } })

            SectionHeader("Storage")
            vm.storage.forEach { (k, v) -> ListItem(headlineContent = { Text(k) }, trailingContent = { Text(humanSize(v)) }) }
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = vm::clearCache) { Text("Clear cache") }
                OutlinedButton(onClick = vm::clearOutputs) { Text("Clear results") }
                OutlinedButton(onClick = { bundleExport.launch("toolbox-tools.json") }) { Text("Export tools") }
            }

            SectionHeader("App Builder")
            TextSetting("Build service URL", s.builderUrl, "https://toolbox.example.com") { v -> vm.update { it.copy(builderUrl = v) } }
            SecretSetting("Build service token", vm.secure.has(SecureStore.BUILDER_TOKEN)) { vm.setSecret(SecureStore.BUILDER_TOKEN, it) }
            TextSetting("Package name prefix", s.defaultPackagePrefix, "com.example") { v -> vm.update { it.copy(defaultPackagePrefix = v) } }
            Choice("Default template", listOf("compose-single-activity", "compose-bottom-nav"), if (s.defaultTemplate == "compose-bottom-nav") 1 else 0) { i -> vm.update { it.copy(defaultTemplate = listOf("compose-single-activity", "compose-bottom-nav")[i]) } }
            ListItem(headlineContent = { Text("Release signing key") }, supportingContent = { Text(if (vm.secure.getFile(SecureStore.SIGNING_KEYSTORE) != null) "Configured (encrypted on this device, never sent to the AI or the build service)" else "Not configured — set it up in App Builder") })

            SectionHeader("About & updates")
            val updates: com.toolboxai.app.ui.update.UpdateViewModel = hiltViewModel()
            ListItem(headlineContent = { Text("TOOLBOX AI ${com.toolboxai.app.BuildConfig.VERSION_NAME}") }, supportingContent = { Text("Build ${updates.currentVersion}") })
            Toggle("Check for updates when the app opens", s.checkUpdates) { v -> vm.update { it.copy(checkUpdates = v) } }
            ListItem(headlineContent = { Text("Check for updates now") },
                supportingContent = { (updates.error ?: updates.status ?: updates.available?.let { "Build ${it.versionCode} is available" })?.let { Text(it) } },
                trailingContent = { if (updates.available != null) TextButton(onClick = updates::install) { Text(if (updates.downloading) "${(updates.progress * 100).toInt()}%" else "Update") } },
                modifier = Modifier.clickable { updates.checkNow() })

            SectionHeader("Privacy & security")
            Text("• Files are processed on this device. A file is only sent to the AI after you approve it.\n• Generated tools run in a sandboxed runtime and can only use operations built into this app.\n• Secrets are encrypted with the Android Keystore and excluded from backups.\n• No API keys are built into this app.",
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 16.dp))
            ListItem(headlineContent = { Text("App permissions") }, supportingContent = { Text("Open Android settings for TOOLBOX AI") },
                modifier = Modifier.clickable { ctx.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))) })
            ListItem(headlineContent = { Text("Connected services") }, supportingContent = { Text(listOfNotNull(
                "AI: ${s.aiProvider.name.lowercase()}".takeIf { s.aiProvider != AiProviderKind.NONE },
                "Build service".takeIf { s.builderUrl.isNotBlank() }).ifEmpty { listOf("None") }.joinToString()) })
            ListItem(headlineContent = { Text("Delete all my data", color = MaterialTheme.colorScheme.error) }, supportingContent = { Text("Tools, history, results, projects, keys and secrets") },
                modifier = Modifier.clickable { confirmWipe = true })
        }
    }
    if (confirmWipe) ConfirmDialog("Delete everything?", "All tools, conversations, results, generated projects, signing keys and saved secrets will be permanently deleted from this device. This can't be undone.", "Delete everything", true,
        { vm.deleteAll(); confirmWipe = false }, { confirmWipe = false })
    if (confirmHistory) ConfirmDialog("Delete conversations?", "All assistant conversations will be permanently deleted.", "Delete", true, { vm.deleteHistory(); confirmHistory = false }, { confirmHistory = false })
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) =
    ListItem(headlineContent = { Text(label) }, trailingContent = { Switch(value, onChange) }, modifier = Modifier.clickable { onChange(!value) })

@Composable
private fun Choice(label: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ListItem(headlineContent = { Text(label) }, supportingContent = { Text(options.getOrElse(selected) { "" }) }, modifier = Modifier.clickable { open = true })
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, confirmButton = {}, text = {
        Column { options.forEachIndexed { i, o -> Row(Modifier.fillMaxWidth().clickable { onSelect(i); open = false }.padding(vertical = 10.dp)) { RadioButton(i == selected, null); Text(o, Modifier.padding(start = 12.dp)) } } }
    })
}

@Composable
private fun TextSetting(label: String, value: String, placeholder: String, onSave: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ListItem(headlineContent = { Text(label) }, supportingContent = { Text(value.ifBlank { "Not set" }) }, modifier = Modifier.clickable { open = true })
    if (open) {
        var t by remember { mutableStateOf(value) }
        AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, text = { OutlinedTextField(t, { t = it }, placeholder = { Text(placeholder) }, singleLine = true) },
            confirmButton = { TextButton(onClick = { onSave(t.trim()); open = false }) { Text("Save") } }, dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } })
    }
}

@Composable
private fun SecretSetting(label: String, isSet: Boolean, onSave: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var set by remember { mutableStateOf(isSet) }
    ListItem(headlineContent = { Text(label) }, supportingContent = { Text(if (set) "Saved (encrypted)" else "Not set") }, modifier = Modifier.clickable { open = true })
    if (open) {
        var t by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { open = false }, title = { Text(label) },
            text = { OutlinedTextField(t, { t = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(), placeholder = { Text("Paste here; leave empty to remove") }) },
            confirmButton = { TextButton(onClick = { onSave(t); set = t.isNotBlank(); open = false }) { Text("Save") } }, dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } })
    }
}
