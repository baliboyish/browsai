package io.github.baliboyish.browsai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopModeConfigTest {
    @Test
    fun derivesConsistentDesktopUaPreservingChromeMajorVersion() {
        val mobileUa = "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.7049.38 Mobile Safari/537.36"
        val desktop1 = DesktopModeConfig.desktopUserAgent(mobileUa)
        val desktop2 = DesktopModeConfig.desktopUserAgent(mobileUa)

        assertEquals(desktop1, desktop2)
        assertTrue(desktop1.contains("Windows NT 10.0; Win64; x64"))
        assertTrue(desktop1.contains("Chrome/135.0.0.0"))
        assertFalse(desktop1.contains("Mobile"))
        assertFalse(desktop1.contains("Android"))
    }

    @Test
    fun fallsBackCleanlyWhenDefaultUaMissingOrUnknown() {
        val fallbackNull = DesktopModeConfig.desktopUserAgent(null)
        val fallbackEmpty = DesktopModeConfig.desktopUserAgent("")
        val fallbackOther = DesktopModeConfig.desktopUserAgent("CustomEngine/1.0")

        assertEquals(fallbackNull, fallbackEmpty)
        assertEquals(fallbackNull, fallbackOther)
        assertTrue(fallbackNull.contains("Chrome/131.0.0.0"))
        assertTrue(fallbackNull.contains("Windows NT 10.0; Win64; x64"))
    }

    @Test
    fun viewportOverrideScriptClampsWidthAndPreservesZoom() {
        val low = DesktopModeConfig.buildViewportOverrideScript(500)
        assertTrue(low.contains("width=1024"))
        assertTrue(low.contains("user-scalable=yes"))

        val high = DesktopModeConfig.buildViewportOverrideScript(4000)
        assertTrue(high.contains("width=1920"))

        val defaultScript = DesktopModeConfig.buildViewportOverrideScript()
        assertTrue(defaultScript.contains("width=${DesktopModeConfig.DESKTOP_VIEWPORT_WIDTH}"))
    }
}
