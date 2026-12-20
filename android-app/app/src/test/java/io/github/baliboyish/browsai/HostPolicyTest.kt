package io.github.baliboyish.browsai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Shared traffic-sandbox test vectors (contract/traffic-vectors.json).
 * Mirrors tsfunnel/TrafficPolicyTest.TestSharedTrafficVectors so the Go
 * and Kotlin guards enforce identical SSRF/private-IP rules without any
 * DNS lookup (HostPolicy is pure Kotlin, no java.net.InetAddress).
 */
class HostPolicyTest {

    private data class Vector(val url: String, val allowed: Boolean, val category: String)

    @Test
    fun sharedTrafficVectorsMatch() {
        val vectors = loadVectors()
        assertTrue("traffic-vectors.json contains no vectors", vectors.isNotEmpty())
        for (v in vectors) {
            val allowed = HostPolicy.checkUrl(v.url) == null
            assertEquals("URL ${v.url} (${v.category})", v.allowed, allowed)
        }
    }

    @Test
    private fun canonicalIPv4MatchesGo() {
        // Obfuscated loopback forms must all resolve to 127.0.0.1 and be blocked.
        val loopbacks = listOf(
            "0x7f.1", "0x7f000001", "0177.0.0.1", "2130706433", "127.1"
        )
        for (host in loopbacks) {
            assertTrue("expected $host to be blocked as loopback", HostPolicy.isBlockedHost(host))
        }
        // Public addresses must not be blocked by the IP guard.
        val publics = listOf("example.com", "1.1.1.1", "8.8.8.8")
        for (host in publics) {
            assertTrue("expected $host to NOT be blocked", !HostPolicy.isBlockedHost(host))
        }
    }

    private fun loadVectors(): List<Vector> {
        val candidates = listOf(
            File("../../contract/traffic-vectors.json"),
            File("../contract/traffic-vectors.json"),
            File("contract/traffic-vectors.json"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("contract/traffic-vectors.json not found on classpath-relative path")
        val text = file.readText()
        val vectors = mutableListOf<Vector>()
        // Extract the contents of the top-level "vectors" array.
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start < 0 || end <= start) return vectors
        val inner = text.substring(start + 1, end)
        // Split on object boundaries: "}, {" between items.
        val items = inner.split("}, {")
        for (item in items) {
            val clean = item.removeSurrounding("{", "}")
            val url = extractString(clean, "url")
            val allowed = extractBool(clean, "allowed")
            val category = extractString(clean, "category")
            if (url.isNotEmpty()) {
                vectors.add(Vector(url, allowed, category))
            }
        }
        return vectors
    }

    private fun extractString(obj: String, key: String): String {
        val regex = Regex("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"")
        return regex.find(obj)?.groupValues?.getOrElse(1) { "" } ?: ""
    }

    private fun extractBool(obj: String, key: String): Boolean {
        val regex = Regex("\"" + key + "\"\\s*:\\s*(true|false)")
        return regex.find(obj)?.groupValues?.getOrElse(1) { "false" } == "true"
    }

    private fun String.removeSurrounding(open: String, close: String): String {
        var s = this
        if (s.startsWith(open)) s = s.substring(open.length)
        if (s.endsWith(close)) s = s.substring(0, s.length - close.length)
        return s
    }
}
