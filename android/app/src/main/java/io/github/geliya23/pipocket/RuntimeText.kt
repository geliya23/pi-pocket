package io.github.geliya23.pipocket

/**
 * User-facing text for upstream/runtime failures.  Raw provider strings are deliberately
 * treated as opaque: they may contain prompts, credentials, URLs or implementation details.
 */
object RuntimeText {
    fun providerError(stopReason: String?, errorMessage: String?): String? {
        val reason = stopReason.orEmpty().trim().lowercase()
        val error = errorMessage.orEmpty().trim().lowercase()
        if (reason.isBlank() && error.isBlank()) return null
        return when {
            reason == "aborted" || reason == "cancelled" || reason == "canceled" -> "回复已停止。"
            reason == "length" -> "回复因长度限制提前结束。"
            reason == "deferred" -> "回复已暂缓，请稍后继续。"
            reason == "error" && error.containsAny("auth", "unauthor", "forbidden", "401", "403", "invalid api key", "api key invalid") ->
                "提供商认证失败，请检查连接配置。"
            reason == "error" && error.containsAny("quota", "billing", "credit", "rate limit", "429") ->
                "提供商额度或频率受限，请稍后重试。"
            reason == "error" && error.containsAny("timeout", "timed out", "network", "connection", "unreachable", "503", "529") ->
                "提供商暂时不可达，请稍后重试。"
            reason == "error" || error.isNotBlank() -> "提供商暂时无法完成回复，请稍后重试。"
            else -> null
        }
    }

    fun retry(attempt: Long, maxAttempts: Long, success: Boolean? = null): String = when (success) {
        true -> "重试完成。"
        false -> "重试失败，请稍后再试。"
        null -> if (maxAttempts > 0) "正在重试（第${attempt.coerceAtLeast(1)}次/最多${maxAttempts}次）…" else "正在重试…"
    }

    private fun String.containsAny(vararg needles: String): Boolean = needles.any { contains(it) }
}
