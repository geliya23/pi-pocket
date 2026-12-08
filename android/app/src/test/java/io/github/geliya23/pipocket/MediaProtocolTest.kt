package io.github.geliya23.pipocket

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MediaProtocolTest {
    private val id = "7a4b4ae0-7d85-49b4-932c-20300883889a"
    private fun image(extra: String = "") = parseObject("""{"type":"image","mediaId":"$id","mimeType":"image/png","size":68$extra}""")
    private fun message(role: String = "assistant", part: JsonObject = image()) = buildJsonObject {
        put("role", role); put("toolCallId", "call"); put("toolName", "read")
        put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "before") }); add(part) })
    }
    @Test fun refsStrictlyValidateIdMimeAndDeclaredByteBudget() {
        assertNotNull(MediaProtocol.block(0, image()).image)
        assertTrue(MediaProtocol.valid(MediaRef(id, "image/webp", MediaProtocol.MAX_BYTES)))
        assertFalse(MediaProtocol.valid(MediaRef("7-4-4-4-2", "image/png", 68)))
        assertFalse(MediaProtocol.valid(MediaRef(id.uppercase(), "image/png", 68)))
        assertFalse(MediaProtocol.valid(MediaRef(id, "image/svg+xml", 68)))
        assertFalse(MediaProtocol.valid(MediaRef(id, "image/png", 0)))
        assertFalse(MediaProtocol.valid(MediaRef(id, "image/png", MediaProtocol.MAX_BYTES + 1)))
    }
    @Test fun inlineBytesAndUnknownReasonsNeverEnterRetainedDtosOrDiagnosticProjection() {
        val inline = image(",\"data\":\"PRIVATE_INLINE_BYTES\"")
        val block = MediaProtocol.block(0, inline)
        assertNull(block.image); assertEquals("invalid_image", block.mediaUnavailable)
        val projection = MediaProtocol.sanitize(buildJsonObject { put("nested", buildJsonArray { add(inline) }) }).toString()
        assertFalse(projection.contains("PRIVATE_INLINE_BYTES")); assertFalse(projection.contains("\"data\""))
        val unknown = MediaProtocol.block(0, image(",\"mediaUnavailable\":\"untrusted diagnostic\""))
        assertEquals("unavailable", unknown.mediaUnavailable)
        assertFalse(unknown.toString().contains("untrusted"))
        assertEquals("expired", MediaProtocol.block(0, image(",\"mediaUnavailable\":\"expired\"")).mediaUnavailable)
    }
    @Test fun ordinaryAndHistoryMessagesPreserveImageOrderingAndSafeText() {
        val m = message()
        val row = EventReducer.reduce(Conversation(), buildJsonObject { put("type", "message_end"); put("message", m) }).rows.single()
        assertEquals(listOf("text", "image"), row.blocks.map { it.type })
        assertEquals(id, row.blocks[1].image?.mediaId)
        assertEquals("before\n【图片】", row.text)
        val history = EventReducer.history(buildJsonArray { add(buildJsonObject { put("type", "message"); put("message", m) }) })
        assertEquals(row.blocks, history.single().blocks)
    }
    @Test fun toolPartialFinalAndHistoryAllKeepOneRowWithImageBlocks() {
        var state = EventReducer.reduce(Conversation(), buildJsonObject {
            put("type", "tool_execution_update"); put("toolCallId", "call"); put("toolName", "read"); put("partialResult", message())
        })
        assertNotNull(state.rows.single().blocks.last().image)
        state = EventReducer.reduce(state, buildJsonObject { put("type", "message_end"); put("message", message("toolResult")) })
        assertEquals(1, state.rows.size); assertFalse(state.rows.single().running)
        assertNotNull(state.rows.single().blocks.last().image)
        assertNotNull(EventReducer.history(buildJsonArray { add(message("toolResult")) }).single().blocks.last().image)
        // A replay boundary can begin at the final tool message without a preceding execution event.
        assertTrue(EventReducer.reduce(Conversation(), buildJsonObject { put("type", "message_end"); put("message", message("toolResult")) }).rows.single().tool)
    }
    @Test fun inlineToolImagesAreDroppedFromTextBlocksAndRawResult() {
        val unsafe = message("toolResult", image(",\"data\":\"PRIVATE_INLINE_BYTES\""))
        val row = EventReducer.history(buildJsonArray { add(unsafe) }).single()
        assertFalse(row.toString().contains("PRIVATE_INLINE_BYTES"))
        assertNull(row.blocks.last().image)
        assertEquals("invalid_image", row.blocks.last().mediaUnavailable)
    }
    @Test fun crossPageBudgetBoundsRowsBlocksTextAndMediaRefs() {
        val ref = MediaRef(id, "image/png", 68)
        val rows = List(300) { n -> ChatRow("$n", "assistant", "x".repeat(40000), blocks = listOf(ContentBlock(0, "image", image = ref))) }
        val bounded = EventReducer.boundedRows(rows)
        assertEquals(200, bounded.size)
        assertEquals(64, bounded.sumOf { row -> row.blocks.count { it.image != null } })
        assertTrue(bounded.all { it.text.length <= EventReducer.MAX_TEXT })
        assertNotNull(bounded.last().blocks.single().image)
        assertNull(bounded.first().blocks.single().image)
        val many = EventReducer.boundedRows(listOf(ChatRow("many", "assistant", "", blocks = List(300) { ContentBlock(it, "text", "x".repeat(1000)) }))).single()
        assertEquals(EventReducer.MAX_BLOCKS, many.blocks.size)
        assertEquals(EventReducer.MAX_TEXT, many.blocks.sumOf { it.text.length })
    }
    @Test fun bridgeIncompleteAdvancesCursorWithoutResyncOrInventedRows() {
        val old = Conversation(seq = 5, busy = true)
        val next = EventReducer.reduce(old, parseObject("""{"type":"rpc","seq":6,"record":{"type":"bridge_incomplete"}}"""))
        assertEquals(6L, next.seq); assertTrue(next.busy); assertFalse(next.resync); assertTrue(next.rows.isEmpty())
    }
    @Test fun dimensionAndSignatureAdmissionIsBoundedBeforeBitmapAllocation() {
        assertEquals(1, MediaImagePolicy.sampleSize(2048, 1024))
        assertEquals(4, MediaImagePolicy.sampleSize(8000, 4000))
        listOf(0 to 2, 2 to -1, Int.MAX_VALUE to Int.MAX_VALUE, 8000 to 8000).forEach { (w, h) ->
            try { MediaImagePolicy.sampleSize(w, h); fail("dimensions must be refused") } catch (_: IllegalArgumentException) { }
        }
        assertEquals("image/png", MediaImagePolicy.signature(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)))
        assertNull(MediaImagePolicy.signature("<svg/>".toByteArray()))
    }
}
