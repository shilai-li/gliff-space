package com.gliff.space

import com.gliff.space.audio.HostMicCoordinator
import com.gliff.space.core.DeskLayoutPreset
import com.gliff.space.core.LanHostDiscovery
import com.gliff.space.core.StreamGeometry
import com.gliff.space.core.WindowSide
import com.gliff.space.input.ClipboardBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class PowerFeaturesTest {

    @Before
    fun resetCoordinators() {
        HostMicCoordinator.resetForTest()
    }

    @Test
    fun hostMicCoordinatorRevokesPreviousOwnerForSameHost() {
        var revokedA = false
        var revokedB = false
        HostMicCoordinator.claim("host1:22", "tabA") { revokedA = true }
        assertFalse(revokedA)

        HostMicCoordinator.claim("host1:22", "tabB") { revokedB = true }
        assertTrue(revokedA)
        assertFalse(revokedB)

        // Different host does not revoke tabB
        HostMicCoordinator.claim("host2:22", "tabC") {}
        assertFalse(revokedB)

        HostMicCoordinator.release("host1:22", "tabB")
        HostMicCoordinator.claim("host1:22", "tabD") {}
        assertFalse(revokedB)
    }

    @Test
    fun streamGeometryReportsDual420AndCodecLabels() {
        val dualAv1 = StreamGeometry(codecMime = "video/av01", chromaMode = "dual420")
        assertTrue(dualAv1.isDual420)
        assertEquals("4:4:4", dualAv1.chromaDisplayLabel)
        assertEquals("AV1", dualAv1.codecDisplayLabel)

        val singleH264 = StreamGeometry(codecMime = "video/avc", chromaMode = "single420")
        assertFalse(singleH264.isDual420)
        assertEquals("4:2:0", singleH264.chromaDisplayLabel)
        assertEquals("H.264", singleH264.codecDisplayLabel)
    }

    @Test
    fun deskLayoutPresetsMapToExpectedWingSides() {
        assertEquals(emptyList<WindowSide>(), DeskLayoutPreset.SINGLE.wingSides)
        assertEquals(listOf(WindowSide.LEFT), DeskLayoutPreset.DUAL_LEFT.wingSides)
        assertEquals(listOf(WindowSide.RIGHT), DeskLayoutPreset.DUAL_RIGHT.wingSides)
        assertEquals(listOf(WindowSide.LEFT, WindowSide.RIGHT), DeskLayoutPreset.TRIPLE.wingSides)
    }

    @Test
    fun clipboardBridgeDetectsPngMagicAndStableSha256() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertTrue(ClipboardBridge.isPngMagic(png))
        assertFalse(ClipboardBridge.isPngMagic(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
        assertEquals(ClipboardBridge.sha256Hex(png), ClipboardBridge.sha256Hex(png.copyOf()))
        assertEquals(64, ClipboardBridge.sha256Hex(png).length)
    }

    @Test
    fun lanDiscoveryPrefersNonLoopbackIpv4OverIpv6() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val linkLocalV6 = InetAddress.getByName("fe80::1")
        val globalV6 = InetAddress.getByName("2001:db8::1")
        val lanV4 = InetAddress.getByName("192.168.10.42")

        assertEquals(
            "192.168.10.42",
            LanHostDiscovery.pickBestAddress(listOf(loopback, linkLocalV6, globalV6, lanV4))
        )
        assertEquals(
            "2001:db8:0:0:0:0:0:1",
            LanHostDiscovery.pickBestAddress(listOf(loopback, linkLocalV6, globalV6))
        )
        assertNull(LanHostDiscovery.pickBestAddress(listOf(loopback, linkLocalV6)))
    }
}
