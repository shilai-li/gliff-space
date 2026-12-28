package com.gliff.space.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gliff.space.core.ConnectionState
import com.gliff.space.core.WindowSide
import com.gliff.space.input.EvdevKeyMap
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.geometry.DpOffset3D
import com.pico.spatial.ui.foundation.geometry.NormalizedPoint3D
import com.pico.spatial.ui.foundation.hover.SpatialHoverEffectGroup
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.hover.spatialHoverEffectGroup
import com.pico.spatial.ui.foundation.hover.tween
import com.pico.spatial.ui.foundation.window.Augment
import com.pico.spatial.ui.foundation.window.AugmentContentAlignment
import com.pico.spatial.ui.foundation.window.WindowSizeBehaviors
import com.pico.spatial.ui.platform.LocalAudioEffectPlayer
import com.pico.spatial.ui.platform.LocalSpatialAudioEffectConfiguration
import com.pico.spatial.ui.platform.SpatialAudioEffectConfiguration
import com.pico.spatial.ui.platform.SpatialSoundEffect

data class TabChipUi(
    val tabId: String,
    val label: String,
    val state: ConnectionState,
    val isActive: Boolean
)

data class ControlBarUiState(
    val tabs: List<TabChipUi> = emptyList(),
    val hasActiveTab: Boolean = false,
    val reconnectingBanner: String = "",
    val isConnected: Boolean = false,
    val resolutionLabel: String = "Res",
    val keyboardLabel: String = "KB",
    val softKeyboardVisible: Boolean = false,
    val activeModifiers: Set<Int> = emptySet(),
    val keysLabel: String = "Super",
    val keysActive: Boolean = false,
    val showAudio: Boolean = false,
    val audioLabel: String = "Audio",
    val audioEnabled: Boolean = false,
    val showMic: Boolean = false,
    val micLabel: String = "Mic",
    val micEnabled: Boolean = false,
    val showOmarchy: Boolean = false,
    val showCapture: Boolean = false,
    val captureLabel: String = "Lock Mouse",
    val pointerCaptured: Boolean = false,
    val leftWingOpen: Boolean = false,
    val rightWingOpen: Boolean = false,
    val collapsed: Boolean = false,
    val activePanel: ActiveBottomPanel = ActiveBottomPanel.NONE
)

// Native PICO OS 6.3 Cloud Crystal day-theme colors matching system Settings UI.
// Base container is completely transparent so Augment's native frosted-glass material shines
// through; individual button capsules stay invisible (alpha 0) until eye-focused/hovered via
// compositor-side SpatialHoverEffect.
private val HoverPillWhite = Color(0xEBFFFFFF)
private val HoverCloseWhite = Color(0xCCFFFFFF)

private val TextPrimary = Color(0xFF1C1E21)
private val TextSecondary = Color(0xB31C1E21)
private val TextActiveAccent = Color(0xFF2563EB) // PICO semantic interaction blue
private val TextAmber = Color(0xFFB45309)
private val DividerColor = Color(0x331C1E21)

private val DotConnected = Color(0xFF16A34A)
private val DotConnecting = Color(0xFFD97706)
private val DotError = Color(0xFFEF4444)
private val DotIdle = Color(0xFF64748B)

/**
 * Floating PICO SpatialUI [Augment] control bar styled after PICO OS 6.3's native Cloud Crystal
 * day theme (matching system Settings):
 *
 * - Anchored strictly below the bottom edge of the desktop window (`BottomFront` + `TopCenter` +
 *   downward offset) so zero pixels of the remote desktop surface are covered.
 * - Leaves the Augment container transparent so PICO OS 6.3's native frosted-glass material
 *   (`enableMaterialBackground = true`, `32dp` radius) renders cleanly.
 * - Uses compositor-level [spatialHoverEffect] + [SpatialHoverEffectGroup] so idle buttons render
 *   as clean text on glass and ONLY the eye-focused / hovered button reveals its frosted-white
 *   Cloud Crystal capsule.
 * - Marked `focusable = false` so keyboard and Super-key focus always stay on the desktop surface.
 */
