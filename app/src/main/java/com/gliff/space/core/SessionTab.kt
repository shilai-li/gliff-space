package com.gliff.space.core

import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.util.UUID

enum class ConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    ERROR,
    CLOSED
}

data class StreamGeometry(
    val codecMime: String = "video/avc",
    val chromaMode: String = "single420",
    val streamWidth: Int = 1920,
    val streamHeight: Int = 1080,
    val viewWidth: Int = 1920,
    val viewHeight: Int = 1080,
    val scaleMilli: Int = 1000,
    val fpsCap: Int = 60,
    val extradata: ByteArray = ByteArray(0),
    val auxExtradata: ByteArray = ByteArray(0)
) {
    val isDual420: Boolean
        get() = chromaMode == "dual420"

    val chromaDisplayLabel: String
        get() = when (chromaMode) {
            "dual420", "native444" -> "4:4:4"
            else -> "4:2:0"
        }

    val codecDisplayLabel: String
        get() = when (codecMime) {
            "video/av01" -> "AV1"
            "video/hevc" -> "HEVC"
            else -> "H.264"
        }

    /**
     * Human-readable resolution label showing the encoded stream size and, when `gliff-server`
     * rate-ladder downscales the stream below the virtual desktop size, the scale percentage
     * (e.g. `3072×1728 (80%)`).
     */
    val streamResolutionLabel: String
        get() {
            val base = "${streamWidth}×${streamHeight}"
            if (viewWidth > 0 && viewHeight > 0 && (streamWidth < viewWidth || streamHeight < viewHeight)) {
                val pct = kotlin.math.round(
                    minOf(
                        streamWidth.toDouble() / viewWidth.toDouble(),
                        streamHeight.toDouble() / viewHeight.toDouble()
                    ) * 100.0
                ).toInt().coerceIn(1, 99)
                return "$base ($pct%)"
            }
            return base
        }

    val logicalWidth: Double
        get() = streamWidth.toDouble() / (scaleMilli.coerceAtLeast(100) / 1000.0)

    val logicalHeight: Double
        get() = streamHeight.toDouble() / (scaleMilli.coerceAtLeast(100) / 1000.0)
}

data class RemoteClipboardFileEntry(
    val index: Int,
    val name: String,
    val sizeBytes: Long
)

data class RemoteClipboardFileOffer(
    val serial: Int,
    val files: List<RemoteClipboardFileEntry>
)

interface SessionTabListener {
    fun onTabStateChanged(tab: SessionTab)
    fun onTabStatsChanged(tab: SessionTab) {}
    fun onTabHostKeyFingerprint(tab: SessionTab, fingerprint: String)
    fun onTabHostMacAddress(tab: SessionTab, macAddress: String) {}
    fun onTabStreamConfig(tab: SessionTab, geometry: StreamGeometry)
    fun onTabVideoFrame(
        tab: SessionTab,
        frameId: Long,
        ptsUs: Long,
        keyframe: Boolean,
        data: ByteBuffer,
        auxData: ByteBuffer?
    ): Boolean
    fun onTabCursorChanged(tab: SessionTab)
    fun onTabCursorMoved(tab: SessionTab, x: Double, y: Double, visible: Boolean)
    fun onTabClipboardText(tab: SessionTab, text: String)
    fun onTabClipboardImage(tab: SessionTab, mime: String, data: ByteArray) {}
    fun onTabClipboardFilesOffered(tab: SessionTab, offer: RemoteClipboardFileOffer) {}
    fun onTabClipboardFileSaved(tab: SessionTab, name: String, destPath: String, size: Long) {}
    fun onTabAudioPcm(tab: SessionTab, pcm: ByteBuffer, length: Int)
    fun onTabActionFeedback(tab: SessionTab, message: String) {}
}

/**
 * Owns one native Rust gliff session corresponding to a single tab (and remote `--headless`
 * screen). Multiple tabs can stay connected simultaneously inside one or more spatial windows.
 */
