package io.github.baliboyish.browsai

import java.net.URLDecoder

/**
 * Pure-Kotlin URL redactor for TrafficGuard request logs.
 *
 * Unlike `android.net.Uri.getQueryParameterNames()`, this never throws
 * `UnsupportedOperationException` on non-hierarchical / opaque URIs such as
 * `about:blank`, `about:srcdoc`, `javascript:...`, `data:...`, `mailto:...`,
 * or `blob:...` — which heavy SPAs and iframes routinely pass to
 * `WebViewClient.shouldOverrideUrlLoading`.
 */
object UrlRedactor {
    private val sensitiveKeys = setOf(
        "token", "access_token", "refresh_token", "id_token",
        "api_key", "apikey", "key", "secret", "password", "auth", "code", "session",
    )

    fun redact(raw: String): String {
        return try {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""

            val colonIdx = trimmed.indexOf(':')
            if (colonIdx <= 0) return trimmed

            val scheme = trimmed.substring(0, colonIdx).lowercase()
            val afterColon = trimmed.substring(colonIdx + 1)

            // Non-hierarchical / opaque URI (no leading "//" after "scheme:")
            if (!afterColon.startsWith("//")) {
                val lower = trimmed.lowercase()
                if (lower == "about:blank" || lower == "about:srcdoc") {
                    return lower
                }
                return "$scheme:[REDACTED]"
            }

            val qIdx = trimmed.indexOf('?')
            if (qIdx < 0) return trimmed

            val hashIdx = trimmed.indexOf('#', startIndex = qIdx + 1)
            val prefix = trimmed.substring(0, qIdx)
            val query = if (hashIdx >= 0) trimmed.substring(qIdx + 1, hashIdx) else trimmed.substring(qIdx + 1)
            val fragment = if (hashIdx >= 0) trimmed.substring(hashIdx) else ""
            if (query.isEmpty()) return trimmed

            var changed = false
            val parts = query.split('&').map { part ->
                val eqIdx = part.indexOf('=')
                val rawKey = if (eqIdx >= 0) part.substring(0, eqIdx) else part
                val decodedKey = try {
                    URLDecoder.decode(rawKey, "UTF-8")
                } catch (_: Exception) {
                    rawKey
                }.lowercase()
                if (decodedKey in sensitiveKeys) {
                    changed = true
                    "$rawKey=REDACTED"
                } else {
                    part
                }
            }
            if (!changed) return trimmed
            "$prefix?${parts.joinToString("&")}$fragment"
        } catch (_: Exception) {
            "[UNPARSEABLE_URL]"
        }
    }
}
