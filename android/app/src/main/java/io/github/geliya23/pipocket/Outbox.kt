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
    val reason: String = ""
) {
    fun uncertain(reason: String): OutboxEntry =
        if (status == OutboxStatus.SENDING) copy(status = OutboxStatus.UNCERTAIN, reason = reason) else this

    fun resolve(responseId: String, success: Boolean?, disposition: String = "", uncertain: Boolean = false): OutboxEntry =
        if (responseId != id || success == null) this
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
        reason = reason
    )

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
            OutboxEntry(value.id, value.type, value.text, value.attachmentIds, value.attachmentSizes, status, value.reason.take(240))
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
    val reason: String = ""
)

data class PersistedSession(
    val projectId: String = "",
    val sessionId: String = "",
    val draftText: String = "",
    val draftType: String = "prompt",
    val draftAttachments: List<PendingImage> = emptyList(),
    val outbox: PersistedOutbox? = null
)

data class LoadedSettings(val config: ConnectionConfig, val session: PersistedSession = PersistedSession())
