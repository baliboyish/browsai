package io.github.baliboyish.browsai

import kotlin.math.abs

/**
 * Pure-Kotlin frame health check used by WebViewEngine.captureScreenshotBase64
 * to detect blank (uniform solid-color or transparent) frames when drawing an
 * offscreen/background WebView, so it can perform a single software-layer retry.
 */
object BitmapHealth {
    /**
     * Samples a grid of up to ~64x64 pixels across [pixels] (ARGB_8888).
     * Returns true if the frame is empty or visually uniform (every sampled
     * pixel is within [channelTolerance] of the first sampled pixel).
     */
    fun isUniformBlank(
        pixels: IntArray,
        width: Int,
        height: Int,
        channelTolerance: Int = 4,
    ): Boolean {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return true
        val stepX = (width / 64).coerceAtLeast(1)
        val stepY = (height / 64).coerceAtLeast(1)
        val ref = pixels[0]
        val refA = (ref ushr 24) and 0xFF
        val refR = (ref ushr 16) and 0xFF
        val refG = (ref ushr 8) and 0xFF
        val refB = ref and 0xFF

        var y = 0
        while (y < height) {
            val rowOffset = y * width
            var x = 0
            while (x < width) {
                val p = pixels[rowOffset + x]
                val a = (p ushr 24) and 0xFF
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                if (abs(a - refA) > channelTolerance ||
                    abs(r - refR) > channelTolerance ||
                    abs(g - refG) > channelTolerance ||
                    abs(b - refB) > channelTolerance
                ) {
                    return false
                }
                x += stepX
            }
            y += stepY
        }
        return true
    }
}
