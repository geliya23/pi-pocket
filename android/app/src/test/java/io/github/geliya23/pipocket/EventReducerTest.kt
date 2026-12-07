package io.github.geliya23.pipocket

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*

class EventReducerTest {
    private fun event(seq: Long, record: String) = parseObject("""{"type":"rpc","sessionId":"s","seq":$seq,"record":$record}""")
    @Test fun reconstructsNativeDeltasAndFinalMessage() {
        var state = EventReducer.reduce(Conversation(), event(1, """{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
        state = EventReducer.reduce(state, event(2, """{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"Hello "}}"""))
        state = EventReducer.reduce(state, event(3, """{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"world"}}"""))
        assertEquals("Hello world", state.rows.single().text)
        state = EventReducer.reduce(state, event(4, """{"type":"message_end","message":{"role":"assistant","content":[{"type":"text","text":"Hello world"}]}}"""))
        assertEquals(1, state.rows.size); assertFalse(state.rows.single().running)
        assertEquals("Hello world", state.rows.single().text)
    }
    @Test fun helloDoesNotAdvanceReplayCursor() {
        val state = EventReducer.reduce(Conversation(seq = 10), parseObject("""{"type":"hello","seq":15}"""))
        assertEquals(10L, state.seq)
        assertEquals(11L, EventReducer.reduce(state, event(11, """{"type":"agent_start"}""")).seq)
    }
    @Test fun ignoresDuplicateEvents() {
        val original = Conversation(seq = 8, busy = true)
        assertEquals(original, EventReducer.reduce(original, event(8, """{"type":"agent_settled"}""")))
        assertEquals(original, EventReducer.reduce(original, event(7, """{"type":"agent_settled"}""")))
    }
    @Test fun acceptedAndAgentEndDoNotMeanSettled() {
        var state = EventReducer.reduce(Conversation(), event(1, """{"type":"agent_start"}"""))
        state = EventReducer.reduce(state, event(2, """{"type":"response","command":"prompt","success":true}"""))
        assertTrue(state.busy)
        state = EventReducer.reduce(state, event(3, """{"type":"agent_end"}"""))
        assertTrue(state.busy)
        assertFalse(EventReducer.reduce(state, event(4, """{"type":"agent_settled"}""")).busy)
    }
    @Test fun reconstructsToolsByCallId() {
        var state = EventReducer.reduce(Conversation(), event(1, """{"type":"tool_execution_start","toolCallId":"abc","toolName":"bash","args":{"command":"pwd"}}"""))
        assertTrue(state.rows.single().running)
        state = EventReducer.reduce(state, event(2, """{"type":"tool_execution_end","toolCallId":"abc","toolName":"bash","result":{"content":[{"type":"text","text":"/project"}]}}"""))
        assertEquals(1, state.rows.size); assertTrue(state.rows.single().tool)
        assertFalse(state.rows.single().running); assertEquals("/project", state.rows.single().text)
    }
    @Test fun capsRowCountAndText() {
        var state = Conversation()
        for (i in 1..300) state = EventReducer.reduce(state, event(i.toLong(), """{"type":"message_end","message":{"role":"assistant","content":[{"type":"text","text":"$i"}]}}"""))
        assertEquals(EventReducer.MAX_ROWS, state.rows.size)
        val huge = buildJsonObject { put("type", "rpc"); put("seq", 301); put("record", buildJsonObject { put("type", "message_end"); put("message", buildJsonObject { put("role", "assistant"); put("content", "x".repeat(100000)) }) }) }
        assertEquals(EventReducer.MAX_TEXT, EventReducer.reduce(state, huge).rows.last().text.length)
    }
    @Test fun historyAcceptsNativeWrappersAndIgnoresMetadata() {
        val rows = EventReducer.history(wireJson.parseToJsonElement("""[{"type":"session","id":"meta"},{"id":"one","type":"message","message":{"role":"user","content":[{"type":"text","text":"hi"},{"type":"image"}]}}]""").jsonArray)
        assertEquals(1, rows.size); assertEquals("hi\n[Image]", rows.single().text)
    }
    @Test fun handlesResyncAndExit() {
        val state = EventReducer.reduce(Conversation(), parseObject("""{"type":"resync_required","seq":40}"""))
        assertTrue(state.resync); assertEquals(40L, state.seq)
        assertTrue(EventReducer.reduce(state, parseObject("""{"type":"process_exited","seq":41,"code":1}""")).exited)
    }
    @Test fun bridgeSettledAuthorityOverridesNativeEventAndFinalResponse() {
        var state = EventReducer.reduce(Conversation(busy = true), parseObject("""{"type":"rpc","seq":1,"settled":false,"record":{"type":"agent_settled"}}"""))
        assertTrue("Queued work remains busy despite native settled", state.busy)
        state = EventReducer.reduce(state, parseObject("""{"type":"rpc","seq":2,"settled":true,"record":{"type":"response","command":"prompt","success":true}}"""))
        assertFalse("Final queued response can establish authoritative idle", state.busy)
        state = EventReducer.reduce(state, parseObject("""{"type":"rpc","seq":3,"settled":false,"record":{"type":"future_event"}}"""))
        assertTrue(state.busy)
        state = EventReducer.reduce(state, event(4, """{"type":"agent_settled"}"""))
        assertFalse("Older servers retain native settled fallback", state.busy)
    }
    @Test fun ignoresUnknownFutureFieldsAndTypes() {
        val state = EventReducer.reduce(Conversation(), parseObject("""{"type":"rpc","seq":1,"newField":{},"record":{"type":"future_event"}}"""))
        assertEquals(1L, state.seq); assertTrue(state.rows.isEmpty())
    }
}
