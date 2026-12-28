package com.gliff.space.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gliff.space.core.ConnectionState
import com.gliff.space.core.DeskLayoutPreset
import com.gliff.space.core.DiscoveredLanHost
import com.gliff.space.core.HostProfile
import com.gliff.space.core.RemoteCommandUtils
import com.gliff.space.core.ResolutionMode
import com.gliff.space.core.TransportType
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.hover.SpatialHoverEffectGroup
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.hover.spatialHoverEffectGroup
import com.pico.spatial.ui.foundation.hover.tween
import com.pico.spatial.ui.platform.LocalAudioEffectPlayer
import com.pico.spatial.ui.platform.LocalSpatialAudioEffectConfiguration
import com.pico.spatial.ui.platform.SpatialAudioEffectConfiguration

data class ActiveSessionBannerUi(
    val profile: HostProfile,
    val title: String,
    val endpoint: String,
    val modeLabel: String,
    val state: ConnectionState,
    val statusBadge: String,
    val statusMessage: String,
    val reconnectBanner: String,
    val isConnecting: Boolean
)

data class LaunchHostCardUi(
    val profile: HostProfile,
    val title: String,
    val endpoint: String,
    val modeLabel: String,
    val isHeadless: Boolean,
    val displaySummary: String
)

data class LaunchScreenUiState(
    val activeSession: ActiveSessionBannerUi? = null,
    val savedHosts: List<LaunchHostCardUi> = emptyList(),
    val discoveredLanHosts: List<DiscoveredLanHost> = emptyList()
)

object LaunchScreenFormatter {
    fun modeLabel(profile: HostProfile): String = when (profile.transportType) {
        TransportType.TCP -> "TCP"
        TransportType.SSH -> if (RemoteCommandUtils.isHeadless(profile.remoteCommand)) {
            "Headless"
        } else {
            "Mirror"
        }
    }

    fun compactEndpoint(profile: HostProfile): String = when (profile.transportType) {
        TransportType.TCP -> "${profile.host}:${profile.port}"
        TransportType.SSH -> {
            val userPrefix = if (profile.username.isNotBlank()) "${profile.username}@" else ""
            val portSuffix = if (profile.port != 22) ":${profile.port}" else ""
            "$userPrefix${profile.host}$portSuffix"
        }
    }

    fun displaySummary(profile: HostProfile): String {
        val base = when (profile.resolutionMode) {
            ResolutionMode.FIT_WINDOW -> "Fit Spatial Window"
            ResolutionMode.CUSTOM -> {
                val s = profile.fixedScale
                val scaleLabel = if (s % 1f == 0f) "${s.toInt()}×" else "%.1f×".format(s)
                "${profile.fixedWidth}×${profile.fixedHeight} · $scaleLabel"
            }
            ResolutionMode.MATCH_COMPUTER -> {
                if (profile.transportType == TransportType.SSH &&
                    RemoteCommandUtils.isHeadless(profile.remoteCommand)
                ) {
                    "3840×1600 · 2× Ultrawide"
                } else {
                    "Match Computer Display"
                }
            }
        }
        val layoutSuffix = if (profile.deskLayout != DeskLayoutPreset.SINGLE) {
            " · ${profile.deskLayout.title}"
        } else {
            ""
        }
        return "$base$layoutSuffix"
    }

    fun statusBadge(state: ConnectionState, reconnectBanner: String): String = when {
        state == ConnectionState.CONNECTING -> "Connecting…"
        reconnectBanner.isNotEmpty() -> "Reconnecting"
        state == ConnectionState.ERROR -> "Connection Error"
        state == ConnectionState.CLOSED -> "Disconnected"
        else -> "Ready"
    }

    fun toHostCard(profile: HostProfile): LaunchHostCardUi = LaunchHostCardUi(
        profile = profile,
        title = profile.displayLabel(),
        endpoint = compactEndpoint(profile),
        modeLabel = modeLabel(profile),
        isHeadless = profile.transportType == TransportType.SSH &&
            RemoteCommandUtils.isHeadless(profile.remoteCommand),
        displaySummary = displaySummary(profile)
    )
}

// Cloud Crystal Day Theme palette tuned for 1.75–3.0 m spatial viewing legibility
private val LaunchCanvasTop = Color(0xFFDDE9F8)
private val LaunchCanvasMid = Color(0xFFEAF2FC)
private val LaunchCanvasBottom = Color(0xFFDFEAF7)
private val LaunchBloomTop = Color(0xA8FFFFFF)

