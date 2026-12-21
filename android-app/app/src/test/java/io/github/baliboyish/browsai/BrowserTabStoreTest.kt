package io.github.baliboyish.browsai

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserTabStoreTest {
    @Test
    fun plainHttpsUrlIsKept() {
        assertEquals(
            "https://stockbit.com/symbol/TMPO",
            BrowserTabStore.sanitizeUrlForPersistence("https://stockbit.com/symbol/TMPO"),
        )
    }

    @Test
    fun blankAndNonHttpUrlsAreDropped() {
        assertEquals("", BrowserTabStore.sanitizeUrlForPersistence(null))
        assertEquals("", BrowserTabStore.sanitizeUrlForPersistence("about:blank"))
        assertEquals("", BrowserTabStore.sanitizeUrlForPersistence("javascript:alert(1)"))
        assertEquals("", BrowserTabStore.sanitizeUrlForPersistence("file:///etc/passwd"))
    }

    @Test
    fun credentialsAndSensitiveQueryAreStripped() {
        assertEquals(
            "https://example.com/path?mode=1",
            BrowserTabStore.sanitizeUrlForPersistence(
                "https://user:pass@example.com/path?mode=1&token=abc#access_token=xyz",
            ),
        )
    }

    @Test
    fun portIsPreserved() {
        assertEquals(
            "https://example.com:8443/docs",
            BrowserTabStore.sanitizeUrlForPersistence("https://example.com:8443/docs"),
        )
    }
}
