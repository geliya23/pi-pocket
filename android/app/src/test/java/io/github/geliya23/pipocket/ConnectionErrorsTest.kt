package io.github.geliya23.pipocket

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class ConnectionErrorsTest {
    @Test fun classifiesHttpStatusesWithoutEchoingDetails() {
        assertTrue(ConnectionErrors.describe(ConnectionErrors.Http(401)).contains("401"))
        assertTrue(ConnectionErrors.describe(ConnectionErrors.WebSocket(525)).contains("525"))
        assertTrue(ConnectionErrors.describe(ConnectionErrors.Http(500)).contains("服务器暂时不可用"))
        assertFalse(ConnectionErrors.describe(ConnectionErrors.Http(401)).contains("secret"))
    }

    @Test fun classifiesWrappedDnsAndTlsFailures() {
        assertTrue(ConnectionErrors.describe(RuntimeException("wrapper", UnknownHostException("secret.example"))).contains("DNS"))
        assertTrue(ConnectionErrors.describe(RuntimeException("wrapper", SSLHandshakeException("certificate details"))).contains("TLS"))
        assertFalse(ConnectionErrors.describe(RuntimeException("wrapper", SSLHandshakeException("https://secret.example/token"))).contains("secret.example"))
    }

    @Test fun malformedJsonIsDifferentFromProtocolVersion() {
        assertTrue(ConnectionErrors.describe(ConnectionErrors.Protocol("服务器响应格式无法识别")).contains("响应格式"))
        assertTrue(ConnectionErrors.describe(ConnectionErrors.Protocol("服务器协议版本不兼容")).contains("协议不兼容"))
    }

    @Test fun preservesKnownLocalAdviceButNeverEchoesMalformedUrls() {
        assertTrue(ConnectionErrors.describe(IllegalStateException("会话尚未连接，消息未发送")).contains("消息未发送"))
        assertTrue(ConnectionErrors.describe(IllegalArgumentException("请填写连接令牌，不含空格或 Bearer 前缀。")).contains("连接令牌"))
        val invalid = java.net.URISyntaxException("https://private.example/secret-token value", "invalid URI")
        assertTrue(ConnectionErrors.describe(invalid).contains("地址格式"))
        assertFalse(ConnectionErrors.describe(invalid).contains("secret-token"))
        assertFalse(ConnectionErrors.describe(IllegalArgumentException("Base URL secret-token")).contains("secret-token"))
    }

    @Test fun validatesOriginAndRejectsPathsOrRemoteHttp() {
        SecureSettings.validateHost("https://pi-pocket.finchina.qzz.io")
        listOf("https://pi-pocket.finchina.qzz.io/api", "https://pi-pocket.finchina.qzz.io?x=1", "http://example.com", "not a uri").forEach {
            try { SecureSettings.validateHost(it); throw AssertionError("accepted invalid host") } catch (_: Exception) { }
        }
    }
}