private val LaunchInkPrimary = Color(0xFF1C1E21)
private val LaunchInkSecondary = Color(0xBD1C1E21)
private val LaunchInkMuted = Color(0x8A1C1E21)
private val LaunchPicoBlue = Color(0xFF2563EB)
private val LaunchPicoBlueBright = Color(0xFF3377FF)
private val LaunchPicoBlueTint = Color(0x1C2563EB)
private val LaunchPicoBlueHover = Color(0x222563EB)

private val LaunchCardRest = Color(0xD4FFFFFF)
private val LaunchCardHover = Color(0xFFFFFFFF)
private val LaunchCardBorder = Color(0xF0FFFFFF)
private val LaunchBannerSurface = Color(0xDCFFFFFF)
private val LaunchDivider = Color(0x1C1C1E21)
private val LaunchHoverPillWhite = Color(0xF2FFFFFF)
private val LaunchNeutralTagBg = Color(0x141C1E21)

private val LaunchStatusAmber = Color(0xFFD97706)
private val LaunchStatusAmberBg = Color(0x18D97706)
private val LaunchStatusRed = Color(0xFFDC2626)
private val LaunchStatusRedBg = Color(0x18DC2626)
private val LaunchStatusSlate = Color(0xFF475569)

/**
 * Distance-optimized PICO OS 6.3 Cloud Crystal launch & host-picker screen.
 *
 * Designed for comfortable 1.75–3.0 m reading and effortless eye-gaze / controller selection:
 * - Large spatial typography (`44sp` hero, `28sp` host titles, `19sp` endpoints, `21sp` actions).
 * - Spacious 2-column host cards (`minHeight = 196.dp`) where pinching anywhere on a card connects.
 * - Compositor-level [spatialHoverEffect] + [SpatialHoverEffectGroup] frosted-white capsules for
 *   crisp eye-focus feedback and native PICO spatial click audio.
 */
@Composable
fun SpatialLaunchScreen(
    state: LaunchScreenUiState,
    onAddHost: () -> Unit,
    onQuickPair: () -> Unit = {},
    onConnectHost: (HostProfile) -> Unit,
    onEditHost: (HostProfile) -> Unit,
    onWakeHost: (HostProfile) -> Unit = {},
    onPickLanHost: (DiscoveredLanHost) -> Unit = {},
    onReconnectActive: () -> Unit,
    onEditActive: () -> Unit
) {
    val audioEffectPlayer = rememberSpatialSystemAudioPlayer()
    CompositionLocalProvider(
        LocalAudioEffectPlayer provides audioEffectPlayer,
        LocalSpatialAudioEffectConfiguration provides SpatialAudioEffectConfiguration.Default
    ) {
        PicoTheme {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(LaunchCanvasTop, LaunchCanvasMid, LaunchCanvasBottom)
                        )
                    )
            ) {
                // Soft upper daylight bloom for calm Cloud Crystal depth
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(LaunchBloomTop, Color.Transparent)
                            )
                        )
                )

                val useTwoColumns = maxWidth >= 900.dp
                val horizontalPad = if (maxWidth >= 1100.dp) 80.dp else 44.dp
                val verticalPad = if (maxHeight >= 760.dp) 56.dp else 32.dp

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight)
                        .padding(horizontal = horizontalPad, vertical = verticalPad),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 1240.dp),
                        verticalArrangement = Arrangement.spacedBy(38.dp)
                    ) {
                        LaunchHeaderRow(
                            hasSavedHosts = state.savedHosts.isNotEmpty(),
                            onQuickPair = onQuickPair,
                            onAddHost = onAddHost
                        )

                        state.activeSession?.let { banner ->
                            ActiveSessionBanner(
                                banner = banner,
                                onWake = if (banner.profile.macAddress.isNotBlank()) {
                                    { onWakeHost(banner.profile) }
                                } else null,
                                onReconnect = onReconnectActive,
                                onEdit = onEditActive
                            )
                        }

                        if (state.savedHosts.isEmpty()) {
                            EmptyHostsHeroCard(
                                onQuickPair = onQuickPair,
                                onAddFirstHost = onAddHost
                            )
                        } else {
                            SavedHostsSection(
                                hosts = state.savedHosts,
                                useTwoColumns = useTwoColumns,
                                onConnectHost = onConnectHost,
                                onEditHost = onEditHost,
                                onWakeHost = onWakeHost
                            )
                        }

                        if (state.discoveredLanHosts.isNotEmpty()) {
                            NearbyLanHostsSection(
                                hosts = state.discoveredLanHosts,
                                onPickLanHost = onPickLanHost
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LaunchHeaderRow(
    hasSavedHosts: Boolean,
    onQuickPair: () -> Unit,
    onAddHost: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Crisp spatial brand badge
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(LaunchPicoBlueBright, LaunchPicoBlue)
                        )
                    )
                    .border(1.dp, Color(0x66FFFFFF), RoundedCornerShape(22.dp)),
                contentAlignment = Alignment.Center
            ) {
                BasicText(
                    text = "G",
                    style = TextStyle(
                        color = Color.White,
                        fontSize = 36.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.8).sp
                    )
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(
                    text = "Gliff Space",
                    style = TextStyle(
                        color = LaunchInkPrimary,
                        fontSize = 48.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-1.0).sp
                    )
                )
                BasicText(
                    text = "Spatial Hyprland remote desktop",
                    style = TextStyle(
                        color = LaunchInkSecondary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Medium
                    )
                )
            }
        }

        if (hasSavedHosts) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LaunchGhostActionButton(
                    label = "Quick Pair",
                    accent = false,
                    enabled = true,
                    onClick = onQuickPair
                )
                LaunchGhostActionButton(
                    label = "+ Add Host",
                    accent = true,
                    enabled = true,
                    onClick = onAddHost
                )
            }
        }
    }
}

