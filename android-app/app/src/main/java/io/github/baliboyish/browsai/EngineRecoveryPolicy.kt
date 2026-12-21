package io.github.baliboyish.browsai

/**
 * Pure-Kotlin watchdog policy for deciding when a hung WebView tab should be
 * recreated automatically. Cooldown prevents tight crash/recreate loops on
 * persistently broken pages while still recovering from transient hangs.
 */
class EngineRecoveryPolicy(
    private val timeoutThreshold: Int = 2,
    private val cooldownMs: Long = 15_000L,
) {
    private var consecutiveTimeouts: Int = 0
    private var lastRecoveryAtMs: Long = Long.MIN_VALUE

    @Synchronized
    fun recordSuccess() {
        consecutiveTimeouts = 0
    }

    /**
     * Records a JS/engine timeout at [nowMs]. Returns true when the tab should
     * be automatically recreated right now.
     */
    @Synchronized
    fun recordTimeout(nowMs: Long): Boolean {
        consecutiveTimeouts++
        if (consecutiveTimeouts < timeoutThreshold) return false
        if (lastRecoveryAtMs != Long.MIN_VALUE && nowMs - lastRecoveryAtMs < cooldownMs) {
            return false
        }
        consecutiveTimeouts = 0
        lastRecoveryAtMs = nowMs
        return true
    }

    @Synchronized
    fun markRecovered(nowMs: Long) {
        consecutiveTimeouts = 0
        lastRecoveryAtMs = nowMs
    }

    @Synchronized
    fun currentTimeouts(): Int = consecutiveTimeouts
}
