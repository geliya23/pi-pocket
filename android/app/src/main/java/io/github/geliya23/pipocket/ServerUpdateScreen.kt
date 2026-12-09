package io.github.geliya23.pipocket

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Dedicated administrator update page. All update decisions remain authoritative on the server. */
class ServerUpdateScreen(
    private val activity: AppCompatActivity,
    private val api: PocketApi,
    private val scope: CoroutineScope
) {
    private fun color(id: Int) = androidx.core.content.ContextCompat.getColor(activity, id)
    private val ink = color(R.color.native_ink)
    private val muted = color(R.color.native_ink_secondary)
    private val accent = color(R.color.native_glow)
    private val backgroundColor = color(R.color.native_canvas)
    private fun dp(n: Int) = (n * activity.resources.displayMetrics.density).toInt()
    private fun label(size: Float, color: Int = ink, bold: Boolean = false) = TextView(activity).apply {
        textSize = size; setTextColor(color); typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.DEFAULT
        setLineSpacing(dp(3).toFloat(), 1f)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    private fun LinearLayout.gap(n: Int) { addView(View(activity), LinearLayout.LayoutParams(1, dp(n))) }
    private fun panel() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    private val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(24), dp(24), dp(32)) }
    private val phase = label(13f, muted, true)
    private val version = label(24f, bold = true)
    private val current = label(14f, muted)
    private val message = label(15f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true; indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8))
    }
    private val primary = Button(activity).apply {
        isAllCaps = false; textSize = 16f; minHeight = dp(52)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        backgroundTintList = null
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), GradientDrawable().apply { setColor(color(R.color.native_well)); cornerRadius = dp(28).toFloat() })
            addState(intArrayOf(), GradientDrawable().apply { setColor(accent); cornerRadius = dp(28).toFloat() })
        }
        setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(muted, color(R.color.native_on_glow))))
        setOnClickListener { act() }
    }
    private val cancel = label(14f, ink).apply {
        text = "取消等待更新"; gravity = android.view.Gravity.CENTER; minHeight = dp(48); isClickable = true; isFocusable = true
        setOnClickListener {
            if (!requestBusy && serverState == "waitingForIdle" && !closed) {
                dialog?.dismiss()
                dialog = AlertDialog.Builder(activity).setTitle("取消等待更新？")
                    .setMessage("仅取消本次等待，不会中止已有任务，也不会关闭服务。")
                    .setNegativeButton("继续等待", null).setPositiveButton("取消更新") { _, _ -> mutate("cancel") }.show()
            }
        }
    }
    private val notes = label(15f).apply { setTextIsSelectable(true) }
    private val notesPanel = panel().apply { addView(label(18f, bold = true).apply { text = "发布说明" }); gap(12); addView(notes) }
    val view: View = ScrollView(activity).apply { isFillViewport = true; setBackgroundColor(backgroundColor); addView(content) }
    private var serverState = "loading"
    private var target: String? = null
    private var available: String? = null
    private var compatible = false
    private var reportLoaded = false
    private var requestBusy = false
    private var pollingBusy = false
    private var closed = false
    private var connectionError = false
    private var currentVersion = "—"
    private var operationText: String? = null
    private var poll: Job? = null
    private var dialog: AlertDialog? = null

    init {
        content.addView(label(14f, muted).apply { text = "独立管理员权限 · 不会升级 Pi 本身" }); content.gap(24)
        content.addView(panel().apply {
            addView(phase); gap(8); addView(version); gap(6); addView(current); gap(14); addView(message)
            gap(20); addView(progress); gap(16); addView(primary); addView(cancel)
        })
        content.gap(20); content.addView(notesPanel); content.gap(20)
        content.addView(label(13f, muted).apply { text = "服务端验证签名、来源、兼容性与文件完整性。确认应用后先等待当前任务完全结束，再重启服务；健康检查失败时自动回滚。关闭页面不会停止服务端更新。管理员令牌请在连接设置中配置。" })
        render(); onResume()
    }
    private fun validVersion(value: String): String? = value.takeIf { it.length in 5..64 && runCatching { Versions.compare(it, "0.0.0"); true }.getOrDefault(false) }
    private suspend fun refresh(includeReport: Boolean = false) {
        if (pollingBusy) return
        pollingBusy = true
        try {
            val status = api.rest("/api/v1/updates/status", null, true)
            if (closed) return
            val before = serverState
            consume(status)
            if (includeReport || !reportLoaded || before != serverState) {
                val report = api.rest("/api/v1/updates/server", null, true)
                if (closed) return
                currentVersion = validVersion(report.text("currentVersion")) ?: "—"
                available = validVersion(report.text("availableVersion"))
                compatible = report.flag("compatible")
                var releaseNotes = report.text("notes").take(12000)
                // Never render the configured credentials even if a compromised endpoint echoes them.
                listOf(api.config.token, api.config.adminToken).filter { it.isNotBlank() }.forEach { releaseNotes = releaseNotes.replace(it, "[已隐藏]") }
                notes.text = releaseNotes.ifBlank { "此版本未提供发布说明。" }
                reportLoaded = true
            }
            connectionError = false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { connectionError = true }
        finally { pollingBusy = false; if (!closed) render() }
    }
    private fun consume(value: JsonObject) {
        serverState = value.text("state").takeIf { it in setOf("idle", "checking", "available", "downloading", "downloaded", "waitingForIdle", "applying", "healthy", "rolledBack", "failed", "cancelled") } ?: "unknown"
        target = validVersion(value.text("targetVersion"))
        // Deliberately ignore raw state.message: platform diagnostics are not safe UI copy.
    }
    private fun act() {
        if (closed || requestBusy) return
        if (connectionError || !reportLoaded || serverState in setOf("loading", "unknown")) {
            scope.launch(Dispatchers.Main.immediate) { refresh(true) }; return
        }
        when (serverState) {
            "available" -> if (compatible && available != null) mutate("download", available) else mutate("check")
            "downloaded" -> {
                val expected = target ?: return
                dialog?.dismiss()
                dialog = AlertDialog.Builder(activity).setTitle("更新服务端至 $expected？")
                    .setMessage("将等待当前任务完全结束，再重启服务。期间新任务会被暂缓；健康检查失败会自动回滚到原版本。此操作不会升级 Pi 本身。")
                    .setNegativeButton("暂不更新", null)
                    .setPositiveButton("确认更新") { _, _ ->
                        // A newer poll may have invalidated the version while confirmation was open.
                        if (!closed && !requestBusy && serverState == "downloaded" && target == expected) mutate("apply", expected)
                    }.show()
            }
            "idle", "healthy", "rolledBack", "failed", "cancelled" -> mutate("check")
        }
    }
    private fun mutate(path: String, expectedVersion: String? = null) {
        if (requestBusy || closed) return
        requestBusy = true
        operationText = when (path) { "check" -> "正在检查签名正式版…"; "download" -> "服务端正在下载并校验…"; "apply" -> "正在提交已确认的应用请求…"; else -> "正在取消等待…" }
        render()
        // Scope belongs to the host, not polling. Closing the page stops UI only; never
        // automatically retry an ambiguous POST (especially apply) after a lost response.
        scope.launch(Dispatchers.Main.immediate) {
            try {
                val body = buildJsonObject { expectedVersion?.let { put("version", it) }; if (path == "apply") put("confirm", true) }
                val result = api.rest("/api/v1/updates/$path", body, true)
                if (!closed) { consume(result); connectionError = false; refresh(true) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { connectionError = true }
            finally { requestBusy = false; operationText = null; if (!closed) render() }
        }
    }
    private fun render() {
        phase.text = when {
            connectionError -> "需要刷新状态"
            requestBusy -> "正在处理"
            else -> when (serverState) {
                "idle" -> "服务端已就绪"; "checking" -> "检查正式版"; "available" -> "有可用更新"
                "downloading" -> "下载更新"; "downloaded" -> "可以应用"; "waitingForIdle" -> "等待任务结束"
                "applying" -> "正在更新服务"; "healthy" -> "更新成功"; "rolledBack" -> "已安全回滚"
                "failed" -> "更新未完成"; "cancelled" -> "已取消"; "loading" -> "读取状态"; else -> "状态不可识别"
            }
        }
        version.text = (target ?: available)?.let { "服务端 $it" } ?: "Pi Pocket 服务端"
        current.text = "当前版本 $currentVersion"
        val copy = when {
            connectionError -> "暂时无法确认服务端状态。请检查网络与独立管理员令牌后刷新；服务重启期间短暂断开属正常现象。不会自动重复提交更新。"
            requestBusy -> operationText.orEmpty()
            else -> when (serverState) {
                "idle" -> "检查 GitHub 上的签名稳定版本。"
                "checking" -> "服务端正在检查发布签名与兼容性。"
                "available" -> if (compatible) "新版本兼容，下载完成后可确认应用。" else "新版本不满足当前服务端或 Pi 的兼容要求。请先满足要求后重新检查。"
                "downloading" -> "服务端正在下载并校验文件。关闭此页面不会中止更新。"
                "downloaded" -> "更新已下载，继续后需明确确认。服务端仍会再次检查签名与完整性。"
                "waitingForIdle" -> "已确认更新，正在等待当前任务完全结束。不会强行中断任务；你仍可取消等待。"
                "applying" -> "服务正在重启并接受健康检查。此阶段不能取消；页面会自动重连读取结果。"
                "healthy" -> "新服务已通过健康检查。"
                "rolledBack" -> "更新后的健康检查未通过，已回滚到原版本。可检查新发布后重试。"
                "failed" -> "服务端未能完成更新，未显示内部诊断。请检查网络、兼容要求与存储后重新检查。"
                "cancelled" -> "本次更新已取消。"
                else -> "正在读取服务端更新状态；未确认状态前不会允许应用更新。"
            }
        }
        if (message.text.toString() != copy) message.text = copy
        val active = serverState in setOf("checking", "downloading", "waitingForIdle", "applying")
        progress.visibility = if (requestBusy || active || serverState == "loading") View.VISIBLE else View.GONE
        primary.text = when {
            connectionError || serverState in setOf("loading", "unknown") || !reportLoaded -> "刷新更新状态"
            requestBusy -> "正在处理…"
            serverState == "available" && compatible && available != null -> "下载更新"
            serverState == "downloaded" -> "确认应用更新"
            active -> "自动刷新中…"
            serverState in setOf("failed", "rolledBack") -> "重新检查更新"
            else -> "检查更新"
        }
        primary.isEnabled = !requestBusy && (connectionError || !active) && (serverState != "downloaded" || target != null)
        cancel.visibility = if (serverState == "waitingForIdle" && !connectionError) View.VISIBLE else View.GONE
        cancel.isEnabled = !requestBusy
        notesPanel.visibility = if (available != null || target != null) View.VISIBLE else View.GONE
    }
    fun onResume() {
        if (closed) return
        if (poll?.isActive == true) return
        poll = scope.launch(Dispatchers.Main.immediate) {
            refresh(true)
            while (isActive && !closed) {
                delay(if (connectionError || requestBusy || serverState in setOf("checking", "downloading", "waitingForIdle", "applying")) 2000 else 10000)
                refresh()
            }
        }
    }
    fun close() { closed = true; poll?.cancel(); poll = null; dialog?.dismiss(); dialog = null }
}
