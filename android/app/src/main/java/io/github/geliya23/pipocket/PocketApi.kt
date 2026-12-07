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
    private var socket: WebSocket? = null
    private fun request(path: String, admin: Boolean): Request.Builder {
        SecureSettings.validateHost(config.host)
        val token = if (admin) config.adminToken else config.token
        require(token.isNotBlank() && token.all { it.code in 33..126 }) { if (admin) "Configure a valid separate admin token first" else "Configure a valid connection token first" }
        return Request.Builder().url(config.host.trimEnd('/') + path).header("Authorization", "Bearer $token")
    }
    suspend fun rest(path: String, body: JsonObject? = null, admin: Boolean = false): JsonObject = withContext(Dispatchers.IO) {
        val builder = request(path, admin)
        if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}: request rejected")
            parseObject(readBounded(response, 2 * 1024 * 1024).toString(Charsets.UTF_8))
        }
    }
    suspend fun upload(bytes: ByteArray): JsonObject = withContext(Dispatchers.IO) {
        require(bytes.size <= 4 * 1024 * 1024)
        client.newCall(request("/api/v1/attachments", false).header("X-Filename", "image.jpg")
            .post(bytes.toRequestBody("image/jpeg".toMediaType())).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Image upload rejected (HTTP ${response.code})")
            parseObject(readBounded(response, 32768).toString(Charsets.UTF_8))
        }
    }
    fun open(sessionId: String, since: Long, onEvent: (JsonObject) -> Unit, onClosed: () -> Unit) {
        disconnect()
        val path = "/api/v1/events".toHttpPathQuery("sessionId", sessionId, "since", since.toString())
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (socket !== webSocket) return
                if (text.length > 512 * 1024) { webSocket.cancel(); onClosed(); return }
                try { onEvent(parseObject(text)) } catch (_: Exception) { webSocket.cancel(); onClosed() }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (socket === webSocket) { socket = null; onClosed() } }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { if (socket === webSocket) { socket = null; onClosed() } }
        }
        socket = client.newWebSocket(request(path, false).build(), listener)
    }
    fun send(record: JsonObject, attachments: List<String> = emptyList()): String {
        val id = java.util.UUID.randomUUID().toString()
        val command = buildJsonObject { put("type", "rpc"); put("id", id); put("record", record); if (attachments.isNotEmpty()) put("attachmentIds", JsonArray(attachments.map(::JsonPrimitive))) }
        val ws = socket ?: throw IOException("Disconnected — message was not sent")
        require(ws.queueSize() < 256 * 1024) { "Connection congested; wait before sending" }
        check(ws.send(command.toString())) { "Connection closed; acceptance is unknown. Do not automatically resend." }
        return id
    }
    fun disconnect() { val previous = socket; socket = null; previous?.close(1000, "Leaving foreground") }
    fun close() { disconnect(); client.dispatcher.cancelAll(); client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
    companion object {
        fun readBounded(response: Response, max: Int): ByteArray {
            val body = response.body ?: throw IOException("Empty response")
            require(body.contentLength() <= max) { "Response exceeds limit" }
            body.byteStream().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) { val n = input.read(buffer); if (n < 0) break; require(out.size() + n <= max) { "Response exceeds limit" }; out.write(buffer, 0, n) }
                return out.toByteArray()
            }
        }
        fun query(path: String, vararg args: String): String = path.toHttpPathQuery(*args)
    }
}
private fun String.toHttpPathQuery(vararg pairs: String): String {
    val builder = ("https://localhost" + this).toHttpUrl().newBuilder()
    pairs.toList().chunked(2).forEach { builder.addQueryParameter(it[0], it[1]) }
    val url = builder.build()
    return url.encodedPath + "?" + url.encodedQuery
}