@Composable
private fun ActiveSessionBanner(
    banner: ActiveSessionBannerUi,
    onWake: (() -> Unit)? = null,
    onReconnect: () -> Unit,
    onEdit: () -> Unit
) {
    val statusColor = when {
        banner.isConnecting || banner.reconnectBanner.isNotEmpty() -> LaunchStatusAmber
        banner.state == ConnectionState.ERROR -> LaunchStatusRed
        else -> LaunchStatusSlate
    }
    val badgeBg = when {
        banner.isConnecting || banner.reconnectBanner.isNotEmpty() -> LaunchStatusAmberBg
        banner.state == ConnectionState.ERROR -> LaunchStatusRedBg
        else -> LaunchNeutralTagBg
    }

    val shape = RoundedCornerShape(28.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(LaunchBannerSurface)
            .border(1.dp, LaunchCardBorder, shape)
            .padding(horizontal = 32.dp, vertical = 28.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(badgeBg)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(11.dp)
                            .clip(CircleShape)
                            .background(statusColor)
                    )
                    BasicText(
                        text = banner.statusBadge,
                        style = TextStyle(
                            color = statusColor,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    )
                }

                BasicText(
                    text = banner.modeLabel,
                    style = TextStyle(
                        color = LaunchInkMuted,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                )
            }

            BasicText(
                text = banner.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = LaunchInkPrimary,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.5).sp
                )
            )

            BasicText(
                text = banner.endpoint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = LaunchInkSecondary,
                    fontSize = 19.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium
                )
            )

            val detailLine = buildString {
                if (banner.statusMessage.isNotBlank()) append(banner.statusMessage)
                if (banner.reconnectBanner.isNotBlank()) {
                    if (isNotEmpty()) append("  ·  ")
                    append(banner.reconnectBanner)
                }
            }
            if (detailLine.isNotEmpty()) {
                BasicText(
                    text = detailLine,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        color = if (banner.state == ConnectionState.ERROR) {
                            LaunchStatusRed
                        } else {
                            LaunchInkSecondary
                        },
                        fontSize = 19.sp,
                        lineHeight = 26.sp,
                        fontWeight = FontWeight.Medium
                    )
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (onWake != null && !banner.isConnecting) {
                LaunchGhostActionButton(
                    label = "Wake",
                    accent = false,
                    enabled = true,
                    onClick = onWake
                )
            }
            LaunchGhostActionButton(
                label = "Edit",
                accent = false,
                enabled = true,
                onClick = onEdit
            )
            LaunchGhostActionButton(
                label = if (banner.isConnecting) "Connecting…" else "Reconnect",
                accent = true,
                enabled = !banner.isConnecting,
                onClick = onReconnect
            )
        }
    }
}

