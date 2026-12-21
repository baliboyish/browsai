package io.github.baliboyish.browsai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineRecoveryPolicyTest {
    @Test
    fun triggersOnSecondConsecutiveTimeoutAndRespectsCooldown() {
        val policy = EngineRecoveryPolicy(timeoutThreshold = 2, cooldownMs = 15_000L)

        // First timeout does not trigger recovery.
        assertFalse(policy.recordTimeout(nowMs = 1_000L))
        assertEquals(1, policy.currentTimeouts())

        // Second consecutive timeout triggers recovery and resets counter.
        assertTrue(policy.recordTimeout(nowMs = 2_000L))
        assertEquals(0, policy.currentTimeouts())

        // Within cooldown window, even 2+ timeouts do not trigger again.
        assertFalse(policy.recordTimeout(nowMs = 5_000L))
        assertFalse(policy.recordTimeout(nowMs = 10_000L))

        // Once cooldown has elapsed (>= 15_000ms after 2_000ms), recovery triggers again.
        assertTrue(policy.recordTimeout(nowMs = 17_000L))
        assertEquals(0, policy.currentTimeouts())
    }

    @Test
    fun successResetsConsecutiveTimeoutCounter() {
        val policy = EngineRecoveryPolicy(timeoutThreshold = 2, cooldownMs = 15_000L)

        assertFalse(policy.recordTimeout(nowMs = 1_000L))
        assertEquals(1, policy.currentTimeouts())

        policy.recordSuccess()
        assertEquals(0, policy.currentTimeouts())

        // Needs two new consecutive timeouts again.
        assertFalse(policy.recordTimeout(nowMs = 2_000L))
        assertTrue(policy.recordTimeout(nowMs = 3_000L))
    }

    @Test
    fun markRecoveredStartsCooldownAndResetsCounter() {
        val policy = EngineRecoveryPolicy(timeoutThreshold = 2, cooldownMs = 10_000L)
        assertFalse(policy.recordTimeout(nowMs = 1_000L))

        policy.markRecovered(nowMs = 5_000L)
        assertEquals(0, policy.currentTimeouts())

        assertFalse(policy.recordTimeout(nowMs = 6_000L))
        assertFalse(policy.recordTimeout(nowMs = 7_000L))
        assertTrue(policy.recordTimeout(nowMs = 15_000L))
    }
}
