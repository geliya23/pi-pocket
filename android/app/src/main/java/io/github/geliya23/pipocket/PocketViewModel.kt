package io.github.geliya23.pipocket

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean

 data class UiState(
    val status: String = "Configure a host to begin", val conversation: Conversation = Conversation(),
    val projects: List<JsonObject> = emptyList(), val sessions: List<JsonObject> = emptyList(),
    val sessionId: String = "", val projectId: String = "", val connected: Boolean = false,
    val attachments: List<PendingImage> = emptyList(), val uploading: Boolean = false,
    val models: List<JsonObject> = emptyList(), val model: String = "", val historyCursor: String? = null,
    val sessionCursor: String? = null, val pendingCount: Int = 0
)
class PocketViewModel(application: Application) : AndroidViewModel(application) {
    val settings = SecureSettings(application)
    val api = PocketApi()
    val updates = UpdateManager(application, api.client, viewModelScope)
    private val mutable = MutableStateFlow(UiState())
    val state = mutable.asStateFlow()
    private val events = Channel<JsonObject>(64)
    private val recoveryScheduled = AtomicBoolean(false)
    private var foreground = false
    private var retry: Job? = null
    private var retries = 0
    private var sessionEpoch = 0
    private val pending = linkedSetOf<String>()
    private fun change(block: (UiState) -> UiState) { mutable.value = block(mutable.value) }
    init {
        try { api.config = settings.load() } catch (_: Exception) { change { it.copy(status = "Saved credentials unavailable; enter them again") } }
        viewModelScope.launch { for (event in events) { try { handle(event) } catch (e: CancellationException) { throw e } catch (e: Exception) { error(e) } } }
    }
    fun error(e: Throwable) { change { it.copy(status = e.message?.take(200) ?: "Operation failed") } }
    private fun run(block: suspend () -> Unit): Job = viewModelScope.launch { try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { error(e) } }
    fun save(config: ConnectionConfig) {
        run { withContext(Dispatchers.IO) { settings.save(config) }; api.disconnect(); sessionEpoch++; pending.clear(); api.config = config; change { UiState(status = "Configuration saved") }; loadProjects() }
    }
    fun foreground(active: Boolean) {
        foreground = active
        if (active) { if (state.value.sessionId.isNotBlank()) connect() else if (api.config.token.isNotBlank()) loadProjects() }
        else { retry?.cancel(); api.disconnect(); change { it.copy(connected = false, status = if (it.sessionId.isBlank()) it.status else "Disconnected in background; task remains on server") }; updates.cancelDownload() }
    }
    fun loadProjects() = run {
        val info = api.rest("/api/v1/info")
        require(info.long("protocolVersion") == 1L) { "Unsupported server protocol" }
        updates.serverVersion = info.text("serverVersion")
        updates.piVersion = info.text("piVersion")
        val projects = api.rest("/api/v1/projects").array("projects").mapNotNull { it as? JsonObject }.take(200)
        change { it.copy(projects = projects, status = "Choose a project / session • server ${info.text("serverVersion")}") }
    }
    fun loadSessions(projectId: String, more: Boolean = false) = run {
        val args = mutableListOf("projectId", projectId, "limit", "50")
        if (more) state.value.sessionCursor?.let { args.addAll(listOf("before", it)) }
        val result = api.rest(PocketApi.query("/api/v1/sessions", *args.toTypedArray()))
        change { it.copy(projectId = projectId, sessions = ((if (more) it.sessions else emptyList()) + result.array("sessions").mapNotNull { e -> e as? JsonObject }).distinctBy { s -> s.text("id") }.takeLast(200), sessionCursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull) }
    }
    fun selectSession(projectId: String, resumeId: String? = null) = run {
        val result = api.rest("/api/v1/sessions", buildJsonObject { put("projectId", projectId); resumeId?.let { put("resumeSessionId", it) } })
        api.disconnect(); retry?.cancel(); sessionEpoch++; pending.clear()
        change { it.copy(sessionId = result.text("sessionId"), projectId = projectId, conversation = Conversation(), attachments = emptyList(), pendingCount = 0, historyCursor = null) }
        resync(); connect()
    }
    private fun connect() {
        if (!foreground || state.value.sessionId.isBlank()) return
        retry?.cancel()
        val epoch = sessionEpoch
        change { it.copy(connected = false, status = "Connecting… No uncertain command is automatically resent.") }
        try {
            api.open(state.value.sessionId, state.value.conversation.seq, { event ->
                if (epoch == sessionEpoch && !events.trySend(event).isSuccess && recoveryScheduled.compareAndSet(false, true)) {
                    api.disconnect()
                    viewModelScope.launch { try { resync(); connect() } catch (e: Exception) { error(e) } finally { recoveryScheduled.set(false) } }
                }
            }, { viewModelScope.launch { if (epoch == sessionEpoch) disconnected() } })
        } catch (e: Exception) { error(e) }
    }
    private fun disconnected() {
        change { it.copy(connected = false, status = if (pending.isEmpty()) "Disconnected; reconnecting while foreground" else "Disconnected: ${pending.size} command(s) have uncertain acceptance. Check history before retrying.") }
        if (foreground) { retry?.cancel(); retry = viewModelScope.launch { delay((1000L shl retries.coerceAtMost(5)).coerceAtMost(30000)); retries++; connect() } }
    }
    fun reconnect() { retries = 0; connect() }
    fun refreshHistory() = run { resync(); reconnect() }
    fun acknowledgeUncertain() { pending.clear(); change { it.copy(pendingCount = 0, status = "Uncertain commands acknowledged locally; nothing resent") } }
    private suspend fun handle(event: JsonObject) {
        if (event.text("sessionId").isNotBlank() && event.text("sessionId") != state.value.sessionId) return
        if (event.text("type") == "hello") {
            require(event.long("protocolVersion") == 1L) { "Unsupported WebSocket protocol" }
            retries = 0
            change { it.copy(connected = true, status = if (pending.isEmpty()) "Connected" else "Connected • ${pending.size} uncertain commands; inspect history") }
            rpc("get_state"); rpc("get_available_models")
        }
        val r = event.obj("record")
        if (r.text("type") == "response") {
            pending.remove(r.text("id"))
            change { it.copy(pendingCount = pending.size) }
            if (r["success"] == JsonPrimitive(false)) change { it.copy(status = "Pi rejected ${r.text("command")}: ${r.text("error").take(160)}") }
            val data = r.obj("data")
            when (r.text("command")) {
                "get_state" -> change { it.copy(conversation = it.conversation.copy(busy = data.flag("isStreaming")), model = data.obj("model").text("id")) }
                "get_available_models" -> change { it.copy(models = data.array("models").mapNotNull { m -> m as? JsonObject }.take(500)) }
                "get_session_stats" -> change { it.copy(status = "Session statistics: ${data.toString().take(1600)}") }
                "set_model", "set_thinking_level", "set_session_name", "compact", "clear_queue" -> if (r["success"] != JsonPrimitive(false)) change { it.copy(status = "${r.text("command")} completed") }
            }
        }
        val reduced = EventReducer.reduce(state.value.conversation, event)
        change { it.copy(conversation = reduced, status = if (reduced.exited) "Pi process exited. Resume session to start again." else it.status) }
        if (reduced.resync) { try { resync() } catch (e: Exception) { error(e) } }
    }
    private suspend fun resync() {
        val session = state.value.sessionId
        if (session.isBlank()) return
        val result = api.rest(PocketApi.query("/api/v1/sessions/$session/history", "limit", "50"))
        if (session != state.value.sessionId) return
        change { it.copy(conversation = Conversation(EventReducer.history(result.array("items")), result.long("seq"), it.conversation.busy), historyCursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull, status = "History resynced; uncertain prompts were not resent") }
        if (state.value.connected) rpc("get_state")
    }
    fun olderHistory() = run {
        check(!state.value.conversation.busy) { "Wait until Pi settles before browsing earlier history" }
        val cursor = state.value.historyCursor ?: return@run
        val session = state.value.sessionId
        val result = api.rest(PocketApi.query("/api/v1/sessions/$session/history", "limit", "50", "before", cursor))
        if (session == state.value.sessionId) change { it.copy(conversation = it.conversation.copy(rows = (EventReducer.history(result.array("items")) + it.conversation.rows).distinctBy { r -> r.id }.take(200)), historyCursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull, status = "Browsing earlier history (200-row window). Title → Reconnect / resync returns to latest.") }
    }
    fun rpc(type: String, fields: JsonObject = buildJsonObject {}, attachments: List<String> = emptyList()): Boolean {
        return try {
            check(state.value.connected) { "Not connected; message not sent" }
            check(pending.size < 32) { "Too many unacknowledged commands; reconnect and inspect history" }
            val id = api.send(buildJsonObject { put("type", type); fields.forEach { (k, v) -> put(k, v) } }, attachments)
            if (type in setOf("prompt", "steer", "follow_up", "abort", "set_model", "set_thinking_level", "compact", "clear_queue", "set_session_name")) pending.add(id)
            change { it.copy(pendingCount = pending.size) }; true
        } catch (e: Exception) { error(e); false }
    }
    fun send(text: String, type: String): Boolean {
        if (text.isBlank()) return false
        if (state.value.attachments.isNotEmpty() && type != "prompt") { error(IllegalArgumentException("Images are supported on prompt only")); return false }
        try {
            check(!state.value.uploading) { "Wait for the image upload before sending" }
            AttachmentBudget.validate(state.value.attachments.map { it.size })
        } catch (e: Exception) { error(e); return false }
        if (!rpc(type, buildJsonObject { put("message", text) }, state.value.attachments.map { it.id })) return false
        change { it.copy(attachments = emptyList(), status = "Sent; awaiting acknowledgement. Do not retry unless confirmed absent.") }
        return true
    }
    fun attach(uri: Uri) = run {
        check(!state.value.uploading) { "Wait for image upload" }
        check(state.value.attachments.size < AttachmentBudget.MAX_IMAGES) { "At most four images per prompt" }
        val epoch = sessionEpoch
        change { it.copy(uploading = true) }
        try {
            val bytes = withContext(Dispatchers.IO) {
                val resolver = getApplication<Application>().contentResolver
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
                require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Unsupported image" }
                var sample = 1
                while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) sample *= 2
                val bitmap = resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: error("Image decode failed")
                try { val out = java.io.ByteArrayOutputStream(); bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out); require(out.size() <= 4 * 1024 * 1024) { "Image remains larger than 4 MiB" }; out.toByteArray() } finally { bitmap.recycle() }
            }
            check(epoch == sessionEpoch) { "Session changed; image was not attached" }
            // Reject before upload, then validate server-reported stored bytes and again at send.
            AttachmentBudget.validate(state.value.attachments.map { it.size } + bytes.size.toLong())
            val attachment = api.upload(bytes)
            check(epoch == sessionEpoch) { "Session changed; uploaded image was not attached" }
            require(attachment.long("size") == bytes.size.toLong() && attachment.text("id").isNotBlank()) { "Server image metadata mismatch" }
            val image = PendingImage(attachment.text("id"), attachment.long("size"))
            AttachmentBudget.validate(state.value.attachments.map { it.size } + image.size)
            change { it.copy(attachments = it.attachments + image, status = "Image uploaded; combined prompt budget 4 MiB") }
        } finally { change { it.copy(uploading = false) } }
    }
    fun clearAttachments() { change { it.copy(attachments = emptyList()) } }
    override fun onCleared() { retry?.cancel(); events.close(); updates.close(); api.close() }
}