@Composable
private fun EmptyHostsHeroCard(
    onQuickPair: () -> Unit,
    onAddFirstHost: () -> Unit
) {
    val shape = RoundedCornerShape(32.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(LaunchCardRest)
            .border(1.dp, LaunchCardBorder, shape)
            .padding(horizontal = 56.dp, vertical = 64.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        BasicText(
            text = "Connect your Linux desktop",
            style = TextStyle(
                color = LaunchInkPrimary,
                fontSize = 36.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.6).sp
            )
        )
        BasicText(
            text = "Stream Hyprland over SSH or TCP with gliff-server as a crisp spatial workspace.",
            modifier = Modifier.widthIn(max = 760.dp),
            style = TextStyle(
                color = LaunchInkSecondary,
                fontSize = 22.sp,
                lineHeight = 32.sp,
                fontWeight = FontWeight.Medium
            )
        )
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            LaunchGhostActionButton(
                label = "Quick Pair (PIN / Code)",
                accent = true,
                enabled = true,
                large = true,
                onClick = onQuickPair
            )
            LaunchGhostActionButton(
                label = "+ Add Manually",
                accent = false,
                enabled = true,
                large = true,
                onClick = onAddFirstHost
            )
        }
    }
}

@Composable
private fun SavedHostsSection(
    hosts: List<LaunchHostCardUi>,
    useTwoColumns: Boolean,
    onConnectHost: (HostProfile) -> Unit,
    onEditHost: (HostProfile) -> Unit,
    onWakeHost: (HostProfile) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            BasicText(
                text = "SAVED HOSTS (${hosts.size})",
                style = TextStyle(
                    color = LaunchInkMuted,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp
                )
            )
            BasicText(
                text = "Select any host card to connect",
                style = TextStyle(
                    color = LaunchInkMuted,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium
                )
            )
        }

        if (useTwoColumns && hosts.size >= 2) {
            val rows = hosts.chunked(2)
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                for (rowHosts in rows) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(24.dp)
                    ) {
                        for (host in rowHosts) {
                            LaunchHostCard(
                                host = host,
                                modifier = Modifier.weight(1f),
                                onConnect = { onConnectHost(host.profile) },
                                onEdit = { onEditHost(host.profile) },
                                onWake = if (host.profile.macAddress.isNotBlank()) {
                                    { onWakeHost(host.profile) }
                                } else null
                            )
                        }
                        if (rowHosts.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                for (host in hosts) {
                    LaunchHostCard(
                        host = host,
                        modifier = Modifier.fillMaxWidth(),
                        onConnect = { onConnectHost(host.profile) },
                        onEdit = { onEditHost(host.profile) },
                        onWake = if (host.profile.macAddress.isNotBlank()) {
                            { onWakeHost(host.profile) }
                        } else null
                    )
                }
            }
        }
    }
}

@Composable
private fun LaunchHostCard(
    host: LaunchHostCardUi,
    modifier: Modifier = Modifier,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onWake: (() -> Unit)? = null
) {
    val cardHoverGroup = remember(host.profile.id) { SpatialHoverEffectGroup.obtain() }
    val cardShape = RoundedCornerShape(30.dp)

    Box(
        modifier = modifier
            .heightIn(min = 248.dp)
            .clip(cardShape)
            .background(LaunchCardRest)
            .border(1.5.dp, LaunchCardBorder, cardShape)
            .spatialHoverEffectGroup(
                cardHoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger)
            )
            .clickable(onClick = onConnect)
    ) {
        // Compositor-driven eye-focus highlight lifting the card to luminous Cloud Crystal white
        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(cardShape)
                .spatialHoverEffectGroup(
                    cardHoverGroup.behavior(SpatialHoverEffectGroup.Behavior.TriggerAndResponder)
                )
                .spatialHoverEffect { ctx ->
                    animation(tween(durationMillis = 120)) {
                        alpha(if (ctx.isActive) 1f else 0f)
                    }
                }
                .background(LaunchCardHover)
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 36.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Top row: large host title + concise mode badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                BasicText(
                    text = host.title,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        color = LaunchInkPrimary,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.5).sp
                    )
                )
                Spacer(modifier = Modifier.width(14.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (host.isHeadless) LaunchPicoBlueTint else LaunchNeutralTagBg)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    BasicText(
                        text = host.modeLabel,
                        style = TextStyle(
                            color = if (host.isHeadless) LaunchPicoBlue else LaunchInkSecondary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    )
                }
            }

            // Middle: monospace endpoint + display preset
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BasicText(
                    text = host.endpoint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        color = LaunchInkSecondary,
                        fontSize = 22.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium
                    )
                )
                BasicText(
                    text = host.displaySummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        color = LaunchInkMuted,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium
                    )
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(LaunchDivider)
            )

            // Bottom row: primary Connect cue + independent Edit hover-capsule button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                BasicText(
                    text = "Connect  →",
                    style = TextStyle(
                        color = LaunchPicoBlue,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (onWake != null) {
                        LaunchCardSecondaryButton(label = "Wake", onClick = onWake)
                    }
                    LaunchCardSecondaryButton(label = "Edit", onClick = onEdit)
                }
            }
        }
    }
}

