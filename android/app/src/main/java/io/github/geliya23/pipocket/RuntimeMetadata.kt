package io.github.geliya23.pipocket

import kotlinx.serialization.json.*
import java.util.Locale

private fun JsonObject.safeString(key: String, max: Int): String? = (get(key) as? JsonPrimitive)
    ?.takeIf { it.isString && it.content.length <= max }?.content
private fun JsonObject.number(key: String): Double? = (get(key) as? JsonPrimitive)
    ?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }
private fun JsonObject.count(key: String): Long? = (get(key) as? JsonPrimitive)
    ?.takeIf { !it.isString }?.longOrNull?.takeIf { it >= 0 }

data class ModelPrices(val input: Double?, val output: Double?, val cacheRead: Double?, val cacheWrite: Double?)
data class ModelInfo(
    val id: String, val provider: String, val name: String, val reasoning: Boolean?,
    val input: Set<String>?, val contextWindow: Long?, val maxTokens: Long?, val prices: ModelPrices?
) {
    val key: String get() = "$provider\u0000$id"
    val supportsImages: Boolean get() = input?.contains("image") == true
    fun summary(): String = buildList {
        add("${name.ifBlank { id }} · ${provider.ifBlank { "提供商未知" }}")
        add("模型 ID：$id")
        add("输入：" + when { input == null -> "能力未知"; supportsImages -> "文字、图片"; else -> "仅文字" })
        add("思考：" + when (reasoning) { true -> "支持"; false -> "不支持"; null -> "未知" })
        add("上下文：${contextWindow?.toString() ?: "未知"} · 最大输出：${maxTokens?.toString() ?: "未知"}")
        prices?.let { add("美元/百万 tokens：输入 ${it.input ?: "未知"} · 输出 ${it.output ?: "未知"} · 缓存读 ${it.cacheRead ?: "未知"} · 写 ${it.cacheWrite ?: "未知"}") }
    }.joinToString("\n")
}

