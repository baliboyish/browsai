package io.github.baliboyish.browsai

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.net.InetAddress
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
        val uri = try {
            Uri.parse(raw.trim())
        } catch (_: Exception) {
            return "traffic.blocked_scheme"
        }
        val scheme = uri.scheme?.lowercase() ?: return "traffic.blocked_scheme"
        if (scheme != "http" && scheme != "https") {
            return "traffic.blocked_scheme"
        }

        val host = uri.host?.lowercase()?.trimEnd('.') ?: return "traffic.blocked_scheme"
        if (isPrivateOrInternalHost(host)) {
            return "traffic.blocked_private_ip"
        }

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

    private fun isPrivateOrInternalHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost") ||
            host.endsWith(".local") || host.endsWith(".internal")
        ) {
            return true
        }
        val literal = host.trim('[', ']')
        val addr = try {
            if (literal.matches(Regex("^[0-9.]+$")) || literal.contains(':')) {
                InetAddress.getByName(literal)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } ?: return false

        val bytes = addr.address
        if (bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            return b0 == 0 || b0 == 10 || b0 == 127 ||
                (b0 == 169 && b1 == 254) ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168) ||
                (b0 == 100 && b1 in 64..127) // CGNAT / Tailscale
        }
        return addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress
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
