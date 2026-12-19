package io.github.baliboyish.browsai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserAddressTest {
    @Test
    fun blankInputIsIgnored() {
        assertNull(BrowserAddress.normalize("  \t "))
    }

    @Test
    fun bareDomainGetsHttps() {
        assertEquals("https://example.com", BrowserAddress.normalize(" example.com "))
    }

    @Test
    fun domainWithPathAndPortGetsHttps() {
        assertEquals(
            "https://example.com:8443/docs/start?mode=1",
            BrowserAddress.normalize("example.com:8443/docs/start?mode=1"),
        )
    }

    @Test
    fun localAddressIsPrefixedForTrafficPolicyCheck() {
        assertEquals("https://localhost:3000", BrowserAddress.normalize("localhost:3000"))
        assertEquals("https://127.0.0.1:8080", BrowserAddress.normalize("127.0.0.1:8080"))
    }

    @Test
    fun plainWordsBecomeAnEncodedSearch() {
        assertEquals(
            "https://www.google.com/search?q=cats+and+dogs",
            BrowserAddress.normalize("cats and dogs"),
        )
    }

    @Test
    fun explicitSchemesAreLeftForTrafficGuardToValidate() {
        assertEquals("https://example.com/path", BrowserAddress.normalize("https://example.com/path"))
        assertEquals("javascript:alert(1)", BrowserAddress.normalize("javascript:alert(1)"))
    }
}