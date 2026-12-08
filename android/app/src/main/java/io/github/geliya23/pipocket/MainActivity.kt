package io.github.geliya23.pipocket

import android.content.Intent
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.view.WindowManager
import android.view.MotionEvent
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
    private val adapter by lazy { ChatAdapter(imageLoader = { ref -> vm.api.loadMedia(ref) }) }
    private var sessionDialog: AlertDialog? = null
    private var extensionDialog: AlertDialog? = null
    private var extensionDialogId: String? = null
    private var extensionCountdown: TextView? = null
    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let(vm::attach) }
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.background = NativeTheme.atmosphere(this)
        NativeTheme.panel(binding.connectionPanel, clear = true)
        NativeTheme.panel(binding.composer, R.dimen.native_radius_hero)
        listOf(binding.sessions, binding.settings, binding.sessionActions, binding.diagnostics).forEach {
            NativeTheme.panel(it, R.dimen.native_radius_capsule)
        }
        nativeButton(binding.send, primary = true)
        nativeButton(binding.emptyAction, primary = true)
        androidx.core.view.WindowCompat.getInsetsController(window, binding.root).isAppearanceLightNavigationBars =
            resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK != android.content.res.Configuration.UI_MODE_NIGHT_YES
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            // Preserve the editor's usable height while the keyboard is open. All controls
            // return on dismissal; no navigation or connection state is changed.
            val editing = insets.isVisible(WindowInsetsCompat.Type.ime())
            binding.title.visibility = if (editing) View.GONE else View.VISIBLE
            binding.connectionPanel.visibility = if (editing) View.GONE else View.VISIBLE
            insets
        }
        binding.messages.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.messages.adapter = adapter
        binding.sendMode.adapter = nativeRows(listOf("普通消息", "调整任务", "后续消息"), spinner = true)
        if (resources.configuration.screenWidthDp < 360 || resources.configuration.fontScale >= 1.3f) {
            // Keep the selected send mode readable even when the busy label becomes 补充指令.
            binding.composerActions.removeView(binding.sendMode)
            binding.composerActions.addView(Space(this), 2,
                LinearLayout.LayoutParams(0, 1, 1f))
            binding.composer.addView(binding.sendMode, 1,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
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
            NativeDialogBuilder().setTitle("停止任务").setMessage("停止当前任务不会自动取消后续排队消息。请选择处理方式。")
                .setPositiveButton("停止当前") { _, _ -> vm.stop(false) }
                .setNeutralButton("停止并清空队列") { _, _ -> vm.stop(true) }
                .setNegativeButton("返回", null).show()
        }
        binding.sessionActions.setOnClickListener { if (vm.state.value.sessionId.isBlank()) projects() else sessionActions() }
        binding.outbox.setOnClickListener { outboxDetails() }
        binding.attach.setOnClickListener { picker.launch("image/*") }
        binding.attachments.setOnClickListener {
            NativeDialogBuilder().setTitle("已添加的图片").setMessage("移除下一条消息中的全部图片？")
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
                    binding.title.text = if (state.sessionId.isBlank()) "Pi Pocket" else state.sessionName.ifBlank { "未命名对话" }
                    binding.models.text = (if (state.modelChanging) "正在切换模型…" else state.selectedModel?.name?.ifBlank { state.model } ?: state.model.ifBlank { "选择模型" }).take(40) + "  ▾"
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
                    val imageReason = ModelMetadata.imageBlockReason(state.selectedModel, state.modelChanging)
                    binding.attach.isEnabled = state.connected && !state.conversation.exited && !state.uploading && !locked && imageReason == null
                    binding.imageNotice.text = imageReason.orEmpty()
                    binding.imageNotice.visibility = if (state.connected && imageReason != null) View.VISIBLE else View.GONE
                    binding.historyNotice.text = state.historyNotice
                    binding.historyNotice.visibility = if (state.historyNotice.isNotBlank()) View.VISIBLE else View.GONE
                    binding.history.isEnabled = !state.conversation.busy && !state.historyLoading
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
                    binding.emptyScroll.visibility = if (empty) View.VISIBLE else View.GONE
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
                    // Connected state already has a live status + model. Keep the redundant
                    // detail in diagnostics, leaving the conversation the majority of the screen.
                    (binding.connectionDetail.parent as View).visibility = if (state.connected) View.GONE else View.VISIBLE
                    binding.connectionDetail.text = when {
                        state.connected && state.conversation.busy -> "正在处理 · 你可以补充指令，或停止当前任务"
                        state.connected -> "实时连接已就绪 · ${state.model.ifBlank { "请选择可用模型" }}" + state.thinkingLevel.takeIf { it.isNotBlank() }?.let { " · 思考${ModelMetadata.thinkingNames[it]}" }.orEmpty()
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
    override fun onStart() { super.onStart(); adapter.resume(); vm.foreground(true) }
    override fun onStop() {
        adapter.pause(); sessionDialog?.dismiss(); sessionDialog = null
        // Programmatic/background dismissal is NOT cancellation or confirmation.
        extensionDialog?.dismiss(); extensionDialog = null; extensionDialogId = null; extensionCountdown = null
        vm.foreground(false); super.onStop()
    }
    override fun onDestroy() {
        binding.messages.adapter = null
        adapter.close()
        super.onDestroy()
    }
    private val Int.dp get() = (this * resources.displayMetrics.density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)
    /** Styling is attached to the window, not its show/dismiss listeners. Validation,
     * extension cancellation, and lifecycle jobs retain their original ownership. */
    private inner class NativeDialogBuilder : AlertDialog.Builder(this@MainActivity) {
        override fun setView(view: View?): AlertDialog.Builder {
            if (view == null) return super.setView(view)
            val content = if (view is ScrollView && view.childCount == 1) {
                view.getChildAt(0).also { view.removeView(it) }
            } else view
            return super.setView(NativeDialogScroll().apply { addView(content) })
        }

        override fun setItems(items: Array<out CharSequence>?, listener: DialogInterface.OnClickListener?): AlertDialog.Builder =
            if (items == null) super.setItems(items, listener)
            else super.setAdapter(nativeRows(items.map(CharSequence::toString)), listener)

        override fun create(): AlertDialog {
            val dialog = super.create()
            val decor = dialog.window?.decorView
            decor?.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    view.post { if (dialog.isShowing) nativeDialog(dialog) }
                }
                override fun onViewDetachedFromWindow(view: View) = Unit
            })
            return dialog
        }
    }

    /** Keep controls reachable with large text, a short display, or the keyboard open. */
    private inner class NativeDialogScroll : ScrollView(this@MainActivity) {
        init { isFillViewport = false; clipToPadding = false }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val ime = ViewCompat.getRootWindowInsets(this)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
            val available = (resources.displayMetrics.heightPixels - ime).coerceAtLeast(160.dp)
            val maximum = (available * .64f).toInt()
            val requested = View.MeasureSpec.getSize(heightMeasureSpec)
            val cap = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) maximum else minOf(maximum, requested)
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST))
        }
    }

    private fun nativeDialog(dialog: AlertDialog) {
        dialog.window?.apply {
            setBackgroundDrawable(NativeTheme.sheet(this@MainActivity))
            setDimAmount(.18f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setLayout(minOf(560.dp, resources.displayMetrics.widthPixels - 32.dp), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        fun style(view: View) {
            when (view) {
                is EditText -> if (view.tag != "native-input") nativeInput(view)
                is Button -> nativeButton(view, view === dialog.getButton(AlertDialog.BUTTON_POSITIVE))
                is TextView -> {
                    view.typeface = Typeface.create(if (view.id == androidx.appcompat.R.id.alertTitle) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
                    view.setTextColor(color(if (view.tag == "native-note") R.color.native_ink_secondary else R.color.native_ink))
                    view.textSize = if (view.id == androidx.appcompat.R.id.alertTitle) 26f else if (view.tag == "native-note") 15f else 17f
                    if (view.parent is ListView) {
                        view.minHeight = 54.dp
                        view.setPadding(18.dp, 12.dp, 18.dp, 12.dp)
                        view.isSingleLine = false
                    }
                    if (view is CheckedTextView) view.checkMarkTintList = ColorStateList.valueOf(color(R.color.native_tint))
                }
            }
            if (view is ListView) {
                view.divider = null
                preserveListGestures(view)
                view.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                    override fun onChildViewAdded(parent: View?, child: View?) { child?.let(::style) }
                    override fun onChildViewRemoved(parent: View?, child: View?) = Unit
                })
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) style(view.getChildAt(index))
        }
        dialog.window?.decorView?.let(::style)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun preserveListGestures(list: ListView) {
        // The ListView still performs its own clicks/accessibility actions. Only reserve
        // drags that begin on it; drag the surrounding form to scroll the outer sheet.
        list.setOnTouchListener { view, event ->
            view.parent.requestDisallowInterceptTouchEvent(
                event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL)
            false
        }
    }

    private fun nativeRows(values: List<String>, spinner: Boolean = false): ArrayAdapter<String> =
        object : ArrayAdapter<String>(this, if (spinner) android.R.layout.simple_spinner_item else android.R.layout.simple_list_item_1, values.toMutableList()) {
            private fun row(view: View, dropdown: Boolean): View = view.apply {
                (this as? TextView)?.apply {
                    textSize = if (spinner && !dropdown) 13f else 17f
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    setTextColor(color(R.color.native_ink)); minHeight = if (spinner && !dropdown) 44.dp else 54.dp
                    setPadding(if (spinner) 8.dp else 16.dp, 10.dp, if (spinner) 8.dp else 16.dp, 10.dp)
                    isSingleLine = spinner && !dropdown
                    if (!spinner || dropdown) maxLines = Int.MAX_VALUE
                }
            }
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = row(super.getView(position, convertView, parent), false).apply {
                if (spinner) (this as? TextView)?.let { it.text = "${getItem(position)} ▾" }
            }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View = row(super.getDropDownView(position, convertView, parent), true)
        }

    private fun nativeButton(button: Button, primary: Boolean = false) {
        button.isAllCaps = false; button.textSize = 17f
        button.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        button.minimumHeight = 50.dp; button.minHeight = 50.dp
        button.setPadding(18.dp, 10.dp, 18.dp, 10.dp)
        button.backgroundTintList = null
        button.background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), GradientDrawable().apply {
                setColor(color(R.color.native_well)); cornerRadius = 9999.dp.toFloat()
            })
            addState(intArrayOf(android.R.attr.state_pressed), if (primary) GradientDrawable().apply {
                setColor(color(R.color.native_glow)); cornerRadius = 9999.dp.toFloat(); alpha = 180
            } else NativeTheme.glass(this@MainActivity, R.dimen.native_radius_capsule, clear = true))
            addState(intArrayOf(), if (primary) GradientDrawable().apply {
                setColor(color(R.color.native_glow)); cornerRadius = 9999.dp.toFloat()
                setStroke(1.dp, color(R.color.native_rim))
            } else NativeTheme.glass(this@MainActivity, R.dimen.native_radius_capsule))
        }
        button.setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(color(R.color.native_ink_tertiary), color(if (primary) R.color.native_on_glow else R.color.native_ink))))
    }

    private fun nativeInput(input: EditText, search: Boolean = false) {
        input.tag = "native-input"
        input.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        input.textSize = 17f
        input.setTextColor(color(R.color.native_ink)); input.setHintTextColor(color(R.color.native_ink_secondary))
        input.backgroundTintList = null
        input.background = if (search) NativeTheme.glass(this, R.dimen.native_radius_capsule) else null
        input.setPadding(if (search) 16.dp else 0, 12.dp, if (search) 16.dp else 0, 12.dp)
        input.minHeight = if (search) 44.dp else 54.dp
        input.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(20.dp, 8.dp, 20.dp, 18.dp)
    }
    private fun LinearLayout.label(text: String): TextView = TextView(context).also {
        it.tag = "native-note"
        it.text = text; it.textSize = 15f; it.setTextColor(color(R.color.native_ink_secondary))
        it.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        it.setLineSpacing(4.dp.toFloat(), 1f); it.setPadding(0, 12.dp, 0, 12.dp); addView(it)
    }
    private fun LinearLayout.action(title: String, block: () -> Unit): Button = androidx.appcompat.widget.AppCompatButton(context).also {
        it.text = title; nativeButton(it)
        it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 8.dp }
        it.setOnClickListener { block() }; addView(it)
    }
    private fun LinearLayout.field(hint: String, value: String = "", secret: Boolean = false): EditText {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = 66.dp
        }
        row.addView(TextView(context).apply {
            text = hint; textSize = 17f; setTextColor(color(R.color.native_ink))
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setPadding(0, 12.dp, 12.dp, 12.dp)
        }, LinearLayout.LayoutParams(104.dp, ViewGroup.LayoutParams.WRAP_CONTENT))
        val input = androidx.appcompat.widget.AppCompatEditText(context).apply {
            nativeInput(this)
            this.hint = if (secret) "粘贴令牌，不含 Bearer 前缀" else "https://pi-pocket.finchina.qzz.io"
            setText(value); isSingleLine = true; gravity = Gravity.END or Gravity.CENTER_VERTICAL
            inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            // Password inputType can install a monospace face; Native always uses the system sans.
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            if (secret) { importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS; isSaveEnabled = false }
        }
        row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(View(context).apply { setBackgroundColor(color(R.color.native_hairline)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, (resources.displayMetrics.density * .5f).toInt())))
        return input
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
        val dialog = NativeDialogBuilder().setTitle("连接与设置")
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
        val dialog = NativeDialogBuilder().setTitle("连接检测").setView(ScrollView(this).apply { addView(content) })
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
            NativeDialogBuilder().setTitle("选择工作空间")
                .setItems(projects.map { it.text("name").let { name -> if (name == "Workspace") "我的工作空间" else name } }.toTypedArray()) { _, index -> sessions(projects[index].text("id")) }
                .setNegativeButton("取消", null).show()
        }
    }
    private fun sessions(projectId: String) {
        sessionDialog?.dismiss()
        val content = column()
        val query = EditText(this).apply { nativeInput(this, search = true); hint = "搜索会话名称或 ID"; contentDescription = "搜索会话名称或 ID"; isSingleLine = true; maxLines = 1; setText("") }
        content.addView(query)
        val notice = content.label("正在搜索会话…")
        val rows = nativeRows(emptyList())
        val list = ListView(this).apply {
            adapter = rows
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, minOf(280.dp, (resources.displayMetrics.heightPixels * .32f).toInt()))
        }
        content.addView(list)
        val more = content.action("继续搜索更多会话") { vm.loadSessions(projectId, true, query.text.toString()) }
        val dialog = NativeDialogBuilder().setTitle("我的对话").setView(content)
            .setPositiveButton("新建对话") { _, _ -> vm.selectSession(projectId) }
            .setNegativeButton("关闭", null).create()
        var shown: List<JsonObject> = emptyList()
        var debounce: kotlinx.coroutines.Job? = null
        query.doAfterTextChanged {
            // Invalidate immediately, before debounce, so an earlier query can never flash newer results.
            vm.cancelSessionSearch(); shown = emptyList(); rows.clear(); more.isEnabled = false
            debounce?.cancel()
            if (runCatching { SessionSearchPolicy.normalize(query.text.toString()) }.isFailure) {
                notice.text = "搜索最多 128 个字符、512 字节"; more.visibility = View.GONE
                return@doAfterTextChanged
            }
            notice.text = "正在搜索会话…"
            debounce = lifecycleScope.launch { kotlinx.coroutines.delay(250); vm.loadSessions(projectId, query = query.text.toString()) }
        }
        list.setOnItemClickListener { _, _, index, _ ->
            shown.getOrNull(index)?.let { vm.selectSession(projectId, it.text("id")); dialog.dismiss() }
        }
        val job = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { vm.state.collect { state ->
                val expected = runCatching { SessionSearchPolicy.normalize(query.text.toString()) }.getOrNull()
                if (state.sessionSearchProject != projectId || state.sessionQuery != expected) return@collect
                shown = state.sessions
                rows.clear(); rows.addAll(shown.map {
                    "${it.text("name").take(512).ifBlank { "未命名对话 · ${it.text("id").take(8)}" }}" +
                        (if (it.flag("active")) " · 当前" else "") + (if (it.flag("namePartial")) " · 名称未完整扫描" else "")
                }); rows.notifyDataSetChanged()
                notice.text = buildList {
                    add(if (state.sessionSearchLoading) "正在搜索会话…" else state.sessionSearchNotice)
                    if (state.sessionSearchPartial) add("结果不完整：" + state.sessionSearchReasons.joinToString("；").ifBlank { "部分记录未能完整扫描" })
                }.joinToString("\n")
                more.visibility = if (state.sessionCursor != null) View.VISIBLE else View.GONE
                more.isEnabled = !state.sessionSearchLoading
                more.text = if (state.sessionSearchLoading) "正在搜索…" else "继续搜索更多会话"
            } }
        }
        dialog.setOnDismissListener { debounce?.cancel(); job.cancel(); vm.cancelSessionSearch(); if (sessionDialog === dialog) sessionDialog = null }
        sessionDialog = dialog; dialog.show()
        vm.loadSessions(projectId, query = "")
    }
    private fun models() {
        if (!vm.state.value.connected) { toast("请先选择工作空间并打开一个会话。"); return }
        val models = vm.state.value.modelOptions
        if (models.isEmpty()) {
            vm.refreshMetadata()
            NativeDialogBuilder().setTitle("尚无可用模型").setMessage("正在请求模型列表。若仍为空，请先在主机 Pi 中使用 /login 配置提供商，再回来选择模型。连接成功不代表已配置模型。")
                .setPositiveButton("知道了", null).show(); return
        }
        NativeDialogBuilder().setTitle("选择模型 · 点选查看能力").setItems(models.map {
            "${it.name.ifBlank { it.id }} · ${it.provider}\n" + when { it.input == null -> "图片能力未知"; it.supportsImages -> "支持图片"; else -> "仅文字" }
        }.toTypedArray()) { _, index ->
            val model = models[index]
            NativeDialogBuilder().setTitle("模型能力").setMessage(model.summary())
                .setPositiveButton("使用此模型") { _, _ -> if (!vm.setModel(model)) toast("模型尚未切换，请刷新后重试；附件已保留。") }
                .setNegativeButton("取消", null).show()
        }.setNeutralButton("刷新能力") { _, _ -> vm.refreshMetadata() }.setNegativeButton("取消", null).show()
    }

    private fun thinkingLevels() {
        val levels = vm.state.value.thinkingLevels
        if (levels.isEmpty() || vm.state.value.modelChanging) {
            vm.refreshMetadata()
            NativeDialogBuilder().setTitle("思考深度").setMessage("等待服务器返回当前模型可用档位；不会使用固定列表或猜测支持能力。")
                .setPositiveButton("知道了", null).show(); return
        }
        NativeDialogBuilder().setTitle("思考深度 · 服务器可用档位").setItems(levels.map {
            ModelMetadata.thinkingNames.getValue(it) + if (it == vm.state.value.thinkingLevel) " · 当前" else ""
        }.toTypedArray()) { _, index -> if (!vm.setThinkingLevel(levels[index])) toast("模型能力已变化，请重新打开档位列表。") }
            .setNegativeButton("取消", null).show()
    }

    private fun usageStats() {
        val content = column()
        val notice = content.label("")
        val summary = content.label("").apply { setTextIsSelectable(true) }
        val refresh = content.action("刷新用量") { vm.refreshStats() }
        val dialog = NativeDialogBuilder().setTitle("会话用量统计").setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("关闭", null).create()
        val job = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { vm.state.collect {
                notice.text = it.usageNotice
                summary.text = it.usage?.summary() ?: "暂无用量；未知值不等于零。"
                refresh.isEnabled = it.connected && !it.usageLoading
                refresh.text = if (it.usageLoading) "正在读取…" else "刷新用量"
            } }
        }
        dialog.setOnDismissListener { job.cancel() }; dialog.show(); vm.refreshStats()
    }
    private fun outboxDetails() {
        val entry = vm.state.value.outbox ?: return
        val message = when (entry.status) {
            OutboxStatus.SENDING -> "仅已写入本地连接队列，正在等待 Pi 接受或拒绝；原消息仍保留。"
            OutboxStatus.REJECTED -> "Pi 明确未接受这条消息，可编辑原消息后再发送。\n${entry.reason}"
            OutboxStatus.UNCERTAIN -> "没有得到明确回执，可能是传输异常或连接中断。请先同步记录确认是否执行；不要盲目重复发送。"
            else -> "Pi 已接受这条消息。"
        }
        val builder = NativeDialogBuilder().setTitle("发送回执").setMessage(message)
            .setNegativeButton("关闭", null)
        if (entry.status == OutboxStatus.UNCERTAIN) {
            builder.setNeutralButton("同步记录") { _, _ -> vm.refreshHistory() }
            builder.setPositiveButton("我已核对，恢复草稿") { _, _ -> vm.acknowledgeUncertain(); vm.restoreOutboxDraft() }
        } else if (entry.status == OutboxStatus.REJECTED) builder.setPositiveButton("恢复草稿") { _, _ -> vm.restoreOutboxDraft() }
        builder.show()
    }
    private fun sessionActions() {
        if (vm.state.value.sessionId.isBlank()) return
        NativeDialogBuilder().setTitle("对话管理").setItems(arrayOf("重命名对话", "思考深度", "压缩上下文", "清空排队消息", "同步记录并重连", "查看用量统计", "确认未回执指令", "重新打开此会话")) { _, i ->
            when (i) {
                0 -> { val content = column(); val field = EditText(this).apply { nativeInput(this); hint = "给这段对话起个名字" }; content.addView(field)
                    NativeDialogBuilder().setTitle("重命名对话").setView(content).setPositiveButton("保存") { _, _ -> vm.rpc("set_session_name", buildJsonObject { put("name", field.text.toString()) }) }.setNegativeButton("取消", null).show() }
                1 -> thinkingLevels()
                2 -> NativeDialogBuilder().setTitle("压缩上下文？").setMessage("Pi 将整理当前对话的上下文。")
                    .setPositiveButton("压缩") { _, _ -> vm.rpc("compact") }.setNegativeButton("取消", null).show()
                3 -> NativeDialogBuilder().setMessage("清空尚未执行的调整指令与后续消息？")
                    .setPositiveButton("清空") { _, _ -> vm.rpc("clear_queue") }.setNegativeButton("取消", null).show()
                4 -> vm.refreshHistory()
                5 -> usageStats()
                6 -> NativeDialogBuilder().setTitle("确认未回执指令").setMessage("请先检查同步后的记录，确认哪些指令已经执行。清除 ${vm.state.value.pendingCount} 条本地未确认标记？此操作不会重发指令或取消任务。")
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
        NativeDialogBuilder().setTitle("扩展交互（非连接状态）")
            .setView(ScrollView(this).apply { addView(content) }).setNegativeButton("关闭", null).show()
    }

    private fun extensionSuggestion() {
        val suggestion = vm.state.value.extensionUi.suggestion ?: return
        val content = column()
        content.label("这是扩展提供的草稿建议。只有点击「替换草稿」才会覆盖当前文字；不会发送，也不会替换附件。")
        content.label(suggestion).setTextIsSelectable(true)
        val dialog = NativeDialogBuilder().setTitle("扩展草稿建议")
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
        val builder = NativeDialogBuilder().setTitle(request.title.ifBlank { "扩展交互" })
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
                nativeInput(this)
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
        val search = EditText(this).apply { nativeInput(this, search = true); hint = "搜索命令"; contentDescription = "搜索命令"; isSingleLine = true }
        content.addView(search)
        val list = ListView(this)
        content.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, minOf(300.dp, (resources.displayMetrics.heightPixels * .32f).toInt())))
        val dialog = NativeDialogBuilder().setTitle("发现命令").setView(content).setNegativeButton("关闭", null).create()
        var visible = emptyList<DiscoveredCommand>()
        fun refresh() {
            val query = search.text.toString().trim()
            visible = vm.state.value.commands.filter { it.name.contains(query, true) || it.description.contains(query, true) }
            list.adapter = nativeRows(visible.map {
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
        val args = EditText(this).apply { nativeInput(this); hint = "可选参数"; contentDescription = "命令参数"; filters = arrayOf(android.text.InputFilter.LengthFilter(65536)) }
        content.addView(args)
        val dialog = NativeDialogBuilder().setTitle("执行 /${command.name}").setView(content)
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
            } else NativeDialogBuilder().setTitle("更新 Pi Pocket？").setMessage("Android 将再次确认安装。签名已验证，已有连接设置会保留。")
                .setPositiveButton("继续安装") { _, _ -> vm.updates.install(this) }.setNegativeButton("取消", null).show()
        }
        val dialog = NativeDialogBuilder().setTitle("应用更新").setView(ScrollView(this).apply { addView(content) }).setNegativeButton("关闭", null).create()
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
            else NativeDialogBuilder().setTitle("应用服务端 $version？").setMessage("当前任务结束后服务将重启。健康检查失败会回滚到原版本。")
                .setPositiveButton("确认更新") { _, _ -> request("apply", buildJsonObject { put("version", version); put("confirm", true) }) }.setNegativeButton("取消", null).show()
        }
        content.action("取消服务端更新") { request("cancel", buildJsonObject {}) }
        NativeDialogBuilder().setTitle("服务端更新").setView(ScrollView(this).apply { addView(content) }).setNegativeButton("关闭", null).show()
        request("status")
    }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
