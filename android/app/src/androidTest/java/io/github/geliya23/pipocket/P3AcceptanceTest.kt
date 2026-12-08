package io.github.geliya23.pipocket

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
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
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Real Activity/PocketApi HTTP+WebSocket fixtures. These are NOT Pi/provider inference. */
@RunWith(AndroidJUnit4::class)
class P3AcceptanceTest {
    @Test fun fixtureNativeMarkdownAndAuthenticatedReturnedImageStayInert() = withFixture("p3-render", render = true) { h ->
        h.connect()
        // Text and media need not fit in the same viewport at system body sizes.
        // Scroll the real RecyclerView; never replace UI assertions with fixture/VM state.
        h.scrollMessagesTo(By.textContains("不加载远程图片")) // Wait for the asynchronous native Markdown projection, not raw source.
        h.text("<b>P3 inert HTML</b>")
        h.scenario.onActivity { activity ->
            val views = descendants(activity.window.decorView)
            assertFalse("Markdown must never create a WebView", views.any { it is WebView })
            val body = views.filterIsInstance<TextView>().first { it.text.contains("P3标题") }
            assertFalse("Markdown heading delimiters are rendered, not shown raw", body.text.contains("# P3标题"))
            assertTrue("HTML remains literal inert text", body.text.contains("<b>P3 inert HTML</b>"))
            val spans = body.text as? Spanned
            assertNotNull("Native Markdown uses Android spans", spans)
            assertTrue("Bold formatting is real", spans!!.getSpans(0, spans.length, StyleSpan::class.java).isNotEmpty())
        }
        h.scrollMessagesTo(By.desc("对话图片"))
        assertTrue("Returned native image becomes visible", h.device.wait(Until.hasObject(By.desc("对话图片")), 8_000))
        val media = h.fixture.media.poll(8, TimeUnit.SECONDS)
        assertNotNull("Production image loader must request authenticated media", media)
        assertEquals("Bearer $TOKEN", media!!.getHeader("Authorization"))
        h.scenario.onActivity { activity ->
            val views = descendants(activity.window.decorView)
            assertTrue("Image was decoded into a native ImageView", views.filterIsInstance<ImageView>().any {
                it.contentDescription == "对话图片" && it.visibility == View.VISIBLE && it.drawable != null
            })
            assertFalse("Returned image must never create a WebView", views.any { it is WebView })
        }
        assertNull("Markdown remote image destination must never be fetched", h.fixture.remote.poll(500, TimeUnit.MILLISECONDS))
        assertNull("Rendering cannot send work", h.fixture.work.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test fun fixtureModelInputGateServerThinkingMaxAndNullableUsage() = withFixture("p3-metadata") { h ->
        h.connect()
        h.state("authoritative text-only capability and thinking list") {
            it.selectedModel?.id == "text-model" && it.thinkingLevels == listOf("off", "high", "max") && it.usage != null && !it.usageLoading
        }
        assertFalse("Unsupported thinking level must not enqueue a control", h.onMain { h.vm.setThinkingLevel("xhigh") })
        assertNull("No unsupported control traverses the socket", h.fixture.controls.poll(300, TimeUnit.MILLISECONDS))
        assertTrue("Text model must disable the attachment entry", h.device.wait(Until.hasObject(By.res(h.pkg, "attach").enabled(false)), 8_000))
        // VM preflight must refuse before opening this intentionally non-resolvable content URI.
        h.scenario.onActivity { h.vm.attach(Uri.parse("content://p3-fixture/should-not-open")) }
        h.state("VM text-model input gate") { it.status.contains("不支持图片输入") && !it.uploading }
        assertTrue("Gate preserves attachment state", h.vm.state.value.attachments.isEmpty())
        assertNull("Blocked attach must never upload", h.fixture.uploads.poll(300, TimeUnit.MILLISECONDS))

        h.action("思考深度")
        h.text("思考深度 · 服务器可用档位")
        assertFalse("Unsupported xhigh is absent from authoritative menu", h.device.hasObject(By.text("最高")))
        h.device.findObject(By.text("最大")).click()
        val thinking = h.fixture.controls.poll(8, TimeUnit.SECONDS)
        assertNotNull("Explicit max choice must traverse PocketApi", thinking)
        assertEquals("set_thinking_level", thinking!!.obj("record").text("type"))
        assertEquals("max", thinking.obj("record").text("level"))
        h.state("server confirms max") { it.thinkingLevel == "max" }
        assertTrue("Thinking choice dialog closes before next action", h.device.wait(Until.gone(By.text("思考深度 · 服务器可用档位")), 8_000))

        h.action("查看用量统计")
        h.text("会话用量统计")
        h.text("累计 tokens 未知")
        h.text("累计费用（美元）：未知")
        h.text("未知（压缩后需等待新用量）")
        assertNull("Null total tokens must stay unknown, never zero", h.vm.state.value.usage?.tokens?.total)
        assertNull("Null cost must stay unknown", h.vm.state.value.usage?.cost)
        assertNull("Null context must stay unknown", h.vm.state.value.usage?.context)
        h.button(false)
        assertTrue("Stats dialog closes before model inspection", h.device.wait(Until.gone(By.text("会话用量统计")), 8_000))

        h.device.findObject(By.res(h.pkg, "models")).click()
        h.text("P3视觉模型")
        h.device.findObject(By.textContains("P3视觉模型")).click()
        h.text("模型能力")
        h.text("文字、图片")
        assertNull("Inspecting capabilities must not switch models", h.fixture.controls.poll(300, TimeUnit.MILLISECONDS))
        h.button(true)
        val model = h.fixture.controls.poll(8, TimeUnit.SECONDS)
        assertNotNull("Explicit model confirmation traverses PocketApi", model)
        assertEquals("set_model", model!!.obj("record").text("type"))
        assertEquals("vision-model", model.obj("record").text("modelId"))
        h.state("server confirms image capability") { it.selectedModel?.id == "vision-model" && !it.modelChanging }
        assertTrue("Image model enables attachment entry", h.device.wait(Until.hasObject(By.res(h.pkg, "attach").enabled(true)), 8_000))
        assertNull("Metadata choices cannot submit a prompt", h.fixture.work.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test fun fixtureNamedSearchPaginatesAndHistory409DoesNotMixBranches() = withFixture("p3-history") { h ->
        h.connect()
        h.state("initial named session and branch") { it.historyBranchId == "branch-a" && it.historyCursor == "older-a" && it.sessionName == "P3当前命名会话" }
        h.text("P3当前分支保留内容")
        h.device.findObject(By.res(h.pkg, "sessions")).click()
        h.text("P3工作空间")
        h.device.findObject(By.text("P3工作空间")).click()
        h.text("我的对话")
        val searchSelector = By.desc("搜索会话名称或 ID")
        assertTrue("Session search field is distinct from the underlying prompt", h.device.wait(Until.hasObject(searchSelector), 8_000))
        val search = h.device.findObject(searchSelector)
        assertNotNull("Session search has a real editable field", search)
        search.text = "  P3 命名  "
        h.state("empty scan page with cursor is not a global negative") {
            it.sessionQuery == "p3 命名" && !it.sessionSearchLoading && it.sessions.isEmpty() && it.sessionCursor == "search-next"
        }
        h.text("搜索尚不完整")
        h.text("部分会话名称超过扫描限制")
        h.device.findObject(By.text("继续搜索更多会话")).click()
        h.state("named search next page merged") {
            !it.sessionSearchLoading && it.sessions.any { s -> s.text("name") == "P3 命名目标" } && it.sessionCursor == null
        }
        h.text("P3 命名目标")
        val requests = h.fixture.searches.toList().filter { it.requestUrl?.queryParameter("q") == "p3 命名" }
        assertEquals("Exactly one first page and one continuation", 2, requests.size)
        assertNull(requests[0].requestUrl!!.queryParameter("before"))
        assertEquals("search-next", requests[1].requestUrl!!.queryParameter("before"))
        assertTrue("Search never replaces active conversation", h.vm.state.value.conversation.rows.any { it.text == "P3当前分支保留内容" })
        h.button(false)
        assertTrue("Session dialog closes", h.device.wait(Until.gone(By.text("我的对话")), 8_000))

        h.scenario.onActivity { h.vm.updateDraft("P3分支冲突必须保留草稿") }
        val rows = h.vm.state.value.conversation.rows
        assertTrue("History paging is a real enabled control", h.device.wait(Until.hasObject(By.res(h.pkg, "history").enabled(true)), 8_000))
        h.device.findObject(By.res(h.pkg, "history")).click()
        val request = h.fixture.older.poll(8, TimeUnit.SECONDS)
        assertNotNull("Older history request traverses REST", request)
        assertEquals("older-a", request!!.requestUrl!!.queryParameter("before"))
        assertEquals("branch-a", request.requestUrl!!.queryParameter("branchId"))
        h.state("409 invalidates cursor without merging") { !it.historyLoading && it.historyCursor == null && it.historyNotice.contains("未合并旧页") }
        assertEquals("409 must preserve current branch rows exactly", rows, h.vm.state.value.conversation.rows)
        assertEquals("409 must preserve local draft", "P3分支冲突必须保留草稿", h.vm.state.value.draftText)
        h.text("未合并旧页")
        assertFalse("Conflicting branch canary cannot enter UI", h.device.hasObject(By.textContains("P3错误分支禁止混入")))
        assertNull("Browsing never sends work", h.fixture.work.poll(300, TimeUnit.MILLISECONDS))
    }

    private fun withFixture(name: String, render: Boolean = false, body: (Harness) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = Fixture(render)
        val server = MockWebServer().apply { dispatcher = fixture }
        var scenario: ActivityScenario<MainActivity>? = null
        context.getSharedPreferences("connection-v1", Context.MODE_PRIVATE).edit().clear().commit()
        server.start()
        fixture.origin = server.url("/").toString().trimEnd('/')
        try {
            AcceptanceDevice.prepare()
            SecureSettings(context).save(ConnectionConfig(fixture.origin, TOKEN))
            val launched = ActivityScenario.launch(MainActivity::class.java)
            scenario = launched
            lateinit var vm: PocketViewModel
            launched.onActivity { vm = ViewModelProvider(it).get(PocketViewModel::class.java) }
            body(Harness(launched, vm, fixture, context.packageName, UiDevice.getInstance(instrumentation)))
        } catch (error: Throwable) {
            AcceptanceDevice.failure(name, error, scenario)
            throw error
        } finally {
            scenario?.close()
            server.shutdown()
            context.getSharedPreferences("connection-v1", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private class Harness(val scenario: ActivityScenario<MainActivity>, val vm: PocketViewModel, val fixture: Fixture, val pkg: String, val device: UiDevice) {
        fun state(description: String, predicate: (UiState) -> Boolean): UiState = try {
            runBlocking { withTimeout(12_000) { vm.state.first(predicate) } }
        } catch (error: Exception) { throw AssertionError("P3 fixture timeout: $description; ${vm.state.value}", error) }
        fun connect() {
            state("project discovery") { it.serverReachable }
            scenario.onActivity { vm.selectSession("p3-project") }
            state("real socket and correlated metadata") { it.connected && it.selectedModel?.id == "text-model" && it.modelOptions.size == 2 }
        }
        fun text(value: String) { assertTrue("Missing P3 UI: $value", device.wait(Until.hasObject(By.textContains(value)), 8_000)) }
        fun scrollMessagesTo(selector: BySelector) {
            if (device.wait(Until.hasObject(selector), 1_000)) return
            val messages = By.res(pkg, "messages")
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
            assertTrue("Missing P3 message UI after scrolling: $selector", device.wait(Until.hasObject(selector), 8_000))
        }
        fun action(label: String) {
            assertTrue("Session action entry", device.wait(Until.hasObject(By.res(pkg, "sessionActions")), 8_000))
            device.findObject(By.res(pkg, "sessionActions")).click()
            text(label); device.findObject(By.text(label)).click()
        }
        fun button(positive: Boolean) {
            val selector = By.res("android", if (positive) "button1" else "button2").enabled(true)
            assertTrue("Expected dialog confirmation control", device.wait(Until.hasObject(selector), 8_000))
            device.findObject(selector).click()
        }
        fun <T> onMain(action: () -> T): T {
            var result: T? = null
            scenario.onActivity { result = action() }
            @Suppress("UNCHECKED_CAST") return result as T
        }
    }

    private class Fixture(private val render: Boolean) : Dispatcher() {
        var origin = ""
        private val seq = AtomicLong()
        private var model = "text-model"
        private var thinking = "high"
        val media = LinkedBlockingQueue<RecordedRequest>()
        val remote = LinkedBlockingQueue<RecordedRequest>()
        val uploads = LinkedBlockingQueue<RecordedRequest>()
        val searches = LinkedBlockingQueue<RecordedRequest>()
        val older = LinkedBlockingQueue<RecordedRequest>()
        val controls = LinkedBlockingQueue<JsonObject>()
        val work = LinkedBlockingQueue<JsonObject>()
        private val png: ByteArray = ByteArrayOutputStream().use { output ->
            // Wide/short valid PNG limits media height; the test scrolls text and image independently.
            val bitmap = Bitmap.createBitmap(48, 8, Bitmap.Config.ARGB_8888)
            try { bitmap.eraseColor(android.graphics.Color.BLUE); check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray() }
            finally { bitmap.recycle() }
        }
        private fun model(id: String) = buildJsonObject {
            put("id", id); put("provider", "fixture"); put("name", if (id == "vision-model") "P3视觉模型" else "P3文字模型")
            put("reasoning", true); put("input", buildJsonArray { add("text"); if (id == "vision-model") add("image") })
            put("contextWindow", 128000); put("maxTokens", 8192)
        }
        private fun history() = buildJsonObject {
            put("seq", seq.get()); put("branchId", "branch-a"); put("nextCursor", "older-a")
            // Native Pi JSONL v2/v3 message entry, not a flattened Android-only DTO.
            put("items", buildJsonArray { add(buildJsonObject {
                put("type", "message"); put("id", "p3-current"); put("parentId", JsonNull)
                put("message", buildJsonObject {
                    put("role", "assistant"); put("timestamp", 1_800_000_000_000L); put("stopReason", "stop")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", if (render) "# P3标题\n\n**P3粗体**\n\n<b>P3 inert HTML</b>\n\n![P3远程图]($origin/untrusted-image.png)" else "P3当前分支保留内容")
                        })
                        if (render) add(buildJsonObject { put("type", "image"); put("mediaId", MEDIA_ID); put("mimeType", "image/png"); put("size", png.size) })
                    })
                })
            }) })
        }
        override fun dispatch(request: RecordedRequest): MockResponse {
            fun json(value: JsonObject, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(value.toString())
            fun raw(value: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(value)
            val url = requireNotNull(request.requestUrl)
            return when {
                url.encodedPath == "/health" -> raw("""{"status":"ok"}""")
                // No invented metadata capability flag: thinking authority is the correlated RPC levels response.
                url.encodedPath == "/api/v1/info" -> raw("""{"serverVersion":"0.1.2","piVersion":"1.8.0","protocolVersion":1,"capabilities":["rpc"]}""")
                url.encodedPath == "/api/v1/projects" -> raw("""{"projects":[{"id":"p3-project","name":"P3工作空间"}]}""")
                url.encodedPath == "/api/v1/sessions" && request.method == "POST" -> raw("""{"sessionId":"$SESSION","projectId":"p3-project"}""")
                url.encodedPath == "/api/v1/sessions" -> {
                    searches.offer(request)
                    when {
                        url.queryParameter("q") != "p3 命名" -> raw("""{"sessions":[{"id":"$SESSION","name":"P3当前命名会话","active":true}],"nextCursor":null}""")
                        url.queryParameter("before") == null -> raw("""{"sessions":[],"nextCursor":"search-next","partial":true,"partialReasons":["nameScanLimit"]}""")
                        else -> raw("""{"sessions":[{"id":"33333333-3333-4333-8333-333333333333","name":"P3 命名目标"}],"nextCursor":null}""")
                    }
                }
                url.encodedPath.endsWith("/history") && url.queryParameter("before") != null -> {
                    older.offer(request)
                    json(buildJsonObject { put("error", "history_changed"); put("message", "P3错误分支禁止混入") }, 409)
                }
                url.encodedPath.endsWith("/history") -> json(history())
                url.encodedPath == "/untrusted-image.png" -> { remote.offer(request); MockResponse().setResponseCode(500) }
                url.encodedPath == "/api/v1/media/$MEDIA_ID" -> {
                    media.offer(request)
                    if (request.getHeader("Authorization") != "Bearer $TOKEN") MockResponse().setResponseCode(401)
                    else MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png))
                }
                url.encodedPath == "/api/v1/attachments" -> { uploads.offer(request); MockResponse().setResponseCode(500) }
                url.encodedPath == "/api/v1/events" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"hello","protocolVersion":1,"sessionId":"$SESSION","seq":${seq.get()}}""")
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val envelope = parseObject(text)
                        val record = envelope.obj("record")
                        val type = record.text("type")
                        if (type in setOf("set_model", "set_thinking_level")) controls.offer(envelope)
                        if (type in setOf("prompt", "steer", "follow_up")) work.offer(envelope)
                        val data = when (type) {
                            "get_state" -> buildJsonObject { put("isStreaming", false); put("model", model(model)); put("sessionName", "P3当前命名会话"); put("thinkingLevel", thinking) }
                            "get_available_models" -> buildJsonObject { put("models", buildJsonArray { add(model("text-model")); add(model("vision-model")) }) }
                            "get_available_thinking_levels" -> buildJsonObject { put("levels", buildJsonArray { add("off"); add("high"); add("max") }) }
                            "get_session_stats" -> buildJsonObject {
                                put("userMessages", 2); put("assistantMessages", 1); put("totalMessages", 3)
                                put("tokens", buildJsonObject { put("input", 10); put("total", JsonNull) }); put("cost", JsonNull); put("contextUsage", JsonNull)
                            }
                            "set_model" -> { model = record.text("modelId"); buildJsonObject {} }
                            "set_thinking_level" -> { thinking = record.text("level"); buildJsonObject {} }
                            else -> buildJsonObject {}
                        }
                        synchronized(this@Fixture) {
                            check(webSocket.send(buildJsonObject {
                                put("type", "rpc"); put("sessionId", SESSION); put("seq", seq.incrementAndGet()); put("settled", true)
                                put("record", buildJsonObject { put("type", "response"); put("id", envelope.text("id")); put("command", type); put("success", true); put("data", data) })
                            }.toString()))
                        }
                    }
                })
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    companion object {
        private const val TOKEN = "fixture-p3-token"
        private const val SESSION = "44444444-4444-4444-8444-444444444444"
        private const val MEDIA_ID = "7a4b4ae0-7d85-49b4-932c-20300883889a"
        private fun descendants(root: View): List<View> = buildList {
            fun visit(view: View) { add(view); if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i)) }
            visit(root)
        }
    }
}
