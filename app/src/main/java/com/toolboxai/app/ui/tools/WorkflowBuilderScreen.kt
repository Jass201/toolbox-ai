package com.toolboxai.app.ui.tools

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.toolboxai.app.data.ToolRepository
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.Operation
import com.toolboxai.app.engine.ParamType
import com.toolboxai.app.miniapp.Field
import com.toolboxai.app.miniapp.MiniApp
import com.toolboxai.app.miniapp.OutputView
import com.toolboxai.app.miniapp.Step
import com.toolboxai.app.ui.Nav
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Manual workflow builder: chain registered operations, map inputs/outputs, add conditions, retries and approval gates. */
@HiltViewModel
class WorkflowBuilderViewModel @Inject constructor(val repo: ToolRepository) : ViewModel() {
    var name by mutableStateOf("My workflow")
    var description by mutableStateOf("")
    var id by mutableStateOf("wf-${System.currentTimeMillis() % 1_000_000}")
    var version by mutableStateOf("1.0.0")
    val inputs = mutableStateListOf<Field>()
    val steps = mutableStateListOf<Step>()
    var errors by mutableStateOf<List<String>>(emptyList())
    var saved by mutableStateOf<String?>(null)
    private var loaded = false

    fun load(existing: String?) {
        if (loaded) return; loaded = true
        if (existing == null) return
        viewModelScope.launch {
            repo.load(existing)?.first?.let { a -> name = a.name; description = a.description; id = a.id; version = a.version; inputs.addAll(a.inputs); steps.addAll(a.steps) }
        }
    }

    fun addStep(op: Operation) {
        val sid = "s${steps.size + 1}"
        val args = op.inputs.associate { p ->
            val prev = steps.lastOrNull()?.let { repo.registry[it.operation] }
            val fromPrev = prev?.outputs?.firstOrNull { o -> (p.type in setOf(ParamType.FILE, ParamType.FILES, ParamType.IMAGES, ParamType.IMAGE) && o.type.name == "FILES") || (p.type == ParamType.TEXT && o.type.name == "TEXT") }
            p.name to when {
                fromPrev != null -> "\$step.${steps.last().id}.${fromPrev.name}"
                p.type in setOf(ParamType.FILE, ParamType.FILES, ParamType.IMAGE, ParamType.IMAGES) -> { ensureInput(p.name, p.type, p.label); "\$input.${p.name}" }
                else -> p.default ?: ""
            }
        }.filterValues { it.isNotEmpty() }
        steps += Step(sid, op.id, args, label = op.title, confirm = op.requiresConfirmation)
    }

    private fun ensureInput(name: String, t: ParamType, label: String) {
        if (inputs.none { it.id == name }) inputs += Field(name, when (t) { ParamType.FILE -> "file"; ParamType.IMAGE -> "image"; ParamType.IMAGES -> "images"; else -> "files" }, label)
    }

    fun addTextInput(idName: String, label: String) { if (idName.isNotBlank() && inputs.none { it.id == idName }) inputs += Field(idName, "text", label.ifBlank { idName }) }

    fun build(): MiniApp {
        val perms = steps.flatMap { repo.registry[it.operation]?.capabilities ?: emptySet() }.toMutableSet()
        if (inputs.any { it.component in setOf("file", "files", "image", "images") }) perms += Capability.READ_FILES
        val outputs = steps.flatMap { s -> (repo.registry[s.operation]?.outputs ?: emptyList()).map { o ->
            OutputView(when (o.type.name) { "FILES" -> "files"; "TABLE" -> "table"; "CHART" -> "chart"; "NUMBER" -> "number"; else -> "text" }, "${s.label ?: s.id}: ${o.label}", "\$step.${s.id}.${o.name}") } }
        return MiniApp(id = id, name = name, description = description, version = version, kind = "workflow", icon = "auto_awesome", category = "Custom",
            permissions = perms.map { it.name }.sorted(), inputs = inputs.toList(), steps = steps.toList(), outputs = outputs)
    }

