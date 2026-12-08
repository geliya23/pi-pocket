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
        assertEquals(1, rows.size); assertEquals("hi\n【图片】", rows.single().text)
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

    @Test fun userStartAndEndReuseOneStableIdentity() {
        var state = EventReducer.reduce(Conversation(), event(1, """{"type":"message_start","message":{"role":"user","content":"hello"}}"""))
        state = EventReducer.reduce(state, event(2, """{"type":"message_end","message":{"role":"user","content":"hello"}}"""))
        assertEquals(1, state.rows.size)
        assertEquals("user-stream-1", state.rows.single().id)
        assertEquals("hello", state.rows.single().text)
    }

    @Test fun assistantBlocksAreRebuiltByContentIndexAndFinalReplaced() {
        var state = EventReducer.reduce(Conversation(), event(1, """{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
        state = EventReducer.reduce(state, event(2, """{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":1,"delta":"old"}}"""))
        state = EventReducer.reduce(state, event(3, """{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"Hi"}}"""))
        state = EventReducer.reduce(state, event(4, """{"type":"message_update","assistantMessageEvent":{"type":"text_end","contentIndex":1,"content":"final"}}"""))
        assertEquals(listOf(0, 1), state.rows.single().blocks.map { it.index })
        assertEquals("Hi\nfinal", state.rows.single().text)
        state = EventReducer.reduce(state, event(5, """{"type":"message_end","message":{"role":"assistant","content":[{"type":"text","text":"authoritative"}],"stopReason":"stop"}}"""))
        assertEquals("authoritative", state.rows.single().text)
        assertFalse(state.rows.single().running)
    }

    @Test fun toolLifecycleIsOneRowAndRetainsMetadataAndError() {
        var state = EventReducer.reduce(Conversation(), event(1, """{"type":"tool_execution_start","toolCallId":"abc","toolName":"bash","args":{"command":"pwd"}}"""))
        state = EventReducer.reduce(state, event(2, """{"type":"tool_execution_update","toolCallId":"abc","toolName":"bash","partialResult":{"content":[{"type":"text","text":"partial"}]}}"""))
        state = EventReducer.reduce(state, event(3, """{"type":"tool_execution_end","toolCallId":"abc","toolName":"bash","result":{"content":[{"type":"text","text":"failed"}]},"isError":true,"durationMs":42}"""))
        state = EventReducer.reduce(state, event(4, """{"type":"message_end","message":{"role":"toolResult","toolCallId":"abc","toolName":"bash","content":[{"type":"text","text":"failed"}],"isError":true}}"""))
        assertEquals(1, state.rows.size)
        val row = state.rows.single()
        assertEquals("tool-abc", row.id)
        assertEquals("failed", row.text)
        assertFalse(row.running); assertTrue(row.isError); assertEquals(42L, row.durationMs)
        assertEquals("pwd", row.args?.get("command")?.jsonPrimitive?.content)
    }

    @Test fun safeProviderErrorDoesNotLeakRawProviderMessage() {
        val event = event(1, """{"type":"message_end","message":{"role":"assistant","content":[],"stopReason":"error","errorMessage":"secret token sk-live-123 from provider"}}""")
        val row = EventReducer.reduce(Conversation(), event).rows.single()
        assertEquals("提供商暂时无法完成回复，请稍后重试。", row.text)
        assertEquals(row.text, row.errorMessage)
        assertFalse(row.text.contains("sk-live"))
    }

    @Test fun historyRetainsSanitizedEmptyContentError() {
        val rows = EventReducer.history(wireJson.parseToJsonElement("""[{"type":"message","id":"failure","message":{"role":"assistant","content":[],"stopReason":"error","errorMessage":"secret provider text"}}]""").jsonArray)
        assertEquals(1, rows.size)
        assertEquals("提供商暂时无法完成回复，请稍后重试。", rows.single().text)
        assertFalse(rows.single().text.contains("secret"))
    }

    @Test fun commandReceiptsDoNotInventOrLeaveStaleTaskFailures() {
        val uncertain = EventReducer.reduce(Conversation(), event(1, """{"type":"response","id":"cmd","command":"prompt","success":false,"uncertain":true}"""))
        assertNull("Uncertain receipt cannot claim that work was not executed", uncertain.status)
        val rejected = EventReducer.reduce(uncertain, event(2, """{"type":"response","command":"prompt","success":false}"""))
        val accepted = EventReducer.reduce(rejected, event(3, """{"type":"response","command":"prompt","success":true}"""))
        assertNull("Correlated command errors are owned by VM, not sticky task status", accepted.status)
        val compacting = Conversation(compacting = true, status = "正在整理上下文…")
        assertEquals(compacting.status, EventReducer.reduce(compacting, event(1, """{"type":"response","command":"get_state","success":true}""")).status)
    }

    @Test fun queueCompactionAndRetryExposeSafeStatus() {
        var state = EventReducer.reduce(Conversation(), parseObject("""{"type":"rpc","seq":1,"settled":false,"record":{"type":"queue_update","steering":[{}],"followUp":[{},{}]}}"""))
        assertTrue(state.busy); assertEquals(1, state.queueSteering); assertEquals(2, state.queueFollowUp)
        state = EventReducer.reduce(state, parseObject("""{"type":"compaction_start","seq":2,"reason":"threshold"}"""))
        assertTrue(state.compacting); assertEquals("正在整理上下文…", state.status)
        state = EventReducer.reduce(state, parseObject("""{"type":"auto_retry_start","seq":3,"attempt":1,"maxAttempts":3}"""))
        assertTrue(state.retrying); assertTrue(state.status!!.contains("重试"))
        state = EventReducer.reduce(state, parseObject("""{"type":"auto_retry_end","seq":4,"attempt":2,"success":false,"finalError":"raw provider secret"}"""))
        assertFalse(state.retrying); assertEquals("重试失败，请稍后再试。", state.status)
        val authoritative = EventReducer.reduce(state.copy(busy = true), parseObject("""{"type":"rpc","seq":5,"settled":true,"record":{"type":"queue_update","steering":[],"followUp":[]}}"""))
        assertFalse("Outer bridge settled must also apply on queue early return", authoritative.busy)
    }
}
