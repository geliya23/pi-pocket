package io.github.geliya23.pipocket

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** P2 network fixtures using real production transport/UI; not Pi or provider inference. */
@RunWith(AndroidJUnit4::class)
class ExtensionUiAcceptanceTest {
    @Test fun fixtureDialogsOneWayStateCommandsAndReconnectNeverAutoApprove() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val fixture = ExtensionFixture()
        val server = MockWebServer().apply { dispatcher = fixture }
        var scenario: ActivityScenario<MainActivity>? = null
        lateinit var vm: PocketViewModel
        fun stateUntil(description: String, predicate: (UiState) -> Boolean): UiState = try {
            runBlocking { withTimeout(12_000) { vm.state.first(predicate) } }
        } catch (error: Exception) {
            throw AssertionError("P2 fixture timeout: $description; ${vm.state.value}", error)
        }
        fun waitText(text: String) {
            assertTrue("Missing P2 dialog/UI: $text", device.wait(Until.hasObject(By.textContains(text)), 8_000))
        }
        fun dialogButton(positive: Boolean) {
            val id = if (positive) "button1" else "button2"
            assertTrue("Missing Android dialog button: $id", device.wait(Until.hasObject(By.res("android", id).enabled(true)), 8_000))
            device.findObject(By.res("android", id)).click()
        }
        fun answer(requestId: String, expected: JsonObject) {
            val envelope = fixture.answers.poll(8, TimeUnit.SECONDS)
            assertNotNull("Dialog action must traverse real PocketApi", envelope)
            assertEquals("extension_ui_response", envelope!!.text("type"))
            assertEquals("Pi request identity must be preserved", requestId, envelope.text("requestId"))
            assertTrue("Transport correlation ID must exist", envelope.text("id").isNotBlank())
            assertNotEquals("Transport and Pi IDs are separate", requestId, envelope.text("id"))
            assertEquals(expected, envelope.obj("response"))
            stateUntil("transport ack and resolved request reconcile") {
                !it.extensionUi.pending.containsKey(requestId) &&
                    it.extensionUi.deliveries[requestId]?.status == ExtensionUiDeliveryStatus.ACCEPTED &&
                    it.extensionUi.resolved[requestId] == "answered"
            }
        }
        fun showRequest(id: String, method: String, title: String, fields: JsonObject = buildJsonObject {}) {
            fixture.request(id, method, buildJsonObject {
                put("title", title); fields.forEach { (key, value) -> put(key, value) }
            })
            stateUntil("$method pending") { it.extensionUi.pending.containsKey(id) }
            waitText(title)
        }
        fun shot(name: String) {
            val output = requireNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir"))
            val dir = File(output, "p2-runtime-fixture").apply { check(mkdirs() || isDirectory) }
            instrumentation.waitForIdleSync()
            assertTrue("P2 fixture screenshot failed", device.takeScreenshot(File(dir, name)))
        }
        context.getSharedPreferences("connection-v1", Context.MODE_PRIVATE).edit().clear().commit()
        server.start()
        try {
            AcceptanceDevice.prepare()
            SecureSettings(context).save(ConnectionConfig(server.url("/").toString().trimEnd('/'), "fixture-extension-token"))
            val launched = ActivityScenario.launch(MainActivity::class.java)
            scenario = launched
            launched.onActivity { vm = ViewModelProvider(it).get(PocketViewModel::class.java) }
            stateUntil("project discovery") { it.serverReachable }
            launched.onActivity { vm.selectSession("fixture") }
            stateUntil("supported extension snapshot") { it.connected && it.extensionUi.supported && it.extensionUi.snapshotReady }
            assertNotNull("Actual fixture WebSocket opened", fixture.opens.poll(8, TimeUnit.SECONDS))

            showRequest("confirm-yes", "confirm", "P2 fixture 确认", buildJsonObject { put("message", "仅测试确认，不执行真实命令") })
            shot("P2-01-fixture-confirm-dialog.png")
            dialogButton(true)
            answer("confirm-yes", buildJsonObject { put("confirmed", true) })

            // Server queue rejection is proven non-acceptance, not a lost ACK. Only a
            // fresh still-pending snapshot unlocks another explicit user confirmation.
            fixture.rejectNextAnswer = true
            showRequest("queue-rejected", "confirm", "P2 fixture 队列暂满重答")
            dialogButton(true)
            val rejected = fixture.answers.poll(8, TimeUnit.SECONDS)
            assertNotNull("First explicit answer reached the rejecting server", rejected)
            assertEquals("queue-rejected", rejected!!.text("requestId"))
            assertEquals(buildJsonObject { put("confirmed", true) }, rejected.obj("response"))
            stateUntil("fresh pending snapshot unlocks only the rejected answer") {
                it.extensionUi.snapshotReady && it.extensionUi.pending.containsKey("queue-rejected") &&
                    !it.extensionUi.deliveries.containsKey("queue-rejected") &&
                    !it.extensionUi.resolved.containsKey("queue-rejected")
            }
            waitText("P2 fixture 队列暂满重答")
            assertNull("Rejection and fresh snapshot must not automatically re-answer", fixture.answers.poll(500, TimeUnit.MILLISECONDS))
            assertNull("Rejected extension answer must not submit work", fixture.work.poll(300, TimeUnit.MILLISECONDS))
            dialogButton(true)
            answer("queue-rejected", buildJsonObject { put("confirmed", true) })
            assertNotEquals("Explicit retry needs a new transport identity", rejected.text("id"),
                vm.state.value.extensionUi.deliveries["queue-rejected"]?.transportId)

            showRequest("confirm-cancel", "confirm", "P2 fixture 取消")
            dialogButton(false)
            answer("confirm-cancel", buildJsonObject { put("cancelled", true) })

            showRequest("select-one", "select", "P2 fixture 选择", buildJsonObject { put("options", buildJsonArray { add("选项甲"); add("选项乙") }) })
            device.findObject(By.text("选项乙")).click()
            dialogButton(true)
            answer("select-one", buildJsonObject { put("value", "选项乙") })

            showRequest("input-one", "input", "P2 fixture 输入", buildJsonObject { put("placeholder", "请输入 fixture") })
            device.findObject(By.desc("扩展输入")).text = "fixture 输入值"
            dialogButton(true)
            answer("input-one", buildJsonObject { put("value", "fixture 输入值") })

            showRequest("editor-one", "editor", "P2 fixture 编辑", buildJsonObject { put("prefill", "fixture 预填\n第二行") })
            val editor = device.findObject(By.desc("扩展输入"))
            assertTrue("Editor prefill comes from network", editor.text.contains("fixture 预填"))
            editor.text = "fixture 编辑后\n第二行"
            dialogButton(true)
            answer("editor-one", buildJsonObject { put("value", "fixture 编辑后\n第二行") })

            // Even an empty editor gets an explicit suggestion; it is never auto-filled/sent.
            fixture.oneWay("set_editor_text", buildJsonObject { put("text", "空草稿也不能自动填入") })
            stateUntil("empty draft receives suggestion without auto-apply") {
                it.extensionUi.suggestion == "空草稿也不能自动填入" && it.draftText.isEmpty()
            }
            assertTrue("Empty-draft suggestion still requires explicit user action", device.wait(Until.hasObject(By.res(context.packageName, "extensionSuggestion")), 8_000))
            assertEquals("Empty draft remains empty", "", vm.state.value.draftText)
            assertNull("Suggestion must never auto-send a prompt", fixture.work.poll(300, TimeUnit.MILLISECONDS))

            // One-way requests are presentation only; editor suggestions may not destroy a local draft.
            launched.onActivity { vm.updateDraft("本地草稿必须保留") }
            fixture.oneWay("notify", buildJsonObject { put("message", "P2 fixture 通知"); put("notifyType", "warning") })
            fixture.oneWay("setStatus", buildJsonObject { put("statusKey", "fixture-status"); put("statusText", "P2 fixture 状态") })
            fixture.oneWay("setWidget", buildJsonObject { put("widgetKey", "fixture-widget"); put("widgetLines", buildJsonArray { add("P2 fixture 文本部件") }); put("widgetPlacement", "aboveEditor") })
            fixture.oneWay("setTitle", buildJsonObject { put("title", "P2 fixture 标题") })
            fixture.oneWay("set_editor_text", buildJsonObject { put("text", "扩展建议不可自动覆盖") })
            stateUntil("all one-way presentation methods consumed") {
                it.extensionUi.suggestion == "扩展建议不可自动覆盖" &&
                    it.extensionUi.notifications.contains("P2 fixture 通知") &&
                    it.extensionUi.statuses["fixture-status"] == "P2 fixture 状态" &&
                    it.extensionUi.widgets["fixture-widget"] == listOf("P2 fixture 文本部件") &&
                    it.extensionUi.titles.values.contains("P2 fixture 标题")
            }
            assertEquals("Network editor suggestion must protect local draft", "本地草稿必须保留", vm.state.value.draftText)
            assertNull("One-way notifications do not receive UI answers", fixture.answers.poll(300, TimeUnit.MILLISECONDS))
            assertNull("One-way editor suggestions do not submit work", fixture.work.poll(300, TimeUnit.MILLISECONDS))
            assertTrue("Suggestion must be an explicit UI action", device.wait(Until.hasObject(By.res(context.packageName, "extensionSuggestion")), 8_000))
            device.findObject(By.res(context.packageName, "extensionSuggestion")).click()
            waitText("扩展草稿建议")
            dialogButton(true)
            stateUntil("explicit user choice applies suggestion") { it.draftText == "扩展建议不可自动覆盖" }
            assertTrue("Suggestion confirmation window must close", device.wait(Until.gone(By.text("扩展草稿建议")), 8_000))
            launched.onActivity { vm.discardDraft() }
            stateUntil("draft cleared before command execution") { it.draftText.isBlank() }

            // Discovery must be curated. Network fixture deliberately supplies sourceInfo/path canaries.
            launched.onActivity { vm.refreshCommands() }
            stateUntil("discovered commands received") { it.commands.isNotEmpty() }
            assertFalse("Curated command state cannot expose host paths", vm.state.value.commands.toString().contains("/private/fixture-host"))
            assertNull("Discovery alone cannot execute a command", fixture.work.poll(300, TimeUnit.MILLISECONDS))
            assertTrue("Command discovery UI must be present", device.wait(Until.hasObject(By.res(context.packageName, "commands")), 8_000))
            device.findObject(By.res(context.packageName, "commands")).click()
            waitText("fixture-command")
            assertFalse("Host path must not appear in command list UI", device.hasObject(By.textContains("/private/fixture-host")))
            device.findObject(By.textContains("fixture-command")).click()
            waitText("执行 /fixture-command")
            device.findObject(By.desc("命令参数")).text = "参数"
            assertNull("Selecting a command must not execute before explicit confirmation", fixture.work.poll(300, TimeUnit.MILLISECONDS))
            dialogButton(true)
            val command = fixture.work.poll(8, TimeUnit.SECONDS)
            assertNotNull("Explicit command must use reliable prompt outbox", command)
            assertEquals("prompt", command!!.obj("record").text("type"))
            assertEquals("/fixture-command 参数", command.obj("record").text("message"))
            stateUntil("command correlated receipt") { it.outbox?.id == command.text("id") && it.outbox?.status == OutboxStatus.ACCEPTED }
            assertTrue("Command confirmation window must close", device.wait(Until.gone(By.text("执行 /fixture-command")), 8_000))

            // Lost transport ACK is uncertain. Authoritative snapshot must reconcile without auto-answer.
            fixture.dropNextAnswerAck = true
            showRequest("lost-ack", "confirm", "P2 fixture 丢失回执")
            dialogButton(true)
            val sent = fixture.answers.poll(8, TimeUnit.SECONDS)
            assertNotNull("Explicit confirm reached fixture before disconnect", sent)
            assertEquals("lost-ack", sent!!.text("requestId"))
            assertNotNull("Must establish a second actual WebSocket", fixture.opens.poll(12, TimeUnit.SECONDS))
            stateUntil("reconnect authoritative snapshot") {
                it.connected && it.extensionUi.snapshotReady && !it.extensionUi.pending.containsKey("lost-ack") &&
                    it.extensionUi.resolved["lost-ack"] == "answered" &&
                    it.extensionUi.deliveries["lost-ack"]?.status == ExtensionUiDeliveryStatus.UNCERTAIN
            }
            assertNull("Reconnect must not resend a UI response", fixture.answers.poll(2, TimeUnit.SECONDS))
            assertNull("Reconnect must not replay a work command", fixture.work.poll(300, TimeUnit.MILLISECONDS))
            shot("P2-02-fixture-presentation-reconciled.png")
        } catch (error: Throwable) {
            AcceptanceDevice.failure("extension-ui", error, scenario)
            throw error
        } finally {
            scenario?.close()
            server.shutdown()
            context.getSharedPreferences("connection-v1", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private class ExtensionFixture : Dispatcher() {
        private val session = "22222222-2222-4222-8222-222222222222"
        private val seq = AtomicLong()
        private val oneWayIds = AtomicLong()
        private val resolved = linkedSetOf<String>()
        private val pending = linkedMapOf<String, JsonObject>()
        val answers = LinkedBlockingQueue<JsonObject>()
        val work = LinkedBlockingQueue<JsonObject>()
        val opens = LinkedBlockingQueue<WebSocket>()
        @Volatile var dropNextAnswerAck = false
        @Volatile var rejectNextAnswer = false
        @Volatile private var active: WebSocket? = null
        private fun pendingSnapshot(webSocket: WebSocket) {
            val snapshot = synchronized(this) { buildJsonObject {
                put("type", "extension_ui_pending"); put("sessionId", session)
                put("items", JsonArray(pending.values.toList()))
                put("resolved", JsonArray(resolved.map { id -> buildJsonObject { put("requestId", id); put("status", "answered") } }))
            } }
            check(webSocket.send(snapshot.toString()))
        }
        @Synchronized private fun rpc(record: JsonObject) {
            check(requireNotNull(active).send(buildJsonObject {
                put("type", "rpc"); put("sessionId", session); put("seq", seq.incrementAndGet()); put("settled", true); put("record", record)
            }.toString()))
        }
        fun request(id: String, method: String, fields: JsonObject) {
            val value = buildJsonObject {
                put("type", "extension_ui_request"); put("id", id); put("method", method); put("expiresAt", System.currentTimeMillis() + 240_000)
                fields.forEach { (key, item) -> put(key, item) }
            }
            synchronized(this) { pending[id] = value }
            rpc(value)
        }
        fun oneWay(method: String, fields: JsonObject) = rpc(buildJsonObject {
            put("type", "extension_ui_request"); put("id", "oneway-$method-${oneWayIds.incrementAndGet()}"); put("method", method)
            fields.forEach { (key, item) -> put(key, item) }
        })
        override fun dispatch(request: RecordedRequest): MockResponse {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            return when {
                request.path == "/health" -> json("""{"status":"ok"}""")
                request.path == "/api/v1/info" -> json("""{"serverVersion":"0.1.2","piVersion":"1.8.0","protocolVersion":1,"capabilities":["rpc","extensionUi"]}""")
                request.path == "/api/v1/projects" -> json("""{"projects":[{"id":"fixture","name":"P2 fixture 项目"}]}""")
                request.path == "/api/v1/sessions" -> json("""{"sessionId":"$session","projectId":"fixture"}""")
                request.path?.contains("/history") == true -> json("""{"items":[],"seq":${seq.get()},"nextCursor":null}""")
                request.path?.startsWith("/api/v1/events?") == true -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        active = webSocket
                        webSocket.send("""{"type":"hello","protocolVersion":1,"sessionId":"$session","seq":${seq.get()}}""")
                        pendingSnapshot(webSocket)
                        opens.offer(webSocket)
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val root = parseObject(text)
                        if (root.text("type") == "extension_ui_response") {
                            answers.offer(root)
                            val requestId = root.text("requestId")
                            if (rejectNextAnswer) {
                                rejectNextAnswer = false
                                // A full server queue did not consume pending or create a tombstone.
                                check(webSocket.send(buildJsonObject {
                                    put("type", "extension_ui_rejected"); put("sessionId", session)
                                    put("id", root.text("id")); put("requestId", requestId); put("status", "rejected")
                                }.toString()))
                                pendingSnapshot(webSocket)
                                return
                            }
                            synchronized(this@ExtensionFixture) { pending.remove(requestId); resolved += requestId }
                            if (dropNextAnswerAck) {
                                dropNextAnswerAck = false
                                webSocket.close(1001, "fixture drops transport ACK")
                            } else {
                                webSocket.send(buildJsonObject {
                                    put("type", "extension_ui_ack"); put("sessionId", session); put("id", root.text("id")); put("requestId", requestId); put("status", "accepted")
                                }.toString())
                                webSocket.send(buildJsonObject {
                                    put("type", "extension_ui_resolved"); put("sessionId", session); put("seq", seq.incrementAndGet()); put("requestId", requestId); put("status", "answered")
                                }.toString())
                            }
                            return
                        }
                        val r = root.obj("record")
                        val type = r.text("type")
                        val data = when (type) {
                            "get_state" -> buildJsonObject { put("isStreaming", false); put("model", buildJsonObject { put("id", "fixture-model") }) }
                            "get_available_models" -> buildJsonObject { put("models", buildJsonArray {}) }
                            "get_commands" -> buildJsonObject { put("commands", buildJsonArray { add(buildJsonObject {
                                put("name", "fixture-command"); put("description", "P2 fixture 显式执行"); put("source", "extension")
                                put("path", "/private/fixture-host/command.ts"); put("sourceInfo", buildJsonObject { put("path", "/private/fixture-host/command.ts") })
                            }) }) }
                            else -> buildJsonObject { put("disposition", "handled") }
                        }
                        if (type in setOf("prompt", "steer", "follow_up")) work.offer(root)
                        rpc(buildJsonObject { put("type", "response"); put("id", root.text("id")); put("command", type); put("success", true); put("data", data) })
                    }
                })
                else -> MockResponse().setResponseCode(404)
            }
        }
    }
}
