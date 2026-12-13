package com.gliff.space.audio

/**
 * Process-wide audio ownership coordinator across all `gliff-space` spatial windows.
 *
 * Ensures at most one window streams desktop audio from a given remote host at a time,
 * avoiding doubled/echoing audio when multiple windows are open to the same Linux machine.
 */
object HostAudioCoordinator {
    private data class Owner(
        val ownerId: String,
        val onRevoked: () -> Unit
    )

    private val lock = Any()
    private val ownersByHost = HashMap<String, Owner>()

    /**
     * Try to acquire audio ownership for [hostKey] if no other window currently owns it.
     * Returns true if [ownerId] now owns audio for [hostKey].
     */
    fun tryAcquireIfUnowned(hostKey: String, ownerId: String, onRevoked: () -> Unit): Boolean {
        synchronized(lock) {
            val existing = ownersByHost[hostKey]
            if (existing != null && existing.ownerId != ownerId) {
                return false
            }
            ownersByHost[hostKey] = Owner(ownerId, onRevoked)
            return true
        }
    }

    /**
     * Explicitly claim audio ownership for [hostKey], revoking (muting) any previous owner.
     */
    fun claim(hostKey: String, ownerId: String, onRevoked: () -> Unit) {
        val previous: Owner? = synchronized(lock) {
            val old = ownersByHost[hostKey]
            ownersByHost[hostKey] = Owner(ownerId, onRevoked)
            if (old != null && old.ownerId != ownerId) old else null
        }
        previous?.onRevoked?.invoke()
    }

    /**
     * Release ownership for [hostKey] if held by [ownerId].
     */
    fun release(hostKey: String, ownerId: String) {
        synchronized(lock) {
            val existing = ownersByHost[hostKey]
            if (existing != null && existing.ownerId == ownerId) {
                ownersByHost.remove(hostKey)
            }
        }
    }

    /**
     * Clear all state (for unit tests).
     */
    internal fun resetForTest() {
        synchronized(lock) {
            ownersByHost.clear()
        }
    }
}
