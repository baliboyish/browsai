package io.github.baliboyish.browsai

import java.net.URI

/**
 * URL hygiene for persisted browser tabs.
 *
 * Only http/https URLs are kept, and anything that looks like a credential
 * (userinfo, fragment, sensitive query parameters) is stripped before the
 * URL touches disk. Session cookies stay in the WebView cookie store, which
 * already survives process death; the persisted tab list only needs enough
 * to reopen the same pages.
 */
object BrowserTabStore {
    private val sensitiveQueryKeys = setOf(
        "token", "access_token", "refresh_token", "id_token",
        "api_key", "apikey", "key", "secret", "password", "auth", "code", "session",
    )

    /** Returns a persistable URL, or "" when [raw] must not be restored. */
    fun sanitizeUrlForPersistence(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "about:blank") return ""
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return ""
        }
        val scheme = uri.scheme?.lowercase() ?: return ""
        if (scheme != "http" && scheme != "https") return ""
        val host = uri.host ?: return ""
        val authority = buildString {
            if (host.contains(':')) append('[').append(host).append(']') else append(host)
            if (uri.port != -1) append(':').append(uri.port)
        }
        val query = uri.rawQuery
            ?.split('&')
            ?.filter { part ->
                val key = part.substringBefore('=').lowercase()
                key.isNotEmpty() && key !in sensitiveQueryKeys
            }
            ?.joinToString("&")
            ?.takeIf { it.isNotEmpty() }
        return buildString {
            append(scheme).append("://").append(authority)
            append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
            if (query != null) append('?').append(query)
        }
    }
}
