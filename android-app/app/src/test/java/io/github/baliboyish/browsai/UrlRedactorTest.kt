package io.github.baliboyish.browsai

import org.junit.Assert.assertEquals
import org.junit.Test

class UrlRedactorTest {

    @Test
    fun nonHierarchicalOpaqueUrisNeverCrashAndAreRedacted() {
        assertEquals("about:blank", UrlRedactor.redact("about:blank"))
        assertEquals("about:srcdoc", UrlRedactor.redact("ABOUT:SRCDOC"))
        assertEquals("javascript:[REDACTED]", UrlRedactor.redact("javascript:alert('secret')"))
        assertEquals("data:[REDACTED]", UrlRedactor.redact("data:text/html;base64,PHNjcmlwdD5hbGVydCgxKTwvc2NyaXB0Pg=="))
        assertEquals("mailto:[REDACTED]", UrlRedactor.redact("mailto:user@example.com?subject=hi"))
        assertEquals("tel:[REDACTED]", UrlRedactor.redact("tel:+628123456789"))
        assertEquals("blob:[REDACTED]", UrlRedactor.redact("blob:https://example.com/1234-5678"))
    }

    @Test
    fun hierarchicalQuerySecretsAreRedactedWhilePreservingSafeParams() {
        assertEquals(
            "https://example.com/cb?code=REDACTED&state=ok&token=REDACTED#frag",
            UrlRedactor.redact("https://example.com/cb?code=123456&state=ok&token=abc#frag"),
        )
        assertEquals(
            "https://example.com/path?foo=bar&baz=1",
            UrlRedactor.redact("https://example.com/path?foo=bar&baz=1"),
        )
        assertEquals(
            "https://example.com/auth?access_token=REDACTED&API_KEY=REDACTED",
            UrlRedactor.redact("https://example.com/auth?access_token=xyz&API_KEY=k999"),
        )
    }

    @Test
    fun emptyAndMalformedInputsNeverThrow() {
        assertEquals("", UrlRedactor.redact(""))
        assertEquals("   ", UrlRedactor.redact("   ").ifEmpty { "   " })
        assertEquals("not-a-uri", UrlRedactor.redact("not-a-uri"))
    }
}
