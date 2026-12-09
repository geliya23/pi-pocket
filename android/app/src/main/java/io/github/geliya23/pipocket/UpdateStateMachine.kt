package io.github.geliya23.pipocket

/** No Android types: the update journey and its action guards are JVM-testable. */
enum class UpdatePhase {
    IDLE, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, VERIFYING, READY,
    PERMISSION_REQUIRED, INSTALLING, AWAITING_CONFIRMATION, INSTALLED,
    FAILED, RECOVERING, WAITING_CONNECTION
}
enum class UpdateAction { CHECK, DOWNLOAD, INSTALL, PERMISSION, CONTINUE_INSTALL, REFRESH, RECOVER, NONE }
enum class UpdateOperation { CHECK, DOWNLOAD, INSTALL, RECOVER }

data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val message: String = "检查 GitHub 上的签名正式版。",
    val available: String? = null,
    val releaseNotes: String = "",
    val publishedAt: String = "",
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val retry: UpdateAction = UpdateAction.CHECK,
    val lastInstallResult: String? = null
) {
    val progress: Int get() = if (totalBytes > 0) ((downloadedBytes.coerceIn(0, totalBytes) * 100) / totalBytes).toInt() else 0
    val checking: Boolean get() = phase == UpdatePhase.CHECKING || phase == UpdatePhase.RECOVERING
    val downloading: Boolean get() = phase == UpdatePhase.DOWNLOADING || phase == UpdatePhase.VERIFYING
    val ready: Boolean get() = phase == UpdatePhase.READY || phase == UpdatePhase.PERMISSION_REQUIRED
    val action: UpdateAction get() = when (phase) {
        UpdatePhase.IDLE, UpdatePhase.CURRENT, UpdatePhase.INSTALLED -> UpdateAction.CHECK
        UpdatePhase.AVAILABLE -> UpdateAction.DOWNLOAD
        UpdatePhase.READY -> UpdateAction.INSTALL
        UpdatePhase.PERMISSION_REQUIRED -> UpdateAction.PERMISSION
        UpdatePhase.AWAITING_CONFIRMATION -> UpdateAction.CONTINUE_INSTALL
        UpdatePhase.INSTALLING -> UpdateAction.REFRESH
        UpdatePhase.FAILED -> retry
        UpdatePhase.WAITING_CONNECTION -> UpdateAction.RECOVER
        else -> UpdateAction.NONE
    }
    val actionLabel: String get() = when (action) {
        UpdateAction.CHECK -> if (phase == UpdatePhase.FAILED) "重新检查" else "检查更新"
        UpdateAction.DOWNLOAD -> if (phase == UpdatePhase.FAILED) "重试下载" else "下载更新"
        UpdateAction.INSTALL, UpdateAction.CONTINUE_INSTALL -> if (phase == UpdatePhase.FAILED) "重试安装" else "继续安装"
        UpdateAction.PERMISSION -> "允许安装并继续"
        UpdateAction.REFRESH -> "刷新安装结果"
        UpdateAction.RECOVER -> "重新验证"
        UpdateAction.NONE -> when (phase) {
            UpdatePhase.CHECKING -> "正在检查…"
            UpdatePhase.DOWNLOADING -> "正在下载…"
            UpdatePhase.VERIFYING -> "正在校验…"
            UpdatePhase.RECOVERING -> "正在恢复…"
            else -> "请稍候…"
        }
    }
}

object UpdateTransitions {
    fun begin(state: UpdateState, operation: UpdateOperation): UpdateState? {
        val allowed = when (operation) {
            UpdateOperation.CHECK -> state.phase in setOf(UpdatePhase.IDLE, UpdatePhase.CURRENT, UpdatePhase.INSTALLED, UpdatePhase.AVAILABLE, UpdatePhase.FAILED, UpdatePhase.WAITING_CONNECTION)
            UpdateOperation.DOWNLOAD -> state.action == UpdateAction.DOWNLOAD
            UpdateOperation.INSTALL -> state.action in setOf(UpdateAction.INSTALL, UpdateAction.PERMISSION, UpdateAction.CONTINUE_INSTALL)
            UpdateOperation.RECOVER -> state.phase !in setOf(UpdatePhase.CHECKING, UpdatePhase.DOWNLOADING, UpdatePhase.VERIFYING, UpdatePhase.RECOVERING)
        }
        if (!allowed) return null
        return state.copy(phase = when (operation) {
            UpdateOperation.CHECK -> UpdatePhase.CHECKING
            UpdateOperation.DOWNLOAD -> UpdatePhase.DOWNLOADING
            UpdateOperation.INSTALL -> UpdatePhase.INSTALLING
            UpdateOperation.RECOVER -> UpdatePhase.RECOVERING
        })
    }

    fun failure(state: UpdateState, message: String, retry: UpdateAction): UpdateState {
        require(retry in setOf(UpdateAction.CHECK, UpdateAction.DOWNLOAD, UpdateAction.INSTALL, UpdateAction.RECOVER))
        return state.copy(phase = UpdatePhase.FAILED, message = message, retry = retry)
    }
}

/** Reserves synchronously, before launching a coroutine: rapid taps cannot queue work. */
internal class UpdateOperationGate {
    private var active: UpdateOperation? = null
    @Synchronized fun acquire(operation: UpdateOperation): Boolean {
        if (active != null) return false
        active = operation
        return true
    }
    @Synchronized fun release() { active = null }
    @Synchronized fun isActive(): Boolean = active != null
}
