package io.github.baliboyish.browsai

/**
 * Pure-Kotlin configuration helpers for per-tab Desktop Mode.
 *
 * Produces a stable, consistent desktop Chrome User-Agent derived from the
 * device WebView's actual Chromium major version (so capabilities match the
 * underlying Blink engine and never flip across reloads), plus viewport
 * dimensions and a safe viewport-meta override script for responsive SPAs.
 */
object DesktopModeConfig {
    const val DESKTOP_VIEWPORT_WIDTH = 1280
    const val DESKTOP_OFFSCREEN_WIDTH = 1280
    const val DESKTOP_OFFSCREEN_HEIGHT = 2000
    const val MOBILE_OFFSCREEN_WIDTH = 1080
    const val MOBILE_OFFSCREEN_HEIGHT = 1920

    private const val FALLBACK_CHROME_MAJOR = "131"
    private val chromeMajorRegex = Regex("""Chrome/(\d+)""")

    /**
     * Derives a consistent Windows Desktop Chrome User-Agent string from the
     * WebView's default [defaultUserAgent], preserving its Chromium major
     * version when available.
     */
    fun desktopUserAgent(defaultUserAgent: String?): String {
        val major = defaultUserAgent
            ?.let { chromeMajorRegex.find(it)?.groupValues?.getOrNull(1) }
            ?.takeIf { it.isNotEmpty() }
            ?: FALLBACK_CHROME_MAJOR
        return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36"
    }

    /**
     * Adjusts `<meta name="viewport">` on responsive pages in desktop mode so
     * `@media (min-width: ...)` breakpoints render the desktop layout (~1280px)
     * while keeping pinch-zoom and scrolling usable on a phone screen.
     */
    fun buildViewportOverrideScript(viewportWidth: Int = DESKTOP_VIEWPORT_WIDTH): String {
        val width = viewportWidth.coerceIn(1024, 1920)
        return """
            (function() {
              try {
                const desired = 'width=$width, minimum-scale=0.25, maximum-scale=5.0, user-scalable=yes';
                let meta = document.querySelector('meta[name="viewport"]');
                if (!meta && document.head) {
                  meta = document.createElement('meta');
                  meta.name = 'viewport';
                  document.head.appendChild(meta);
                }
                if (meta && meta.getAttribute('content') !== desired) {
                  meta.setAttribute('content', desired);
                }
              } catch (e) {}
            })();
        """.trimIndent()
    }
}
