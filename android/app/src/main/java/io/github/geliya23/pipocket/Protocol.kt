package io.github.geliya23.pipocket

import kotlinx.serialization.json.*

val wireJson = Json { ignoreUnknownKeys = true; explicitNulls = false }
fun JsonObject.text(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
fun JsonObject.obj(key: String): JsonObject = get(key) as? JsonObject ?: buildJsonObject {}
fun JsonObject.array(key: String): JsonArray = get(key) as? JsonArray ?: JsonArray(emptyList())
fun JsonObject.long(key: String): Long = (get(key) as? JsonPrimitive)?.longOrNull ?: 0L
fun JsonObject.flag(key: String): Boolean = (get(key) as? JsonPrimitive)?.booleanOrNull ?: false
fun parseObject(raw: String): JsonObject = wireJson.parseToJsonElement(raw).jsonObject

data class ChatRow(val id: String, val role: String, val text: String, val tool: Boolean = false, val running: Boolean = false)
data class Conversation(val rows: List<ChatRow> = emptyList(), val seq: Long = 0, val busy: Boolean = false, val resync: Boolean = false, val exited: Boolean = false)

/** Pure reconstruction, bounded by row and per-row text limits; duplicate sequence numbers are ignored. */
object EventReducer {
    const val MAX_ROWS = 200
    const val MAX_TEXT = 32000
    private fun bounded(rows: List<ChatRow>) = rows.takeLast(MAX_ROWS).map { it.copy(text = it.text.takeLast(MAX_TEXT)) }
    fun content(message: JsonObject): String = when (val c = message["content"]) {
        is JsonPrimitive -> c.contentOrNull.orEmpty()
        is JsonArray -> c.mapNotNull { (it as? JsonObject)?.let { part -> when (part.text("type")) {
            "text" -> part.text("text")
            "thinking" -> "[Thinking] ${part.text("thinking")}"
            "image" -> "[Image]"
            "toolCall" -> "[${part.text("name")}] ${part["arguments"] ?: ""}"
            else -> null
        } } }.joinToString("\n")
        else -> ""
    }.takeLast(MAX_TEXT)
    fun history(items: JsonArray): List<ChatRow> = bounded(items.mapNotNull { item ->
        val e = item as? JsonObject ?: return@mapNotNull null
        val m = e["message"] as? JsonObject ?: if (e.containsKey("role")) e else return@mapNotNull null
        val role = m.text("role")
        val text = content(m)
        if (text.isBlank()) null else ChatRow(e.text("id").ifBlank { "history-${item.hashCode()}" }, role, text, role == "toolResult")
    })
    fun reduce(old: Conversation, event: JsonObject): Conversation {
        // hello advertises the server's current head, not a replay cursor. Advancing here
        // would silently discard every replayed record between our cursor and that head.
        if (event.text("type") == "hello") return old
        val seq = event.long("seq")
        if (seq > 0 && seq <= old.seq) return old
        val base = old.copy(seq = maxOf(old.seq, seq))
        when (event.text("type")) {
            "resync_required" -> return base.copy(resync = true)
            "process_exited" -> return base.copy(busy = false, exited = true)
            "hello" -> return base
        }
        if (event.text("type") != "rpc") return base
        val r = event.obj("record")
        var rows = base.rows
        var busy = base.busy
        fun upsert(row: ChatRow) { val i = rows.indexOfFirst { it.id == row.id }; rows = if (i < 0) rows + row else rows.toMutableList().also { it[i] = row } }
        when (r.text("type")) {
            "agent_start", "turn_start" -> busy = true
            "agent_settled" -> busy = false
            "message_start" -> {
                val m = r.obj("message")
                val role = m.text("role").ifBlank { "assistant" }
                if (role == "assistant") upsert(ChatRow("stream", role, "", running = true))
                else if (content(m).isNotBlank()) upsert(ChatRow("message-${seq}", role, content(m), role == "toolResult"))
            }
            "message_update" -> {
                val d = r.obj("assistantMessageEvent")
                val kind = d.text("type")
                if (kind == "text_delta" || kind == "thinking_delta") {
                    val previous = rows.lastOrNull { it.id == "stream" } ?: ChatRow("stream", "assistant", "", running = true)
                    upsert(previous.copy(text = (previous.text + (if (kind == "thinking_delta" && !previous.text.contains("[Thinking]")) "\n[Thinking] " else "") + d.text("delta")).takeLast(MAX_TEXT)))
                }
            }
            "message_end" -> {
                val m = r.obj("message")
                val text = content(m)
                val current = rows.lastOrNull { it.id == "stream" }
                rows = rows.filterNot { it.id == "stream" }
                if (text.isNotBlank() || current != null) rows = rows + ChatRow("message-${seq}", m.text("role").ifBlank { "assistant" }, text.ifBlank { current?.text.orEmpty() }, m.text("role") == "toolResult")
            }
            "tool_execution_start", "tool_execution_update", "tool_execution_end" -> {
                val id = "tool-${r.text("toolCallId")}"
                val previous = rows.lastOrNull { it.id == id }
                val result = r["result"] as? JsonObject ?: r["partialResult"] as? JsonObject
                val detail = result?.let(::content) ?: r["args"]?.toString().orEmpty()
                upsert(ChatRow(id, r.text("toolName").ifBlank { previous?.role ?: "tool" }, detail.ifBlank { previous?.text.orEmpty() }, true, r.text("type") != "tool_execution_end"))
            }
        }
        // Bridge authority includes queued work/compaction; native settled alone may precede
        // the final queued response. Older v1 servers omit this optional envelope field.
        (event["settled"] as? JsonPrimitive)?.booleanOrNull?.let { busy = !it }
        return base.copy(rows = bounded(rows), busy = busy)
    }
}

object Versions {
    fun compare(a: String, b: String): Int {
        fun parts(s: String): List<Long> { require(Regex("^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$").matches(s)) { "Unsupported stable version" }; return s.split('.').map { it.toLong() } }
        val x = parts(a); val y = parts(b)
        return x.zip(y).firstOrNull { it.first != it.second }?.let { it.first.compareTo(it.second) } ?: 0
    }
}
