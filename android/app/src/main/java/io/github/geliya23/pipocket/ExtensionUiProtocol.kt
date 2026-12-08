package io.github.geliya23.pipocket

import kotlinx.serialization.json.*

/** Bridge DTOs: only documented display fields survive parsing; never retain arbitrary metadata. */
data class ExtensionUiRequest(
    val id: String, val method: String, val title: String = "", val message: String = "",
    val options: List<String> = emptyList(), val placeholder: String = "", val prefill: String = "",
    val text: String = "", val key: String = "", val lines: List<String>? = null,
    val notifyType: String = "info", val expiresAt: Long = 0, val clear: Boolean = false
) {
    val dialog: Boolean get() = method in ExtensionUiProtocol.dialogs
    fun expired(now: Long) = dialog && expiresAt <= now
    // UTF-8 is bounded separately from character limits.
    fun byteSize(): Int = (id + method + title + message + options.joinToString("") + placeholder + prefill + text + key + lines.orEmpty().joinToString("")).toByteArray(Charsets.UTF_8).size + 256
}

data class DiscoveredCommand(val name: String, val description: String, val source: String)
enum class ExtensionUiDeliveryStatus { SENT, ACCEPTED, UNCERTAIN, REJECTED }
data class ExtensionUiDelivery(val transportId: String, val status: ExtensionUiDeliveryStatus)
data class ExtensionUiState(
    val supported: Boolean = false, val snapshotReady: Boolean = false,
    val pending: Map<String, ExtensionUiRequest> = emptyMap(),
    val deliveries: Map<String, ExtensionUiDelivery> = emptyMap(),
    val resolved: Map<String, String> = emptyMap(),
    val statuses: Map<String, String> = emptyMap(), val widgets: Map<String, List<String>> = emptyMap(),
    val titles: Map<String, String> = emptyMap(), val notifications: List<String> = emptyList(),
    val suggestion: String? = null,
    val notice: String = "扩展交互不可用：服务器尚未声明 extensionUi 能力，不能回复扩展对话框。"
) {
    fun active(now: Long): ExtensionUiRequest? = if (!supported || !snapshotReady) null else
        pending.values.firstOrNull { !it.expired(now) && it.id !in deliveries && it.id !in resolved }
}