object ModelMetadata {
    val thinkingNames = linkedMapOf("off" to "关闭", "minimal" to "最少", "low" to "较低", "medium" to "适中", "high" to "较高", "xhigh" to "最高", "max" to "最大")
    fun parse(raw: JsonObject): ModelInfo? {
        val id = raw.safeString("id", 256)?.takeIf { it.isNotBlank() } ?: return null
        val input = (raw["input"] as? JsonArray)?.takeIf { values -> values.size in 1..8 && values.all {
            it is JsonPrimitive && it.isString && it.content in setOf("text", "image")
        } }?.map { (it as JsonPrimitive).content }?.toSet()
        val price = (raw["cost"] as? JsonObject)?.let { ModelPrices(it.number("input"), it.number("output"), it.number("cacheRead"), it.number("cacheWrite")) }
        return ModelInfo(id, raw.safeString("provider", 128).orEmpty(), raw.safeString("name", 512).orEmpty(),
            (raw["reasoning"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull,
            input, raw.count("contextWindow")?.takeIf { it > 0 }, raw.count("maxTokens")?.takeIf { it > 0 }, price)
    }
    fun models(data: JsonObject): List<ModelInfo> = data.array("models").take(500).mapNotNull { (it as? JsonObject)?.let(::parse) }.distinctBy { it.key }
    fun levels(data: JsonObject): List<String> = data.array("levels").take(16).mapNotNull {
        (it as? JsonPrimitive)?.takeIf { p -> p.isString && p.content in thinkingNames }?.content
    }.distinct()
    fun imageBlockReason(model: ModelInfo?, changing: Boolean = false): String? = when {
        changing -> "模型正在切换，图片尚未发送；请等待模型能力确认。"
        model?.input == null -> "当前模型的图片输入能力未知；请刷新或选择支持图片的模型。"
        !model.supportsImages -> "当前模型不支持图片输入；请更换支持图片的模型或移除附件。"
        else -> null
    }
}

data class TokenTotals(val input: Long?, val output: Long?, val cacheRead: Long?, val cacheWrite: Long?, val total: Long?)
data class ContextUsage(val tokens: Long?, val contextWindow: Long?, val percent: Double?)
data class SessionUsage(
    val userMessages: Long?, val assistantMessages: Long?, val toolCalls: Long?, val toolResults: Long?, val totalMessages: Long?,
    val tokens: TokenTotals?, val cost: Double?, val context: ContextUsage?
) {
    fun summary(): String = buildList {
        fun Long?.display() = this?.toString() ?: "未知"
        add("全会话累计（含工具、压缩与分支摘要）")
        add("消息 ${totalMessages.display()} · 用户 ${userMessages.display()} · 助手 ${assistantMessages.display()}")
        add("工具调用 ${toolCalls.display()} · 工具结果 ${toolResults.display()}")
        add("累计 tokens ${tokens?.total.display()} · 输入 ${tokens?.input.display()} · 输出 ${tokens?.output.display()}")
        add("缓存读取 ${tokens?.cacheRead.display()} · 缓存写入 ${tokens?.cacheWrite.display()}")
        add("累计费用（美元）：${cost?.let { String.format(Locale.ROOT, "%.6f", it) } ?: "未知"}")
        add("当前上下文估计：${context?.tokens.display()} / ${context?.contextWindow.display()}")
        add("上下文占用：${context?.percent?.let { String.format(Locale.ROOT, "%.1f%%", it) } ?: "未知（压缩后需等待新用量）"}")
    }.joinToString("\n")
}
object StatsMetadata {
    fun parse(data: JsonObject): SessionUsage = SessionUsage(
        data.count("userMessages"), data.count("assistantMessages"), data.count("toolCalls"), data.count("toolResults"), data.count("totalMessages"),
        (data["tokens"] as? JsonObject)?.let { TokenTotals(it.count("input"), it.count("output"), it.count("cacheRead"), it.count("cacheWrite"), it.count("total")) },
        data.number("cost"), (data["contextUsage"] as? JsonObject)?.let { ContextUsage(it.count("tokens"), it.count("contextWindow")?.takeIf { value -> value > 0 }, it.number("percent")) })
}

object SessionSearchPolicy {
    val partialNames = mapOf("nameScanLimit" to "部分会话名称超过扫描限制", "ioError" to "部分会话暂时无法读取", "changedDuringRead" to "部分会话正在变化", "oversizedRecord" to "部分会话记录超过安全大小", "incompleteRecord" to "部分会话记录尚未完整写入", "invalidRecord" to "部分会话记录无法安全读取")
    const val INDEX_LIMIT = "会话数量超过单次安全索引限制，请减少服务端保留会话"
    fun normalize(raw: String): String {
        fun bounded(value: String) = value.codePointCount(0, value.length) <= 128 && value.toByteArray(Charsets.UTF_8).size <= 512
        require(bounded(raw)) { "搜索最多 128 个字符、512 字节" }
        val normalized = raw.trim().lowercase(Locale.ROOT)
        require(bounded(normalized)) { "搜索最多 128 个字符、512 字节" }
        return normalized
    }
    fun partialReasons(data: JsonObject): List<String> = data.array("partialReasons").mapNotNull {
        (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.let(partialNames::get)
    }.distinct()
}

/** Metadata receipts are matched to their exact request and selection, never to command alone. */
data class RuntimeRequestIdentity(val id: String, val type: String, val epoch: Int, val generation: Int) {
    fun accepts(response: JsonObject, epoch: Int, generation: Int, modelBound: Boolean = true): Boolean =
        response.text("id") == id && response.text("command") == type && this.epoch == epoch &&
            (!modelBound || this.generation == generation) &&
            (response["success"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull != null
}

/** Immutable request identity; branch IDs and cursors are opaque, never parsed by Android. */
data class HistoryPageIdentity(val sessionId: String, val epoch: Int, val generation: Int, val branchId: String, val cursor: String) {
    fun matches(sessionId: String, epoch: Int, generation: Int, branchId: String, cursor: String) =
        this.sessionId == sessionId && this.epoch == epoch && this.generation == generation && this.branchId == branchId && this.cursor == cursor
    fun acceptsResponse(result: JsonObject): Boolean = result.safeString("branchId", 512)?.takeIf { it.isNotBlank() } == branchId
}
