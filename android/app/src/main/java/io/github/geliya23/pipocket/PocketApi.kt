package io.github.geliya23.pipocket

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The single process-wide HTTP pool and WebSocket transport. No logging interceptor or token-bearing URLs. */
class PocketApi {
    val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    @Volatile var config = ConnectionConfig()
    @Volatile private var socket: WebSocket? = null

    private fun request(config: ConnectionConfig, path: String, admin: Boolean, authenticated: Boolean = true): Request.Builder {
        SecureSettings.validateHost(config.host)
        val builder = Request.Builder().url(config.host.trimEnd('/') + path)
        if (authenticated) {
            val token = if (admin) config.adminToken else config.token
            require(token.isNotBlank() && token.all { it.code in 33..126 }) { if (admin) "请先配置有效且独立的 admin token" else "请先配置有效的 connection token" }
            builder.header("Authorization", "Bearer $token")
        }
        return builder
    }
    private fun request(path: String, admin: Boolean): Request.Builder = request(config, path, admin)

    suspend fun health(candidate: ConnectionConfig = config): JsonObject = withContext(Dispatchers.IO) {
        get(candidate, "/health", authenticated = false)
    }
    suspend fun testConnection(candidate: ConnectionConfig = config): ConnectionProbe = withContext(Dispatchers.IO) {
        val normalized = SecureSettings.normalize(candidate)
        SecureSettings.validateConfig(normalized)
        get(normalized, "/health", authenticated = false)
        val info = get(normalized, "/api/v1/info", authenticated = true)
        if (info.long("protocolVersion") != 1L) throw ConnectionErrors.Protocol("服务器协议版本不兼容")
        val projects = get(normalized, "/api/v1/projects", authenticated = true)
        ConnectionProbe(info, projects.array("projects").size)
    }

    private fun get(candidate: ConnectionConfig, path: String, authenticated: Boolean, admin: Boolean = false): JsonObject {
        val builder = request(candidate, path, admin, authenticated)
        return client.newCall(builder.get().build()).execute().use { response -> parseResponse(response) }
    }

    suspend fun rest(path: String, body: JsonObject? = null, admin: Boolean = false): JsonObject = withContext(Dispatchers.IO) {
        restWith(config, path, body, admin)
    }
    suspend fun restWith(candidate: ConnectionConfig, path: String, body: JsonObject? = null, admin: Boolean = false): JsonObject = withContext(Dispatchers.IO) {
        val builder = request(candidate, path, admin)
        if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
        client.newCall(builder.build()).execute().use { response -> parseResponse(response) }
    }

    private fun parseResponse(response: Response): JsonObject {
        if (!response.isSuccessful) {
            // Status remains authoritative even for an empty, oversized or non-JSON error body.
            // Only fixed public error codes survive; never retain arbitrary server diagnostics.
            val code = runCatching {
                parseObject(readBounded(response, 32 * 1024).toString(Charsets.UTF_8)).obj("error").text("code")
            }.getOrNull()?.takeIf { it in setOf("session_index_limit", "history_changed") }
            throw ConnectionErrors.Http(response.code, code)
        }
        val raw = try { readBounded(response, 2 * 1024 * 1024).toString(Charsets.UTF_8) }
        catch (_: IllegalArgumentException) { throw ConnectionErrors.Protocol("服务器响应格式无法识别") }
        return try { parseObject(raw) }
        catch (_: IllegalArgumentException) { throw ConnectionErrors.Protocol("服务器响应格式无法识别") }
        catch (_: IllegalStateException) { throw ConnectionErrors.Protocol("服务器响应格式无法识别") }
    }