class SessionTab(
    var profile: HostProfile,
    private val listener: SessionTabListener,
    val ephemeralOverrides: Boolean = false
) {
    val tabId: String = UUID.randomUUID().toString()

    @Volatile
    var state: ConnectionState = ConnectionState.IDLE
        private set

    @Volatile
    var statusMessage: String = "Disconnected"
        private set

    @Volatile
    var outputName: String = ""
        private set

    @Volatile
    var headless: Boolean = true
        private set

    @Volatile
    var serverPipeline: String = ""
        private set

    @Volatile
    var geometry: StreamGeometry = StreamGeometry()
        private set

    @Volatile
    var fps: Float = 0f
        private set

    @Volatile
    var mbit: Float = 0f
        private set

    @Volatile
    var rttMs: Float = 0f
        private set

    @Volatile
    var cursorBitmap: Bitmap? = null
        private set

    @Volatile
    var cursorHotX: Int = 0
        private set

    @Volatile
    var cursorHotY: Int = 0
        private set

    @Volatile
    var audioEnabled: Boolean = false
        private set

    @Volatile
    var micEnabled: Boolean = false
        private set

    @Volatile
    var remoteClipboardFiles: RemoteClipboardFileOffer? = null
        private set

    @Volatile
    var lastErrorFatal: Boolean = false
        private set

    @Volatile
    var lastErrorCode: Int = 0
        private set

    @Volatile
    var userInitiatedDisconnect: Boolean = false
        private set

    private val handleLock = Any()
    private var nativeHandle: Long = 0L

    @Volatile
    private var videoActive: Boolean = true

    fun connect(
        initWidth: Int,
        initHeight: Int,
        initScale: Float,
        monitorSide: String = "",
        anchorOutput: String = "",
        prefer444: Boolean = false
    ) {
        disconnect(userInitiated = false)
        userInitiatedDisconnect = false
        lastErrorFatal = false
        lastErrorCode = 0
        state = ConnectionState.CONNECTING
        statusMessage = "Connecting to ${profile.displayLabel()}…"
        listener.onTabStateChanged(this)

        val callback = object : SessionCallback {
            override fun onConnecting() {
                state = ConnectionState.CONNECTING
                statusMessage = "Connecting to ${profile.displayLabel()}…"
                listener.onTabStateChanged(this@SessionTab)
            }

            override fun onHostKeyFingerprint(fingerprint: String) {
                listener.onTabHostKeyFingerprint(this@SessionTab, fingerprint)
            }

            override fun onHostMacAddress(macAddress: String) {
                listener.onTabHostMacAddress(this@SessionTab, macAddress)
            }

            override fun onConnected(outputName: String, headless: Boolean, serverPipeline: String) {
                this@SessionTab.outputName = outputName
                this@SessionTab.headless = headless
                this@SessionTab.serverPipeline = serverPipeline
                state = ConnectionState.CONNECTED
                statusMessage = "Connected ($outputName)"
                listener.onTabStateChanged(this@SessionTab)
            }

            override fun onStreamConfig(
                codecMime: String,
                chromaMode: String,
                width: Int,
                height: Int,
                viewWidth: Int,
                viewHeight: Int,
                scaleMilli: Int,
                fpsCap: Int,
                extradata: ByteArray,
                auxExtradata: ByteArray
            ) {
                val geom = StreamGeometry(
                    codecMime = codecMime,
                    chromaMode = chromaMode,
                    streamWidth = width,
                    streamHeight = height,
                    viewWidth = viewWidth,
                    viewHeight = viewHeight,
                    scaleMilli = scaleMilli,
                    fpsCap = fpsCap,
                    extradata = extradata,
                    auxExtradata = auxExtradata
                )
                geometry = geom
                listener.onTabStreamConfig(this@SessionTab, geom)
            }

            override fun onVideoFrame(
                frameId: Long,
                ptsUs: Long,
                keyframe: Boolean,
                data: ByteBuffer,
                auxData: ByteBuffer?
            ): Boolean {
                return listener.onTabVideoFrame(this@SessionTab, frameId, ptsUs, keyframe, data, auxData)
            }

            override fun onCursorShape(
                id: Int,
                width: Int,
                height: Int,
                hotX: Int,
                hotY: Int,
                bgra: ByteArray
            ) {
                cursorBitmap = decodeBgraCursor(width, height, bgra)
                cursorHotX = hotX.coerceIn(0, (width - 1).coerceAtLeast(0))
                cursorHotY = hotY.coerceIn(0, (height - 1).coerceAtLeast(0))
                listener.onTabCursorChanged(this@SessionTab)
            }

            override fun onCursorPos(x: Double, y: Double, shapeId: Int, visible: Boolean) {
                listener.onTabCursorMoved(this@SessionTab, x, y, visible)
            }

            override fun onClipboardText(text: String) {
                listener.onTabClipboardText(this@SessionTab, text)
            }

            override fun onClipboardImage(mime: String, data: ByteArray) {
                remoteClipboardFiles = null
                listener.onTabClipboardImage(this@SessionTab, mime, data)
            }

            override fun onClipboardFilesOffered(
                serial: Int,
                names: Array<String>,
                sizes: LongArray
            ) {
                val entries = names.indices.map { idx ->
                    RemoteClipboardFileEntry(
                        index = idx,
                        name = names[idx],
                        sizeBytes = sizes.getOrElse(idx) { 0L }
                    )
                }
                val offer = RemoteClipboardFileOffer(serial = serial, files = entries)
                remoteClipboardFiles = offer
                listener.onTabClipboardFilesOffered(this@SessionTab, offer)
            }

            override fun onClipboardFileSaved(name: String, destPath: String, size: Long) {
                listener.onTabClipboardFileSaved(this@SessionTab, name, destPath, size)
            }

            override fun onAudioPcm(pcm: ByteBuffer, length: Int) {
                if (audioEnabled) {
                    listener.onTabAudioPcm(this@SessionTab, pcm, length)
                }
            }

            override fun onStats(fps: Float, mbit: Float, rttMs: Float) {
                this@SessionTab.fps = fps
                this@SessionTab.mbit = mbit
                this@SessionTab.rttMs = rttMs
                listener.onTabStatsChanged(this@SessionTab)
            }

            override fun onActionFeedback(message: String) {
                listener.onTabActionFeedback(this@SessionTab, message)
            }

            override fun onError(code: Int, message: String, fatal: Boolean) {
                lastErrorCode = code
                lastErrorFatal = fatal
                state = ConnectionState.ERROR
                statusMessage = if (code != 0) "Error $code: $message" else message
                listener.onTabStateChanged(this@SessionTab)
            }

            override fun onClosed() {
                if (state != ConnectionState.ERROR) {
                    state = ConnectionState.CLOSED
                    statusMessage = "Session closed"
                }
                fps = 0f
                mbit = 0f
                rttMs = 0f
                micEnabled = false
                listener.onTabStateChanged(this@SessionTab)
            }
        }

        val handle = when (profile.transportType) {
            TransportType.TCP -> NativeBridge.nativeStartTcpSession(
                addr = "${profile.host}:${profile.port}",
                initWidth = initWidth,
                initHeight = initHeight,
                initScale = initScale,
                maxWidth = 3840,
                maxHeight = 2160,
                prefer444 = prefer444,
                callback = callback
            )
            TransportType.SSH -> NativeBridge.nativeStartSshSession(
                host = profile.host,
                port = profile.port,
                username = profile.username,
                privateKeyPem = profile.privateKeyPem,
                passphrase = profile.passphrase,
                password = profile.password,
                remoteCommand = profile.remoteCommand,
                expectedFingerprint = profile.hostKeyFingerprint,
                initWidth = initWidth,
                initHeight = initHeight,
                initScale = initScale,
                maxWidth = 3840,
                maxHeight = 2160,
                monitorSide = monitorSide,
                anchorOutput = anchorOutput,
                prefer444 = prefer444,
                callback = callback
            )
        }
        synchronized(handleLock) {
            nativeHandle = handle
            if (handle != 0L) {
                NativeBridge.nativeSetVideoActive(handle, videoActive)
            }
        }
    }

    fun sendResize(width: Int, height: Int, scale: Float) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L && width >= 64 && height >= 64) {
            NativeBridge.nativeSendResize(h, width, height, scale)
        }
    }

    fun sendKey(evdevCode: Int, pressed: Boolean) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) NativeBridge.nativeSendKey(h, evdevCode, pressed)
    }

    fun sendLocks(caps: Boolean, num: Boolean) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) NativeBridge.nativeSendLocks(h, caps, num)
    }

    fun sendPointerMotion(x: Double, y: Double) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) NativeBridge.nativeSendPointerMotion(h, x, y)
    }

    fun sendPointerButton(evdevButton: Int, pressed: Boolean) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) NativeBridge.nativeSendPointerButton(h, evdevButton, pressed)
    }

    fun sendPointerAxis(axis: Int, value: Double, discrete: Int?, stop: Boolean) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) {
            NativeBridge.nativeSendPointerAxis(
                h,
                axis,
                value,
                discrete != null,
                discrete ?: 0,
                stop
            )
        }
    }

    fun sendRequestKeyframe() {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) NativeBridge.nativeSendRequestKeyframe(h)
    }

    fun sendClipboardText(text: String) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) NativeBridge.nativeSendClipboardText(h, text)
    }

    fun sendClipboardImage(mime: String, data: ByteArray) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L && data.isNotEmpty()) {
            NativeBridge.nativeSendClipboardImage(h, mime, data)
        }
    }

    fun sendClipboardFile(name: String, localPath: String) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L && name.isNotBlank() && localPath.isNotBlank()) {
            NativeBridge.nativeSendClipboardFile(h, name, localPath)
        }
    }

    fun fetchRemoteClipboardFile(serial: Int, index: Int, destPath: String) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L && destPath.isNotBlank()) {
            NativeBridge.nativeFetchRemoteClipboardFile(h, serial, index, destPath)
        }
    }

    fun setVideoActive(active: Boolean) {
        synchronized(handleLock) {
            if (videoActive == active) return
            videoActive = active
            val h = nativeHandle
            if (h != 0L) {
                NativeBridge.nativeSetVideoActive(h, active)
            }
        }
    }

    fun setAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) NativeBridge.nativeSetAudioEnabled(h, enabled)
    }

    fun setMicEnabled(enabled: Boolean) {
        micEnabled = enabled
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) NativeBridge.nativeSetMicEnabled(h, enabled)
    }

    fun sendMicPcm(pcm: ByteArray, length: Int) {
        if (!micEnabled || length <= 0) return
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) NativeBridge.nativeSendMicPcm(h, pcm, length)
    }

    fun runHyprAction(action: String) {
        val h = synchronized(handleLock) { nativeHandle }
        if (h != 0L) NativeBridge.nativeRunHyprAction(h, action)
    }

    fun disconnect(userInitiated: Boolean = true) {
        userInitiatedDisconnect = userInitiated
        audioEnabled = false
        micEnabled = false
        val old = synchronized(handleLock) {
            val h = nativeHandle
            nativeHandle = 0L
            h
        }
        if (old != 0L) {
            NativeBridge.nativeDestroy(old)
        }
        if (state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING) {
            state = ConnectionState.CLOSED
            statusMessage = "Disconnected"
        }
    }

    fun statsSummary(): String {
        if (state != ConnectionState.CONNECTED) return ""
        val codecTag = geometry.codecDisplayLabel
        val chromaTag = geometry.chromaDisplayLabel
        val pipe = if (serverPipeline.isNotEmpty()) {
            "${serverPipeline.uppercase()}→$codecTag $chromaTag"
        } else {
            "$codecTag $chromaTag"
        }
        val rttPart = if (rttMs > 0.05f) " · %.0f ms".format(rttMs) else ""
        return formatStatsSummary(geometry.streamResolutionLabel, fps, mbit, rttPart, pipe)
    }

    internal companion object {
        fun formatStatsSummary(
            resolutionLabel: String,
            fps: Float,
            mbit: Float,
            rttPart: String,
            pipe: String
        ): String = "%s · %2.0f fps · %4.1f Mbps%s · %s".format(
            resolutionLabel,
            fps,
            mbit,
            rttPart,
            pipe
        )
    }

    private fun decodeBgraCursor(width: Int, height: Int, bgra: ByteArray): Bitmap? {
        if (width <= 0 || height <= 0 || bgra.size != width * height * 4) return null
        val pixels = IntArray(width * height)
        var nonTransparent = false
        var firstPixel = 0
        var uniform = true
        for (i in pixels.indices) {
            val off = i * 4
            val b = bgra[off].toInt() and 0xFF
            val g = bgra[off + 1].toInt() and 0xFF
            val r = bgra[off + 2].toInt() and 0xFF
            val a = bgra[off + 3].toInt() and 0xFF
            val argb = (a shl 24) or (r shl 16) or (g shl 8) or b
            if (a > 0) nonTransparent = true
            if (i == 0) {
                firstPixel = argb
            } else if (argb != firstPixel) {
                uniform = false
            }
            pixels[i] = argb
        }
        // Matches upstream gliff `has_visible_shape`: reject all-transparent AND uniform
        // opaque-black buffers that Hyprland emits on cursor capture quirks.
        if (!nonTransparent || uniform) return null
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }
}
