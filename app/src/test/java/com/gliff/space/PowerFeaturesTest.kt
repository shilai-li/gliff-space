package com.gliff.space

import android.view.InputDevice
import com.gliff.space.audio.HostMicCoordinator
import com.gliff.space.core.DeskLayoutPreset
import com.gliff.space.core.LanHostDiscovery
import com.gliff.space.core.QuickPairClient
import com.gliff.space.core.StreamGeometry
import com.gliff.space.core.WakeOnLan
import com.gliff.space.core.WindowSide
import com.gliff.space.input.ClipboardBridge
import com.gliff.space.input.PhysicalMouseDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.Base64
import java.util.zip.Deflater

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
        assertEquals("1920×1080", singleH264.streamResolutionLabel)

        val downscaled4k = StreamGeometry(
            streamWidth = 3072,
            streamHeight = 1728,
            viewWidth = 3840,
            viewHeight = 2160
        )
        assertEquals("3072×1728 (80%)", downscaled4k.streamResolutionLabel)
        assertEquals(
            "3072×1728 (80%) · 60 fps · 12.3 Mbps · GPU→H.264 4:2:0",
            com.gliff.space.core.SessionTab.formatStatsSummary(
                resolutionLabel = downscaled4k.streamResolutionLabel,
                fps = 60f,
                mbit = 12.3f,
                rttPart = "",
                pipe = "GPU→H.264 4:2:0"
            )
        )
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

    @Test
    fun wakeOnLanNormalizesMacAndBuildsStandard102ByteMagicPacket() {
        assertEquals("AA:BB:CC:DD:EE:FF", WakeOnLan.normalizeMac("aa-bb-cc-dd-ee-ff"))
        assertEquals("01:23:45:67:89:AB", WakeOnLan.normalizeMac("0123456789ab"))
        assertNull(WakeOnLan.normalizeMac("00:00:00:00:00:00"))
        assertNull(WakeOnLan.normalizeMac("not-a-mac"))

        val packet = WakeOnLan.buildMagicPacket("aa:bb:cc:dd:ee:ff")
        assertEquals(102, packet.size)
        for (i in 0 until 6) {
            assertEquals(0xFF.toByte(), packet[i])
        }
        val expectedMac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        for (rep in 0 until 16) {
            for (b in 0 until 6) {
                assertEquals(expectedMac[b], packet[6 + rep * 6 + b])
            }
        }
        assertEquals("192.168.10.255", WakeOnLan.directedBroadcastForIpv4("192.168.10.42"))
        assertNull(WakeOnLan.directedBroadcastForIpv4("omarchy.local"))
    }

    @Test
    fun quickPairClientDecodesZlibCompressedPairingToken() {
        val json = """{"name":"Omarchy","host":"192.168.10.50","port":22,"user":"shilai","mac":"aa:bb:cc:dd:ee:ff","key":"KEYDATA"}"""
        val deflater = Deflater()
        deflater.setInput(json.toByteArray(Charsets.UTF_8))
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()
        val token = QuickPairClient.SCHEME_PREFIX +
            Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())

        val profile = QuickPairClient.parsePairingToken(token).getOrThrow()
        assertEquals("Omarchy", profile.name)
        assertEquals("192.168.10.50", profile.host)
        assertEquals(22, profile.port)
        assertEquals("shilai", profile.username)
        assertEquals("AA:BB:CC:DD:EE:FF", profile.macAddress)
        assertEquals("KEYDATA", profile.privateKeyPem)
        assertTrue(profile.prefer444)
    }

    @Test
    fun physicalMouseDetectorFiltersVirtualAndControllerDevices() {
        assertTrue(
            PhysicalMouseDetector.isPhysicalMouseDevice(
                sources = InputDevice.SOURCE_MOUSE,
                isVirtual = false,
                name = "Logitech MX Master 3S"
            )
        )
        assertFalse(
            PhysicalMouseDetector.isPhysicalMouseDevice(
                sources = InputDevice.SOURCE_MOUSE,
                isVirtual = true,
                name = "Virtual Mouse"
            )
        )
        assertFalse(
            PhysicalMouseDetector.isPhysicalMouseDevice(
                sources = InputDevice.SOURCE_MOUSE,
                isVirtual = false,
                name = "PICO Controller Pointer"
            )
        )
        assertFalse(
            PhysicalMouseDetector.isPhysicalMouseDevice(
                sources = InputDevice.SOURCE_KEYBOARD,
                isVirtual = false,
                name = "HHKB Hybrid"
            )
        )
    }
}
