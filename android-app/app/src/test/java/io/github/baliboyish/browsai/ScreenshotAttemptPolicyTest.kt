package io.github.baliboyish.browsai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotAttemptPolicyTest {
    @Test
    fun foregroundAttachedWebViewNeedsNoForcing() {
        assertFalse(
            ScreenshotAttemptPolicy.needsForcedRendering(
                attachedToWindow = true,
                shown = true,
                windowVisible = true,
                hasParent = true,
            ),
        )
    }

    @Test
    fun detachedOrHiddenWebViewNeedsForcing() {
        assertTrue(ScreenshotAttemptPolicy.needsForcedRendering(false, true, true, true))
        assertTrue(ScreenshotAttemptPolicy.needsForcedRendering(true, false, true, true))
        assertTrue(ScreenshotAttemptPolicy.needsForcedRendering(true, true, false, true))
        assertTrue(ScreenshotAttemptPolicy.needsForcedRendering(true, true, true, false))
    }

    @Test
    fun foregroundEscalatesNormalToSoftwareToSlowToPicture() {
        assertEquals(ShotMode.NORMAL, ScreenshotAttemptPolicy.modeForAttempt(0, needsForce = false))
        assertEquals(ShotMode.SOFTWARE, ScreenshotAttemptPolicy.modeForAttempt(1, needsForce = false))
        assertEquals(ShotMode.SLOW_DOCUMENT, ScreenshotAttemptPolicy.modeForAttempt(2, needsForce = false))
        assertEquals(ShotMode.CAPTURE_PICTURE, ScreenshotAttemptPolicy.modeForAttempt(3, needsForce = false))
    }

    @Test
    fun backgroundStartsAtSoftwareAndStillEscalates() {
        assertEquals(ShotMode.SOFTWARE, ScreenshotAttemptPolicy.modeForAttempt(0, needsForce = true))
        assertEquals(ShotMode.SOFTWARE, ScreenshotAttemptPolicy.modeForAttempt(1, needsForce = true))
        assertEquals(ShotMode.SLOW_DOCUMENT, ScreenshotAttemptPolicy.modeForAttempt(2, needsForce = true))
        assertEquals(ShotMode.CAPTURE_PICTURE, ScreenshotAttemptPolicy.modeForAttempt(3, needsForce = true))
        assertEquals(ShotMode.CAPTURE_PICTURE, ScreenshotAttemptPolicy.modeForAttempt(9, needsForce = true))
    }
}
