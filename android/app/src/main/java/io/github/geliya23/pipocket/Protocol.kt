package io.github.geliya23.pipocket

import kotlinx.serialization.json.*

val wireJson = Json { ignoreUnknownKeys = true; explicitNulls = false }
fun JsonObject.text(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
fun JsonObject.obj(key: String): JsonObject = get(key) as? JsonObject ?: buildJsonObject {}
fun JsonObject.array(key: String): JsonArray = get(key) as? JsonArray ?: JsonArray(emptyList())
fun JsonObject.long(key: String): Long = (get(key) as? JsonPrimitive)?.longOrNull ?: 0L
fun JsonObject.flag(key: String): Boolean = (get(key) as? JsonPrimitive)?.booleanOrNull ?: false
fun parseObject(raw: String): JsonObject = wireJson.parseToJsonElement(raw).jsonObject

/** One provider content block. Thinking blocks stay separate so a future UI can fold them. */
data class ContentBlock(
    val index: Int,
    val type: String,
    val text: String = "",
    val args: JsonObject? = null,
    val complete: Boolean = false,
    val collapsed: Boolean = type == "thinking",
    val image: MediaRef? = null,
    val mediaUnavailable: String? = null
)

/**
 * The first five constructor parameters are the original P1 API. New metadata is appended
 * with defaults so existing call sites and saved-state construction remain source compatible.
 */
data class ChatRow(
    val id: String,
    val role: String,
    val text: String,
    val tool: Boolean = false,
    val running: Boolean = false,
    val blocks: List<ContentBlock> = emptyList(),
    val args: JsonObject? = null,
    val result: JsonObject? = null,
    val isError: Boolean = false,
    val durationMs: Long? = null,
    val errorMessage: String? = null,
    val stopReason: String? = null
)

data class Conversation(
    val rows: List<ChatRow> = emptyList(),
    val seq: Long = 0,
    val busy: Boolean = false,
    val resync: Boolean = false,
    val exited: Boolean = false,
    val activeMessageId: String? = null,
    val activeMessageRole: String? = null,
    val status: String? = null,
    val queueSteering: Int = 0,
    val queueFollowUp: Int = 0,
    val compacting: Boolean = false,
    val retrying: Boolean = false
)

/** Pure event reconstruction for Pi 1.8 JSON/RPC records. */
object EventReducer {
    const val MAX_ROWS = 200
    const val MAX_TEXT = 32000

    const val MAX_BLOCKS = 128
    const val MAX_MEDIA_REFS = 64

    /** Apply again AFTER merging history pages. References only; bitmaps never enter state. */
    fun boundedRows(rows: List<ChatRow>): List<ChatRow> {
        var refs = 0
        return rows.takeLast(MAX_ROWS).asReversed().map { row ->
            var remainingText = MAX_TEXT
            val blocks = row.blocks.take(MAX_BLOCKS).map { block ->
                val text = block.text.take(remainingText); remainingText -= text.length
                val image = block.image?.takeIf { MediaProtocol.valid(it) && refs < MAX_MEDIA_REFS }
                if (image != null) refs++
                block.copy(text = text, image = image,
                    mediaUnavailable = if (block.type == "image" && image == null)
                        block.mediaUnavailable?.let(MediaProtocol::reason) ?: "unavailable" else block.mediaUnavailable)
            }
            // Entry points sanitize JSON once. Do not recopy every old tool result on each text delta.
            row.copy(text = row.text.takeLast(MAX_TEXT), blocks = blocks)
        }.asReversed()
    }

    /** Text used by the existing row renderer; thinking remains visibly marked and separate. */
    fun content(message: JsonObject): String = when (val c = message["content"]) {
        is JsonPrimitive -> c.contentOrNull.orEmpty()
        is JsonArray -> c.take(MAX_BLOCKS).mapNotNull { blockText(it as? JsonObject) }.joinToString("\n")
        else -> ""
    }.takeLast(MAX_TEXT)

    private fun blockText(part: JsonObject?): String? = part?.let {
        when (it.text("type")) {
            "text" -> it.text("text")
            "thinking" -> it.text("thinking").takeIf { text -> text.isNotBlank() }?.let { text -> "【思考】$text" }
            "image" -> "【图片】"
            // Tool calls are represented in ChatRow.blocks, not duplicated as tool result rows.
            "toolCall" -> "【${it.text("name").take(128)}】${MediaProtocol.sanitize(it["arguments"] as? JsonObject) ?: ""}"
            else -> null
        }
    }

    private fun blocks(message: JsonObject): List<ContentBlock> =
        (message["content"] as? JsonArray)?.take(MAX_BLOCKS)?.mapIndexedNotNull { index, element ->
            val part = element as? JsonObject ?: return@mapIndexedNotNull null
            val type = part.text("type")
            when (type) {
                "text" -> ContentBlock(index, type, part.text("text").takeLast(MAX_TEXT), complete = true)
                "thinking" -> ContentBlock(index, type, part.text("thinking").takeLast(MAX_TEXT), complete = true, collapsed = true)
                "toolCall" -> MediaProtocol.sanitize(part["arguments"] as? JsonObject).let { ContentBlock(index, type, it?.toString().orEmpty(), it, true) }
                "image" -> MediaProtocol.block(index, part)
                else -> null
            }
        } ?: emptyList()

    private val JsonElement.jsonObjectOrNull: JsonObject?
        get() = this as? JsonObject

    private fun safeStopReason(raw: String): String? = when (raw.trim().lowercase()) {
        "pending", "stop", "length", "tooluse", "error", "aborted", "deferred" -> raw.trim()
        else -> null
    }

    private fun messageId(message: JsonObject, role: String, fallback: String): String {
        val id = message.text("id")
        if (id.isNotBlank()) return "message-$id"
        val timestamp = message.text("timestamp")
        if (timestamp.isNotBlank()) return "message-$role-$timestamp"
        return fallback
    }

    private fun toolText(element: JsonElement?): String = when (element) {
        is JsonObject -> content(element)
        is JsonPrimitive -> element.contentOrNull.orEmpty()
        else -> ""
    }

    private fun toolRow(
        previous: ChatRow?,
        event: JsonObject,
        type: String,
        result: JsonObject? = null,
        isError: Boolean? = null,
        duration: Long? = null
    ): ChatRow {
        val args = MediaProtocol.sanitize(event["args"] as? JsonObject ?: previous?.args)
        val actualResult = result ?: event["partialResult"] as? JsonObject
        val text = toolText(actualResult).ifBlank { previous?.text.orEmpty() }
        return ChatRow(
            id = "tool-${event.text("toolCallId").ifBlank { previous?.id?.removePrefix("tool-").orEmpty() }}",
            role = event.text("toolName").ifBlank { previous?.role ?: "tool" },
            text = text,
            tool = true,
            running = type != "tool_execution_end",
            blocks = actualResult?.let(::blocks)?.takeIf { it.isNotEmpty() } ?: previous?.blocks.orEmpty(),
            args = args,
            result = MediaProtocol.sanitize(actualResult) ?: previous?.result,
            isError = isError ?: previous?.isError ?: false,
            durationMs = duration ?: previous?.durationMs
        )
    }

    fun history(items: JsonArray): List<ChatRow> = boundedRows(items.takeLast(MAX_ROWS).mapNotNull { item ->
        val e = item as? JsonObject ?: return@mapNotNull null
        val m = e["message"] as? JsonObject ?: if (e.containsKey("role")) e else return@mapNotNull null
        val role = m.text("role")
        // Persisted tool results already have a toolCallId; represent them exactly once.
        if (role == "toolResult") {
            val id = "tool-${m.text("toolCallId").ifBlank { e.text("id") }}"
            val result = MediaProtocol.sanitize(m)
            return@mapNotNull ChatRow(id, m.text("toolName").ifBlank { "tool" }, content(m), true, false,
                blocks = blocks(m), args = null, result = result, isError = m.flag("isError"))
        }
        val text = content(m)
        val safeError = RuntimeText.providerError(m.text("stopReason"), m.text("errorMessage"))
        if (text.isBlank() && safeError == null) null else ChatRow(
            id = messageId(m, role, e.text("id").ifBlank { "history-${item.hashCode()}" }),
            role = role,
            text = text.ifBlank { safeError.orEmpty() },
            blocks = blocks(m),
            stopReason = safeStopReason(m.text("stopReason")),
            errorMessage = safeError
        )
    })

    fun reduce(old: Conversation, event: JsonObject): Conversation {
        // hello advertises the server's head, not a replay cursor.
        if (event.text("type") == "hello") return old
        val seq = event.long("seq")
        if (seq > 0 && seq <= old.seq) return old
        val base = old.copy(seq = maxOf(old.seq, seq))
        // RPC wraps session records in {type: rpc, record: {...}}; JSON mode emits the
        // record directly. Normalize both shapes before reducing, while keeping outer seq/settled.
        val r = if (event.text("type") == "rpc") event.obj("record") else event
        val eventType = r.text("type")
        fun authoritative(state: Conversation): Conversation =
            (event["settled"] as? JsonPrimitive)?.booleanOrNull?.let { state.copy(busy = !it) } ?: state

        when (eventType) {
            "resync_required" -> return authoritative(base.copy(resync = true, status = "需要重新同步会话记录。"))
            "process_exited" -> return authoritative(base.copy(busy = false, exited = true, status = "Pi 进程已结束。"))
            "queue_update" -> {
                val steering = r.array("steering").size
                val followUp = r.array("followUp").size
                val status = if (steering + followUp == 0) null else "排队中：引导 $steering 条，后续 $followUp 条"
                return authoritative(base.copy(queueSteering = steering, queueFollowUp = followUp, status = status,
                    busy = base.busy || steering + followUp > 0))
            }
            "compaction_start" -> return authoritative(base.copy(compacting = true, busy = true, status = "正在整理上下文…"))
            "compaction_end" -> {
                val failed = !r.flag("aborted") && r["result"] == null && r.text("errorMessage").isNotBlank()
                return authoritative(base.copy(compacting = false, status = if (failed) "上下文整理失败，请稍后重试。" else null))
            }
            "auto_retry_start", "summarization_retry_scheduled", "summarization_retry_attempt_start" -> {
                val attempt = r.long("attempt")
                val maxAttempts = r.long("maxAttempts")
                return authoritative(base.copy(retrying = true, busy = true, status = RuntimeText.retry(attempt, maxAttempts)))
            }
            "auto_retry_end", "summarization_retry_finished" -> {
                val success = if (r.containsKey("success")) r.flag("success") else null
                return authoritative(base.copy(retrying = false, status = RuntimeText.retry(r.long("attempt"), r.long("maxAttempts"), success)))
            }
        }

        var rows = base.rows
        var busy = base.busy
        var activeId = base.activeMessageId
        var activeRole = base.activeMessageRole
        val status = base.status
        fun upsert(row: ChatRow) {
            val index = rows.indexOfFirst { it.id == row.id }
            rows = if (index < 0) rows + row else rows.toMutableList().also { it[index] = row }
        }
        fun remove(id: String) { rows = rows.filterNot { it.id == id } }

        when (eventType) {
            "agent_start", "turn_start" -> busy = true
            "agent_settled" -> busy = false
            "agent_end" -> if (r.flag("willRetry")) busy = true
            "message_start" -> {
                val m = r.obj("message")
                val role = m.text("role").ifBlank { "assistant" }
                // Tool results are correlated with their execution lifecycle and never become a second row.
                if (role != "toolResult") {
                    val id = messageId(m, role, "${role}-stream-${seq.takeIf { it > 0 } ?: rows.size}")
                    activeId = id; activeRole = role
                    upsert(ChatRow(id, role, content(m), blocks = blocks(m), running = role == "assistant"))
                }
            }
            "message_update" -> {
                val d = r.obj("assistantMessageEvent")
                val kind = d.text("type")
                val index = d.long("contentIndex").coerceIn(0, (MAX_BLOCKS - 1).toLong()).toInt()
                if (kind in setOf("text_start", "text_delta", "text_end", "thinking_start", "thinking_delta", "thinking_end", "toolcall_start", "toolcall_delta", "toolcall_end")) {
                    val id = activeId ?: "assistant-stream-${seq.takeIf { it > 0 } ?: rows.size}"
                    val previous = rows.firstOrNull { it.id == id } ?: ChatRow(id, "assistant", "", running = true)
                    val blockType = when {
                        kind.startsWith("thinking") -> "thinking"
                        kind.startsWith("toolcall") -> "toolCall"
                        else -> "text"
                    }
                    val existing = previous.blocks.firstOrNull { it.index == index }
                    val nextText = when (kind) {
                        "text_end", "thinking_end" -> d.text("content")
                        "text_delta", "thinking_delta", "toolcall_delta" -> (existing?.text.orEmpty() + d.text("delta")).takeLast(MAX_TEXT)
                        else -> existing?.text.orEmpty()
                    }
                    val toolCall = d["toolCall"] as? JsonObject
                    val nextArgs = MediaProtocol.sanitize(toolCall?.get("arguments") as? JsonObject ?: existing?.args)
                    val next = ContentBlock(index, blockType,
                        if (kind == "toolcall_end") nextArgs?.toString().orEmpty() else nextText,
                        nextArgs, complete = kind.endsWith("end"), collapsed = blockType == "thinking")
                    val newBlocks = (previous.blocks.filterNot { it.index == index } + next).sortedBy { it.index }.take(MAX_BLOCKS)
                    upsert(previous.copy(text = blocksText(newBlocks), blocks = newBlocks))
                }
            }
            "message_end" -> {
                val m = r.obj("message")
                val role = m.text("role").ifBlank { activeRole ?: "assistant" }
                if (role == "toolResult") {
                    val callId = m.text("toolCallId")
                    val existing = rows.firstOrNull { it.id == "tool-$callId" }
                    if (callId.isNotBlank()) {
                        val result = MediaProtocol.sanitize(m)
                        val previous = existing ?: ChatRow("tool-$callId", m.text("toolName").ifBlank { "tool" }, "", tool = true)
                        upsert(previous.copy(text = content(m).ifBlank { previous.text }, blocks = blocks(m), result = result,
                            isError = if (m.containsKey("isError")) m.flag("isError") else previous.isError, running = false))
                    }
                } else {
                    val id = activeId ?: messageId(m, role, "$role-stream-${seq.takeIf { it > 0 } ?: rows.size}")
                    val finalBlocks = blocks(m)
                    val rawReason = m.text("stopReason")
                    val safeError = RuntimeText.providerError(rawReason, m.text("errorMessage"))
                    val finalText = content(m).ifBlank { rows.firstOrNull { it.id == id }?.text.orEmpty() }.ifBlank { safeError.orEmpty() }
                    upsert(ChatRow(id, role, finalText, blocks = finalBlocks, running = false,
                        errorMessage = safeError, stopReason = safeStopReason(rawReason)))
                    activeId = null; activeRole = null
                }
            }
            "tool_execution_start", "tool_execution_update", "tool_execution_end" -> {
                val callId = r.text("toolCallId")
                if (callId.isNotBlank()) {
                    val id = "tool-$callId"
                    val previous = rows.firstOrNull { it.id == id }
                    val result = r["result"] as? JsonObject ?: r["partialResult"] as? JsonObject
                    val row = toolRow(previous, r, eventType, result,
                        if (r.containsKey("isError")) r.flag("isError") else null,
                        r.long("durationMs").takeIf { r.containsKey("durationMs") })
                    upsert(row)
                }
            }
            // Command receipts belong to the ViewModel's correlated outbox/status.
            // Do not overwrite task status: rejected != not executed when acceptance is uncertain,
            // and a generic error here would survive a later successful command indefinitely.
        }
        // Bridge authority includes queued work/compaction; native settled alone may precede queued work.
        (event["settled"] as? JsonPrimitive)?.booleanOrNull?.let { busy = !it }
        return base.copy(rows = boundedRows(rows), busy = busy, activeMessageId = activeId,
            activeMessageRole = activeRole, status = status)
    }

    private fun blocksText(blocks: List<ContentBlock>): String = blocks.mapNotNull {
        when (it.type) {
            "thinking" -> it.text.takeIf(String::isNotBlank)?.let { text -> "【思考】$text" }
            "image" -> "【图片】"
            "toolCall" -> it.text.takeIf(String::isNotBlank)?.let { text -> "【工具】$text" }
            else -> it.text.takeIf(String::isNotBlank)
        }
    }.joinToString("\n").takeLast(MAX_TEXT)
}

object Versions {
    fun compare(a: String, b: String): Int {
        fun parts(s: String): List<Long> {
            require(Regex("^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$").matches(s)) { "Unsupported stable version" }
            return s.split('.').map { it.toLong() }
        }
        val x = parts(a); val y = parts(b)
        return x.zip(y).firstOrNull { it.first != it.second }?.let { it.first.compareTo(it.second) } ?: 0
    }
}
