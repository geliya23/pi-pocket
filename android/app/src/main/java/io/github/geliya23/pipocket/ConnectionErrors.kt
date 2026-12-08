package io.github.geliya23.pipocket

import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** Safe, user-facing network diagnostics. Never includes URLs, headers, tokens, or response bodies. */
object ConnectionErrors {
    class Http(val code: Int, val errorCode: String? = null) : IOException("HTTP $code")
    class WebSocket(val code: Int? = null, val failure: Throwable? = null) : IOException("WebSocket failure")
    class Protocol(message: String) : IOException(message)

    fun describe(error: Throwable): String {
        // Inspect the complete cause chain: TLS exceptions are often wrapped by OkHttp.
        if (error is WebSocket) return webSocket(error.code, error.failure)
        findCause(error, Http::class.java)?.let {
            if (it.errorCode == "session_index_limit") return "会话目录超过安全扫描上限（422）：请在服务端整理或归档旧会话后重试"
            if (it.errorCode == "history_changed") return "会话分支或记录已变化：当前记录未混入旧页，请同步最新历史"
            return http(it.code)
        }
        findCause(error, Protocol::class.java)?.let { return protocol(it.message) }
        if (findCause(error, UnknownHostException::class.java) != null) return "无法解析服务器域名：请检查手机 DNS、网络或 VPN 设置"
        if (findCause(error, SSLHandshakeException::class.java) != null || findCause(error, SSLPeerUnverifiedException::class.java) != null) return "TLS 证书校验失败：请确认使用官方 HTTPS 域名，不要关闭证书校验"
        if (findCause(error, SSLException::class.java) != null) return "TLS 安全连接失败：请检查手机时间、网络拦截和服务器证书"
        if (findCause(error, SocketTimeoutException::class.java) != null) return "网络请求超时：请检查 Wi‑Fi/移动数据信号后重试"
        if (findCause(error, ConnectException::class.java) != null) return "无法连接服务器：请检查网络、Cloudflare Tunnel 和服务器状态"
        if (findCause(error, SocketException::class.java) != null) return "网络连接被中断：请检查网络切换、VPN 或防火墙后重试"
        if (findCause(error, java.net.URISyntaxException::class.java) != null) return "服务器地址格式无效：请输入完整 HTTPS 地址，不要包含空格、路径或令牌"
        localMessages[error.message]?.let { return it }
        if (findCause(error, IOException::class.java) != null) return "网络连接失败：请检查网络和服务器状态后重试"
        return chineseArgument(error.message)
    }

    private fun protocol(message: String?): String = if (message?.contains("响应格式") == true || message?.contains("JSON", true) == true)
        "服务器响应格式无法识别：请确认 Base URL 指向 Pi Pocket 服务，而不是登录页或代理错误页"
    else "协议不兼容：请更新手机应用或服务器后重试"

    private fun http(code: Int): String = when (code) {
        401 -> "认证失败（401）：请确认填写的是正确的 connection token"
        403 -> "访问被拒绝（403）：请检查 connection token、Cloudflare 访问规则或权限"
        404 -> "服务器路径不存在（404）：Base URL 应填写 HTTPS origin，不要追加 /api 或 WebSocket 路径"
        409 -> "服务器状态冲突（409）：会话或任务正在变化，请稍后重试"
        429 -> "请求过于频繁（429）：请稍后再试"
        in 500..599 -> "服务器暂时不可用（$code）：请检查服务端和 Cloudflare Tunnel 状态"
        in 300..399 -> "服务器返回了重定向（$code）：请使用官方 HTTPS Base URL，不要使用旧地址"
        else -> "服务器请求失败（HTTP $code）：请检查 Base URL 和服务端状态"
    }

