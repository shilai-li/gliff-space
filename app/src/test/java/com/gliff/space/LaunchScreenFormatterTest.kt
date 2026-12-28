package com.gliff.space

import com.gliff.space.core.ConnectionState
import com.gliff.space.core.DeskLayoutPreset
import com.gliff.space.core.HostProfile
import com.gliff.space.core.ResolutionMode
import com.gliff.space.core.TransportType
import com.gliff.space.ui.LaunchScreenFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchScreenFormatterTest {

    @Test
    fun formatsCompactEndpointsWithoutDefaultSshPortNoise() {
        val defaultPortSsh = HostProfile(
            name = "Omarchy Laptop",
            transportType = TransportType.SSH,
            host = "100.64.0.10",
            port = 22,
            username = "shilai"
        )
        assertEquals("shilai@100.64.0.10", LaunchScreenFormatter.compactEndpoint(defaultPortSsh))
        assertEquals("Mirror", LaunchScreenFormatter.modeLabel(defaultPortSsh))
        assertEquals("Match Computer Display", LaunchScreenFormatter.displaySummary(defaultPortSsh))

        val customPortHeadless = defaultPortSsh.copy(
            port = 2222,
            remoteCommand = "gliff-server --stdio --headless"
        )
        assertEquals("shilai@100.64.0.10:2222", LaunchScreenFormatter.compactEndpoint(customPortHeadless))
        assertEquals("Headless", LaunchScreenFormatter.modeLabel(customPortHeadless))
        assertEquals("3840×1600 · 2× Ultrawide", LaunchScreenFormatter.displaySummary(customPortHeadless))

        val card = LaunchScreenFormatter.toHostCard(customPortHeadless)
        assertTrue(card.isHeadless)

        val tcpProfile = HostProfile(
            name = "Dev TCP",
            transportType = TransportType.TCP,
            host = "192.168.10.20",
            port = 9000,
            resolutionMode = ResolutionMode.CUSTOM,
            fixedWidth = 2560,
            fixedHeight = 1600,
            fixedScale = 1.5f
        )
        assertEquals("192.168.10.20:9000", LaunchScreenFormatter.compactEndpoint(tcpProfile))
        assertEquals("TCP", LaunchScreenFormatter.modeLabel(tcpProfile))
        assertEquals("2560×1600 · 1.5×", LaunchScreenFormatter.displaySummary(tcpProfile))
        assertFalse(LaunchScreenFormatter.toHostCard(tcpProfile).isHeadless)
    }

    @Test
    fun formatsFitWindowAndConnectionStatusBadges() {
        val fitProfile = HostProfile(
            name = "Fit",
            host = "10.0.0.2",
            username = "u",
            resolutionMode = ResolutionMode.FIT_WINDOW
        )
        assertEquals("Fit Spatial Window", LaunchScreenFormatter.displaySummary(fitProfile))
        assertEquals(
            "Fit Spatial Window · Triple Desk",
            LaunchScreenFormatter.displaySummary(fitProfile.copy(deskLayout = DeskLayoutPreset.TRIPLE))
        )

        assertEquals("Connecting…", LaunchScreenFormatter.statusBadge(ConnectionState.CONNECTING, ""))
        assertEquals("Reconnecting", LaunchScreenFormatter.statusBadge(ConnectionState.ERROR, "Reconnecting (1/5) in 2s…"))
        assertEquals("Connection Error", LaunchScreenFormatter.statusBadge(ConnectionState.ERROR, ""))
        assertEquals("Disconnected", LaunchScreenFormatter.statusBadge(ConnectionState.CLOSED, ""))
    }
}
