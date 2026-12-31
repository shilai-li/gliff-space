package com.gliff.space.audio

/**
 * Process-wide microphone uplink ownership coordinator across all `gliff-space` spatial windows.
 *
 * Ensures at most one spatial window streams headset mic audio to a given remote Linux host
 * (`PICO-Mic`) at a time so multiple windows never fight over the remote PipeWire virtual source.
 */
object HostMicCoordinator {
    private data class Owner(
        val ownerId: String,
        val onRevoked: () -> Unit
    )

    private val lock = Any()
    private val ownersByHost = HashMap<String, Owner>()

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

    fun claim(hostKey: String, ownerId: String, onRevoked: () -> Unit) {
        val previous: Owner? = synchronized(lock) {
            val old = ownersByHost[hostKey]
            ownersByHost[hostKey] = Owner(ownerId, onRevoked)
            if (old != null && old.ownerId != ownerId) old else null
        }
        previous?.onRevoked?.invoke()
    }

    fun release(hostKey: String, ownerId: String) {
        synchronized(lock) {
            val existing = ownersByHost[hostKey]
            if (existing != null && existing.ownerId == ownerId) {
                ownersByHost.remove(hostKey)
            }
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            ownersByHost.clear()
        }
    }
}
