package io.github.geliya23.pipocket

import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import io.github.geliya23.pipocket.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.sample
import kotlinx.serialization.json.*

class MainActivity : AppCompatActivity() {
    private val vm: PocketViewModel by viewModels()
    private lateinit var binding: ActivityMainBinding
    private val adapter = ChatAdapter()
    private var extensionDialog: AlertDialog? = null
    private var extensionDialogId: String? = null
    private var extensionCountdown: TextView? = null
    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let(vm::attach) }
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        androidx.core.view.WindowCompat.getInsetsController(window, binding.root).isAppearanceLightNavigationBars =
            resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK != android.content.res.Configuration.UI_MODE_NIGHT_YES
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        binding.messages.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.messages.adapter = adapter
        binding.sendMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("普通消息", "调整任务", "后续消息"))
        binding.prompt.setText(vm.state.value.draftText)
        binding.sendMode.setSelection(listOf("prompt", "steer", "follow_up").indexOf(vm.state.value.draftType).coerceAtLeast(0))
        binding.prompt.doAfterTextChanged { vm.updateDraft(it?.toString().orEmpty()) }
        binding.sendMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                vm.updateDraft(binding.prompt.text.toString(), listOf("prompt", "steer", "follow_up")[position])
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        binding.send.setOnClickListener {
            val type = listOf("prompt", "steer", "follow_up")[binding.sendMode.selectedItemPosition]
            vm.send(binding.prompt.text.toString(), type)
        }
        binding.stop.setOnClickListener {
            AlertDialog.Builder(this).setTitle("停止任务").setMessage("停止当前任务不会自动取消后续排队消息。请选择处理方式。")
                .setPositiveButton("停止当前") { _, _ -> vm.stop(false) }
                .setNeutralButton("停止并清空队列") { _, _ -> vm.stop(true) }
                .setNegativeButton("返回", null).show()
        }
        binding.sessionActions.setOnClickListener { if (vm.state.value.sessionId.isBlank()) projects() else sessionActions() }
        binding.outbox.setOnClickListener { outboxDetails() }
        binding.attach.setOnClickListener { picker.launch("image/*") }
        binding.attachments.setOnClickListener {
            AlertDialog.Builder(this).setTitle("已添加的图片").setMessage("移除下一条消息中的全部图片？")
                .setPositiveButton("移除图片") { _, _ -> vm.clearAttachments() }.setNegativeButton("保留", null).show()
        }
        binding.settings.setOnClickListener { settings() }
        binding.sessions.setOnClickListener { projects() }
        binding.models.setOnClickListener { models() }
        binding.history.setOnClickListener { vm.olderHistory() }
        binding.commands.setOnClickListener { commands() }
        binding.extensionPanel.setOnClickListener { extensionDetails() }
        binding.extensionSuggestion.setOnClickListener { extensionSuggestion() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    renderExtension(vm.state.value)
                    kotlinx.coroutines.delay(1000)
                }
            }
        }
        binding.status.setOnClickListener { connectionDetails() }
        binding.diagnostics.setOnClickListener { connectionDetails() }
        binding.emptyAction.setOnClickListener {
            when { vm.api.config.token.isBlank() -> settings(); vm.state.value.serverReachable -> projects(); else -> connectionDetails() }
        }
        binding.title.setOnClickListener { if (vm.state.value.sessionId.isBlank()) projects() else sessionActions() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.state.sample(50).collect { state ->
                    binding.status.text = state.status
                    renderExtension(state)
                    binding.commands.isEnabled = state.connected
                    binding.extensionSubtitle.text = state.extensionUi.titles.values.lastOrNull()?.let { "扩展副标题：$it" }.orEmpty()
                    binding.extensionSubtitle.visibility = if (binding.extensionSubtitle.text.isEmpty()) View.GONE else View.VISIBLE
                    binding.extensionPanel.text = extensionSummary(state.extensionUi)
                    binding.extensionSuggestion.visibility = if (state.extensionUi.suggestion != null) View.VISIBLE else View.GONE
                    binding.title.text = if (state.sessionId.isBlank()) "Pi Pocket" else "工作对话"
                    binding.models.text = state.model.ifBlank { "选择模型" }.take(40) + "  ▾"
                    val manager = binding.messages.layoutManager as LinearLayoutManager
                    val atBottom = manager.findLastVisibleItemPosition() >= adapter.itemCount - 3
                    adapter.submitList(state.conversation.rows) { if (atBottom && adapter.itemCount > 0) binding.messages.scrollToPosition(adapter.itemCount - 1) }
                    val locked = state.outbox?.status in setOf(OutboxStatus.SENDING, OutboxStatus.UNCERTAIN)
                    if (binding.prompt.text.toString() != state.draftText) {
                        binding.prompt.setText(state.draftText)
                        binding.prompt.setSelection(binding.prompt.length())
                    }
                    val selectedMode = listOf("prompt", "steer", "follow_up").indexOf(state.draftType).coerceAtLeast(0)
                    if (binding.sendMode.selectedItemPosition != selectedMode) binding.sendMode.setSelection(selectedMode)
                    binding.prompt.isEnabled = !locked
                    binding.sendMode.isEnabled = !locked
                    binding.send.isEnabled = state.connected && !state.conversation.exited && !state.uploading && !locked
                    binding.send.text = if (state.conversation.busy && selectedMode == 0) "补充指令" else "发送"
                    binding.stop.visibility = if (state.connected && state.conversation.busy) View.VISIBLE else View.GONE
                    binding.attach.isEnabled = state.connected && !state.conversation.exited && !state.uploading && !locked
                    binding.outbox.visibility = if (state.outbox != null) View.VISIBLE else View.GONE
                    binding.outbox.text = when (state.outbox?.status) {
                        OutboxStatus.SENDING -> "正在等待 Pi 回执 · 草稿已保留"
                        OutboxStatus.REJECTED -> "Pi 未接受 · 可编辑重试 / 查看原因"
                        OutboxStatus.UNCERTAIN -> "接收状态不确定 · 核对记录后恢复草稿"
                        else -> "查看发送回执"
                    }
                    binding.history.visibility = if (state.historyCursor != null) View.VISIBLE else View.GONE
                    binding.attachments.visibility = if (state.uploading || state.attachments.isNotEmpty()) View.VISIBLE else View.GONE
                    binding.attachments.text = if (state.uploading) "正在处理并上传图片…" else "已添加 ${state.attachments.size} 张图片 · ${(state.attachments.sumOf { it.size } + 1023) / 1024} KB / 4 MB · 点此移除"
                    val empty = state.conversation.rows.isEmpty()
                    binding.emptyState.visibility = if (empty) View.VISIBLE else View.GONE
                    binding.emptyTitle.text = when {
                        vm.api.config.token.isBlank() -> "把你的 Pi，装进口袋"
                        !state.serverReachable -> "先连接，再开始"
                        state.sessionId.isBlank() -> "连接成功，开始一段对话"
                        !state.connected -> "正在准备这段对话"
                        else -> "今天，一起完成什么？"
                    }
                    binding.emptySubtitle.text = when {
                        vm.api.config.token.isBlank() -> "连接自己的工作空间\n随时继续思考、编写与创造。"
                        !state.serverReachable -> "连接结果与失败原因会显示在这里。\n点下方按钮，逐步检查网络和令牌。"
                        state.sessionId.isBlank() -> "还差一步：选择工作空间，\n新建或继续之前的会话。"
                        !state.connected -> "正在连接实时消息通道。\n若等待较久，请打开连接检测。"
                        else -> "输入想法，或者添加一张图片。\n任务会在服务器继续，不因手机离开而停止。"
                    }
                    binding.emptyAction.visibility = if (state.connected) View.GONE else View.VISIBLE
                    binding.emptyAction.text = when {
                        vm.api.config.token.isBlank() -> "连接我的 Pi"
                        state.loading -> "正在检测…"
                        state.serverReachable && state.sessionId.isBlank() -> "选择工作空间"
                        else -> "查看连接检测"
                    }
                    binding.emptyAction.isEnabled = !state.loading
                    binding.connectionDetail.text = when {
                        state.connected && state.conversation.busy -> "正在处理 · 你可以补充指令，或停止当前任务"
                        state.connected -> "实时连接已就绪 · ${state.model.ifBlank { "请选择可用模型" }}"
                        state.serverReachable && state.sessionId.isBlank() -> "服务器已连通 · 请选择工作空间与会话，不是连接失败"
                        else -> state.diagnostic.ifBlank { "尚未开始对话 · 点「检测」查看连接步骤与原因" }
                    }
                    val task = buildList {
                        state.conversation.status?.takeIf { it.isNotBlank() }?.let(::add)
                        if (state.conversation.queueSteering + state.conversation.queueFollowUp > 0)
                            add("排队：调整 ${state.conversation.queueSteering} 条 · 后续 ${state.conversation.queueFollowUp} 条")
                    }.distinct().joinToString("\n")
                    binding.taskState.text = task
                    binding.taskState.visibility = if (task.isBlank()) View.GONE else View.VISIBLE
                    binding.connectionDetail.maxLines = if (state.connected) 2 else 4
                }
            }
        }
    }
    override fun onStart() { super.onStart(); vm.foreground(true) }
    override fun onStop() {
        // Programmatic/background dismissal is NOT cancellation or confirmation.
        extensionDialog?.dismiss(); extensionDialog = null; extensionDialogId = null; extensionCountdown = null
        vm.foreground(false); super.onStop()
    }
    private val Int.dp get() = (this * resources.displayMetrics.density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)
    private fun surface() = GradientDrawable().apply {
        setColor(color(R.color.pocket_surface)); cornerRadius = 16.dp.toFloat(); setStroke(1.dp, color(R.color.pocket_line))
    }
    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(24.dp, 8.dp, 24.dp, 16.dp)
    }
    private fun LinearLayout.label(text: String): TextView = TextView(context).also {
        it.text = text; it.textSize = 14f; it.setTextColor(color(R.color.pocket_muted))
        it.setLineSpacing(4.dp.toFloat(), 1f); it.setPadding(0, 12.dp, 0, 12.dp); addView(it)
    }
    private fun LinearLayout.action(title: String, block: () -> Unit): Button = androidx.appcompat.widget.AppCompatButton(context).also {
        it.text = title; it.isAllCaps = false; it.textSize = 14f; it.setTextColor(color(R.color.pocket_primary))
        it.background = surface(); it.minHeight = 48.dp
        it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 8.dp }
        it.setOnClickListener { block() }; addView(it)
    }
    private fun LinearLayout.field(hint: String, value: String = "", secret: Boolean = false): EditText = androidx.appcompat.widget.AppCompatEditText(context).also {
        label(hint)
        it.hint = if (secret) "粘贴令牌，不含 Bearer 前缀" else "https://pi-pocket.finchina.qzz.io"
        it.setText(value); it.isSingleLine = true; it.textSize = 15f
        it.setTextColor(color(R.color.pocket_text)); it.setHintTextColor(color(R.color.pocket_muted))
        it.background = surface(); it.setPadding(14.dp, 12.dp, 14.dp, 12.dp); it.minHeight = 52.dp
        it.inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        if (secret) { it.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS; it.isSaveEnabled = false }
        addView(it)
    }
    private fun settings() {
        val content = column()
        content.label("让手机连接你的工作空间。连接令牌只在本机加密保存，不会写进网址或检测日志。")
        val host = content.field("服务器地址", vm.api.config.host)
        val token = content.field("连接令牌", vm.api.config.token, true)
        content.label("这里填 connection token，不是 Tunnel token，也不是管理员令牌。")
        val diagnostic = content.label("先检测连接，再保存。保存成功后，选择工作空间即可开始。")
        diagnostic.setTextIsSelectable(true)
        fun config() = ConnectionConfig(host.text.toString().trim(), token.text.toString().trim(), vm.api.config.adminToken)
        val test = content.action("检测当前输入") { vm.testConnection(config()) }
        val advanced = column()
        val admin = advanced.field("管理员令牌（可选，仅用于服务端更新）", vm.api.config.adminToken, true)
        advanced.visibility = View.GONE
        content.action("高级设置与管理员令牌") { advanced.visibility = if (advanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        content.addView(advanced)
        content.action("检查应用更新") { appUpdates() }
        content.action("管理服务端更新") { serverUpdates() }
        content.label("Pi Pocket ${BuildConfig.VERSION_NAME} · 原生轻量客户端\n不在后台保持连接；已发送的任务仍在服务器运行。")
        val dialog = AlertDialog.Builder(this).setTitle("连接与设置")
            .setView(ScrollView(this).apply { isFillViewport = true; addView(content) })
            .setPositiveButton("保存并连接", null).setNegativeButton("关闭", null).create()
        val job = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.state.collect { state ->
                    diagnostic.text = state.diagnostic.ifBlank { "点击「检测当前输入」，检查地址、网络和令牌。" }
                    test.isEnabled = !state.loading
                    test.text = if (state.loading) "正在检测连接…" else "检测当前输入"
                }
            }
        }
        dialog.setOnDismissListener { job.cancel() }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val c = config().copy(adminToken = admin.text.toString().trim())
                try {
                    SecureSettings.validateHost(c.host)
                    require(c.token.isNotBlank() && c.token.all { it.code in 33..126 }) { "请填写连接令牌，不含空格或 Bearer 前缀。" }
                    require(c.adminToken.isBlank() || (c.adminToken != c.token && c.adminToken.all { it.code in 33..126 })) { "管理员令牌必须与连接令牌不同，且不含空格。" }
                    vm.save(c); dialog.dismiss()
                } catch (e: Exception) { diagnostic.text = "无法保存：${ConnectionErrors.describe(e)}" }
            }
        }
        dialog.show()
    }
    private fun connectionDetails() {
        val content = column()
        val label = content.label("")
        label.setTextIsSelectable(true)
        val test = content.action("重新检测已保存的连接") { vm.testConnection() }
        content.action("修改地址或令牌") { settings() }
        val choose = content.action("选择工作空间与会话") { projects() }
        content.label("检测不会发送消息，也不会重试接收状态不确定的指令。请勿把令牌贴到反馈或截图中。")
        val dialog = AlertDialog.Builder(this).setTitle("连接检测").setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("关闭", null).create()
        val job = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { vm.state.collect { state ->
                label.text = "${state.status}\n\n${state.diagnostic.ifBlank { "尚未检测。点击下方按钮开始。" }}" +
                    if (state.serverReachable && state.sessionId.isBlank()) "\n\n服务器已连通，但尚未选择会话。请先选择工作空间。" else ""
                test.isEnabled = !state.loading
                choose.isEnabled = state.serverReachable && !state.loading
            } }
        }
        dialog.setOnDismissListener { job.cancel() }; dialog.show()
        if (!vm.state.value.loading) vm.testConnection()
    }
    private fun projects() {
        if (vm.api.config.token.isBlank()) { settings(); return }
        lifecycleScope.launch {
            vm.loadProjects().join()
            val projects = vm.state.value.projects
            if (projects.isEmpty()) { connectionDetails(); return@launch }
            AlertDialog.Builder(this@MainActivity).setTitle("选择工作空间")
                .setItems(projects.map { it.text("name").let { name -> if (name == "Workspace") "我的工作空间" else name } }.toTypedArray()) { _, index -> sessions(projects[index].text("id")) }
                .setNegativeButton("取消", null).show()
        }
    }
    private fun sessions(projectId: String, more: Boolean = false) {
        lifecycleScope.launch {
            vm.loadSessions(projectId, more).join()
            val state = vm.state.value
            val items = listOf("＋ 开始新对话") + state.sessions.map {
                "${it.text("name").ifBlank { "未命名对话 · ${it.text("id").take(8)}" }}${if (it.flag("active")) " · 当前" else ""}\n${it.text("updatedAt")}"
            } + if (state.sessionCursor != null) listOf("查看更多对话…") else emptyList()
            AlertDialog.Builder(this@MainActivity).setTitle("我的对话").setItems(items.toTypedArray()) { _, index ->
                when { index == 0 -> vm.selectSession(projectId)
                    index <= state.sessions.size -> vm.selectSession(projectId, state.sessions[index - 1].text("id"))
                    else -> sessions(projectId, true) }
            }.setNegativeButton("返回") { _, _ -> projects() }.show()
        }
    }
    private fun models() {
        if (!vm.state.value.connected) { toast("请先选择工作空间并打开一个会话。"); return }
        val models = vm.state.value.models
        if (models.isEmpty()) {
            vm.rpc("get_available_models")
            AlertDialog.Builder(this).setTitle("尚无可用模型").setMessage("正在请求模型列表。若仍为空，请先在主机 Pi 中使用 /login 配置提供商，再回来选择模型。连接成功不代表已配置模型。")
                .setPositiveButton("知道了", null).show(); return
        }
        AlertDialog.Builder(this).setTitle("选择模型").setItems(models.map { "${it.text("id")}\n${it.text("provider")}" }.toTypedArray()) { _, index ->
            val model = models[index]
            vm.rpc("set_model", buildJsonObject { put("provider", model.text("provider")); put("modelId", model.text("id")) }); vm.rpc("get_state")
        }.setNegativeButton("取消", null).show()
    }
    private fun outboxDetails() {
        val entry = vm.state.value.outbox ?: return
        val message = when (entry.status) {
            OutboxStatus.SENDING -> "仅已写入本地连接队列，正在等待 Pi 接受或拒绝；原消息仍保留。"
            OutboxStatus.REJECTED -> "Pi 明确未接受这条消息，可编辑原消息后再发送。\n${entry.reason}"
            OutboxStatus.UNCERTAIN -> "没有得到明确回执，可能是传输异常或连接中断。请先同步记录确认是否执行；不要盲目重复发送。"
            else -> "Pi 已接受这条消息。"
        }
        val builder = AlertDialog.Builder(this).setTitle("发送回执").setMessage(message)
            .setNegativeButton("关闭", null)
        if (entry.status == OutboxStatus.UNCERTAIN) {
            builder.setNeutralButton("同步记录") { _, _ -> vm.refreshHistory() }
            builder.setPositiveButton("我已核对，恢复草稿") { _, _ -> vm.acknowledgeUncertain(); vm.restoreOutboxDraft() }
        } else if (entry.status == OutboxStatus.REJECTED) builder.setPositiveButton("恢复草稿") { _, _ -> vm.restoreOutboxDraft() }
        builder.show()
    }
    private fun sessionActions() {
        if (vm.state.value.sessionId.isBlank()) return
        AlertDialog.Builder(this).setTitle("对话管理").setItems(arrayOf("重命名对话", "思考深度", "压缩上下文", "清空排队消息", "同步记录并重连", "查看用量统计", "确认未回执指令", "重新打开此会话")) { _, i ->
            when (i) {
                0 -> { val content = column(); val field = EditText(this).apply { hint = "给这段对话起个名字" }; content.addView(field)
                    AlertDialog.Builder(this).setTitle("重命名对话").setView(content).setPositiveButton("保存") { _, _ -> vm.rpc("set_session_name", buildJsonObject { put("name", field.text.toString()) }) }.setNegativeButton("取消", null).show() }
                1 -> { val levels = arrayOf("off", "minimal", "low", "medium", "high", "xhigh")
                    AlertDialog.Builder(this).setTitle("思考深度").setItems(arrayOf("关闭", "最少", "较低", "适中", "较高", "最高")) { _, n -> vm.rpc("set_thinking_level", buildJsonObject { put("level", levels[n]) }) }.show() }
                2 -> AlertDialog.Builder(this).setTitle("压缩上下文？").setMessage("Pi 将整理当前对话的上下文。")
                    .setPositiveButton("压缩") { _, _ -> vm.rpc("compact") }.setNegativeButton("取消", null).show()
                3 -> AlertDialog.Builder(this).setMessage("清空尚未执行的调整指令与后续消息？")
                    .setPositiveButton("清空") { _, _ -> vm.rpc("clear_queue") }.setNegativeButton("取消", null).show()
                4 -> vm.refreshHistory()
                5 -> { vm.rpc("get_session_stats"); toast("正在请求用量统计，结果将显示在状态中。") }
                6 -> AlertDialog.Builder(this).setTitle("确认未回执指令").setMessage("请先检查同步后的记录，确认哪些指令已经执行。清除 ${vm.state.value.pendingCount} 条本地未确认标记？此操作不会重发指令或取消任务。")
                    .setPositiveButton("已检查，清除标记") { _, _ -> vm.acknowledgeUncertain() }.setNegativeButton("保留标记", null).show()
                7 -> vm.reopenSession()
            }
        }.show()
    }
    private fun extensionSummary(ui: ExtensionUiState): String = buildList {
        add(ui.notice)
        ui.notifications.lastOrNull()?.let { add("扩展通知：$it") }
        ui.statuses.values.toList().takeLast(2).forEach { add("扩展状态：$it") }
        if (ui.widgets.isNotEmpty()) add("扩展文本组件 ${ui.widgets.size} 项 · 点此查看")
        if (ui.pending.isNotEmpty()) add("扩展待办 ${ui.pending.size} 项 · 不会自动确认")
    }.joinToString("\n")

    private fun extensionDetails() {
        val ui = vm.state.value.extensionUi
        val content = column()
        content.label(ui.notice)
        ui.notifications.forEach { content.label("扩展通知：$it") }
        ui.statuses.forEach { (key, text) -> content.label("扩展状态 [$key]\n$text") }
        ui.widgets.forEach { (key, lines) -> content.label("扩展组件 [$key]\n${lines.joinToString("\n")}") }
        ui.deliveries.forEach { (id, delivery) -> content.label("回复 ${id.take(16)}：" + when (delivery.status) {
            ExtensionUiDeliveryStatus.SENT -> "传输已提交，等待桥接确认"
            ExtensionUiDeliveryStatus.ACCEPTED -> "桥接已接收，不代表 Pi 回调完成"
            ExtensionUiDeliveryStatus.UNCERTAIN -> "状态不确定，禁止自动重发"
            ExtensionUiDeliveryStatus.REJECTED -> "被拒绝，未重发；原始错误已隐藏"
        }) }
        AlertDialog.Builder(this).setTitle("扩展交互（非连接状态）")
            .setView(ScrollView(this).apply { addView(content) }).setNegativeButton("关闭", null).show()
    }

    private fun extensionSuggestion() {
        val suggestion = vm.state.value.extensionUi.suggestion ?: return
        val content = column()
        content.label("这是扩展提供的草稿建议。只有点击「替换草稿」才会覆盖当前文字；不会发送，也不会替换附件。")
        content.label(suggestion).setTextIsSelectable(true)
        val dialog = AlertDialog.Builder(this).setTitle("扩展草稿建议")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("替换草稿", null).setNegativeButton("保留当前草稿", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (vm.applyExtensionSuggestion()) dialog.dismiss() else toast("发送箱尚未确认，请先处理；当前草稿未变更。")
            }
        }
        dialog.show()
    }

    private fun renderExtension(state: UiState) {
        val request = if (state.connected) state.extensionUi.active(System.currentTimeMillis()) else null
        if (request?.id != extensionDialogId) {
            extensionDialog?.dismiss(); extensionDialog = null; extensionDialogId = null; extensionCountdown = null
        }
        if (request == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (extensionDialogId == request.id) {
            extensionCountdown?.text = "扩展请求 · 剩余 ${((request.expiresAt - System.currentTimeMillis()).coerceAtLeast(0) + 999) / 1000} 秒\n超时将关闭，不会自动确认。"
            return
        }
        val content = column()
        val countdown = content.label("")
        if (request.message.isNotEmpty()) content.label(request.message)
        var editor: EditText? = null
        val builder = AlertDialog.Builder(this).setTitle(request.title.ifBlank { "扩展交互" })
            .setNegativeButton("取消") { _, _ -> vm.respondExtensionUi(request.id, buildJsonObject { put("cancelled", true) }) }
        if (request.method == "select") {
            val selected = state.extensionSelections[request.id]
            builder.setSingleChoiceItems(request.options.toTypedArray(), selected?.let { request.options.indexOf(it) } ?: -1) { dialog, index ->
                vm.selectExtensionOption(request.id, request.options[index])
                (dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
            }
            builder.setPositiveButton("确认", null)
        } else if (request.method == "confirm") builder.setPositiveButton("确认", null)
        else {
            editor = EditText(this).apply {
                contentDescription = "扩展输入"
                hint = request.placeholder
                isSingleLine = request.method == "input"
                inputType = InputType.TYPE_CLASS_TEXT or if (request.method == "editor") InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
                minLines = if (request.method == "editor") 4 else 1
                maxLines = 8
                filters = arrayOf(android.text.InputFilter.LengthFilter(65536))
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                setText(state.extensionDrafts[request.id] ?: request.prefill)
                doAfterTextChanged { vm.updateExtensionDraft(request.id, it?.toString().orEmpty()) }
            }
            content.addView(editor)
            builder.setPositiveButton("提交", null)
        }
        builder.setView(content)
        val dialog = builder.create()
        extensionDialog = dialog; extensionDialogId = request.id; extensionCountdown = countdown
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnCancelListener {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                vm.respondExtensionUi(request.id, buildJsonObject { put("cancelled", true) })
        }
        dialog.setOnDismissListener {
            if (extensionDialog === dialog) { extensionDialog = null; extensionDialogId = null; extensionCountdown = null }
        }
        dialog.setOnShowListener {
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            button.isEnabled = request.method != "select" || state.extensionSelections[request.id]?.let { it in request.options } == true
            button.setOnClickListener {
                val response = when (request.method) {
                    "confirm" -> buildJsonObject { put("confirmed", true) }
                    "select" -> vm.state.value.extensionSelections[request.id]?.let { option -> buildJsonObject { put("value", option) } }
                    else -> buildJsonObject { put("value", editor?.text?.toString().orEmpty()) }
                }
                if (response != null) {
                    vm.respondExtensionUi(request.id, response)
                    // A queued/uncertain attempt must not offer another send. A proven local
                    // refusal keeps this dialog open for an explicit manual retry only.
                    if (request.id in vm.state.value.extensionUi.deliveries) dialog.dismiss()
                    else if (request.id in vm.state.value.extensionUi.pending)
                        toast("扩展回复未发送，可手动重试；不会自动重答。")
                }
            }
        }
        dialog.show()
        countdown.text = "扩展请求 · 剩余 ${((request.expiresAt - System.currentTimeMillis()).coerceAtLeast(0) + 999) / 1000} 秒\n超时将关闭，不会自动确认。"
    }

    private fun commands() {
        vm.refreshCommands()
        val content = column()
        content.label("命令来自服务器；选择只打开参数编辑，不会立即执行。运行中不执行命令，以免被当作调整任务。")
        val search = EditText(this).apply { hint = "搜索命令"; contentDescription = "搜索命令"; isSingleLine = true }
        content.addView(search)
        val list = ListView(this)
        content.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 300.dp))
        val dialog = AlertDialog.Builder(this).setTitle("发现命令").setView(content).setNegativeButton("关闭", null).create()
        var visible = emptyList<DiscoveredCommand>()
        fun refresh() {
            val query = search.text.toString().trim()
            visible = vm.state.value.commands.filter { it.name.contains(query, true) || it.description.contains(query, true) }
            list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, visible.map {
                "/${it.name} · " + when (it.source) { "extension" -> "扩展"; "prompt" -> "提示模板"; else -> "技能" } + "\n${it.description}"
            })
        }
        search.doAfterTextChanged { refresh() }
        list.setOnItemClickListener { _, _, position, _ ->
            val command = visible[position]
            dialog.dismiss(); commandConfirmation(command)
        }
        val job = lifecycleScope.launch { vm.state.collect { refresh() } }
        dialog.setOnDismissListener { job.cancel() }
        dialog.show(); refresh()
    }

    private fun commandConfirmation(command: DiscoveredCommand) {
        val content = column()
        content.label(command.description)
        content.label("确认后将通过普通消息发送 /${command.name}。已有草稿或附件不会被覆盖；任务运行中禁止执行，避免普通消息转为调整任务而改变命令语义。")
        val args = EditText(this).apply { hint = "可选参数"; contentDescription = "命令参数"; filters = arrayOf(android.text.InputFilter.LengthFilter(65536)) }
        content.addView(args)
        val dialog = AlertDialog.Builder(this).setTitle("执行 /${command.name}").setView(content)
            .setPositiveButton("确认执行", null).setNegativeButton("取消", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (vm.executeCommand(command.name, args.text.toString())) dialog.dismiss()
                else toast("命令未执行：请等待任务空闲，并先处理现有草稿、附件与未确认发送箱。")
            }
        }
        dialog.show()
    }

    private fun appUpdates() {
        val content = column()
        val label = content.label("")
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }; content.addView(progress)
        val check = content.action("检查签名正式版") { vm.updates.check() }
        val download = content.action("下载更新") { vm.updates.download() }
        val cancel = content.action("取消下载") { vm.updates.cancelDownload() }
        val install = content.action("安装已验证的更新") {
            if (!packageManager.canRequestPackageInstalls()) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                toast("请允许此来源安装应用，返回后再次点击安装。")
            } else AlertDialog.Builder(this).setTitle("更新 Pi Pocket？").setMessage("Android 将再次确认安装。签名已验证，已有连接设置会保留。")
                .setPositiveButton("继续安装") { _, _ -> vm.updates.install(this) }.setNegativeButton("取消", null).show()
        }
        val dialog = AlertDialog.Builder(this).setTitle("应用更新").setView(ScrollView(this).apply { addView(content) }).setNegativeButton("关闭", null).create()
        val job = lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { vm.updates.state.collect {
            label.text = it.message; progress.progress = it.progress; progress.visibility = if (it.downloading) View.VISIBLE else View.GONE
            check.isEnabled = !it.checking && !it.downloading; download.isEnabled = it.available != null && !it.checking && !it.downloading && !it.ready
            cancel.visibility = if (it.downloading) View.VISIBLE else View.GONE; install.isEnabled = it.ready
        } } }
        dialog.setOnDismissListener { job.cancel() }; dialog.show(); vm.updates.check(false)
    }
    private fun serverUpdates() {
        val content = column()
        val label = content.label("需要单独的管理员令牌。服务端更新会等待当前任务结束，再重启服务；不会升级 Pi 本身。")
        label.setTextIsSelectable(true)
        var available: String? = null
        val states = mapOf("idle" to "就绪", "checking" to "检查中", "available" to "有新版本", "downloading" to "下载中", "downloaded" to "已下载", "waitingForIdle" to "等待任务结束", "applying" to "正在应用", "healthy" to "更新成功", "rolledBack" to "已回滚", "failed" to "更新失败", "cancelled" to "已取消")
        fun request(path: String, body: JsonObject? = null) {
            lifecycleScope.launch {
                try {
                    val result = vm.api.rest("/api/v1/updates/$path", body, true)
                    if (path == "server") {
                        available = result["availableVersion"]?.jsonPrimitive?.contentOrNull
                        label.text = "当前版本：${result.text("currentVersion")}\n可用版本：${available ?: "暂无"}\n兼容性：${if (result.flag("compatible")) "兼容" else "暂不可用"}\n${result.text("notes").take(4000)}"
                    } else label.text = "状态：${states[result.text("state")] ?: "未知"}\n目标版本：${result.text("targetVersion").ifBlank { "—" }}\n${result.text("message")}\n${result.text("updatedAt")}"
                } catch (_: Exception) { label.text = "管理请求未成功。请确认网络可用，且已保存单独的管理员令牌；连接令牌不能用于更新管理。" }
            }
        }
        content.action("检查服务端新版本") { request("check", buildJsonObject {}) }
        content.action("刷新版本信息") { request("server") }
        content.action("刷新更新状态") { request("status") }
        content.action("下载服务端更新") { request("download", buildJsonObject { available?.let { put("version", it) } }) }
        content.action("应用已下载的更新…") {
            val version = available
            if (version.isNullOrBlank()) toast("请先刷新版本信息。")
            else AlertDialog.Builder(this).setTitle("应用服务端 $version？").setMessage("当前任务结束后服务将重启。健康检查失败会回滚到原版本。")
                .setPositiveButton("确认更新") { _, _ -> request("apply", buildJsonObject { put("version", version); put("confirm", true) }) }.setNegativeButton("取消", null).show()
        }
        content.action("取消服务端更新") { request("cancel", buildJsonObject {}) }
        AlertDialog.Builder(this).setTitle("服务端更新").setView(ScrollView(this).apply { addView(content) }).setNegativeButton("关闭", null).show()
        request("status")
    }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
