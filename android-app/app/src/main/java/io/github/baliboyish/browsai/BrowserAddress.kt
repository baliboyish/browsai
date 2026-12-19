package io.github.baliboyish.browsai

import java.net.URLEncoder

/** Converts text entered by a person into an HTTP(S) navigation target. */
internal object BrowserAddress {
    private val explicitScheme = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private val hostPort = Regex(
        """^(?:localhost|[A-Za-z0-9.-]+|\[[0-9A-Fa-f:.]+\]):\d+(?:[/?#].*)?$""",
        RegexOption.IGNORE_CASE,
    )
    private val websiteAddress = Regex(
        """^(?:localhost|(?:[A-Za-z0-9-]+\.)+[A-Za-z0-9-]+|(?:\d{1,3}\.){3}\d{1,3}|\[[0-9A-Fa-f:.]+\])(?::\d+)?(?:[/?#].*)?$""",
        RegexOption.IGNORE_CASE,
    )

    fun normalize(raw: String): String? {
        val input = raw.trim().takeIf { it.isNotEmpty() } ?: return null
        if (explicitScheme.containsMatchIn(input) && !hostPort.matches(input)) return input
        if (websiteAddress.matches(input)) return "https://$input"

        val encoded = try {
            URLEncoder.encode(input, "UTF-8")
        } catch (_: java.io.UnsupportedEncodingException) {
            input
        }
        return "https://www.google.com/search?q=$encoded"
    }
}