    /** Only authenticated same-origin opaque references are downloadable. No URLs from content. */
    suspend fun loadMedia(ref: MediaRef): ByteArray = withContext(Dispatchers.IO) {
        require(MediaProtocol.valid(ref)) { "服务器图片元数据不匹配" }
        val candidate = config
        val call = client.newCall(request(candidate, "/api/v1/media/${ref.mediaId}", false).get().build())
        // Closing a row/background cancellation also stops a blocked network read.
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { continuation.resumeWith(Result.failure(e)) }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            if (!it.isSuccessful) throw ConnectionErrors.Http(it.code)
                            val mime = it.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)
                            require(mime == ref.mimeType) { "服务器图片元数据不匹配" }
                            val bytes = readBounded(it, MediaProtocol.MAX_BYTES.toInt())
                            require(bytes.size.toLong() == ref.size && mediaMime(bytes) == ref.mimeType) { "服务器图片元数据不匹配" }
                            bytes
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
        }
    }

    suspend fun upload(bytes: ByteArray): JsonObject = withContext(Dispatchers.IO) {
        require(bytes.size <= 4 * 1024 * 1024) { "图片大小超过 4 MiB 限制" }
        client.newCall(request("/api/v1/attachments", false).header("X-Filename", "image.jpg")
            .post(bytes.toRequestBody("image/jpeg".toMediaType())).build()).execute().use { response ->
            if (!response.isSuccessful) throw ConnectionErrors.Http(response.code)
            try { parseObject(readBounded(response, 32768).toString(Charsets.UTF_8)) }
            catch (_: IllegalArgumentException) { throw ConnectionErrors.Protocol("图片上传响应格式无法识别") }
            catch (_: IllegalStateException) { throw ConnectionErrors.Protocol("图片上传响应格式无法识别") }
        }
    }

    fun open(sessionId: String, since: Long, onEvent: (JsonObject) -> Unit, onClosed: (String) -> Unit) {
        disconnect()
        val path = "/api/v1/events".toHttpPathQuery("sessionId", sessionId, "since", since.toString())
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (socket !== webSocket) return
                if (text.length > 512 * 1024 || text.toByteArray(Charsets.UTF_8).size > 512 * 1024) { webSocket.cancel(); closeWith(webSocket, onClosed, "服务器消息超过大小限制") ; return }
                try { onEvent(parseObject(text)) }
                catch (_: Exception) { webSocket.cancel(); closeWith(webSocket, onClosed, "服务器发送了无法识别的 WebSocket 消息") }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closeWith(webSocket, onClosed, ConnectionErrors.describe(ConnectionErrors.WebSocket(code))) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val failure = response?.code?.let { code -> ConnectionErrors.WebSocket(code, ConnectionErrors.Http(code)) }
                    ?: ConnectionErrors.WebSocket(null, t)
                closeWith(webSocket, onClosed, ConnectionErrors.describe(failure))
            }
        }
        socket = client.newWebSocket(request(path, false).build(), listener)
    }

    private fun closeWith(webSocket: WebSocket, callback: (String) -> Unit, reason: String) {
        if (socket === webSocket) { socket = null; callback(reason) }
    }

    fun send(record: JsonObject, attachments: List<String> = emptyList(), id: String = java.util.UUID.randomUUID().toString()): String {
        require(id.isNotBlank() && id.length <= 128) { "无效的命令编号" }
        val command = buildJsonObject { put("type", "rpc"); put("id", id); put("record", record); if (attachments.isNotEmpty()) put("attachmentIds", JsonArray(attachments.map(::JsonPrimitive))) }
        val ws = socket ?: throw IOException("会话尚未连接，消息未发送")
        require(ws.queueSize() < 256 * 1024) { "连接拥塞，请等待发送队列清空" }
        check(ws.send(command.toString())) { "连接已关闭，消息是否接受未知；请先检查历史，不要自动重发" }
        return id
    }
    /** Dedicated non-RPC channel. A successful send only queues bytes; it is never retried. */
    fun sendExtensionUiResponse(requestId: String, response: JsonObject, id: String): String =
        queueExtensionUiResponse(socket, requestId, response, id)
    fun disconnect() { val previous = socket; socket = null; previous?.close(1000, "Leaving foreground") }
    fun close() { disconnect(); client.dispatcher.cancelAll(); client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
    companion object {
        internal fun mediaMime(bytes: ByteArray): String? = when {
            bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) -> "image/png"
            bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> "image/jpeg"
            bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
            else -> null
        }
        fun readBounded(response: Response, max: Int): ByteArray {
            val body = response.body ?: throw IOException("服务器返回空响应")
            require(body.contentLength() <= max) { "服务器响应超过大小限制" }
            body.byteStream().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) { val n = input.read(buffer); if (n < 0) break; require(out.size() + n <= max) { "服务器响应超过大小限制" }; out.write(buffer, 0, n) }
                return out.toByteArray()
            }
        }
        fun query(path: String, vararg args: String): String = path.toHttpPathQuery(*args)
    }
}

/** Proven local refusal before WebSocket.send; safe for an explicit manual retry, never automatic. */
internal class ExtensionUiNotQueued : IOException("扩展回复未发送，可手动重试")

/** Shared production/test seam. Only the two pre-send checks may produce NotQueued. */
internal fun queueExtensionUiResponse(socket: WebSocket?, requestId: String, response: JsonObject, id: String): String {
    require(requestId.isNotBlank() && requestId.length <= 128)
    require(java.util.UUID.fromString(id).toString() == id)
    val ws = socket ?: throw ExtensionUiNotQueued()
    if (ws.queueSize() >= 256 * 1024) throw ExtensionUiNotQueued()
    val envelope = buildJsonObject {
        put("type", "extension_ui_response"); put("id", id); put("requestId", requestId); put("response", response)
    }
    // A false return or exception once send was invoked is deliberately NOT NotQueued.
    check(ws.send(envelope.toString())) { "扩展回复传输不确定" }
    return id
}

data class ConnectionProbe(val info: JsonObject, val projectCount: Int)

private fun String.toHttpPathQuery(vararg pairs: String): String {
    val builder = ("https://localhost" + this).toHttpUrl().newBuilder()
    pairs.toList().chunked(2).forEach { builder.addQueryParameter(it[0], it[1]) }
    val url = builder.build()
    return url.encodedPath + "?" + url.encodedQuery
}
