package io.github.geliya23.pipocket

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI

/** Strict absolute browser targets. Validate before OkHttp's deliberately forgiving normalization. */
data class SafeLink(val url: String, val hostname: String)
object SafeLinks {
    fun parse(raw: String): SafeLink? {
        if (raw.length !in 1..8192 || raw.any { it.isWhitespace() || it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() || it == '\\' }) return null
        if (!raw.startsWith("https://", true) && !raw.startsWith("http://", true)) return null
        // Encoded controls, whitespace and backslashes must not bypass authority/display checks.
        for (match in Regex("%([0-9a-fA-F]{2})").findAll(raw)) {
            val value = match.groupValues[1].toInt(16)
            if (value <= 32 || value == 127 || value == 92) return null
        }
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!uri.isAbsolute || uri.rawAuthority.isNullOrEmpty() || uri.rawUserInfo != null || uri.rawAuthority.contains('@')) return null
        // Percent-encoded authorities are unnecessary/ambiguous. IDNs are canonicalized to ASCII.
        if (uri.rawAuthority.contains('%')) return null
        if (listOfNotNull(uri.path, uri.query, uri.fragment).any { part -> part.any {
            it.isISOControl() || it.isWhitespace() || Character.getType(it) == Character.FORMAT.toInt() || it == '\uFFFD'
        } }) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        if (url.scheme !in setOf("http", "https") || url.host.isBlank() || url.username.isNotEmpty()) return null
        return SafeLink(url.toString(), url.host)
    }
}
