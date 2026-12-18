package com.toolboxai.app.ui.builder

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.toolboxai.app.builder.*
import com.toolboxai.app.data.db.JobDao
import com.toolboxai.app.data.db.JobEntity
import com.toolboxai.app.data.settings.SecureStore
import com.toolboxai.app.data.settings.SettingsRepository
import com.toolboxai.app.di.AppJson
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*
import com.toolboxai.app.ui.theme.MonoStyle
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class AppBuilderViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val generator: ProjectGenerator,
    private val client: BuildClient,
    private val settings: SettingsRepository,
    val secure: SecureStore,
    private val jobs: JobDao,
) : ViewModel() {
    var description by mutableStateOf("")
    var spec by mutableStateOf<AppSpec?>(null)
    var files by mutableStateOf<Map<String, String>>(emptyMap()); private set
    var inspection by mutableStateOf<Inspection?>(null); private set
    var busy by mutableStateOf<String?>(null); private set
    var error by mutableStateOf<String?>(null)
    var build by mutableStateOf<BuildStatus?>(null); private set
    var apks by mutableStateOf<List<Pair<File, VerifyResult>>>(emptyList()); private set
    private var job: Job? = null
    private val projectDir get() = File(ctx.filesDir, "projects/${spec?.packageName ?: "draft"}")

    init { viewModelScope.launch { // resume the last project
        File(ctx.filesDir, "projects/last.json").takeIf { it.exists() }?.let { f -> runCatching { AppJson.decodeFromString(AppSpec.serializer(), f.readText()) }.getOrNull() }?.let { s ->
            spec = s; files = withContext(Dispatchers.IO) { if (projectDir.exists()) ProjectGenerator.readFrom(projectDir) else emptyMap() }
            if (files.isNotEmpty()) inspection = CodeInspector.inspect(s, files)
        } } }

    private fun persistSpec() { spec?.let { File(ctx.filesDir, "projects").mkdirs(); File(ctx.filesDir, "projects/last.json").writeText(AppJson.encodeToString(AppSpec.serializer(), it)) } }

    private fun task(label: String, kind: String = "ai", block: suspend () -> Unit) {
        job?.cancel()
        job = viewModelScope.launch {
            val jid = UUID.randomUUID().toString(); busy = label; error = null
            jobs.upsert(JobEntity(jid, label, kind, "running"))
            try { block(); jobs.upsert(JobEntity(jid, label, kind, "succeeded", 1f, finishedAt = System.currentTimeMillis(), outputUris = apks.joinToString("\n") { FileIO.shareableUri(ctx, it.first).toString() })) }
            catch (e: kotlinx.coroutines.CancellationException) { jobs.upsert(JobEntity(jid, label, kind, "cancelled", finishedAt = System.currentTimeMillis())); throw e }
            catch (e: Exception) { error = e.message; jobs.upsert(JobEntity(jid, label, kind, "failed", finishedAt = System.currentTimeMillis(), error = e.message)) }
            finally { busy = null }
        }
    }

    fun cancel() { job?.cancel(); busy = null }

    fun makeSpec() = task("Designing app specification") { spec = generator.specFrom(description, settings.current().defaultPackagePrefix).copy(template = settings.current().defaultTemplate); persistSpec() }

    fun generate() = task("Generating Android project") {
        val s = spec ?: return@task
        files = generator.generate(s) { busy = it }
        withContext(Dispatchers.IO) { ProjectGenerator.writeTo(projectDir, files) }
        inspection = CodeInspector.inspect(s, files); persistSpec()
    }

    fun requestChange(change: String) = task("Updating project") {
        val s = spec ?: return@task
        spec = s.copy(description = s.description + "\nChange request: " + change, versionCode = s.versionCode + 1,
            versionName = s.versionName.split('.').let { p -> "${p.getOrElse(0) { "1" }}.${(p.getOrElse(1) { "0" }.toIntOrNull() ?: 0) + 1}.0" })
        files = generator.generate(spec!!) { busy = it }
        withContext(Dispatchers.IO) { ProjectGenerator.writeTo(projectDir, files) }
        inspection = CodeInspector.inspect(spec!!, files); persistSpec()
    }

    fun exportZip(): Uri? {
        val s = spec ?: return null
        val f = File(ctx.cacheDir, "${s.appName.replace(Regex("[^A-Za-z0-9]+"), "_")}-${s.versionName}.zip")
        f.outputStream().use { ProjectGenerator.zip(files, it) }
        return FileIO.shareableUri(ctx, f)
    }

    fun cloudBuild() = task("APK build: ${spec?.appName}", "apk_build") {
        val s = spec ?: return@task
        if (inspection?.ok != true) throw IllegalStateException("Fix the code-inspection problems first")
        val zip = File(ctx.cacheDir, "upload.zip"); zip.outputStream().use { ProjectGenerator.zip(files, it) }
        val id = client.submit(zip, s)
        while (true) {
            val st = client.status(id); build = st; busy = "Cloud build: ${st.stage ?: st.status}…"
            if (st.status == "succeeded" || st.status == "failed") break
            delay(4000)
        }
        val st = build!!
        if (st.status == "failed") throw IllegalStateException(st.error ?: "Build failed — see the log")
        val out = mutableListOf<Pair<File, VerifyResult>>()
        val dir = File(ctx.filesDir, "builds/${s.packageName}-${s.versionName}").apply { mkdirs() }
        st.artifacts.forEach { a ->
            busy = "Downloading $a…"
            val f = client.download(id, a, File(dir, a), st.sha256[a])
            out += f to ApkTools.verify(ctx, f)
        }
        apks = out
    }

    fun signRelease() = task("Signing release APK", "apk_build") {
        val unsigned = apks.firstOrNull { it.first.name.contains("unsigned") }?.first ?: throw IllegalStateException("No unsigned release APK — run a cloud build first")
        val signed = File(unsigned.parentFile, unsigned.name.replace("-unsigned", "-signed"))
        withContext(Dispatchers.IO) { ApkTools.sign(secure, unsigned, signed) }
        apks = apks.filter { it.first != signed } + (signed to ApkTools.verify(ctx, signed))
    }

    fun importKey(uri: Uri, storePw: String, alias: String, keyPw: String): String {
        val bytes = FileIO.readBytes(ctx, uri, 1_000_000)
        val desc = ApkTools.checkKeystore(bytes, storePw, alias, keyPw)
        secure.putFile(SecureStore.SIGNING_KEYSTORE, bytes); secure.putString(SecureStore.SIGNING_STORE_PW, storePw)
        secure.putString(SecureStore.SIGNING_KEY_ALIAS, alias); secure.putString(SecureStore.SIGNING_KEY_PW, keyPw)
        return desc
    }

    fun installUri(f: File): Uri = FileIO.shareableUri(ctx, f)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppBuilderScreen(nav: Nav, prefill: String?, vm: AppBuilderViewModel = hiltViewModel()) {
    val ctx = LocalContext.current
    LaunchedEffect(prefill) { if (prefill != null && vm.description.isBlank()) vm.description = prefill }
    var viewFile by remember { mutableStateOf<String?>(null) }
    var change by remember { mutableStateOf("") }
    var installFile by remember { mutableStateOf<File?>(null) }
    var keyDialog by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    val saveAs = rememberSaveAs()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(vm.error) { vm.error?.let { snackbar.showSnackbar(it); vm.error = null } }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        TopAppBar(title = { Text("App Builder") }, actions = { IconButton(onClick = { nav.settings() }) { Icon(Icons.Outlined.Settings, "Settings") } })
    }) { pad ->
        Column(Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Describe an app and TOOLBOX AI generates a complete Android Studio project (Kotlin + Jetpack Compose), inspects the code, builds it in an isolated cloud sandbox and lets you sign and install the APK.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            vm.busy?.let { b -> Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Text(b, Modifier.padding(start = 12.dp).weight(1f)); TextButton(onClick = vm::cancel) { Text("Cancel") } } }

            Step(1, "Describe the app", done = vm.spec != null) {
                OutlinedTextField(vm.description, { vm.description = it }, minLines = 3, modifier = Modifier.fillMaxWidth(), placeholder = { Text("A habit tracker with daily check-ins, streaks and a weekly chart") })
                Button(enabled = vm.description.isNotBlank() && vm.busy == null, onClick = vm::makeSpec) { Text(if (vm.spec == null) "Create specification" else "Regenerate specification") }
            }
            vm.spec?.let { s ->
                Step(2, "Review the specification", done = vm.files.isNotEmpty()) {
                    OutlinedTextField(s.appName, { vm.spec = s.copy(appName = it) }, label = { Text("App name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(s.packageName, { vm.spec = s.copy(packageName = it.lowercase()) }, label = { Text("Package name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Text("Screens", style = MaterialTheme.typography.labelLarge)
                    s.screens.forEach { sc -> Text("• ${sc.name} — ${sc.purpose}", style = MaterialTheme.typography.bodySmall) }
                    Text("Permissions", style = MaterialTheme.typography.labelLarge)
                    if (s.permissions.isEmpty()) Text("None", style = MaterialTheme.typography.bodySmall)
                    s.permissions.forEach { p -> Row(verticalAlignment = Alignment.CenterVertically) { Text(p.removePrefix("android.permission."), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { vm.spec = s.copy(permissions = s.permissions - p) }) { Text("Remove") } } }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(s.template == "compose-single-activity", { vm.spec = s.copy(template = "compose-single-activity") }, { Text("Single screen flow") })
                        FilterChip(s.template == "compose-bottom-nav", { vm.spec = s.copy(template = "compose-bottom-nav") }, { Text("Bottom navigation") })
                    }
                    Button(enabled = vm.busy == null, onClick = vm::generate) { Text(if (vm.files.isEmpty()) "Generate project" else "Regenerate project") }
                }
            }
            if (vm.files.isNotEmpty()) Step(3, "Inspect the source", done = vm.inspection?.ok == true) {
                vm.inspection?.let { i ->
                    if (i.ok) StatusChip("Code inspection passed", "ok") else StatusChip("${i.errors.size} problem(s)", "error")
                    (i.errors + i.warnings).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = if (it in i.errors) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary) }
                }
                Text("${vm.files.size} files", style = MaterialTheme.typography.labelLarge)
                vm.files.keys.sorted().forEach { f -> Text(f, style = MonoStyle, modifier = Modifier.fillMaxWidth().clickable { viewFile = f }.padding(vertical = 4.dp)) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.exportZip()?.let(saveAs) }) { Icon(Icons.Outlined.FolderZip, null); Text(" Download project") }
                    OutlinedButton(onClick = { vm.exportZip()?.let { shareFiles(ctx, listOf(it)) } }) { Icon(Icons.Outlined.Share, null); Text(" Share") }
                }
                OutlinedTextField(change, { change = it }, label = { Text("Request a change") }, modifier = Modifier.fillMaxWidth())
                TextButton(enabled = change.isNotBlank() && vm.busy == null, onClick = { vm.requestChange(change); change = "" }) { Text("Generate updated version") }
            }
            if (vm.files.isNotEmpty()) Step(4, "Build in the cloud", done = vm.apks.isNotEmpty()) {
                Text("Validates dependencies, runs lint and tests, assembles debug and unsigned release APKs in an isolated container, then checks APK integrity.", style = MaterialTheme.typography.bodySmall)
                Button(enabled = vm.inspection?.ok == true && vm.busy == null, onClick = vm::cloudBuild) { Icon(Icons.Outlined.CloudUpload, null); Text(" Start cloud build") }
                vm.build?.let { b -> Row(verticalAlignment = Alignment.CenterVertically) { StatusChip(b.status, if (b.status == "succeeded") "ok" else if (b.status == "failed") "error" else "neutral"); TextButton(onClick = { showLog = true }) { Text("View build log") } } }
            }
            if (vm.apks.isNotEmpty() || vm.files.isNotEmpty()) Step(5, "Sign, verify & install", done = vm.apks.any { it.first.name.contains("signed") && !it.first.name.contains("unsigned") }) {
                val hasKey = vm.secure.getFile(SecureStore.SIGNING_KEYSTORE) != null
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (hasKey) "Release key configured (stored encrypted on this device)" else "No release key yet", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { keyDialog = true }) { Text(if (hasKey) "Replace key" else "Import key") }
                }
                Button(enabled = hasKey && vm.apks.any { it.first.name.contains("unsigned") } && vm.busy == null, onClick = vm::signRelease) { Text("Sign release APK on device") }
                vm.apks.forEach { (f, v) ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(f.name, style = MaterialTheme.typography.titleSmall)
                            Text("${humanSize(f.length())} · SHA-256 ${ApkTools.sha256(f).take(16)}…", style = MaterialTheme.typography.bodySmall)
                            if (v.verified) StatusChip("Signature verified (${v.schemes})", "ok") else StatusChip(if (f.name.contains("unsigned")) "Unsigned" else "Not verified", if (f.name.contains("unsigned")) "neutral" else "error")
                            v.certSha256.firstOrNull()?.let { Text("Cert: ${it.take(47)}…", style = MonoStyle) }
                            v.errors.take(2).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                            Row {
                                if (v.verified) TextButton(onClick = { installFile = f }) { Text("Install") }
                                TextButton(onClick = { saveAs(vm.installUri(f)) }) { Text("Download") }
                                TextButton(onClick = { shareFiles(ctx, listOf(vm.installUri(f))) }) { Text("Share") }
                            }
                        }
                    }
                }
            }
        }
    }

    viewFile?.let { f -> AlertDialog(onDismissRequest = { viewFile = null }, title = { Text(f.substringAfterLast('/')) }, confirmButton = { TextButton(onClick = { viewFile = null }) { Text("Close") } }, text = {
        SelectionContainer { Text(vm.files[f] ?: "", style = MonoStyle, modifier = Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) }
    }) }
    if (showLog) AlertDialog(onDismissRequest = { showLog = false }, title = { Text("Build log") }, confirmButton = { TextButton(onClick = { showLog = false }) { Text("Close") } }, text = {
        SelectionContainer { Text(vm.build?.log?.takeLast(20_000) ?: "", style = MonoStyle, modifier = Modifier.verticalScroll(rememberScrollState())) }
    })
    installFile?.let { f ->
        AlertDialog(onDismissRequest = { installFile = null }, icon = { Icon(Icons.Outlined.Warning, null) }, title = { Text("Install from outside Google Play?") },
            text = { Text("This APK was built from AI-generated code and isn't reviewed by Google Play. Only install apps you trust. Android will ask you to allow TOOLBOX AI to install apps.") },
            confirmButton = { TextButton(onClick = {
                installFile = null
                if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")))
                } else ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(vm.installUri(f), "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("Install") } }, dismissButton = { TextButton(onClick = { installFile = null }) { Text("Cancel") } })
    }
    if (keyDialog) {
        var uri by remember { mutableStateOf<Uri?>(null) }; var storePw by remember { mutableStateOf("") }; var alias by remember { mutableStateOf("") }; var keyPw by remember { mutableStateOf("") }
        var result by remember { mutableStateOf<String?>(null) }
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri = it }
        AlertDialog(onDismissRequest = { keyDialog = false }, title = { Text("Release signing key") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("PKCS#12 keystore (.p12, .pfx, or a .jks/.keystore created by keytool in PKCS12 format). It is encrypted with the Android Keystore and never uploaded or shown to the AI.", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }) { Text(uri?.let { FileIO.info(ctx, it).name } ?: "Choose keystore file") }
                OutlinedTextField(storePw, { storePw = it }, label = { Text("Keystore password") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                OutlinedTextField(alias, { alias = it }, label = { Text("Key alias (optional)") }, singleLine = true)
                OutlinedTextField(keyPw, { keyPw = it }, label = { Text("Key password (if different)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }, confirmButton = { TextButton(enabled = uri != null, onClick = {
            result = runCatching { vm.importKey(uri!!, storePw, alias, keyPw) }.fold({ keyDialog = false; ctx.toast("Key saved: $it"); it }, { "Couldn't use this keystore: ${it.message}" })
        }) { Text("Save key") } }, dismissButton = { TextButton(onClick = { keyDialog = false }) { Text("Cancel") } })
    }
}

@Composable
private fun Step(n: Int, title: String, done: Boolean, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (done) Icon(Icons.Outlined.CheckCircle, null, tint = MaterialTheme.colorScheme.primary) else Text("$n", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 10.dp))
            }
            content()
        }
    }
}
