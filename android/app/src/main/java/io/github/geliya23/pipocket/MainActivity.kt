package io.github.geliya23.pipocket

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.geliya23.pipocket.databinding.ActivityMainBinding
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.sample
import kotlinx.serialization.json.*

/** Native screen navigation: session list -> thread; settings and update are real pages. */
class MainActivity : AppCompatActivity() {
    private val vm: PocketViewModel by viewModels()
    private lateinit var binding: ActivityMainBinding
    private val ui by lazy { PocketUi(this) }
    private val adapter by lazy { ChatAdapter(imageLoader = { vm.api.loadMedia(it) }) }
    private var page = "chat"
    private var pageJob: Job? = null
    private var pageClose: (() -> Unit)? = null
    private var updateScreen: UpdateScreen? = null
    private var workspace = ""
    private var sessionQuery = ""
    private var pageBack: (() -> Unit)? = null
    private var settingsOrigin = "chat"
    private var submittedSelection = false
    private var chosenAfter = false
    private var followOutput = true
    private var renderingDraft = false
    private var lastIssue: UiIssue? = null
    private var attachmentKey = ""
    private val localImages = mutableMapOf<String, Uri>()
    private var pickedUri: Uri? = null
    private var beforeImageIds = emptySet<String>()
    private var extensionDialog: AlertDialog? = null
    private var extensionDialogId: String? = null
    private var extensionCountdown: TextView? = null
    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) { pickedUri = uri; beforeImageIds = vm.state.value.attachments.map { it.id }.toSet(); vm.attach(uri) }
    }
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater); setContentView(binding.root)
        WindowCompat.getInsetsController(window,binding.root).apply {
            val light = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK != android.content.res.Configuration.UI_MODE_NIGHT_YES
            isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left,bars.top,bars.right,bars.bottom)
            insets // Keyboard never removes identity or task controls.
        }
        binding.messages.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.messages.adapter = adapter
        binding.messages.addOnScrollListener(object: RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, state: Int) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) followOutput = false
                if (state == RecyclerView.SCROLL_STATE_IDLE && !recyclerView.canScrollVertically(1)) followOutput = true
                binding.latest.visibility = if (followOutput) View.GONE else View.VISIBLE
            }
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                binding.history.visibility=if(vm.state.value.historyCursor!=null && !recyclerView.canScrollVertically(-1)) View.VISIBLE else View.GONE
            }
        })
        binding.latest.setOnClickListener { followOutput = true; scrollLatest(); binding.latest.visibility = View.GONE }
        binding.sessions.setOnClickListener { showSessions() }
        binding.sessionActions.setOnClickListener { sessionActions() }
        binding.models.setOnClickListener { models() }
        binding.prompt.doAfterTextChanged { if (!renderingDraft) vm.updateDraft(it?.toString().orEmpty(), "prompt"); updateSend() }
        binding.send.setOnClickListener {
            val s = vm.state.value
            if (s.conversation.busy && chosenAfter) vm.sendAfterCurrent(binding.prompt.text.toString())
            else vm.sendNow(binding.prompt.text.toString())
        }
        binding.sendNow.setOnClickListener { chosenAfter = false; updateSend() }
        binding.sendLater.setOnClickListener { chosenAfter = true; updateSend() }
        binding.stop.setOnClickListener {
            if (vm.state.value.conversation.queueSteering + vm.state.value.conversation.queueFollowUp == 0) vm.stop()
            else AlertDialog.Builder(this).setTitle("停止任务")
                .setMessage("还有排队消息。只停止当前任务，还是同时清空队列？")
                .setPositiveButton("停止并清空队列") { _,_ -> vm.stop(true) }
                .setNeutralButton("只停止当前") { _,_ -> vm.stop(false) }.setNegativeButton("取消",null).show()
        }
        binding.attach.setOnClickListener { tools() }
        binding.outbox.setOnClickListener { outboxDetails() }
        binding.connectionBanner.setOnClickListener { connectionDetails() }
        binding.history.setOnClickListener { vm.olderHistory() }
        binding.extensionPanel.setOnClickListener { extensionDetails() }
        onBackPressedDispatcher.addCallback(this,object: OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if(page == "chat") showSessions() else pageBack?.invoke() ?: finish()
            }
        })
        workspace = savedInstanceState?.getString("workspace").orEmpty().ifBlank { vm.state.value.projectId }
        val initial = savedInstanceState?.getString("page") ?: when {
            vm.api.config.token.isBlank() -> "connection"
            vm.state.value.sessionId.isNotBlank() -> "chat"
            else -> "sessions"
        }
        when(initial) { "connection" -> connection(); "sessions" -> showSessions(); "settings" -> showSettings(); "updates" -> appUpdates(); else -> showChat() }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { vm.state.sample(60).collect(::render) } }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { while(true) {
            if (page == "chat") renderExtension(vm.state.value); delay(1000)
        } } }
    }
    override fun onSaveInstanceState(outState: Bundle) { outState.putString("page",page); outState.putString("workspace",workspace); super.onSaveInstanceState(outState) }
    override fun onStart() { super.onStart(); adapter.resume(); vm.foreground(true) }
    override fun onResume() { super.onResume(); updateScreen?.onResume() }
    override fun onStop() {
        adapter.pause(); extensionDialog?.dismiss(); extensionDialog=null; extensionDialogId=null; extensionCountdown=null
        vm.foreground(false); super.onStop()
    }
    override fun onDestroy() { pageJob?.cancel(); pageClose?.invoke(); binding.messages.adapter=null; adapter.close(); super.onDestroy() }
    private val Int.dp get() = ui.dp(this)
    private fun color(id:Int) = ui.color(id)
    private fun column() = ui.column()
    private fun LinearLayout.label(value:String) = ui.text(value,15f,muted=true).also { it.setPadding(0,8.dp,0,8.dp); addView(it) }
    private fun LinearLayout.action(value:String, action:()->Unit) = ui.button(value,click=action).also { addView(it) }
    private fun NativeDialogBuilder() = AlertDialog.Builder(this)
    private fun nativeInput(input:EditText) { input.textSize=17f; input.setTextColor(color(R.color.native_ink)); input.minHeight=48.dp }
    private fun toast(value:String) = Toast.makeText(this,value,Toast.LENGTH_LONG).show()
    private fun hideKeyboard() { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(binding.root.windowToken,0); binding.prompt.clearFocus() }
    private fun disposePage() { pageJob?.cancel(); pageJob=null; pageClose?.invoke(); pageClose=null; updateScreen=null }
    private fun showChat() {
        disposePage(); page="chat"; binding.pageHost.removeAllViews(); binding.pageHost.visibility=View.GONE; binding.chatPage.visibility=View.VISIBLE
        followOutput=true; render(vm.state.value)
    }
    private fun page(title:String, key:String, back:()->Unit): LinearLayout {
        hideKeyboard(); disposePage(); page=key; pageBack=back
        extensionDialog?.dismiss(); extensionDialog=null; extensionDialogId=null
        binding.chatPage.visibility=View.GONE; binding.pageHost.visibility=View.VISIBLE; binding.pageHost.removeAllViews()
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        val bar=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL; setPadding(4.dp,4.dp,12.dp,4.dp) }
        bar.addView(ui.button("‹",click=back).apply { contentDescription="返回"; textSize=30f; setPadding(0,0,0,0) },LinearLayout.LayoutParams(48.dp,48.dp))
        bar.addView(ui.text(title,20f,bold=true),LinearLayout.LayoutParams(0,-2,1f))
        root.addView(bar); binding.pageHost.addView(root,ViewGroup.LayoutParams(-1,-1)); return root
    }
    private fun scrollPage(title:String,key:String,back:()->Unit): LinearLayout {
        val root=page(title,key,back); val content=column(); root.addView(ui.scroll(content),LinearLayout.LayoutParams(-1,0,1f)); return content
    }
    private fun scrollLatest() { if (adapter.itemCount>0) binding.messages.scrollToPosition(adapter.itemCount-1) }
    private fun render(s:UiState) {
        binding.title.text=s.sessionName.ifBlank { "新对话" }
        val project=s.projects.firstOrNull { it.text("id")==s.projectId }?.text("name").orEmpty()
        binding.models.text=listOf(project,s.selectedModel?.name?.ifBlank { s.model } ?: s.model.ifBlank { "选择模型" }).filter(String::isNotBlank).joinToString(" · ")+" ▾"
        val locked=s.presentation.composerLocked
        if(binding.prompt.text.toString()!=s.draftText) { renderingDraft=true; binding.prompt.setText(s.draftText); binding.prompt.setSelection(binding.prompt.length()); renderingDraft=false }
        binding.prompt.isEnabled=!locked
        binding.emptyState.visibility=if(s.conversation.rows.isEmpty()) View.VISIBLE else View.GONE
        adapter.submitList(s.conversation.rows) { if(followOutput) scrollLatest() }
        binding.connectionBanner.visibility=if(!s.connected || s.conversation.exited) View.VISIBLE else View.GONE
        binding.connectionBanner.text=when { s.conversation.exited -> "会话已结束 · 点此重新打开"; s.loading -> "正在连接…"; else -> "连接已断开 · 点此查看并重连" }
        val count=s.conversation.queueFollowUp+s.conversation.queueSteering
        binding.taskBar.visibility=if(s.conversation.busy || count>0) View.VISIBLE else View.GONE
        binding.taskState.text=(if(s.conversation.compacting) "正在整理上下文" else if(s.conversation.busy) "Pi 正在执行" else "等待执行") + if(count>0) " · 排队 $count 条" else ""
        binding.stop.isEnabled=s.connected; binding.stop.visibility=if(s.conversation.busy) View.VISIBLE else View.GONE
        binding.history.visibility=if(s.historyCursor!=null && !binding.messages.canScrollVertically(-1)) View.VISIBLE else View.GONE
        binding.history.isEnabled=!s.historyLoading && !s.conversation.busy
        binding.outbox.visibility=if(s.outbox?.status in setOf(OutboxStatus.UNCERTAIN,OutboxStatus.REJECTED,OutboxStatus.SENDING)) View.VISIBLE else View.GONE
        binding.outbox.text=when(s.outbox?.status) { OutboxStatus.SENDING->"正在发送 · 等待接收确认"; OutboxStatus.UNCERTAIN->"这条指令是否收到尚不确定 · 点此核对"; else->"消息未被接收 · 点此查看原因" }
        val pending=s.extensionUi.pending.size
        binding.extensionPanel.visibility=if(pending>0) View.VISIBLE else View.GONE
        binding.extensionPanel.text="需要你的回复 · $pending 项"
        if(!s.conversation.busy) chosenAfter=false
        renderAttachments(s); updateSend()
        if(s.issue!=null && s.issue!=lastIssue) { lastIssue=s.issue; toast(s.issue.message) }
        if(s.issue==null) lastIssue=null

    }
    private fun updateSend() {
        if(!::binding.isInitialized) return
        val s=vm.state.value; val busy=s.conversation.busy
        binding.busyOptions.visibility=if(busy) View.VISIBLE else View.GONE
        binding.sendNow.text=if(!chosenAfter) "✓ 立即补充" else "立即补充"
        binding.sendLater.text=if(chosenAfter) "✓ 完成后执行" else "完成后执行"
        binding.sendNow.isEnabled=!s.presentation.composerLocked; binding.sendLater.isEnabled=!s.presentation.composerLocked
        binding.send.isEnabled=s.connected && !s.conversation.exited && !s.uploading && !s.presentation.composerLocked && binding.prompt.text.isNotBlank()
        binding.send.contentDescription=if(busy) { if(chosenAfter) "排在当前任务后执行" else "立即补充当前任务" } else "发送"
    }
    private fun renderAttachments(s:UiState) {
        pickedUri?.let { uri -> s.attachments.firstOrNull { it.id !in beforeImageIds }?.let { localImages[it.id]=uri; pickedUri=null } }
        val key=s.attachments.joinToString { it.id }+s.uploading+s.presentation.composerLocked
        if(key==attachmentKey) return; attachmentKey=key
        binding.attachmentStrip.removeAllViews(); binding.attachmentScroll.visibility=if(s.attachments.isNotEmpty() || s.uploading) View.VISIBLE else View.GONE
        s.attachments.forEachIndexed { index,image ->
            val tile=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL; background=ui.shape(); setPadding(8.dp,4.dp,0,4.dp) }
            val uri=localImages[image.id]
            if(uri!=null) tile.addView(ImageView(this).apply { setImageURI(uri); scaleType=ImageView.ScaleType.CENTER_CROP; contentDescription="附件 ${index+1}" },LinearLayout.LayoutParams(40.dp,40.dp))
            tile.addView(ui.text("图片 ${index+1} · ${(image.size+1023)/1024} KB",13f).apply { setPadding(8.dp,0,0,0) })
            tile.addView(ui.button("×") { vm.removeAttachment(image.id) }.apply { contentDescription="移除图片 ${index+1}"; isEnabled=!s.presentation.composerLocked; setPadding(0,0,0,0) },LinearLayout.LayoutParams(48.dp,48.dp))
            binding.attachmentStrip.addView(tile,LinearLayout.LayoutParams(-2,-2).apply { marginEnd=8.dp })
        }
        if(s.uploading) binding.attachmentStrip.addView(ui.text("正在上传图片…",14f,muted=true).apply { setPadding(12.dp,12.dp,12.dp,12.dp) })
    }
    private fun tools() {
        val labels=mutableListOf("添加图片","使用命令","模型与思考深度")
        if(vm.state.value.extensionUi.suggestion!=null) labels+="扩展草稿建议"
        labels+="扩展与工具详情"
        NativeDialogBuilder().setTitle("工具").setItems(labels.toTypedArray()) { _,i -> when(i) {
            0 -> { val reason=ModelMetadata.imageBlockReason(vm.state.value.selectedModel,vm.state.value.modelChanging)
                if(reason!=null) NativeDialogBuilder().setTitle("无法添加图片").setMessage(reason).setPositiveButton("选择模型") { _,_->models() }.setNegativeButton("关闭",null).show()
                else if(!vm.state.value.connected) toast("连接会话后再添加图片") else picker.launch("image/*") }
            1->commands(); 2->models(); else->if(labels[i]=="扩展草稿建议") extensionSuggestion() else extensionDetails()
        } }.show()
    }
    private fun connection() {
        val content=scrollPage(if(vm.api.config.token.isBlank()) "连接你的 Pi" else "连接设置","connection") { if(vm.api.config.token.isBlank()) finish() else showSettings() }
        content.label("连接自己的服务器。令牌只在本机加密保存。")
        val hostGroup=ui.field("服务器地址",vm.api.config.host,hint="https://your-server")
        val tokenGroup=ui.field("连接令牌",vm.api.config.token,secret=true,hint="粘贴 connection token")
        content.addView(hostGroup); content.addView(tokenGroup)
        val host=hostGroup.getChildAt(1) as EditText; val token=tokenGroup.getChildAt(1) as EditText
        val result=content.label("").apply { accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val connect=ui.button("连接",true) {
            result.text="正在保存并连接…"
            try { vm.save(ConnectionConfig(host.text.toString(),token.text.toString(),vm.api.config.adminToken)) { outcome ->
                when(outcome) {
                    SaveConnectionResult.Saved -> { if(vm.state.value.serverReachable) { workspace=""; showSessions() } else result.text="配置已保存，但未能连接。${vm.state.value.diagnostic}" }
                    is SaveConnectionResult.Blocked -> result.text=outcome.issue.message
                    is SaveConnectionResult.Failed -> result.text=outcome.message
                }
            } } catch(e:Exception) { result.text=ConnectionErrors.describe(e) }
        }; content.addView(connect)
        content.addView(ui.button("仅测试本次输入") {
            val candidate=ConnectionConfig(host.text.toString(),token.text.toString(),vm.api.config.adminToken)
            lifecycleScope.launch { vm.testConnection(candidate).join(); result.text=vm.state.value.diagnostic }
        })
        pageJob=lifecycleScope.launch { vm.state.collect { connect.isEnabled=!it.loading } }
    }
    private fun showSessions() {
        if(vm.api.config.token.isBlank()) { connection(); return }
        val root=page("会话","sessions") { if(vm.state.value.sessionId.isNotBlank()) showChat() else finish() }
        val controls=ui.column(16).apply { setPadding(16.dp,0,16.dp,8.dp) }
        val work=ui.button("选择工作空间") {
            val projects=vm.state.value.projects
            if(projects.isEmpty()) { connectionDetails(); return@button }
            NativeDialogBuilder().setTitle("工作空间").setSingleChoiceItems(projects.map { it.text("name") }.toTypedArray(),projects.indexOfFirst { it.text("id")==workspace }) { dialog,i ->
                workspace=projects[i].text("id"); sessionQuery=""; dialog.dismiss(); showSessions()
            }.show()
        }; controls.addView(work)
        val search=EditText(this).apply { hint="搜索会话"; contentDescription="搜索会话"; isSingleLine=true; setText(sessionQuery); background=ui.shape(); setPadding(14.dp,10.dp,14.dp,10.dp); minHeight=48.dp }
        controls.addView(search,LinearLayout.LayoutParams(-1,-2).apply { topMargin=8.dp })
        val actions=LinearLayout(this)
        actions.addView(ui.button("新建对话",true) { select(workspace,null) },LinearLayout.LayoutParams(0,-2,1f))
        actions.addView(ui.button("设置") { showSettings() },LinearLayout.LayoutParams(-2,-2))
        controls.addView(actions); root.addView(controls)
        val notice=ui.text("正在读取…",14f,muted=true).apply { setPadding(20.dp,8.dp,20.dp,8.dp) }; root.addView(notice)
        val rows=object:ArrayAdapter<String>(this,android.R.layout.simple_list_item_1,mutableListOf()) {
            override fun getView(position:Int,convertView:View?,parent:ViewGroup):View = (super.getView(position,convertView,parent) as TextView).apply {
                textSize=17f; setTextColor(color(R.color.native_ink)); minHeight=64.dp; setPadding(20.dp,16.dp,20.dp,16.dp); isSingleLine=false
            }
        }
        val list=ListView(this).apply { adapter=rows; divider=null }; root.addView(list,LinearLayout.LayoutParams(-1,0,1f))
        val more=ui.button("加载更多") { vm.loadSessions(workspace,true,sessionQuery) }; root.addView(more)
        var shown=emptyList<JsonObject>(); var debounce:Job?=null; var requested=""
        fun request() { if(workspace.isNotBlank()) { requested=workspace; vm.loadSessions(workspace,query=sessionQuery) } }
        search.doAfterTextChanged { sessionQuery=it.toString(); debounce?.cancel(); vm.cancelSessionSearch(); debounce=lifecycleScope.launch { delay(250); request() } }
        list.setOnItemClickListener { _,_,index,_ -> shown.getOrNull(index)?.let { select(workspace,it.text("id")) } }
        pageClose={ debounce?.cancel(); vm.cancelSessionSearch() }
        pageJob=lifecycleScope.launch { vm.state.collect { s ->
            if(workspace.isBlank()) workspace=s.projectId.ifBlank { s.projects.firstOrNull()?.text("id").orEmpty() }
            work.text=s.projects.firstOrNull { it.text("id")==workspace }?.text("name")?.plus(" ▾") ?: "选择工作空间"
            actions.getChildAt(0).isEnabled=workspace.isNotBlank() && !s.loading
            if(workspace.isNotBlank() && requested!=workspace) request()
            if(s.sessionSearchProject==workspace && s.sessionQuery==runCatching { SessionSearchPolicy.normalize(sessionQuery) }.getOrNull()) {
                shown=s.sessions; val display=shown.map { it.text("name").ifBlank { "未命名对话 · ${it.text("id").take(8)}" }+(if(it.text("id")==s.sessionId) "  · 当前" else "") }
                if((0 until rows.count).map { rows.getItem(it) }!=display) { rows.clear(); rows.addAll(display); rows.notifyDataSetChanged() }
                notice.text=if(s.sessionSearchLoading) "正在搜索…" else if(s.sessionSearchPartial) "部分结果未完整扫描 · ${s.sessionSearchNotice}\n${s.sessionSearchReasons.joinToString("；")}" else if(shown.isEmpty()) "还没有会话，点击新建对话" else "${shown.size} 个会话"
                more.visibility=if(s.sessionCursor!=null) View.VISIBLE else View.GONE; more.isEnabled=!s.sessionSearchLoading
            } else notice.text=if(s.loading) "正在读取工作空间…" else if(s.projects.isEmpty()) "无法读取工作空间 · 返回设置检查连接" else "正在读取会话…"
        } }
        if(vm.state.value.projects.isEmpty()) vm.loadProjects()
    }
    private fun select(project:String,id:String?) {
        if(project.isBlank()) return
        hideKeyboard(); submittedSelection=true
        val previous=vm.state.value.sessionId
        lifecycleScope.launch {
            vm.selectSession(project,id).join(); submittedSelection=false
            val s=vm.state.value
            if(s.issue!=null) toast(s.issue.message)
            else if(s.projectId==project && s.sessionId.isNotBlank() && (if(id==null) s.sessionId!=previous else s.sessionId==id)) {
                if(page=="sessions") showChat()
            } else NativeDialogBuilder().setTitle("无法打开会话").setMessage(s.status).setPositiveButton("知道了",null).show()
        }
    }
    private fun showSettings() {
        if(page in setOf("chat","sessions")) settingsOrigin=page
        val content=scrollPage("设置","settings") { if(settingsOrigin=="sessions" || vm.state.value.sessionId.isBlank()) showSessions() else showChat() }
        content.addView(ui.row("连接",vm.api.config.host) { connection() }); content.addView(ui.divider())
        content.addView(ui.row("软件更新","当前版本 ${BuildConfig.VERSION_NAME}") { appUpdates() }); content.addView(ui.divider())
        content.addView(ui.row("服务端管理","管理员令牌与服务器更新") { serverSettings() }); content.addView(ui.divider())
        content.addView(ui.row("连接详情","网络、协议与能力诊断") { connectionDetails() })
        content.label("Pi Pocket · 你的移动工作台\n手机离开不会终止服务器上的任务。")
    }
    private fun connectionDetails() {
        val content=scrollPage("连接详情","diagnostics") { showSettings() }
        val state=content.label("").apply { setTextIsSelectable(true) }
        content.action("重新连接并同步") { if(vm.state.value.conversation.exited) vm.reopenSession() else vm.refreshHistory() }
        content.action("检测已保存的连接") { vm.testConnection() }
        content.action("修改连接设置") { connection() }
        pageJob=lifecycleScope.launch { vm.state.collect { s -> state.text=buildList {
            add(if(s.connected) "实时连接正常" else "实时连接未就绪")
            if(s.diagnostic.isNotBlank()) add(s.diagnostic)
            add("服务器 ${vm.updates.serverVersion.ifBlank { "未知" }} · Pi ${vm.updates.piVersion.ifBlank { "未知" }}")
            add(if(s.extensionUi.supported) "支持扩展交互" else "服务器未提供扩展交互，文字聊天不受影响")
            ModelMetadata.imageBlockReason(s.selectedModel,s.modelChanging)?.let(::add)
            s.historyNotice.takeIf(String::isNotBlank)?.let(::add)
        }.distinct().joinToString("\n\n") } }
    }
    private fun models() {
        val content=scrollPage("模型与思考深度","models") { showChat() }
        val list=ui.column(0); content.addView(list)
        content.action("刷新可用模型") { vm.refreshMetadata() }
        var signature=""
        pageJob=lifecycleScope.launch { vm.state.collect { s ->
            val key=s.modelOptions.toString()+s.model+s.thinkingLevel+s.thinkingLevels+s.modelChanging
            if(key==signature) return@collect; signature=key; list.removeAllViews()
            if(!s.connected) list.label("连接会话后可选择模型。")
            else if(s.modelOptions.isEmpty()) list.label("暂无可用模型。请在主机 Pi 登录提供商后刷新。")
            s.modelOptions.forEach { model ->
                list.addView(ui.row((if(s.selectedModel?.key==model.key) "✓ " else "")+model.name.ifBlank { model.id },model.provider+" · "+if(model.supportsImages) "支持图片" else "文字") {
                    if(!vm.setModel(model)) toast("模型未切换，请先处理当前任务或附件")
                })
                list.addView(ui.button("查看 ${model.name.ifBlank { model.id }} 能力") { NativeDialogBuilder().setTitle("模型能力").setMessage(model.summary()).setPositiveButton("关闭",null).show() })
            }
            list.label("思考深度")
            s.thinkingLevels.forEach { level -> list.addView(ui.row((if(level==s.thinkingLevel) "✓ " else "")+ModelMetadata.thinkingNames.getValue(level)) { vm.setThinkingLevel(level) }) }
            if(s.thinkingLevels.isEmpty()) list.label("当前没有服务器确认的思考档位。")
        } }
        vm.refreshMetadata()
    }
    private fun outboxDetails() {
        val entry=vm.state.value.outbox?:return
        if(entry.status==OutboxStatus.SENDING) { toast("正在等待接收确认；不会重复发送。"); return }
        val content=scrollPage("核对这条指令","receipt") { showChat() }
        content.label(if(entry.status==OutboxStatus.UNCERTAIN) "连接中断，无法确认这条指令是否已执行。请先查看同步后的记录，不要直接重发。" else "这条消息未被接收，原文已保留。")
        content.label(entry.text).setTextIsSelectable(true)
        if(entry.reason.isNotBlank()) content.label(entry.reason)
        content.action("同步并查看会话记录") { vm.refreshHistory(); showChat() }
        if(entry.status==OutboxStatus.UNCERTAIN) content.action("已找到这条指令，不再发送") {
            if(vm.resolveAsAlreadyReceived()) showChat()
        }
        content.action(if(entry.status==OutboxStatus.UNCERTAIN) "确认未收到，恢复草稿" else "恢复为可编辑草稿") {
            NativeDialogBuilder().setTitle("恢复草稿？").setMessage("仅在确认这条指令没有执行时恢复。恢复不会自动发送。")
                .setPositiveButton("确认恢复") { _,_-> if(vm.restoreAfterReview()) showChat() }.setNegativeButton("取消",null).show()
        }
    }
    private fun sessionActions() {
        val s=vm.state.value
        val labels=arrayOf("重命名对话","模型与思考深度","会话用量","任务队列","整理上下文","同步记录","加载更早记录","扩展与工具详情","设置")
        NativeDialogBuilder().setTitle("对话").setItems(labels) { _,index -> when(index) {
            0->{ val input=EditText(this).apply { setText(s.sessionName); hint="对话名称" }
                NativeDialogBuilder().setTitle("重命名对话").setView(input).setPositiveButton("保存") { _,_->vm.rpc("set_session_name",buildJsonObject { put("name",input.text.toString()) }) }.setNegativeButton("取消",null).show() }
            1->models(); 2->usageStats(); 3->NativeDialogBuilder().setTitle("任务队列").setMessage("立即补充 ${s.conversation.queueSteering} 条 · 完成后执行 ${s.conversation.queueFollowUp} 条")
                .setPositiveButton("清空队列") { _,_->vm.rpc("clear_queue") }.setNegativeButton("关闭",null).show()
            4->NativeDialogBuilder().setTitle("整理上下文？").setMessage("Pi 将压缩当前上下文，原始历史仍可查阅。")
                .setPositiveButton("整理") { _,_->vm.rpc("compact") }.setNegativeButton("取消",null).show()
            5->{vm.refreshHistory()}; 6->{vm.olderHistory(); if(s.historyCursor==null) toast(s.historyNotice.ifBlank { "没有更多记录" })}; 7->extensionDetails(); 8->showSettings()
        } }.show()
    }
    private fun usageStats() {
        val content=scrollPage("会话用量","usage") { showChat() }; val summary=content.label("").apply { setTextIsSelectable(true) }
        content.action("刷新用量") { vm.refreshStats() }
        pageJob=lifecycleScope.launch { vm.state.collect { summary.text=(it.usage?.summary()?:"暂无用量；未知不等于零。")+"\n\n"+it.usageNotice } }; vm.refreshStats()
    }
    private fun commands() {
        val root=page("命令","commands") { showChat() }; val content=ui.column(16)
        val search=EditText(this).apply { hint="搜索命令"; contentDescription="搜索命令"; isSingleLine=true; minHeight=48.dp }; content.addView(search); root.addView(content)
        val list=ListView(this); root.addView(list,LinearLayout.LayoutParams(-1,0,1f)); var visible=emptyList<DiscoveredCommand>()
        fun refresh() { val query=search.text.toString(); visible=vm.state.value.commands.filter { it.name.contains(query,true)||it.description.contains(query,true) }
            list.adapter=ArrayAdapter(this,android.R.layout.simple_list_item_1,visible.map { "/${it.name}\n${it.description}" }) }
        search.doAfterTextChanged { refresh() }; list.setOnItemClickListener { _,_,i,_ -> commandConfirmation(visible[i]) }
        pageJob=lifecycleScope.launch { vm.state.collect { refresh() } }; vm.refreshCommands()
    }
    private fun commandConfirmation(command:DiscoveredCommand) {
        val content=column(); content.label(command.description)
        val args=EditText(this).apply { hint="可选参数"; contentDescription="命令参数"; minHeight=48.dp }; content.addView(args)
        val dialog=NativeDialogBuilder().setTitle("执行 /${command.name}").setView(content).setPositiveButton("执行",null).setNegativeButton("取消",null).create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if(vm.executeCommand(command.name,args.text.toString())) { dialog.dismiss(); showChat() }
            else toast("命令未执行：请等待任务空闲，并处理草稿、附件或待核对指令。")
        } }; dialog.show()
    }
    private fun appUpdates() {
        val root=page("软件更新","updates") { showSettings() }
        val screen=UpdateScreen(this,vm.updates,lifecycleScope) { connection() }; updateScreen=screen; pageClose={screen.close()}
        root.addView(screen.view,LinearLayout.LayoutParams(-1,0,1f)); screen.onResume()
    }
    private fun serverSettings() {
        val content=scrollPage("服务端管理","server-settings") { showSettings() }
        content.label("独立管理员令牌仅用于服务器更新，不影响普通对话。")
        val group=ui.field("管理员令牌",vm.api.config.adminToken,secret=true,hint="粘贴 admin token"); content.addView(group)
        val field=group.getChildAt(1) as EditText; val result=content.label("")
        content.addView(ui.button("保存管理员令牌") { try { vm.save(vm.api.config.copy(adminToken=field.text.toString())) { outcome -> result.text=when(outcome) { SaveConnectionResult.Saved->"已保存"; is SaveConnectionResult.Blocked->outcome.issue.message; is SaveConnectionResult.Failed->outcome.message } } } catch(e:Exception) { result.text=ConnectionErrors.describe(e) } })
        content.action("服务器更新") { serverUpdates() }
    }
    private fun serverUpdates() {
        val root=page("服务器更新","server-updates") { serverSettings() }
        val screen=ServerUpdateScreen(this,vm.api,lifecycleScope); pageClose={screen.close()}
        root.addView(screen.view,LinearLayout.LayoutParams(-1,0,1f)); screen.onResume()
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


}
