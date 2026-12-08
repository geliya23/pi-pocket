package io.github.geliya23.pipocket

import org.junit.Assert.*
import org.junit.Test

class RuntimeTextTest {
    @Test fun genericTokenMentionIsNotAnAuthenticationFailure() {
        assertEquals("提供商暂时无法完成回复，请稍后重试。", RuntimeText.providerError("error", "token stream parsing failed"))
    }

    @Test fun specificFailuresStayClassifiedWithoutEchoingDiagnostics() {
        listOf("401 unauthorized", "403 forbidden", "invalid api key").forEach {
            assertEquals("提供商认证失败，请检查连接配置。", RuntimeText.providerError("error", it))
        }
        assertEquals("提供商额度或频率受限，请稍后重试。", RuntimeText.providerError("error", "429 rate limit"))
        assertEquals("提供商暂时不可达，请稍后重试。", RuntimeText.providerError("error", "network timeout"))
        assertEquals("回复已停止。", RuntimeText.providerError("aborted", "internal detail"))
        assertNull(RuntimeText.providerError("stop", null))
    }
}
