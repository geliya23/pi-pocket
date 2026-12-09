package io.github.geliya23.pipocket

/** A command remains here until Pi explicitly accepts or rejects it. It is never replayed automatically. */
enum class OutboxStatus { SENDING, ACCEPTED, REJECTED, UNCERTAIN }

data class OutboxEntry(
    val id: String,
    val type: String,
    val text: String,
    val attachmentIds: List<String> = emptyList(),
    val attachmentSizes: List<Long> = emptyList(),
    val status: OutboxStatus = OutboxStatus.SENDING,
    val reason: String = "",
    /** Composer preference before this one-off delivery (e.g. prompt delivered as steer). */
    val draftType: String = "prompt"
) {
    fun uncertain(reason: String): OutboxEntry =
        if (status == OutboxStatus.SENDING) copy(status = OutboxStatus.UNCERTAIN, reason = reason) else this

    fun resolve(responseId: String, success: Boolean?, disposition: String = "", uncertain: Boolean = false): OutboxEntry =
        if (responseId != id || success == null || status == OutboxStatus.ACCEPTED) this
        else if (uncertain) copy(status = OutboxStatus.UNCERTAIN, reason = "服务器无法确认 Pi 是否接受；请同步历史后核对，未自动重发")
        else copy(status = if (success) OutboxStatus.ACCEPTED else OutboxStatus.REJECTED,
            reason = if (success) disposition else "服务器明确拒绝；草稿和附件已保留")

    fun persisted(): PersistedOutbox = PersistedOutbox(
        id = id,
        type = type,
        text = text,
        attachmentIds = attachmentIds,
        attachmentSizes = attachmentSizes,
        status = status.name,
        reason = reason,
        draftType = draftType
    )

    val unresolved: Boolean get() = status == OutboxStatus.SENDING || status == OutboxStatus.UNCERTAIN
    val canRestoreAfterReview: Boolean get() = status == OutboxStatus.UNCERTAIN || status == OutboxStatus.REJECTED

    /** A human confirmed receipt, not completion; this is terminal and can never become a draft. */
    fun resolveAsAlreadyReceived(): OutboxEntry =
        if (status == OutboxStatus.UNCERTAIN) copy(status = OutboxStatus.ACCEPTED, reason = "已人工核对：Pi 已收到；禁止恢复或重发") else this

    fun pendingImages(): List<PendingImage> = attachmentIds.mapIndexed { index, id ->
        PendingImage(id, attachmentSizes.getOrElse(index) { 0L })
    }

    companion object {
        fun from(value: PersistedOutbox): OutboxEntry? = runCatching {
            val status = OutboxStatus.valueOf(value.status)
            require(value.id.length in 1..128)
            require(value.type in setOf("prompt", "steer", "follow_up"))
            require(value.text.length <= 256 * 1024)
            require(value.attachmentIds.size == value.attachmentSizes.size)
            AttachmentBudget.validate(value.attachmentSizes)
            require(value.attachmentIds.all { it.length in 1..128 })
            require(value.draftType in SendPolicy.types)
            OutboxEntry(value.id, value.type, value.text, value.attachmentIds, value.attachmentSizes, status, value.reason.take(240), value.draftType)
        }.getOrNull()
    }
}

data class PersistedOutbox(
    val id: String,
    val type: String,
    val text: String,
    val attachmentIds: List<String> = emptyList(),
    val attachmentSizes: List<Long> = emptyList(),
    val status: String = OutboxStatus.UNCERTAIN.name,
    val reason: String = "",
    val draftType: String = "prompt"
)

data class PersistedSession(
    val projectId: String = "",
    val sessionId: String = "",
    val draftText: String = "",
    val draftType: String = "prompt",
    val draftAttachments: List<PendingImage> = emptyList(),
    val outbox: PersistedOutbox? = null
)

data class LoadedSettings(
    val config: ConnectionConfig,
    val session: PersistedSession = PersistedSession(),
    val drafts: List<PersistedSession> = emptyList()
)

/** Attachment IDs are server-owned. A draft (including its images) belongs to exactly one scope. */
data class DraftScope(val projectId: String, val sessionId: String)
class DraftStore(saved: List<PersistedSession> = emptyList()) {
    private val entries = linkedMapOf<DraftScope, PersistedSession>()
    init { saved.forEach(::put) }
    fun put(value: PersistedSession) { entries[DraftScope(value.projectId, value.sessionId)] = value }
    fun get(projectId: String, sessionId: String): PersistedSession =
        entries[DraftScope(projectId, sessionId)] ?: PersistedSession(projectId, sessionId)
    fun all(): List<PersistedSession> = entries.values.toList()
    fun clear() { entries.clear() }
    fun remove(projectId: String, sessionId: String) { entries.remove(DraftScope(projectId, sessionId)) }
    fun hasContent(): Boolean = entries.values.any {
        it.draftText.isNotBlank() || it.draftAttachments.isNotEmpty() ||
            it.outbox?.status in setOf(OutboxStatus.SENDING.name, OutboxStatus.UNCERTAIN.name, OutboxStatus.REJECTED.name)
    }
}

object SendPolicy {
    val types = setOf("prompt", "steer", "follow_up")
    fun effectiveType(requested: String, busy: Boolean): String? =
        if (requested !in types) null else if (requested == "prompt" && busy) "steer" else requested
    fun blocksSwitch(outbox: OutboxEntry?, pendingCount: Int, uploading: Boolean): Boolean =
        outbox?.unresolved == true || pendingCount > 0 || uploading
    fun blocksConnectionChange(configured: Boolean, sameConnection: Boolean, hasDrafts: Boolean, unresolved: Boolean): Boolean =
        configured && !sameConnection && (hasDrafts || unresolved)
}

enum class UiIssueCode { UNCONFIRMED_DELIVERY, PENDING_COMMANDS, UPLOAD_IN_PROGRESS, CONNECTION_HAS_DRAFTS, RESTORE_NOT_ALLOWED, SAVE_FAILED }
data class UiIssue(val code: UiIssueCode, val message: String)
sealed interface SaveConnectionResult {
    data object Saved : SaveConnectionResult
    data class Blocked(val issue: UiIssue) : SaveConnectionResult
    data class Failed(val message: String) : SaveConnectionResult
}

enum class ConnectionPresentation { NOT_CONFIGURED, DISCONNECTED, CONNECTING, CONNECTED }
enum class TaskPresentation { NO_SESSION, IDLE, RUNNING, EXITED }
enum class DeliveryPresentation { NONE, SENDING, UNCERTAIN, ACCEPTED, REJECTED }
data class UiPresentation(
    val connection: ConnectionPresentation,
    val task: TaskPresentation,
    val delivery: DeliveryPresentation,
    val canSendNow: Boolean,
    val canSendAfterCurrent: Boolean,
    val canSwitchSession: Boolean,
    val canResolveAsAlreadyReceived: Boolean,
    val canRestoreAfterReview: Boolean,
    val composerLocked: Boolean,
    val pendingCommands: Int,
    val issue: UiIssue?
)
