package com.gliff.space.video

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ultra-low-latency hardware H.264 decoder using Android `MediaCodec` rendering directly to a
 * `SurfaceView` Surface.
 *
 * Key optimizations for Qualcomm Snapdragon XR2 / XR2+ (PICO Space Pro) + `gliff-server`:
 * - Sets Qualcomm decode-order & low-latency vendor keys (`vendor.qti-ext-dec-low-latency.enable`,
 *   `vendor.qti-ext-dec-picture-order.enable`, `KEY_LOW_LATENCY`, `KEY_OPERATING_RATE`) so High
 *   profile streams without VUI `max_num_reorder_frames=0` output immediately without DPB lag.
 * - Runs a dedicated output drain thread that renders frames via `releaseOutputBuffer(idx, true)`
 *   the instant Qualcomm DSP completes each frame — never waiting for the next input packet.
 */
class H264SurfaceDecoder(
    private val onNeedKeyframe: () -> Unit
) {
    private val lock = Any()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var drainThread: Thread? = null
    private val drainRunning = AtomicBoolean(false)

    // Dual420 (AVC444) auxiliary decoder + GPU recombine renderer (active only when chroma == "dual420")
    private var dual420Renderer: Dual420SurfaceRenderer? = null
    private var auxCodec: MediaCodec? = null
    private var auxDrainThread: Thread? = null
    private val auxDrainRunning = AtomicBoolean(false)

    private var configuredMime: String = MediaFormat.MIMETYPE_VIDEO_AVC
    private var configuredDual420: Boolean = false
    private var configuredWidth: Int = 0
    private var configuredHeight: Int = 0
    private var lastExtradata: ByteArray = ByteArray(0)
    private var lastAuxExtradata: ByteArray = ByteArray(0)
    private var waitingForKeyframe: Boolean = true
    private var lastKeyframeRequestNs: Long = 0L
    private var consecutiveInputTimeouts: Int = 0

    private var renderedFrames = 0L

    fun attachSurface(newSurface: Surface?) {
        val needKeyframe = synchronized(lock) {
            if (surface === newSurface) return
            releaseCodecLocked()
            surface = newSurface
            waitingForKeyframe = true
            lastKeyframeRequestNs = 0L
            consecutiveInputTimeouts = 0
            if (newSurface != null && configuredWidth > 0 && configuredHeight > 0) {
                initPipelineLocked(configuredMime, configuredWidth, configuredHeight, lastExtradata, lastAuxExtradata)
                lastKeyframeRequestNs = System.nanoTime()
                true
            } else {
                false
            }
        }
        if (needKeyframe) {
            onNeedKeyframe()
        }
    }

    /**
     * Update stream codec, chroma mode, and dimensions from `ServerMsg::StreamConfig`.
     * Only resets the `MediaCodec` pipeline when codec, chroma mode, or coded `(width, height)` changes.
     */
    fun onStreamConfig(
        width: Int,
        height: Int,
        extradata: ByteArray,
        mimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC,
        dual420: Boolean = false,
        auxExtradata: ByteArray = ByteArray(0)
    ) {
        synchronized(lock) {
            val changed = (
                mimeType != configuredMime ||
                    dual420 != configuredDual420 ||
                    width != configuredWidth ||
                    height != configuredHeight
                )
            configuredMime = mimeType
            configuredDual420 = dual420
            configuredWidth = width
            configuredHeight = height
            lastExtradata = extradata
            lastAuxExtradata = auxExtradata
            if (!changed && codec != null) {
                dual420Renderer?.updateStreamSize(width, height)
                return
            }
            releaseCodecLocked()
            // Wait for the keyframe that gliff-server emits right after StreamConfig without
            // eagerly requesting a redundant second IDR; decodeFrame will immediately request
            // one if a non-keyframe arrives first (lastKeyframeRequestNs == 0L).
            waitingForKeyframe = true
            lastKeyframeRequestNs = 0L
            consecutiveInputTimeouts = 0
            if (surface != null && width > 0 && height > 0) {
                initPipelineLocked(mimeType, width, height, extradata, auxExtradata)
            }
        }
    }

    /**
     * Reset decoder state (e.g. when switching active tabs on the shared Surface).
     */
    fun resetForTabSwitch(
        width: Int,
        height: Int,
        extradata: ByteArray,
        mimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC,
        dual420: Boolean = false,
        auxExtradata: ByteArray = ByteArray(0)
    ) {
        val needKeyframe = synchronized(lock) {
            releaseCodecLocked()
            configuredMime = mimeType
            configuredDual420 = dual420
            configuredWidth = width
            configuredHeight = height
            lastExtradata = extradata
            lastAuxExtradata = auxExtradata
            waitingForKeyframe = true
            lastKeyframeRequestNs = 0L
            consecutiveInputTimeouts = 0
            if (surface != null && width > 0 && height > 0) {
                initPipelineLocked(mimeType, width, height, extradata, auxExtradata)
                lastKeyframeRequestNs = System.nanoTime()
                true
            } else {
                false
            }
        }
        if (needKeyframe) {
            onNeedKeyframe()
        }
    }

    /**
     * Submit an Annex B access unit (and optional `Dual420` auxiliary chroma access unit) from
     * direct [ByteBuffer]s into `MediaCodec` with zero intermediate heap allocation.
     */
    fun decodeFrame(
        ptsUs: Long,
        keyframe: Boolean,
        data: ByteBuffer,
        auxData: ByteBuffer? = null
    ): Boolean {
        val size = data.remaining()
        if (size <= 0) return false
        var requestKey = false
        var accepted = false

        synchronized(lock) {
            val activeSurface = surface ?: return false
            if (configuredWidth <= 0 || configuredHeight <= 0) return false

            val nowNs = System.nanoTime()
            if (waitingForKeyframe) {
                if (!keyframe) {
                    if (lastKeyframeRequestNs == 0L || nowNs - lastKeyframeRequestNs >= KEYFRAME_RETRY_NS) {
                        lastKeyframeRequestNs = nowNs
                        requestKey = true
                    }
                    return@synchronized
                }
                if (codec == null) {
                    val mainBytes = copyBuffer(data)
                    val auxBytes = if (auxData != null && auxData.remaining() > 0) copyBuffer(auxData) else lastAuxExtradata
                    initPipelineLocked(configuredMime, configuredWidth, configuredHeight, mainBytes, auxBytes)
                }
                waitingForKeyframe = false
                lastKeyframeRequestNs = 0L
            }

            val decoder = codec ?: run {
                val mainBytes = copyBuffer(data)
                val auxBytes = if (auxData != null && auxData.remaining() > 0) copyBuffer(auxData) else lastAuxExtradata
                if (!initPipelineLocked(configuredMime, configuredWidth, configuredHeight, mainBytes, auxBytes)) {
                    return@synchronized
                }
                codec ?: return@synchronized
            }

            if (!activeSurface.isValid) return false

            try {
                // Use one shared monotonic PTS for both main and aux decoders so Dual420SurfaceRenderer
                // can pair matching frames cleanly and decode-latency logging stays accurate.
                val pairPtsUs = System.nanoTime() / 1000L
                val flags = if (keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                val mainAccepted = queueAccessUnit(decoder, data, pairPtsUs, flags)
                if (!mainAccepted) {
                    consecutiveInputTimeouts++
                    Log.w(
                        TAG,
                        "MediaCodec input buffer busy (#$consecutiveInputTimeouts); dropping frame and requesting keyframe recovery"
                    )
                    if (consecutiveInputTimeouts >= MAX_INPUT_TIMEOUTS_BEFORE_RESET) {
                        Log.w(TAG, "MediaCodec wedged after $consecutiveInputTimeouts input timeouts; recreating decoder")
                        releaseCodecLocked()
                        consecutiveInputTimeouts = 0
                    }
                    waitingForKeyframe = true
                    if (lastKeyframeRequestNs == 0L || nowNs - lastKeyframeRequestNs >= KEYFRAME_RETRY_NS) {
                        lastKeyframeRequestNs = nowNs
                        requestKey = true
                    }
                } else {
                    consecutiveInputTimeouts = 0
                    accepted = true
                    val auxDec = auxCodec
                    if (auxDec != null && auxData != null && auxData.remaining() > 0) {
                        if (!queueAccessUnit(auxDec, auxData, pairPtsUs, flags)) {
                            Log.w(TAG, "Aux MediaCodec input busy; requesting keyframe to resync 4:4:4 pair")
                            waitingForKeyframe = true
                            if (lastKeyframeRequestNs == 0L || nowNs - lastKeyframeRequestNs >= KEYFRAME_RETRY_NS) {
                                lastKeyframeRequestNs = nowNs
                                requestKey = true
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "MediaCodec queue error; resetting and requesting keyframe", e)
                releaseCodecLocked()
                consecutiveInputTimeouts = 0
                waitingForKeyframe = true
                lastKeyframeRequestNs = nowNs
                requestKey = true
            }
        }

        if (requestKey) {
            onNeedKeyframe()
        }
        return accepted
    }

    private fun queueAccessUnit(
        decoder: MediaCodec,
        data: ByteBuffer,
        ptsUs: Long,
        flags: Int
    ): Boolean {
        val size = data.remaining()
        if (size <= 0) return true
        val inputIndex = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (inputIndex < 0) return false
        val inputBuf = decoder.getInputBuffer(inputIndex) ?: return false
        inputBuf.clear()
        if (inputBuf.capacity() >= size) {
            data.mark()
            inputBuf.put(data)
            data.reset()
            decoder.queueInputBuffer(inputIndex, 0, size, ptsUs, flags)
            return true
        }
        Log.w(TAG, "Frame ${size}B exceeds input buffer ${inputBuf.capacity()}B")
        decoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
        return false
    }

    private fun copyBuffer(buf: ByteBuffer): ByteArray {
        val dup = buf.duplicate()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }

    fun release() {
        synchronized(lock) {
            releaseCodecLocked()
            surface = null
        }
    }

    private fun extractCsd(mimeType: String, data: ByteArray): Pair<ByteArray?, ByteArray?> =
        when (mimeType) {
            MediaFormat.MIMETYPE_VIDEO_AVC -> extractSpsPps(data)
            MediaFormat.MIMETYPE_VIDEO_HEVC -> (data.takeIf { it.isNotEmpty() }) to null
            else -> null to null // AV1 carries sequence header OBUs inline
        }

    private fun findLowLatencyHardwareDecoder(mimeType: String): String? {
        lowLatencyDecoderCache[mimeType]?.let { cached ->
            return cached.ifEmpty { null }
        }
        val list = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }
            .getOrNull() ?: return null
        var qtiLowLatency: String? = null
        var anyLowLatency: String? = null
        for (info in list) {
            if (info.isEncoder) continue
            if (info.supportedTypes.none { it.equals(mimeType, ignoreCase = true) }) continue
            val name = info.name
            val lower = name.lowercase()
            if (lower.contains("secure")) continue
            if (lower.startsWith("c2.qti.") && lower.contains("low_latency")) {
                qtiLowLatency = name
                break
            }
            if (anyLowLatency == null && info.isHardwareAccelerated && lower.contains("low_latency")) {
                anyLowLatency = name
            }
        }
        val resolved = qtiLowLatency ?: anyLowLatency
        lowLatencyDecoderCache[mimeType] = resolved.orEmpty()
        return resolved
    }

    private fun initPipelineLocked(
        mimeType: String,
        width: Int,
        height: Int,
        mainExtradata: ByteArray,
        auxExtradata: ByteArray
    ): Boolean {
        val displaySurface = surface ?: return false
        if (!displaySurface.isValid) return false

        val (mainCsd0, mainCsd1) = extractCsd(mimeType, mainExtradata)
        if (configuredDual420) {
            val renderer = Dual420SurfaceRenderer(displaySurface, width, height)
            if (renderer.start()) {
                val mainSurf = renderer.mainInputSurface
                val auxSurf = renderer.auxInputSurface
                if (mainSurf != null && auxSurf != null) {
                    val mainDec = createAndStartCodec(mimeType, width, height, mainCsd0, mainCsd1, mainSurf, "main")
                    val (auxCsd0, auxCsd1) = extractCsd(mimeType, auxExtradata)
                    val auxDec = if (mainDec != null) {
                        createAndStartCodec(mimeType, width, height, auxCsd0, auxCsd1, auxSurf, "aux")
                    } else null
                    if (mainDec != null && auxDec != null) {
                        dual420Renderer = renderer
                        codec = mainDec
                        auxCodec = auxDec
                        drainThread = startDrainThread(mainDec, drainRunning, "gliff-mc-out", logMetrics = true)
                        auxDrainThread = startDrainThread(auxDec, auxDrainRunning, "gliff-mc-aux", logMetrics = false)
                        Log.i(TAG, "Dual420 4:4:4 hardware pipeline active ($mimeType ${width}x${height})")
                        return true
                    }
                    runCatching { mainDec?.stop(); mainDec?.release() }
                    runCatching { auxDec?.stop(); auxDec?.release() }
                }
                renderer.release()
            }
            Log.w(TAG, "Dual420 GPU pipeline unavailable; falling back to main 4:2:0 direct surface")
        }

        val directDec = createAndStartCodec(mimeType, width, height, mainCsd0, mainCsd1, displaySurface, "direct")
            ?: return false
        codec = directDec
        drainThread = startDrainThread(directDec, drainRunning, "gliff-mc-out", logMetrics = true)
        return true
    }

    private fun createAndStartCodec(
        mimeType: String,
        width: Int,
        height: Int,
        csd0: ByteArray?,
        csd1: ByteArray?,
        targetSurface: Surface,
        role: String
    ): MediaCodec? {
        if (!targetSurface.isValid) return null

        val preferredLowLatency = findLowLatencyHardwareDecoder(mimeType)
        val configs = listOf(
            "qti-low-latency" to buildFormat(mimeType, width, height, csd0, csd1, lowLatency = true, qtiVendor = true),
            "android-low-latency" to buildFormat(mimeType, width, height, csd0, csd1, lowLatency = true, qtiVendor = false),
            "basic" to buildFormat(mimeType, width, height, csd0, csd1, lowLatency = false, qtiVendor = false)
        )

        val codecFactories: List<Pair<String, () -> MediaCodec>> = buildList {
            if (preferredLowLatency != null) {
                add(preferredLowLatency to { MediaCodec.createByCodecName(preferredLowLatency) })
            }
            add("default($mimeType)" to { MediaCodec.createDecoderByType(mimeType) })
        }

        for ((codecLabel, factory) in codecFactories) {
            for ((profileLabel, format) in configs) {
                var candidate: MediaCodec? = null
                try {
                    candidate = factory()
                    candidate.configure(format, targetSurface, null, 0)
                    candidate.start()
                    Log.i(
                        TAG,
                        "MediaCodec[$role] started ($mimeType ${width}x${height}, codec=$codecLabel, profile=$profileLabel)"
                    )
                    return candidate
                } catch (e: Exception) {
                    Log.w(TAG, "MediaCodec[$role] configure failed ($codecLabel/$profileLabel): ${e.message}")
                    runCatching { candidate?.release() }
                }
            }
        }
        Log.e(TAG, "Failed to initialize MediaCodec[$role] decoder for $mimeType")
        return null
    }

    private fun startDrainThread(
        decoder: MediaCodec,
        runningFlag: AtomicBoolean,
        threadName: String,
        logMetrics: Boolean
    ): Thread {
        runningFlag.set(true)
        val t = Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                val info = MediaCodec.BufferInfo()
                val nextInfo = MediaCodec.BufferInfo()
                while (runningFlag.get()) {
                    try {
                        val outIndex = decoder.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
                        when {
                            outIndex >= 0 -> {
                                // Drain any already-completed newer frames so a throttled Surface
                                // (e.g. PICO OS setFpsDivisor=9 when unfocused) never backs up
                                // MediaCodec's buffer pool and stalls dequeueInputBuffer().
                                var latestIdx = outIndex
                                var latestSize = info.size
                                var latestPtsUs = info.presentationTimeUs
                                while (runningFlag.get()) {
                                    val nextIdx = decoder.dequeueOutputBuffer(nextInfo, 0)
                                    if (nextIdx >= 0) {
                                        decoder.releaseOutputBuffer(latestIdx, false)
                                        latestIdx = nextIdx
                                        latestSize = nextInfo.size
                                        latestPtsUs = nextInfo.presentationTimeUs
                                    } else {
                                        if (nextIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                            Log.i(TAG, "MediaCodec output format changed: ${decoder.outputFormat}")
                                        }
                                        break
                                    }
                                }
                                val render = latestSize > 0
                                decoder.releaseOutputBuffer(latestIdx, render)
                                if (render && logMetrics) {
                                    renderedFrames++
                                    if (renderedFrames == 1L || renderedFrames % 120L == 0L) {
                                        val decodeMs = (System.nanoTime() / 1000L - latestPtsUs) / 1000.0
                                        Log.i(TAG, "Rendered frame #$renderedFrames (decode=%.2f ms)".format(decodeMs))
                                    }
                                }
                            }
                            outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                Log.i(TAG, "MediaCodec output format changed: ${decoder.outputFormat}")
                            }
                            outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                // Normal idle wait
                            }
                        }
                    } catch (e: IllegalStateException) {
                        // Expected during codec stop/release
                        break
                    } catch (e: Exception) {
                        if (runningFlag.get()) {
                            Log.w(TAG, "MediaCodec output drain error ($threadName)", e)
                        }
                        break
                    }
                }
            },
            threadName
        )
        t.priority = Thread.MAX_PRIORITY
        t.isDaemon = true
        t.start()
        return t
    }

    private fun buildFormat(
        mimeType: String,
        width: Int,
        height: Int,
        csd0: ByteArray?,
        csd1: ByteArray?,
        lowLatency: Boolean,
        qtiVendor: Boolean
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(mimeType, width, height)
        format.setInteger(
            MediaFormat.KEY_MAX_INPUT_SIZE,
            (width * height / 2).coerceIn(1024 * 1024, 4 * 1024 * 1024)
        )
        if (lowLatency) {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
        if (qtiVendor) {
            format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
            format.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
        }
        if (csd0 != null && csd0.isNotEmpty()) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
        }
        if (csd1 != null && csd1.isNotEmpty()) {
            format.setByteBuffer("csd-1", ByteBuffer.wrap(csd1))
        }
        return format
    }

    private fun releaseCodecLocked() {
        drainRunning.set(false)
        auxDrainRunning.set(false)
        val c = codec
        codec = null
        val ac = auxCodec
        auxCodec = null
        val t = drainThread
        drainThread = null
        val at = auxDrainThread
        auxDrainThread = null
        if (c != null) {
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        if (ac != null) {
            runCatching { ac.stop() }
            runCatching { ac.release() }
        }
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(200) }
        }
        if (at != null && at !== Thread.currentThread()) {
            runCatching { at.join(200) }
        }
        val r = dual420Renderer
        dual420Renderer = null
        r?.release()
    }

    companion object {
        private const val TAG = "H264SurfaceDecoder"
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val OUTPUT_TIMEOUT_US = 200_000L
        private const val KEYFRAME_RETRY_NS = 500_000_000L
        private const val MAX_INPUT_TIMEOUTS_BEFORE_RESET = 5
        private val lowLatencyDecoderCache = ConcurrentHashMap<String, String>()

        /**
         * Scan an Annex B byte stream and extract the first SPS (NAL type 7) and PPS (NAL type 8),
         * each retaining its 4-byte `00 00 00 01` start code as Android `MediaCodec` expects.
         */
        fun extractSpsPps(data: ByteArray): Pair<ByteArray?, ByteArray?> {
            if (data.size < 5) return null to null
            val starts = ArrayList<Pair<Int, Int>>()
            var i = 0
            while (i + 3 < data.size) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                    if (data[i + 2].toInt() == 1) {
                        starts.add(i to i + 3)
                        i += 3
                        continue
                    } else if (i + 4 < data.size &&
                        data[i + 2].toInt() == 0 &&
                        data[i + 3].toInt() == 1
                    ) {
                        starts.add(i to i + 4)
                        i += 4
                        continue
                    }
                }
                i++
            }
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            for (idx in starts.indices) {
                val (startOff, nalOff) = starts[idx]
                if (nalOff >= data.size) continue
                val endOff = if (idx + 1 < starts.size) starts[idx + 1].first else data.size
                val nalType = data[nalOff].toInt() and 0x1F
                if (nalType == 7 && sps == null) {
                    sps = data.copyOfRange(startOff, endOff)
                } else if (nalType == 8 && pps == null) {
                    pps = data.copyOfRange(startOff, endOff)
                }
                if (sps != null && pps != null) break
            }
            return sps to pps
        }
    }
}