    fun save(onSaved: (String) -> Unit) {
        val app = build()
        val v = repo.validate(app); errors = v.errors
        if (!v.ok) return
        viewModelScope.launch {
            repo.save(app, "user", "manual", granted = app.permissions.mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet())
                .onSuccess { onSaved(it.id) }.onFailure { errors = listOf(it.message ?: "Save failed") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkflowBuilderScreen(nav: Nav, existingId: String?, vm: WorkflowBuilderViewModel = hiltViewModel()) {
    LaunchedEffect(existingId) { vm.load(existingId) }
    var picking by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var addInput by remember { mutableStateOf(false) }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Workflow builder") }, navigationIcon = { IconButton(onClick = { nav.back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
            actions = { TextButton(onClick = { vm.save { nav.back(); nav.tool(it) } }) { Text("Save") } })
    }, floatingActionButton = { ExtendedFloatingActionButton(onClick = { picking = true }, icon = { Icon(Icons.Outlined.Add, null) }, text = { Text("Add step") }) }) { pad ->
        LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 96.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                OutlinedTextField(vm.name, { vm.name = it }, label = { Text("Name") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(vm.description, { vm.description = it }, label = { Text("Description") }, modifier = Modifier.fillMaxWidth())
            }
            if (vm.errors.isNotEmpty()) item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Column(Modifier.padding(12.dp)) { vm.errors.forEach { Text("• $it", color = MaterialTheme.colorScheme.onErrorContainer) } }
                }
            }
            item { Row(verticalAlignment = Alignment.CenterVertically) { Text("Inputs", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f)); TextButton(onClick = { addInput = true }) { Text("Add text input") } } }
            items(vm.inputs.toList(), key = { "in-" + it.id }) { f ->
                ListItem(headlineContent = { Text(f.label) }, supportingContent = { Text("\$input.${f.id} · ${f.component}") },
                    trailingContent = { IconButton(onClick = { vm.inputs.remove(f) }) { Icon(Icons.Outlined.Close, "Remove") } })
            }
            item { Text("Steps", style = MaterialTheme.typography.titleSmall) }
            items(vm.steps.size) { i ->
                val s = vm.steps[i]; val op = vm.repo.registry[s.operation]
                Card(Modifier.fillMaxWidth().clickable { editing = i }) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${i + 1}", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(end = 12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(s.label ?: op?.title ?: s.operation, style = MaterialTheme.typography.titleSmall)
                            Text(s.args.entries.joinToString(" · ") { "${it.key}=${it.value}" }.take(140), style = MaterialTheme.typography.bodySmall)
                            val flags = listOfNotNull(s.runIf?.let { "if $it" }, s.retries.takeIf { it > 0 }?.let { "retry ×$it" }, "asks first".takeIf { s.confirm }, "continues on error".takeIf { s.onError == "continue" })
                            if (flags.isNotEmpty()) Text(flags.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                        }
                        IconButton(enabled = i > 0, onClick = { vm.steps.add(i - 1, vm.steps.removeAt(i)) }) { Icon(Icons.Outlined.ArrowUpward, "Move up") }
                        IconButton(onClick = { vm.steps.removeAt(i) }) { Icon(Icons.Outlined.Delete, "Remove") }
                    }
                }
            }
        }
    }

    if (picking) ModalBottomSheet(onDismissRequest = { picking = false }) {
        var q by remember { mutableStateOf("") }
        OutlinedTextField(q, { q = it }, label = { Text("Search operations") }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        LazyColumn(Modifier.heightIn(max = 520.dp)) {
            vm.repo.registry.byCategory().forEach { (cat, ops) ->
                val f = ops.filter { q.isBlank() || it.title.contains(q, true) || it.description.contains(q, true) }
                if (f.isNotEmpty()) {
                    item { Text(cat, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp)) }
                    items(f, key = { it.id }) { op -> ListItem(headlineContent = { Text(op.title) }, supportingContent = { Text(op.description, maxLines = 2) },
                        modifier = Modifier.clickable { vm.addStep(op); picking = false }) }
                }
            }
        }
    }

    editing?.let { i ->
        val s = vm.steps.getOrNull(i) ?: return@let
        val op = vm.repo.registry[s.operation] ?: return@let
        val args = remember(i) { mutableStateMapOf<String, String>().apply { putAll(s.args) } }
        var runIf by remember(i) { mutableStateOf(s.runIf ?: "") }
        var retries by remember(i) { mutableIntStateOf(s.retries) }
        var confirm by remember(i) { mutableStateOf(s.confirm) }
        var cont by remember(i) { mutableStateOf(s.onError == "continue") }
        val sources = vm.inputs.map { "\$input.${it.id}" } + vm.steps.take(i).flatMap { p -> (vm.repo.registry[p.operation]?.outputs ?: emptyList()).map { "\$step.${p.id}.${it.name}" } }
        AlertDialog(onDismissRequest = { editing = null }, title = { Text(op.title) }, text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(op.inputs) { p ->
                    var menu by remember { mutableStateOf(false) }
                    OutlinedTextField(args[p.name] ?: "", { args[p.name] = it }, label = { Text(p.label + if (p.choices.isNotEmpty()) " (${p.choices.joinToString("/")})" else "") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        trailingIcon = { IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.Link, "Bind") }
                            DropdownMenu(menu, { menu = false }) { sources.forEach { src -> DropdownMenuItem(text = { Text(src) }, onClick = { args[p.name] = src; menu = false }) } } })
                }
                item { OutlinedTextField(runIf, { runIf = it }, label = { Text("Run only if (e.g. \$input.flag)") }, singleLine = true, modifier = Modifier.fillMaxWidth()) }
                item { Row(verticalAlignment = Alignment.CenterVertically) { Text("Retries: $retries", Modifier.weight(1f)); Slider(retries.toFloat(), { retries = it.toInt() }, valueRange = 0f..3f, steps = 2, modifier = Modifier.width(140.dp)) } }
                item { Row(verticalAlignment = Alignment.CenterVertically) { Text("Ask before running", Modifier.weight(1f)); Switch(confirm || op.requiresConfirmation, { confirm = it }, enabled = !op.requiresConfirmation) } }
                item { Row(verticalAlignment = Alignment.CenterVertically) { Text("Continue if this step fails", Modifier.weight(1f)); Switch(cont, { cont = it }) } }
            }
        }, confirmButton = { TextButton(onClick = {
            vm.steps[i] = s.copy(args = args.filterValues { it.isNotBlank() }, runIf = runIf.ifBlank { null }, retries = retries, confirm = confirm || op.requiresConfirmation, onError = if (cont) "continue" else "stop")
            editing = null
        }) { Text("Done") } }, dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } })
    }

    if (addInput) {
        var idText by remember { mutableStateOf("") }; var label by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { addInput = false }, title = { Text("Text input") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(idText, { idText = it.filter { c -> c.isLetterOrDigit() || c == '_' } }, label = { Text("Id (letters/digits)") }, singleLine = true)
                OutlinedTextField(label, { label = it }, label = { Text("Label") }, singleLine = true)
            }
        }, confirmButton = { TextButton(onClick = { vm.addTextInput(idText, label); addInput = false }) { Text("Add") } }, dismissButton = { TextButton(onClick = { addInput = false }) { Text("Cancel") } })
    }
}
