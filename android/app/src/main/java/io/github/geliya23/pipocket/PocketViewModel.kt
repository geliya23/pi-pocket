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
    val sessionCursor: String? = null, val pendingCount: Int = 0,
    val draftText: String = "", val draftType: String = "prompt", val outbox: OutboxEntry? = null,
    val extensionUi: ExtensionUiState = ExtensionUiState(), val commands: List<DiscoveredCommand> = emptyList(),
    val extensionDrafts: Map<String, String> = emptyMap(), val extensionSelections: Map<String, String> = emptyMap()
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
    private var persistJob: Job? = null
    private var receiptDeadline: Job? = null
    private var stopAfterClear: String? = null
    private var restoring = false
    private fun change(block: (UiState) -> UiState) { mutable.value = block(mutable.value) }
    private fun current(generation: Int) = generation == requestGeneration
    private fun beginOperation(): Int { operationGeneration++; return operationGeneration }
    private fun operationCurrent(id: Int) = id == operationGeneration

    init {
        try {
            val saved = settings.loadBundle()
            api.config = saved.config
            val outbox = saved.session.outbox?.let { OutboxEntry.from(it) }?.let {
                if (it.status == OutboxStatus.SENDING) it.copy(status = OutboxStatus.UNCERTAIN, reason = "应用曾退出，尚未收到明确回执；请检查历史") else it
            }
            change { it.copy(
                projectId = saved.session.projectId, sessionId = saved.session.sessionId,
                draftText = saved.session.draftText, draftType = saved.session.draftType,
                attachments = saved.session.draftAttachments, outbox = outbox,
                pendingCount = if (outbox?.status == OutboxStatus.UNCERTAIN) 1 else 0,
                status = if (saved.session.sessionId.isNotBlank()) "已恢复上次会话，正在准备连接" else it.status
            ) }
            if (outbox?.status == OutboxStatus.UNCERTAIN) pending.add(outbox.id)
        } catch (e: Exception) { change { it.copy(status = "保存的连接配置不可用，请重新输入", diagnostic = ConnectionErrors.describe(e)) } }
        viewModelScope.launch {
            while (isActive) {
                delay(1000)
                if (foreground) change { value ->
                    val ui = ExtensionUiReducer.expire(value.extensionUi, System.currentTimeMillis())
                    value.copy(extensionUi = ui,
                        extensionDrafts = value.extensionDrafts.filterKeys { it in ui.pending },
                        extensionSelections = value.extensionSelections.filterKeys { it in ui.pending })
                }
            }
        }
        viewModelScope.launch {
            for (event in events) {
                try { handle(event) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { error(e) }
            }
        }
    }

    private fun snapshot(): PersistedSession {
        val value = state.value
        return PersistedSession(value.projectId, value.sessionId, value.draftText, value.draftType, value.attachments, value.outbox?.persisted())
    }

    private fun persist(debounce: Boolean = false) {
        persistJob?.cancel()
        val config = api.config
        val saved = snapshot()
        if (config.token.isBlank()) return
        persistJob = viewModelScope.launch {
            if (debounce) delay(250)
            try { settings.save(config, saved) }
            catch (e: Exception) { error(e) }
        }
    }

    fun updateDraft(text: String, type: String? = null) {
        if (state.value.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) return
        change { it.copy(draftText = text.take(256 * 1024), draftType = type ?: it.draftType) }
        persist(debounce = true)
    }

    private fun markUncertain(reason: String) {
        extensionDisconnected()
        receiptDeadline?.cancel()
        stopAfterClear = null
        change { value -> value.copy(outbox = value.outbox?.let {
            it.uncertain(reason)
        }) }
        persist()
    }

    fun restoreOutboxDraft() {
        val outbox = state.value.outbox ?: return
        if (outbox.status == OutboxStatus.ACCEPTED) {
            change { it.copy(status = "该消息已被 Pi 接受，不恢复为待发送草稿，避免重复执行") }
            return
        }
        if (outbox.status == OutboxStatus.SENDING || outbox.status == OutboxStatus.UNCERTAIN) {
            change { it.copy(status = "请先同步历史并确认未回执指令；不会自动重发") }
            return
        }
        change { it.copy(draftText = outbox.text, draftType = outbox.type, attachments = outbox.pendingImages(), outbox = null, status = "已恢复草稿；请检查后手动发送") }
        persist()
    }

    fun reopenSession() {
        val value = state.value
        if (value.projectId.isNotBlank() && value.sessionId.isNotBlank()) selectSession(value.projectId, value.sessionId)
    }

    /** Clear queued work first only when explicitly requested; abort alone may continue remaining queues. */
    fun stop(clearQueued: Boolean = false) {
        if (!clearQueued) { rpc("abort"); return }
        val id = java.util.UUID.randomUUID().toString()
        if (sendRpc("clear_queue", id = id)) stopAfterClear = id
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
        markUncertain("连接配置已改变，旧命令是否接受未知；未自动重发")
        api.disconnect(); retry?.cancel(); sessionEpoch++
        persistJob?.cancel()
        val sameConnection = normalized.host == api.config.host && normalized.token == api.config.token
        if (!sameConnection && (state.value.draftText.isNotBlank() || state.value.attachments.isNotEmpty() || state.value.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN))) {
            change { it.copy(connected = false, status = "当前连接仍有草稿或未确认消息；请先处理发送箱并清除草稿，再更换服务器或令牌") }
            return viewModelScope.launch { }
        }
        val saved = if (sameConnection) snapshot() else PersistedSession()
        return run { _ ->
            settings.save(normalized, saved)
            if (!current(generation)) return@run
            if (!sameConnection) pending.clear()
            api.config = normalized
            change { if (sameConnection) it.copy(connected = false, status = "配置已保存，正在检查服务器") else UiState(status = "配置已保存，正在检查服务器", diagnostic = "已保存 HTTPS 地址和令牌（令牌不会显示）") }
            loadProjects().join()
            if (sameConnection && state.value.sessionId.isNotBlank()) restoreLastSession()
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
            if (state.value.sessionId.isNotBlank() && !state.value.conversation.exited) {
                if (!state.value.serverReachable) restoreLastSession() else connect()
            } else if (api.config.token.isNotBlank() && state.value.sessionId.isBlank()) loadProjects()
        } else {
            markUncertain("已离开前台，尚未收到明确回执；请检查历史")
            persist()
            retry?.cancel(); api.disconnect()
            change { it.copy(connected = false, status = if (it.sessionId.isBlank()) it.status else "已在后台断开；服务器任务仍会继续") }
            updates.cancelDownload()
        }
    }

    private fun restoreLastSession() {
        if (restoring) return
        restoring = true
        val project = state.value.projectId
        val session = state.value.sessionId
        viewModelScope.launch {
            try {
                loadProjects().join()
                if (foreground && state.value.serverReachable && state.value.sessionId == session && state.value.projectId == project) {
                    if (state.value.projects.any { it.text("id") == project }) {
                        // Resuming through REST also restarts an idle/exited Pi process without replaying a prompt.
                        selectSession(project, session).join()
                    } else change { it.copy(connected = false, status = "上次工作空间已不存在，请重新选择；草稿仍保留") }
                }
            } finally { restoring = false }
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
        val extensionSupported = info.array("capabilities").any { (it as? JsonPrimitive)?.let { p -> p.isString && p.content == "extensionUi" } == true }
        change { it.copy(extensionUi = if (extensionSupported) it.extensionUi.copy(supported = true,
            notice = "扩展交互能力已确认，等待会话待办快照。") else ExtensionUiState()) }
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
        change { it.copy(sessions = ((if (more) it.sessions else emptyList()) + result.array("sessions").mapNotNull { e -> e as? JsonObject }).distinctBy { s -> s.text("id") }.takeLast(200), sessionCursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull, status = "会话列表已更新") }
    }

    fun selectSession(projectId: String, resumeId: String? = null) = run { _ ->
        val generation = requestGeneration
        val before = state.value
        if ((projectId != before.projectId || resumeId != before.sessionId) &&
            (before.draftText.isNotBlank() || before.attachments.isNotEmpty() || before.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN))) {
            change { it.copy(status = "当前会话仍有草稿或未确认消息；请先处理发送箱再切换") }
            return@run
        }
        val result = api.rest("/api/v1/sessions", buildJsonObject { put("projectId", projectId); resumeId?.let { put("resumeSessionId", it) } })
        if (!current(generation)) return@run
        val sameSession = result.text("sessionId") == state.value.sessionId && projectId == state.value.projectId
        markUncertain("会话已重新打开，旧命令是否接受未知；未自动重发")
        api.disconnect(); retry?.cancel(); sessionEpoch++
        if (!sameSession) pending.clear()
        change { it.copy(sessionId = result.text("sessionId"), projectId = projectId, conversation = Conversation(),
            draftText = if (sameSession) it.draftText else "", draftType = if (sameSession) it.draftType else "prompt",
            outbox = if (sameSession) it.outbox else null, attachments = if (sameSession) it.attachments else emptyList(),
            pendingCount = pending.size, historyCursor = null, connected = false,
            extensionUi = if (sameSession) it.extensionUi.copy(snapshotReady = false) else ExtensionUiState(supported = it.extensionUi.supported,
                notice = if (it.extensionUi.supported) "等待会话扩展待办快照。" else ExtensionUiState().notice),
            commands = if (sameSession) it.commands else emptyList(),
            extensionDrafts = if (sameSession) it.extensionDrafts else emptyMap(), extensionSelections = if (sameSession) it.extensionSelections else emptyMap(),
            status = "会话已选择，正在连接 WebSocket", diagnostic = "项目已确认，正在建立会话实时连接") }
        persist()
        resync(); connect()
    }

    private fun connect() {
        if (!foreground || state.value.sessionId.isBlank() || state.value.conversation.exited) return
        retry?.cancel()
        val epoch = sessionEpoch
        change { it.copy(connected = false, status = "正在连接会话 WebSocket…", diagnostic = "服务器可达；正在验证会话实时通道") }
        try {
            api.open(state.value.sessionId, state.value.conversation.seq, { event ->
                if (epoch == sessionEpoch && !events.trySend(event).isSuccess && recoveryScheduled.compareAndSet(false, true)) {
                    api.disconnect()
                    viewModelScope.launch { try { markUncertain("实时事件缓冲溢出，未回执消息请检查历史"); resync(); connect() } catch (e: Exception) { error(e) } finally { recoveryScheduled.set(false) } }
                }
            }, { reason -> viewModelScope.launch { if (epoch == sessionEpoch) disconnected(reason) } })
        } catch (e: Exception) { error(e) }
    }

    private fun disconnected(reason: String) {
        markUncertain("连接已断开，消息是否接受未知；请检查历史")
        change { it.copy(connected = false, status = "会话 WebSocket 已断开", diagnostic = reason) }
        if (foreground && !state.value.conversation.exited) {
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
        } else if (state.value.conversation.exited) reopenSession() else connect()
    }
    fun refreshHistory() = run { _ -> resync(); reconnect() }
    fun acknowledgeUncertain() {
        if (state.value.outbox?.status == OutboxStatus.SENDING) return
        pending.clear()
        change { it.copy(pendingCount = 0, outbox = it.outbox?.let { box ->
            if (box.status == OutboxStatus.UNCERTAIN) box.copy(status = OutboxStatus.REJECTED, reason = "已手动核对历史；请明确选择恢复草稿后再发送") else box
        }, status = "已确认不确定命令；未自动重发，可从发送箱恢复草稿") }
        persist()
    }

    fun discardDraft() {
        if (state.value.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) return
        change { it.copy(draftText = "", attachments = emptyList(), outbox = null) }
        persist()
    }

    private suspend fun handle(event: JsonObject) {
        if (event.text("sessionId").isNotBlank() && event.text("sessionId") != state.value.sessionId) return
        if (event.text("type") == "hello") {
            require(event.long("protocolVersion") == 1L) { "WebSocket 协议版本不兼容" }
            retries = 0
            change { it.copy(connected = true, serverReachable = true, status = if (pending.isEmpty()) "服务器已连接，会话实时通道已连接" else "实时通道已连接；有 ${pending.size} 个不确定命令，请检查历史", diagnostic = "WebSocket hello 已验证，协议版本 1") }
            extensionDisconnected()
            rpc("get_state"); rpc("get_available_models"); refreshCommands()
        }
        handleExtensionUi(event)
        val r = event.obj("record")
        if (r.text("type") == "response") {
            val success = (r["success"] as? JsonPrimitive)?.booleanOrNull
            if (success != null) pending.remove(r.text("id"))
            val data = r.obj("data")
            val outgoing = state.value.outbox
            if (outgoing?.id == r.text("id") && outgoing.type == r.text("command") && success != null && outgoing.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) {
                receiptDeadline?.cancel()
                if (success) change { it.copy(outbox = outgoing.resolve(r.text("id"), success, data.text("disposition")), draftText = "", attachments = emptyList(),
                    status = when (data.text("disposition")) { "queued" -> "消息已被 Pi 接受并排队"; "handled" -> "消息已由扩展处理"; else -> "消息已被 Pi 接受" }) }
                else if (r.flag("uncertain")) change { it.copy(outbox = outgoing.resolve(r.text("id"), success, uncertain = true),
                    draftText = outgoing.text, draftType = outgoing.type, attachments = outgoing.pendingImages(), status = "服务器无法确认 Pi 是否接受；请同步历史后核对，未自动重发") }
                else change { it.copy(outbox = outgoing.resolve(r.text("id"), success),
                    draftText = outgoing.text, draftType = outgoing.type, attachments = outgoing.pendingImages(), status = "消息被拒绝；输入和附件已保留，请检查后重试") }
                persist()
            } else if (success == false) change { it.copy(status = "服务器拒绝 ${r.text("command")} 命令；请检查当前状态后重试") }
            change { it.copy(pendingCount = pending.size) }
            if (stopAfterClear == r.text("id") && success != null) {
                stopAfterClear = null
                if (success) rpc("abort") else change { it.copy(status = "清空队列未成功，尚未停止；请检查后重试") }
            }
            if (success == true && r.text("command") == "clear_queue") {
                val returned = (data.array("steering") + data.array("followUp")).mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n\n")
                if (returned.isNotBlank()) {
                    change { it.copy(draftText = listOf(it.draftText, returned).filter(String::isNotBlank).joinToString("\n\n").take(256 * 1024), status = "已清空队列，未执行的文本已恢复到草稿") }
                    persist()
                }
            }
            if (success == true) when (r.text("command")) {
                "get_state" -> change { it.copy(conversation = it.conversation.copy(busy = data.flag("isStreaming")), model = data.obj("model").text("id")) }
                "get_available_models" -> change { it.copy(models = data.array("models").mapNotNull { m -> m as? JsonObject }.take(500)) }
                "get_commands" -> change { it.copy(commands = ExtensionUiProtocol.commands(data)) }
                "get_session_stats" -> change { it.copy(status = "会话统计：${data.toString().take(1600)}") }
                "set_model", "set_thinking_level", "set_session_name", "compact" -> change { it.copy(status = "${r.text("command")} 已完成") }
            }
        }
        val reduced = EventReducer.reduce(state.value.conversation, event)
        change { it.copy(conversation = reduced, connected = it.connected && !reduced.exited, status = if (reduced.exited) "Pi 进程已退出，请点击重新打开会话" else it.status) }
        if (reduced.exited) {
            markUncertain("Pi 进程已退出，未回执消息请核对历史；未自动重发")
            retry?.cancel(); api.disconnect()
        }
        if (reduced.resync && !reduced.exited) { try { resync() } catch (e: Exception) { error(e) } }
    }

    private suspend fun resync() {
        val session = state.value.sessionId
        if (session.isBlank()) return
        val result = api.rest(PocketApi.query("/api/v1/sessions/$session/history", "limit", "50"))
        if (session != state.value.sessionId) return
        change { it.copy(conversation = it.conversation.copy(rows = EventReducer.history(result.array("items")), seq = result.long("seq"), resync = false, activeMessageId = null, activeMessageRole = null), historyCursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull, status = "历史已同步；不确定的提示未自动重发", diagnostic = "会话历史已从服务器重新同步") }
        if (state.value.connected) rpc("get_state")
    }

    fun olderHistory() = run { _ ->
        check(!state.value.conversation.busy) { "请等待 Pi 空闲后再浏览更早历史" }
        val cursor = state.value.historyCursor ?: return@run
        val session = state.value.sessionId
        val result = api.rest(PocketApi.query("/api/v1/sessions/$session/history", "limit", "50", "before", cursor))
        if (session == state.value.sessionId) change { it.copy(conversation = it.conversation.copy(rows = (EventReducer.history(result.array("items")) + it.conversation.rows).distinctBy { r -> r.id }.take(200)), historyCursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull, status = "正在浏览更早历史；标题中的重新连接会回到最新状态") }
    }

    private fun extensionDisconnected() {
        change { value -> value.copy(extensionUi = value.extensionUi.copy(snapshotReady = false,
            deliveries = value.extensionUi.deliveries.mapValues { (_, delivery) ->
                if (delivery.status == ExtensionUiDeliveryStatus.SENT) delivery.copy(status = ExtensionUiDeliveryStatus.UNCERTAIN) else delivery
            })) }
    }

    private fun handleExtensionUi(event: JsonObject) {
        val now = System.currentTimeMillis()
        val before = state.value.extensionUi
        when (event.text("type")) {
            "extension_ui_pending" -> change { value ->
                val ui = ExtensionUiReducer.snapshot(value.extensionUi, event, now)
                value.copy(extensionUi = ui,
                    extensionDrafts = value.extensionDrafts.filterKeys { it in ui.pending },
                    extensionSelections = value.extensionSelections.filterKeys { it in ui.pending })
            }
            "extension_ui_ack", "extension_ui_rejected" -> {
                val requestId = event.text("requestId")
                val delivery = before.deliveries[requestId] ?: return
                if (event.text("id") != delivery.transportId || requestId in before.resolved) return
                if (event.text("type") == "extension_ui_ack" && event.text("status") != "accepted") return
                val accepted = event.text("type") == "extension_ui_ack"
                change { it.copy(extensionUi = it.extensionUi.copy(deliveries = it.extensionUi.deliveries +
                    (requestId to delivery.copy(status = if (accepted) ExtensionUiDeliveryStatus.ACCEPTED else ExtensionUiDeliveryStatus.REJECTED)),
                    notice = if (accepted) "桥接已接收扩展回复；不代表 Pi 回调已完成，等待请求结束事件。"
                        else "扩展回复被拒绝；未自动重发。请等待待办快照或在服务器端检查。")) }
            }
            "extension_ui_resolved" -> if (event.long("seq") > state.value.conversation.seq)
                change { it.copy(extensionUi = ExtensionUiReducer.resolved(it.extensionUi, event),
                    extensionDrafts = it.extensionDrafts - event.text("requestId"), extensionSelections = it.extensionSelections - event.text("requestId")) }
            "rpc" -> {
                // Old replay must not reopen or reapply UI; snapshot is the authoritative pending list.
                if (event.long("seq") <= state.value.conversation.seq) return
                val request = ExtensionUiProtocol.parse(event.obj("record"), now) ?: return
                val previousUi = state.value.extensionUi
                val nextUi = ExtensionUiReducer.request(previousUi, request, now)
                if (nextUi == previousUi) return
                change { it.copy(extensionUi = nextUi) }
                if (request.method == "set_editor_text" && state.value.extensionUi.suggestion != null) {
                    val value = state.value
                    if (value.draftText.isEmpty() && value.attachments.isEmpty() && value.outbox?.status !in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) {
                        change { it.copy(draftText = it.extensionUi.suggestion.orEmpty(), extensionUi = it.extensionUi.copy(suggestion = null,
                            notice = "扩展建议已填入空草稿；不会自动发送，请检查后手动发送。")) }
                        persist()
                    }
                }
            }
        }
    }

    fun updateExtensionDraft(requestId: String, text: String) {
        if (requestId !in state.value.extensionUi.pending || requestId in state.value.extensionUi.deliveries) return
        change { it.copy(extensionDrafts = it.extensionDrafts + (requestId to text.take(65536))) }
    }
    fun selectExtensionOption(requestId: String, option: String) {
        val request = state.value.extensionUi.pending[requestId] ?: return
        if (request.method != "select" || option !in request.options) return
        change { it.copy(extensionSelections = it.extensionSelections + (requestId to option)) }
    }
    fun respondExtensionUi(requestId: String, response: JsonObject): Boolean {
        val value = state.value
        val ui = value.extensionUi
        val request = ui.pending[requestId] ?: return false
        if (!ui.supported || !ui.snapshotReady || !value.connected || request.expired(System.currentTimeMillis()) ||
            requestId in ui.deliveries || requestId in ui.resolved || !ExtensionUiProtocol.validResponse(request, response)) return false
        val transportId = java.util.UUID.randomUUID().toString()
        // Record the attempt BEFORE handing bytes to OkHttp. Neither reconnect nor snapshot retries it.
        change { it.copy(extensionUi = ui.copy(deliveries = (ui.deliveries +
            (requestId to ExtensionUiDelivery(transportId, ExtensionUiDeliveryStatus.SENT))).entries.toList().takeLast(512).associate { entry -> entry.key to entry.value },
            notice = "扩展回复已提交传输；等待桥接回执，不会自动重发。")) }
        return try {
            api.sendExtensionUiResponse(requestId, response, transportId)
            true
        } catch (_: Exception) {
            change { it.copy(extensionUi = it.extensionUi.copy(deliveries = it.extensionUi.deliveries +
                (requestId to ExtensionUiDelivery(transportId, ExtensionUiDeliveryStatus.UNCERTAIN)),
                notice = "扩展回复传输状态不确定；可能已经送达，禁止自动重发，请等待快照。")) }
            false
        }
    }
    /** Only called by the explicit replace confirmation, never by incoming events. */
    fun applyExtensionSuggestion(): Boolean {
        val value = state.value
        val text = value.extensionUi.suggestion ?: return false
        if (value.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) return false
        change { it.copy(draftText = text, extensionUi = it.extensionUi.copy(suggestion = null,
            notice = "已按你的确认替换草稿；未发送。")) }
        persist()
        return true
    }
    fun refreshCommands() { if (state.value.connected) rpc("get_commands") }
    /** Extension /commands execute as prompt, never silently as queued steer/follow_up. */
    fun executeCommand(name: String, args: String): Boolean {
        val value = state.value
        if (value.commands.none { it.name == name } || args.length > 65536) return false
        if (value.conversation.busy) {
            change { it.copy(status = "请等待任务空闲后再执行命令；运行中普通消息会转为调整任务，不保证扩展命令执行。") }
            return false
        }
        if (value.draftText.isNotEmpty() || value.attachments.isNotEmpty() || value.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) {
            change { it.copy(status = "命令未执行：请先保留或处理现有草稿、附件与发送箱；不会覆盖你的输入。") }
            return false
        }
        return send("/$name" + if (args.isBlank()) "" else " ${args.trim()}", "prompt")
    }

    fun rpc(type: String, fields: JsonObject = buildJsonObject {}, attachments: List<String> = emptyList()): Boolean =
        sendRpc(type, fields, attachments)

    private fun sendRpc(type: String, fields: JsonObject = buildJsonObject {}, attachments: List<String> = emptyList(), id: String = java.util.UUID.randomUUID().toString()): Boolean {
        return try {
            check(state.value.connected && !state.value.conversation.exited) { "会话尚未连接，消息未发送" }
            check(pending.size < 32) { "未确认命令过多，请重新连接并检查历史" }
            api.send(buildJsonObject { put("type", type); fields.forEach { (k, v) -> put(k, v) } }, attachments, id)
            if (type in setOf("prompt", "steer", "follow_up", "abort", "set_model", "set_thinking_level", "compact", "clear_queue", "set_session_name")) pending.add(id)
            change { it.copy(pendingCount = pending.size) }; true
        } catch (e: Exception) { error(e); false }
    }

    fun send(text: String, type: String): Boolean {
        if (text.isBlank()) return false
        val before = state.value
        if (before.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) {
            change { it.copy(status = "请先等待回执，或同步历史并核对发送箱；不会重复发送") }
            return false
        }
        val effectiveType = if (type == "prompt" && before.conversation.busy) "steer" else type
        if (effectiveType !in setOf("prompt", "steer", "follow_up")) return false
        try {
            check(before.connected && !before.conversation.exited) { "会话尚未连接，消息未发送" }
            check(!before.uploading) { "请等待图片上传完成" }
            check(pending.size < 32) { "未确认命令过多，请重新连接并检查历史" }
            AttachmentBudget.validate(before.attachments.map { it.size })
            val entry = OutboxEntry(java.util.UUID.randomUUID().toString(), effectiveType, text,
                before.attachments.map { it.id }, before.attachments.map { it.size })
            change { it.copy(draftText = text, draftType = effectiveType, outbox = entry,
                status = if (effectiveType != type) "任务运行中，已改为调整任务；等待 Pi 明确回执，草稿仍保留" else "等待 Pi 明确回执；输入和附件仍保留") }
            // Persist before handing bytes to the socket. A crash from here can only become UNCERTAIN, never auto-replayed.
            persistJob?.cancel()
            settings.save(api.config, snapshot())
            try {
                api.send(buildJsonObject { put("type", effectiveType); put("message", text) }, before.attachments.map { it.id }, entry.id)
                pending.add(entry.id)
                change { it.copy(pendingCount = pending.size) }
            } catch (e: Exception) {
                pending.add(entry.id)
                markUncertain("传输未确认消息是否接受；请同步历史后核对，未自动重发")
                change { it.copy(pendingCount = pending.size, status = "发送状态不确定；草稿和附件仍保留，请检查发送箱") }
                return false
            }
            receiptDeadline?.cancel()
            receiptDeadline = viewModelScope.launch {
                delay(45_000)
                if (state.value.outbox?.id == entry.id && state.value.outbox?.status == OutboxStatus.SENDING) {
                    markUncertain("等待回执超时；请同步历史后人工核对，不能直接重复发送")
                    change { it.copy(status = "等待回执超时；草稿已保留，请检查历史和发送箱") }
                }
            }
            return true
        } catch (e: Exception) {
            change { it.copy(outbox = it.outbox?.let { box -> if (box.status == OutboxStatus.SENDING) box.copy(status = OutboxStatus.REJECTED, reason = "发送前检查或本地保存失败") else box }) }
            error(e)
            return false
        }
    }

    fun attach(uri: Uri) = run { _ ->
        check(state.value.outbox?.status !in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) { "请先处理发送箱中的未确认消息" }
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
            persist()
        } finally { change { it.copy(uploading = false) } }
    }

    fun clearAttachments() {
        if (state.value.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) return
        change { it.copy(attachments = emptyList()) }; persist()
    }
    override fun onCleared() { retry?.cancel(); persistJob?.cancel(); receiptDeadline?.cancel(); events.close(); updates.close(); api.close() }
}
