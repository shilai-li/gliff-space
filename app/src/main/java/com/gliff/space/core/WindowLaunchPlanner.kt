package com.gliff.space.core

/**
 * Pure launch planning for initial connects and "New Window" (`btnNewWindow`):
 * - Mirror sessions (`--output auto`) stay at the host's native monitor resolution, and "New Window"
 *   from a mirror session launches an independent `--headless` window at that same laptop resolution.
 * - Headless sessions (`--headless`) default to `3072x1920 @ 2.0x` (1536x960 dp 16:10), both on
 *   initial connect and when spawning "New Window".
 */
data class NewWindowLaunchPlan(
    val profileId: String? = null,
    val tcpEndpoint: String? = null,
    val forceHeadless: Boolean = false,
    val resolutionSpec: String? = null
)

object WindowLaunchPlanner {
    const val ULTRAWIDE_4K_WIDTH = 3840
    const val ULTRAWIDE_4K_HEIGHT = 1600
    const val ULTRAWIDE_4K_SCALE = 2.0f
    const val ULTRAWIDE_4K_SPEC = "3840x1600@2.0"

    const val DEFAULT_HEADLESS_WIDTH = 3072
    const val DEFAULT_HEADLESS_HEIGHT = 1920
    const val DEFAULT_HEADLESS_SCALE = 2.0f
    const val DEFAULT_HEADLESS_SPEC = "3072x1920@2.0"

    fun isHeadlessSession(
        profile: HostProfile,
        isConnected: Boolean,
        connectedHeadless: Boolean
    ): Boolean = when (profile.transportType) {
        TransportType.SSH ->
            RemoteCommandUtils.isHeadless(profile.remoteCommand) || (isConnected && connectedHeadless)
        TransportType.TCP ->
            isConnected && connectedHeadless
    }

    fun planNewWindow(
        profile: HostProfile?,
        isConnected: Boolean,
        connectedHeadless: Boolean,
        isSavedProfile: Boolean,
        sourceGeometry: StreamGeometry? = null
    ): NewWindowLaunchPlan {
        if (profile == null) return NewWindowLaunchPlan()

        val profileId = if (isSavedProfile) profile.id else null
        val tcpEndpoint = if (!isSavedProfile && profile.transportType == TransportType.TCP) {
            "${profile.host}:${profile.port}"
        } else {
            null
        }
        if (profileId == null && tcpEndpoint == null) {
            return NewWindowLaunchPlan()
        }

        val sourceHeadless = isHeadlessSession(profile, isConnected, connectedHeadless)
        val forceHeadless = profile.transportType == TransportType.SSH
        val resolutionSpec = if (sourceHeadless) {
            DEFAULT_HEADLESS_SPEC
        } else if (isConnected && sourceGeometry != null &&
            sourceGeometry.viewWidth >= 64 && sourceGeometry.viewHeight >= 64
        ) {
            formatGeometrySpec(sourceGeometry)
        } else {
            null
        }

        return NewWindowLaunchPlan(
            profileId = profileId,
            tcpEndpoint = tcpEndpoint,
            forceHeadless = forceHeadless,
            resolutionSpec = resolutionSpec
        )
    }

    fun formatGeometrySpec(geometry: StreamGeometry): String {
        val streamW = geometry.streamWidth.coerceAtLeast(1).toFloat()
        val viewW = geometry.viewWidth.coerceAtLeast(1).toFloat()
        val rawScale = (geometry.scaleMilli.coerceAtLeast(500) / 1000f) * (viewW / streamW)
        val scale = (Math.round(rawScale * 100f) / 100f).coerceIn(0.5f, 4.0f)
        return "${geometry.viewWidth}x${geometry.viewHeight}@$scale"
    }

    fun applyLaunchOverrides(
        baseProfile: HostProfile,
        forceHeadless: Boolean,
        resolutionOverride: Triple<Int, Int, Float>?
    ): Pair<HostProfile, Boolean> {
        val updatedCmd = if (forceHeadless && baseProfile.transportType == TransportType.SSH) {
            RemoteCommandUtils.toHeadless(baseProfile.remoteCommand)
        } else {
            baseProfile.remoteCommand
        }
        val cmdChanged = updatedCmd != baseProfile.remoteCommand

        return when {
            resolutionOverride != null -> {
                baseProfile.copy(
                    remoteCommand = updatedCmd,
                    resolutionMode = ResolutionMode.CUSTOM,
                    fixedWidth = resolutionOverride.first,
                    fixedHeight = resolutionOverride.second,
                    fixedScale = resolutionOverride.third
                ) to true
            }
            forceHeadless -> {
                baseProfile.copy(
                    remoteCommand = updatedCmd,
                    resolutionMode = ResolutionMode.MATCH_COMPUTER
                ) to (cmdChanged || baseProfile.resolutionMode != ResolutionMode.MATCH_COMPUTER)
            }
            else -> baseProfile to false
        }
    }

    fun resolveInitialConnectGeometry(
        profile: HostProfile,
        ephemeralOverrides: Boolean,
        surfaceWidth: Int,
        surfaceHeight: Int,
        surfaceScale: Float
    ): Triple<Int, Int, Float> = when (profile.resolutionMode) {
        ResolutionMode.MATCH_COMPUTER -> {
            if (profile.transportType == TransportType.SSH) {
                if (!ephemeralOverrides && RemoteCommandUtils.isHeadless(profile.remoteCommand)) {
                    Triple(DEFAULT_HEADLESS_WIDTH, DEFAULT_HEADLESS_HEIGHT, DEFAULT_HEADLESS_SCALE)
                } else {
                    // 0x0 tells gliff_space_core to auto-probe the host's primary Hyprland monitor over SSH
                    Triple(0, 0, profile.fixedScale)
                }
            } else {
                Triple(profile.fixedWidth, profile.fixedHeight, profile.fixedScale)
            }
        }
        ResolutionMode.CUSTOM -> Triple(profile.fixedWidth, profile.fixedHeight, profile.fixedScale)
        ResolutionMode.FIT_WINDOW -> Triple(
            if (surfaceWidth >= 64) surfaceWidth else 1920,
            if (surfaceHeight >= 64) surfaceHeight else 1080,
            surfaceScale
        )
    }

    fun parseResolutionSpec(spec: String?): Triple<Int, Int, Float>? {
        if (spec.isNullOrBlank()) return null
        val (dims, scaleStr) = if ('@' in spec) {
            spec.substringBefore('@') to spec.substringAfter('@')
        } else {
            spec to "1.0"
        }
        val parts = dims.trim().lowercase().split('x')
        if (parts.size != 2) return null
        val w = parts[0].trim().toIntOrNull() ?: return null
        val h = parts[1].trim().toIntOrNull() ?: return null
        val s = scaleStr.trim().toFloatOrNull() ?: 1.0f
        if (w < 64 || h < 64) return null
        return Triple(w, h, s.coerceIn(0.5f, 4.0f))
    }
}
