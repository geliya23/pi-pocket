package io.github.geliya23.pipocket

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ExtensionUiProtocolTest {
    private val now = 1_800_000_000_000L
    private fun raw(method: String, id: String = method, fields: JsonObject = buildJsonObject {}): JsonObject = buildJsonObject {
        put("type", "extension_ui_request"); put("id", id); put("method", method)
        if (method in ExtensionUiProtocol.dialogs) put("expiresAt", now + 60_000)
        if (method == "select") put("options", buildJsonArray { add("允许"); add("拒绝") })
        if (method == "setStatus") put("statusKey", "test")
        if (method == "setWidget") put("widgetKey", "test")
        fields.forEach { (key, value) -> put(key, value) }
    }
    private fun request(method: String, id: String = method, fields: JsonObject = buildJsonObject {}) =
        requireNotNull(ExtensionUiProtocol.parse(raw(method, id, fields), now))
    private fun ready() = ExtensionUiState(supported = true, snapshotReady = true)
    private fun snapshot(vararg items: JsonObject, resolved: JsonArray = buildJsonArray {}): JsonObject = buildJsonObject {
        put("type", "extension_ui_pending"); put("items", JsonArray(items.toList())); put("resolved", resolved)
        put("state", "DO NOT depend on this server implementation detail")
    }

    @Test fun parsesAllNineOfficialMethodsAndDropsUnknownFields() {
        val methods = ExtensionUiProtocol.dialogs + ExtensionUiProtocol.oneWay
        methods.forEach { method ->
            val parsed = request(method, fields = buildJsonObject {
                put("title", "标题"); put("message", "消息"); put("prefill", "预填")
                put("sourceInfo", buildJsonObject { put("path", "/secret/provider/key") })
                put("unknown", "not retained")
            })
            assertEquals(method, parsed.method)
            assertEquals(method in ExtensionUiProtocol.dialogs, parsed.dialog)
            assertFalse(parsed.toString().contains("/secret"))
            assertFalse(parsed.toString().contains("unknown"))
            if (!parsed.dialog) assertEquals(0L, parsed.expiresAt)
        }
        assertNull(ExtensionUiProtocol.parse(raw("custom"), now))
    }

    @Test fun validatesIdsTitlesMessagesAndTypesWithoutTruncatingMeaning() {
        assertNotNull(ExtensionUiProtocol.parse(raw("confirm", "i".repeat(128), buildJsonObject { put("title", "t".repeat(8192)); put("message", "m".repeat(8192)) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("confirm", "i".repeat(129)), now))
        assertNull(ExtensionUiProtocol.parse(raw("confirm", ""), now))
        assertNull(ExtensionUiProtocol.parse(raw("confirm", fields = buildJsonObject { put("title", "t".repeat(8193)) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("confirm", fields = buildJsonObject { put("message", "m".repeat(8193)) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("input", fields = buildJsonObject { put("title", 1) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("editor", fields = buildJsonObject { put("prefill", "x".repeat(65537)) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("editor", fields = buildJsonObject { put("value", "x".repeat(65537)) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("editor", fields = buildJsonObject { put("editor", "x".repeat(65537)) }), now))
        assertNotNull(ExtensionUiProtocol.parse(raw("editor", fields = buildJsonObject { put("prefill", "x".repeat(65536)) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("notify", fields = buildJsonObject { put("message", "x".repeat(4097)) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("set_editor_text", fields = buildJsonObject { put("text", "x".repeat(65537)) }), now))
    }

    @Test fun validatesOptionsAndSelectMembership() {
        assertNull(ExtensionUiProtocol.parse(raw("select", fields = buildJsonObject { put("options", buildJsonArray {}) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("select", fields = buildJsonObject { put("options", buildJsonArray { repeat(65) { add("x") } }) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("select", fields = buildJsonObject { put("options", buildJsonArray { add("x".repeat(513)) }) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("select", fields = buildJsonObject { put("options", buildJsonArray { add(5) }) }), now))
        val select = request("select")
        assertTrue(ExtensionUiProtocol.validResponse(select, buildJsonObject { put("value", "允许") }))
        assertFalse(ExtensionUiProtocol.validResponse(select, buildJsonObject { put("value", "not a member") }))
        assertFalse(ExtensionUiProtocol.validResponse(select, buildJsonObject { put("confirmed", true) }))
    }

    @Test fun responsesAreOneExplicitTypedChoiceAndCancellationNeverConfirmation() {
        val confirm = request("confirm")
        assertFalse(ExtensionUiProtocol.validResponse(confirm, buildJsonObject {}))
        assertTrue(ExtensionUiProtocol.validResponse(confirm, buildJsonObject { put("confirmed", false) }))
        assertTrue(ExtensionUiProtocol.validResponse(confirm, buildJsonObject { put("confirmed", true) }))
        assertFalse(ExtensionUiProtocol.validResponse(confirm, buildJsonObject { put("confirmed", "true") }))
        assertFalse(ExtensionUiProtocol.validResponse(confirm, buildJsonObject { put("confirmed", true); put("cancelled", true) }))
        ExtensionUiProtocol.dialogs.forEach { method ->
            assertTrue(ExtensionUiProtocol.validResponse(request(method), buildJsonObject { put("cancelled", true) }))
            assertFalse(ExtensionUiProtocol.validResponse(request(method), buildJsonObject { put("cancelled", false) }))
        }
        listOf("input", "editor").forEach { method ->
            assertTrue(ExtensionUiProtocol.validResponse(request(method), buildJsonObject { put("value", "") }))
            assertFalse(ExtensionUiProtocol.validResponse(request(method), buildJsonObject { put("value", "x".repeat(65537)) }))
        }
        assertFalse(ExtensionUiProtocol.validResponse(request("notify"), buildJsonObject { put("cancelled", true) }))
    }

    @Test fun requiresAbsoluteExpiryWithAtMostFiveMinutesAndExpiresWithoutAnyDelivery() {
        assertNull(ExtensionUiProtocol.parse(raw("confirm", fields = buildJsonObject { put("expiresAt", now + 300_001) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("confirm", fields = buildJsonObject { put("expiresAt", (now + 1000).toString()) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("confirm").filterKeys { it != "expiresAt" }.let(::JsonObject), now))
        var ui = ExtensionUiReducer.request(ready(), request("confirm"), now)
        assertNotNull(ui.active(now))
        assertTrue("No default confirmation or response on receipt", ui.deliveries.isEmpty())
        ui = ExtensionUiReducer.expire(ui, now + 60_001)
        assertNull(ui.active(now + 60_001))
        assertEquals("expired", ui.resolved["confirm"])
        assertTrue("Expiry cannot manufacture a response", ui.deliveries.isEmpty())
    }

    @Test fun boundsWidgetKeysLinesAndClearSemantics() {
        assertNull(ExtensionUiProtocol.parse(raw("setStatus", fields = buildJsonObject { put("statusKey", "k".repeat(129)) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("setWidget", fields = buildJsonObject { put("widgetLines", buildJsonArray { repeat(101) { add("line") } }) }), now))
        assertNull(ExtensionUiProtocol.parse(raw("setWidget", fields = buildJsonObject { put("widgetLines", buildJsonArray { add("x".repeat(513)) }) }), now))
        var ui = ExtensionUiReducer.request(ready(), request("setStatus", "set", buildJsonObject { put("statusText", "运行中") }), now)
        assertEquals("运行中", ui.statuses["test"])
        ui = ExtensionUiReducer.request(ui, request("setStatus", "clear"), now)
        assertTrue(ui.statuses.isEmpty())
        ui = ExtensionUiReducer.request(ui, request("setWidget", "widget", buildJsonObject { put("widgetLines", buildJsonArray { add("普通文本 <b>不执行HTML</b>") }) }), now)
        assertEquals(listOf("普通文本 <b>不执行HTML</b>"), ui.widgets["test"])
        ui = ExtensionUiReducer.request(ui, request("setWidget", "clear-widget"), now)
        assertTrue(ui.widgets.isEmpty())
    }

    @Test fun oneWayMapsAndNotificationsAreBoundedAndErrorDiagnosticsAreHidden() {
        var ui = ready()
        repeat(40) { index ->
            ui = ExtensionUiReducer.request(ui, request("setStatus", "status-$index", buildJsonObject { put("statusKey", "key-$index"); put("statusText", "$index") }), now)
            ui = ExtensionUiReducer.request(ui, request("setWidget", "widget-$index", buildJsonObject { put("widgetKey", "key-$index"); put("widgetLines", buildJsonArray { add("line") }) }), now)
            ui = ExtensionUiReducer.request(ui, request("setTitle", "title-$index", buildJsonObject { put("title", "扩展标题 $index") }), now)
            ui = ExtensionUiReducer.request(ui, request("notify", "notify-$index", buildJsonObject { put("message", "通知 $index") }), now)
        }
        assertEquals(32, ui.statuses.size)
        assertEquals(32, ui.widgets.size)
        assertTrue(ui.titles.size <= 32)
        assertEquals(32, ui.notifications.size)
        ui = ExtensionUiReducer.request(ui, request("notify", "error", buildJsonObject { put("notifyType", "error"); put("message", "fixture-secret raw provider diagnostic") }), now)
        assertFalse(ui.notifications.last().contains("fixture-secret"))
        assertTrue(ui.deliveries.isEmpty())
    }

    @Test fun reconnectReplayCannotApplyEditorOrNotifyBeforeAuthoritativeSnapshot() {
        var ui = ready().copy(snapshotReady = false)
        val editor = request("set_editor_text", fields = buildJsonObject { put("text", "old replay must not overwrite draft") })
        val notification = request("notify", fields = buildJsonObject { put("message", "old notification") })
        ui = ExtensionUiReducer.request(ui, editor, now)
        ui = ExtensionUiReducer.request(ui, notification, now)
        assertNull(ui.suggestion)
        assertTrue(ui.notifications.isEmpty())
        ui = ExtensionUiReducer.snapshot(ui, snapshot(), now)
        ui = ExtensionUiReducer.request(ui, editor.copy(id = "new-editor"), now)
        assertEquals("old replay must not overwrite draft", ui.suggestion)
        assertTrue(ui.deliveries.isEmpty())
    }

    @Test fun snapshotReconcilesByIdIgnoresStateAndDoesNotRetryLocallyAnsweredRequests() {
        val dialog = raw("confirm", "pi-1")
        var ui = ExtensionUiReducer.snapshot(ready().copy(snapshotReady = false), snapshot(dialog), now)
        assertEquals("pi-1", ui.active(now)?.id)
        ui = ui.copy(deliveries = mapOf("pi-1" to ExtensionUiDelivery("transport-uuid", ExtensionUiDeliveryStatus.UNCERTAIN)))
        ui = ExtensionUiReducer.snapshot(ui.copy(snapshotReady = false), snapshot(dialog), now)
        assertNull("Snapshot cannot reopen a locally submitted answer", ui.active(now))
        assertEquals(ExtensionUiDeliveryStatus.UNCERTAIN, ui.deliveries["pi-1"]?.status)
        ui = ExtensionUiReducer.snapshot(ui, snapshot(resolved = buildJsonArray { add(buildJsonObject { put("requestId", "pi-1"); put("status", "answered") }) }), now)
        assertEquals("answered", ui.resolved["pi-1"])
        ui = ExtensionUiReducer.request(ui, request("confirm", "pi-1"), now)
        assertNull(ui.active(now))
    }

    @Test fun lostAckSnapshotPreservesExplicitAnsweredTombstoneOverMissingPendingFallback() {
        val pending = ExtensionUiReducer.request(ready(), request("confirm", "lost-ack"), now)
        val disconnected = pending.copy(snapshotReady = false, deliveries = mapOf(
            "lost-ack" to ExtensionUiDelivery("transport-id", ExtensionUiDeliveryStatus.UNCERTAIN)))
        val event = snapshot(resolved = buildJsonArray {
            add(buildJsonObject { put("requestId", "lost-ack"); put("status", "answered") })
        })
        val reconciled = ExtensionUiReducer.snapshot(disconnected, event, now)
        assertEquals("answered", reconciled.resolved["lost-ack"])
        assertFalse(reconciled.pending.containsKey("lost-ack"))
        assertEquals(ExtensionUiDeliveryStatus.UNCERTAIN, reconciled.deliveries["lost-ack"]?.status)
        assertNull(reconciled.active(now))
    }

    @Test fun duplicateRequestsDoNotReopenOrDuplicateOneWaySuggestions() {
        val dialog = request("select")
        var ui = ExtensionUiReducer.request(ready(), dialog, now)
        ui = ExtensionUiReducer.request(ui, dialog.copy(title = "changed replay"), now)
        assertEquals(1, ui.pending.size)
        assertEquals("", ui.pending["select"]?.title)
        val notify = request("notify", fields = buildJsonObject { put("message", "one") })
        ui = ExtensionUiReducer.request(ui, notify, now)
        ui = ExtensionUiReducer.request(ui, notify, now)
        assertEquals(listOf("one"), ui.notifications)
        ui = ExtensionUiReducer.resolved(ui, buildJsonObject { put("requestId", "select"); put("status", "unavailable") })
        ui = ExtensionUiReducer.request(ui, dialog, now)
        assertNull(ui.active(now))
    }

    @Test fun snapshotRejectsUnboundedAndInvalidPendingItemsFailingClosed() {
        val tooMany = snapshot(*Array(33) { raw("confirm", "request-$it") })
        assertFalse(ExtensionUiReducer.snapshot(ready(), tooMany, now).snapshotReady)
        assertFalse(ExtensionUiReducer.snapshot(ready(), snapshot(raw("notify")), now).snapshotReady)
        assertFalse(ExtensionUiReducer.snapshot(ready(), snapshot(raw("confirm"), raw("confirm")), now).snapshotReady)
        var ui = ready()
        repeat(40) { ui = ExtensionUiReducer.request(ui, request("confirm", "request-$it"), now) }
        assertEquals(32, ui.pending.size)
        var textUi = ready()
        repeat(10) { textUi = ExtensionUiReducer.request(textUi, request("editor", "large-$it", buildJsonObject { put("prefill", "x".repeat(65536)) }), now) }
        assertTrue(textUi.pending.values.sumOf { it.byteSize() } <= ExtensionUiProtocol.MAX_BYTES)
    }

    @Test fun presentationRestoresOnlyReplaySafeMapsAndNeverEditorOrNotify() {
        var ui = ready().copy(statuses = mapOf("stale" to "drop"), suggestion = "preserve local suggestion")
        val event = buildJsonObject {
            snapshot().forEach { (key, value) -> put(key, value) }
            put("presentation", buildJsonArray {
                add(raw("setStatus", "s", buildJsonObject { put("statusText", "restored") }))
                add(raw("setWidget", "w", buildJsonObject { put("widgetLines", buildJsonArray { add("restored widget") }) }))
                add(raw("setTitle", "t", buildJsonObject { put("title", "restored title") }))
            })
        }
        ui = ExtensionUiReducer.snapshot(ui, event, now)
        assertTrue(ui.snapshotReady)
        assertEquals(mapOf("test" to "restored"), ui.statuses)
        assertEquals("restored title", ui.titles.values.single())
        assertEquals("preserve local suggestion", ui.suggestion)
        val unsafe = buildJsonObject { event.forEach { (key, value) -> put(key, value) }; put("presentation", buildJsonArray { add(raw("set_editor_text")) }) }
        assertFalse(ExtensionUiReducer.snapshot(ui, unsafe, now).snapshotReady)
    }

    @Test fun commandDiscoveryDropsPathsPreservesThreeSourcesAndRequiresSafeTokenNames() {
        val commands = ExtensionUiProtocol.commands(parseObject("""{"commands":[
            {"name":"deploy","description":"发布","source":"extension","sourceInfo":{"path":"/root/private"}},
            {"name":"review.prompt","source":"prompt"},{"name":"skill:review","source":"skill"},
            {"name":"../../bad","source":"extension"},{"name":"bad name","source":"extension"},
            {"name":"unknown","source":"builtin"}]}"""))
        assertEquals(listOf("deploy", "review.prompt", "skill:review"), commands.map { it.name })
        assertEquals(listOf("extension", "prompt", "skill"), commands.map { it.source })
        assertFalse(commands.toString().contains("private"))
        assertFalse(commands.toString().contains("sourceInfo"))
        val many = buildJsonObject { put("commands", buildJsonArray { repeat(250) { add(buildJsonObject { put("name", "command-$it"); put("source", "extension") }) } }) }
        assertEquals(200, ExtensionUiProtocol.commands(many).size)
    }

    @Test fun onlyRejectedAttemptCanReopenAfterFreshPendingSnapshotWithoutAutoDelivery() {
        val request = raw("confirm", "retry-request")
        val delivery = ExtensionUiDelivery("transport", ExtensionUiDeliveryStatus.REJECTED)
        var ui = ExtensionUiReducer.snapshot(ready(), snapshot(request), now)
        ui = ui.copy(deliveries = mapOf("retry-request" to delivery))
        assertNull("Rejected response remains blocked before fresh snapshot", ui.active(now))
        val restored = ExtensionUiReducer.snapshot(ui, snapshot(request), now)
        assertEquals("retry-request", restored.active(now)?.id)
        assertTrue("Reopening is not an automatic response", restored.deliveries.isEmpty())
        listOf(ExtensionUiDeliveryStatus.SENT, ExtensionUiDeliveryStatus.UNCERTAIN, ExtensionUiDeliveryStatus.ACCEPTED).forEach { status ->
            val blocked = ExtensionUiReducer.snapshot(ui.copy(deliveries = mapOf("retry-request" to delivery.copy(status = status))), snapshot(request), now)
            assertNull("$status may already be accepted and must never unlock", blocked.active(now))
            assertEquals(status, blocked.deliveries["retry-request"]?.status)
        }
    }

    @Test fun terminalOrMissingOrExpiredRejectedRequestNeverReopens() {
        val request = raw("confirm", "rejected")
        val ui = ExtensionUiReducer.snapshot(ready(), snapshot(request), now).copy(deliveries = mapOf(
            "rejected" to ExtensionUiDelivery("transport", ExtensionUiDeliveryStatus.REJECTED)))
        listOf("answered", "expired", "unavailable").forEach { status ->
            val terminal = buildJsonArray { add(buildJsonObject { put("requestId", "rejected"); put("status", status) }) }
            val restored = ExtensionUiReducer.snapshot(ui, snapshot(request, resolved = terminal), now)
            assertNull(restored.active(now))
            assertEquals(status, restored.resolved["rejected"])
            assertEquals(ExtensionUiDeliveryStatus.REJECTED, restored.deliveries["rejected"]?.status)
        }
        val missing = ExtensionUiReducer.snapshot(ui, snapshot(), now)
        assertNull(missing.active(now))
        assertEquals("unavailable", missing.resolved["rejected"])
        val expired = ExtensionUiReducer.snapshot(ui, snapshot(request), now + 60_001)
        assertNull(expired.active(now + 60_001))
        assertEquals("expired", expired.resolved["rejected"])
    }

    @Test fun editorTextRemainsSuggestionAndNeverGeneratesDelivery() {
        val ui = ExtensionUiReducer.request(ready(), request("set_editor_text", fields = buildJsonObject { put("text", "扩展建议") }), now)
        assertEquals("扩展建议", ui.suggestion)
        assertTrue("Incoming extension text never generates a send", ui.deliveries.isEmpty())
        // The real VM empty-composer regression is covered by ExtensionUiAcceptanceTest.
    }

    @Test fun absenceOfCapabilityDisablesUiAndExplainsWhy() {
        val unsupported = ExtensionUiState()
        assertFalse(unsupported.supported)
        assertTrue(unsupported.notice.contains("不可用"))
        assertEquals(unsupported, ExtensionUiReducer.request(unsupported, request("confirm"), now))
        assertEquals(unsupported, ExtensionUiReducer.snapshot(unsupported, snapshot(raw("confirm")), now))
        assertNull(unsupported.active(now))
    }
}
