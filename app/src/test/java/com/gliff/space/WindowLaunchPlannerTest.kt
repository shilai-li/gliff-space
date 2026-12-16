package com.gliff.space

import com.gliff.space.core.HostProfile
import com.gliff.space.core.NewWindowLaunchPlan
import com.gliff.space.core.RemoteCommandUtils
import com.gliff.space.core.ResolutionMode
import com.gliff.space.core.StreamGeometry
import com.gliff.space.core.TransportType
import com.gliff.space.core.WindowLaunchPlanner
import com.gliff.space.video.SpatialWindowSizing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowLaunchPlannerTest {

    @Test
    fun rewritesRemoteCommandsBetweenMirrorAndHeadless() {
        assertFalse(RemoteCommandUtils.isHeadless("gliff-server --stdio --output auto"))
        assertTrue(RemoteCommandUtils.isHeadless("gliff-server --stdio --headless"))

        assertEquals(
            "gliff-server --stdio --headless",
            RemoteCommandUtils.toHeadless("gliff-server --stdio --output auto")
        )
        assertEquals(
            "gliff-server --stdio --headless --low-bandwidth",
            RemoteCommandUtils.toHeadless("gliff-server --stdio --output DP-1 --low-bandwidth")
        )
        assertEquals(
            "gliff-server --stdio --headless",
            RemoteCommandUtils.toHeadless("gliff-server --stdio --output=HDMI-A-1")
        )
        assertEquals(
            "gliff-server --stdio --headless",
            RemoteCommandUtils.toHeadless("gliff-server --stdio")
        )
        assertEquals(
            "gliff-server --stdio --headless --low-bandwidth",
            RemoteCommandUtils.toHeadless("gliff-server --stdio --headless --low-bandwidth")
        )

        assertEquals(
            "gliff-server --stdio --output auto",
            RemoteCommandUtils.toMirror("gliff-server --stdio --headless")
        )
        assertEquals(
            "gliff-server --stdio --output auto --low-bandwidth",
            RemoteCommandUtils.toMirror("gliff-server --stdio --headless --low-bandwidth")
        )
        assertEquals(
            "gliff-server --stdio --output DP-1",
            RemoteCommandUtils.toMirror("gliff-server --stdio --output DP-1")
        )
    }

    @Test
    fun plansLaptopMatchForMirrorAnd4kUltrawideForHeadless() {
        val mirrorProfile = HostProfile(
            id = "p-1",
            name = "Laptop Mirror",
            transportType = TransportType.SSH,
            host = "100.64.0.10",
            username = "shilai",
            remoteCommand = "gliff-server --stdio --output auto"
        )
        val mirrorPlan = WindowLaunchPlanner.planNewWindow(
            profile = mirrorProfile,
            isConnected = true,
            connectedHeadless = false,
            isSavedProfile = true,
            sourceGeometry = StreamGeometry(
                streamWidth = 3072,
                streamHeight = 1920,
                viewWidth = 3072,
                viewHeight = 1920,
                scaleMilli = 2000
            )
        )
        assertEquals(
            NewWindowLaunchPlan(
                profileId = "p-1",
                tcpEndpoint = null,
                forceHeadless = true,
                resolutionSpec = "3072x1920@2.0"
            ),
            mirrorPlan
        )

        val headlessProfile = mirrorProfile.copy(remoteCommand = "gliff-server --stdio --headless")
        val headlessPlan = WindowLaunchPlanner.planNewWindow(
            profile = headlessProfile,
            isConnected = false,
            connectedHeadless = false,
            isSavedProfile = true
        )
        assertEquals(
            NewWindowLaunchPlan(
                profileId = "p-1",
                tcpEndpoint = null,
                forceHeadless = true,
                resolutionSpec = "3840x1600@2.0"
            ),
            headlessPlan
        )
    }

    @Test
    fun plansEphemeralTcpDevWindowsAccordingToServerHeadlessState() {
        val tcpProfile = HostProfile(
            id = "tcp-1",
            name = "TCP 127.0.0.1:9000",
            transportType = TransportType.TCP,
            host = "127.0.0.1",
            port = 9000
        )

        val tcpMirrorPlan = WindowLaunchPlanner.planNewWindow(
            profile = tcpProfile,
            isConnected = true,
            connectedHeadless = false,
            isSavedProfile = false
        )
        assertEquals(
            NewWindowLaunchPlan(
                profileId = null,
                tcpEndpoint = "127.0.0.1:9000",
                forceHeadless = false,
                resolutionSpec = null
            ),
            tcpMirrorPlan
        )

        val tcpHeadlessPlan = WindowLaunchPlanner.planNewWindow(
            profile = tcpProfile,
            isConnected = true,
            connectedHeadless = true,
            isSavedProfile = false
        )
        assertEquals(
            NewWindowLaunchPlan(
                profileId = null,
                tcpEndpoint = "127.0.0.1:9000",
                forceHeadless = false,
                resolutionSpec = "3840x1600@2.0"
            ),
            tcpHeadlessPlan
        )
    }

    @Test
    fun appliesLaunchOverridesWithoutMutatingBaseSemantics() {
        val baseMirror = HostProfile(
            id = "p-1",
            name = "Laptop",
            transportType = TransportType.SSH,
            host = "100.64.0.10",
            username = "shilai",
            remoteCommand = "gliff-server --stdio --output auto",
            resolutionMode = ResolutionMode.CUSTOM,
            fixedWidth = 1920,
            fixedHeight = 1080,
            fixedScale = 1.0f
        )

        val (fromMirror, mirrorOverridden) = WindowLaunchPlanner.applyLaunchOverrides(
            baseProfile = baseMirror,
            forceHeadless = true,
            resolutionOverride = null
        )
        assertTrue(mirrorOverridden)
        assertEquals("gliff-server --stdio --headless", fromMirror.remoteCommand)
        assertEquals(ResolutionMode.MATCH_COMPUTER, fromMirror.resolutionMode)

        val spec = WindowLaunchPlanner.parseResolutionSpec(WindowLaunchPlanner.ULTRAWIDE_4K_SPEC)
        assertEquals(Triple(3840, 1600, 2.0f), spec)
        assertNull(WindowLaunchPlanner.parseResolutionSpec("bad-spec"))

        val (fromHeadless, headlessOverridden) = WindowLaunchPlanner.applyLaunchOverrides(
            baseProfile = baseMirror.copy(remoteCommand = "gliff-server --stdio --headless"),
            forceHeadless = true,
            resolutionOverride = spec
        )
        assertTrue(headlessOverridden)
        assertEquals("gliff-server --stdio --headless", fromHeadless.remoteCommand)
        assertEquals(ResolutionMode.CUSTOM, fromHeadless.resolutionMode)
        assertEquals(3840, fromHeadless.fixedWidth)
        assertEquals(1600, fromHeadless.fixedHeight)
        assertEquals(2.0f, fromHeadless.fixedScale, 0.001f)
    }

    @Test
    fun resolvesInitialConnectGeometryForHeadlessVsMirror() {
        val mirrorProfile = HostProfile(
            id = "p-1",
            name = "Laptop",
            transportType = TransportType.SSH,
            host = "100.64.0.10",
            username = "shilai",
            remoteCommand = "gliff-server --stdio --output auto",
            resolutionMode = ResolutionMode.MATCH_COMPUTER
        )
        assertEquals(
            Triple(0, 0, HostProfile.DEFAULT_COMPUTER_SCALE),
            WindowLaunchPlanner.resolveInitialConnectGeometry(
                profile = mirrorProfile,
                ephemeralOverrides = false,
                surfaceWidth = 1920,
                surfaceHeight = 1080,
                surfaceScale = 1.0f
            )
        )

        val headlessProfile = mirrorProfile.copy(remoteCommand = "gliff-server --stdio --headless")
        assertEquals(
            Triple(3840, 1600, 2.0f),
            WindowLaunchPlanner.resolveInitialConnectGeometry(
                profile = headlessProfile,
                ephemeralOverrides = false,
                surfaceWidth = 1920,
                surfaceHeight = 1080,
                surfaceScale = 1.0f
            )
        )

        // Ephemeral mirror->headless override still probes host laptop screen (0x0) when no geometry was passed
        assertEquals(
            Triple(0, 0, HostProfile.DEFAULT_COMPUTER_SCALE),
            WindowLaunchPlanner.resolveInitialConnectGeometry(
                profile = headlessProfile,
                ephemeralOverrides = true,
                surfaceWidth = 1920,
                surfaceHeight = 1080,
                surfaceScale = 1.0f
            )
        )
    }

    @Test
    fun resolves4kUltrawideSpatialWindowDimensions() {
        // 3840x1600 @ 2.0x -> exact 1920x800 dp (3840x1600 px at density=2.0)
        val (w2x, h2x) = SpatialWindowSizing.resolveDp(3840, 1600, 2000)
        assertEquals(1920f, w2x, 0.5f)
        assertEquals(800f, h2x, 0.5f)

        // 3840x1600 @ 1.5x -> exact unclamped 2560x1066.67 dp (fits inside PICO OS 6.3 2700x1800 dp cap)
        val (w1, h1) = SpatialWindowSizing.resolveDp(3840, 1600, 1500)
        assertEquals(2560f, w1, 0.5f)
        assertEquals(1066.67f, h1, 0.5f)

        // gliff-server clean_mode(3840, 1600, 1.5) yields 3840x1596 -> exact 2560x1064 dp
        val (w2, h2) = SpatialWindowSizing.resolveDp(3840, 1596, 1500)
        assertEquals(2560f, w2, 0.5f)
        assertEquals(1064f, h2, 0.5f)
    }
}
