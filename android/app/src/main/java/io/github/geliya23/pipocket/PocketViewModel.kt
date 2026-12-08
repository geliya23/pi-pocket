package io.github.geliya23.pipocket

import android.app.Application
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
    val status: String = "请配置服务器地址和连接令牌",
    val conversation: Conversation = Conversation(),
    val projects: List<JsonObject> = emptyList(), val sessions: List<JsonObject> = emptyList(),
    val sessionId: String = "", val projectId: String = "", val connected: Boolean = false,
    val serverReachable: Boolean = false, val loading: Boolean = false,
    val diagnostic: String = "", val attachments: List<PendingImage> = emptyList(), val uploading: Boolean = false,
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
    private var requestGeneration = 0
    private var operationGeneration = 0
    private val pending = linkedSetOf<String>()
    private fun change(block: (UiState) -> UiState) { mutable.value = block(mutable.value) }
    private fun current(generation: Int) = generation == requestGeneration
    private fun beginOperation(): Int { operationGeneration++; return operationGeneration }
    private fun operationCurrent(id: Int) = id == operationGeneration

    init {
        try { api.config = settings.load() } catch (e: Exception) { change { it.copy(status = "保存的连接配置不可用，请重新输入", diagnostic = ConnectionErrors.describe(e)) } }
        viewModelScope.launch {
            for (event in events) {
                try { handle(event) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { error(e) }
            }
        }
    }

    fun error(e: Throwable) {
        val message = ConnectionErrors.describe(e)
        change { it.copy(status = message, diagnostic = message) }
    }

    private fun run(block: suspend (Int) -> Unit): Job {
        val op = beginOperation()
        val generation = requestGeneration
        return viewModelScope.launch {
            change { it.copy(loading = true) }
            try { block(op) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (operationCurrent(op) && current(generation)) error(e) }
            finally { if (operationCurrent(op) && current(generation)) change { it.copy(loading = false) } }
        }
    }

    /** Saves only a validated, normalized config. Validation is deliberately synchronous and not swallowed. */
    fun save(config: ConnectionConfig): Job {
        val normalized = SecureSettings.normalize(config)
        SecureSettings.validateConfig(normalized)
        requestGeneration++
        val generation = requestGeneration
        api.disconnect(); retry?.cancel(); sessionEpoch++
        return run { _ ->
            withContext(Dispatchers.IO) { settings.save(normalized) }
            if (!current(generation)) return@run
            pending.clear()
            api.config = normalized
            change { UiState(status = "配置已保存，正在检查服务器", diagnostic = "已保存 HTTPS 地址和令牌（令牌不会显示）") }
            loadProjects().join()
        }
    }

    /** Tests a candidate without changing saved config, projects, or the existing session WebSocket. */
    fun testConnection(candidate: ConnectionConfig? = null): Job {
        val normalized = SecureSettings.normalize(candidate ?: api.config)
        val diagnosticOnly = normalized != SecureSettings.normalize(api.config)
        val probe = beginOperation()
        val generation = requestGeneration
        fun active() = operationCurrent(probe) && current(generation)
        return viewModelScope.launch {
            if (active()) change { it.copy(loading = true, status = "正在检测服务器连接…", diagnostic = "步骤 1/3：检查 HTTPS 可达性") }
            try {
                val result = api.testConnection(normalized)
                if (active()) change {
                    it.copy(
                        serverReachable = if (diagnosticOnly) it.serverReachable else true,
                        status = if (diagnosticOnly) "连接检测成功（未保存配置）" else "服务器可达；认证成功",
                        diagnostic = "检测成功：HTTPS、认证、工作空间列表均正常（${result.projectCount} 个工作空间）"
                    )
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (active()) {
                    val message = ConnectionErrors.describe(e)
                    change { it.copy(serverReachable = if (diagnosticOnly) it.serverReachable else false, status = if (diagnosticOnly) "未保存配置检测失败" else message, diagnostic = message) }
                }
            } finally { if (active()) change { it.copy(loading = false) } }
        }
    }

    fun foreground(active: Boolean) {
        foreground = active
        if (active) {
            if (state.value.sessionId.isNotBlank()) connect()
            else if (api.config.token.isNotBlank()) loadProjects()
        } else {
            retry?.cancel(); api.disconnect()
            change { it.copy(connected = false, status = if (it.sessionId.isBlank()) it.status else "已在后台断开；服务器任务仍会继续") }
            updates.cancelDownload()
        }
    }

    fun loadProjects() = run { _ ->
        val generation = requestGeneration
        val configSnapshot = api.config
        change { it.copy(serverReachable = false, diagnostic = "步骤 1/3：检查 HTTPS 可达性") }
        api.health(configSnapshot)
        if (!current(generation)) return@run
        change { it.copy(diagnostic = "步骤 2/3：验证 connection token") }
        val info = api.restWith(configSnapshot, "/api/v1/info")
        if (!current(generation)) return@run
        require(info.long("protocolVersion") == 1L) { "服务器协议版本不兼容" }
        updates.serverVersion = info.text("serverVersion")
        updates.piVersion = info.text("piVersion")
        change { it.copy(diagnostic = "步骤 3/3：读取工作空间列表") }
        try {
            val projects = api.restWith(configSnapshot, "/api/v1/projects").array("projects").mapNotNull { it as? JsonObject }.take(200)
            if (!current(generation)) return@run
            change { it.copy(serverReachable = true, projects = projects, status = "服务器已连接，请选择工作空间或会话", diagnostic = "服务器可达；认证成功；已读取 ${projects.size} 个工作空间") }
        } catch (e: Exception) {
            if (current(generation)) change { it.copy(serverReachable = false) }
            throw e
        }
    }

    fun loadSessions(projectId: String, more: Boolean = false) = run { _ ->
        val generation = requestGeneration
        val args = mutableListOf("projectId", projectId, "limit", "50")
        if (more) state.value.sessionCursor?.let { args.addAll(listOf("before", it)) }
        val result = api.rest(PocketApi.query("/api/v1/sessions", *args.toTypedArray()))
        if (!current(generation)) return@run
        change { it.copy(projectId = projectId, sessions = ((if (more) it.sessions else emptyList()) + result.array("sessions").mapNotNull { e -> e as? JsonObject }).distinctBy { s -> s.text("id") }.takeLast(200), sessionCursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull, status = "会话列表已更新") }
    }

    fun selectSession(projectId: String, resumeId: String? = null) = run { _ ->
        val generation = requestGeneration
        val result = api.rest("/api/v1/sessions", buildJsonObject { put("projectId", projectId); resumeId?.let { put("resumeSessionId", it) } })
        if (!current(generation)) return@run
        api.disconnect(); retry?.cancel(); sessionEpoch++; pending.clear()
        change { it.copy(sessionId = result.text("sessionId"), projectId = projectId, conversation = Conversation(), attachments = emptyList(), pendingCount = 0, historyCursor = null, connected = false, status = "会话已选择，正在连接 WebSocket", diagnostic = "项目已确认，正在建立会话实时连接") }
        resync(); connect()
    }

    private fun connect() {
        if (!foreground || state.value.sessionId.isBlank()) return
        retry?.cancel()
        val epoch = sessionEpoch
        change { it.copy(connected = false, status = "正在连接会话 WebSocket…", diagnostic = "服务器可达；正在验证会话实时通道") }
        try {
            api.open(state.value.sessionId, state.value.conversation.seq, { event ->
                if (epoch == sessionEpoch && !events.trySend(event).isSuccess && recoveryScheduled.compareAndSet(false, true)) {
                    api.disconnect()
                    viewModelScope.launch { try { resync(); connect() } catch (e: Exception) { error(e) } finally { recoveryScheduled.set(false) } }
                }
            }, { reason -> viewModelScope.launch { if (epoch == sessionEpoch) disconnected(reason) } })
        } catch (e: Exception) { error(e) }
    }

    private fun disconnected(reason: String) {
        change { it.copy(connected = false, status = "会话 WebSocket 已断开", diagnostic = reason) }
        if (foreground) {
            retry?.cancel()
            retry = viewModelScope.launch { delay((1000L shl retries.coerceAtMost(5)).coerceAtMost(30000)); retries++; connect() }
        }
    }
    fun reconnect() {
        retries = 0
        if (state.value.sessionId.isBlank()) {
            requestGeneration++
            if (api.config.token.isBlank()) { change { it.copy(status = "请先配置 connection token", diagnostic = "没有会话，先保存服务器配置") }; return }
            loadProjects()
        } else connect()
    }
    fun refreshHistory() = run { _ -> resync(); reconnect() }
    fun acknowledgeUncertain() { pending.clear(); change { it.copy(pendingCount = 0, status = "已确认不确定命令；未自动重发") } }

    private suspend fun handle(event: JsonObject) {
        if (event.text("sessionId").isNotBlank() && event.text("sessionId") != state.value.sessionId) return
        if (event.text("type") == "hello") {
            require(event.long("protocolVersion") == 1L) { "WebSocket 协议版本不兼容" }
            retries = 0
            change { it.copy(connected = true, serverReachable = true, status = if (pending.isEmpty()) "服务器已连接，会话实时通道已连接" else "实时通道已连接；有 ${pending.size} 个不确定命令，请检查历史", diagnostic = "WebSocket hello 已验证，协议版本 1") }
            rpc("get_state"); rpc("get_available_models")
        }
        val r = event.obj("record")
        if (r.text("type") == "response") {
            pending.remove(r.text("id"))
            change { it.copy(pendingCount = pending.size) }
            if (r["success"] == JsonPrimitive(false)) change { it.copy(status = "服务器拒绝 ${r.text("command")} 命令：${r.text("error").take(160)}") }
            val data = r.obj("data")
            when (r.text("command")) {
                "get_state" -> change { it.copy(conversation = it.conversation.copy(busy = data.flag("isStreaming")), model = data.obj("model").text("id")) }
                "get_available_models" -> change { it.copy(models = data.array("models").mapNotNull { m -> m as? JsonObject }.take(500)) }
                "get_session_stats" -> change { it.copy(status = "会话统计：${data.toString().take(1600)}") }
                "set_model", "set_thinking_level", "set_session_name", "compact", "clear_queue" -> if (r["success"] != JsonPrimitive(false)) change { it.copy(status = "${r.text("command")} 已完成") }
            }
        }
        val reduced = EventReducer.reduce(state.value.conversation, event)
        change { it.copy(conversation = reduced, status = if (reduced.exited) "Pi 进程已退出，请恢复会话后重新启动" else it.status) }
        if (reduced.resync) { try { resync() } catch (e: Exception) { error(e) } }
    }

    private suspend fun resync() {
        val session = state.value.sessionId
        if (session.isBlank()) return
        val result = api.rest(PocketApi.query("/api/v1/sessions/$session/history", "limit", "50"))
        if (session != state.value.sessionId) return
        change { it.copy(conversation = Conversation(EventReducer.history(result.array("items")), result.long("seq"), it.conversation.busy), historyCursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull, status = "历史已同步；不确定的提示未自动重发", diagnostic = "会话历史已从服务器重新同步") }
        if (state.value.connected) rpc("get_state")
    }

    fun olderHistory() = run { _ ->
        check(!state.value.conversation.busy) { "请等待 Pi 空闲后再浏览更早历史" }
        val cursor = state.value.historyCursor ?: return@run
        val session = state.value.sessionId
        val result = api.rest(PocketApi.query("/api/v1/sessions/$session/history", "limit", "50", "before", cursor))
        if (session == state.value.sessionId) change { it.copy(conversation = it.conversation.copy(rows = (EventReducer.history(result.array("items")) + it.conversation.rows).distinctBy { r -> r.id }.take(200)), historyCursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull, status = "正在浏览更早历史；标题中的重新连接会回到最新状态") }
    }

    fun rpc(type: String, fields: JsonObject = buildJsonObject {}, attachments: List<String> = emptyList()): Boolean {
        return try {
            check(state.value.connected) { "会话尚未连接，消息未发送" }
            check(pending.size < 32) { "未确认命令过多，请重新连接并检查历史" }
            val id = api.send(buildJsonObject { put("type", type); fields.forEach { (k, v) -> put(k, v) } }, attachments)
            if (type in setOf("prompt", "steer", "follow_up", "abort", "set_model", "set_thinking_level", "compact", "clear_queue", "set_session_name")) pending.add(id)
            change { it.copy(pendingCount = pending.size) }; true
        } catch (e: Exception) { error(e); false }
    }

    fun send(text: String, type: String): Boolean {
        if (text.isBlank()) return false
        if (state.value.attachments.isNotEmpty() && type != "prompt") { error(IllegalArgumentException("图片仅支持 Prompt")); return false }
        try {
            check(!state.value.uploading) { "请等待图片上传完成" }
            AttachmentBudget.validate(state.value.attachments.map { it.size })
        } catch (e: Exception) { error(e); return false }
        if (!rpc(type, buildJsonObject { put("message", text) }, state.value.attachments.map { it.id })) return false
        change { it.copy(attachments = emptyList(), status = "消息已发送，等待服务器确认；不要在未检查历史前重试") }
        return true
    }

    fun attach(uri: Uri) = run { _ ->
        check(!state.value.uploading) { "请等待图片上传完成" }
        check(state.value.attachments.size < AttachmentBudget.MAX_IMAGES) { "每条提示最多四张图片" }
        val epoch = sessionEpoch
        change { it.copy(uploading = true, status = "正在处理图片…") }
        try {
            val bytes = withContext(Dispatchers.IO) {
                val resolver = getApplication<Application>().contentResolver
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
                require(bounds.outWidth > 0 && bounds.outHeight > 0) { "不支持的图片" }
                var sample = 1
                while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) sample *= 2
                val bitmap = resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: error("图片解码失败")
                try { val out = java.io.ByteArrayOutputStream(); bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out); require(out.size() <= 4 * 1024 * 1024) { "图片仍超过 4 MiB 限制" }; out.toByteArray() } finally { bitmap.recycle() }
            }
            check(epoch == sessionEpoch) { "会话已改变，图片未附加" }
            AttachmentBudget.validate(state.value.attachments.map { it.size } + bytes.size.toLong())
            val attachment = api.upload(bytes)
            check(epoch == sessionEpoch) { "会话已改变，已上传图片未附加" }
            require(attachment.long("size") == bytes.size.toLong() && attachment.text("id").isNotBlank()) { "服务器图片元数据不匹配" }
            val image = PendingImage(attachment.text("id"), attachment.long("size"))
            AttachmentBudget.validate(state.value.attachments.map { it.size } + image.size)
            change { it.copy(attachments = it.attachments + image, status = "图片已上传；当前提示合计上限 4 MiB") }
        } finally { change { it.copy(uploading = false) } }
    }

    fun clearAttachments() { change { it.copy(attachments = emptyList()) } }
    override fun onCleared() { retry?.cancel(); events.close(); updates.close(); api.close() }
}