    private fun webSocket(code: Int?, failure: Throwable?): String {
        // OkHttp reports an HTTP response code through onFailure when upgrade is rejected.
        if (code != null && code in 300..599) return http(code)
        if (code != null) return when (code) {
            1000 -> "会话连接已正常关闭：点击连接状态重新连接"
            1001 -> "会话连接被服务端或网络关闭：请检查网络后重试"
            1002, 1003 -> "WebSocket 协议不兼容：请更新手机应用或服务器"
            1008 -> "WebSocket 访问被拒绝（策略或认证失败）：请检查 connection token 和服务端规则"
            1011 -> "服务器 WebSocket 内部错误：请检查服务端日志和 Tunnel 状态"
            else -> "WebSocket 连接关闭（代码 $code）：请检查网络和服务器状态"
        }
        return failure?.let(::describe) ?: "WebSocket 连接失败：请检查网络、TLS 和 connection token"
    }

    // Exact matches only: never expose arbitrary exception text, even if it starts with a friendly label.
    private val localMessages: Map<String, String> = listOf(
        "请填写连接令牌，不含空格或 Bearer 前缀。",
        "管理员令牌必须与连接令牌不同，且不含空格。",
        "远程服务器必须使用 HTTPS；HTTP 仅允许 localhost 开发地址",
        "保存的连接配置损坏，请重新输入", "无法保存连接配置",
        "会话尚未连接，消息未发送", "连接拥塞，请等待发送队列清空",
        "连接已关闭，消息是否接受未知；请先检查历史，不要自动重发",
        "请等待 Pi 空闲后再浏览更早历史", "未确认命令过多，请重新连接并检查历史",
        "请等待图片上传完成", "每条提示最多四张图片", "不支持的图片",
        "图片大小超过 4 MiB 限制", "图片仍超过 4 MiB 限制",
        "会话已改变，图片未附加", "会话已改变，已上传图片未附加", "服务器图片元数据不匹配"
    ).associateWith { it } + mapOf(
        "Connection token 必须非空且为可打印字符（不要包含 Bearer 前缀）" to "连接令牌不能为空，且不能包含空格或 Bearer 前缀",
        "Admin token 必须为可打印字符" to "管理员令牌不能包含空格或不可见字符",
        "Admin token 必须与 connection token 不同" to "管理员令牌必须与连接令牌不同",
        "Base URL 必须是 origin，不能包含路径、查询参数或凭据" to "服务器地址只填 HTTPS 域名和端口，不要追加路径、查询参数或令牌",
        "Base URL 不能为空" to "服务器地址不能为空，请输入完整 HTTPS 地址",
        "图片仅支持 Prompt" to "带图片时请选择「普通消息」发送",
        "At most four images per prompt" to "每条消息最多添加四张图片",
        "Each resized image must be between 1 byte and 4 MiB" to "处理后的每张图片须在 1 字节至 4 MiB 之间",
        "Combined resized images exceed 4 MiB per prompt. Remove pending images or choose smaller images." to "图片合计超过 4 MiB，请移除部分图片或选择更小的图片"
    )

    private fun chineseArgument(message: String?): String {
        return when {
            message?.contains("Unsupported server protocol", true) == true || message?.contains("Unsupported WebSocket protocol", true) == true || message?.contains("协议版本", true) == true -> "协议不兼容：请更新手机应用或服务器"
            message?.contains("token", true) == true -> "令牌无效：请重新输入 connection token（不要包含 Bearer 前缀）"
            message?.contains("host", true) == true || message?.contains("origin", true) == true -> "Base URL 无效：请输入 HTTPS origin，不要追加路径"
            message?.contains("Disconnected", true) == true -> "会话尚未连接：请等待连接成功后重试"
            else -> "操作失败：请检查输入和服务器状态后重试"
        }
    }

    private fun <T : Throwable> findCause(error: Throwable, type: Class<T>): T? {
        var current: Throwable? = error
        while (current != null) {
            if (type.isInstance(current)) return type.cast(current)
            current = current.cause
        }
        return null
    }
}