@Composable
private fun LaunchCardSecondaryButton(
    label: String,
    onClick: () -> Unit
) {
    val hoverGroup = remember(label) { SpatialHoverEffectGroup.obtain() }
    val shape = RoundedCornerShape(18.dp)

    Box(
        modifier = Modifier
            .heightIn(min = 56.dp)
            .clip(shape)
            .spatialHoverEffectGroup(
                hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger)
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(shape)
                .spatialHoverEffectGroup(
                    hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.TriggerAndResponder)
                )
                .spatialHoverEffect { ctx ->
                    animation(tween(durationMillis = 120)) {
                        alpha(if (ctx.isActive) 1f else 0f)
                    }
                }
                .background(LaunchPicoBlueHover)
        )
        BasicText(
            text = label,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            style = TextStyle(
                color = LaunchInkSecondary,
                fontSize = 21.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
    }
}

/**
 * Eye-focus-only Cloud Crystal action button: clean typography at rest (PICO blue for primary
 * actions, crisp dark ink for secondary), revealing a frosted-white capsule via compositor
 * [spatialHoverEffect] only when eye-focused / hovered.
 */
@Composable
private fun LaunchGhostActionButton(
    label: String,
    accent: Boolean,
    enabled: Boolean,
    large: Boolean = false,
    onClick: () -> Unit
) {
    val hoverGroup = remember(label, accent, large) { SpatialHoverEffectGroup.obtain() }
    val shape = RoundedCornerShape(if (large) 24.dp else 22.dp)
    val inkColor = when {
        !enabled -> LaunchInkMuted
        accent -> LaunchPicoBlue
        else -> LaunchInkPrimary
    }

    Box(
        modifier = Modifier
            .heightIn(min = if (large) 76.dp else 66.dp)
            .clip(shape)
            .spatialHoverEffectGroup(
                hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger)
            )
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (enabled) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clip(shape)
                    .spatialHoverEffectGroup(
                        hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.TriggerAndResponder)
                    )
                    .spatialHoverEffect { ctx ->
                        animation(tween(durationMillis = 120)) {
                            alpha(if (ctx.isActive) 1f else 0f)
                        }
                    }
                    .background(LaunchHoverPillWhite)
            )
        }
        BasicText(
            text = label,
            modifier = Modifier.padding(
                horizontal = if (large) 40.dp else 28.dp,
                vertical = if (large) 20.dp else 16.dp
            ),
            style = TextStyle(
                color = inkColor,
                fontSize = if (large) 26.sp else 23.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
    }
}

@Composable
private fun NearbyLanHostsSection(
    hosts: List<DiscoveredLanHost>,
    onPickLanHost: (DiscoveredLanHost) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        BasicText(
            text = "NEARBY ON LAN (mDNS SSH)",
            style = TextStyle(
                color = LaunchInkMuted,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.4.sp
            )
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            for (item in hosts.take(3)) {
                val shape = RoundedCornerShape(22.dp)
                val hoverGroup = remember(item.key) { SpatialHoverEffectGroup.obtain() }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(shape)
                        .background(LaunchCardRest)
                        .border(1.dp, LaunchCardBorder, shape)
                        .spatialHoverEffectGroup(
                            hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger)
                        )
                        .clickable { onPickLanHost(item) }
                ) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .clip(shape)
                            .spatialHoverEffectGroup(
                                hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.TriggerAndResponder)
                            )
                            .spatialHoverEffect { ctx ->
                                animation(tween(durationMillis = 120)) {
                                    alpha(if (ctx.isActive) 1f else 0f)
                                }
                            }
                            .background(LaunchCardHover)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            BasicText(
                                text = item.serviceName,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(
                                    color = LaunchInkPrimary,
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            )
                            BasicText(
                                text = "${item.hostAddress}:${item.port}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(
                                    color = LaunchInkSecondary,
                                    fontSize = 17.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            )
                        }
                        BasicText(
                            text = if (item.isPairingServer) "Pair →" else "+ Add",
                            style = TextStyle(
                                color = LaunchPicoBlue,
                                fontSize = 19.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        )
                    }
                }
            }
        }
    }
}
