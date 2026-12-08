package io.github.geliya23.pipocket

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Bundle
import android.widget.Toast

class InstallResultActivity : Activity() {
    private fun showResult(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun failureMessage(status: Int): String = when (status) {
        PackageInstaller.STATUS_FAILURE_ABORTED -> "安装已取消。"
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "安装被系统或设备策略阻止。"
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "安装包与当前应用不兼容，请先确认已有版本。"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "此安装包与当前设备不兼容。"
        PackageInstaller.STATUS_FAILURE_INVALID -> "安装包无效，已拒绝安装。"
        PackageInstaller.STATUS_FAILURE_STORAGE -> "设备存储空间不足，请清理空间后再试。"
        PackageInstaller.STATUS_FAILURE_TIMEOUT -> "安装等待超时，请稍后再试。"
        else -> "安装未完成，请稍后再试。"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmation = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            }
            if (confirmation != null) {
                try {
                    startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                    showResult("无法打开系统安装确认页面，请稍后从通知或系统设置继续。")
                }
            } else {
                showResult("系统未提供安装确认页面，请稍后再试。")
            }
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            showResult("Pi Pocket 已更新完成。")
        } else {
            // Do not surface EXTRA_STATUS_MESSAGE or the numeric status: installer
            // details can be device-specific and are not safe, stable UI copy.
            showResult(failureMessage(status))
        }
        finish()
    }
}
