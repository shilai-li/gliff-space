package com.gliff.space.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween as animTween
import androidx.compose.animation.expandIn
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gliff.space.core.DeskLayoutPreset
import com.gliff.space.core.HostProfile
import com.gliff.space.core.RemoteClipboardFileOffer
import com.gliff.space.core.RemoteCommandUtils
import com.gliff.space.core.ResolutionMode
import com.gliff.space.core.TransportType
import com.gliff.space.core.WakeOnLan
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
import java.util.UUID
import kotlin.math.abs

enum class ActiveBottomPanel {
    NONE,
    RESOLUTION,
    OMARCHY,
    QUICK_PAIR,
    EDIT_HOST,
    ADD_HOST
}

data class ResolutionPreset(
    val id: String,
    val title: String,
    val dimsLabel: String,
    val dpLabel: String,
    val scaleLabel: String,
    val glyphWidthDp: Float,
    val glyphHeightDp: Float,
    val width: Int? = null,
    val height: Int? = null,
    val scale: Float? = null
) {
    val isFit: Boolean get() = width == null || height == null || scale == null

    fun matches(mode: ResolutionMode, w: Int, h: Int, s: Float): Boolean {
        if (isFit) return mode == ResolutionMode.FIT_WINDOW
        if (mode == ResolutionMode.FIT_WINDOW) return false
        return width == w && height == h && abs((scale ?: 1f) - s) < 0.05f
    }
}

val REMOTE_RESOLUTION_PRESETS: List<ResolutionPreset> = listOf(
    ResolutionPreset(
        id = "4k_uw_2x",
        title = "4K Ultrawide",
        dimsLabel = "3840 × 1600",
        dpLabel = "1920×800 dp · 24:10",
        scaleLabel = "2×",
        glyphWidthDp = 30f,
        glyphHeightDp = 13f,
        width = 3840,
        height = 1600,
        scale = 2.0f
    ),
    ResolutionPreset(
        id = "4k_uw_15x",
        title = "4K Ultrawide Wide",
        dimsLabel = "3840 × 1600",
        dpLabel = "2560×1066 dp · 24:10",
        scaleLabel = "1.5×",
        glyphWidthDp = 30f,
        glyphHeightDp = 13f,
        width = 3840,
        height = 1600,
        scale = 1.5f
    ),
    ResolutionPreset(
        id = "uwqhd_15x",
        title = "UWQHD Ultrawide",
        dimsLabel = "3440 × 1440",
        dpLabel = "2293×960 dp · 21:9",
        scaleLabel = "1.5×",
        glyphWidthDp = 28f,
        glyphHeightDp = 13f,
        width = 3440,
        height = 1440,
        scale = 1.5f
    ),
    ResolutionPreset(
        id = "native_2x",
        title = "Computer Native",
        dimsLabel = "3072 × 1920",
        dpLabel = "1536×960 dp · 16:10",
        scaleLabel = "2×",
        glyphWidthDp = 23f,
        glyphHeightDp = 15f,
        width = 3072,
        height = 1920,
        scale = 2.0f
    ),
    ResolutionPreset(
        id = "hidpi_15x",
        title = "HiDPI 16:10",
        dimsLabel = "2560 × 1600",
        dpLabel = "1706×1066 dp · 16:10",
        scaleLabel = "1.5×",
        glyphWidthDp = 23f,
        glyphHeightDp = 15f,
        width = 2560,
        height = 1600,
        scale = 1.5f
    ),
    ResolutionPreset(
        id = "fhd_1x",
        title = "Full HD 16:9",
        dimsLabel = "1920 × 1080",
        dpLabel = "1920×1080 dp · 16:9",
        scaleLabel = "1×",
        glyphWidthDp = 25f,
        glyphHeightDp = 14f,
        width = 1920,
        height = 1080,
        scale = 1.0f
    ),
    ResolutionPreset(
        id = "fit_window",
        title = "Fit Spatial Window",
        dimsLabel = "Matches corner drag",
        dpLabel = "Auto-resizes headless Hyprland output",
        scaleLabel = "Dynamic 1×",
        glyphWidthDp = 23f,
        glyphHeightDp = 15f
    )
)

data class ResolutionSheetUiState(
    val currentMode: ResolutionMode = ResolutionMode.MATCH_COMPUTER,
    val currentWidth: Int = HostProfile.DEFAULT_COMPUTER_WIDTH,
    val currentHeight: Int = HostProfile.DEFAULT_COMPUTER_HEIGHT,
    val currentScale: Float = HostProfile.DEFAULT_COMPUTER_SCALE,
    val activeSummary: String = "3072×1920 @ 2×"
)

data class OmarchySheetUiState(
    val codecLabel: String = "H.264",
    val chromaLabel: String = "4:2:0",
    val pipelineLabel: String = "GPU",
    val resolutionLabel: String = "—",
    val fps: Float = 0f,
    val mbit: Float = 0f,
    val rttMs: Float = 0f,
    val prefer444: Boolean = true,
    val hardware444Supported: Boolean = true,
    val deskLayout: DeskLayoutPreset = DeskLayoutPreset.SINGLE,
    val isSsh: Boolean = true,
    val isHeadless: Boolean = true,
    val leftWingOpen: Boolean = false,
    val rightWingOpen: Boolean = false,
    val remoteClipboardFiles: RemoteClipboardFileOffer? = null
)

