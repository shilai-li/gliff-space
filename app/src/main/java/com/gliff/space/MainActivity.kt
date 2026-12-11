package com.gliff.space

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.gliff.space.core.ConnectionState
import com.gliff.space.core.HostProfile
import com.gliff.space.core.HostProfileStore
import com.gliff.space.core.ResolutionMode
import com.gliff.space.core.SessionTab
import com.gliff.space.core.SessionTabListener
import com.gliff.space.core.StreamGeometry
import com.gliff.space.core.TransportType
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.gliff.space.databinding.ActivityMainBinding
import com.gliff.space.input.ClipboardBridge
import com.gliff.space.input.InputMapper
import com.gliff.space.input.InputSink
import com.gliff.space.ui.ProfileEditorDialog
import com.gliff.space.video.DesktopSurfaceView
import com.gliff.space.video.H264SurfaceDecoder

class MainActivity : AppCompatActivity(), SessionTabListener, DesktopSurfaceView.Listener {

    companion object {
        const val EXTRA_PROFILE_ID = "com.gliff.space.EXTRA_PROFILE_ID"
        const val EXTRA_TCP_CONNECT = "com.gliff.space.EXTRA_TCP_CONNECT"
        const val EXTRA_RESOLUTION = "com.gliff.space.EXTRA_RESOLUTION"
        private const val HINT_DURATION_MS = 3200L
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var profileStore: HostProfileStore
    private lateinit var decoder: H264SurfaceDecoder
    private lateinit var inputMapper: InputMapper
    private lateinit var clipboardBridge: ClipboardBridge

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tabs = ArrayList<SessionTab>()
    private var activeTab: SessionTab? = null
    private var surfaceReady = false
    private var pendingKeyCallback: ((String) -> Unit)? = null
    private var hintHideRunnable: Runnable? = null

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

            override fun onReleaseHotkey() {
                mainHandler.post {
                    if (binding.desktopSurface.hasPointerCapture()) {
                        binding.desktopSurface.releasePointerCapture()
                    }
                    showHint(getString(R.string.released_hint))
                }
            }
        })

        clipboardBridge = ClipboardBridge(this) { localText ->
            activeTab?.sendClipboardText(localText)
        }
        clipboardBridge.start()

        binding.desktopSurface.listener = this
        binding.desktopSurface.inputMapper = inputMapper

        binding.btnAddHost.setOnClickListener {
            openProfileEditor(null)
        }
        binding.btnNewWindow.setOnClickListener {
            spawnSpatialWindow(activeTab?.profile?.id)
        }
        binding.btnCapture.setOnClickListener {
            binding.desktopSurface.togglePointerCapture()
        }
        binding.btnResolution.setOnClickListener {
            showResolutionMenu()
        }

        // If launched via "New Window" targeting a specific profile, or dev TCP extra, open it directly.
        val launchProfileId = intent.getStringExtra(EXTRA_PROFILE_ID)
        val tcpConnect = intent.getStringExtra(EXTRA_TCP_CONNECT)
        val extraRes = parseResolutionSpec(intent.getStringExtra(EXTRA_RESOLUTION))
        if (!launchProfileId.isNullOrEmpty()) {
            profileStore.loadAll().find { it.id == launchProfileId }?.let { profile ->
                openTab(profile, connectImmediately = true)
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
            openTab(ephemeral, connectImmediately = true)
        }

        refreshUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        hintHideRunnable?.let { mainHandler.removeCallbacks(it) }
        clipboardBridge.stop()
        tabs.forEach { it.disconnect() }
        tabs.clear()
        decoder.release()
    }

    // --- Multi-window spatial launch ---

    private fun spawnSpatialWindow(profileId: String?) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            if (profileId != null) {
                putExtra(EXTRA_PROFILE_ID, profileId)
            }
        }
        startActivity(intent)
    }

    // --- Profile & Tab Management ---

    private fun openProfileEditor(existing: HostProfile?) {
        ProfileEditorDialog(
            activity = this,
            existing = existing,
            onPickKeyFile = { onLoaded ->
                pendingKeyCallback = onLoaded
                pickKeyLauncher.launch(arrayOf("*/*"))
            },
            onSave = { saved, connectNow ->
                profileStore.save(saved)
                // Update any existing tabs referencing this profile
                tabs.filter { it.profile.id == saved.id }.forEach { it.profile = saved }
                if (connectNow) {
                    openTab(saved, connectImmediately = true)
                } else {
                    refreshUi()
                }
            },
            onDelete = { toDelete ->
                profileStore.delete(toDelete.id)
                refreshUi()
            }
        ).show()
    }

    private fun openTab(profile: HostProfile, connectImmediately: Boolean) {
        val tab = SessionTab(profile, this)
        tabs.add(tab)
        selectTab(tab)
        if (connectImmediately) {
            connectTab(tab)
        }
    }

    private fun connectTab(tab: SessionTab) {
        val p = tab.profile
        val (initW, initH, initScale) = when (p.resolutionMode) {
            ResolutionMode.MATCH_COMPUTER -> {
                if (p.transportType == TransportType.SSH) {
                    // 0x0 tells gliff_space_core to auto-probe the host's primary Hyprland monitor over SSH
                    Triple(0, 0, p.fixedScale)
                } else {
                    Triple(p.fixedWidth, p.fixedHeight, p.fixedScale)
                }
            }
            ResolutionMode.CUSTOM -> Triple(p.fixedWidth, p.fixedHeight, p.fixedScale)
            ResolutionMode.FIT_WINDOW -> {
                val (w, h) = binding.desktopSurface.currentSurfaceSize()
                Triple(
                    if (w >= 64) w else 1920,
                    if (h >= 64) h else 1080,
                    binding.desktopSurface.currentDisplayScale()
                )
            }
        }
        tab.connect(initW, initH, initScale)
        refreshUi()
    }

    private fun showResolutionMenu() {
        val tab = activeTab ?: return
        val presets = listOf(
            "Computer Native (3072×1920 @ 2×)" to Triple(3072, 1920, 2.0f),
            "HiDPI 16:10 (2560×1600 @ 1.5×)" to Triple(2560, 1600, 1.5f),
            "Full HD (1920×1080 @ 1×)" to Triple(1920, 1080, 1.0f),
            "Fit Spatial Window (1×)" to null
        )
        val labels = presets.map { it.first }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Remote Display Resolution")
            .setItems(labels) { _, idx ->
                val choice = presets[idx].second
                if (choice == null) {
                    tab.profile = tab.profile.copy(resolutionMode = ResolutionMode.FIT_WINDOW)
                    val (w, h) = binding.desktopSurface.currentSurfaceSize()
                    if (w >= 64 && h >= 64) {
                        tab.sendResize(w, h, 1.0f)
                    }
                } else {
                    tab.profile = tab.profile.copy(
                        resolutionMode = ResolutionMode.CUSTOM,
                        fixedWidth = choice.first,
                        fixedHeight = choice.second,
                        fixedScale = choice.third
                    )
                    tab.sendResize(choice.first, choice.second, choice.third)
                }
                if (profileStore.loadAll().any { it.id == tab.profile.id }) {
                    profileStore.save(tab.profile)
                }
                refreshUi()
            }
            .show()
    }

    private fun parseResolutionSpec(spec: String?): Triple<Int, Int, Float>? {
        if (spec.isNullOrBlank()) return null
        val (dims, scaleStr) = if ('@' in spec) {
            spec.substringBefore('@') to spec.substringAfter('@')
        } else {
            spec to "1.0"
        }
        val parts = dims.lowercase().split('x')
        if (parts.size != 2) return null
        val w = parts[0].toIntOrNull() ?: return null
        val h = parts[1].toIntOrNull() ?: return null
        val s = scaleStr.toFloatOrNull() ?: 1.0f
        if (w < 64 || h < 64) return null
        return Triple(w, h, s.coerceIn(0.5f, 4.0f))
    }

    private fun selectTab(tab: SessionTab?) {
        if (activeTab === tab) {
            refreshUi()
            return
        }
        inputMapper.releaseAllHeldKeys()
        inputMapper.releaseAllButtons()
        activeTab = tab

        if (tab != null) {
            val geom = tab.geometry
            inputMapper.updateRemoteGeometry(geom.logicalWidth, geom.logicalHeight)
            binding.desktopSurface.updateRemoteViewSize(geom.viewWidth, geom.viewHeight)
            binding.desktopSurface.applyRemoteCursor(tab.cursorBitmap, tab.cursorHotX, tab.cursorHotY)

            if (tab.state == ConnectionState.CONNECTED) {
                decoder.resetForTabSwitch(geom.streamWidth, geom.streamHeight, geom.extradata)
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
        refreshUi()
    }

    private fun closeTab(tab: SessionTab) {
        val idx = tabs.indexOf(tab)
        if (idx < 0) return
        tab.disconnect()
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
        activeTab?.let { tab ->
            if (tab.state == ConnectionState.CONNECTED) {
                val geom = tab.geometry
                decoder.onStreamConfig(geom.streamWidth, geom.streamHeight, geom.extradata)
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
        decoder.attachSurface(null)
    }

    override fun onPointerCaptureChanged(captured: Boolean) {
        binding.btnCapture.text = if (captured) {
            getString(R.string.release_mouse)
        } else {
            getString(R.string.capture_mouse)
        }
        if (captured) {
            showHint(getString(R.string.capture_hint))
        }
    }

    // --- SessionTabListener (called on Rust JNI thread!) ---

    override fun onTabStateChanged(tab: SessionTab) {
        mainHandler.post {
            if (tab === activeTab && tab.state == ConnectionState.CONNECTED) {
                clipboardBridge.pushCurrentLocalText()
            }
            refreshUi()
        }
    }

    override fun onTabHostKeyFingerprint(tab: SessionTab, fingerprint: String) {
        if (tab.profile.hostKeyFingerprint.isEmpty()) {
            profileStore.updateFingerprint(tab.profile.id, fingerprint)
            tab.profile = tab.profile.copy(hostKeyFingerprint = fingerprint)
        }
    }

    override fun onTabStreamConfig(tab: SessionTab, geometry: StreamGeometry) {
        if (tab === activeTab) {
            decoder.onStreamConfig(geometry.streamWidth, geometry.streamHeight, geometry.extradata)
            mainHandler.post {
                inputMapper.updateRemoteGeometry(geometry.logicalWidth, geometry.logicalHeight)
                binding.desktopSurface.updateRemoteViewSize(geometry.viewWidth, geometry.viewHeight)
                refreshUi()
            }
        }
    }

    override fun onTabVideoFrame(
        tab: SessionTab,
        frameId: Long,
        ptsUs: Long,
        keyframe: Boolean,
        data: ByteArray
    ) {
        if (tab === activeTab && surfaceReady) {
            decoder.decodeFrame(ptsUs, keyframe, data)
        }
    }

    private var loggedCursorPos = false

    override fun onTabCursorChanged(tab: SessionTab) {
        if (tab === activeTab) {
            mainHandler.post {
                val bmp = tab.cursorBitmap
                binding.desktopSurface.applyRemoteCursor(bmp, tab.cursorHotX, tab.cursorHotY)
                if (!tab.headless) {
                    if (bmp != null) {
                        binding.remoteCursorOverlay.setImageBitmap(bmp)
                    } else {
                        // Hyprland's ext-image-copy-capture cursor session frequently emits
                        // transparent buffers; fall back to crisp arrow pointer per gliff docs.
                        binding.remoteCursorOverlay.setImageResource(R.drawable.ic_cursor_arrow)
                    }
                } else {
                    binding.remoteCursorOverlay.visibility = View.GONE
                }
            }
        }
    }

    override fun onTabCursorMoved(tab: SessionTab, x: Double, y: Double, visible: Boolean) {
        if (tab === activeTab && !tab.headless) {
            mainHandler.post {
                if (!loggedCursorPos) {
                    loggedCursorPos = true
                    android.util.Log.i(
                        "GliffCursor",
                        "First remote CursorPos x=$x y=$y visible=$visible view=${tab.geometry.viewWidth}x${tab.geometry.viewHeight} logical=${tab.geometry.logicalWidth}x${tab.geometry.logicalHeight}"
                    )
                }
                if (!visible) {
                    binding.remoteCursorOverlay.visibility = View.GONE
                    return@post
                }
                val surface = binding.desktopSurface
                if (surface.width <= 0 || surface.height <= 0) return@post

                val bmp = tab.cursorBitmap
                if (bmp != null) {
                    binding.remoteCursorOverlay.setImageBitmap(bmp)
                } else {
                    binding.remoteCursorOverlay.setImageResource(R.drawable.ic_cursor_arrow)
                }

                // Hyprland's ext_image_copy_capture_cursor_session_v1 reports output-relative
                // logical coordinates (0..logicalWidth, 0..logicalHeight).
                val refW = tab.geometry.logicalWidth.coerceAtLeast(1.0)
                val refH = tab.geometry.logicalHeight.coerceAtLeast(1.0)
                val hotX = if (bmp != null) tab.cursorHotX.toFloat() else (3f * resources.displayMetrics.density)
                val hotY = if (bmp != null) tab.cursorHotY.toFloat() else (2f * resources.displayMetrics.density)
                val sx = surface.x + ((x / refW) * surface.width).toFloat()
                val sy = surface.y + ((y / refH) * surface.height).toFloat()
                binding.remoteCursorOverlay.x = sx - hotX
                binding.remoteCursorOverlay.y = sy - hotY
                binding.remoteCursorOverlay.visibility = View.VISIBLE
            }
        }
    }

    override fun onTabClipboardText(tab: SessionTab, text: String) {
        if (tab === activeTab) {
            clipboardBridge.applyRemoteText(text)
        }
    }

    // --- UI Rendering ---

    private fun refreshUi() {
        rebuildTabStrip()
        val tab = activeTab

        binding.statsText.text = tab?.statsSummary().orEmpty()
        val isConnected = tab?.state == ConnectionState.CONNECTED
        binding.btnCapture.visibility = if (isConnected) View.VISIBLE else View.GONE
        binding.btnResolution.visibility = if (isConnected) View.VISIBLE else View.GONE
        if (tab != null && tab.state == ConnectionState.CONNECTED) {
            binding.btnResolution.text = when (tab.profile.resolutionMode) {
                ResolutionMode.FIT_WINDOW -> "Fit"
                else -> "${tab.geometry.viewWidth}×${tab.geometry.viewHeight}"
            }
        }

        if (tab != null && tab.state == ConnectionState.CONNECTED) {
            binding.overlayPanel.visibility = View.GONE
            return
        }

        binding.overlayPanel.visibility = View.VISIBLE
        if (tab == null) {
            binding.overlayTitle.text = getString(R.string.empty_title)
            binding.overlayStatus.text = getString(R.string.empty_subtitle)
            binding.btnPrimaryAction.text = getString(R.string.add_host)
            binding.btnPrimaryAction.setOnClickListener { openProfileEditor(null) }
            binding.btnSecondaryAction.visibility = View.GONE
        } else {
            binding.overlayTitle.text = tab.profile.displayLabel()
            binding.overlayStatus.text = "${tab.profile.endpointSummary()}\n\n${tab.statusMessage}"
            binding.btnPrimaryAction.text = if (tab.state == ConnectionState.CONNECTING) {
                "Connecting…"
            } else {
                getString(R.string.reconnect)
            }
            binding.btnPrimaryAction.isEnabled = tab.state != ConnectionState.CONNECTING
            binding.btnPrimaryAction.setOnClickListener { connectTab(tab) }
            binding.btnSecondaryAction.visibility = View.VISIBLE
            binding.btnSecondaryAction.text = getString(R.string.edit_host)
            binding.btnSecondaryAction.setOnClickListener { openProfileEditor(tab.profile) }
        }

        rebuildSavedHostsList()
    }

    private fun rebuildTabStrip() {
        val container = binding.tabContainer
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)

        for (tab in tabs) {
            val view = inflater.inflate(R.layout.item_tab, container, false)
            val isActive = tab === activeTab
            view.setBackgroundResource(
                if (isActive) R.drawable.bg_tab_active else R.drawable.bg_tab_inactive
            )

            val dot = view.findViewById<View>(R.id.tabStatusDot)
            val dotColor = when (tab.state) {
                ConnectionState.CONNECTED -> R.color.status_connected
                ConnectionState.CONNECTING -> R.color.status_connecting
                ConnectionState.ERROR -> R.color.status_error
                ConnectionState.IDLE, ConnectionState.CLOSED -> R.color.status_idle
            }
            dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, dotColor))

            val label = view.findViewById<TextView>(R.id.tabLabel)
            label.text = tab.profile.displayLabel()

            val close = view.findViewById<TextView>(R.id.tabClose)
            close.setOnClickListener { closeTab(tab) }

            view.setOnClickListener { selectTab(tab) }
            container.addView(view)
        }
    }

    private fun rebuildSavedHostsList() {
        val list = binding.savedHostsList
        list.removeAllViews()
        val profiles = profileStore.loadAll()
        binding.savedHostsHeader.visibility = if (profiles.isEmpty()) View.GONE else View.VISIBLE

        for (profile in profiles) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_tab_active)
                val pad = (12 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, pad / 2)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * resources.displayMetrics.density).toInt()
                }
            }

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            info.addView(TextView(this).apply {
                text = profile.displayLabel()
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                textSize = 14f
            })
            info.addView(TextView(this).apply {
                text = profile.endpointSummary()
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 11f
            })
            row.addView(info)

            row.addView(Button(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.edit_host)
                textSize = 12f
                setOnClickListener { openProfileEditor(profile) }
            })

            row.addView(Button(this).apply {
                text = getString(R.string.connect)
                textSize = 12f
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = (6 * resources.displayMetrics.density).toInt() }
                layoutParams = lp
                setOnClickListener { openTab(profile, connectImmediately = true) }
            })

            list.addView(row)
        }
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
