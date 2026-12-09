package io.github.geliya23.pipocket

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import java.util.UUID

/** Small durable journal. It contains no raw platform messages or confirmation Intent payloads. */
internal object InstallResults {
    const val PREPARING = -200
    const val SUBMITTED = -201
    data class Record(val sessionId: Int, val token: String, val version: String, val versionCode: Long, val status: Int) {
        val active: Boolean get() = status == PREPARING || status == SUBMITTED || status == PackageInstaller.STATUS_PENDING_USER_ACTION
    }
    fun preferences(context: Context): SharedPreferences = context.getSharedPreferences("update-install-v2", Context.MODE_PRIVATE)
    fun read(context: Context): Record? {
        val p = preferences(context)
        if (!p.contains("session")) return null
        return Record(p.getInt("session", -1), p.getString("token", "").orEmpty(), p.getString("version", "").orEmpty(), p.getLong("versionCode", 0), p.getInt("status", PackageInstaller.STATUS_FAILURE))
    }
    private fun write(context: Context, record: Record) {
        check(preferences(context).edit().putInt("session", record.sessionId).putString("token", record.token)
            .putString("version", record.version).putLong("versionCode", record.versionCode)
            .putLong("recordedAt", System.currentTimeMillis()).putInt("status", record.status).commit()) { "Cannot persist install result" }
    }
    fun begin(context: Context, id: Int, version: String, versionCode: Long): Record = Record(id, UUID.randomUUID().toString(), version, versionCode, PREPARING).also { write(context, it) }
    fun submitted(context: Context, record: Record) = write(context, record.copy(status = SUBMITTED))
    fun clear(context: Context) { check(preferences(context).edit().clear().commit()) { "Cannot clear install journal" } }
    fun preparationFailed(context: Context) { read(context)?.let { write(context, it.copy(status = PackageInstaller.STATUS_FAILURE_ABORTED)) } }
    fun interrupted(context: Context, record: Record) = write(context, record.copy(status = PackageInstaller.STATUS_FAILURE_ABORTED))
    fun completeIfNeeded(context: Context, record: Record) { if (record.status != PackageInstaller.STATUS_SUCCESS) write(context, record.copy(status = PackageInstaller.STATUS_SUCCESS)) }

    /** Reject stale PendingIntents from older attempts, and only allow active -> result transitions. */
    @Synchronized fun accept(context: Context, intent: Intent): Record? {
        val record = read(context) ?: return null
        if (!record.active || intent.data?.toString() != "pipocket-update://install/${record.token}" ||
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != record.sessionId || !intent.hasExtra(PackageInstaller.EXTRA_STATUS)) return null
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status < 0 && status != PackageInstaller.STATUS_PENDING_USER_ACTION) return null
        return record.copy(status = status).also { write(context, it) }
    }
    fun message(status: Int): String = when (status) {
        PREPARING -> "正在准备系统安装会话…"
        SUBMITTED -> "已交给 Android 安装程序，正在等待系统结果。请完成系统确认后返回。"
        PackageInstaller.STATUS_PENDING_USER_ACTION -> "需要 Android 安装确认。若已关闭确认页面，点击继续安装可重新发起；不会重新下载。"
        PackageInstaller.STATUS_SUCCESS -> "上次更新已完成。"
        PackageInstaller.STATUS_FAILURE_ABORTED -> "安装已取消或中断。安装包已保留，可继续安装。"
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "安装被系统或设备策略阻止。请检查安装权限后重试。"
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "安装包与当前应用冲突，请重新检查更新。"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "此安装包与当前设备不兼容，请重新检查更新。"
        PackageInstaller.STATUS_FAILURE_INVALID -> "系统判定安装包无效，已拒绝安装。请重新检查更新。"
        PackageInstaller.STATUS_FAILURE_STORAGE -> "设备存储空间不足，请清理空间后重试安装。"
        PackageInstaller.STATUS_FAILURE_TIMEOUT -> "安装等待超时，可以重试安装。"
        else -> "安装未完成，安装包已保留，请重试或重新检查更新。"
    }
}

/** Non-exported manifest Activity; only our explicit, mutable PackageInstaller PendingIntent targets it. */
class InstallResultActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val result = try { InstallResults.accept(this, intent) } catch (_: Exception) { null }
        if (result == null) { finish(); return }
        if (result.status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmation = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else { @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) }
            // System confirmation remains mandatory. Never synthesize or auto-approve an install.
            if (confirmation != null && savedInstanceState == null) {
                try { startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (_: Exception) { showResult("无法打开系统确认页面。请返回更新页面，点击继续安装。") }
            } else if (confirmation == null) showResult("系统未提供确认页面。请返回更新页面，点击继续安装。")
        } else showResult(InstallResults.message(result.status))
        // EXTRA_STATUS_MESSAGE is intentionally ignored: it may contain paths or implementation data.
        finish()
    }
    private fun showResult(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
}
