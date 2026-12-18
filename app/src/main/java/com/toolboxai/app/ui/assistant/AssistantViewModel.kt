package com.toolboxai.app.ui.assistant

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.toolboxai.app.ai.AiClient
import com.toolboxai.app.ai.AssistantReply
import com.toolboxai.app.ai.Orchestrator
import com.toolboxai.app.ai.Part
import com.toolboxai.app.ai.ToolDraft
import com.toolboxai.app.ai.Turn
import com.toolboxai.app.data.ToolRepository
import com.toolboxai.app.data.db.ChatDao
import com.toolboxai.app.data.db.ConversationEntity
import com.toolboxai.app.data.db.JobDao
import com.toolboxai.app.data.db.JobEntity
import com.toolboxai.app.data.db.MessageEntity
import com.toolboxai.app.data.settings.SettingsRepository
import com.toolboxai.app.di.AppJson
import com.toolboxai.app.engine.Args
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.OpContext
import com.toolboxai.app.engine.OutputStore
import com.toolboxai.app.engine.ParamType
import com.toolboxai.app.engine.Value
import com.toolboxai.app.engine.ops.DocLoader
import com.toolboxai.app.engine.ops.ImageIO
import com.toolboxai.app.docs.OfficeReader
import com.toolboxai.app.miniapp.Bindings
import com.toolboxai.app.miniapp.MiniApp
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.inject.Inject

@Serializable
data class AttachmentMeta(val uri: String, val name: String, val mime: String, val size: Long)

@Serializable
data class MessagePayload(val reply: AssistantReply? = null, val draft: ToolDraft? = null, val runOutput: String? = null, val savedToolId: String? = null)