data class QuickPairSheetState(
    val sessionNonce: Int = 0,
    val prefillEndpoint: String = "",
    val busy: Boolean = false,
    val errorMessage: String = ""
)

data class HostEditorSheetState(
    val sessionNonce: Int = 0,
    val existingProfile: HostProfile? = null,
    val importedKeyNonce: Int = 0,
    val importedKeyPem: String = "",
    val prefillName: String = "",
    val prefillHost: String = "",
    val prefillPort: Int = 22
)

// Cloud Crystal Day Theme tokens matching PICO OS 6.3 Settings & design/panels.html
private val SheetInkPrimary = Color(0xFF1C1E21)
private val SheetInkSecondary = Color(0xB31C1E21)
private val SheetInkMuted = Color(0x7A1C1E21)
private val SheetPicoBlue = Color(0xFF2563EB)
private val SheetPicoBlueSoft = Color(0x1C2563EB)
private val SheetDangerRed = Color(0xFFDC2626)
private val SheetDangerHover = Color(0xF2FEF2F2)
private val SheetGreen = Color(0xFF15803D)
private val SheetGreenBg = Color(0x1616A34A)
private val SheetDivider = Color(0x1E1C1E21)
private val SheetHoverWhite = Color(0xEBFFFFFF)
private val SheetFieldBg = Color(0xB8FFFFFF)
private val SheetFieldFocusBg = Color(0xF5FFFFFF)
private val SheetFieldBorder = Color(0x221C1E21)
private val SheetSegTrack = Color(0x121C1E21)
private val SheetSegActive = Color(0xF0FFFFFF)
private val SheetSoftCard = Color(0x78FFFFFF)

/**
 * Cloud Crystal panels rendered as an eye-level floating PICO SpatialUI [Augment] in front of
 * the main screen (`NormalizedPoint3D.Front`, `AugmentContentAlignment.Center`,
 * `offset = DpOffset3D(0.dp, 0.dp, 48.dp)`), keeping the floating bottom control bar clear
 * underneath:
 *
 * - **Remote Display Resolution (`Res`):** `focusable = false` so keyboard focus stays on Hyprland.
 * - **Edit Host (`Config`) & Add Gliff Host (`+ Host`):** `focusable = true` for direct typing.
 */
@Composable
fun SpatialBottomSheetAugment(
    activePanel: ActiveBottomPanel,
    resolutionState: ResolutionSheetUiState,
    omarchyState: OmarchySheetUiState,
    quickPairState: QuickPairSheetState = QuickPairSheetState(),
    editorState: HostEditorSheetState,
    onSelectResolution: (ResolutionPreset) -> Unit,
    onRunHyprAction: (String) -> Unit,
    onToggle444: (Boolean) -> Unit,
    onApplyDeskLayout: (DeskLayoutPreset) -> Unit,
    onSendClipboardFile: () -> Unit = {},
    onFetchRemoteClipboardFile: (serial: Int, index: Int, fileName: String) -> Unit = { _, _, _ -> },
    onPairWithLanPin: (endpoint: String, pin: String) -> Unit = { _, _ -> },
    onPairWithCode: (code: String) -> Unit = {},
    onRequestImportKey: () -> Unit,
    onSaveHost: (profile: HostProfile, connectNow: Boolean) -> Unit,
    onDeleteHost: (HostProfile) -> Unit,
    onDismiss: () -> Unit
) {
    if (activePanel == ActiveBottomPanel.NONE) return
    val needsKeyboardFocus = activePanel == ActiveBottomPanel.EDIT_HOST ||
        activePanel == ActiveBottomPanel.ADD_HOST ||
        activePanel == ActiveBottomPanel.QUICK_PAIR

    Augment(
        anchor = NormalizedPoint3D.Front,
        alignment = AugmentContentAlignment.Center,
        offset = DpOffset3D(0.dp, 0.dp, 48.dp),
        cornerRadius = 32.dp,
        enableMaterialBackground = true,
        focusable = needsKeyboardFocus,
        windowSizeBehaviors = WindowSizeBehaviors.Adaptive
    ) {
        val audioEffectPlayer = rememberSpatialSystemAudioPlayer()
        CompositionLocalProvider(
            LocalAudioEffectPlayer provides audioEffectPlayer,
            LocalSpatialAudioEffectConfiguration provides SpatialAudioEffectConfiguration.Default
        ) {
            PicoTheme {
                when (activePanel) {
                    ActiveBottomPanel.RESOLUTION -> ResolutionSheetContent(
                        state = resolutionState,
                        onSelectPreset = onSelectResolution,
                        onClose = onDismiss
                    )
                    ActiveBottomPanel.OMARCHY -> OmarchySheetContent(
                        state = omarchyState,
                        onRunHyprAction = onRunHyprAction,
                        onToggle444 = onToggle444,
                        onApplyDeskLayout = onApplyDeskLayout,
                        onSendClipboardFile = onSendClipboardFile,
                        onFetchRemoteClipboardFile = onFetchRemoteClipboardFile,
                        onClose = onDismiss
                    )
                    ActiveBottomPanel.QUICK_PAIR -> QuickPairSheetContent(
                        state = quickPairState,
                        onPairWithLanPin = onPairWithLanPin,
                        onPairWithCode = onPairWithCode,
                        onClose = onDismiss
                    )
                    ActiveBottomPanel.EDIT_HOST,
                    ActiveBottomPanel.ADD_HOST -> HostEditorSheetContent(
                        isEditMode = activePanel == ActiveBottomPanel.EDIT_HOST,
                        editorState = editorState,
                        onRequestImportKey = onRequestImportKey,
                        onSave = onSaveHost,
                        onDelete = onDeleteHost,
                        onClose = onDismiss
                    )
                    ActiveBottomPanel.NONE -> {}
                }
            }
        }
    }
}

