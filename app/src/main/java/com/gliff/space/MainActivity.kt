package com.gliff.space

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import android.view.WindowInsets
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.ContextCompat
import com.gliff.space.audio.HostAudioCoordinator
import com.gliff.space.audio.HostMicCoordinator
import com.gliff.space.audio.PcmAudioPlayer
import com.gliff.space.audio.PcmMicRecorder
import com.gliff.space.core.ConnectionState
import com.gliff.space.core.DeskLayoutPreset
import com.gliff.space.core.DiscoveredLanHost
import com.gliff.space.core.HostProfile
import com.gliff.space.core.HostProfileStore
import com.gliff.space.core.LanHostDiscovery
import com.gliff.space.core.QuickPairClient
import com.gliff.space.core.ReconnectPolicy
import com.gliff.space.core.RemoteClipboardFileOffer
import com.gliff.space.core.ResolutionMode
import com.gliff.space.core.SessionTab
import com.gliff.space.core.SessionTabListener
import com.gliff.space.core.SpatialWindowSlotPlanner
import com.gliff.space.core.StreamGeometry
import com.gliff.space.core.TransportType
import com.gliff.space.core.WakeOnLan
import com.gliff.space.core.WindowLaunchPlanner
import com.gliff.space.core.WindowSide
import com.gliff.space.databinding.ActivityMainBinding
import com.gliff.space.input.ClipboardBridge
import com.gliff.space.input.EvdevKeyMap
import com.gliff.space.input.GliffKeyCaptureBridge
import com.gliff.space.input.InputMapper
import com.gliff.space.input.InputSink
import com.gliff.space.input.PhysicalMouseDetector
import com.gliff.space.ui.ActiveBottomPanel
import com.gliff.space.ui.ActiveSessionBannerUi
import com.gliff.space.ui.ControlBarUiState
import com.gliff.space.ui.HostEditorSheetState
import com.gliff.space.ui.LaunchScreenFormatter
import com.gliff.space.ui.LaunchScreenUiState
import com.gliff.space.ui.OmarchySheetUiState
import com.gliff.space.ui.QuickPairSheetState
import com.gliff.space.ui.ResolutionPreset
import com.gliff.space.ui.ResolutionSheetUiState
import com.gliff.space.ui.SpatialBottomSheetAugment
import com.gliff.space.ui.SpatialControlAugment
import com.gliff.space.ui.SpatialLaunchScreen
import com.gliff.space.ui.TabChipUi
import com.gliff.space.video.DesktopSurfaceView
import com.gliff.space.video.Dual420SurfaceRenderer
import com.gliff.space.video.H264SurfaceDecoder
import com.gliff.space.video.SpatialWindowSizing
import com.pico.spatial.ui.platform.containers.openWindowContainer
import com.pico.spatial.ui.platform.resize.SpatialContainerUtils
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : SpatialLaunchActivity(), SessionTabListener, DesktopSurfaceView.Listener {

    companion object {
        const val EXTRA_PROFILE_ID = "com.gliff.space.EXTRA_PROFILE_ID"
        const val EXTRA_TCP_CONNECT = "com.gliff.space.EXTRA_TCP_CONNECT"
        const val EXTRA_RESOLUTION = "com.gliff.space.EXTRA_RESOLUTION"
        const val EXTRA_FORCE_HEADLESS = "com.gliff.space.EXTRA_FORCE_HEADLESS"
        const val EXTRA_WINDOW_SIDE = "com.gliff.space.EXTRA_WINDOW_SIDE"
        const val EXTRA_ANCHOR_OUTPUT = "com.gliff.space.EXTRA_ANCHOR_OUTPUT"
        private const val PICO_EXTRA_DATA_BUNDLE = "pico_os_extra_data_bundle"
        private const val HINT_DURATION_MS = 3200L
        private const val UNICODE_PASTE_DELAY_MS = 60L
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var profileStore: HostProfileStore
    private lateinit var decoder: H264SurfaceDecoder
    private lateinit var audioPlayer: PcmAudioPlayer
    private lateinit var micRecorder: PcmMicRecorder
    private lateinit var inputMapper: InputMapper
    private lateinit var clipboardBridge: ClipboardBridge
    private lateinit var lanHostDiscovery: LanHostDiscovery
    private lateinit var mouseDetector: PhysicalMouseDetector

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gliff-io").apply { isDaemon = true }
    }
    private val tabs = ArrayList<SessionTab>()
    private val everConnectedTabs = HashSet<String>()
    private val deskLayoutLaunchedTabs = HashSet<String>()
    private val reconnectAttempts = HashMap<String, Int>()
    private val reconnectRunnables = HashMap<String, Runnable>()
    private val reconnectLabels = HashMap<String, String>()
    private val controlBarState = mutableStateOf(ControlBarUiState())
    private val statsSummaryState = mutableStateOf("")
    private val composingTextState = mutableStateOf("")
    private val launchScreenState = mutableStateOf(LaunchScreenUiState())
    private val activeBottomPanel = mutableStateOf(ActiveBottomPanel.NONE)
    private val resolutionSheetState = mutableStateOf(ResolutionSheetUiState())
    private val omarchySheetState = mutableStateOf(OmarchySheetUiState())
    private val quickPairSheetState = mutableStateOf(QuickPairSheetState())
    private val hostEditorSheetState = mutableStateOf(HostEditorSheetState())
    private var discoveredLanHosts: List<DiscoveredLanHost> = emptyList()
    private var editorSessionCounter = 0
    private var quickPairSessionCounter = 0
    private var importedKeyCounter = 0
    @Volatile
    private var activeTab: SessionTab? = null
    @Volatile
    private var surfaceReady = false
    private var barCollapsed = false
    private var pointerCaptured = false
    private var softKeyboardVisible = false
    private var observedImeInsetVisible = false
    private var pendingUnicodePasteRunnable: Runnable? = null
    private var activityResumed = false
    private var windowHasFocus = false
    private var keyCapturePaused = false
    private var lastObservedState: ConnectionState = ConnectionState.IDLE
    private var lastAppliedWindowPx: Pair<Int, Int>? = null
    private var pendingKeyCallback: ((String) -> Unit)? = null
    private var hintHideRunnable: Runnable? = null
    private var assignedWingSide: WindowSide? = null
    private var assignedAnchorOutput: String = ""
    private val wingSlotListener: () -> Unit = {
        mainHandler.post { refreshUi() }
    }

    private val requestMicPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val tab = activeTab
        if (granted && tab != null && tab.state == ConnectionState.CONNECTED) {
            enableTabMic(tab)
            refreshUi()
        } else if (!granted) {
            showHint(getString(R.string.mic_permission_hint))
        }
    }

    private val pickClipboardFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val tab = activeTab ?: return@registerForActivityResult
        if (tab.state != ConnectionState.CONNECTED) return@registerForActivityResult
        stageAndOfferClipboardFile(tab, uri)
    }

    private val keyCaptureTarget = object : GliffKeyCaptureBridge.Target {
        override fun onCapturedKeyEvent(
            androidKeyCode: Int,
            scanCode: Int,
            pressed: Boolean,
            repeatCount: Int,
            shiftPressed: Boolean,
            capsLockOn: Boolean,
            numLockOn: Boolean
        ): Boolean {
            if (pressed && repeatCount == 0) {
                inputMapper.syncLocks(capsLockOn, numLockOn)
            }
            return inputMapper.onKeyEvent(
                androidKeyCode = androidKeyCode,
                scanCode = scanCode,
                pressed = pressed,
                repeatCount = repeatCount,
                shiftPressed = shiftPressed
            )
        }
    }

    private val pickKeyLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val cb = pendingKeyCallback ?: return@registerForActivityResult
        pendingKeyCallback = null
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.onSuccess { text ->
            if (!text.isNullOrBlank()) {
                cb(text)
            } else {
                Toast.makeText(this, "Selected file is empty", Toast.LENGTH_SHORT).show()
            }
        }.onFailure { err ->
            Toast.makeText(this, "Could not read key file: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        profileStore = HostProfileStore(this)

        decoder = H264SurfaceDecoder(
            onNeedKeyframe = {
                activeTab?.sendRequestKeyframe()
            }
        )
        audioPlayer = PcmAudioPlayer()
        micRecorder = PcmMicRecorder { pcm, length ->
            activeTab?.sendMicPcm(pcm, length)
        }

        inputMapper = InputMapper(object : InputSink {
            override fun sendKey(evdevCode: Int, pressed: Boolean) {
                activeTab?.sendKey(evdevCode, pressed)
            }

            override fun sendLocks(caps: Boolean, num: Boolean) {
                activeTab?.sendLocks(caps, num)
            }

            override fun sendPointerMotion(x: Double, y: Double) {
                activeTab?.sendPointerMotion(x, y)
            }

            override fun sendPointerButton(evdevButton: Int, pressed: Boolean) {
                activeTab?.sendPointerButton(evdevButton, pressed)
            }

            override fun sendPointerAxis(axis: Int, value: Double, discrete: Int?, stop: Boolean) {
                activeTab?.sendPointerAxis(axis, value, discrete, stop)
            }

            override fun sendUnicodeText(text: String) {
                val tab = activeTab ?: return
                if (tab.state != ConnectionState.CONNECTED) return
                tab.sendClipboardText(text)
                pendingUnicodePasteRunnable?.let { mainHandler.removeCallbacks(it) }
                val paste = Runnable {
                    pendingUnicodePasteRunnable = null
                    if (activeTab === tab && tab.state == ConnectionState.CONNECTED) {
                        tab.sendKey(EvdevKeyMap.KEY_LEFTCTRL, true)
                        tab.sendKey(EvdevKeyMap.KEY_V, true)
                        tab.sendKey(EvdevKeyMap.KEY_V, false)
                        tab.sendKey(EvdevKeyMap.KEY_LEFTCTRL, false)
                    }
                }
                pendingUnicodePasteRunnable = paste
                mainHandler.postDelayed(paste, UNICODE_PASTE_DELAY_MS)
            }

            override fun onStickyModifiersChanged(activeEvdev: Set<Int>) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    refreshUi()
                } else {
                    mainHandler.post { refreshUi() }
                }
            }

            override fun onReleaseHotkey() {
                mainHandler.post {
                    setSoftKeyboardVisible(false)
                    keyCapturePaused = true
                    updateKeyCaptureRegistration()
                    if (binding.desktopSurface.hasPointerCapture()) {
                        binding.desktopSurface.releasePointerCapture()
                    }
                    refreshUi()
                    showHint(getString(R.string.released_hint))
                }
            }
        })

        clipboardBridge = ClipboardBridge(
            context = this,
            onLocalTextChanged = { localText ->
                activeTab?.sendClipboardText(localText)
            },
            onLocalImageChanged = { mime, bytes ->
                activeTab?.sendClipboardImage(mime, bytes)
            }
        )
        clipboardBridge.start()

        lanHostDiscovery = LanHostDiscovery(this) { hosts ->
            mainHandler.post {
                discoveredLanHosts = hosts
                refreshUi()
            }
        }

        mouseDetector = PhysicalMouseDetector(this) {
            mainHandler.post { refreshUi() }
        }
        mouseDetector.start()

        binding.desktopSurface.listener = this
        binding.desktopSurface.inputMapper = inputMapper

        binding.root.setOnApplyWindowInsetsListener { view, insets ->
            val imeVisible = insets.isVisible(WindowInsets.Type.ime())
            if (imeVisible) {
                observedImeInsetVisible = true
                if (!isEditorSheetOpen() && activeTab?.state == ConnectionState.CONNECTED && !softKeyboardVisible) {
                    softKeyboardVisible = true
                    refreshUi()
                }
            } else if (observedImeInsetVisible) {
                observedImeInsetVisible = false
                if (softKeyboardVisible) {
                    softKeyboardVisible = false
                    binding.desktopSurface.setSoftKeyboardEnabled(false)
                    inputMapper.releaseStickyModifiers()
                    refreshUi()
                }
            }
            view.onApplyWindowInsets(insets)
        }

        binding.launchComposeView.setViewCompositionStrategy(
            ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
        )
        binding.launchComposeView.setContent {
            SpatialLaunchScreen(
                state = launchScreenState.value,
                onAddHost = { openProfileEditor(null) },
                onQuickPair = { openQuickPairSheet() },
                onConnectHost = { profile ->
                    val current = activeTab
                    if (current != null &&
                        current.profile.id == profile.id &&
                        current.state != ConnectionState.CONNECTED
                    ) {
                        connectTab(current, fromAutoReconnect = false)
                    } else {
                        openTab(profile, connectImmediately = true)
                    }
                },
                onEditHost = { profile -> openProfileEditor(profile) },
                onWakeHost = { profile -> handleWakeHost(profile) },
                onPickLanHost = { lanHost ->
                    if (lanHost.isPairingServer) {
                        openQuickPairSheet("${lanHost.hostAddress}:${lanHost.port}")
                    } else {
                        openProfileEditor(null, prefillLan = lanHost)
                    }
                },
                onReconnectActive = {
                    activeTab?.let { connectTab(it, fromAutoReconnect = false) }
                },
                onEditActive = {
                    activeTab?.let { openProfileEditor(it.profile) }
                }
            )
        }

        binding.augmentComposeView.setViewCompositionStrategy(
            ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
        )
        binding.augmentComposeView.setContent {
            SpatialControlAugment(
                state = controlBarState.value,
                statsSummaryState = statsSummaryState,
                composingTextState = composingTextState,
                onSelectTab = { tabId ->
                    tabs.find { it.tabId == tabId }?.let { selectTab(it) }
                },
                onCloseTab = { tabId ->
                    tabs.find { it.tabId == tabId }?.let { closeTab(it) }
                },
                onResolutionClick = { toggleResolutionSheet() },
                onKeyboardClick = { handleSoftKeyboardToggle() },
                onCommitComposing = {
                    if (activeTab?.state == ConnectionState.CONNECTED) {
                        binding.desktopSurface.flushComposingText()
                    }
                },
                onVirtualKeyTap = { evdev ->
                    if (activeTab?.state == ConnectionState.CONNECTED) {
                        binding.desktopSurface.flushComposingText()
                        inputMapper.tapEvdev(evdev)
                    }
                },
                onToggleStickyModifier = { evdev ->
                    if (activeTab?.state == ConnectionState.CONNECTED) {
                        inputMapper.toggleStickyModifier(evdev)
                    }
                },
                onKeysClick = { handleKeysToggle() },
                onAudioClick = { handleAudioToggle() },
                onMicClick = { handleMicToggle() },
                onOmarchyClick = { toggleOmarchySheet() },
                onCaptureClick = {
                    dismissBottomPanel()
                    keyCapturePaused = false
                    updateKeyCaptureRegistration()
                    binding.desktopSurface.togglePointerCapture()
                },
                onConfigClick = {
                    val tab = activeTab ?: return@SpatialControlAugment
                    if (activeBottomPanel.value == ActiveBottomPanel.EDIT_HOST &&
                        hostEditorSheetState.value.existingProfile?.id == tab.profile.id
                    ) {
                        dismissBottomPanel()
                    } else {
                        openProfileEditor(tab.profile)
                    }
                },
                onAddHostClick = {
                    if (activeBottomPanel.value == ActiveBottomPanel.ADD_HOST) {
                        dismissBottomPanel()
                    } else {
                        openProfileEditor(null)
                    }
                },
                onNewWindowSide = { side ->
                    dismissBottomPanel()
                    spawnSpatialWindow(activeTab, side)
                },
                onToggleCollapse = { setBarCollapsed(!barCollapsed) }
            )

            SpatialBottomSheetAugment(
                activePanel = activeBottomPanel.value,
                resolutionState = resolutionSheetState.value,
                omarchyState = omarchySheetState.value,
                quickPairState = quickPairSheetState.value,
                editorState = hostEditorSheetState.value,
                onSelectResolution = { preset -> applyResolutionPreset(preset) },
                onRunHyprAction = { action -> handleHyprAction(action) },
                onToggle444 = { enabled -> handleToggle444(enabled) },
                onApplyDeskLayout = { preset -> applyDeskLayoutPreset(preset) },
                onSendClipboardFile = {
                    pickClipboardFileLauncher.launch(arrayOf("*/*"))
                },
                onFetchRemoteClipboardFile = { serial, index, fileName ->
                    handleFetchRemoteClipboardFile(serial, index, fileName)
                },
                onPairWithLanPin = { endpoint, pin ->
                    handleQuickPairLanPin(endpoint, pin)
                },
                onPairWithCode = { code ->
                    handleQuickPairCode(code)
                },
                onRequestImportKey = {
                    pendingKeyCallback = { pem ->
                        hostEditorSheetState.value = hostEditorSheetState.value.copy(
                            importedKeyNonce = ++importedKeyCounter,
                            importedKeyPem = pem
                        )
                    }
                    pickKeyLauncher.launch(arrayOf("*/*"))
                },
                onSaveHost = { saved, connectNow -> handleSaveHostProfile(saved, connectNow) },
                onDeleteHost = { toDelete -> handleDeleteHostProfile(toDelete) },
                onDismiss = { dismissBottomPanel() }
            )
        }

        GliffKeyCaptureBridge.setServiceStateListener(object : GliffKeyCaptureBridge.ServiceStateListener {
            override fun onServiceConnectionChanged(connected: Boolean) {
                mainHandler.post {
                    updateKeyCaptureRegistration()
                    refreshUi()
                }
            }
        })

        // If launched via "New Window" targeting a specific profile, or dev TCP extra, open it directly.
        // PICO openWindowContainer(id, tag, bundle) passes our bundle under "pico_os_extra_data_bundle".
        val launchBundle = intent.getBundleExtra(PICO_EXTRA_DATA_BUNDLE) ?: intent.extras
        assignedWingSide = WindowSide.fromNameOrNull(launchBundle?.getString(EXTRA_WINDOW_SIDE))
        assignedAnchorOutput = launchBundle?.getString(EXTRA_ANCHOR_OUTPUT).orEmpty()
        assignedWingSide?.let { SpatialWindowSlotPlanner.markOpen(it) }
        SpatialWindowSlotPlanner.addListener(wingSlotListener)

        val launchProfileId = launchBundle?.getString(EXTRA_PROFILE_ID)
        val tcpConnect = launchBundle?.getString(EXTRA_TCP_CONNECT)
        val forceHeadless = launchBundle?.getBoolean(EXTRA_FORCE_HEADLESS, false) ?: false
        val extraRes = WindowLaunchPlanner.parseResolutionSpec(launchBundle?.getString(EXTRA_RESOLUTION))
        if (!launchProfileId.isNullOrEmpty()) {
            profileStore.loadAll().find { it.id == launchProfileId }?.let { stored ->
                val (profile, hasOverrides) = WindowLaunchPlanner.applyLaunchOverrides(
                    baseProfile = stored,
                    forceHeadless = forceHeadless,
                    resolutionOverride = extraRes
                )
                openTab(profile, connectImmediately = true, ephemeralOverrides = hasOverrides)
            }
        } else if (!tcpConnect.isNullOrBlank()) {
            val idx = tcpConnect.lastIndexOf(':')
            val host = if (idx > 0) tcpConnect.substring(0, idx) else tcpConnect
            val port = if (idx > 0) tcpConnect.substring(idx + 1).toIntOrNull() ?: 9000 else 9000
            val ephemeral = HostProfile(
                name = "TCP $host:$port",
                transportType = TransportType.TCP,
                host = host,
                port = port,
                resolutionMode = if (extraRes != null) ResolutionMode.CUSTOM else ResolutionMode.MATCH_COMPUTER,
                fixedWidth = extraRes?.first ?: HostProfile.DEFAULT_COMPUTER_WIDTH,
                fixedHeight = extraRes?.second ?: HostProfile.DEFAULT_COMPUTER_HEIGHT,
                fixedScale = extraRes?.third ?: HostProfile.DEFAULT_COMPUTER_SCALE
            )
            openTab(ephemeral, connectImmediately = true, ephemeralOverrides = true)
        }

        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        updateKeyCaptureRegistration()
        refreshUi()
        updateLanDiscoveryState()
    }

    override fun onPause() {
        super.onPause()
        activityResumed = false
        lanHostDiscovery.stop()
        setSoftKeyboardVisible(false)
        updateKeyCaptureRegistration()
        inputMapper.releaseAllHeldKeys()
        inputMapper.releaseAllButtons()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowHasFocus = hasFocus
        if (hasFocus && activeTab?.state == ConnectionState.CONNECTED) {
            binding.desktopSurface.requestFocus()
        } else if (!hasFocus) {
            inputMapper.releaseAllHeldKeys()
            inputMapper.releaseAllButtons()
        }
        updateKeyCaptureRegistration()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isConnected = activeTab?.state == ConnectionState.CONNECTED
        val editingSheetOpen = isEditorSheetOpen()
        if (isConnected && !editingSheetOpen && currentFocus !is EditText) {
            if (event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD && (!keyCapturePaused || softKeyboardVisible)) {
                if (binding.desktopSurface.dispatchImeKeyEvent(event)) return true
                return super.dispatchKeyEvent(event)
            }
            if (!keyCapturePaused) {
                val pressed = when (event.action) {
                    KeyEvent.ACTION_DOWN -> true
                    KeyEvent.ACTION_UP -> false
                    else -> null
                }
                if (pressed != null && GliffKeyCaptureBridge.shouldInterceptKeyCode(event.keyCode, event.scanCode)) {
                    if (pressed && event.repeatCount == 0) {
                        inputMapper.syncLocks(event.isCapsLockOn, event.isNumLockOn)
                    }
                    val handled = inputMapper.onKeyEvent(
                        androidKeyCode = event.keyCode,
                        scanCode = event.scanCode,
                        pressed = pressed,
                        repeatCount = event.repeatCount,
                        shiftPressed = event.isShiftPressed
                    )
                    if (handled) return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isEditorSheetOpen(): Boolean =
        activeBottomPanel.value == ActiveBottomPanel.EDIT_HOST ||
            activeBottomPanel.value == ActiveBottomPanel.ADD_HOST ||
            activeBottomPanel.value == ActiveBottomPanel.QUICK_PAIR

    private fun updateKeyCaptureRegistration() {
        val shouldCapture = activityResumed &&
            windowHasFocus &&
            !keyCapturePaused &&
            !isEditorSheetOpen() &&
            activeTab?.state == ConnectionState.CONNECTED
        GliffKeyCaptureBridge.setActiveTarget(if (shouldCapture) keyCaptureTarget else null)
    }

    override fun onDestroy() {
        super.onDestroy()
        SpatialWindowSlotPlanner.removeListener(wingSlotListener)
        assignedWingSide?.let { SpatialWindowSlotPlanner.markClosed(it) }
        GliffKeyCaptureBridge.setActiveTarget(null)
        GliffKeyCaptureBridge.setServiceStateListener(null)
        hintHideRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingUnicodePasteRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingUnicodePasteRunnable = null
        mainHandler.removeCallbacks(cursorUpdateRunnable)
        cursorPostScheduled.set(false)
        pendingCursorTab = null
        binding.desktopSurface.hideSoftKeyboard()
        reconnectRunnables.values.forEach { mainHandler.removeCallbacks(it) }
        reconnectRunnables.clear()
        reconnectAttempts.clear()
        reconnectLabels.clear()
        everConnectedTabs.clear()
        deskLayoutLaunchedTabs.clear()
        mouseDetector.stop()
        lanHostDiscovery.release()
        clipboardBridge.release()
        micRecorder.stop()
        tabs.forEach { tab ->
            HostAudioCoordinator.release(hostAudioKey(tab), tab.tabId)
            HostMicCoordinator.release(hostAudioKey(tab), tab.tabId)
            tab.disconnect(userInitiated = true)
        }
        tabs.clear()
        audioPlayer.release()
        decoder.release()
        ioExecutor.shutdown()
    }

    private fun handleAudioToggle() {
        val tab = activeTab ?: return
        if (tab.audioEnabled) {
            disableTabAudio(tab)
        } else {
            enableTabAudio(tab, claim = true)
        }
        refreshUi()
    }

    private fun handleMicToggle() {
        val tab = activeTab ?: return
        if (tab.profile.transportType != TransportType.SSH || tab.state != ConnectionState.CONNECTED) {
            return
        }
        if (tab.micEnabled) {
            disableTabMic(tab)
            refreshUi()
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            enableTabMic(tab)
            refreshUi()
        } else {
            requestMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun enableTabMic(tab: SessionTab, claim: Boolean = true) {
        if (tab.profile.transportType != TransportType.SSH || tab.state != ConnectionState.CONNECTED) {
            return
        }
        val key = hostAudioKey(tab)
        val onRevoked: () -> Unit = {
            mainHandler.post {
                tab.setMicEnabled(false)
                if (tab === activeTab) {
                    micRecorder.stop()
                    refreshUi()
                }
            }
        }
        val granted = if (claim) {
            HostMicCoordinator.claim(key, tab.tabId, onRevoked)
            true
        } else {
            HostMicCoordinator.tryAcquireIfUnowned(key, tab.tabId, onRevoked)
        }
        if (!granted) {
            tab.setMicEnabled(false)
            return
        }
        tab.setMicEnabled(true)
        if (!micRecorder.start()) {
            HostMicCoordinator.release(key, tab.tabId)
            tab.setMicEnabled(false)
            showHint("Could not start headset microphone")
        }
    }

    private fun disableTabMic(tab: SessionTab) {
        HostMicCoordinator.release(hostAudioKey(tab), tab.tabId)
        tab.setMicEnabled(false)
        if (tab === activeTab) {
            micRecorder.stop()
        }
    }

    private fun toggleOmarchySheet() {
        if (activeTab == null) return
        if (activeBottomPanel.value == ActiveBottomPanel.OMARCHY) {
            dismissBottomPanel()
            return
        }
        barCollapsed = false
        syncOmarchySheetState()
        activeBottomPanel.value = ActiveBottomPanel.OMARCHY
        updateKeyCaptureRegistration()
        refreshUi()
    }

    private fun syncOmarchySheetState() {
        val tab = activeTab ?: return
        val geom = tab.geometry
        val resText = if (tab.state == ConnectionState.CONNECTED) {
            val scale = geom.scaleMilli / 1000f
            val scaleStr = if (scale % 1f == 0f) "${scale.toInt()}×" else "%.1f×".format(scale)
            "${geom.streamResolutionLabel} @ $scaleStr"
        } else {
            "—"
        }
        omarchySheetState.value = OmarchySheetUiState(
            codecLabel = geom.codecDisplayLabel,
            chromaLabel = geom.chromaDisplayLabel,
            pipelineLabel = tab.serverPipeline.ifBlank { "GPU" }.uppercase(),
            resolutionLabel = resText,
            fps = tab.fps,
            mbit = tab.mbit,
            rttMs = tab.rttMs,
            prefer444 = tab.profile.prefer444,
            hardware444Supported = Dual420SurfaceRenderer.isHardware444Supported(),
            deskLayout = tab.profile.deskLayout,
            isSsh = tab.profile.transportType == TransportType.SSH,
            isHeadless = tab.headless,
            leftWingOpen = SpatialWindowSlotPlanner.isOpen(WindowSide.LEFT),
            rightWingOpen = SpatialWindowSlotPlanner.isOpen(WindowSide.RIGHT),
            remoteClipboardFiles = tab.remoteClipboardFiles
        )
    }

    private fun openQuickPairSheet(prefillEndpoint: String = "") {
        barCollapsed = false
        setSoftKeyboardVisible(false)
        if (binding.desktopSurface.hasPointerCapture()) {
            binding.desktopSurface.releasePointerCapture()
        }
        inputMapper.releaseAllHeldKeys()
        inputMapper.releaseAllButtons()
        quickPairSheetState.value = QuickPairSheetState(
            sessionNonce = ++quickPairSessionCounter,
            prefillEndpoint = prefillEndpoint,
            busy = false,
            errorMessage = ""
        )
        activeBottomPanel.value = ActiveBottomPanel.QUICK_PAIR
        updateKeyCaptureRegistration()
        refreshUi()
    }

    private fun handleQuickPairLanPin(endpoint: String, pin: String) {
        quickPairSheetState.value = quickPairSheetState.value.copy(busy = true, errorMessage = "")
        ioExecutor.execute {
            val result = QuickPairClient.fetchFromLanServer(endpoint, pin)
            mainHandler.post { completeQuickPair(result) }
        }
    }

    private fun handleQuickPairCode(code: String) {
        quickPairSheetState.value = quickPairSheetState.value.copy(busy = true, errorMessage = "")
        ioExecutor.execute {
            val result = QuickPairClient.parsePairingToken(code)
            mainHandler.post { completeQuickPair(result) }
        }
    }

    private fun completeQuickPair(result: Result<HostProfile>) {
        result.onSuccess { paired ->
            quickPairSheetState.value = quickPairSheetState.value.copy(busy = false, errorMessage = "")
            val existing = profileStore.loadAll().find {
                it.transportType == TransportType.SSH &&
                    it.host.equals(paired.host, ignoreCase = true) &&
                    it.username == paired.username
            }
            val merged = if (existing != null) {
                existing.copy(
                    name = paired.name.ifBlank { existing.name },
                    port = paired.port,
                    remoteCommand = paired.remoteCommand,
                    privateKeyPem = paired.privateKeyPem.ifBlank { existing.privateKeyPem },
                    macAddress = paired.macAddress.ifBlank { existing.macAddress }
                )
            } else {
                paired
            }
            handleSaveHostProfile(merged, connectNow = true)
            showHint("Paired with ${merged.displayLabel()}")
        }.onFailure { err ->
            quickPairSheetState.value = quickPairSheetState.value.copy(
                busy = false,
                errorMessage = err.message ?: "Pairing failed"
            )
        }
    }

    private fun handleWakeHost(profile: HostProfile) {
        if (profile.macAddress.isBlank()) return
        ioExecutor.execute {
            val res = WakeOnLan.sendMagicPacket(profile.macAddress, profile.host)
            mainHandler.post {
                res.onSuccess { mac ->
                    showHint("Wake-on-LAN sent to ${profile.displayLabel()} ($mac)")
                }.onFailure { err ->
                    showHint("Wake-on-LAN failed: ${err.message}")
                }
            }
        }
    }

    private fun stageAndOfferClipboardFile(tab: SessionTab, uri: Uri) {
        showHint("Preparing file for Omarchy clipboard…")
        ioExecutor.execute {
            val staged = runCatching {
                val displayName = resolveDocumentDisplayName(uri) ?: "shared_file"
                val outDir = File(cacheDir, "clipboard_out").apply { mkdirs() }
                outDir.listFiles()?.forEach { old -> runCatching { old.delete() } }
                val safeName = displayName.replace('/', '_').replace('\\', '_').ifBlank { "shared_file" }
                val outFile = File(outDir, safeName)
                contentResolver.openInputStream(uri)?.use { input ->
                    outFile.outputStream().use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                } ?: error("Cannot read selected file")
                safeName to outFile
            }
            mainHandler.post {
                staged.onSuccess { (safeName, outFile) ->
                    if (tab.state == ConnectionState.CONNECTED) {
                        tab.sendClipboardFile(safeName, outFile.absolutePath)
                        showHint("Ready to paste in Omarchy (Ctrl+V): $safeName")
                    }
                }.onFailure { err ->
                    showHint("Could not share file: ${err.message}")
                }
            }
        }
    }

    private fun resolveDocumentDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/')
    }.getOrNull()

    private fun handleFetchRemoteClipboardFile(serial: Int, index: Int, fileName: String) {
        val tab = activeTab ?: return
        if (tab.state != ConnectionState.CONNECTED) return
        val safeName = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "omarchy_file" }
        val stagingDir = File(cacheDir, "clipboard_in").apply { mkdirs() }
        val destFile = File(stagingDir, safeName)
        tab.fetchRemoteClipboardFile(serial, index, destFile.absolutePath)
        showHint("Downloading $safeName from Omarchy…")
    }

    private fun exportSavedFileToDownloads(name: String, stagedPath: String) {
        ioExecutor.execute {
            val staged = File(stagedPath)
            val savedLabel = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/GliffSpace")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("MediaStore insert failed")
                contentResolver.openOutputStream(uri)?.use { out ->
                    staged.inputStream().use { inp -> inp.copyTo(out, bufferSize = 64 * 1024) }
                } ?: error("Cannot write to Downloads")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                runCatching { staged.delete() }
                "Downloads/GliffSpace/$name"
            }.getOrElse {
                // Fallback to app-scoped Downloads directory
                val fallbackDir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir, "GliffSpace")
                    .apply { mkdirs() }
                val dest = File(fallbackDir, name)
                runCatching { staged.copyTo(dest, overwrite = true); staged.delete() }
                dest.absolutePath
            }
            mainHandler.post {
                showHint("Saved $savedLabel")
            }
        }
    }

    private fun handleHyprAction(action: String) {
        val tab = activeTab ?: return
        if (tab.state != ConnectionState.CONNECTED || tab.profile.transportType != TransportType.SSH) {
            return
        }
        tab.runHyprAction(action)
    }

    private fun handleToggle444(enabled: Boolean) {
        val tab = activeTab ?: return
        if (tab.profile.prefer444 == enabled) return
        tab.profile = tab.profile.copy(prefer444 = enabled)
        if (!tab.ephemeralOverrides && profileStore.loadAll().any { it.id == tab.profile.id }) {
            profileStore.save(tab.profile)
        }
        showHint(if (enabled) "Switching to 4:4:4 crisp text…" else "Switching to 4:2:0 stream…")
        connectTab(tab, fromAutoReconnect = false)
        syncOmarchySheetState()
    }

    private fun applyDeskLayoutPreset(preset: DeskLayoutPreset) {
        val tab = activeTab ?: return
        tab.profile = tab.profile.copy(deskLayout = preset)
        if (!tab.ephemeralOverrides && profileStore.loadAll().any { it.id == tab.profile.id }) {
            profileStore.save(tab.profile)
        }
        for (side in preset.wingSides) {
            if (!SpatialWindowSlotPlanner.isOpen(side)) {
                spawnSpatialWindow(tab, side)
            }
        }
        syncOmarchySheetState()
        refreshUi()
        showHint("Desk layout: ${preset.title}")
    }

    private fun updateLanDiscoveryState() {
        val isConnected = activeTab?.state == ConnectionState.CONNECTED
        if (activityResumed && !isConnected) {
            lanHostDiscovery.start()
        } else {
            lanHostDiscovery.stop()
        }
    }

    private fun setSoftKeyboardVisible(visible: Boolean) {
        if (visible) {
            if (activeTab?.state != ConnectionState.CONNECTED) return
            softKeyboardVisible = true
            binding.desktopSurface.showSoftKeyboard()
        } else {
            softKeyboardVisible = false
            observedImeInsetVisible = false
            binding.desktopSurface.hideSoftKeyboard()
            inputMapper.releaseStickyModifiers()
        }
    }

    private fun handleSoftKeyboardToggle() {
        if (activeTab?.state != ConnectionState.CONNECTED) return
        if (softKeyboardVisible) {
            setSoftKeyboardVisible(false)
            refreshUi()
            return
        }
        dismissBottomPanel()
        barCollapsed = false
        keyCapturePaused = false
        updateKeyCaptureRegistration()
        setSoftKeyboardVisible(true)
        refreshUi()
        val hasHardKeyboard = resources.configuration.keyboard != Configuration.KEYBOARD_NOKEYS &&
            resources.configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
        val showWithHard = runCatching {
            Settings.Secure.getInt(contentResolver, "show_ime_with_hard_keyboard", 0)
        }.getOrDefault(0)
        if (hasHardKeyboard && showWithHard == 0) {
            showHint(getString(R.string.keyboard_hard_kb_hint))
        }
    }

    private fun handleKeysToggle() {
        if (!GliffKeyCaptureBridge.isServiceConnected) {
            Toast.makeText(this, R.string.keys_enable_hint, Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        } else {
            keyCapturePaused = !keyCapturePaused
            updateKeyCaptureRegistration()
            refreshUi()
            showHint(
                if (keyCapturePaused) {
                    getString(R.string.released_hint)
                } else {
                    "Super shortcuts active (Super+Space, Super+Enter) — Shift+Esc to release"
                }
            )
        }
    }

    // --- Multi-window spatial launch ---

    private fun spawnSpatialWindow(sourceTab: SessionTab?, side: WindowSide) {
        val profile = sourceTab?.profile
        val isSaved = profile != null && profileStore.loadAll().any { it.id == profile.id }
        val plan = WindowLaunchPlanner.planNewWindow(
            profile = profile,
            isConnected = sourceTab?.state == ConnectionState.CONNECTED,
            connectedHeadless = sourceTab?.headless == true,
            isSavedProfile = isSaved,
            sourceGeometry = sourceTab?.geometry
        )
        val parsedRes = WindowLaunchPlanner.parseResolutionSpec(plan.resolutionSpec)
        val (targetWidthDp, targetHeightDp) = if (parsedRes != null) {
            SpatialWindowSizing.resolveDp(
                viewWidth = parsedRes.first,
                viewHeight = parsedRes.second,
                scaleMilli = (parsedRes.third * 1000f).toInt()
            )
        } else {
            SpatialWindowSizing.resolveDp(
                viewWidth = HostProfile.DEFAULT_COMPUTER_WIDTH,
                viewHeight = HostProfile.DEFAULT_COMPUTER_HEIGHT,
                scaleMilli = (HostProfile.DEFAULT_COMPUTER_SCALE * 1000f).toInt()
            )
        }

        val bundle = Bundle().apply {
            plan.profileId?.let { putString(EXTRA_PROFILE_ID, it) }
            plan.tcpEndpoint?.let { putString(EXTRA_TCP_CONNECT, it) }
            if (plan.forceHeadless) putBoolean(EXTRA_FORCE_HEADLESS, true)
            plan.resolutionSpec?.let { putString(EXTRA_RESOLUTION, it) }
            putString(EXTRA_WINDOW_SIDE, side.name)
            sourceTab?.outputName?.takeIf { it.isNotBlank() }?.let {
                putString(EXTRA_ANCHOR_OUTPUT, it)
            }
        }

        SpatialWindowSlotPlanner.setRequestedSize(
            side = side,
            widthDp = targetWidthDp,
            heightDp = targetHeightDp
        )

        val opened = runCatching {
            openWindowContainer(
                id = side.containerId,
                tag = side.containerTag,
                bundle = bundle
            )
            true
        }.onFailure { err ->
            android.util.Log.w("GliffWindow", "openWindowContainer(${side.containerId}) failed; falling back to Intent", err)
        }.getOrDefault(false)

        if (!opened) {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                putExtras(bundle)
            }
            startActivity(intent)
        }
    }

    // --- Profile & Tab Management ---

    private fun openProfileEditor(existing: HostProfile?, prefillLan: DiscoveredLanHost? = null) {
        barCollapsed = false
        setSoftKeyboardVisible(false)
        if (binding.desktopSurface.hasPointerCapture()) {
            binding.desktopSurface.releasePointerCapture()
        }
        inputMapper.releaseAllHeldKeys()
        inputMapper.releaseAllButtons()
        hostEditorSheetState.value = HostEditorSheetState(
            sessionNonce = ++editorSessionCounter,
            existingProfile = existing,
            prefillName = prefillLan?.serviceName.orEmpty(),
            prefillHost = prefillLan?.hostAddress.orEmpty(),
            prefillPort = prefillLan?.port ?: 22
        )
        activeBottomPanel.value = if (existing == null) {
            ActiveBottomPanel.ADD_HOST
        } else {
            ActiveBottomPanel.EDIT_HOST
        }
        updateKeyCaptureRegistration()
        refreshUi()
    }

    private fun handleSaveHostProfile(saved: HostProfile, connectNow: Boolean) {
        profileStore.save(saved)
        // Update any existing tabs referencing this profile
        tabs.filter { it.profile.id == saved.id }.forEach { tab ->
            tab.profile = saved
            cancelAutoReconnect(tab.tabId, resetAttempts = true)
        }
        dismissBottomPanel()
        if (connectNow) {
            val current = activeTab
            if (current != null && current.profile.id == saved.id) {
                lastAppliedWindowPx = null
                connectTab(current, fromAutoReconnect = false)
            } else {
                openTab(saved, connectImmediately = true)
            }
        } else {
            refreshUi()
        }
    }

    private fun handleDeleteHostProfile(toDelete: HostProfile) {
        profileStore.delete(toDelete.id)
        dismissBottomPanel()
        refreshUi()
    }

    private fun dismissBottomPanel() {
        if (activeBottomPanel.value == ActiveBottomPanel.NONE) return
        activeBottomPanel.value = ActiveBottomPanel.NONE
        updateKeyCaptureRegistration()
        if (activeTab?.state == ConnectionState.CONNECTED) {
            binding.desktopSurface.requestFocus()
        }
        refreshUi()
    }

    private fun openTab(
        profile: HostProfile,
        connectImmediately: Boolean,
        ephemeralOverrides: Boolean = false
    ) {
        val tab = SessionTab(profile, this, ephemeralOverrides = ephemeralOverrides)
        tabs.add(tab)
        selectTab(tab)
        if (connectImmediately) {
            connectTab(tab)
        }
    }

    private fun connectTab(tab: SessionTab, fromAutoReconnect: Boolean = false) {
        if (!fromAutoReconnect) {
            cancelAutoReconnect(tab.tabId, resetAttempts = true)
        } else {
            reconnectLabels.remove(tab.tabId)
        }
        val (surfW, surfH) = binding.desktopSurface.currentSurfaceSize()
        val (initW, initH, initScale) = WindowLaunchPlanner.resolveInitialConnectGeometry(
            profile = tab.profile,
            ephemeralOverrides = tab.ephemeralOverrides,
            surfaceWidth = surfW,
            surfaceHeight = surfH,
            surfaceScale = binding.desktopSurface.currentDisplayScale()
        )
        val want444 = tab.profile.prefer444 && Dual420SurfaceRenderer.isHardware444Supported()
        tab.connect(
            initWidth = initW,
            initHeight = initH,
            initScale = initScale,
            monitorSide = assignedWingSide?.name.orEmpty(),
            anchorOutput = assignedAnchorOutput,
            prefer444 = want444
        )
        syncVideoActiveFlags()
        refreshUi()
    }

    private fun cancelAutoReconnect(tabId: String, resetAttempts: Boolean) {
        reconnectRunnables.remove(tabId)?.let { mainHandler.removeCallbacks(it) }
        reconnectLabels.remove(tabId)
        if (resetAttempts) {
            reconnectAttempts.remove(tabId)
        }
    }

    private fun maybeScheduleAutoReconnect(tab: SessionTab) {
        if (reconnectRunnables.containsKey(tab.tabId)) return
        val attempt = reconnectAttempts[tab.tabId] ?: 0
        val shouldRetry = ReconnectPolicy.shouldAutoReconnect(
            wasEverConnected = everConnectedTabs.contains(tab.tabId),
            state = tab.state,
            userInitiatedDisconnect = tab.userInitiatedDisconnect,
            lastErrorFatal = tab.lastErrorFatal,
            statusMessage = tab.statusMessage,
            attemptIndex = attempt
        )
        if (!shouldRetry) return

        val delayMs = ReconnectPolicy.delayMsForAttempt(attempt)
        reconnectAttempts[tab.tabId] = attempt + 1
        val delaySec = (delayMs / 1000L).coerceAtLeast(1L)
        reconnectLabels[tab.tabId] = "Reconnecting (${attempt + 1}/${ReconnectPolicy.MAX_ATTEMPTS}) in ${delaySec}s…"
        val runnable = Runnable {
            reconnectRunnables.remove(tab.tabId)
            if (!tabs.contains(tab)) return@Runnable
            if (tab.state == ConnectionState.ERROR || tab.state == ConnectionState.CLOSED) {
                connectTab(tab, fromAutoReconnect = true)
            }
        }
        reconnectRunnables[tab.tabId] = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun toggleResolutionSheet() {
        if (activeTab == null) return
        if (activeBottomPanel.value == ActiveBottomPanel.RESOLUTION) {
            dismissBottomPanel()
            return
        }
        barCollapsed = false
        syncResolutionSheetState()
        activeBottomPanel.value = ActiveBottomPanel.RESOLUTION
        updateKeyCaptureRegistration()
        refreshUi()
    }

    private fun syncResolutionSheetState() {
        val tab = activeTab ?: return
        val mode = tab.profile.resolutionMode
        val w = if (tab.state == ConnectionState.CONNECTED) tab.geometry.viewWidth else tab.profile.fixedWidth
        val h = if (tab.state == ConnectionState.CONNECTED) tab.geometry.viewHeight else tab.profile.fixedHeight
        val scale = if (tab.state == ConnectionState.CONNECTED) {
            tab.geometry.scaleMilli / 1000f
        } else {
            tab.profile.fixedScale
        }
        val scaleLabel = if (scale % 1f == 0f) "${scale.toInt()}×" else "%.1f×".format(scale)
        val summary = if (mode == ResolutionMode.FIT_WINDOW) {
            "Fit Spatial Window (${w}×${h} @ 1×)"
        } else {
            "${w}×${h} @ $scaleLabel"
        }
        resolutionSheetState.value = ResolutionSheetUiState(
            currentMode = mode,
            currentWidth = w,
            currentHeight = h,
            currentScale = scale,
            activeSummary = summary
        )
    }

    private fun applyResolutionPreset(preset: ResolutionPreset) {
        val tab = activeTab ?: return
        lastAppliedWindowPx = null
        if (preset.isFit) {
            tab.profile = tab.profile.copy(resolutionMode = ResolutionMode.FIT_WINDOW)
            val (w, h) = binding.desktopSurface.currentSurfaceSize()
            if (w >= 64 && h >= 64) {
                tab.sendResize(w, h, 1.0f)
            }
        } else {
            val w = preset.width ?: return
            val h = preset.height ?: return
            val s = preset.scale ?: 1.0f
            tab.profile = tab.profile.copy(
                resolutionMode = ResolutionMode.CUSTOM,
                fixedWidth = w,
                fixedHeight = h,
                fixedScale = s
            )
            tab.sendResize(w, h, s)
        }
        if (!tab.ephemeralOverrides && profileStore.loadAll().any { it.id == tab.profile.id }) {
            profileStore.save(tab.profile)
        }
        syncResolutionSheetState()
        refreshUi()
    }

    private fun syncVideoActiveFlags() {
        val current = activeTab
        val ready = surfaceReady
        for (t in tabs) {
            t.setVideoActive(t === current && ready)
        }
    }

    private fun hideCursorOverlay() {
        binding.remoteCursorOverlay.hide()
        if (binding.remoteCursorOverlay.visibility != View.GONE) {
            binding.remoteCursorOverlay.visibility = View.GONE
        }
    }

    private fun selectTab(tab: SessionTab?) {
        if (activeTab === tab) {
            refreshUi()
            return
        }
        inputMapper.releaseAllHeldKeys()
        inputMapper.releaseAllButtons()
        audioPlayer.stopAndClear()
        activeTab?.let { prev ->
            if (prev.micEnabled) disableTabMic(prev)
        }
        activeTab = tab
        if (tab == null || tab.state != ConnectionState.CONNECTED) {
            setSoftKeyboardVisible(false)
        }
        syncVideoActiveFlags()
        pendingCursorTab = null
        lastCursorX = Double.NaN
        lastCursorY = Double.NaN
        cursorUsesPhysicalCoords = false
        hideCursorOverlay()

        if (tab != null) {
            val geom = tab.geometry
            inputMapper.updateRemoteGeometry(geom.logicalWidth, geom.logicalHeight)
            binding.desktopSurface.updateRemoteViewSize(geom.viewWidth, geom.viewHeight)
            binding.desktopSurface.applyRemoteCursor(tab.cursorBitmap, tab.cursorHotX, tab.cursorHotY)

            if (tab.state == ConnectionState.CONNECTED) {
                decoder.resetForTabSwitch(
                    width = geom.streamWidth,
                    height = geom.streamHeight,
                    extradata = geom.extradata,
                    mimeType = geom.codecMime,
                    dual420 = geom.isDual420,
                    auxExtradata = geom.auxExtradata
                )
                if (tab.profile.resolutionMode == ResolutionMode.FIT_WINDOW) {
                    val (w, h) = binding.desktopSurface.currentSurfaceSize()
                    if (w >= 64 && h >= 64 && (w != geom.viewWidth || h != geom.viewHeight)) {
                        tab.sendResize(w, h, binding.desktopSurface.currentDisplayScale())
                    }
                }
                clipboardBridge.pushCurrentLocalText()
            }
            binding.desktopSurface.requestFocus()
        }
        updateKeyCaptureRegistration()
        refreshUi()
    }

    private fun closeTab(tab: SessionTab) {
        val idx = tabs.indexOf(tab)
        if (idx < 0) return
        cancelAutoReconnect(tab.tabId, resetAttempts = true)
        everConnectedTabs.remove(tab.tabId)
        deskLayoutLaunchedTabs.remove(tab.tabId)
        disableTabAudio(tab)
        disableTabMic(tab)
        tab.disconnect(userInitiated = true)
        tabs.removeAt(idx)
        if (activeTab === tab) {
            val next = tabs.getOrNull(idx) ?: tabs.getOrNull(idx - 1)
            selectTab(next)
        } else {
            refreshUi()
        }
    }

    // --- DesktopSurfaceView.Listener ---

    override fun onSurfaceReady(surface: Surface, width: Int, height: Int, scale: Float) {
        surfaceReady = true
        decoder.attachSurface(surface)
        syncVideoActiveFlags()
        activeTab?.let { tab ->
            if (tab.state == ConnectionState.CONNECTED) {
                val geom = tab.geometry
                decoder.onStreamConfig(
                    width = geom.streamWidth,
                    height = geom.streamHeight,
                    extradata = geom.extradata,
                    mimeType = geom.codecMime,
                    dual420 = geom.isDual420,
                    auxExtradata = geom.auxExtradata
                )
                if (tab.profile.resolutionMode == ResolutionMode.FIT_WINDOW && width >= 64 && height >= 64) {
                    tab.sendResize(width, height, scale)
                }
            }
        }
    }

    override fun onSurfaceResized(width: Int, height: Int, scale: Float) {
        val tab = activeTab ?: return
        if (tab.state != ConnectionState.CONNECTED) return
        if (tab.profile.resolutionMode != ResolutionMode.FIT_WINDOW) return
        if (width >= 64 && height >= 64) {
            tab.sendResize(width, height, scale)
        }
    }

    override fun onSurfaceDestroyed() {
        surfaceReady = false
        syncVideoActiveFlags()
        decoder.attachSurface(null)
    }

    override fun onPointerCaptureChanged(captured: Boolean) {
        pointerCaptured = captured
        if (captured && softKeyboardVisible) {
            setSoftKeyboardVisible(false)
        }
        refreshUi()
        if (captured) {
            showHint(getString(R.string.capture_hint))
        }
    }

    override fun onDesktopInteracted() {
        if (keyCapturePaused) {
            keyCapturePaused = false
            updateKeyCaptureRegistration()
            refreshUi()
        }
    }

    override fun onImeComposingTextChanged(text: String) {
        if (composingTextState.value != text) {
            composingTextState.value = text
        }
    }

    // --- SessionTabListener (called on Rust JNI thread!) ---

    override fun onTabStateChanged(tab: SessionTab) {
        mainHandler.post {
            when (tab.state) {
                ConnectionState.CONNECTED -> {
                    everConnectedTabs.add(tab.tabId)
                    cancelAutoReconnect(tab.tabId, resetAttempts = true)
                }
                ConnectionState.ERROR, ConnectionState.CLOSED -> {
                    maybeScheduleAutoReconnect(tab)
                }
                else -> {}
            }

            if (tab === activeTab) {
                val prev = lastObservedState
                lastObservedState = tab.state
                if (tab.state == ConnectionState.CONNECTED && prev != ConnectionState.CONNECTED) {
                    keyCapturePaused = false
                    enableTabAudio(tab, claim = false)
                    if (tab.profile.transportType == TransportType.SSH) {
                        val micGranted = ContextCompat.checkSelfPermission(
                            this,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (micGranted) {
                            enableTabMic(tab, claim = false)
                        } else if (assignedWingSide == null) {
                            requestMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                    clipboardBridge.pushCurrentLocalText()
                    binding.desktopSurface.requestFocus()
                    // Auto-open saved multi-wing desk layout once on the root window
                    if (assignedWingSide == null &&
                        tab.profile.deskLayout.wingSides.isNotEmpty() &&
                        deskLayoutLaunchedTabs.add(tab.tabId)
                    ) {
                        for (side in tab.profile.deskLayout.wingSides) {
                            if (!SpatialWindowSlotPlanner.isOpen(side)) {
                                spawnSpatialWindow(tab, side)
                            }
                        }
                    }
                } else if (tab.state != ConnectionState.CONNECTED) {
                    setSoftKeyboardVisible(false)
                    disableTabAudio(tab)
                    disableTabMic(tab)
                    barCollapsed = false
                }
                updateKeyCaptureRegistration()
                updateLanDiscoveryState()
            }
            refreshUi()
        }
    }

    override fun onTabStatsChanged(tab: SessionTab) {
        if (tab !== activeTab) return
        mainHandler.post {
            if (tab === activeTab && tab.state == ConnectionState.CONNECTED) {
                val summary = tab.statsSummary()
                if (statsSummaryState.value != summary) {
                    statsSummaryState.value = summary
                }
                if (activeBottomPanel.value == ActiveBottomPanel.OMARCHY) {
                    syncOmarchySheetState()
                }
            }
        }
    }

    override fun onTabHostKeyFingerprint(tab: SessionTab, fingerprint: String) {
        if (tab.profile.hostKeyFingerprint.isEmpty()) {
            val profileId = tab.profile.id
            tab.profile = tab.profile.copy(hostKeyFingerprint = fingerprint)
            if (!ioExecutor.isShutdown) {
                runCatching {
                    ioExecutor.execute {
                        profileStore.updateFingerprint(profileId, fingerprint)
                    }
                }
            }
        }
    }

    override fun onTabHostMacAddress(tab: SessionTab, macAddress: String) {
        val norm = WakeOnLan.normalizeMac(macAddress) ?: return
        if (tab.profile.macAddress != norm) {
            val profileId = tab.profile.id
            tab.profile = tab.profile.copy(macAddress = norm)
            if (!ioExecutor.isShutdown) {
                runCatching {
                    ioExecutor.execute {
                        profileStore.updateMacAddress(profileId, norm)
                    }
                }
            }
        }
    }

    override fun onTabStreamConfig(tab: SessionTab, geometry: StreamGeometry) {
        if (tab === activeTab) {
            decoder.onStreamConfig(
                width = geometry.streamWidth,
                height = geometry.streamHeight,
                extradata = geometry.extradata,
                mimeType = geometry.codecMime,
                dual420 = geometry.isDual420,
                auxExtradata = geometry.auxExtradata
            )
            mainHandler.post {
                inputMapper.updateRemoteGeometry(geometry.logicalWidth, geometry.logicalHeight)
                binding.desktopSurface.updateRemoteViewSize(geometry.viewWidth, geometry.viewHeight)
                syncSpatialWindowToStream(tab, geometry)
                refreshUi()
            }
        }
    }

    /**
     * Programmatically resize the PICO OS 6.3 planar `WindowContainer` to match the remote
     * computer's aspect ratio and logical size (`3072x1920 @ 2x` -> `1536x960 dp`) with zero
     * black bars. Uses `streamWidth`/`streamHeight` with `scaleMilli` because `scaleMilli`
     * folds in any server rate-ladder downscale (`stream / scale == constant logical desktop`).
     */
    private fun syncSpatialWindowToStream(tab: SessionTab, geometry: StreamGeometry) {
        if (tab.profile.resolutionMode == ResolutionMode.FIT_WINDOW) return
        val density = resources.displayMetrics.density
        val targetPx = SpatialWindowSizing.resolvePx(
            viewWidth = geometry.streamWidth,
            viewHeight = geometry.streamHeight,
            scaleMilli = geometry.scaleMilli,
            density = density
        )
        if (lastAppliedWindowPx == targetPx) return
        lastAppliedWindowPx = targetPx
        val ok = runCatching {
            SpatialContainerUtils.resizeCurrentWindowContainer(this, targetPx.first, targetPx.second)
        }.getOrDefault(false)
        android.util.Log.i(
            "GliffWindow",
            "resizeCurrentWindowContainer(${targetPx.first}x${targetPx.second}px, density=$density) -> $ok (stream=${geometry.streamWidth}x${geometry.streamHeight} view=${geometry.viewWidth}x${geometry.viewHeight} @ ${geometry.scaleMilli / 1000f}x)"
        )
    }

    private fun setBarCollapsed(collapsed: Boolean) {
        barCollapsed = collapsed
        if (collapsed) {
            activeBottomPanel.value = ActiveBottomPanel.NONE
            updateKeyCaptureRegistration()
        }
        refreshUi()
    }

    override fun onTabVideoFrame(
        tab: SessionTab,
        frameId: Long,
        ptsUs: Long,
        keyframe: Boolean,
        data: ByteBuffer,
        auxData: ByteBuffer?
    ): Boolean {
        return if (tab === activeTab && surfaceReady) {
            decoder.decodeFrame(ptsUs, keyframe, data, auxData)
        } else {
            false
        }
    }

    private var lastCursorLogMs = 0L
    private var lastCursorVisible: Boolean? = null
    private var lastCursorX = Double.NaN
    private var lastCursorY = Double.NaN
    private var cursorUsesPhysicalCoords = false
    @Volatile
    private var pendingCursorTab: SessionTab? = null
    @Volatile
    private var pendingCursorX = 0.0
    @Volatile
    private var pendingCursorY = 0.0
    @Volatile
    private var pendingCursorVisible = false
    private val cursorPostScheduled = AtomicBoolean(false)
    private val cursorUpdateRunnable = Runnable {
        cursorPostScheduled.set(false)
        val tab = pendingCursorTab
        if (tab == null || tab !== activeTab || tab.headless) return@Runnable
        val x = pendingCursorX
        val y = pendingCursorY
        val visible = pendingCursorVisible

        val geom = tab.geometry
        val logicalW = geom.logicalWidth.coerceAtLeast(1.0)
        val logicalH = geom.logicalHeight.coerceAtLeast(1.0)
        val viewW = geom.viewWidth.coerceAtLeast(1).toDouble()
        val viewH = geom.viewHeight.coerceAtLeast(1).toDouble()

        if (x > logicalW + 2.0 || y > logicalH + 2.0) {
            cursorUsesPhysicalCoords = true
        }
        val refW = if (cursorUsesPhysicalCoords) viewW else logicalW
        val refH = if (cursorUsesPhysicalCoords) viewH else logicalH

        val moved = !lastCursorX.isNaN() && (lastCursorX != x || lastCursorY != y)
        lastCursorX = x
        lastCursorY = y
        val inBounds = x >= 0.0 && y >= 0.0 && x <= refW && y <= refH

        val shouldShow = inBounds && (visible || moved)
        val surface = binding.desktopSurface
        val sx = surface.x + ((x / refW) * surface.width).toFloat()
        val sy = surface.y + ((y / refH) * surface.height).toFloat()

        val now = android.os.SystemClock.uptimeMillis()
        if (lastCursorVisible != visible || now - lastCursorLogMs > 2000L) {
            lastCursorVisible = visible
            lastCursorLogMs = now
            android.util.Log.i(
                "GliffCursor",
                "CursorPos x=$x y=$y -> screen=($sx,$sy) visible=$visible show=$shouldShow bmp=${tab.cursorBitmap != null} surf=${surface.width}x${surface.height}"
            )
        }

        if (!shouldShow || surface.width <= 0 || surface.height <= 0) {
            hideCursorOverlay()
            return@Runnable
        }

        if (binding.remoteCursorOverlay.visibility != View.VISIBLE) {
            binding.remoteCursorOverlay.visibility = View.VISIBLE
        }
        binding.remoteCursorOverlay.updateCursor(
            x = sx,
            y = sy,
            visible = true,
            bitmap = tab.cursorBitmap,
            hotX = tab.cursorHotX.toFloat(),
            hotY = tab.cursorHotY.toFloat()
        )
    }

    override fun onTabCursorChanged(tab: SessionTab) {
        if (tab === activeTab) {
            mainHandler.post {
                val bmp = tab.cursorBitmap
                binding.desktopSurface.applyRemoteCursor(bmp, tab.cursorHotX, tab.cursorHotY)
                if (tab.headless) {
                    hideCursorOverlay()
                }
            }
        }
    }

    override fun onTabCursorMoved(tab: SessionTab, x: Double, y: Double, visible: Boolean) {
        if (tab === activeTab && !tab.headless) {
            pendingCursorX = x
            pendingCursorY = y
            pendingCursorVisible = visible
            pendingCursorTab = tab
            if (cursorPostScheduled.compareAndSet(false, true)) {
                mainHandler.post(cursorUpdateRunnable)
            }
        }
    }

    override fun onTabClipboardText(tab: SessionTab, text: String) {
        if (tab === activeTab) {
            clipboardBridge.applyRemoteText(text)
        }
    }

    override fun onTabClipboardImage(tab: SessionTab, mime: String, data: ByteArray) {
        if (tab === activeTab) {
            clipboardBridge.applyRemoteImage(mime, data)
            mainHandler.post { showHint("Copied image from Omarchy") }
        }
    }

    override fun onTabClipboardFilesOffered(tab: SessionTab, offer: RemoteClipboardFileOffer) {
        if (tab === activeTab) {
            mainHandler.post {
                if (activeBottomPanel.value == ActiveBottomPanel.OMARCHY) {
                    syncOmarchySheetState()
                }
                val first = offer.files.firstOrNull()
                if (first != null) {
                    showHint("File copied on Omarchy: ${first.name} — open Omarchy to save")
                }
            }
        }
    }

    override fun onTabClipboardFileSaved(tab: SessionTab, name: String, destPath: String, size: Long) {
        if (tab === activeTab) {
            exportSavedFileToDownloads(name, destPath)
        }
    }

    override fun onTabAudioPcm(tab: SessionTab, pcm: ByteBuffer, length: Int) {
        if (tab === activeTab && tab.audioEnabled) {
            audioPlayer.enqueue(pcm, length)
        }
    }

    override fun onTabActionFeedback(tab: SessionTab, message: String) {
        if (tab === activeTab && message.isNotBlank()) {
            mainHandler.post { showHint(message) }
        }
    }

    private fun hostAudioKey(tab: SessionTab): String =
        "${tab.profile.host.lowercase()}:${tab.profile.port}"

    private fun enableTabAudio(tab: SessionTab, claim: Boolean) {
        if (tab.profile.transportType != TransportType.SSH || tab.state != ConnectionState.CONNECTED) {
            return
        }
        val key = hostAudioKey(tab)
        val onRevoked: () -> Unit = {
            mainHandler.post {
                tab.setAudioEnabled(false)
                if (tab === activeTab) {
                    audioPlayer.stopAndClear()
                    refreshUi()
                }
            }
        }
        val granted = if (claim) {
            HostAudioCoordinator.claim(key, tab.tabId, onRevoked)
            true
        } else {
            HostAudioCoordinator.tryAcquireIfUnowned(key, tab.tabId, onRevoked)
        }
        tab.setAudioEnabled(granted)
        if (!granted && tab === activeTab) {
            audioPlayer.stopAndClear()
        }
    }

    private fun disableTabAudio(tab: SessionTab) {
        HostAudioCoordinator.release(hostAudioKey(tab), tab.tabId)
        tab.setAudioEnabled(false)
        if (tab === activeTab) {
            audioPlayer.stopAndClear()
        }
    }

    // --- UI Rendering ---

    private fun refreshUi() {
        val tab = activeTab
        val isConnected = tab?.state == ConnectionState.CONNECTED
        val showAudio = isConnected && tab?.profile?.transportType == TransportType.SSH
        val keysLabel = when {
            !GliffKeyCaptureBridge.isServiceConnected -> getString(R.string.keys_enable)
            keyCapturePaused -> getString(R.string.keys_paused)
            else -> getString(R.string.keys_active)
        }
        val keysActive = GliffKeyCaptureBridge.isServiceConnected && !keyCapturePaused
        val resolutionLabel = if (tab != null && isConnected) {
            when (tab.profile.resolutionMode) {
                ResolutionMode.FIT_WINDOW -> "Fit"
                else -> "${tab.geometry.viewWidth}×${tab.geometry.viewHeight}"
            }
        } else {
            "Res"
        }
        val keyboardLabel = if (softKeyboardVisible) {
            getString(R.string.keyboard_active)
        } else {
            getString(R.string.keyboard_show)
        }
        val activeModifiers = if (isConnected) inputMapper.activeStickyModifiers() else emptySet()
        val audioEnabled = showAudio && tab?.audioEnabled == true
        val audioLabel = if (audioEnabled) {
            getString(R.string.audio_on)
        } else {
            getString(R.string.audio_muted)
        }
        val micEnabled = showAudio && tab?.micEnabled == true
        val micLabel = if (micEnabled) {
            getString(R.string.mic_on)
        } else {
            getString(R.string.mic_off)
        }
        val captureLabel = if (pointerCaptured) {
            getString(R.string.release_mouse)
        } else {
            getString(R.string.capture_mouse)
        }
        val reconnectBanner = tab?.let { reconnectLabels[it.tabId] }.orEmpty()

        if (activeBottomPanel.value == ActiveBottomPanel.RESOLUTION) {
            syncResolutionSheetState()
        } else if (activeBottomPanel.value == ActiveBottomPanel.OMARCHY) {
            syncOmarchySheetState()
        }

        val nextStats = if (isConnected) tab?.statsSummary().orEmpty() else ""
        if (statsSummaryState.value != nextStats) {
            statsSummaryState.value = nextStats
        }

        controlBarState.value = ControlBarUiState(
            tabs = tabs.map { t ->
                TabChipUi(
                    tabId = t.tabId,
                    label = t.profile.displayLabel(),
                    state = t.state,
                    isActive = t === tab
                )
            },
            hasActiveTab = tab != null,
            reconnectingBanner = reconnectBanner,
            isConnected = isConnected,
            resolutionLabel = resolutionLabel,
            keyboardLabel = keyboardLabel,
            softKeyboardVisible = isConnected && softKeyboardVisible,
            activeModifiers = activeModifiers,
            keysLabel = keysLabel,
            keysActive = keysActive,
            showAudio = showAudio,
            audioLabel = audioLabel,
            audioEnabled = audioEnabled,
            showMic = showAudio,
            micLabel = micLabel,
            micEnabled = micEnabled,
            showOmarchy = isConnected,
            showCapture = mouseDetector.hasPhysicalMouse || pointerCaptured,
            captureLabel = captureLabel,
            pointerCaptured = pointerCaptured,
            leftWingOpen = SpatialWindowSlotPlanner.isOpen(WindowSide.LEFT),
            rightWingOpen = SpatialWindowSlotPlanner.isOpen(WindowSide.RIGHT),
            collapsed = barCollapsed,
            activePanel = activeBottomPanel.value
        )

        if (isConnected) {
            binding.launchComposeView.visibility = View.GONE
            return
        }

        lastCursorX = Double.NaN
        lastCursorY = Double.NaN
        hideCursorOverlay()
        binding.launchComposeView.visibility = View.VISIBLE
        val savedProfiles = profileStore.loadAll()
        val savedKeys = savedProfiles.map { "${it.host.lowercase()}:${it.port}" }.toSet()
        val nearbyLan = discoveredLanHosts.filter { item ->
            item.isPairingServer || item.sshKey.lowercase() !in savedKeys
        }
        val activeSessionBanner = tab?.let {
            ActiveSessionBannerUi(
                profile = it.profile,
                title = it.profile.displayLabel(),
                endpoint = LaunchScreenFormatter.compactEndpoint(it.profile),
                modeLabel = LaunchScreenFormatter.modeLabel(it.profile),
                state = it.state,
                statusBadge = LaunchScreenFormatter.statusBadge(it.state, reconnectBanner),
                statusMessage = it.statusMessage,
                reconnectBanner = reconnectBanner,
                isConnecting = it.state == ConnectionState.CONNECTING
            )
        }
        launchScreenState.value = LaunchScreenUiState(
            activeSession = activeSessionBanner,
            savedHosts = savedProfiles.map(LaunchScreenFormatter::toHostCard),
            discoveredLanHosts = nearbyLan
        )
    }

    private fun showHint(text: String) {
        hintHideRunnable?.let { mainHandler.removeCallbacks(it) }
        binding.hintBanner.text = text
        binding.hintBanner.visibility = View.VISIBLE
        val hide = Runnable { binding.hintBanner.visibility = View.GONE }
        hintHideRunnable = hide
        mainHandler.postDelayed(hide, HINT_DURATION_MS)
    }
}
