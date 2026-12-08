package io.github.geliya23.pipocket

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** Uses the exact helper called by PocketApi, without opening a real socket or Android runtime. */
class ExtensionUiTransportTest {
    private val transportId = "11111111-1111-4111-8111-111111111111"
    private val answer = buildJsonObject { put("confirmed", true) }

    private class StubSocket(var queued: Long = 0, val sendResult: Boolean = true, val sendError: Exception? = null) : WebSocket {
        var calls = 0
        var lastText: String? = null
        override fun request(): Request = Request.Builder().url("https://fixture.invalid/").build()
        override fun queueSize(): Long = queued
        override fun send(text: String): Boolean {
            calls++
            lastText = text
            sendError?.let { throw it }
            return sendResult
        }
        override fun send(bytes: ByteString): Boolean = error("Unexpected binary send")
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() = Unit
    }
    private fun failure(block: () -> Unit): Exception {
        try { block() } catch (error: Exception) { return error }
        throw AssertionError("Expected transport exception")
    }

    @Test fun absentSocketIsProvenNotQueued() {
        assertTrue(failure { queueExtensionUiResponse(null, "pi-confirm", answer, transportId) } is ExtensionUiNotQueued)
    }
    @Test fun fullQueueNeverInvokesSendAndCanBeRetriedOnlyAfterExplicitCall() {
        listOf(256 * 1024L, 256 * 1024L + 1).forEach { queued ->
            val socket = StubSocket(queued = queued)
            assertTrue(failure { queueExtensionUiResponse(socket, "pi-confirm", answer, transportId) } is ExtensionUiNotQueued)
            assertEquals("Preflight must not enter send", 0, socket.calls)
            socket.queued = 0
            assertEquals("No implicit retry on queue recovery", 0, socket.calls)
            assertEquals(transportId, queueExtensionUiResponse(socket, "pi-confirm", answer, transportId))
            assertEquals(1, socket.calls)
            val envelope = parseObject(requireNotNull(socket.lastText))
            assertEquals("extension_ui_response", envelope.text("type"))
            assertEquals("pi-confirm", envelope.text("requestId"))
            assertEquals(transportId, envelope.text("id"))
            assertEquals(answer, envelope.obj("response"))
            assertFalse("UI response must not be ordinary RPC", envelope.containsKey("record"))
        }
    }
    @Test fun sendFalseRemainsUncertainAndCannotBecomeNotQueued() {
        val socket = StubSocket(queued = 256 * 1024L - 1, sendResult = false)
        val error = failure { queueExtensionUiResponse(socket, "pi-confirm", answer, transportId) }
        assertEquals(1, socket.calls)
        assertTrue(error is IllegalStateException)
        assertFalse(error is ExtensionUiNotQueued)
    }
    @Test fun exceptionInsideSendRemainsUncertainAndCannotBecomeNotQueued() {
        val original = IOException("fixture transport failed after entering send")
        val socket = StubSocket(sendError = original)
        val error = failure { queueExtensionUiResponse(socket, "pi-confirm", answer, transportId) }
        assertSame(original, error)
        assertEquals(1, socket.calls)
        assertFalse(error is ExtensionUiNotQueued)
    }
    @Test fun invalidIdsAreValidationErrorsNotRetryableLocalRefusals() {
        val socket = StubSocket()
        val badRequest = failure { queueExtensionUiResponse(socket, "", answer, transportId) }
        val badTransport = failure { queueExtensionUiResponse(socket, "pi-confirm", answer, "not-a-uuid") }
        assertTrue(badRequest is IllegalArgumentException)
        assertTrue(badTransport is IllegalArgumentException)
        assertFalse(badRequest is ExtensionUiNotQueued)
        assertFalse(badTransport is ExtensionUiNotQueued)
        assertEquals(0, socket.calls)
    }
}
