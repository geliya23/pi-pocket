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

/** Coalesces any number of in-flight triggers into one follow-up read. No timers or Android state. */
internal class StatsRefreshCoalescer {
    private var queued = false
    fun request(inFlight: Boolean): Boolean {
        if (inFlight) { queued = true; return false }
        return true
    }
    fun takePending(): Boolean = queued.also { queued = false }
    fun reset() { queued = false }
    fun remainingDelay(lastStartedAt: Long, now: Long): Long =
        if (lastStartedAt == Long.MIN_VALUE) 0 else (2_000 - (now - lastStartedAt)).coerceAtLeast(0)
}

 data class UiState(
    val status: String = "请配置服务器地址和连接令牌",
    val configured: Boolean = false, val connectionConnecting: Boolean = false, val issue: UiIssue? = null,
    val conversation: Conversation = Conversation(),
    val projects: List<JsonObject> = emptyList(), val sessions: List<JsonObject> = emptyList(),
    val sessionId: String = "", val projectId: String = "", val connected: Boolean = false,
    val serverReachable: Boolean = false, val loading: Boolean = false,
    val diagnostic: String = "", val attachments: List<PendingImage> = emptyList(), val uploading: Boolean = false,
    val models: List<JsonObject> = emptyList(), val model: String = "", val historyCursor: String? = null,
    val sessionCursor: String? = null, val pendingCount: Int = 0,
    val draftText: String = "", val draftType: String = "prompt", val outbox: OutboxEntry? = null,
    val extensionUi: ExtensionUiState = ExtensionUiState(), val commands: List<DiscoveredCommand> = emptyList(),
    val extensionDrafts: Map<String, String> = emptyMap(), val extensionSelections: Map<String, String> = emptyMap(),
    val sessionName: String = "", val modelOptions: List<ModelInfo> = emptyList(), val selectedModel: ModelInfo? = null,
    val thinkingLevel: String = "", val thinkingLevels: List<String> = emptyList(), val modelChanging: Boolean = false,
    val usage: SessionUsage? = null, val usageLoading: Boolean = false, val usageNotice: String = "尚未读取用量",
    val sessionQuery: String = "", val sessionSearchProject: String = "", val sessionSearchLoading: Boolean = false,
    val sessionSearchPartial: Boolean = false, val sessionSearchReasons: List<String> = emptyList(), val sessionSearchNotice: String = "",
    val historyBranchId: String? = null, val historyLoading: Boolean = false, val historyNotice: String = ""
) {
    /** Status is a transient notice only. Persistent UI health is derived from independent facts. */
    val presentation: UiPresentation get() {
        val locked = outbox?.unresolved == true
        val canSend = connected && !conversation.exited && !uploading && !locked && pendingCount < 32
        return UiPresentation(
            connection = when { !configured -> ConnectionPresentation.NOT_CONFIGURED; connected -> ConnectionPresentation.CONNECTED
                connectionConnecting -> ConnectionPresentation.CONNECTING; else -> ConnectionPresentation.DISCONNECTED },
            task = when { sessionId.isBlank() -> TaskPresentation.NO_SESSION; conversation.exited -> TaskPresentation.EXITED
                conversation.busy -> TaskPresentation.RUNNING; else -> TaskPresentation.IDLE },
            delivery = outbox?.status?.let { DeliveryPresentation.valueOf(it.name) } ?: DeliveryPresentation.NONE,
            canSendNow = canSend, canSendAfterCurrent = canSend,
            canSwitchSession = !SendPolicy.blocksSwitch(outbox, pendingCount, uploading),
            canResolveAsAlreadyReceived = outbox?.status == OutboxStatus.UNCERTAIN,
            canRestoreAfterReview = outbox?.canRestoreAfterReview == true,
            composerLocked = locked, pendingCommands = pendingCount, issue = issue)
    }
}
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
    private val drafts = DraftStore()
    private var receiptDeadline: Job? = null
    private var stopAfterClear: String? = null
    private var restoring = false
    private var searchGeneration = 0
    private var searchJob: Job? = null
    private var historyGeneration = 0
    private var selectionGeneration = 0
    private var modelGeneration = 0
    private val metadataTickets = linkedMapOf<String, RuntimeRequestIdentity>()
    private val metadataControls = linkedMapOf<String, RuntimeRequestIdentity>()
    private val statsRefresh = StatsRefreshCoalescer()
    private var statsFlightId: String? = null
    private var statsDeadline: Job? = null
    private var statsTrailing: Job? = null
    private var lastStatsAt = Long.MIN_VALUE
    private fun change(block: (UiState) -> UiState) { mutable.value = block(mutable.value) }
    private fun current(generation: Int) = generation == requestGeneration
    private fun beginOperation(): Int { operationGeneration++; return operationGeneration }
    private fun operationCurrent(id: Int) = id == operationGeneration

    init {
        try {
            val saved = settings.loadBundle()
            api.config = saved.config
            saved.drafts.forEach(drafts::put)
            val outbox = saved.session.outbox?.let { OutboxEntry.from(it) }?.let {
                if (it.status == OutboxStatus.SENDING) it.copy(status = OutboxStatus.UNCERTAIN, reason = "应用曾退出，尚未收到明确回执；请检查历史") else it
            }
            change { it.copy(
                configured = saved.config.token.isNotBlank(),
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
        drafts.put(saved)
        val savedDrafts = drafts.all()
        if (config.token.isBlank()) return
        persistJob = viewModelScope.launch {
            if (debounce) delay(250)
            try { settings.save(config, saved, savedDrafts) }
            catch (e: Exception) { error(e) }
        }
    }

    fun updateDraft(text: String, type: String? = null) {
        if (state.value.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) return
        change { it.copy(draftText = text.take(256 * 1024), draftType = type?.takeIf { candidate -> candidate in SendPolicy.types } ?: it.draftType) }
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

    /** For proven rejection only. Uncertain delivery requires the explicit review action below. */
    fun restoreOutboxDraft() {
        if (state.value.outbox?.status == OutboxStatus.REJECTED) restoreAfterReview()
        else recoveryBlocked("请先核对历史：已收到的消息不能恢复；不确定消息须明确确认未收到。")
    }

    /** Call only after the user explicitly confirms that history shows this instruction was received. */
    fun resolveAsAlreadyReceived(): Boolean {
        val box = state.value.outbox ?: return false
        if (box.status != OutboxStatus.UNCERTAIN) return false
        receiptDeadline?.cancel()
        pending.remove(box.id) // Other pending controls still belong to this session.
        change { it.copy(outbox = box.resolveAsAlreadyReceived(), pendingCount = pending.size,
            draftText = "", attachments = emptyList(), issue = null,
            status = "已标记为收到；不会恢复草稿或重发。这不代表服务器任务已完成。") }
        persist()
        return true
    }

    /** User reviewed history and explicitly confirmed NOT received; never call this for accepted work. */
    fun restoreAfterReview(): Boolean {
        val box = state.value.outbox ?: return false
        if (!box.canRestoreAfterReview) {
            recoveryBlocked("消息仍等待回执，或已确认收到；不能恢复或重发。")
            return false
        }
        receiptDeadline?.cancel()
        pending.remove(box.id)
        change { it.copy(draftText = box.text, draftType = box.draftType, attachments = box.pendingImages(),
            outbox = null, pendingCount = pending.size, issue = null, status = "已按核对结果恢复为草稿；尚未发送，请检查后手动发送。") }
        persist()
        return true
    }

    private fun recoveryBlocked(message: String) {
        change { it.copy(issue = UiIssue(UiIssueCode.RESTORE_NOT_ALLOWED, message), status = message) }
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

    /** The settings form closes only for Saved; preflight/storage failure leaves the old session intact. */
    fun save(config: ConnectionConfig, onComplete: ((SaveConnectionResult) -> Unit)? = null): Job =
        viewModelScope.launch { val result = saveConnection(config); onComplete?.invoke(result) }

    suspend fun saveConnection(config: ConnectionConfig): SaveConnectionResult {
        val normalized = SecureSettings.normalize(config)
        try { SecureSettings.validateConfig(normalized) }
        catch (e: Exception) { return saveFailed(e) }
        val before = state.value
        val configured = api.config.token.isNotBlank()
        val sameConnection = normalized.host == api.config.host && normalized.token == api.config.token
        drafts.put(snapshot())
        val unresolved = before.outbox?.unresolved == true || pending.isNotEmpty() || before.uploading
        if (SendPolicy.blocksConnectionChange(configured, sameConnection, drafts.hasContent(), unresolved)) {
            val issue = UiIssue(UiIssueCode.CONNECTION_HAS_DRAFTS,
                "旧连接仍有草稿、附件或未确认命令；请先处理，再更换服务器或令牌。现有连接未断开。")
            change { it.copy(issue = issue, status = issue.message) }
            return SaveConnectionResult.Blocked(issue)
        }
        // A pre-configuration draft is not an old-server draft: keep it for the first selected session.
        val saved = if (sameConnection || !configured) snapshot().let { value ->
            value.copy(outbox = value.outbox?.let { OutboxEntry.from(it)?.uncertain("连接配置已保存，旧命令是否接受未知；未自动重发")?.persisted() })
        } else PersistedSession()
        val savedDrafts = if (sameConnection || !configured) drafts.all().filterNot {
            it.projectId == saved.projectId && it.sessionId == saved.sessionId
        } + saved else emptyList()
        // Commit before changing generations, disconnecting or replacing in-memory configuration.
        persistJob?.cancel()
        try { settings.save(normalized, saved, savedDrafts) }
        catch (e: Exception) { return saveFailed(e) }
        requestGeneration++
        val generation = requestGeneration
        api.disconnect(); retry?.cancel(); sessionEpoch++; resetMetadata(); cancelSessionSearch(); historyGeneration++
        extensionDisconnected(); receiptDeadline?.cancel(); stopAfterClear = null
        api.config = normalized
        drafts.clear(); savedDrafts.forEach(drafts::put)
        if (!sameConnection) pending.clear() // Preflight proved that no unresolved old-server commands exist.
        change {
            if (sameConnection || !configured) it.copy(configured = true, connected = false, connectionConnecting = false,
                outbox = saved.outbox?.let { box -> OutboxEntry.from(box) }, issue = null, pendingCount = pending.size,
                status = "配置已保存，正在检查服务器")
            else UiState(configured = true, status = "配置已保存，正在检查服务器", diagnostic = "已保存 HTTPS 地址和令牌（令牌不会显示）")
        }
        loadProjects().join()
        if (current(generation) && sameConnection && state.value.sessionId.isNotBlank()) restoreLastSession()
        return SaveConnectionResult.Saved
    }

    private fun saveFailed(error: Exception): SaveConnectionResult.Failed {
        val message = ConnectionErrors.describe(error)
        change { it.copy(issue = UiIssue(UiIssueCode.SAVE_FAILED, message), status = message, diagnostic = message) }
        return SaveConnectionResult.Failed(message)
    }

    fun clearIssue() { change { it.copy(issue = null) } }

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
            resetMetadata(); cancelSessionSearch()
            markUncertain("已离开前台，尚未收到明确回执；请检查历史")
            persist()
            retry?.cancel(); api.disconnect()
            change { it.copy(connected = false, connectionConnecting = false, status = if (it.sessionId.isBlank()) it.status else "已在后台断开；服务器任务仍会继续") }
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

    fun cancelSessionSearch() {
        searchGeneration++; searchJob?.cancel()
        change { it.copy(sessionSearchLoading = false) }
    }

    fun loadSessions(projectId: String, more: Boolean = false, query: String = state.value.sessionQuery): Job {
        cancelSessionSearch()
        val normalized = try { SessionSearchPolicy.normalize(query) } catch (_: IllegalArgumentException) {
            change { it.copy(sessionSearchNotice = "搜索最多 128 个字符、512 字节", sessionSearchLoading = false) }
            return viewModelScope.launch { }
        }
        val previous = state.value
        val cursor = if (more && previous.sessionSearchProject == projectId && previous.sessionQuery == normalized) previous.sessionCursor else null
        if (more && cursor == null) return viewModelScope.launch { }
        searchJob?.cancel()
        val generation = ++searchGeneration
        val configGeneration = requestGeneration
        change { it.copy(sessionSearchProject = projectId, sessionQuery = normalized,
            sessions = if (more) it.sessions else emptyList(), sessionCursor = if (more) cursor else null,
            sessionSearchLoading = true, sessionSearchNotice = "正在搜索会话…",
            sessionSearchPartial = if (more) it.sessionSearchPartial else false,
            sessionSearchReasons = if (more) it.sessionSearchReasons else emptyList()) }
        val job = viewModelScope.launch {
            try {
                val args = mutableListOf("projectId", projectId, "limit", "50", "q", normalized)
                cursor?.let { args.addAll(listOf("before", it)) }
                val result = api.rest(PocketApi.query("/api/v1/sessions", *args.toTypedArray()))
                if (generation != searchGeneration || !current(configGeneration)) return@launch
                val next = (result["nextCursor"] as? JsonPrimitive)?.contentOrNull
                change { value ->
                    val rows = ((if (more) value.sessions else emptyList()) + result.array("sessions").mapNotNull { it as? JsonObject })
                        .distinctBy { it.text("id") }.takeLast(200)
                    val partial = value.sessionSearchPartial || result.flag("partial") || result.array("partialReasons").isNotEmpty()
                    value.copy(sessions = rows, sessionCursor = next,
                        sessionSearchPartial = partial,
                        sessionSearchReasons = (value.sessionSearchReasons + SessionSearchPolicy.partialReasons(result)).distinct(),
                        sessionSearchNotice = when {
                            rows.isNotEmpty() -> "已显示 ${rows.size} 条匹配会话" + if (next != null) "；可继续搜索" else ""
                            next != null || partial -> "当前扫描页未找到匹配；搜索尚不完整"
                            else -> "未找到匹配的会话"
                        })
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (generation == searchGeneration && current(configGeneration)) change { it.copy(sessionSearchNotice =
                    if (error is ConnectionErrors.Http && error.code == 422 && error.errorCode == "session_index_limit") SessionSearchPolicy.INDEX_LIMIT
                    else "会话搜索未成功；请稍后重试。连接和当前草稿未更改。") }
            } finally {
                if (generation == searchGeneration && current(configGeneration)) change { it.copy(sessionSearchLoading = false) }
            }
        }
        searchJob = job
        return job
    }

    fun selectSession(projectId: String, resumeId: String? = null) = run { _ ->
        val selection = ++selectionGeneration
        val generation = requestGeneration
        val before = state.value
        if ((projectId != before.projectId || resumeId != before.sessionId) && switchBlocked(before)) return@run
        val result = api.rest("/api/v1/sessions", buildJsonObject { put("projectId", projectId); resumeId?.let { put("resumeSessionId", it) } })
        if (!current(generation)) return@run
        if (selection != selectionGeneration) return@run
        val sameSession = result.text("sessionId") == state.value.sessionId && projectId == state.value.projectId
        val latest = state.value
        if (!sameSession && switchBlocked(latest)) return@run
        // Save the latest input, including any typing performed while REST selection was in flight.
        drafts.put(snapshot())
        val targetId = result.text("sessionId")
        val target = if (sameSession) snapshot() else if (latest.sessionId.isBlank()) {
            // An unbound first draft belongs to the first selected session on this same connection.
            snapshot().copy(projectId = projectId, sessionId = targetId)
        } else drafts.get(projectId, targetId)
        val targetOutbox = target.outbox?.let { box -> OutboxEntry.from(box) }?.uncertain("会话已重新打开，旧命令是否接受未知；未自动重发")
        historyGeneration++; resetMetadata()
        markUncertain("会话已重新打开，旧命令是否接受未知；未自动重发")
        if (!sameSession && latest.sessionId.isBlank()) drafts.remove(latest.projectId, latest.sessionId)
        api.disconnect(); retry?.cancel(); sessionEpoch++
        if (!sameSession) pending.clear() // switchBlocked proved no in-flight command can be lost.
        if (targetOutbox?.unresolved == true) pending.add(targetOutbox.id)
        change { it.copy(sessionId = targetId, projectId = projectId, conversation = Conversation(),
            draftText = target.draftText, draftType = target.draftType,
            outbox = targetOutbox, attachments = target.draftAttachments, issue = null,
            pendingCount = pending.size, historyCursor = null, historyBranchId = null, historyNotice = "", connected = false, connectionConnecting = false,
            sessionName = if (sameSession) it.sessionName else "", selectedModel = null, model = "", modelChanging = false,
            thinkingLevel = "", thinkingLevels = emptyList(), usage = null, usageLoading = false, usageNotice = "尚未读取用量",
            extensionUi = if (sameSession) it.extensionUi.copy(snapshotReady = false) else ExtensionUiState(supported = it.extensionUi.supported,
                notice = if (it.extensionUi.supported) "等待会话扩展待办快照。" else ExtensionUiState().notice),
            commands = if (sameSession) it.commands else emptyList(),
            extensionDrafts = if (sameSession) it.extensionDrafts else emptyMap(), extensionSelections = if (sameSession) it.extensionSelections else emptyMap(),
            status = "会话已选择，正在连接 WebSocket", diagnostic = "项目已确认，正在建立会话实时连接") }
        persist()
        resync(); connect()
    }

    private fun switchBlocked(value: UiState): Boolean {
        val issue = when {
            value.outbox?.unresolved == true -> UiIssue(UiIssueCode.UNCONFIRMED_DELIVERY, "请先核对当前会话的未确认消息；普通草稿与附件会自动按会话保存。")
            pending.isNotEmpty() -> UiIssue(UiIssueCode.PENDING_COMMANDS, "当前会话仍有未确认命令，请等待回执后切换；不会丢弃待确认标记。")
            value.uploading -> UiIssue(UiIssueCode.UPLOAD_IN_PROGRESS, "请等待当前会话的附件上传完成后切换。")
            else -> null
        }
        if (issue != null) change { it.copy(issue = issue, status = issue.message) }
        return issue != null
    }

    private fun connect() {
        if (!foreground || state.value.sessionId.isBlank() || state.value.conversation.exited) return
        retry?.cancel()
        val epoch = sessionEpoch
        change { it.copy(connected = false, connectionConnecting = true, status = "正在连接会话 WebSocket…", diagnostic = "服务器可达；正在验证会话实时通道") }
        try {
            api.open(state.value.sessionId, state.value.conversation.seq, { event ->
                if (epoch == sessionEpoch && !events.trySend(event).isSuccess && recoveryScheduled.compareAndSet(false, true)) {
                    api.disconnect()
                    viewModelScope.launch { try { markUncertain("实时事件缓冲溢出，未回执消息请检查历史"); resync(); connect() } catch (e: Exception) { error(e) } finally { recoveryScheduled.set(false) } }
                }
            }, { reason -> viewModelScope.launch { if (epoch == sessionEpoch) disconnected(reason) } })
        } catch (e: Exception) { change { it.copy(connectionConnecting = false) }; error(e) }
    }

    private fun disconnected(reason: String) {
        resetMetadata()
        change { it.copy(selectedModel = null) }
        markUncertain("连接已断开，消息是否接受未知；请检查历史")
        change { it.copy(connected = false, connectionConnecting = false, status = "会话 WebSocket 已断开", diagnostic = reason) }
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
    @Deprecated("Use resolveAsAlreadyReceived or restoreAfterReview after an explicit history review")
    fun acknowledgeUncertain() { resolveAsAlreadyReceived() }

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
            change { it.copy(connected = true, connectionConnecting = false, serverReachable = true, status = if (pending.isEmpty()) "服务器已连接，会话实时通道已连接" else "实时通道已连接；有 ${pending.size} 个不确定命令，请检查历史", diagnostic = "WebSocket hello 已验证，协议版本 1") }
            extensionDisconnected(); resetMetadata()
            refreshMetadata(); refreshStats(); refreshCommands()
        }
        val wasBusy = state.value.conversation.busy
        handleExtensionUi(event)
        val r = event.obj("record")
        if (r.text("type") == "response") {
            val success = (r["success"] as? JsonPrimitive)?.booleanOrNull
            if (success != null && !r.flag("uncertain")) pending.remove(r.text("id"))
            val data = r.obj("data")
            handleMetadataResponse(r)
            val outgoing = state.value.outbox
            if (outgoing?.id == r.text("id") && outgoing.type == r.text("command") && success != null && outgoing.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) {
                receiptDeadline?.cancel()
                if (success) change { it.copy(outbox = outgoing.resolve(r.text("id"), success, data.text("disposition")), draftText = "", attachments = emptyList(),
                    status = when (data.text("disposition")) { "queued" -> "消息已被 Pi 接受并排队"; "handled" -> "消息已由扩展处理"; else -> "消息已被 Pi 接受" }) }
                else if (r.flag("uncertain")) change { it.copy(outbox = outgoing.resolve(r.text("id"), success, uncertain = true),
                    draftText = outgoing.text, draftType = outgoing.draftType, attachments = outgoing.pendingImages(), status = "服务器无法确认 Pi 是否接受；请同步历史后核对，未自动重发") }
                else change { it.copy(outbox = outgoing.resolve(r.text("id"), success),
                    draftText = outgoing.text, draftType = outgoing.draftType, attachments = outgoing.pendingImages(), status = "消息被拒绝；输入和附件已保留，请检查后重试") }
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
                "get_commands" -> change { it.copy(commands = ExtensionUiProtocol.commands(data)) }
            }
        }
        if (r.text("type") == "bridge_incomplete") change { it.copy(status = "部分记录超过安全大小，内容未完整显示；不会自动重发或重复同步。") }
        val reduced = EventReducer.reduce(state.value.conversation, event)
        change { it.copy(conversation = reduced, connected = it.connected && !reduced.exited,
            connectionConnecting = it.connectionConnecting && !reduced.exited, status = if (reduced.exited) "Pi 进程已退出，请点击重新打开会话" else it.status) }
        if (wasBusy && !reduced.busy && !reduced.exited) refreshStats()
        if (reduced.exited) {
            markUncertain("Pi 进程已退出，未回执消息请核对历史；未自动重发")
            retry?.cancel(); api.disconnect()
        }
        if (reduced.resync && !reduced.exited) { try { resync() } catch (e: Exception) { error(e) } }
    }

    private suspend fun resync() {
        val session = state.value.sessionId
        if (session.isBlank()) return
        val epoch = sessionEpoch
        val generation = ++historyGeneration
        change { it.copy(historyLoading = true) }
        try {
            val result = api.rest(PocketApi.query("/api/v1/sessions/$session/history", "limit", "50"))
            if (session != state.value.sessionId || epoch != sessionEpoch || generation != historyGeneration) return
            if (state.value.conversation.seq > result.long("seq")) {
                change { it.copy(historyNotice = "会话记录正在更新；本次旧快照已丢弃，请稍后同步。") }
                return
            }
            val branch = (result["branchId"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() && it.content.length <= 512 }?.content
            change { it.copy(conversation = it.conversation.copy(rows = EventReducer.history(result.array("items")), seq = result.long("seq"), resync = false, activeMessageId = null, activeMessageRole = null),
                historyBranchId = branch, historyCursor = if (branch != null) (result["nextCursor"] as? JsonPrimitive)?.contentOrNull else null,
                historyNotice = if (branch == null) "服务器未提供分支快照标识；更早分页不可用，请升级服务器。" else "历史已同步；分页仅限当前分支快照。",
                status = "历史已同步；不确定的提示未自动重发", diagnostic = "会话历史已从服务器重新同步") }
            if (state.value.connected) rpc("get_state")
        } finally {
            if (generation == historyGeneration && epoch == sessionEpoch) change { it.copy(historyLoading = false) }
        }
    }

    fun olderHistory(): Job = viewModelScope.launch {
        val value = state.value
        if (value.conversation.busy || value.historyLoading) {
            change { it.copy(historyNotice = "请等待 Pi 空闲且历史读取结束后再浏览更早记录。") }; return@launch
        }
        val cursor = value.historyCursor ?: return@launch
        val branch = value.historyBranchId ?: return@launch
        val identity = HistoryPageIdentity(value.sessionId, sessionEpoch, historyGeneration, branch, cursor)
        val seq = value.conversation.seq
        change { it.copy(historyLoading = true) }
        fun currentPage(): Boolean = identity.matches(state.value.sessionId, sessionEpoch, historyGeneration,
            state.value.historyBranchId.orEmpty(), state.value.historyCursor.orEmpty())
        try {
            val result = api.rest(PocketApi.query("/api/v1/sessions/${identity.sessionId}/history", "limit", "50", "before", cursor, "branchId", branch))
            if (!currentPage()) return@launch
            if (!identity.acceptsResponse(result) || state.value.conversation.seq != seq || state.value.conversation.busy) {
                change { it.copy(historyCursor = null, historyNotice = "会话分支或记录已变化，未合并旧页；请同步最新记录。") }
                return@launch
            }
            change { it.copy(conversation = it.conversation.copy(rows = EventReducer.boundedRows((EventReducer.history(result.array("items")) + it.conversation.rows).distinctBy { row -> row.id }.take(200))),
                historyCursor = (result["nextCursor"] as? JsonPrimitive)?.contentOrNull,
                historyNotice = "正在浏览更早历史；同步记录可回到最新状态。") }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            if (currentPage()) change { it.copy(historyCursor = if (error is ConnectionErrors.Http && error.code == 409) null else it.historyCursor,
                historyNotice = if (error is ConnectionErrors.Http && error.code == 409) "会话分支或记录已变化，未合并旧页；请同步最新记录。" else "更早记录读取失败；当前记录与草稿未改变。") }
        } finally {
            if (identity.epoch == sessionEpoch && identity.generation == historyGeneration) change { it.copy(historyLoading = false) }
        }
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
                if (event.text("id") != delivery.transportId) return
                if (event.text("type") == "extension_ui_rejected" && requestId in before.resolved) return
                if (event.text("type") == "extension_ui_ack" && event.text("status") != "accepted") return
                val accepted = event.text("type") == "extension_ui_ack"
                change { it.copy(extensionUi = it.extensionUi.copy(deliveries = it.extensionUi.deliveries +
                    (requestId to delivery.copy(status = if (accepted) ExtensionUiDeliveryStatus.ACCEPTED else ExtensionUiDeliveryStatus.REJECTED)),
                    notice = if (accepted) "桥接已接收扩展回复；不代表 Pi 回调已完成，等待请求结束事件。"
                        else "扩展回复未接受，等待待办快照确认是否可重试；不会自动重发。")) }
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
                // Even an empty composer belongs to the user: extension text stays a suggestion
                // until applyExtensionSuggestion() is explicitly confirmed in the native dialog.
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
        } catch (_: ExtensionUiNotQueued) {
            // Proven local refusal: leave the request available only for a manual retry.
            change { it.copy(extensionUi = it.extensionUi.copy(deliveries = it.extensionUi.deliveries - requestId,
                notice = "扩展回复未发送，可手动重试；不会自动重答。")) }
            false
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

    private val metadataReads = setOf("get_state", "get_available_models", "get_available_thinking_levels")

    private fun resetMetadata() {
        modelGeneration++
        metadataTickets.clear(); metadataControls.clear()
        statsDeadline?.cancel(); statsTrailing?.cancel()
        statsFlightId = null; lastStatsAt = Long.MIN_VALUE; statsRefresh.reset()
        change { it.copy(usageLoading = false, modelChanging = false, thinkingLevels = emptyList()) }
    }

    private fun requestMetadata(type: String): Boolean {
        if (!state.value.connected || (type == "get_state" && state.value.modelChanging)) return false
        // One latest read per kind: replayed/late replies cannot overwrite newer metadata.
        metadataTickets.entries.removeAll { it.value.type == type }
        val id = java.util.UUID.randomUUID().toString()
        metadataTickets[id] = RuntimeRequestIdentity(id, type, sessionEpoch, modelGeneration)
        val sent = sendRpc(type, id = id)
        if (!sent) metadataTickets.remove(id)
        return sent
    }

    fun refreshMetadata() {
        requestMetadata("get_state"); requestMetadata("get_available_models")
    }

    private fun finishStatsFlight(id: String) {
        if (statsFlightId != id) return
        statsFlightId = null; statsDeadline?.cancel(); statsDeadline = null
        if (statsRefresh.takePending()) {
            // Always re-enter the same throttle, including timeout and proven local refusal.
            // Launch instead of recursively retrying sendRpc on its failure stack.
            statsTrailing?.cancel()
            statsTrailing = viewModelScope.launch(start = CoroutineStart.LAZY) {
                yield()
                statsTrailing = null
                refreshStats()
            }
            statsTrailing?.start()
        }
    }

    fun refreshStats() {
        if (!state.value.connected || !statsRefresh.request(statsFlightId != null)) return
        val now = System.nanoTime() / 1_000_000
        val remaining = statsRefresh.remainingDelay(lastStatsAt, now)
        if (remaining > 0) {
            if (statsTrailing?.isActive != true) statsTrailing = viewModelScope.launch {
                delay(remaining); statsTrailing = null; refreshStats()
            }
            return
        }
        statsTrailing?.cancel(); statsTrailing = null
        val id = java.util.UUID.randomUUID().toString()
        statsFlightId = id; lastStatsAt = now
        metadataTickets[id] = RuntimeRequestIdentity(id, "get_session_stats", sessionEpoch, modelGeneration)
        change { it.copy(usageLoading = true, usageNotice = "正在读取累计用量…") }
        if (!sendRpc("get_session_stats", id = id)) {
            metadataTickets.remove(id)
            change { it.copy(usageLoading = false, usageNotice = "用量未读取成功；可手动刷新。") }
            finishStatsFlight(id)
            return
        }
        statsDeadline?.cancel()
        statsDeadline = viewModelScope.launch {
            delay(15_000)
            if (statsFlightId == id) {
                metadataTickets.remove(id)
                change { it.copy(usageLoading = false, usageNotice = "用量读取超时；保留上次结果，可手动刷新。") }
                finishStatsFlight(id)
            }
        }
    }

    fun setModel(model: ModelInfo): Boolean {
        if (state.value.modelChanging || state.value.modelOptions.none { it.key == model.key }) return false
        modelGeneration++
        change { it.copy(modelChanging = true, selectedModel = null, thinkingLevels = emptyList(), thinkingLevel = "", status = "正在切换模型；附件已保留。") }
        return metadataControl("set_model", buildJsonObject { put("provider", model.provider); put("modelId", model.id) })
    }

    fun setThinkingLevel(level: String): Boolean {
        val value = state.value
        if (value.modelChanging || level !in value.thinkingLevels) return false
        return metadataControl("set_thinking_level", buildJsonObject { put("level", level) })
    }

    private fun metadataControl(type: String, fields: JsonObject): Boolean {
        if (type != "set_model" && state.value.modelChanging) return false
        val id = java.util.UUID.randomUUID().toString()
        metadataControls[id] = RuntimeRequestIdentity(id, type, sessionEpoch, modelGeneration)
        val sent = sendRpc(type, fields, id = id)
        if (!sent) {
            metadataControls.remove(id)
            change { it.copy(modelChanging = false) }
        }
        return sent
    }

    private fun handleMetadataResponse(response: JsonObject) {
        val id = response.text("id")
        val command = response.text("command")
        val success = (response["success"] as? JsonPrimitive)?.booleanOrNull ?: return
        val control = metadataControls[id]
        if (control != null && control.type == command) {
            metadataControls.remove(id)
            if (!control.accepts(response, sessionEpoch, modelGeneration)) return
            change { it.copy(modelChanging = false, status = if (success) "会话设置已更新" else "会话设置未成功；当前草稿和附件已保留。") }
            requestMetadata("get_state")
            if (command == "compact") refreshStats()
            return
        }
        val ticket = metadataTickets[id] ?: return
        if (!ticket.accepts(response, sessionEpoch, modelGeneration, modelBound = command !in setOf("get_session_stats", "get_available_models"))) return
        metadataTickets.remove(id)
        if (command == "get_session_stats") {
            if (statsFlightId != id) return
            change { it.copy(usageLoading = false, usage = if (success) StatsMetadata.parse(response.obj("data")) else it.usage,
                usageNotice = if (success) "全会话累计用量；不是当前上下文大小。" else "用量读取失败；保留上次结果，可手动刷新。") }
            finishStatsFlight(id)
            return
        }
        if (!success) {
            if (command == "get_available_thinking_levels") change { it.copy(thinkingLevels = emptyList(), status = "服务器未提供可用思考档位；不会猜测或自动设置。") }
            return
        }
        val data = response.obj("data")
        when (command) {
            "get_state" -> {
                val model = ModelMetadata.parse(data.obj("model"))
                if (model?.key != state.value.selectedModel?.key) {
                    modelGeneration++
                    change { it.copy(thinkingLevels = emptyList()) }
                }
                val name = (data["sessionName"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.take(1024).orEmpty()
                val level = data.text("thinkingLevel").takeIf { it in ModelMetadata.thinkingNames }.orEmpty()
                change { it.copy(conversation = it.conversation.copy(busy = data.flag("isStreaming")),
                    selectedModel = model, model = model?.id.orEmpty(), sessionName = name, thinkingLevel = level, modelChanging = false) }
                requestMetadata("get_available_thinking_levels")
            }
            "get_available_models" -> {
                val models = ModelMetadata.models(data)
                change { it.copy(modelOptions = models, models = models.map { model -> buildJsonObject {
                    put("id", model.id); put("provider", model.provider); put("name", model.name)
                } }) }
            }
            "get_available_thinking_levels" -> change { it.copy(thinkingLevels = ModelMetadata.levels(data)) }
        }
    }

    fun rpc(type: String, fields: JsonObject = buildJsonObject {}, attachments: List<String> = emptyList()): Boolean = when (type) {
        in metadataReads -> requestMetadata(type)
        "get_session_stats" -> { refreshStats(); state.value.connected }
        "set_model" -> state.value.modelOptions.firstOrNull { it.provider == fields.text("provider") && it.id == fields.text("modelId") }?.let(::setModel) ?: false
        "set_thinking_level" -> setThinkingLevel(fields.text("level"))
        "set_session_name", "compact" -> metadataControl(type, fields)
        else -> sendRpc(type, fields, attachments)
    }

    private fun sendRpc(type: String, fields: JsonObject = buildJsonObject {}, attachments: List<String> = emptyList(), id: String = java.util.UUID.randomUUID().toString()): Boolean {
        return try {
            check(state.value.connected && !state.value.conversation.exited) { "会话尚未连接，消息未发送" }
            check(pending.size < 32) { "未确认命令过多，请重新连接并检查历史" }
            api.send(buildJsonObject { put("type", type); fields.forEach { (k, v) -> put(k, v) } }, attachments, id)
            if (type in setOf("prompt", "steer", "follow_up", "abort", "set_model", "set_thinking_level", "compact", "clear_queue", "set_session_name")) pending.add(id)
            change { it.copy(pendingCount = pending.size) }; true
        } catch (e: Exception) { error(e); false }
    }

    /** Immediate input adjusts a running task; when idle it starts a prompt. Never changes composer preference. */
    fun sendNow(text: String): Boolean = send(text, "prompt")

    /** Explicit follow-up: execute after the current task, not immediate steering. */
    fun sendAfterCurrent(text: String): Boolean = send(text, "follow_up")

    fun send(text: String, type: String): Boolean {
        if (text.isBlank()) return false
        val before = state.value
        if (before.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) {
            change { it.copy(status = "请先等待回执，或同步历史并核对发送箱；不会重复发送") }
            return false
        }
        if (before.attachments.isNotEmpty()) {
            val reason = ModelMetadata.imageBlockReason(before.selectedModel, before.modelChanging)
            if (reason != null) { change { it.copy(status = reason) }; return false }
        }
        val effectiveType = SendPolicy.effectiveType(type, before.conversation.busy) ?: return false
        try {
            require(text.length <= 256 * 1024) { "消息过长" }
            check(before.connected && !before.conversation.exited) { "会话尚未连接，消息未发送" }
            check(!before.uploading) { "请等待图片上传完成" }
            check(pending.size < 32) { "未确认命令过多，请重新连接并检查历史" }
            AttachmentBudget.validate(before.attachments.map { it.size })
            val entry = OutboxEntry(java.util.UUID.randomUUID().toString(), effectiveType, text,
                before.attachments.map { it.id }, before.attachments.map { it.size }, draftType = before.draftType)
            change { it.copy(draftText = text, outbox = entry, issue = null,
                status = if (effectiveType != type) "任务运行中，已改为调整任务；等待 Pi 明确回执，草稿仍保留" else "等待 Pi 明确回执；输入和附件仍保留") }
            // Persist before handing bytes to the socket. A crash from here can only become UNCERTAIN, never auto-replayed.
            persistJob?.cancel()
            val saved = snapshot()
            drafts.put(saved)
            settings.save(api.config, saved, drafts.all())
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

    private fun imageAllowed(): Boolean {
        val reason = ModelMetadata.imageBlockReason(state.value.selectedModel, state.value.modelChanging)
        if (reason != null) change { it.copy(status = reason) }
        return reason == null
    }

    fun attach(uri: Uri) = run { _ ->
        if (!imageAllowed()) return@run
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
            if (!imageAllowed()) return@run
            AttachmentBudget.validate(state.value.attachments.map { it.size } + bytes.size.toLong())
            val attachment = api.upload(bytes)
            check(epoch == sessionEpoch) { "会话已改变，已上传图片未附加" }
            if (!imageAllowed()) return@run
            require(attachment.long("size") == bytes.size.toLong() && attachment.text("id").isNotBlank()) { "服务器图片元数据不匹配" }
            val image = PendingImage(attachment.text("id"), attachment.long("size"))
            AttachmentBudget.validate(state.value.attachments.map { it.size } + image.size)
            change { it.copy(attachments = it.attachments + image, status = "图片已上传；当前提示合计上限 4 MiB") }
            persist()
        } finally { change { it.copy(uploading = false) } }
    }

    fun removeAttachment(id: String): Boolean {
        val value = state.value
        if (value.outbox?.unresolved == true || value.attachments.none { it.id == id }) return false
        change { it.copy(attachments = it.attachments.filterNot { image -> image.id == id }) }
        persist()
        return true
    }

    fun clearAttachments() {
        if (state.value.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)) return
        change { it.copy(attachments = emptyList()) }; persist()
    }
    override fun onCleared() { retry?.cancel(); persistJob?.cancel(); receiptDeadline?.cancel(); searchJob?.cancel(); statsDeadline?.cancel(); statsTrailing?.cancel(); events.close(); updates.close(); api.close() }
}
