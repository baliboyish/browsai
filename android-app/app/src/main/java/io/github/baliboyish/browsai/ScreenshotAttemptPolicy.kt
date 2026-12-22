package io.github.baliboyish.browsai

/** Rendering strategy for one screenshot attempt. */
enum class ShotMode {
    /** Plain `webView.draw()` on the current layer type. */
    NORMAL,

    /** Software layer + forced window-visible/layout before `draw()`. */
    SOFTWARE,

    /** Software layer plus slow whole-document draw. */
    SLOW_DOCUMENT,

    /** Rasterize `webView.capturePicture()` instead of drawing the view. */
    CAPTURE_PICTURE,
}

/**
 * Pure attempt-escalation policy for [WebViewEngine.captureScreenshotResult].
 *
 * Plain pages in the background need progressively stronger forcing because a
 * detached/hidden WebView may never produce a compositor frame for `draw()`.
 * [ShotMode.SLOW_DOCUMENT] is deliberately late: enabling it is process-wide
 * and cannot be turned off, so it should only be reached after the cheaper
 * modes have already produced a blank frame.
 */
object ScreenshotAttemptPolicy {
    /** True when the WebView cannot be composited normally (detached/hidden). */
    fun needsForcedRendering(
        attachedToWindow: Boolean,
        shown: Boolean,
        windowVisible: Boolean,
        hasParent: Boolean,
    ): Boolean = !attachedToWindow || !shown || !windowVisible || !hasParent

    fun modeForAttempt(attempt: Int, needsForce: Boolean): ShotMode = when {
        attempt >= 3 -> ShotMode.CAPTURE_PICTURE
        attempt == 2 -> ShotMode.SLOW_DOCUMENT
        attempt == 1 || needsForce -> ShotMode.SOFTWARE
        else -> ShotMode.NORMAL
    }
}
