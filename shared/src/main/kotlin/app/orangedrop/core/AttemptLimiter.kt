package app.orangedrop.core

/**
 * Counts failures per key inside a sliding window and locks the key for [lockMs]
 * once [maxFailures] is reached. Used against PIN / join-token guessing.
 */
class AttemptLimiter(
    private val maxFailures: Int,
    private val windowMs: Long,
    private val lockMs: Long,
    private val clock: Clock,
) {
    private class State(var failures: Int = 0, var windowStart: Long = 0, var lockedUntil: Long = 0)

    private val states = HashMap<String, State>()

    /** Seconds until the key may try again, or null if it is not locked. */
    @Synchronized
    fun retryAfterSeconds(key: String): Long? {
        val state = states[key] ?: return null
        val now = clock.nowMs()
        if (state.lockedUntil > now) {
            return (state.lockedUntil - now + 999) / 1000
        }
        return null
    }

    /** Records a failure. Returns true when this failure caused a lock. */
    @Synchronized
    fun recordFailure(key: String): Boolean {
        val now = clock.nowMs()
        pruneIfLarge(now)
        val state = states.getOrPut(key) { State(windowStart = now) }
        if (state.lockedUntil > now) return false
        if (state.lockedUntil != 0L) {
            // previous lock expired: start fresh
            state.lockedUntil = 0
            state.failures = 0
            state.windowStart = now
        }
        if (now - state.windowStart > windowMs) {
            state.failures = 0
            state.windowStart = now
        }
        state.failures++
        if (state.failures >= maxFailures) {
            state.lockedUntil = now + lockMs
            state.failures = 0
            return true
        }
        return false
    }

    @Synchronized
    fun reset(key: String) {
        states.remove(key)
    }

    private fun pruneIfLarge(now: Long) {
        if (states.size < 1024) return
        states.entries.removeAll { (_, s) -> s.lockedUntil <= now && now - s.windowStart > windowMs }
    }
}
