package com.gliff.space.core

/**
 * Pure exponential-backoff policy for automatic reconnection after transient network drops.
 *
 * Only retries tabs that were previously connected (`wasEverConnected == true`) and did not
 * disconnect due to user action, fatal protocol error (`ERROR_ENDED_BY_HOST` / version mismatch),
 * or SSH authentication / host-key rejection.
 */
object ReconnectPolicy {
    private val BACKOFF_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)
    val MAX_ATTEMPTS: Int = BACKOFF_MS.size

    fun shouldAutoReconnect(
        wasEverConnected: Boolean,
        state: ConnectionState,
        userInitiatedDisconnect: Boolean,
        lastErrorFatal: Boolean,
        statusMessage: String,
        attemptIndex: Int
    ): Boolean {
        if (!wasEverConnected) return false
        if (userInitiatedDisconnect) return false
        if (lastErrorFatal) return false
        if (attemptIndex < 0 || attemptIndex >= MAX_ATTEMPTS) return false
        if (state != ConnectionState.ERROR && state != ConnectionState.CLOSED) return false

        val lower = statusMessage.lowercase()
        if (lower.contains("host key") ||
            lower.contains("fingerprint") ||
            lower.contains("authentication") ||
            lower.contains("auth failed") ||
            lower.contains("permission denied") ||
            lower.contains("passphrase")
        ) {
            return false
        }
        return true
    }

    fun delayMsForAttempt(attemptIndex: Int): Long {
        if (BACKOFF_MS.isEmpty()) return 1_000L
        return BACKOFF_MS[attemptIndex.coerceIn(0, BACKOFF_MS.lastIndex)]
    }
}
