package io.github.baliboyish.browsai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BitmapHealthTest {
    @Test
    fun uniformWhiteBlackAndTransparentAreDetectedAsBlank() {
        val white = IntArray(64 * 64) { 0xFFFFFFFF.toInt() }
        val black = IntArray(64 * 64) { 0xFF000000.toInt() }
        val transparent = IntArray(64 * 64) { 0x00000000 }

        assertTrue(BitmapHealth.isUniformBlank(white, 64, 64))
        assertTrue(BitmapHealth.isUniformBlank(black, 64, 64))
        assertTrue(BitmapHealth.isUniformBlank(transparent, 64, 64))
    }

    @Test
    fun emptyOrInvalidDimensionsAreBlank() {
        assertTrue(BitmapHealth.isUniformBlank(IntArray(0), 0, 0))
        assertTrue(BitmapHealth.isUniformBlank(IntArray(10), 10, 10))
        assertTrue(BitmapHealth.isUniformBlank(IntArray(16), -4, 4))
    }

    @Test
    fun withinChannelToleranceIsStillBlank() {
        val pixels = IntArray(32 * 32) { 0xFFFDFDFD.toInt() }
        pixels[0] = 0xFFFFFFFF.toInt()
        assertTrue(BitmapHealth.isUniformBlank(pixels, 32, 32, channelTolerance = 4))
    }

    @Test
    fun nonUniformUiContentIsNotBlank() {
        val pixels = IntArray(64 * 64) { 0xFFFFFFFF.toInt() }
        // Draw a visible colored block in the middle of the frame.
        for (y in 24 until 40) {
            for (x in 24 until 40) {
                pixels[y * 64 + x] = 0xFF1A73E8.toInt()
            }
        }
        assertFalse(BitmapHealth.isUniformBlank(pixels, 64, 64))
    }

    @Test
    fun denseGridDetectsThinContentStripOnTallViewport() {
        val w = 320
        val h = 640
        val pixels = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        // Draw a thin horizontal band between sparse 16x16 rows (y = 20..29).
        for (y in 20 until 30) {
            for (x in 40 until 200) {
                pixels[y * w + x] = 0xFF111827.toInt()
            }
        }
        assertFalse(BitmapHealth.isUniformBlank(pixels, w, h))
    }

    @Test
    fun minimalistPlainPageWithSubtleCardAndThinTextIsNotBlank() {
        val w = 1080
        val h = 1920
        // Light gray #F0F0F2 background like example.com with a subtle white card
        // and a thin 12px text strip.
        val pixels = IntArray(w * h) { 0xFFF0F0F2.toInt() }
        for (y in 200 until 212) {
            for (x in 180 until 420) {
                pixels[y * w + x] = 0xFF222222.toInt()
            }
        }
        assertFalse(BitmapHealth.isUniformBlank(pixels, w, h))
    }
}
