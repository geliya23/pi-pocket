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
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.NumberFormat

/** Lightweight native content for the dedicated update page. The host owns navigation/insets. */
class UpdateScreen(
    private val activity: AppCompatActivity,
    private val manager: UpdateManager,
    scope: CoroutineScope,
    private val onConnectionRequired: () -> Unit = {}
) {
    private fun color(id: Int) = androidx.core.content.ContextCompat.getColor(activity, id)
    private val ink = color(R.color.native_ink)
    private val muted = color(R.color.native_ink_secondary)
    private val background = color(R.color.native_canvas)
    private val accent = color(R.color.native_glow)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    private fun text(size: Float, color: Int = ink, bold: Boolean = false) = TextView(activity).apply {
        textSize = size; setTextColor(color); typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.DEFAULT
        setLineSpacing(dp(3).toFloat(), 1f)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    private fun LinearLayout.addGap(height: Int) { addView(View(activity), LinearLayout.LayoutParams(1, dp(height))) }
    private fun panel() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    private val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(24), dp(24), dp(32)) }
    private val phaseText = text(13f, muted, true)
    private val versionText = text(24f, bold = true)
    private val messageText = text(15f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val bytesText = text(13f, muted)
    private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8))
        progressTintList = android.content.res.ColorStateList.valueOf(accent)
        indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
    }
    private val primary = Button(activity).apply {
        isAllCaps = false; textSize = 16f; typeface = Typeface.create("sans-serif", Typeface.BOLD)
        minHeight = dp(52)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        backgroundTintList = null
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), GradientDrawable().apply { setColor(color(R.color.native_well)); cornerRadius = dp(28).toFloat() })
            addState(intArrayOf(), GradientDrawable().apply { setColor(accent); cornerRadius = dp(28).toFloat() })
        }
        setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(muted, color(R.color.native_on_glow))))
        setOnClickListener {
            if (manager.state.value.phase == UpdatePhase.WAITING_CONNECTION) onConnectionRequired()
            else manager.primaryAction(activity)
        }
    }
    private val retryCheck = text(14f, ink).apply {
        text = "重新检查发布版本"; gravity = android.view.Gravity.CENTER; minHeight = dp(48)
        isClickable = true; isFocusable = true
        setOnClickListener { manager.check() }
    }
    private val resultText = text(14f, muted)
    private val notesDate = text(13f, muted)
    private val notesText = text(15f).apply { setTextIsSelectable(true) }
    private val notesPanel = panel().apply {
        addView(text(18f, bold = true).apply { text = "发布说明" })
        addGap(6); addView(notesDate); addGap(12); addView(notesText)
        addGap(12); addView(text(12f, muted).apply { text = "说明来自 GitHub Release，仅供阅读；安装信任以签名发布清单及安装包校验为准。" })
    }
    val view: View = ScrollView(activity).apply {
        isFillViewport = true; setBackgroundColor(this@UpdateScreen.background); clipToPadding = false
        addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    private var previousPhase: UpdatePhase? = null
    private val collection: Job

    init {
        content.addView(text(14f, muted).apply { text = "Pi Pocket · 当前版本 ${BuildConfig.VERSION_NAME}" })
        content.addGap(24)
        content.addView(panel().apply {
            addView(phaseText); addGap(8); addView(versionText); addGap(12); addView(messageText)
            addGap(20); addView(progress); addGap(8); addView(bytesText); addGap(16); addView(primary); addView(retryCheck)
        })
        content.addGap(14); content.addView(resultText)
        content.addGap(20); content.addView(notesPanel)
        content.addGap(20)
        content.addView(text(13f, muted).apply { text = "关闭此页面或前往系统设置不会停止下载。安装仍需你在 Android 系统界面确认。" })
        render(manager.state.value)
        collection = scope.launch(Dispatchers.Main.immediate) { manager.state.collect { render(it) } }
    }

    private fun render(state: UpdateState) {
        phaseText.text = when (state.phase) {
            UpdatePhase.IDLE -> "正式版更新"
            UpdatePhase.CHECKING -> "检查更新"
            UpdatePhase.CURRENT -> "已是最新版本"
            UpdatePhase.AVAILABLE -> "有可用更新"
            UpdatePhase.DOWNLOADING -> "下载更新"
            UpdatePhase.VERIFYING -> "安全校验"
            UpdatePhase.READY -> "可以安装"
            UpdatePhase.PERMISSION_REQUIRED -> "需要安装权限"
            UpdatePhase.INSTALLING -> "Android 正在处理"
            UpdatePhase.AWAITING_CONFIRMATION -> "等待系统确认"
            UpdatePhase.INSTALLED -> "更新完成"
            UpdatePhase.FAILED -> "需要重试"
            UpdatePhase.RECOVERING -> "恢复更新"
            UpdatePhase.WAITING_CONNECTION -> "需要连接服务端"
        }
        versionText.text = state.available?.let { "Pi Pocket $it" } ?: "Pi Pocket"
        if (messageText.text.toString() != state.message) messageText.text = state.message
        primary.text = if (state.phase == UpdatePhase.WAITING_CONNECTION) "前往连接设置" else state.actionLabel
        primary.isEnabled = state.action != UpdateAction.NONE
        retryCheck.visibility = if (state.phase == UpdatePhase.FAILED && state.retry != UpdateAction.CHECK) View.VISIBLE else View.GONE
        val showProgress = state.phase in setOf(UpdatePhase.CHECKING, UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING, UpdatePhase.RECOVERING, UpdatePhase.INSTALLING)
        progress.visibility = if (showProgress) View.VISIBLE else View.GONE
        val indeterminate = state.phase != UpdatePhase.DOWNLOADING
        if (progress.isIndeterminate != indeterminate) progress.isIndeterminate = indeterminate
        if (!indeterminate) progress.progress = state.progress
        progress.contentDescription = if (indeterminate) phaseText.text else "已下载 ${state.progress}%"
        bytesText.visibility = if (state.totalBytes > 0) View.VISIBLE else View.GONE
        val numbers = NumberFormat.getIntegerInstance()
        bytesText.text = if (state.totalBytes > 0) "${numbers.format(state.downloadedBytes)} / ${numbers.format(state.totalBytes)} 字节 · ${state.progress}%" else ""
        resultText.visibility = if (state.lastInstallResult == null) View.GONE else View.VISIBLE
        resultText.text = state.lastInstallResult?.let { "上次安装：$it" }.orEmpty()
        notesPanel.visibility = if (state.available == null) View.GONE else View.VISIBLE
        notesDate.visibility = if (state.publishedAt.isBlank()) View.GONE else View.VISIBLE
        notesDate.text = state.publishedAt.take(64)
        val notes = state.releaseNotes.ifBlank { "此版本未提供发布说明。" }
        if (notesText.text.toString() != notes) notesText.text = notes
        if (previousPhase != state.phase) { phaseText.contentDescription = phaseText.text; previousPhase = state.phase }
    }

    fun onResume() { manager.resume() }
    /** UI-only teardown. Manager/network work belongs to the ViewModel, not this page. */
    fun close() { collection.cancel() }
}
