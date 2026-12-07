package io.github.geliya23.pipocket

import android.content.Intent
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let(vm::attach) }
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater); setContentView(binding.root)
        val initial = 12.dp
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(initial + bars.left, initial + bars.top, initial + bars.right, initial + bars.bottom); insets
        }
        binding.messages.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.messages.adapter = adapter
        binding.sendMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Prompt", "Steer", "Follow up"))
        binding.send.setOnClickListener {
            val type = listOf("prompt", "steer", "follow_up")[binding.sendMode.selectedItemPosition]
            if (vm.send(binding.prompt.text.toString(), type)) binding.prompt.text.clear()
        }
        binding.stop.setOnClickListener { vm.rpc("abort") }
        binding.attach.setOnClickListener { picker.launch("image/*") }
        binding.attachments.setOnClickListener { AlertDialog.Builder(this).setMessage("Remove pending images from next prompt?").setPositiveButton("Remove") { _, _ -> vm.clearAttachments() }.setNegativeButton("Keep", null).show() }
        binding.settings.setOnClickListener { settings() }
        binding.sessions.setOnClickListener { projects() }
        binding.models.setOnClickListener { models() }
        binding.history.setOnClickListener { vm.olderHistory() }
        binding.status.setOnClickListener { vm.reconnect() }
        binding.title.setOnClickListener { sessionActions() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.state.sample(50).collect { state ->
                    binding.status.text = state.status + if (state.conversation.busy) " • Working" else " • Idle"
                    binding.title.text = if (state.sessionId.isBlank()) "Pi Pocket" else "Pi Pocket · ${state.sessionId.take(10)}"
                    val manager = binding.messages.layoutManager as LinearLayoutManager
                    val atBottom = manager.findLastVisibleItemPosition() >= adapter.itemCount - 3
                    adapter.submitList(state.conversation.rows) { if (atBottom && adapter.itemCount > 0) binding.messages.scrollToPosition(adapter.itemCount - 1) }
                    binding.send.isEnabled = state.connected && !state.uploading
                    binding.stop.isEnabled = state.connected && state.conversation.busy
                    binding.attach.isEnabled = state.sessionId.isNotBlank() && !state.uploading
                    binding.history.isEnabled = state.historyCursor != null
                    binding.attachments.text = if (state.uploading) "Resizing / uploading image…" else if (state.attachments.isNotEmpty()) "${state.attachments.size} image(s) · ${(state.attachments.sumOf { it.size } + 1023) / 1024} / 4096 KiB · tap to remove" else ""
                }
            }
        }
        if (vm.api.config.token.isBlank()) settings()
    }
    override fun onStart() { super.onStart(); vm.foreground(true) }
    override fun onStop() { vm.foreground(false); super.onStop() }
    private val Int.dp get() = (this * resources.displayMetrics.density).toInt()
    private fun column(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20.dp, 8.dp, 20.dp, 8.dp) }
    private fun LinearLayout.label(text: String): TextView = TextView(context).also { it.text = text; it.setPadding(0, 12.dp, 0, 8.dp); addView(it) }
    private fun LinearLayout.action(title: String, block: () -> Unit): Button = Button(context).also { it.text = title; it.setOnClickListener { block() }; addView(it) }
    private fun LinearLayout.field(hint: String, value: String = "", secret: Boolean = false): EditText = EditText(context).also {
        it.hint = hint; it.setText(value); it.isSingleLine = true
        it.inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        if (secret) { it.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS; it.isSaveEnabled = false }
        addView(it)
    }
    private fun settings() {
        val content = column()
        content.label("Pi Pocket ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\nHTTPS host; HTTP only on explicit localhost. Credentials encrypted with Android Keystore. No background keepalive.")
        val host = content.field("https://host", vm.api.config.host)
        val token = content.field("Connection token", vm.api.config.token, true)
        val admin = content.field("Separate admin token (optional)", vm.api.config.adminToken, true)
        content.action("Android app update") { appUpdates() }
        content.action("Server OTA (admin)") { serverUpdates() }
        AlertDialog.Builder(this).setTitle("Connection & settings").setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Save") { _, _ -> vm.save(ConnectionConfig(host.text.toString().trim(), token.text.toString().trim(), admin.text.toString().trim())) }
            .setNegativeButton("Close", null).show()
    }
    private fun projects() {
        lifecycleScope.launch {
            vm.loadProjects().join()
            val projects = vm.state.value.projects
            if (projects.isEmpty()) { toast("No projects available. Check connection settings."); return@launch }
            AlertDialog.Builder(this@MainActivity).setTitle("Projects").setItems(projects.map { it.text("name") }.toTypedArray()) { _, index -> sessions(projects[index].text("id")) }.setNegativeButton("Cancel", null).show()
        }
    }
    private fun sessions(projectId: String, more: Boolean = false) {
        lifecycleScope.launch {
            vm.loadSessions(projectId, more).join()
            val state = vm.state.value
            val items = listOf("+ Create new session") + state.sessions.map { "${it.text("name").ifBlank { it.text("id").take(16) }} ${if (it.flag("active")) "(active)" else ""}\n${it.text("updatedAt")}" } + if (state.sessionCursor != null) listOf("Load more…") else emptyList()
            AlertDialog.Builder(this@MainActivity).setTitle("Sessions").setItems(items.toTypedArray()) { _, index ->
                when { index == 0 -> vm.selectSession(projectId)
                    index <= state.sessions.size -> vm.selectSession(projectId, state.sessions[index - 1].text("id"))
                    else -> sessions(projectId, true) }
            }.setNegativeButton("Back") { _, _ -> projects() }.show()
        }
    }
    private fun models() {
        val models = vm.state.value.models
        if (models.isEmpty()) { vm.rpc("get_available_models"); toast("Requesting models; tap Model again when connected"); return }
        AlertDialog.Builder(this).setTitle("Choose model · ${vm.state.value.model}").setItems(models.map { "${it.text("provider")} / ${it.text("id")}" }.toTypedArray()) { _, index ->
            val model = models[index]
            vm.rpc("set_model", buildJsonObject { put("provider", model.text("provider")); put("modelId", model.text("id")) })
            vm.rpc("get_state")
        }.setNegativeButton("Cancel", null).show()
    }
    private fun sessionActions() {
        if (vm.state.value.sessionId.isBlank()) return
        AlertDialog.Builder(this).setTitle("Session actions").setItems(arrayOf("Rename", "Thinking level", "Compact context", "Clear queued messages", "Reconnect / resync", "Session statistics", "Acknowledge uncertain commands")) { _, i ->
            when (i) {
                0 -> { val field = EditText(this); AlertDialog.Builder(this).setTitle("Session name").setView(field).setPositiveButton("Rename") { _, _ -> vm.rpc("set_session_name", buildJsonObject { put("name", field.text.toString()) }) }.setNegativeButton("Cancel", null).show() }
                1 -> { val levels = arrayOf("off", "minimal", "low", "medium", "high", "xhigh"); AlertDialog.Builder(this).setTitle("Thinking level").setItems(levels) { _, n -> vm.rpc("set_thinking_level", buildJsonObject { put("level", levels[n]) }) }.show() }
                2 -> AlertDialog.Builder(this).setMessage("Compact the current session context?").setPositiveButton("Compact") { _, _ -> vm.rpc("compact") }.setNegativeButton("Cancel", null).show()
                3 -> AlertDialog.Builder(this).setMessage("Clear queued steer/follow-up messages?").setPositiveButton("Clear") { _, _ -> vm.rpc("clear_queue") }.setNegativeButton("Cancel", null).show()
                4 -> vm.refreshHistory()
                5 -> { vm.rpc("get_session_stats"); toast("Statistics requested; see status after response") }
                6 -> AlertDialog.Builder(this).setMessage("First inspect resynced history to determine what ran. Clear ${vm.state.value.pendingCount} local uncertain markers? This never resends commands or cancels work.").setPositiveButton("Acknowledge") { _, _ -> vm.acknowledgeUncertain() }.setNegativeButton("Keep markers", null).show()
            }
        }.show()
    }
    private fun appUpdates() {
        val content = column()
        val label = content.label("")
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }; content.addView(progress)
        val check = content.action("Check signed stable release") { vm.updates.check() }
        val download = content.action("Download") { vm.updates.download() }
        val cancel = content.action("Cancel download") { vm.updates.cancelDownload() }
        val install = content.action("Install verified APK") {
            if (!packageManager.canRequestPackageInstalls()) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                toast("Allow this source, return, then tap Install again")
            } else AlertDialog.Builder(this).setTitle("Install Pi Pocket update?").setMessage("Android will ask you to confirm this signed update. Your settings are preserved.").setPositiveButton("Continue") { _, _ -> vm.updates.install(this) }.setNegativeButton("Cancel", null).show()
        }
        val dialog = AlertDialog.Builder(this).setTitle("Android updates • fixed GitHub repository").setView(content).setNegativeButton("Close", null).create()
        val job = lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { vm.updates.state.collect {
            label.text = it.message; progress.progress = it.progress
            progress.visibility = if (it.downloading) View.VISIBLE else View.GONE
            check.isEnabled = !it.checking && !it.downloading; download.isEnabled = it.available != null && !it.checking && !it.downloading && !it.ready
            cancel.isEnabled = it.downloading; install.isEnabled = it.ready
        } } }
        dialog.setOnDismissListener { job.cancel() }; dialog.show(); vm.updates.check(false)
    }
    private fun serverUpdates() {
        val content = column()
        val label = content.label("Admin token required. Applying waits for idle and can restart the server. Pi itself is not upgraded.")
        var available: String? = null
        fun request(path: String, body: JsonObject? = null) {
            lifecycleScope.launch {
                try {
                    val result = vm.api.rest("/api/v1/updates/$path", body, true)
                    if (path == "server") { available = result["availableVersion"]?.jsonPrimitive?.contentOrNull; label.text = "Current ${result.text("currentVersion")}\nAvailable ${available ?: "none"}\nCompatible ${result.flag("compatible")}\n${result.text("notes").take(4000)}" }
                    else label.text = "State: ${result.text("state")}\nTarget ${result.text("targetVersion")}\n${result.text("message")}\n${result.text("updatedAt")}"
                } catch (e: Exception) { label.text = e.message ?: "Admin operation failed" }
            }
        }
        content.action("Refresh release information") { request("server") }
        content.action("Refresh update status") { request("status") }
        content.action("Check server release") { request("check", buildJsonObject {}) }
        content.action("Download server release") { request("download", buildJsonObject { available?.let { put("version", it) } }) }
        content.action("Apply server release…") {
            val version = available
            if (version.isNullOrBlank()) toast("Refresh release information first")
            else AlertDialog.Builder(this).setTitle("Apply server $version?").setMessage("The service will restart after active work settles. Failed health checks roll back. Continue?").setPositiveButton("Apply") { _, _ -> request("apply", buildJsonObject { put("version", version); put("confirm", true) }) }.setNegativeButton("Cancel", null).show()
        }
        content.action("Cancel server update") { request("cancel", buildJsonObject {}) }
        AlertDialog.Builder(this).setTitle("Server update administration").setView(ScrollView(this).apply { addView(content) }).setNegativeButton("Close", null).show()
        request("status")
    }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
