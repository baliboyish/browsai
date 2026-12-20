package io.github.baliboyish.browsai

import java.math.BigInteger

/**
 * Pure-Kotlin host / URL policy for the BrowsAI traffic sandbox.
 *
 * No `android.*` and no `java.net.InetAddress` (avoids DNS lookups): every
 * IP literal is parsed canonically (WHATWG-style IPv4 — decimal, octal,
 * hex, 1-4 abbreviated parts) so obfuscated loopback / private addresses
 * cannot bypass the guard. IPv6 is handled with BigInteger so mapped
 * loopback (`::ffff:a.b.c.d`) collapses to its embedded IPv4.
 */
object HostPolicy {

    private data class Cidr4(val network: Long, val bits: Int)
    private data class Cidr6(val network: BigInteger, val bits: Int)

    private val ipv4Cidrs = listOf(
        Cidr4(ipv4(0, 0, 0, 0), 8),
        Cidr4(ipv4(10, 0, 0, 0), 8),
        Cidr4(ipv4(127, 0, 0, 0), 8),   // loopback
        Cidr4(ipv4(169, 254, 0, 0), 16), // link-local
        Cidr4(ipv4(172, 16, 0, 0), 12),
        Cidr4(ipv4(192, 0, 0, 0), 24),   // IANA reserved
        Cidr4(ipv4(192, 168, 0, 0), 16),
        Cidr4(ipv4(198, 18, 0, 0), 15),  // benchmark testing
        Cidr4(ipv4(100, 64, 0, 0), 10),  // CGNAT / Tailscale
        Cidr4(ipv4(224, 0, 0, 0), 4),    // multicast
        Cidr4(ipv4(240, 0, 0, 0), 4),    // reserved
        Cidr4(ipv4(255, 255, 255, 255), 32), // limited broadcast
    )

    private val ipv6Cidrs = listOf(
        Cidr6(BigInteger.ZERO, 128),      // ::/128 unspecified
        Cidr6(ipv6("::1"), 128),          // ::1/128 loopback
        Cidr6(ipv6("64:ff9b::"), 96),     // 64:ff9b::/96 translation
        Cidr6(ipv6("fc00::"), 7),         // fc00::/7 unique local
        Cidr6(ipv6("fe80::"), 10),        // fe80::/10 link local
    )

    private fun ipv4(vararg octets: Int): Long {
        var b: Long = 0
        for (o in octets) b = (b shl 8) or (o.toLong() and 0xFF)
        return b
    }

    private fun ipv6(text: String): BigInteger {
        var bi = BigInteger.ZERO
        for (segment in text.split(":")) {
            bi = bi.shiftLeft(16).or(BigInteger.valueOf(segment.toInt(16).toLong() and 0xFFFF))
        }
        return bi
    }

    /**
     * WHATWG-style IPv4 parser: decimal, octal (leading 0), hex (0x), and
     * 1-4 abbreviated parts where the final 1-3 octets form a dword.
     * Returns the canonical 32-bit value, or null when not an IPv4 literal.
     */
    fun canonicalIPv4(input: String): Long? {
        var parts = input.split(".")
        if (parts.size > 1 && parts.last().isEmpty()) {
            parts = parts.dropLast(1)
        }
        if (parts.isEmpty() || parts.size > 4) return null

        val nums = mutableListOf<Long>()
        for (part in parts) {
            if (part.isEmpty()) return null
            val base = when {
                part.startsWith("0x") || part.startsWith("0X") -> 16
                part.startsWith("0") && part.length > 1 -> 8
                else -> 10
            }
            val num = parseLong(part, base) ?: return null
            nums.add(num and 0xFFFFFFFFL)
        }

        return when (nums.size) {
            1 -> {
                val v = nums[0]
                if (v > 0xFFFFFFFFL) null else v
            }
            2 -> {
                val p0 = nums[0]
                val rest = nums[1]
                if (p0 > 0xFF || rest > 0xFFFFFFL) null else (p0 shl 24) or (rest and 0xFFFFFFL)
            }
            3 -> {
                val p0 = nums[0]
                val p1 = nums[1]
                val rest = nums[2]
                if (p0 > 0xFF || p1 > 0xFF || rest > 0xFFFFL) null else (p0 shl 24) or (p1 shl 16) or (rest and 0xFFFFL)
            }
            4 -> {
                if (nums.any { it > 0xFF }) null else (nums[0] shl 24) or (nums[1] shl 16) or (nums[2] shl 8) or nums[3]
            }
            else -> null
        }
    }