data class PendingAttachment(val uri: Uri, val name: String, val mime: String, val size: Long)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class AssistantViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val chat: ChatDao,
    private val jobs: JobDao,
    private val orchestrator: Orchestrator,
    private val ai: AiClient,
    private val tools: ToolRepository,
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
) : ViewModel() {
    val conversationId = MutableStateFlow<String?>(null)
    val conversations = chat.conversations().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val messages = conversationId.flatMapLatest { id -> if (id == null) flowOf(emptyList()) else chat.messages(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val attachments = mutableStateListOf<PendingAttachment>()
    var busy by mutableStateOf(false); private set
    var status by mutableStateOf<String?>(null); private set
    var error by mutableStateOf<String?>(null)
    var consentRequest by mutableStateOf<Pair<String, List<PendingAttachment>>?>(null)
    var editingTool by mutableStateOf<MiniApp?>(null); private set
    var configured by mutableStateOf(true); private set
    private var job: Job? = null
    private var tts: TextToSpeech? = null
    private var pendingText: String? = null

    init {
        viewModelScope.launch {
            configured = ai.isConfigured()
            val s = settings.current()
            if (s.retentionDays > 0) chat.purgeOlderThan(System.currentTimeMillis() - s.retentionDays * 86_400_000L)
        }
    }

    fun refreshConfigured() = viewModelScope.launch { configured = ai.isConfigured() }

    fun startEditing(toolId: String) = viewModelScope.launch {
        tools.load(toolId)?.first?.let { editingTool = it; newConversation("Edit: ${it.name}") }
    }
    fun stopEditing() { editingTool = null }

    fun open(id: String) { conversationId.value = id }

    fun newConversation(title: String = "New conversation") = viewModelScope.launch {
        val c = ConversationEntity(UUID.randomUUID().toString(), title); chat.upsertConversation(c); conversationId.value = c.id
    }

    fun deleteConversation(id: String) = viewModelScope.launch { chat.deleteMessages(id); chat.deleteConversation(id); if (conversationId.value == id) conversationId.value = null }

    fun attach(uri: Uri) {
        val i = runCatching { FileIO.info(ctx, uri) }.getOrNull() ?: return
        attachments += PendingAttachment(uri, i.name, i.mime ?: "application/octet-stream", i.size)
    }

    fun send(text: String) {
        if (text.isBlank() && attachments.isEmpty()) return
        val files = attachments.toList()
        viewModelScope.launch {
            if (files.isNotEmpty() && settings.current().askBeforeUpload) {
                pendingText = text; consentRequest = ai.providerLabel() to files; return@launch
            }
            doSend(text, files)
        }
    }

    fun consent(approved: Boolean) {
        val files = consentRequest?.second ?: emptyList(); consentRequest = null
        val text = pendingText ?: ""; pendingText = null
        if (approved) viewModelScope.launch { doSend(text, files) } else error = "Nothing was sent. Remove the attachments or approve the upload."
    }

    private suspend fun doSend(text: String, files: List<PendingAttachment>) {
        if (!ai.isConfigured()) { configured = false; error = "Connect an AI provider in Settings → AI first."; return }
        val cid = conversationId.value ?: UUID.randomUUID().toString().also {
            chat.upsertConversation(ConversationEntity(it, text.take(48).ifBlank { files.firstOrNull()?.name ?: "Conversation" })); conversationId.value = it
        }
        attachments.clear()
        val keep = settings.current().keepHistory
        chat.insertMessage(MessageEntity(UUID.randomUUID().toString(), cid, "user", text,
            attachmentsJson = if (files.isEmpty()) null else AppJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(AttachmentMeta.serializer()), files.map { AttachmentMeta(it.uri.toString(), it.name, it.mime, it.size) })))
        val jobId = UUID.randomUUID().toString()
        jobs.upsert(JobEntity(jobId, "AI: ${text.take(40).ifBlank { "attachment" }}", "ai", "running"))
        busy = true; status = if (files.isNotEmpty()) "Reading attachments on device…" else "Thinking…"
        job = viewModelScope.launch {
            try {
                val history = buildHistory(cid, files)
                status = "Thinking…"
                val (reply, draft) = orchestrator.reply(history, editingTool)
                if (draft != null) status = "Validated and tested"
                val payload = MessagePayload(reply = reply.copy(tool = null), draft = draft, runOutput = if (reply.type == "run") executeRun(reply) else null)
                chat.insertMessage(MessageEntity(UUID.randomUUID().toString(), cid, "assistant", reply.text, payloadJson = AppJson.encodeToString(MessagePayload.serializer(), payload)))
                chat.upsertConversation(ConversationEntity(cid, conversations.value.firstOrNull { it.id == cid }?.title ?: text.take(48), updatedAt = System.currentTimeMillis()))
                jobs.upsert(JobEntity(jobId, "AI: ${text.take(40)}", "ai", "succeeded", 1f, finishedAt = System.currentTimeMillis()))
            } catch (e: kotlinx.coroutines.CancellationException) {
                jobs.upsert(JobEntity(jobId, "AI: ${text.take(40)}", "ai", "cancelled", finishedAt = System.currentTimeMillis())); throw e
            } catch (e: Exception) {
                error = e.message
                jobs.upsert(JobEntity(jobId, "AI: ${text.take(40)}", "ai", "failed", finishedAt = System.currentTimeMillis(), error = e.message))
            } finally {
                busy = false; status = null
                if (!keep) { chat.deleteMessages(cid) }
            }
        }
    }

    fun cancel() { job?.cancel(); busy = false; status = null }

    /** Extract attachment content locally; only text/derived content (or a downscaled image) is sent. */
    private suspend fun buildHistory(cid: String, files: List<PendingAttachment>): List<Turn> = withContext(Dispatchers.IO) {
        val msgs = chat.messagesOnce(cid).takeLast(30)
        val turns = msgs.dropLast(1).map { m ->
            val content = if (m.role == "assistant") {
                val p = m.payloadJson?.let { runCatching { AppJson.decodeFromString(MessagePayload.serializer(), it) }.getOrNull() }
                m.text + (p?.draft?.let { "\n[Generated tool ${it.definition.id} v${it.definition.version}]" } ?: "") + (p?.runOutput?.let { "\n[Result]\n${it.take(2000)}" } ?: "")
            } else m.text
            Turn.text(if (m.role == "assistant") "assistant" else "user", content.ifBlank { "(attachment)" })
        }.toMutableList()
        val parts = mutableListOf<Part>()
        files.forEach { f ->
            when {
                f.mime.startsWith("image/") -> {
                    val bmp = ImageIO.scaleToFit(ImageIO.decode(ctx, f.uri, 2000), 1568, 1568)
                    val out = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    parts += Part.Image("image/jpeg", Base64.getEncoder().encodeToString(out.toByteArray()))
                    parts += Part.Text("[Attached image: ${f.name}]")
                }
                else -> {
                    val text = runCatching {
                        when (FileIO.extension(f.name)) {
                            "pdf", "docx", "odt", "rtf" -> OfficeReader.plainText(DocLoader.document(ctx, f.uri))
                            "xlsx", "ods", "csv" -> com.toolboxai.app.docs.Csv.write(com.toolboxai.app.docs.Csv.fromSheet(DocLoader.workbook(ctx, f.uri).sheets.first()).take(400))
                            "pptx", "odp" -> DocLoader.presentation(ctx, f.uri).slides.joinToString("\n\n") { "# ${it.title}\n${it.body}" }
                            else -> FileIO.readText(ctx, f.uri, 400_000)
                        }
                    }.getOrElse { "(Could not read ${f.name}: ${it.message})" }
                    parts += Part.Text("[Attached file: ${f.name}, ${f.size} bytes]\n" + text.take(120_000))
                }
            }
        }
        parts += Part.Text(msgs.last().text.ifBlank { "Please look at the attached file(s)." })
        turns += Turn("user", parts)
        turns
    }

    /** Executes a single registered operation the AI asked to run (text inputs only, no permissions beyond none). */
    private suspend fun executeRun(reply: AssistantReply): String {
        val r = reply.run ?: return "No operation given"
        val op = r.operation?.let { tools.registry[it] } ?: return "Unknown operation ${r.operation}"
        if (op.capabilities.isNotEmpty() || op.inputs.any { it.type in setOf(ParamType.FILE, ParamType.FILES, ParamType.IMAGE, ParamType.IMAGES) })
            return "“${op.title}” needs files or permissions — open it from the Toolbox to run it."
        return runCatching {
            val args = op.inputs.associate { p -> p.name to Bindings.coerce(r.args[p.name]?.let { Value.Text(it) }, p) }.filterValues { it != null }.mapValues { it.value!! }
            val res = op.execute(OpContext(ctx, emptySet(), tools.limits(), http, OutputStore(ctx)), Args(args))
            res.entries.joinToString("\n\n") { (k, v) -> "$k:\n${v.asText()}" }
        }.getOrElse { "Error: ${it.message}" }
    }

    fun saveDraft(messageId: String, draft: ToolDraft, onSaved: (String) -> Unit) = viewModelScope.launch {
        val caps = draft.definition.permissions.mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet()
        // Read-only/local capabilities are granted now; NETWORK and WRITE_FILES are asked for on first run.
        tools.save(draft.definition, "ai", draft.testStatus, granted = caps - Capability.NETWORK - Capability.WRITE_FILES)
            .onSuccess { e ->
                editingTool = null
                chat.messagesOnce(conversationId.value ?: return@onSuccess).firstOrNull { it.id == messageId }?.let { m ->
                    val p = m.payloadJson?.let { AppJson.decodeFromString(MessagePayload.serializer(), it) } ?: MessagePayload()
                    chat.insertMessage(m.copy(payloadJson = AppJson.encodeToString(MessagePayload.serializer(), p.copy(savedToolId = e.id))))
                }
                onSaved(e.id)
            }.onFailure { error = it.message }
    }

    fun speak(text: String) {
        val t = tts
        if (t == null) tts = TextToSpeech(ctx) { s -> if (s == TextToSpeech.SUCCESS) { tts?.language = Locale.getDefault(); tts?.speak(text.take(3900), TextToSpeech.QUEUE_FLUSH, null, "msg") } }
        else t.speak(text.take(3900), TextToSpeech.QUEUE_FLUSH, null, "msg")
    }
    fun stopSpeaking() { tts?.stop() }

    override fun onCleared() { tts?.shutdown() }
}
