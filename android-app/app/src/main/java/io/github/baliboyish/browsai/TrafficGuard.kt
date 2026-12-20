package io.github.baliboyish.browsai

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList

data class TrafficLogEntry(
    val timestampMs: Long,
    val method: String,
    val url: String,
    val blockedReason: String? = null,
)

/**
 * WebView-side MCP Traffic Sandbox. Mirrors tsfunnel/traffic_policy.go so
 * blocked schemes, loopback/private LAN/Tailscale IPs, and owner blocklist
 * rules are enforced on top-level navigation AND subresources/fetch/XHR.
 */
class TrafficGuard(
    private val maxLogEntries: Int = 200,
) : WebViewClient() {

    enum class Mode { OPEN_WITH_GUARD, ALLOWLIST_ONLY }

    @Volatile var mode: Mode = Mode.OPEN_WITH_GUARD
    @Volatile var blocklist: Set<String> = emptySet()
    @Volatile var allowlist: Set<String> = emptySet()

    private val entries = CopyOnWriteArrayList<TrafficLogEntry>()

    fun recentLogs(limit: Int = 50, onlyBlocked: Boolean = false): List<TrafficLogEntry> {
        val filtered = if (onlyBlocked) entries.filter { it.blockedReason != null } else entries.toList()
        return filtered.takeLast(limit.coerceIn(1, maxLogEntries))
    }

    fun checkUrl(raw: String): String? {
        // Scheme + loopback/private/reserved IP guard (pure Kotlin, no DNS lookup).
        val reason = HostPolicy.checkUrl(raw)
        if (reason != null) return reason

        // Host for blocklist / allowlist (Uri.parse does not perform DNS lookup).
        val uri = try {
            Uri.parse(raw.trim())
        } catch (_: Exception) {
            return "traffic.blocked_scheme"
        }
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return "traffic.blocked_scheme"

        if (blocklist.any { hostMatches(host, it) }) {
            return "traffic.blocked_domain"
        }
        if (mode == Mode.ALLOWLIST_ONLY && allowlist.none { hostMatches(host, it) }) {
            return "traffic.not_in_allowlist"
        }
        return null
    }

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        val url = request?.url?.toString() ?: return true
        val reason = checkUrl(url)
        record(request.method ?: "GET", url, reason)
        return reason != null
    }

    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
        val url = request?.url?.toString() ?: return null
        val reason = checkUrl(url)
        record(request.method ?: "GET", url, reason)
        if (reason != null) {
            return WebResourceResponse(
                "text/plain",
                "utf-8",
                403,
                "Blocked by BrowsAI Traffic Sandbox",
                emptyMap(),
                ByteArrayInputStream("Blocked: $reason".toByteArray()),
            )
        }
        return null
    }

    private fun record(method: String, rawUrl: String, blockedReason: String?) {
        entries.add(
            TrafficLogEntry(
                timestampMs = System.currentTimeMillis(),
                method = method,
                url = redactUrl(rawUrl),
                blockedReason = blockedReason,
            ),
        )
        while (entries.size > maxLogEntries) {
            entries.removeAt(0)
        }
    }

    private fun hostMatches(host: String, pattern: String): Boolean {
        val p = pattern.lowercase().trim().trimEnd('.')
        if (p.isEmpty()) return false
        return if (p.startsWith("*.")) {
            val base = p.removePrefix("*.")
            host == base || host.endsWith(".$base")
        } else {
            host == p || host.endsWith(".$p")
        }
    }

    private fun redactUrl(raw: String): String {
        val uri = try {
            Uri.parse(raw)
        } catch (_: Exception) {
            return raw
        }
        val keys = uri.queryParameterNames ?: return raw
        val sensitive = setOf(
            "token", "access_token", "refresh_token", "id_token",
            "api_key", "apikey", "key", "secret", "password", "auth", "code", "session",
        )
        if (keys.none { it.lowercase() in sensitive }) return raw
        val builder = uri.buildUpon().clearQuery()
        for (k in keys) {
            val v = if (k.lowercase() in sensitive) "REDACTED" else uri.getQueryParameter(k)
            builder.appendQueryParameter(k, v)
        }
        return builder.build().toString()
    }
}
