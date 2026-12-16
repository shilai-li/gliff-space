package com.gliff.space

import com.gliff.space.core.ConnectionState
import com.gliff.space.core.ProfileCrypto
import com.gliff.space.core.ReconnectPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator

class ProfileCryptoAndReconnectTest {

    @Test
    fun encryptsAndDecryptsProfileJsonWithUniqueIvAndTamperCheck() {
        val gen = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = gen.generateKey()
        val plaintext = """[{"id":"1","privateKeyPem":"-----BEGIN OPENSSH PRIVATE KEY-----"}]"""

        assertFalse(ProfileCrypto.isEncrypted(plaintext))
        val enc1 = ProfileCrypto.encrypt(plaintext, key)
        val enc2 = ProfileCrypto.encrypt(plaintext, key)

        assertTrue(ProfileCrypto.isEncrypted(enc1))
        assertTrue(ProfileCrypto.isEncrypted(enc2))
        assertNotEquals("Random IV must produce distinct ciphertexts", enc1, enc2)
        assertFalse(enc1.contains("OPENSSH PRIVATE KEY"))

        assertEquals(plaintext, ProfileCrypto.decrypt(enc1, key))
        assertEquals(plaintext, ProfileCrypto.decrypt(enc2, key))

        // Tampering with ciphertext must fail GCM authentication
        val chars = enc1.toCharArray()
        val tamperIdx = 28 // inside Base64-encoded ciphertext (well before trailing padding)
        chars[tamperIdx] = if (chars[tamperIdx] == 'A') 'B' else 'A'
        try {
            ProfileCrypto.decrypt(String(chars), key)
            fail("Expected AEADBadTagException on tampered ciphertext")
        } catch (_: AEADBadTagException) {
            // expected
        }
    }

    @Test
    fun reconnectPolicyRetriesTransientDropsAndStopsOnFatalOrAuthErrors() {
        // Exponential backoff schedule
        assertEquals(1_000L, ReconnectPolicy.delayMsForAttempt(0))
        assertEquals(2_000L, ReconnectPolicy.delayMsForAttempt(1))
        assertEquals(4_000L, ReconnectPolicy.delayMsForAttempt(2))
        assertEquals(8_000L, ReconnectPolicy.delayMsForAttempt(3))
        assertEquals(15_000L, ReconnectPolicy.delayMsForAttempt(4))

        // Transient drop on previously connected tab -> retry
        assertTrue(
            ReconnectPolicy.shouldAutoReconnect(
                wasEverConnected = true,
                state = ConnectionState.ERROR,
                userInitiatedDisconnect = false,
                lastErrorFatal = false,
                statusMessage = "Connection reset by peer",
                attemptIndex = 0
            )
        )

        // Never connected before -> do not spin on initial failure
        assertFalse(
            ReconnectPolicy.shouldAutoReconnect(
                wasEverConnected = false,
                state = ConnectionState.ERROR,
                userInitiatedDisconnect = false,
                lastErrorFatal = false,
                statusMessage = "Connection refused",
                attemptIndex = 0
            )
        )

        // User-initiated disconnect -> never auto-reconnect
        assertFalse(
            ReconnectPolicy.shouldAutoReconnect(
                wasEverConnected = true,
                state = ConnectionState.CLOSED,
                userInitiatedDisconnect = true,
                lastErrorFatal = false,
                statusMessage = "Disconnected",
                attemptIndex = 0
            )
        )

        // Fatal error (e.g. ERROR_ENDED_BY_HOST) -> never auto-reconnect
        assertFalse(
            ReconnectPolicy.shouldAutoReconnect(
                wasEverConnected = true,
                state = ConnectionState.ERROR,
                userInitiatedDisconnect = false,
                lastErrorFatal = true,
                statusMessage = "Error 5: Ended by host",
                attemptIndex = 0
            )
        )

        // Auth / host-key errors -> never auto-reconnect
        assertFalse(
            ReconnectPolicy.shouldAutoReconnect(
                wasEverConnected = true,
                state = ConnectionState.ERROR,
                userInitiatedDisconnect = false,
                lastErrorFatal = false,
                statusMessage = "SSH host key fingerprint mismatch",
                attemptIndex = 0
            )
        )

        // Exceeded max attempts -> stop
        assertFalse(
            ReconnectPolicy.shouldAutoReconnect(
                wasEverConnected = true,
                state = ConnectionState.ERROR,
                userInitiatedDisconnect = false,
                lastErrorFatal = false,
                statusMessage = "Network unreachable",
                attemptIndex = ReconnectPolicy.MAX_ATTEMPTS
            )
        )
    }
}