    private fun parseLong(text: String, base: Int): Long? {
        return try {
            java.lang.Long.parseLong(text, base).toLong() and 0xFFFFFFFFL
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun ipv4InCidr(ip: Long, cidr: Cidr4): Boolean {
        val mask = if (cidr.bits == 32) 0xFFFFFFFFL else ((1L shl cidr.bits) - 1L) shl (32 - cidr.bits)
        return (ip and mask) == (cidr.network and mask)
    }

    /**
     * Parse an IPv6 address to a 128-bit BigInteger. Handles `::` gap and a
     * trailing IPv4 dotted quad (IPv4-mapped, e.g. `::ffff:127.0.0.1`).
     */
    private fun ipv6BigInteger(input: String): BigInteger? {
        var s = input
        var ipv4Suffix: Long? = null

        // Extract trailing IPv4 dotted quad (::ffff:127.0.0.1)
        val dotIdx = s.lastIndexOf('.')
        if (dotIdx >= 0) {
            val colonIdx = s.lastIndexOf(':', dotIdx)
            if (colonIdx < 0) return null
            val v4 = canonicalIPv4(s.substring(colonIdx + 1)) ?: return null
            ipv4Suffix = v4
            s = s.substring(0, colonIdx + 1)
        }

        val hasDC = s.contains("::")
        val parts = s.split(":")
        val nonEmpty = parts.filter { it.isNotEmpty() }
        val target = if (ipv4Suffix != null) 6 else 8
        if (nonEmpty.size > target) return null

        val gap = target - nonEmpty.size
        val groups = IntArray(8)
        var idx = 0
        var filled = false
        for (part in parts) {
            if (part.isEmpty()) {
                if (!filled && hasDC) {
                    repeat(gap) { groups[idx] = 0; idx++ }
                    filled = true
                }
                continue
            }
            val v = part.toIntOrNull(16) ?: return null
            if (v < 0 || v > 0xFFFF) return null
            groups[idx] = v
            idx++
        }
        if (!hasDC && idx != target) return null

        if (ipv4Suffix != null) {
            groups[target] = ((ipv4Suffix shr 16) and 0xFFFF).toInt()
            groups[target + 1] = (ipv4Suffix and 0xFFFF).toInt()
            idx = target + 2
        }
        if (idx != 8) return null

        var bi = BigInteger.ZERO
        for (g in groups) {
            bi = bi.shiftLeft(16).or(BigInteger.valueOf(g.toLong() and 0xFFFF))
        }
        return bi
    }

    private fun ipv6InCidr(ip: BigInteger, cidr: Cidr6): Boolean {
        val allOnes = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)
        val bottom = if (cidr.bits == 0) BigInteger.ZERO else BigInteger.ONE.shiftLeft(128 - cidr.bits).subtract(BigInteger.ONE)
        val mask = allOnes.xor(bottom)
        return ip.and(mask) == cidr.network.and(mask)
    }

    /** true when host is a loopback / private / reserved IP literal. */
    fun isBlockedHost(host: String): Boolean {
        val h = host.lowercase()
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) {
            return true
        }
        canonicalIPv4(h)?.let { ip ->
            return ipv4Cidrs.any { ipv4InCidr(ip, it) }
        }
        ipv6BigInteger(h)?.let { ip ->
            // IPv4-mapped IPv6 (::ffff:a.b.c.d): high 80 bits zero, next 16 = 0xffff
            val high80 = ip.shiftRight(48)
            val mid16 = ip.shiftRight(32).and(BigInteger.valueOf(0xFFFF)).toInt()
            if (high80.equals(BigInteger.ZERO) && mid16 == 0xFFFF) {
                val v4 = ip.and(BigInteger.valueOf(0xFFFFFFFFL)).toLong()
                return ipv4Cidrs.any { ipv4InCidr(v4, it) }
            }
            return ipv6Cidrs.any { ipv6InCidr(ip, it) }
        }
        return false
    }

    /** Extract scheme + host from a raw URL; null when not http(s). */
    private fun extractHost(raw: String): String? {
        val s = raw.trim()
        val schemeSep = s.indexOf("://")
        if (schemeSep < 0) return null
        val scheme = s.substring(0, schemeSep).lowercase()
        if (scheme != "http" && scheme != "https") return null
        var rest = s.substring(schemeSep + 3)
        var end = rest.length
        for (c in charArrayOf('/', '?', '#')) {
            val i = rest.indexOf(c)
            if (i >= 0 && i < end) end = i
        }
        var host = rest.substring(0, end)
        host = host.trimStart('[').trimEnd(']')
        return host.takeIf { it.isNotEmpty() }
    }

    /**
     * checkUrl returns a block reason (non-null) when the URL must be rejected
     * by the traffic sandbox (bad scheme, or loopback/private/reserved IP),
     * or null when it passes the scheme / IP guard. Blocklist / allowlist
     * remain the caller's responsibility.
     */
    fun checkUrl(raw: String): String? {
        val host = extractHost(raw) ?: return "traffic.blocked_scheme"
        if (isBlockedHost(host)) return "traffic.blocked_private_ip"
        return null
    }
}
