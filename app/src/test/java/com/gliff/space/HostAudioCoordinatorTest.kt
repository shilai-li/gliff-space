package com.gliff.space

import com.gliff.space.audio.HostAudioCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HostAudioCoordinatorTest {

    @Before
    fun setUp() {
        HostAudioCoordinator.resetForTest()
    }

    @Test
    fun deduplicatesAudioPerHostAndTransfersOwnershipOnClaim() {
        var revokedA = 0
        var revokedB = 0

        assertTrue(HostAudioCoordinator.tryAcquireIfUnowned("host:22", "win-1") { revokedA++ })
        // Second window to the same host does not double-play audio
        assertFalse(HostAudioCoordinator.tryAcquireIfUnowned("host:22", "win-2") { revokedB++ })
        // Different host can acquire independently
        assertTrue(HostAudioCoordinator.tryAcquireIfUnowned("other:22", "win-3") {})

        // Explicitly unmuting win-2 revokes win-1
        HostAudioCoordinator.claim("host:22", "win-2") { revokedB++ }
        assertEquals(1, revokedA)
        assertEquals(0, revokedB)

        // Releasing win-2 lets another window acquire
        HostAudioCoordinator.release("host:22", "win-2")
        assertTrue(HostAudioCoordinator.tryAcquireIfUnowned("host:22", "win-1") { revokedA++ })
    }
}
