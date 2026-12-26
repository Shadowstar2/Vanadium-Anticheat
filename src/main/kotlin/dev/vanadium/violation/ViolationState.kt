package dev.vanadium.violation

/**
 * Mutable per-(player, check) buffer and violation-level (VL) state.
 *
 * Minor blips accumulate into [buffer] without flagging. Once [buffer] reaches
 * the check's effective threshold (scaled by [dev.vanadium.profile.ClientProfile]),
 * a violation level is recorded and [buffer] is reduced rather than hard-zeroed
 * (or clamped cleanly) so sustained cheating continues flagging promptly.
 */
class ViolationState(
    initialTimeMs: Long = 0L,
) {
    var buffer: Double = 0.0
        private set

    var vl: Int = 0
        private set

    var lastViolationMs: Long = 0L
        private set

    var lastDecayMs: Long = initialTimeMs
        private set

    var lastAlertMs: Long = 0L
        private set

    var totalFlags: Long = 0L
        private set

    /**
     * Adds [increment] to the buffer. If [buffer] meets or exceeds [threshold],
     * increments [vl] (clamped at [maxVl]), drains [threshold] from [buffer]
     * (keeping any remainder up to `increment`), and returns `true`.
     */
    fun recordFailure(
        increment: Double,
        threshold: Double,
        maxVl: Int,
        nowMs: Long,
    ): Boolean {
        if (threshold <= 0.0) {
            vl = (vl + 1).coerceAtMost(maxVl)
            lastViolationMs = nowMs
            lastDecayMs = nowMs
            totalFlags++
            return true
        }

        buffer += increment.coerceAtLeast(0.0)
        if (buffer >= threshold) {
            buffer = (buffer - threshold).coerceAtLeast(0.0)
            vl = (vl + 1).coerceAtMost(maxVl)
            lastViolationMs = nowMs
            lastDecayMs = nowMs
            totalFlags++
            return true
        }
        return false
    }

    /** Reduces the buffer after a clean sample (never below 0.0). */
    fun reward(decay: Double) {
        if (decay <= 0.0 || buffer <= 0.0) return
        buffer = (buffer - decay).coerceAtLeast(0.0)
    }

    /**
     * Applies timed VL decay when [intervalMs] has elapsed since [lastDecayMs].
     * Returns the number of VL points removed.
     */
    fun applyTimedDecay(intervalMs: Long, amount: Int, nowMs: Long): Int {
        if (intervalMs <= 0L || amount <= 0 || vl <= 0) {
            lastDecayMs = nowMs
            return 0
        }
        val elapsed = nowMs - lastDecayMs
        if (elapsed < intervalMs) return 0

        val ticks = (elapsed / intervalMs).toInt()
        val drop = (ticks * amount).coerceAtMost(vl)
        vl -= drop
        lastDecayMs += ticks.toLong() * intervalMs
        return drop
    }

    /** Checks and updates per-(player, check) alert cooldown. Returns `true` if alert should send. */
    fun tryAcquireAlertSlot(cooldownMs: Long, nowMs: Long): Boolean {
        if (cooldownMs > 0L && nowMs - lastAlertMs < cooldownMs) {
            return false
        }
        lastAlertMs = nowMs
        return true
    }

    /** Resets both buffer and VL counters cleanly. */
    fun reset(nowMs: Long = 0L) {
        buffer = 0.0
        vl = 0
        lastViolationMs = 0L
        lastDecayMs = nowMs
        lastAlertMs = 0L
    }
}