@Composable
private fun QuickPairSheetContent(
    state: QuickPairSheetState,
    onPairWithLanPin: (endpoint: String, pin: String) -> Unit,
    onPairWithCode: (code: String) -> Unit,
    onClose: () -> Unit
) {
    var useLanPin by remember(state.sessionNonce) { mutableStateOf(true) }
    var endpoint by remember(state.sessionNonce) { mutableStateOf(state.prefillEndpoint) }
    var pin by remember(state.sessionNonce) { mutableStateOf("") }
    var pairCode by remember(state.sessionNonce) { mutableStateOf("") }

    Column(
        modifier = Modifier
            .width(680.dp)
            .padding(horizontal = 22.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                BasicText(
                    text = "Quick Pair Omarchy Host",
                    style = TextStyle(
                        color = SheetInkPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                )
                BasicText(
                    text = "Run ./scripts/gliff-pair.sh on Omarchy to pair without typing keys",
                    style = TextStyle(
                        color = SheetInkSecondary,
                        fontSize = 11.5.sp
                    )
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CrystalSegmentSwitch(
                    leftLabel = "LAN PIN",
                    rightLabel = "Paste Code",
                    leftSelected = useLanPin,
                    onSelectLeft = { useLanPin = true },
                    onSelectRight = { useLanPin = false }
                )
                SheetGhostButton(
                    label = "×",
                    active = false,
                    soundEffect = SpatialSoundEffect.OpClose,
                    onClick = onClose
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(SheetDivider)
        )

        if (useLanPin) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CrystalTextField(
                    label = "PAIRING ENDPOINT (IP:PORT)",
                    value = endpoint,
                    placeholder = "192.168.10.42:54321",
                    monospace = true,
                    modifier = Modifier.weight(1.4f),
                    onValueChange = { endpoint = it }
                )
                CrystalTextField(
                    label = "6-DIGIT PIN",
                    value = pin,
                    placeholder = "123456",
                    monospace = true,
                    modifier = Modifier.weight(1f),
                    onValueChange = { pin = it }
                )
            }
        } else {
            CrystalTextField(
                label = "PAIRING CODE",
                hint = "gliffpair://v1/… (works over Tailscale too)",
                value = pairCode,
                placeholder = "Paste gliffpair://v1/… token from terminal",
                monospace = true,
                singleLine = false,
                minHeightDp = 76,
                onValueChange = { pairCode = it }
            )
        }

        if (state.errorMessage.isNotBlank()) {
            BasicText(
                text = state.errorMessage,
                style = TextStyle(
                    color = SheetDangerRed,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(SheetDivider)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SheetGhostButton(
                    label = "Cancel",
                    active = false,
                    soundEffect = SpatialSoundEffect.OpClose,
                    onClick = onClose
                )
                SheetPrimaryButton(
                    label = if (state.busy) "Pairing…" else "Pair & Connect",
                    onClick = {
                        if (!state.busy) {
                            if (useLanPin) {
                                onPairWithLanPin(endpoint, pin)
                            } else {
                                onPairWithCode(pairCode)
                            }
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun OmarchySheetContent(
    state: OmarchySheetUiState,
    onRunHyprAction: (String) -> Unit,
    onToggle444: (Boolean) -> Unit,
    onApplyDeskLayout: (DeskLayoutPreset) -> Unit,
    onSendClipboardFile: () -> Unit,
    onFetchRemoteClipboardFile: (serial: Int, index: Int, fileName: String) -> Unit,
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier
            .width(760.dp)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                BasicText(
                    text = "Omarchy & Stream Controls",
                    style = TextStyle(
                        color = SheetInkPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                )
                BasicText(
                    text = "${state.codecLabel} · ${state.chromaLabel} · ${state.pipelineLabel}",
                    style = TextStyle(
                        color = SheetPicoBlue,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold
                    )
                )
            }
            SheetGhostButton(
                label = "×",
                active = false,
                soundEffect = SpatialSoundEffect.OpClose,
                onClick = onClose
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(SheetDivider)
        )

        // Live Stream Telemetry + Crisp 4:4:4 Toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(SheetSoftCard)
                .border(1.dp, SheetDivider, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                TelemetryChip("Stream", state.resolutionLabel)
                TelemetryChip("FPS", "%.0f".format(state.fps))
                TelemetryChip("Bitrate", "%.1f Mbps".format(state.mbit))
                TelemetryChip(
                    "RTT",
                    if (state.rttMs > 0.05f) "%.1f ms".format(state.rttMs) else "—"
                )
            }
            if (state.hardware444Supported) {
                SheetGhostButton(
                    label = if (state.prefer444) "4:4:4 Text ✓" else "4:4:4 Text Off",
                    active = state.prefer444,
                    onClick = { onToggle444(!state.prefer444) }
                )
            }
        }

        if (state.isSsh) {
            // Hyprland Workspaces 1..9
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(
                    text = "HYPRLAND WORKSPACES",
                    style = TextStyle(
                        color = SheetInkMuted,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (ws in 1..9) {
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            SheetGhostButton(
                                label = ws.toString(),
                                active = false,
                                onClick = { onRunHyprAction("workspace:$ws") }
                            )
                        }
                    }
                }
            }

            // Omarchy Quick Actions
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(
                    text = "OMARCHY QUICK ACTIONS",
                    style = TextStyle(
                        color = SheetInkMuted,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SheetGhostButton(
                        label = "Terminal",
                        active = false,
                        onClick = { onRunHyprAction("terminal") }
                    )
                    SheetGhostButton(
                        label = "App Launcher",
                        active = false,
                        onClick = { onRunHyprAction("menu") }
                    )
                    SheetGhostButton(
                        label = "Toggle Laptop Display",
                        active = false,
                        onClick = { onRunHyprAction("toggle_laptop_display") }
                    )
                    SheetGhostButton(
                        label = "Lock Screen",
                        active = false,
                        onClick = { onRunHyprAction("lock") }
                    )
                }
            }

            // Spatial Multi-Wing Desk Presets
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(
                    text = "SPATIAL DESK LAYOUT PRESETS",
                    style = TextStyle(
                        color = SheetInkMuted,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (preset in DeskLayoutPreset.entries) {
                        DisplayModeOption(
                            title = preset.title,
                            subtitle = preset.subtitle,
                            selected = state.deskLayout == preset,
                            modifier = Modifier.weight(1f),
                            onClick = { onApplyDeskLayout(preset) }
                        )
                    }
                }
            }
        }

        // Two-way Chunked Clipboard File Transfer (up to 4 GiB via gliff-proto)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            BasicText(
                text = "CLIPBOARD FILE TRANSFER (GLIFF-PROTO)",
                style = TextStyle(
                    color = SheetInkMuted,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SheetGhostButton(
                    label = "Send File → Omarchy (Ctrl+V)",
                    active = true,
                    onClick = onSendClipboardFile
                )
                val offer = state.remoteClipboardFiles
                if (offer != null && offer.files.isNotEmpty()) {
                    val first = offer.files.first()
                    val sizeLabel = formatBytesCompact(first.sizeBytes)
                    SheetGhostButton(
                        label = "Save ${first.name} ($sizeLabel)",
                        active = true,
                        onClick = {
                            onFetchRemoteClipboardFile(offer.serial, first.index, first.name)
                        }
                    )
                } else {
                    BasicText(
                        text = "Copy any file on Omarchy (Ctrl+C) to save it here",
                        style = TextStyle(
                            color = SheetInkMuted,
                            fontSize = 11.sp
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

private fun formatBytesCompact(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

@Composable
private fun TelemetryChip(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        BasicText(
            text = label.uppercase(),
            style = TextStyle(
                color = SheetInkMuted,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.6.sp
            )
        )
        BasicText(
            text = value,
            style = TextStyle(
                color = SheetInkPrimary,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
        )
    }
}

@Composable
private fun ResolutionSheetContent(
    state: ResolutionSheetUiState,
    onSelectPreset: (ResolutionPreset) -> Unit,
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier
            .width(740.dp)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                BasicText(
                    text = "Remote Display Resolution",
                    style = TextStyle(
                        color = SheetInkPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                )
                BasicText(
                    text = "Active: ${state.activeSummary}",
                    style = TextStyle(
                        color = SheetInkSecondary,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace
                    )
                )
            }
            SheetGhostButton(
                label = "×",
                active = false,
                soundEffect = SpatialSoundEffect.OpClose,
                onClick = onClose
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(SheetDivider)
        )

        // Row 1: 4 presets
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (preset in REMOTE_RESOLUTION_PRESETS.take(4)) {
                val selected = preset.matches(
                    state.currentMode,
                    state.currentWidth,
                    state.currentHeight,
                    state.currentScale
                )
                ResolutionPresetCard(
                    preset = preset,
                    selected = selected,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectPreset(preset) }
                )
            }
        }

        // Row 2: 2 presets + Fit Spatial Window spanning 2 columns
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val secondRow = REMOTE_RESOLUTION_PRESETS.drop(4)
            for (preset in secondRow) {
                val selected = preset.matches(
                    state.currentMode,
                    state.currentWidth,
                    state.currentHeight,
                    state.currentScale
                )
                ResolutionPresetCard(
                    preset = preset,
                    selected = selected,
                    modifier = Modifier.weight(if (preset.isFit) 2f else 1f),
                    onClick = { onSelectPreset(preset) }
                )
            }
        }
    }
}

@Composable
private fun ResolutionPresetCard(
    preset: ResolutionPreset,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    val hoverGroup = remember(preset.id) { SpatialHoverEffectGroup.obtain() }
    Box(
        modifier = modifier
            .clip(shape)
            .spatialHoverEffectGroup(hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger))
            .clickable(onClick = onClick)
    ) {
        // Eye-focus-only frosted white capsule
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
                .background(SheetHoverWhite)
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Proportional monitor aspect silhouette
                Box(
                    modifier = Modifier
                        .width(preset.glyphWidthDp.dp)
                        .height(preset.glyphHeightDp.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (selected) SheetPicoBlueSoft else Color(0x0D1C1E21))
                        .border(
                            width = 1.5.dp,
                            color = if (selected) SheetPicoBlue else Color(0x5A1C1E21),
                            shape = RoundedCornerShape(4.dp)
                        )
                )
                BasicText(
                    text = if (selected) "${preset.scaleLabel} ✓" else preset.scaleLabel,
                    style = TextStyle(
                        color = if (selected) SheetPicoBlue else SheetInkSecondary,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    ),
                    maxLines = 1
                )
            }
            BasicText(
                text = preset.title,
                style = TextStyle(
                    color = if (selected) SheetPicoBlue else SheetInkPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            BasicText(
                text = preset.dimsLabel,
                style = TextStyle(
                    color = SheetInkSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                ),
                maxLines = 1
            )
            BasicText(
                text = preset.dpLabel,
                style = TextStyle(
                    color = SheetInkMuted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun HostEditorSheetContent(
    isEditMode: Boolean,
    editorState: HostEditorSheetState,
    onRequestImportKey: () -> Unit,
    onSave: (profile: HostProfile, connectNow: Boolean) -> Unit,
    onDelete: (HostProfile) -> Unit,
    onClose: () -> Unit
) {
    val existing = if (isEditMode) editorState.existingProfile else null

    var name by remember(editorState.sessionNonce) {
        mutableStateOf(existing?.name ?: editorState.prefillName)
    }
    var isSsh by remember(editorState.sessionNonce) {
        mutableStateOf(existing?.transportType != TransportType.TCP)
    }
    var host by remember(editorState.sessionNonce) {
        mutableStateOf(existing?.host ?: editorState.prefillHost)
    }
    var port by remember(editorState.sessionNonce) {
        mutableStateOf((existing?.port ?: editorState.prefillPort.coerceIn(1, 65535)).toString())
    }
    var username by remember(editorState.sessionNonce) { mutableStateOf(existing?.username.orEmpty()) }
    var remoteCommand by remember(editorState.sessionNonce) {
        mutableStateOf(
            existing?.remoteCommand ?: if (isEditMode) {
                HostProfile.DEFAULT_REMOTE_COMMAND
            } else {
                "gliff-server --stdio --headless"
            }
        )
    }
    var isHeadless by remember(editorState.sessionNonce) {
        mutableStateOf(
            if (existing != null) RemoteCommandUtils.isHeadless(existing.remoteCommand) else !isEditMode
        )
    }
    var usePasswordAuth by remember(editorState.sessionNonce) {
        mutableStateOf(
            existing != null && existing.privateKeyPem.isBlank() && existing.password.isNotBlank()
        )
    }
    var privateKeyPem by remember(editorState.sessionNonce) {
        mutableStateOf(existing?.privateKeyPem.orEmpty())
    }
    var passphrase by remember(editorState.sessionNonce) {
        mutableStateOf(existing?.passphrase.orEmpty())
    }
    var password by remember(editorState.sessionNonce) {
        mutableStateOf(existing?.password.orEmpty())
    }
    var fingerprint by remember(editorState.sessionNonce) {
        mutableStateOf(existing?.hostKeyFingerprint.orEmpty())
    }
    var macAddress by remember(editorState.sessionNonce) {
        mutableStateOf(existing?.macAddress.orEmpty())
    }
    var fingerprintCleared by remember(editorState.sessionNonce) { mutableStateOf(false) }
    var deleteArmed by remember(editorState.sessionNonce) { mutableStateOf(false) }
    var validationError by remember(editorState.sessionNonce) { mutableStateOf("") }

    LaunchedEffect(editorState.importedKeyNonce) {
        if (editorState.importedKeyNonce > 0 && editorState.importedKeyPem.isNotBlank()) {
            privateKeyPem = editorState.importedKeyPem
            usePasswordAuth = false
            validationError = ""
        }
    }

    fun buildProfileOrError(): HostProfile? {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            validationError = "Host / IP is required"
            return null
        }
        val cleanUser = username.trim()
        if (isSsh && cleanUser.isEmpty()) {
            validationError = "SSH username is required"
            return null
        }
        val defaultPort = if (isSsh) 22 else 9000
        val parsedPort = port.trim().toIntOrNull()?.coerceIn(1, 65535) ?: defaultPort
        val cleanCmd = remoteCommand.trim().ifEmpty { HostProfile.DEFAULT_REMOTE_COMMAND }
        val wasHeadless = existing != null && RemoteCommandUtils.isHeadless(existing.remoteCommand)
        val nowHeadless = RemoteCommandUtils.isHeadless(cleanCmd)
        val modeChanged = existing != null && (wasHeadless != nowHeadless)

        validationError = ""
        return HostProfile(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = name.trim(),
            transportType = if (isSsh) TransportType.SSH else TransportType.TCP,
            host = cleanHost,
            port = parsedPort,
            username = cleanUser,
            remoteCommand = cleanCmd,
            privateKeyPem = privateKeyPem,
            passphrase = passphrase,
            password = password,
            hostKeyFingerprint = fingerprint,
            resolutionMode = if (modeChanged) {
                ResolutionMode.MATCH_COMPUTER
            } else {
                existing?.resolutionMode ?: ResolutionMode.MATCH_COMPUTER
            },
            fixedWidth = existing?.fixedWidth ?: HostProfile.DEFAULT_COMPUTER_WIDTH,
            fixedHeight = existing?.fixedHeight ?: HostProfile.DEFAULT_COMPUTER_HEIGHT,
            fixedScale = existing?.fixedScale ?: HostProfile.DEFAULT_COMPUTER_SCALE,
            prefer444 = existing?.prefer444 ?: true,
            deskLayout = existing?.deskLayout ?: DeskLayoutPreset.SINGLE,
            macAddress = WakeOnLan.normalizeMac(macAddress) ?: macAddress.trim()
        )
    }

    val crystalEasing = remember { CubicBezierEasing(0.22f, 1f, 0.36f, 1f) }
    val sizeAnimSpec = remember { animTween<IntSize>(durationMillis = 300, easing = crystalEasing) }
    val sheetWidth by animateDpAsState(
        targetValue = if (isSsh) 840.dp else 580.dp,
        animationSpec = animTween(durationMillis = 300, easing = crystalEasing),
        label = "hostEditorSheetWidth"
    )

    Column(
        modifier = Modifier
            .width(sheetWidth)
            .padding(horizontal = 22.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                BasicText(
                    text = if (isEditMode) "Edit Host" else "Add Gliff Space Host",
                    style = TextStyle(
                        color = SheetInkPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                )
                BasicText(
                    text = if (existing != null) {
                        "${existing.displayLabel()} · ${existing.host}:${existing.port}"
                    } else {
                        "Omarchy / Hyprland remote desktop"
                    },
                    style = TextStyle(
                        color = SheetInkSecondary,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CrystalSegmentSwitch(
                    leftLabel = "SSH",
                    rightLabel = "TCP Dev",
                    leftSelected = isSsh,
                    onSelectLeft = {
                        isSsh = true
                        if (port.trim().isEmpty() || port.trim() == "9000") port = "22"
                    },
                    onSelectRight = {
                        isSsh = false
                        if (port.trim().isEmpty() || port.trim() == "22") port = "9000"
                    }
                )
                SheetGhostButton(
                label = "×",
                active = false,
                soundEffect = SpatialSoundEffect.OpClose,
                onClick = onClose
            )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(SheetDivider)
        )

        // Form body: wide 2-column in SSH mode, smoothly shrinks to compact 1-column in TCP Dev mode
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top
        ) {
            // Left Column: Connection & Display Mode
            Column(
                modifier = Modifier.weight(1f)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    CrystalTextField(
                        label = "PROFILE NAME",
                        hint = "Optional",
                        value = name,
                        placeholder = "e.g. Workstation (Headless 4K)",
                        onValueChange = { name = it }
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CrystalTextField(
                            label = "HOST / IP",
                            value = host,
                            placeholder = "192.168.x.x or hostname",
                            monospace = true,
                            modifier = Modifier.weight(1f),
                            onValueChange = {
                                host = it
                                validationError = ""
                            }
                        )
                        CrystalTextField(
                            label = "PORT",
                            value = port,
                            placeholder = if (isSsh) "22" else "9000",
                            monospace = true,
                            modifier = Modifier.width(88.dp),
                            onValueChange = { port = it }
                        )
                    }
                }

                AnimatedVisibility(
                    visible = isSsh,
                    enter = expandVertically(
                        animationSpec = sizeAnimSpec,
                        expandFrom = Alignment.Top
                    ) + fadeIn(
                        animationSpec = animTween(durationMillis = 220, delayMillis = 60)
                    ),
                    exit = shrinkVertically(
                        animationSpec = sizeAnimSpec,
                        shrinkTowards = Alignment.Top
                    ) + fadeOut(
                        animationSpec = animTween(durationMillis = 140)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        CrystalTextField(
                            label = "SSH USERNAME",
                            value = username,
                            placeholder = "linux user",
                            monospace = true,
                            onValueChange = {
                                username = it
                                validationError = ""
                            }
                        )

                        CrystalTextField(
                            label = "WAKE-ON-LAN MAC",
                            hint = "Auto-detected on SSH connect",
                            value = macAddress,
                            placeholder = "AA:BB:CC:DD:EE:FF (optional)",
                            monospace = true,
                            onValueChange = { macAddress = it }
                        )

                        // Mirror vs Headless 4K toggle pills
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                BasicText(
                                    text = "DISPLAY MODE",
                                    style = TextStyle(
                                        color = SheetInkSecondary,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                )
                                BasicText(
                                    text = "Auto-syncs command",
                                    style = TextStyle(color = SheetInkMuted, fontSize = 10.sp)
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                DisplayModeOption(
                                    title = "Mirror Screen",
                                    subtitle = "--output auto",
                                    selected = !isHeadless,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        isHeadless = false
                                        remoteCommand = RemoteCommandUtils.toMirror(remoteCommand)
                                    }
                                )
                                DisplayModeOption(
                                    title = "Headless 4K",
                                    subtitle = "3840×1600 @ 2×",
                                    selected = isHeadless,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        isHeadless = true
                                        remoteCommand = RemoteCommandUtils.toHeadless(remoteCommand)
                                    }
                                )
                            }
                        }

                        CrystalTextField(
                            label = "REMOTE COMMAND",
                            value = remoteCommand,
                            placeholder = HostProfile.DEFAULT_REMOTE_COMMAND,
                            monospace = true,
                            onValueChange = { updated ->
                                remoteCommand = updated
                                isHeadless = RemoteCommandUtils.isHeadless(updated)
                            }
                        )
                    }
                }
            }

            // Right Column (SSH Auth & Security): shrinks & fades cleanly when switching to TCP Dev
            AnimatedVisibility(
                visible = isSsh,
                enter = expandIn(
                    animationSpec = sizeAnimSpec,
                    expandFrom = Alignment.TopStart
                ) + fadeIn(
                    animationSpec = animTween(durationMillis = 220, delayMillis = 70)
                ) + scaleIn(
                    initialScale = 0.96f,
                    transformOrigin = TransformOrigin(0f, 0f),
                    animationSpec = animTween(durationMillis = 260, easing = crystalEasing)
                ),
                exit = shrinkOut(
                    animationSpec = sizeAnimSpec,
                    shrinkTowards = Alignment.TopStart
                ) + fadeOut(
                    animationSpec = animTween(durationMillis = 130)
                ) + scaleOut(
                    targetScale = 0.96f,
                    transformOrigin = TransformOrigin(0f, 0f),
                    animationSpec = animTween(durationMillis = 200, easing = crystalEasing)
                )
            ) {
                Row {
                    Spacer(modifier = Modifier.width(18.dp))
                    Column(
                        modifier = Modifier.width(378.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        CrystalSegmentSwitch(
                            leftLabel = "SSH Key",
                            rightLabel = "Password",
                            leftSelected = !usePasswordAuth,
                            onSelectLeft = { usePasswordAuth = false },
                            onSelectRight = { usePasswordAuth = true }
                        )
                        if (!usePasswordAuth) {
                            SheetGhostButton(
                                label = "Import Key File…",
                                active = true,
                                onClick = onRequestImportKey
                            )
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(animationSpec = sizeAnimSpec),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        if (!usePasswordAuth) {
                            CrystalTextField(
                                label = "PRIVATE KEY (OPENSSH / PEM)",
                                hint = if (privateKeyPem.isNotBlank()) "Key loaded" else "Paste or import",
                                value = privateKeyPem,
                                placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----",
                                monospace = true,
                                singleLine = false,
                                minHeightDp = 74,
                                onValueChange = { privateKeyPem = it }
                            )
                            CrystalTextField(
                                label = "KEY PASSPHRASE",
                                hint = "Optional",
                                value = passphrase,
                                placeholder = "Leave blank if unencrypted",
                                isPassword = true,
                                onValueChange = { passphrase = it }
                            )
                        } else {
                            CrystalTextField(
                                label = "SSH PASSWORD",
                                value = password,
                                placeholder = "Enter SSH password",
                                isPassword = true,
                                onValueChange = { password = it }
                            )
                            BasicText(
                                text = "Public-key auth is tried first whenever a key is configured.",
                                style = TextStyle(color = SheetInkSecondary, fontSize = 11.sp)
                            )
                        }
                    }

                    // TOFU Fingerprint Pin (Edit mode) or Keystore Encryption badge
                    if (isEditMode && (fingerprint.isNotEmpty() || fingerprintCleared)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(SheetSoftCard)
                                .padding(horizontal = 11.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                BasicText(
                                    text = "PINNED HOST KEY (TOFU)",
                                    style = TextStyle(
                                        color = SheetInkSecondary,
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                )
                                BasicText(
                                    text = if (fingerprint.isNotEmpty()) {
                                        fingerprint
                                    } else {
                                        "Cleared — will trust on next connect"
                                    },
                                    style = TextStyle(
                                        color = SheetInkPrimary,
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (fingerprint.isNotEmpty()) {
                                SheetGhostButton(
                                    label = "Reset Pin",
                                    active = false,
                                    onClick = {
                                        fingerprint = ""
                                        fingerprintCleared = true
                                    }
                                )
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(SheetGreenBg)
                                .padding(horizontal = 11.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(SheetGreen)
                            )
                            BasicText(
                                text = "Encrypted at rest with Android Keystore AES-256-GCM · TOFU host pin",
                                style = TextStyle(
                                    color = SheetGreen,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                ),
                                maxLines = 2
                            )
                        }
                    }
                    }
                }
            }
        }

        // Validation error strip (if any)
        if (validationError.isNotEmpty()) {
            BasicText(
                text = validationError,
                style = TextStyle(
                    color = SheetDangerRed,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(SheetDivider)
        )

        // Bottom actions row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            if (isEditMode && existing != null) {
                SheetDangerButton(
                    label = if (deleteArmed) "Confirm Delete?" else "Delete Host",
                    onClick = {
                        if (!deleteArmed) {
                            deleteArmed = true
                        } else {
                            onDelete(existing)
                        }
                    }
                )
            } else {
                Spacer(modifier = Modifier.width(1.dp))
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SheetGhostButton(
                    label = "Cancel",
                    active = false,
                    soundEffect = SpatialSoundEffect.OpClose,
                    onClick = onClose
                )
                if (!isEditMode) {
                    SheetGhostButton(
                        label = "Save",
                        active = false,
                        onClick = {
                            buildProfileOrError()?.let { onSave(it, false) }
                        }
                    )
                }
                SheetPrimaryButton(
                    label = "Save & Connect",
                    onClick = {
                        buildProfileOrError()?.let { onSave(it, true) }
                    }
                )
            }
        }
    }
}

@Composable
private fun DisplayModeOption(
    title: String,
    subtitle: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(14.dp)
    val hoverGroup = remember(title) { SpatialHoverEffectGroup.obtain() }
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (selected) SheetSegActive else SheetSoftCard)
            .border(
                width = 1.dp,
                color = if (selected) Color(0x702563EB) else Color.Transparent,
                shape = shape
            )
            .spatialHoverEffectGroup(hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger))
            .clickable(onClick = onClick)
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
                .background(SheetHoverWhite)
        )
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            BasicText(
                text = if (selected) "$title ✓" else title,
                style = TextStyle(
                    color = if (selected) SheetPicoBlue else SheetInkPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                ),
                maxLines = 1
            )
            BasicText(
                text = subtitle,
                style = TextStyle(
                    color = SheetInkSecondary,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace
                ),
                maxLines = 1
            )
        }
    }
}

@Composable
private fun CrystalSegmentSwitch(
    leftLabel: String,
    rightLabel: String,
    leftSelected: Boolean,
    onSelectLeft: () -> Unit,
    onSelectRight: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(SheetSegTrack)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        SegmentItem(label = leftLabel, selected = leftSelected, onClick = onSelectLeft)
        SegmentItem(label = rightLabel, selected = !leftSelected, onClick = onSelectRight)
    }
}

@Composable
private fun SegmentItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(999.dp)
    val hoverGroup = remember(label) { SpatialHoverEffectGroup.obtain() }
    Box(
        modifier = Modifier
            .height(28.dp)
            .width(IntrinsicSize.Max)
            .clip(shape)
            .background(if (selected) SheetSegActive else Color.Transparent)
            .spatialHoverEffectGroup(hoverGroup.behavior(SpatialHoverEffectGroup.Behavior.Trigger))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (!selected) {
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
                    .background(SheetHoverWhite)
            )
        }
        BasicText(
            text = label,
            modifier = Modifier.padding(horizontal = 11.dp),
            style = TextStyle(
                color = if (selected) SheetPicoBlue else SheetInkSecondary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold
            ),
            maxLines = 1
        )
    }
}

@Composable
private fun CrystalTextField(
    label: String,
    value: String,
    placeholder: String,
    hint: String = "",
    monospace: Boolean = false,
    singleLine: Boolean = true,
    isPassword: Boolean = false,
    minHeightDp: Int = 36,
    modifier: Modifier = Modifier,
    onValueChange: (String) -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicText(
                text = label,
                style = TextStyle(
                    color = SheetInkSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            )
            if (hint.isNotEmpty()) {
                BasicText(
                    text = hint,
                    style = TextStyle(color = SheetInkMuted, fontSize = 10.sp)
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = minHeightDp.dp, max = if (singleLine) 42.dp else 96.dp)
                .clip(shape)
                .background(if (focused) SheetFieldFocusBg else SheetFieldBg)
                .border(
                    width = if (focused) 1.5.dp else 1.dp,
                    color = if (focused) SheetPicoBlue else SheetFieldBorder,
                    shape = shape
                )
                .padding(horizontal = 11.dp, vertical = 8.dp),
            contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart
        ) {
            if (value.isEmpty()) {
                BasicText(
                    text = placeholder,
                    style = TextStyle(
                        color = SheetInkMuted,
                        fontSize = if (monospace) 11.5.sp else 12.5.sp,
                        fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default
                    ),
                    maxLines = if (singleLine) 1 else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = singleLine,
                maxLines = if (singleLine) 1 else 4,
                visualTransformation = if (isPassword) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                cursorBrush = SolidColor(SheetPicoBlue),
                textStyle = TextStyle(
                    color = SheetInkPrimary,
                    fontSize = if (monospace) 11.5.sp else 12.5.sp,
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused }
            )
        }
    }
}

@Composable
private fun SheetGhostButton(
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
                    .background(SheetHoverWhite)
            )
            BasicText(
                text = label,
                modifier = Modifier.padding(horizontal = 12.dp),
                style = TextStyle(
                    color = if (active) SheetPicoBlue else SheetInkPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                ),
                maxLines = 1
            )
        }
    }
}

@Composable
private fun SheetDangerButton(
    label: String,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    val hoverGroup = remember(label) { SpatialHoverEffectGroup.obtain() }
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
                .background(SheetDangerHover)
        )
        BasicText(
            text = label,
            modifier = Modifier.padding(horizontal = 12.dp),
            style = TextStyle(
                color = SheetDangerRed,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold
            ),
            maxLines = 1
        )
    }
}

@Composable
private fun SheetPrimaryButton(
    label: String,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(18.dp)
    val hoverGroup = remember(label) { SpatialHoverEffectGroup.obtain() }
    Box(
        modifier = Modifier
            .height(34.dp)
            .width(IntrinsicSize.Max)
            .clip(shape)
            .background(SheetPicoBlue)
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
                        alpha(if (ctx.isActive) 0.22f else 0f)
                    }
                }
                .background(Color.White)
        )
        BasicText(
            text = label,
            modifier = Modifier.padding(horizontal = 16.dp),
            style = TextStyle(
                color = Color.White,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold
            ),
            maxLines = 1
        )
    }
}
