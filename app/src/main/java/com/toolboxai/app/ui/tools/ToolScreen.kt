package com.toolboxai.app.ui.tools

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.toolboxai.app.miniapp.StepStatus
import com.toolboxai.app.ui.Nav
import com.toolboxai.app.ui.common.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToolScreen(nav: Nav, id: String, vm: ToolViewModel = hiltViewModel()) {
    LaunchedEffect(id) { vm.load(id) }
    val ctx = LocalContext.current
    val app = vm.app
    val snackbar = remember { SnackbarHostState() }
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showDefinition by remember { mutableStateOf(false) }
    val saveAs = rememberSaveAs()
    LaunchedEffect(vm.message) { vm.message?.let { snackbar.showSnackbar(it); vm.message = null } }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(app?.name ?: "Tool") },
                navigationIcon = { IconButton(onClick = { nav.back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
                actions = {
                    if (vm.entity != null) IconButton(onClick = vm::toggleFavorite) { Icon(if (vm.entity?.favorite == true) Icons.Filled.Star else Icons.Outlined.StarOutline, "Favorite") }
                    IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "More") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (vm.entity == null) DropdownMenuItem(text = { Text("Add to My Tools") }, leadingIcon = { Icon(Icons.Outlined.LibraryAdd, null) },
                            onClick = { menu = false; vm.install { newId -> nav.tool(newId) } })
                        else {
                            DropdownMenuItem(text = { Text("Edit with AI") }, leadingIcon = { Icon(Icons.Outlined.AutoAwesome, null) }, onClick = { menu = false; nav.editTool(vm.entity!!.id) })
                            if (app?.kind == "workflow") DropdownMenuItem(text = { Text("Edit steps") }, leadingIcon = { Icon(Icons.Outlined.AccountTree, null) }, onClick = { menu = false; nav.workflowBuilder(vm.entity!!.id) })
                        }
                        DropdownMenuItem(text = { Text("Export definition") }, leadingIcon = { Icon(Icons.Outlined.IosShare, null) }, onClick = { menu = false; vm.exportFile()?.let { shareFiles(ctx, listOf(it)) } })
                        DropdownMenuItem(text = { Text("Save definition as…") }, leadingIcon = { Icon(Icons.Outlined.SaveAlt, null) }, onClick = { menu = false; vm.exportFile()?.let(saveAs) })
                        DropdownMenuItem(text = { Text("View definition & permissions") }, leadingIcon = { Icon(Icons.Outlined.DataObject, null) }, onClick = { menu = false; showDefinition = true })
                        if (vm.entity != null) DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Outlined.Delete, null) }, onClick = { menu = false; confirmDelete = true })
                    }
                },
            )
        },
    ) { pad ->
        if (app == null) {
            Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) {
                if (vm.loadError != null) Text(vm.loadError!!) else CircularProgressIndicator()
            }
            return@Scaffold
        }
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ToolIconBadge(app.icon)
                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(app.description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                        StatusChip("v${app.version}", "neutral")
                        if (app.kind == "workflow") StatusChip("Workflow", "neutral")
                        vm.entity?.let { e -> when (e.testStatus) { "passed" -> StatusChip("Tests passed", "ok"); "failed" -> StatusChip("Tests failing", "error"); "untested" -> StatusChip("Untrusted import", "warn"); else -> StatusChip("Manually tested", "neutral") } }
                        if (app.permissions.contains("NETWORK")) StatusChip("Uses internet", "warn")
                    }
                }
            }
            vm.warnings.take(3).forEach { Text("ⓘ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }

            // Inputs (optionally tabbed)
            var tab by remember { mutableIntStateOf(0) }
            if (app.tabs.isNotEmpty()) {
                PrimaryTabRow(selectedTabIndex = tab) { app.tabs.forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) } }
            }
            val currentTab = app.tabs.getOrNull(tab)
            app.inputs.filter { app.tabs.isEmpty() || it.tab == null || it.tab == currentTab }.forEach { f ->
                FieldInput(f, vm.inputs[f.id]) { vm.setInput(f.id, it) }
            }

            if (!app.autoRun) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (vm.running) OutlinedButton(onClick = vm::cancel) { Icon(Icons.Outlined.Stop, null); Spacer(Modifier.width(6.dp)); Text("Cancel") }
                else {
                    Button(onClick = vm::run) { Icon(Icons.Outlined.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text(app.runLabel) }
                    val heavy = app.steps.any { vm.repo.registry[it.operation]?.heavy == true }
                    if (heavy) OutlinedButton(onClick = vm::runInBackground) { Icon(Icons.Outlined.CloudQueue, null); Spacer(Modifier.width(6.dp)); Text("Run in background") }
                }
            }
            if (vm.running) LinearProgressIndicator(progress = { vm.progress }, modifier = Modifier.fillMaxWidth())

            if (vm.steps.size > 1 || (vm.steps.isNotEmpty() && vm.steps.any { it.status == StepStatus.FAILED })) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        vm.steps.forEach { s ->
                            val (icon, tint) = when (s.status) {
                                StepStatus.DONE -> Icons.Outlined.CheckCircle to MaterialTheme.colorScheme.primary
                                StepStatus.FAILED -> Icons.Outlined.Error to MaterialTheme.colorScheme.error
                                StepStatus.RUNNING -> Icons.Outlined.Autorenew to MaterialTheme.colorScheme.tertiary
                                StepStatus.SKIPPED -> Icons.Outlined.RemoveCircleOutline to MaterialTheme.colorScheme.outline
                                StepStatus.WAITING_CONFIRMATION -> Icons.Outlined.PanTool to MaterialTheme.colorScheme.tertiary
                                StepStatus.PENDING -> Icons.Outlined.RadioButtonUnchecked to MaterialTheme.colorScheme.outline
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
                                Text(s.title + (s.message?.let { " — $it" } ?: "") + (if (s.attempts > 1) " (attempt ${s.attempts})" else ""),
                                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                }
            }

            vm.result?.let { r ->
                r.error?.let { err ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Text(err, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                }
                r.outputs.filter { (o, _) -> app.tabs.isEmpty() || o.tab == null || o.tab == currentTab }.forEach { (o, v) ->
                    ValueView(o.component, o.label, v, o.suffix) { nav.view(it) }
                }
            }
        }
    }

    vm.permissionRequest?.let { caps ->
        AlertDialog(onDismissRequest = { vm.permissionRequest = null }, title = { Text("Allow “${app?.name}” to:") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { caps.forEach { c -> Text("• ${c.label} — ${c.description}") }
                Text("You can revoke this in Settings → Tools.", style = MaterialTheme.typography.bodySmall) } },
            confirmButton = { TextButton(onClick = { vm.grant(caps) }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { vm.permissionRequest = null }) { Text("Don't allow") } })
    }
    vm.confirm?.let { req ->
        AlertDialog(onDismissRequest = { req.answer.complete(false) }, title = { Text("Confirm") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(req.message)
                req.preview.take(3).forEach { (k, v) -> Text("$k: ${v.asText().lines().take(3).joinToString(" · ").take(160)}", style = MaterialTheme.typography.bodySmall) }
            } },
            confirmButton = { TextButton(onClick = { req.answer.complete(true) }) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { req.answer.complete(false) }) { Text("Stop") } })
    }
    if (confirmDelete) ConfirmDialog("Delete tool?", "“${app?.name}” and its saved settings will be removed. This can't be undone.", "Delete", true,
        onConfirm = { confirmDelete = false; vm.delete { nav.back() } }, onDismiss = { confirmDelete = false })
    if (showDefinition && app != null) AlertDialog(onDismissRequest = { showDefinition = false }, confirmButton = { TextButton(onClick = { showDefinition = false }) { Text("Close") } },
        title = { Text("Definition") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Permissions: " + app.permissions.ifEmpty { listOf("none") }.joinToString(), style = MaterialTheme.typography.labelLarge)
                Text("Operations: " + app.steps.joinToString { it.operation }, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Text(vm.repo.export(app), style = com.toolboxai.app.ui.theme.MonoStyle)
            }
        })
}