object ExtensionUiProtocol {
    val dialogs = setOf("select", "confirm", "input", "editor")
    val oneWay = setOf("notify", "setStatus", "setWidget", "setTitle", "set_editor_text")
    const val MAX_PENDING = 32
    const val MAX_BYTES = 256 * 1024
    private fun JsonObject.string(key: String, limit: Int, required: Boolean = false): String? {
        val value = get(key)
        if (value == null || value == JsonNull) return if (required) null else ""
        val p = value as? JsonPrimitive ?: return null
        return p.content.takeIf { p.isString && it.length <= limit && (!required || it.isNotBlank()) }
    }
    private fun JsonObject.strings(key: String, count: Int, length: Int): List<String>? {
        val values = get(key) as? JsonArray ?: return null
        if (values.size > count) return null
        return values.map { val p = it as? JsonPrimitive ?: return null; if (!p.isString || p.content.length > length) return null; p.content }
    }
    fun parse(raw: JsonObject, now: Long = System.currentTimeMillis()): ExtensionUiRequest? {
        if (raw.text("type") != "extension_ui_request") return null
        val id = raw.string("id", 128, true) ?: return null
        val method = raw.string("method", 32, true) ?: return null
        if (method !in dialogs && method !in oneWay) return null
        val title = raw.string("title", 8192) ?: return null
        val message = raw.string("message", if (method == "notify") 4096 else 8192) ?: return null
        val expires = if (method in dialogs) {
            val p = raw["expiresAt"] as? JsonPrimitive ?: return null
            if (p.isString) return null
            (p.longOrNull ?: return null).takeIf { it > 0 && it <= now + 300_000 } ?: return null
        } else 0L
        val options = if (method == "select") raw.strings("options", 64, 512)?.takeIf { it.isNotEmpty() } ?: return null else emptyList()
        val placeholder = raw.string("placeholder", 8192) ?: return null
        val prefill = raw.string("prefill", 65536) ?: return null
        // Validate even unused official value/editor fields to avoid accepting oversized payloads.
        raw.string("value", 65536) ?: return null
        raw.string("editor", 65536) ?: return null
        val text = raw.string(if (method == "setStatus") "statusText" else "text", if (method == "setStatus") 8192 else 65536) ?: return null
        val key = when (method) {
            "setStatus" -> raw.string("statusKey", 128, true) ?: return null
            "setWidget" -> raw.string("widgetKey", 128, true) ?: return null
            else -> ""
        }
        val lines = if (method == "setWidget" && raw["widgetLines"] != null && raw["widgetLines"] != JsonNull)
            raw.strings("widgetLines", 100, 512) ?: return null else null
        val request = ExtensionUiRequest(id, method, title, message, options, placeholder, prefill, text, key, lines,
            raw.string("notifyType", 16)?.takeIf { it in setOf("info", "warning", "error") } ?: "info", expires,
            clear = method == "setStatus" && (raw["statusText"] == null || raw["statusText"] == JsonNull))
        return request.takeIf { it.byteSize() <= MAX_BYTES }
    }
    fun validResponse(request: ExtensionUiRequest, response: JsonObject): Boolean {
        if (!request.dialog || response.size != 1) return false
        if (response["cancelled"] == JsonPrimitive(true)) return true
        if (request.method == "confirm") return (response["confirmed"] as? JsonPrimitive)?.let { !it.isString && it.booleanOrNull != null } == true
        val p = response["value"] as? JsonPrimitive ?: return false
        return p.isString && p.content.length <= 65536 && (request.method != "select" || p.content in request.options)
    }
    fun commands(data: JsonObject): List<DiscoveredCommand> = data.array("commands").take(200).mapNotNull {
        val command = it as? JsonObject ?: return@mapNotNull null
        val name = command.string("name", 128, true) ?: return@mapNotNull null
        // A command name is one token, not a path, a URL, or executable text.
        if (!Regex("[A-Za-z0-9_][A-Za-z0-9_.:-]{0,127}").matches(name)) return@mapNotNull null
        val source = command.string("source", 16)?.takeIf { it in setOf("extension", "prompt", "skill") } ?: return@mapNotNull null
        val description = command.string("description", 8192) ?: return@mapNotNull null
        DiscoveredCommand(name, description, source)
    }.distinctBy { it.name }
}

