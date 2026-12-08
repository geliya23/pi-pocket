package io.github.geliya23.pipocket

import android.content.Context
import android.widget.EditText
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real Activity/ViewModel/PocketApi REST + WebSocket integration; fixtures, NOT Pi inference. */
@RunWith(AndroidJUnit4::class)
class RuntimeAcceptanceTest {
    @Test fun fixtureExercisesSessionsMessagesErrorsAndUncertainDisconnect() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val fixture = RuntimeFixture()
        val server = MockWebServer().apply { dispatcher = fixture }
        var scenario: ActivityScenario<MainActivity>? = null
        lateinit var vm: PocketViewModel
        fun stateUntil(description: String, predicate: (UiState) -> Boolean): UiState = try {
            runBlocking { withTimeout(12_000) { vm.state.first(predicate) } }
        } catch (error: Exception) {
            throw AssertionError("Fixture state timeout: $description; ${vm.state.value}", error)
        }
        fun waitText(value: String) {
            assertTrue("Missing fixture UI: $value", device.wait(Until.hasObject(By.textContains(value)), 12_000))
        }
        fun scrollToMessageText(value: String) {
            val selector = By.textContains(value)
            if (device.wait(Until.hasObject(selector), 1_000)) return
            val messages = By.res(context.packageName, "messages")
            assertTrue("Real messages RecyclerView must be visible", device.wait(Until.hasObject(messages), 8_000))
            for (direction in listOf(Direction.UP, Direction.DOWN)) {
                repeat(8) {
                    if (device.hasObject(selector)) return
                    val list = device.findObject(messages)
                    assertNotNull("Messages RecyclerView remains available while scrolling", list)
                    list!!.scroll(direction, 0.6f)
                    if (device.wait(Until.hasObject(selector), 500)) return
                }
            }
            waitText(value)
        }
        fun waitRes(id: String) {
            assertTrue("Missing view: $id", device.wait(Until.hasObject(By.res(context.packageName, id)), 8_000))
        }
        fun send(value: String): JsonObject {
            waitRes("prompt")
            assertTrue("Editor must be unlocked", device.wait(Until.hasObject(By.res(context.packageName, "prompt").enabled(true)), 8_000))
            assertTrue("Send must be enabled", device.wait(Until.hasObject(By.res(context.packageName, "send").enabled(true)), 8_000))
            device.findObject(By.res(context.packageName, "prompt")).text = value
            device.findObject(By.res(context.packageName, "send")).click()
            val command = fixture.work.poll(10, TimeUnit.SECONDS)
            assertNotNull("Real PocketApi did not send work", command)
            assertEquals(value, command!!.obj("record").text("message"))
            return command
        }
        fun shot(name: String) {
            val output = requireNotNull(InstrumentationRegistry.getArguments().getString("additionalTestOutputDir"))
            val target = File(output, "runtime-fixture").apply { check(mkdirs() || isDirectory) }
            instrumentation.waitForIdleSync()
            assertTrue("Screenshot failed: $name", device.takeScreenshot(File(target, name)))
        }
        context.getSharedPreferences("connection-v1", Context.MODE_PRIVATE).edit().clear().commit()
        server.start()
        try {
            AcceptanceDevice.prepare()
            val launched = ActivityScenario.launch(MainActivity::class.java)
            scenario = launched
            launched.onActivity { vm = ViewModelProvider(it).get(PocketViewModel::class.java) }

            // Configure through the actual settings UI: no direct reducer/adapter injection.
            waitRes("settings")
            device.findObject(By.res(context.packageName, "settings")).click()
            waitText("连接与设置")
            val fields = device.findObjects(By.clazz(EditText::class.java.name))
            assertTrue("Settings must expose host and token", fields.size >= 2)
            fields[0].text = server.url("/").toString().trimEnd('/')
            fields[1].text = "fixture-token"
            device.findObject(By.text("保存并连接")).click()
            stateUntil("saved configuration and project discovery") { it.serverReachable && it.projects.isNotEmpty() }

            // Exercise creation and explicit resume through REST and the real project/session dialogs.
            waitText("选择工作空间")
            device.findObject(By.res(context.packageName, "emptyAction")).click()
            waitText("Fixture 项目")
            device.findObject(By.text("Fixture 项目")).click()
            waitText("我的对话")
            assertTrue("Create session remains an explicit enabled dialog action", device.wait(Until.hasObject(By.res("android", "button1").enabled(true)), 8_000))
            assertEquals("新建对话", device.findObject(By.res("android", "button1")).text)
            device.findObject(By.res("android", "button1")).click()
            stateUntil("created session connected") { it.connected && it.model == "fixture-model" }
            assertNotNull("Expected first actual WebSocket", fixture.opens.poll(8, TimeUnit.SECONDS))
            assertEquals(1, fixture.creates.get())

            device.findObject(By.res(context.packageName, "sessions")).click()
            waitText("Fixture 项目")
            device.findObject(By.text("Fixture 项目")).click()
            waitText("已有 Fixture 会话")
            device.findObject(By.textContains("已有 Fixture 会话")).click()
            stateUntil("resumed session connected") { it.connected && it.model == "fixture-model" }
            assertNotNull("Expected resumed-session WebSocket", fixture.opens.poll(8, TimeUnit.SECONDS))
            assertEquals(1, fixture.resumes.get())

            val rejected = send("拒绝测试")
            stateUntil("correlated rejection retains draft") {
                it.outbox?.id == rejected.text("id") && it.outbox?.status == OutboxStatus.REJECTED && it.draftText == "拒绝测试"
            }
            waitText("拒绝")
            assertEquals("Rejected prompt must stay editable", "拒绝测试", device.findObject(By.res(context.packageName, "prompt")).text)
            assertFalse("Raw server rejection must not leak into UI", device.hasObject(By.textContains("fixture-secret")))

            val accepted = send("消息生命周期测试")
            val answered = stateUntil("accepted prompt and reconstructed final answer") {
                it.outbox?.id == accepted.text("id") && it.outbox?.status == OutboxStatus.ACCEPTED &&
                    it.conversation.rows.any { row -> row.text == "协议 fixture 回答" && !row.running }
            }
            assertEquals("User start/end must be one bubble", 1, answered.conversation.rows.count { it.role == "user" && it.text == "消息生命周期测试" })
            assertTrue("Accepted response clears draft only after acknowledgement", answered.draftText.isEmpty())
            waitText("协议 fixture 回答")
            assertTrue("Earlier rejection must not leave stale task failure text", device.wait(Until.gone(By.textContains("指令未能执行")), 8_000))
            shot("01-runtime-fixture-chat.png")

            // Hold the server busy; a normal UI send must become steer rather than rejected prompt.
            stateUntil("authoritative busy state") { it.conversation.busy }
            val steering = send("运行中补充")
            assertEquals("Busy normal send must use steer", "steer", steering.obj("record").text("type"))
            stateUntil("queued steer response") { it.outbox?.id == steering.text("id") && it.outbox?.status == OutboxStatus.ACCEPTED }
            fixture.finishBusy()
            stateUntil("fixture settled") { !it.conversation.busy }

            send("错误可见测试")
            stateUntil("provider and tool errors reconstructed") {
                it.conversation.rows.any { row -> row.errorMessage != null } &&
                    it.conversation.rows.any { row -> row.tool && row.isError }
            }
            waitText("提供商")
            assertFalse("Provider diagnostics must be classified, not echoed", device.hasObject(By.textContains("fixture-secret")))
            // The final provider error and preceding tool row may occupy different viewports.
            scrollToMessageText("fixture-tool")
            waitText("失败")
            assertFalse("Tool diagnostics must not expose raw server secrets", device.hasObject(By.textContains("fixture-secret")))
            // Tool results start folded: expand the actual error tool row before checking result text.
            val toolLabel = device.findObjects(By.textContains("fixture-tool")).firstOrNull()
            assertNotNull("Tool error row must be visible", toolLabel)
            toolLabel!!.click()
            scrollToMessageText("fixture 工具输出")
            waitText("fixture 工具输出")

            val uncertainWrite = send("桥接写入不确定")
            stateUntil("bridge write failure remains uncertain") {
                it.outbox?.id == uncertainWrite.text("id") && it.outbox?.status == OutboxStatus.UNCERTAIN && it.draftText == "桥接写入不确定"
            }
            device.findObject(By.res(context.packageName, "outbox")).click()
            waitText("发送回执")
            device.findObject(By.text("我已核对，恢复草稿")).click()
            stateUntil("explicit history acknowledgment restores editable draft") { it.outbox == null && it.draftText == "桥接写入不确定" }
            // StateFlow can update before the dialog window is removed from accessibility.
            assertTrue("Recovery dialog must close", device.wait(Until.gone(By.text("我已核对，恢复草稿")), 8_000))
            waitRes("prompt")
            assertTrue("Recovered editor must be unlocked", device.wait(Until.hasObject(By.res(context.packageName, "prompt").enabled(true)), 8_000))
            device.findObject(By.res(context.packageName, "prompt")).text = ""
            stateUntil("cleared uncertain draft") { it.draftText.isEmpty() }

            val uncertain = send("断线测试")
            stateUntil("unacknowledged prompt marked uncertain") {
                it.outbox?.id == uncertain.text("id") && it.outbox?.status == OutboxStatus.UNCERTAIN
            }
            assertNotNull("Transport must actually reconnect", fixture.opens.poll(12, TimeUnit.SECONDS))
            stateUntil("read-only reconnect preserves uncertainty") { it.connected && it.outbox?.status == OutboxStatus.UNCERTAIN }
            assertNull("Reconnect must not automatically replay work", fixture.work.poll(2, TimeUnit.SECONDS))
            waitText("不确定")
            shot("02-runtime-fixture-errors-uncertain.png")
        } catch (error: Throwable) {
            AcceptanceDevice.failure("runtime-messages", error, scenario)
            throw error
        } finally {
            scenario?.close()
            server.shutdown()
            context.getSharedPreferences("connection-v1", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun fixtureStopClearsQueueBeforeAbortAndDoesNotAbortOnClearFailure() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = RuntimeFixture()
        val server = MockWebServer().apply { dispatcher = fixture }
        var scenario: ActivityScenario<MainActivity>? = null
        lateinit var vm: PocketViewModel
        context.getSharedPreferences("connection-v1", Context.MODE_PRIVATE).edit().clear().commit()
        server.start()
        try {
            AcceptanceDevice.prepare()
            SecureSettings(context).save(ConnectionConfig(server.url("/").toString().trimEnd('/'), "fixture-token"))
            val launched = ActivityScenario.launch(MainActivity::class.java)
            scenario = launched
            launched.onActivity { vm = ViewModelProvider(it).get(PocketViewModel::class.java) }
            awaitState(vm, "stop fixture project discovery") { it.serverReachable }
            launched.onActivity { vm.selectSession("fixture") }
            awaitState(vm, "stop fixture connected") { it.connected && it.model == "fixture-model" }

            // Hold clear_queue's correlated response. Merely enqueueing it must never send abort.
            launched.onActivity { vm.stop(clearQueued = true) }
            val clear = fixture.controls.poll(8, TimeUnit.SECONDS)
            assertNotNull("stop(true) must send clear_queue through PocketApi", clear)
            assertEquals("clear_queue", clear!!.obj("record").text("type"))
            assertNull("abort cannot precede successful clear_queue response", fixture.controls.poll(300, TimeUnit.MILLISECONDS))
            fixture.resolveClear(success = true)
            val abort = fixture.controls.poll(8, TimeUnit.SECONDS)
            assertNotNull("Successful clear_queue must be followed by abort", abort)
            assertEquals("abort", abort!!.obj("record").text("type"))
            assertNotEquals("clear and abort require distinct correlation IDs", clear.text("id"), abort.text("id"))
            awaitState(vm, "successful stop responses consumed") { it.pendingCount == 0 }

            launched.onActivity { vm.stop(clearQueued = true) }
            val failedClear = fixture.controls.poll(8, TimeUnit.SECONDS)
            assertNotNull("Second stop must send clear_queue", failedClear)
            assertEquals("clear_queue", failedClear!!.obj("record").text("type"))
            fixture.resolveClear(success = false)
            awaitState(vm, "failed clear_queue reported without stop") { it.status.contains("清空队列未成功") }
            assertNull("Rejected clear_queue must not trigger abort", fixture.controls.poll(2, TimeUnit.SECONDS))
            assertTrue("Failure should explain that stop did not occur", vm.state.value.status.contains("尚未停止"))
        } catch (error: Throwable) {
            AcceptanceDevice.failure("runtime-stop", error, scenario)
            throw error
        } finally {
            scenario?.close()
            server.shutdown()
            context.getSharedPreferences("connection-v1", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun fixtureRecreationAndNewViewModelRestoreEncryptedUncertainDraftWithoutReplay() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val fixture = RuntimeFixture()
        val server = MockWebServer().apply { dispatcher = fixture }
        val prefs = context.getSharedPreferences("connection-v1", Context.MODE_PRIVATE)
        var scenario: ActivityScenario<MainActivity>? = null
        lateinit var firstVm: PocketViewModel
        val draft = "重建未确认草稿 fixture"
        prefs.edit().clear().commit()
        server.start()
        try {
            AcceptanceDevice.prepare()
            SecureSettings(context).save(ConnectionConfig(server.url("/").toString().trimEnd('/'), "fixture-token"))
            val launched = ActivityScenario.launch(MainActivity::class.java)
            scenario = launched
            launched.onActivity { firstVm = ViewModelProvider(it).get(PocketViewModel::class.java) }
            awaitState(firstVm, "persistence fixture project discovery") { it.serverReachable }
            launched.onActivity { firstVm.selectSession("fixture") }
            awaitState(firstVm, "persistence fixture connected") { it.connected && it.model == "fixture-model" }
            assertTrue("Editor enabled", device.wait(Until.hasObject(By.res(context.packageName, "prompt").enabled(true)), 8_000))
            assertTrue("Send enabled", device.wait(Until.hasObject(By.res(context.packageName, "send").enabled(true)), 8_000))
            device.findObject(By.res(context.packageName, "prompt")).text = draft
            device.findObject(By.res(context.packageName, "send")).click()
            val submitted = fixture.work.poll(8, TimeUnit.SECONDS)
            assertNotNull("Draft must reach fixture over real WebSocket", submitted)
            assertEquals(draft, submitted!!.obj("record").text("message"))
            awaitState(firstVm, "fixture deliberately withholds receipt") {
                it.outbox?.id == submitted.text("id") && it.outbox?.status == OutboxStatus.SENDING && it.draftText == draft
            }

            // Android retains the VM during configuration recreation; the foreground break
            // nevertheless marks a work command with no response as UNCERTAIN, never replayed.
            launched.recreate()
            launched.onActivity { assertSame("Configuration recreate should retain its VM", firstVm, ViewModelProvider(it).get(PocketViewModel::class.java)) }
            awaitState(firstVm, "recreated Activity restores uncertain editor state") {
                it.connected && it.outbox?.id == submitted.text("id") && it.outbox?.status == OutboxStatus.UNCERTAIN && it.draftText == draft
            }
            assertNull("Activity recreate must not resend unacknowledged work", fixture.work.poll(1, TimeUnit.SECONDS))

            // A full close + new launch creates a genuinely new VM and reloads Keystore data.
            launched.close()
            scenario = null
            val saved = SecureSettings(context).loadBundle()
            assertEquals("Draft persisted through encrypted settings", draft, saved.session.draftText)
            assertEquals("Uncertain command ID persisted", submitted.text("id"), saved.session.outbox?.id)
            assertEquals(OutboxStatus.UNCERTAIN.name, saved.session.outbox?.status)
            assertEquals("No plaintext side-channel preferences", setOf("encrypted"), prefs.all.keys)
            val encrypted = requireNotNull(prefs.getString("encrypted", null))
            assertFalse("Encrypted value must not expose the draft", encrypted.contains(draft))
            assertFalse("Encrypted value must not expose fixture credential", encrypted.contains("fixture-token"))

            val relaunched = ActivityScenario.launch(MainActivity::class.java)
            scenario = relaunched
            lateinit var restoredVm: PocketViewModel
            relaunched.onActivity { restoredVm = ViewModelProvider(it).get(PocketViewModel::class.java) }
            assertNotSame("Full relaunch must construct a new VM", firstVm, restoredVm)
            val restored = awaitState(restoredVm, "new VM resumes session but never sends uncertain outbox") {
                it.connected && it.model == "fixture-model" && it.draftText == draft &&
                    it.outbox?.id == submitted.text("id") && it.outbox?.status == OutboxStatus.UNCERTAIN
            }
            assertEquals("Original outbox text restored", draft, restored.outbox?.text)
            assertTrue("Cold launch must resume via REST", fixture.resumes.get() > 0)
            assertNull("New VM must not replay uncertain outbox", fixture.work.poll(2, TimeUnit.SECONDS))
            assertTrue("Restored UI must show uncertainty", device.wait(Until.hasObject(By.textContains("不确定")), 8_000))
            assertTrue("Restored editor must be visible", device.wait(Until.hasObject(By.res(context.packageName, "prompt")), 8_000))
            assertEquals(draft, device.findObject(By.res(context.packageName, "prompt")).text)
            assertFalse("Uncertain editor is locked pending explicit human decision", device.findObject(By.res(context.packageName, "prompt")).isEnabled)
        } catch (error: Throwable) {
            AcceptanceDevice.failure("runtime-recreation", error, scenario)
            throw error
        } finally {
            scenario?.close()
            server.shutdown()
            prefs.edit().clear().commit()
        }
    }

    private fun awaitState(vm: PocketViewModel, description: String, predicate: (UiState) -> Boolean): UiState = try {
        runBlocking { withTimeout(12_000) { vm.state.first(predicate) } }
    } catch (error: Exception) {
        throw AssertionError("Fixture state timeout: $description; ${vm.state.value}", error)
    }

    private class RuntimeFixture : Dispatcher() {
        private val session = "11111111-1111-4111-8111-111111111111"
        private val seq = AtomicLong()
        val creates = AtomicInteger()
        val resumes = AtomicInteger()
        val work = LinkedBlockingQueue<JsonObject>()
        val controls = LinkedBlockingQueue<JsonObject>()
        private val pendingClears = LinkedBlockingQueue<Pair<WebSocket, JsonObject>>()
        val opens = LinkedBlockingQueue<WebSocket>()
        @Volatile private var active: WebSocket? = null
        @Volatile private var busy = false

        private fun record(type: String, fields: JsonObject = buildJsonObject {}) = buildJsonObject {
            put("type", type); fields.forEach { (key, value) -> put(key, value) }
        }
        private fun emit(ws: WebSocket, value: JsonObject, settled: Boolean = !busy) {
            check(ws.send(buildJsonObject {
                put("type", "rpc"); put("sessionId", session); put("seq", seq.incrementAndGet())
                put("settled", settled); put("record", value)
            }.toString())) { "Fixture socket rejected event" }
        }
        private fun message(role: String, text: String, timestamp: Long) = buildJsonObject {
            put("role", role); put("content", text); put("timestamp", timestamp)
        }
        override fun dispatch(request: RecordedRequest): MockResponse {
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            return when {
                request.path == "/health" -> json("""{"status":"ok"}""")
                request.path == "/api/v1/info" -> json("""{"serverVersion":"0.1.1","piVersion":"1.8.0","protocolVersion":1}""")
                request.path == "/api/v1/projects" -> json("""{"projects":[{"id":"fixture","name":"Fixture 项目"}]}""")
                request.path?.startsWith("/api/v1/sessions?") == true -> json("""{"sessions":[{"id":"$session","name":"已有 Fixture 会话","projectId":"fixture"}],"nextCursor":null}""")
                request.path == "/api/v1/sessions" && request.method == "POST" -> {
                    if (parseObject(request.body.readUtf8()).text("resumeSessionId").isBlank()) creates.incrementAndGet() else resumes.incrementAndGet()
                    json("""{"sessionId":"$session","projectId":"fixture"}""")
                }
                request.path?.contains("/history") == true -> json("""{"items":[],"seq":${seq.get()},"nextCursor":null}""")
                request.path?.startsWith("/api/v1/events?") == true -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        active = webSocket
                        webSocket.send("""{"type":"hello","protocolVersion":1,"sessionId":"$session","seq":${seq.get()}}""")
                        opens.offer(webSocket)
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, null)
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val root = parseObject(text)
                        val r = root.obj("record")
                        val type = r.text("type")
                        fun respond(data: JsonObject = buildJsonObject {}, success: Boolean = true, uncertain: Boolean = false) = emit(webSocket, buildJsonObject {
                            put("type", "response"); put("id", root.text("id")); put("command", type); put("success", success); put("data", data)
                            if (uncertain) put("uncertain", true)
                            if (!success) put("error", "fixture-secret-rejection")
                        })
                        when (type) {
                            "get_state" -> respond(buildJsonObject {
                                put("isStreaming", busy); put("model", buildJsonObject { put("id", "fixture-model") })
                            })
                            "get_available_models" -> respond(buildJsonObject {
                                put("models", buildJsonArray { add(buildJsonObject { put("id", "fixture-model"); put("provider", "fixture") }) })
                            })
                            "clear_queue" -> {
                                controls.offer(root)
                                pendingClears.offer(webSocket to root)
                            }
                            "abort" -> {
                                controls.offer(root)
                                respond()
                            }
                            "prompt", "steer", "follow_up" -> {
                                work.offer(root)
                                when (r.text("message")) {
                                    "拒绝测试" -> respond(success = false)
                                    "桥接写入不确定" -> respond(success = false, uncertain = true)
                                    "断线测试" -> webSocket.close(1001, "fixture disconnect before correlated response")
                                    // Keep the transport open with no receipt to test lifecycle uncertainty.
                                    "重建未确认草稿 fixture" -> Unit
                                    "消息生命周期测试" -> {
                                        busy = true
                                        respond(buildJsonObject { put("disposition", "started") })
                                        val user = message("user", "消息生命周期测试", 123L)
                                        emit(webSocket, record("message_start", buildJsonObject { put("message", user) }))
                                        emit(webSocket, record("message_end", buildJsonObject { put("message", user) }))
                                        val assistant = buildJsonObject { put("role", "assistant"); put("timestamp", 124L); put("content", buildJsonArray {}) }
                                        emit(webSocket, record("message_start", buildJsonObject { put("message", assistant) }))
                                        emit(webSocket, record("message_update", buildJsonObject { put("assistantMessageEvent", buildJsonObject { put("type", "text_delta"); put("contentIndex", 0); put("delta", "协议 fixture 回答") }) }))
                                        emit(webSocket, record("message_end", buildJsonObject { put("message", message("assistant", "协议 fixture 回答", 124L)) }))
                                    }
                                    "运行中补充" -> respond(buildJsonObject { put("disposition", "queued") })
                                    "错误可见测试" -> {
                                        respond(buildJsonObject { put("disposition", "started") })
                                        emit(webSocket, record("tool_execution_start", buildJsonObject { put("toolCallId", "fixture-error"); put("toolName", "fixture-tool"); put("args", buildJsonObject {}) }))
                                        emit(webSocket, record("tool_execution_end", buildJsonObject {
                                            put("toolCallId", "fixture-error"); put("toolName", "fixture-tool"); put("isError", true)
                                            put("result", buildJsonObject { put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", "fixture 工具输出") }) }) })
                                        }))
                                        emit(webSocket, record("message_end", buildJsonObject { put("message", buildJsonObject {
                                            put("role", "assistant"); put("timestamp", 125L); put("content", buildJsonArray {})
                                            put("stopReason", "error"); put("errorMessage", "fixture-secret-provider-error")
                                        }) }))
                                        emit(webSocket, record("agent_settled"))
                                    }
                                }
                            }
                            else -> respond()
                        }
                    }
                })
                else -> MockResponse().setResponseCode(404)
            }
        }
        fun resolveClear(success: Boolean) {
            val pending = requireNotNull(pendingClears.poll(8, TimeUnit.SECONDS)) { "No fixture clear_queue awaiting a response" }
            emit(pending.first, buildJsonObject {
                put("type", "response"); put("command", "clear_queue"); put("id", pending.second.text("id")); put("success", success)
                if (success) put("data", buildJsonObject { put("steering", buildJsonArray {}); put("followUp", buildJsonArray {}) })
                else put("error", "fixture-secret-clear-rejection")
            })
        }
        fun finishBusy() {
            busy = false
            emit(requireNotNull(active), record("agent_settled"), settled = true)
        }
    }
}
