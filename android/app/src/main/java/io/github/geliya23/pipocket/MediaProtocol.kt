package io.github.geliya23.pipocket

import kotlinx.serialization.json.*
import java.util.UUID

/** Opaque authenticated media only. Never an arbitrary URL or inline payload. */
data class MediaRef(val mediaId: String, val mimeType: String, val size: Long)

object MediaProtocol {
    const val MAX_BYTES = 4L * 1024 * 1024
    val mimeTypes = setOf("image/jpeg", "image/png", "image/webp")
    private val reasons = setOf("invalid_image", "unsupported_mime", "image_too_large", "record_image_limit", "media_quota", "expired")
    fun reason(raw: String): String = raw.takeIf { it in reasons } ?: "unavailable"
    fun valid(ref: MediaRef): Boolean = ref.size in 1..MAX_BYTES && ref.mimeType in mimeTypes &&
        runCatching { UUID.fromString(ref.mediaId).toString() == ref.mediaId }.getOrDefault(false)

    fun block(index: Int, part: JsonObject): ContentBlock {
        val size = (part["size"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: 0L
        val ref = MediaRef(part.text("mediaId"), part.text("mimeType"), size)
        // Even an apparently valid ref with inline data is refused: no payload survives the DTO.
        val unavailable = when {
            part.containsKey("mediaUnavailable") -> reason(part.text("mediaUnavailable"))
            part.containsKey("data") -> "invalid_image"
            !valid(ref) -> "invalid_image"
            else -> null
        }
        return ContentBlock(index, "image", "【图片】", complete = true,
            image = ref.takeIf { unavailable == null }, mediaUnavailable = unavailable)
    }

    /** Bounded diagnostic/argument projection, stripping native image bytes at any nesting level. */
    fun sanitize(value: JsonObject?): JsonObject? {
        if (value == null) return null
        var nodes = 0
        var chars = EventReducer.MAX_TEXT
        fun visit(element: JsonElement, depth: Int): JsonElement {
            if (++nodes > 256 || depth > 16 || chars <= 0) return JsonPrimitive("[已省略]")
            return when (element) {
                is JsonObject -> {
                    if (element.text("type") == "image") {
                        val block = block(0, element)
                        buildJsonObject {
                            put("type", "image")
                            // ContentBlock is the sole owner of refs. Raw result/argument projections
                            // keep a placeholder rather than duplicating refs outside the global budget.
                            put("mediaUnavailable", block.mediaUnavailable ?: "unavailable")
                        }
                    } else buildJsonObject {
                        for ((key, child) in element.entries.take(128)) {
                            if (chars <= 0 || nodes >= 256) break
                            val safeKey = key.take(128); chars -= safeKey.length
                            put(safeKey, visit(child, depth + 1))
                        }
                    }
                }
                is JsonArray -> JsonArray(element.take(128).takeWhile { nodes < 256 && chars > 0 }.map { visit(it, depth + 1) })
                is JsonPrimitive -> if (element.isString) {
                    val text = element.content.take(chars.coerceAtLeast(0)); chars -= text.length; JsonPrimitive(text)
                } else if (element.content.length > 128) JsonPrimitive("[已省略]") else element
            }
        }
        return visit(value, 0) as? JsonObject
    }
}