/** Pure request-id reconciliation. Transport acknowledgements never mean the Pi callback completed. */
object ExtensionUiReducer {
    private fun <T> bounded(values: Map<String, T>, max: Int = 512): Map<String, T> = values.entries.toList().takeLast(max).associate { it.key to it.value }
    fun expire(old: ExtensionUiState, now: Long): ExtensionUiState {
        val expired = old.pending.values.filter { it.expired(now) }.map { it.id }
        if (expired.isEmpty()) return old
        return old.copy(pending = old.pending - expired.toSet(), resolved = bounded(old.resolved + expired.associateWith { "expired" }), notice = "扩展对话框已过期，未自动确认或重发回复。")
    }
    fun request(old: ExtensionUiState, request: ExtensionUiRequest, now: Long): ExtensionUiState {
        if (!old.supported || (!request.dialog && !old.snapshotReady) || request.id in old.resolved || request.id in old.deliveries || request.id in old.pending) return old
        if (request.dialog) {
            if (request.expired(now)) return old.copy(resolved = bounded(old.resolved + (request.id to "expired")))
            if (old.pending.size >= 32 || old.pending.values.sumOf { it.byteSize() } + request.byteSize() > ExtensionUiProtocol.MAX_BYTES)
                return old.copy(notice = "扩展交互超过客户端安全上限，已忽略；没有自动回复。")
            return old.copy(pending = old.pending + (request.id to request))
        }
        val base = old.copy(resolved = bounded(old.resolved + (request.id to "displayed")))
        return when (request.method) {
            "notify" -> base.copy(notifications = (base.notifications + if (request.notifyType == "error") "扩展报告错误；原始诊断已隐藏，请在服务器端检查。" else request.message).takeLast(32))
            "setStatus" -> base.copy(statuses = if (request.clear) base.statuses - request.key else bounded(base.statuses + (request.key to request.text), 32))
            "setWidget" -> base.copy(widgets = if (request.lines == null) base.widgets - request.key else bounded(base.widgets + (request.key to request.lines), 32))
            "setTitle" -> base.copy(titles = bounded(base.titles + ("extension" to request.title), 32))
            "set_editor_text" -> base.copy(suggestion = request.text)
            else -> base
        }
    }
    fun snapshot(old: ExtensionUiState, event: JsonObject, now: Long): ExtensionUiState {
        if (!old.supported) return old
        val raw = event["items"] as? JsonArray ?: return old.copy(snapshotReady = false, notice = "扩展待办快照不可用；等待重新同步，不能回复。")
        if (raw.size > 32 || event.toString().toByteArray(Charsets.UTF_8).size > 384 * 1024)
            return old.copy(snapshotReady = false, notice = "扩展待办快照超过安全上限；不能回复。")
        val items = raw.map { ExtensionUiProtocol.parse(it as? JsonObject ?: return old.copy(snapshotReady = false), now) ?: return old.copy(snapshotReady = false) }
        if (items.any { !it.dialog } || items.distinctBy { it.id }.size != items.size || items.sumOf { it.byteSize() } > ExtensionUiProtocol.MAX_BYTES)
            return old.copy(snapshotReady = false, notice = "扩展待办快照无效；不能回复。")
        val presentation = if (event.containsKey("presentation")) {
            val values = event["presentation"] as? JsonArray ?: return old.copy(snapshotReady = false)
            if (values.size > 65 || values.toString().toByteArray(Charsets.UTF_8).size > 64 * 1024) return old.copy(snapshotReady = false)
            values.map { item ->
                val request = parsePresentation(item as? JsonObject ?: return old.copy(snapshotReady = false), now)
                    ?: return old.copy(snapshotReady = false)
                request
            }
        } else null
        var terminal = old.resolved
        event.array("resolved").take(512).forEach { item ->
            val r = item as? JsonObject ?: return@forEach
            val id = r.text("requestId"); val status = r.text("status")
            if (id.isNotBlank() && id.length <= 128 && status in setOf("answered", "expired", "unavailable")) terminal = terminal + (id to status)
        }
        items.filter { it.expired(now) && it.id !in terminal }.forEach { terminal = terminal + (it.id to "expired") }
        val ids = items.map { it.id }.toSet()
        // Explicit server tombstones outrank the fallback for disappeared pending items.
        // In particular, a lost-ACK answer may still be pending locally when reconnect
        // reports answered; do not overwrite that authoritative outcome as unavailable.
        old.pending.keys.filter { it !in ids && it !in terminal }.forEach { terminal = terminal + (it to "unavailable") }
        // A bridge rejection is a proven non-acceptance, but only a fresh authoritative
        // pending snapshot may reopen it. Never unlock SENT/UNCERTAIN/ACCEPTED attempts.
        val retryableRejected = items.filter { !it.expired(now) && it.id !in terminal &&
            old.deliveries[it.id]?.status == ExtensionUiDeliveryStatus.REJECTED }.map { it.id }.toSet()
        var result = old.copy(snapshotReady = true, pending = emptyMap(), resolved = bounded(terminal),
            deliveries = old.deliveries - retryableRejected,
            notice = "扩展交互已同步；回复仅保证桥接接收，最终结果以会话事件为准。")
        items.forEach { result = request(result, it, now) }
        if (presentation != null) {
            result = result.copy(statuses = emptyMap(), widgets = emptyMap(), titles = emptyMap(),
                resolved = result.resolved - presentation.map { it.id }.toSet())
            presentation.forEach { result = request(result, it, now) }
        }
        return expire(result, now)
    }
    private fun parsePresentation(raw: JsonObject, now: Long): ExtensionUiRequest? =
        ExtensionUiProtocol.parse(raw, now)?.takeIf { it.method in setOf("setStatus", "setWidget", "setTitle") }
    fun resolved(old: ExtensionUiState, event: JsonObject): ExtensionUiState {
        val id = event.text("requestId"); val status = event.text("status")
        if (id.isBlank() || id.length > 128 || status !in setOf("answered", "expired", "unavailable")) return old
        return old.copy(pending = old.pending - id, resolved = bounded(old.resolved + (id to status)), notice = when (status) {
            "answered" -> "扩展请求已结束（answered）。这不代表扩展后续任务已完成。"
            "expired" -> "扩展对话框已过期，没有自动回复。"
            else -> "扩展请求已不可用，没有自动回复。"
        })
    }
}