@Composable
fun SpatialControlAugment(
    state: ControlBarUiState,
    statsSummaryState: State<String>,
    composingTextState: State<String>,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onResolutionClick: () -> Unit,
    onKeyboardClick: () -> Unit,
    onCommitComposing: () -> Unit,
    onVirtualKeyTap: (Int) -> Unit,
    onToggleStickyModifier: (Int) -> Unit,
    onKeysClick: () -> Unit,
    onAudioClick: () -> Unit,
    onMicClick: () -> Unit,
    onOmarchyClick: () -> Unit,
    onCaptureClick: () -> Unit,
    onConfigClick: () -> Unit,
    onAddHostClick: () -> Unit,
    onNewWindowSide: (WindowSide) -> Unit,
    onToggleCollapse: () -> Unit
) {
    Augment(
        anchor = NormalizedPoint3D.BottomFront,
        alignment = AugmentContentAlignment.TopCenter,
        offset = DpOffset3D(0.dp, 24.dp, 16.dp),
        cornerRadius = 32.dp,
        enableMaterialBackground = true,
        focusable = false,
        windowSizeBehaviors = WindowSizeBehaviors.Adaptive
    ) {
        val audioEffectPlayer = rememberSpatialSystemAudioPlayer()
        CompositionLocalProvider(
            LocalAudioEffectPlayer provides audioEffectPlayer,
            LocalSpatialAudioEffectConfiguration provides SpatialAudioEffectConfiguration.Default
        ) {
            PicoTheme {
                if (state.collapsed && state.isConnected) {
                    CollapsedBar(
                        state = state,
                        statsSummaryState = statsSummaryState,
                        onExpand = onToggleCollapse
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (state.isConnected && state.softKeyboardVisible) {
                            ComposingPreviewRow(
                                composingTextState = composingTextState,
                                onCommit = onCommitComposing
                            )
                            ModifierStripRow(
                                activeModifiers = state.activeModifiers,
                                onTapKey = onVirtualKeyTap,
                                onToggleModifier = onToggleStickyModifier
                            )
                            Box(
                                modifier = Modifier
                                    .width(360.dp)
                                    .height(1.dp)
                                    .background(DividerColor)
                            )
                        }
                        ExpandedBar(
                            state = state,
                            statsSummaryState = statsSummaryState,
                            onSelectTab = onSelectTab,
                            onCloseTab = onCloseTab,
                            onResolutionClick = onResolutionClick,
                            onKeyboardClick = onKeyboardClick,
                            onKeysClick = onKeysClick,
                            onAudioClick = onAudioClick,
                            onMicClick = onMicClick,
                            onOmarchyClick = onOmarchyClick,
                            onCaptureClick = onCaptureClick,
                            onConfigClick = onConfigClick,
                            onAddHostClick = onAddHostClick,
                            onNewWindowSide = onNewWindowSide,
                            onCollapse = onToggleCollapse
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CollapsedBar(
    state: ControlBarUiState,
    statsSummaryState: State<String>,
    onExpand: () -> Unit
) {
    val activeLabel = state.tabs.firstOrNull { it.isActive }?.label ?: "Gliff Space"
    val hoverGroup = remember { SpatialHoverEffectGroup.obtain() }
    val shape = RoundedCornerShape(32.dp)
    Box(
        modifier = Modifier
            .padding(horizontal = 6.dp, vertical = 6.dp)
            .width(IntrinsicSize.Max)
            .clip(shape)
            .spatialHoverEffectGroup(hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger))
            .clickable(onClick = onExpand),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(shape)
                .spatialHoverEffectGroup(hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.TriggerAndResponder))
                .spatialHoverEffect { ctx ->
                    animation(tween(durationMillis = 120)) {
                        alpha(if (ctx.isActive) 1f else 0f)
                    }
                }
                .background(HoverPillWhite)
        )
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(DotConnected)
            )
            BasicText(
                text = activeLabel,
                style = TextStyle(
                    color = TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            StatsSummaryText(statsSummaryState = statsSummaryState, modifier = Modifier)
            BasicText(
                text = "▲",
                style = TextStyle(
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            )
        }
    }
}

@Composable
private fun ComposingPreviewRow(
    composingTextState: State<String>,
    onCommit: () -> Unit
) {
    val text = composingTextState.value
    if (text.isEmpty()) return
    Row(
        modifier = Modifier
            .padding(start = 16.dp, end = 12.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        BasicText(
            text = text,
            modifier = Modifier.widthIn(max = 460.dp),
            style = TextStyle(
                color = TextPrimary,
                fontSize = 13.sp,
                fontStyle = FontStyle.Italic,
                fontWeight = FontWeight.Medium
            ),
            maxLines = 1,
            overflow = TextOverflow.StartEllipsis
        )
        EyeHoverPill(
            label = "Send",
            active = true,
            onClick = onCommit
        )
    }
    Box(
        modifier = Modifier
            .width(360.dp)
            .height(1.dp)
            .background(DividerColor)
    )
}

@Composable
private fun ModifierStripRow(
    activeModifiers: Set<Int>,
    onTapKey: (Int) -> Unit,
    onToggleModifier: (Int) -> Unit
) {
    Row(
        modifier = Modifier
            .horizontalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        EyeHoverPill(label = "Esc", active = false, onClick = { onTapKey(EvdevKeyMap.KEY_ESC) })
        EyeHoverPill(label = "Tab", active = false, onClick = { onTapKey(EvdevKeyMap.KEY_TAB) })
        BarDivider()
        EyeHoverPill(
            label = "Ctrl",
            active = EvdevKeyMap.KEY_LEFTCTRL in activeModifiers,
            onClick = { onToggleModifier(EvdevKeyMap.KEY_LEFTCTRL) }
        )
        EyeHoverPill(
            label = "Alt",
            active = EvdevKeyMap.KEY_LEFTALT in activeModifiers,
            onClick = { onToggleModifier(EvdevKeyMap.KEY_LEFTALT) }
        )
        EyeHoverPill(
            label = "Super",
            active = EvdevKeyMap.KEY_LEFTMETA in activeModifiers,
            onClick = { onToggleModifier(EvdevKeyMap.KEY_LEFTMETA) }
        )
        EyeHoverPill(
            label = "Shift",
            active = EvdevKeyMap.KEY_LEFTSHIFT in activeModifiers,
            onClick = { onToggleModifier(EvdevKeyMap.KEY_LEFTSHIFT) }
        )
        BarDivider()
        EyeHoverPill(label = "←", active = false, onClick = { onTapKey(EvdevKeyMap.KEY_LEFT) })
        EyeHoverPill(label = "↓", active = false, onClick = { onTapKey(EvdevKeyMap.KEY_DOWN) })
        EyeHoverPill(label = "↑", active = false, onClick = { onTapKey(EvdevKeyMap.KEY_UP) })
        EyeHoverPill(label = "→", active = false, onClick = { onTapKey(EvdevKeyMap.KEY_RIGHT) })
        BarDivider()
        EyeHoverPill(label = "Del", active = false, onClick = { onTapKey(EvdevKeyMap.KEY_DELETE) })
    }
}

@Composable
private fun ExpandedBar(
    state: ControlBarUiState,
    statsSummaryState: State<String>,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onResolutionClick: () -> Unit,
    onKeyboardClick: () -> Unit,
    onKeysClick: () -> Unit,
    onAudioClick: () -> Unit,
    onMicClick: () -> Unit,
    onOmarchyClick: () -> Unit,
    onCaptureClick: () -> Unit,
    onConfigClick: () -> Unit,
    onAddHostClick: () -> Unit,
    onNewWindowSide: (WindowSide) -> Unit,
    onCollapse: () -> Unit
) {
    var pickingWindowSide by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        for (tab in state.tabs) {
            TabChip(
                tab = tab,
                onSelect = { onSelectTab(tab.tabId) },
                onClose = { onCloseTab(tab.tabId) }
            )
        }

        if (state.tabs.isNotEmpty()) {
            BarDivider()
        }

        if (state.reconnectingBanner.isNotEmpty()) {
            BasicText(
                text = state.reconnectingBanner,
                modifier = Modifier.padding(horizontal = 6.dp),
                style = TextStyle(
                    color = TextAmber,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold
                ),
                maxLines = 1
            )
        } else {
            StatsSummaryText(
                statsSummaryState = statsSummaryState,
                modifier = Modifier.padding(horizontal = 6.dp),
                fontWeight = FontWeight.Medium
            )
        }

        if (state.isConnected) {
            EyeHoverPill(
                label = state.resolutionLabel,
                active = state.activePanel == ActiveBottomPanel.RESOLUTION,
                onClick = onResolutionClick
            )
            EyeHoverPill(
                label = state.keyboardLabel,
                active = state.softKeyboardVisible,
                onClick = onKeyboardClick
            )
            EyeHoverPill(
                label = state.keysLabel,
                active = state.keysActive,
                onClick = onKeysClick
            )
            if (state.showAudio) {
                EyeHoverPill(
                    label = state.audioLabel,
                    active = state.audioEnabled,
                    onClick = onAudioClick
                )
            }
            if (state.showMic) {
                EyeHoverPill(
                    label = state.micLabel,
                    active = state.micEnabled,
                    onClick = onMicClick
                )
            }
            if (state.showOmarchy) {
                EyeHoverPill(
                    label = "Omarchy",
                    active = state.activePanel == ActiveBottomPanel.OMARCHY,
                    onClick = onOmarchyClick
                )
            }
            if (state.showCapture) {
                EyeHoverPill(
                    label = state.captureLabel,
                    active = state.pointerCaptured,
                    onClick = onCaptureClick
                )
            }
            BarDivider()
        }

        if (state.hasActiveTab) {
            EyeHoverPill(
                label = "Config",
                active = state.activePanel == ActiveBottomPanel.EDIT_HOST,
                onClick = onConfigClick
            )
        }
        EyeHoverPill(
            label = "+ Host",
            active = state.activePanel == ActiveBottomPanel.ADD_HOST,
            onClick = onAddHostClick
        )
        if (pickingWindowSide) {
            EyeHoverPill(
                label = if (state.leftWingOpen) "← Left (Focus)" else "← Left",
                active = !state.leftWingOpen,
                onClick = {
                    pickingWindowSide = false
                    onNewWindowSide(WindowSide.LEFT)
                }
            )
            EyeHoverPill(
                label = if (state.rightWingOpen) "Right → (Focus)" else "Right →",
                active = !state.rightWingOpen,
                onClick = {
                    pickingWindowSide = false
                    onNewWindowSide(WindowSide.RIGHT)
                }
            )
            EyeHoverPill(
                label = "×",
                active = false,
                soundEffect = SpatialSoundEffect.OpClose,
                onClick = { pickingWindowSide = false }
            )
        } else {
            EyeHoverPill(
                label = "New Window",
                active = false,
                onClick = { pickingWindowSide = true }
            )
        }

        if (state.isConnected) {
            EyeHoverPill(
                label = "▾",
                active = false,
                onClick = onCollapse
            )
        }
    }
}

@Composable
private fun TabChip(
    tab: TabChipUi,
    onSelect: () -> Unit,
    onClose: () -> Unit
) {
    val dotColor = when (tab.state) {
        ConnectionState.CONNECTED -> DotConnected
        ConnectionState.CONNECTING -> DotConnecting
        ConnectionState.ERROR -> DotError
        ConnectionState.IDLE, ConnectionState.CLOSED -> DotIdle
    }
    val shape = RoundedCornerShape(18.dp)
    val tabHoverGroup = remember(tab.tabId) { SpatialHoverEffectGroup.obtain() }
    val closeHoverGroup = remember(tab.tabId) { SpatialHoverEffectGroup.obtain() }

    Box(
        modifier = Modifier
            .height(34.dp)
            .width(IntrinsicSize.Max)
            .clip(shape)
            .spatialHoverEffectGroup(tabHoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger))
            .clickable(onClick = onSelect),
        contentAlignment = Alignment.Center
    ) {
        // Frosted-white button capsule only visible when eye-focused/hovered
        Box(
            modifier = Modifier
                .matchParentSize()
                .clip(shape)
                .spatialHoverEffectGroup(tabHoverGroup.behavior(SpatialHoverEffectGroup.Behavior.TriggerAndResponder))
                .spatialHoverEffect { ctx ->
                    animation(tween(durationMillis = 120)) {
                        alpha(if (ctx.isActive) 1f else 0f)
                    }
                }
                .background(HoverPillWhite)
        )
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            BasicText(
                text = tab.label,
                style = TextStyle(
                    color = if (tab.isActive) TextPrimary else TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = if (tab.isActive) FontWeight.SemiBold else FontWeight.Medium
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val closeAudioConfig = remember {
                SpatialAudioEffectConfiguration.Default.copy(opClickEffect = SpatialSoundEffect.OpClose)
            }
            CompositionLocalProvider(LocalSpatialAudioEffectConfiguration provides closeAudioConfig) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .spatialHoverEffectGroup(closeHoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger))
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .clip(CircleShape)
                            .spatialHoverEffectGroup(closeHoverGroup.behavior(SpatialHoverEffectGroup.Behavior.TriggerAndResponder))
                            .spatialHoverEffect { ctx ->
                                animation(tween(durationMillis = 100)) {
                                    alpha(if (ctx.isActive) 1f else 0f)
                                }
                            }
                            .background(HoverCloseWhite)
                    )
                    BasicText(
                        text = "×",
                        style = TextStyle(
                            color = TextSecondary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                    )
                }
            }
        }
    }
}

/**
 * Ghost-on-glass Cloud Crystal action button: shows only crisp text at rest, and smoothly reveals
 * a frosted-white button capsule ONLY when eye-focused / hovered via PICO's [spatialHoverEffect].
 */
@Composable
private fun EyeHoverPill(
    label: String,
    active: Boolean,
    soundEffect: SpatialSoundEffect = SpatialSoundEffect.OpClick,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    val hoverGroup = remember(label) { SpatialHoverEffectGroup.obtain() }
    val audioConfig = remember(soundEffect) {
        if (soundEffect == SpatialSoundEffect.OpClick) {
            SpatialAudioEffectConfiguration.Default
        } else {
            SpatialAudioEffectConfiguration.Default.copy(opClickEffect = soundEffect)
        }
    }
    CompositionLocalProvider(LocalSpatialAudioEffectConfiguration provides audioConfig) {
        Box(
            modifier = Modifier
                .height(34.dp)
                .width(IntrinsicSize.Max)
                .clip(shape)
                .spatialHoverEffectGroup(hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger))
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clip(shape)
                    .spatialHoverEffectGroup(hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.TriggerAndResponder))
                    .spatialHoverEffect { ctx ->
                        animation(tween(durationMillis = 120)) {
                            alpha(if (ctx.isActive) 1f else 0f)
                        }
                    }
                    .background(HoverPillWhite)
            )
            BasicText(
                text = label,
                modifier = Modifier.padding(horizontal = 11.dp),
                style = TextStyle(
                    color = if (active) TextActiveAccent else TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                ),
                maxLines = 1
            )
        }
    }
}

@Composable
private fun StatsSummaryText(
    statsSummaryState: State<String>,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight = FontWeight.Normal
) {
    val summary = statsSummaryState.value
    if (summary.isNotEmpty()) {
        BasicText(
            text = summary,
            modifier = modifier,
            style = TextStyle(
                color = TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = fontWeight
            ),
            maxLines = 1
        )
    }
}

@Composable
private fun BarDivider() {
    Box(
        modifier = Modifier
            .padding(horizontal = 2.dp)
            .width(1.dp)
            .height(18.dp)
            .background(DividerColor)
    )
}
