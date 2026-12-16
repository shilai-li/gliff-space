package com.gliff.space.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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

    private var configuredWidth: Int = 0
    private var configuredHeight: Int = 0
    private var waitingForKeyframe: Boolean = true
    private var keyframeRequested: Boolean = false

    // Monotonic enqueue timestamp (us) for measuring real MediaCodec decode latency
    private val lastQueuedNs = AtomicLong(0L)
    private var renderedFrames = 0L

    fun attachSurface(newSurface: Surface?) {
        val needKeyframe = synchronized(lock) {
            if (surface === newSurface) return
            releaseCodecLocked()
            surface = newSurface
            waitingForKeyframe = true
            keyframeRequested = false
            if (newSurface != null && configuredWidth > 0 && configuredHeight > 0) {
                initCodecLocked(configuredWidth, configuredHeight, null, null)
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
     * Update stream dimensions from `ServerMsg::StreamConfig`.
     * Only resets the `MediaCodec` instance when coded `(width, height)` actually changes.
     */
    fun onStreamConfig(width: Int, height: Int, extradata: ByteArray) {
        val needKeyframe = synchronized(lock) {
            val sizeChanged = (width != configuredWidth || height != configuredHeight)
            configuredWidth = width
            configuredHeight = height
            if (!sizeChanged && codec != null) {
                return
            }
            releaseCodecLocked()
            waitingForKeyframe = true
            keyframeRequested = false
            if (surface != null && width > 0 && height > 0) {
                val (sps, pps) = extractSpsPps(extradata)
                initCodecLocked(width, height, sps, pps)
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
     * Reset decoder state (e.g. when switching active tabs on the shared Surface).
     */
    fun resetForTabSwitch(width: Int, height: Int, extradata: ByteArray) {
        val needKeyframe = synchronized(lock) {
            releaseCodecLocked()
            configuredWidth = width
            configuredHeight = height
            waitingForKeyframe = true
            keyframeRequested = false
            if (surface != null && width > 0 && height > 0) {
                val (sps, pps) = extractSpsPps(extradata)
                initCodecLocked(width, height, sps, pps)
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
     * Submit an Annex B H.264 access unit from a direct [ByteBuffer] into `MediaCodec` with zero
     * intermediate heap allocation. Output rendering happens immediately on `gliff-mc-out`.
     *
     * @return `true` if the frame was accepted into `MediaCodec`, `false` if dropped (in which
     * case keyframe recovery is triggered and the caller should skip sending `FrameAck`).
     */
    fun decodeFrame(ptsUs: Long, keyframe: Boolean, data: ByteBuffer): Boolean {
        val size = data.remaining()
        if (size <= 0) return false
        var requestKey = false
        var accepted = false

        synchronized(lock) {
            val activeSurface = surface ?: return false
            if (configuredWidth <= 0 || configuredHeight <= 0) return false

            if (waitingForKeyframe) {
                if (!keyframe) {
                    if (!keyframeRequested) {
                        keyframeRequested = true
                        requestKey = true
                    }
                    return@synchronized
                }
                if (codec == null) {
                    val (sps, pps) = extractSpsPps(copyBuffer(data))
                    initCodecLocked(configuredWidth, configuredHeight, sps, pps)
                }
                waitingForKeyframe = false
                keyframeRequested = false
            }

            val decoder = codec ?: run {
                val (sps, pps) = extractSpsPps(copyBuffer(data))
                if (!initCodecLocked(configuredWidth, configuredHeight, sps, pps)) return@synchronized
                codec ?: return@synchronized
            }

            if (!activeSurface.isValid) return false

            try {
                val inputIndex = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val inputBuf = decoder.getInputBuffer(inputIndex)
                    if (inputBuf != null) {
                        inputBuf.clear()
                        if (inputBuf.capacity() >= size) {
                            data.mark()
                            inputBuf.put(data)
                            data.reset()
                            val nowNs = System.nanoTime()
                            lastQueuedNs.set(nowNs)
                            val flags = if (keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            // Encode monotonic enqueue time in PTS so output thread can measure real decode ms
                            decoder.queueInputBuffer(inputIndex, 0, size, nowNs / 1000L, flags)
                            accepted = true
                        } else {
                            Log.w(TAG, "Frame ${size}B exceeds input buffer ${inputBuf.capacity()}B")
                            decoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                            waitingForKeyframe = true
                            keyframeRequested = true
                            requestKey = true
                        }
                    }
                } else {
                    Log.w(TAG, "MediaCodec input buffer busy; dropping frame and requesting keyframe recovery")
                    waitingForKeyframe = true
                    if (!keyframeRequested) {
                        keyframeRequested = true
                        requestKey = true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "MediaCodec queue error; resetting and requesting keyframe", e)
                releaseCodecLocked()
                waitingForKeyframe = true
                keyframeRequested = true
                requestKey = true
            }
        }

        if (requestKey) {
            onNeedKeyframe()
        }
        return accepted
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

    private fun initCodecLocked(
        width: Int,
        height: Int,
        sps: ByteArray?,
        pps: ByteArray?
    ): Boolean {
        val activeSurface = surface ?: return false
        if (!activeSurface.isValid) return false

        val configs = listOf(
            "qti-low-latency" to buildFormat(width, height, sps, pps, lowLatency = true, qtiVendor = true),
            "android-low-latency" to buildFormat(width, height, sps, pps, lowLatency = true, qtiVendor = false),
            "basic" to buildFormat(width, height, sps, pps, lowLatency = false, qtiVendor = false)
        )

        for ((label, format) in configs) {
            var candidate: MediaCodec? = null
            try {
                candidate = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                candidate.configure(format, activeSurface, null, 0)
                candidate.start()
                codec = candidate
                startDrainThreadLocked(candidate)
                Log.i(TAG, "MediaCodec H.264 decoder started (${width}x${height}, profile=$label)")
                return true
            } catch (e: Exception) {
                Log.w(TAG, "MediaCodec configure failed for profile=$label: ${e.message}")
                runCatching { candidate?.release() }
            }
        }
        Log.e(TAG, "Failed to initialize MediaCodec H.264 decoder")
        return false
    }

    private fun startDrainThreadLocked(decoder: MediaCodec) {
        drainRunning.set(true)
        val t = Thread(
            {
                val info = MediaCodec.BufferInfo()
                while (drainRunning.get()) {
                    try {
                        val outIndex = decoder.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
                        when {
                            outIndex >= 0 -> {
                                val render = info.size > 0
                                decoder.releaseOutputBuffer(outIndex, render)
                                if (render) {
                                    renderedFrames++
                                    if (renderedFrames == 1L || renderedFrames % 120L == 0L) {
                                        val decodeMs = (System.nanoTime() / 1000L - info.presentationTimeUs) / 1000.0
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
                        if (drainRunning.get()) {
                            Log.w(TAG, "MediaCodec output drain error", e)
                        }
                        break
                    }
                }
            },
            "gliff-mc-out"
        )
        t.priority = Thread.MAX_PRIORITY
        t.isDaemon = true
        t.start()
        drainThread = t
    }

    private fun buildFormat(
        width: Int,
        height: Int,
        sps: ByteArray?,
        pps: ByteArray?,
        lowLatency: Boolean,
        qtiVendor: Boolean
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_MAX_INPUT_SIZE,
            (width * height).coerceAtLeast(1024 * 1024)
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
        if (sps != null && sps.isNotEmpty()) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
        }
        if (pps != null && pps.isNotEmpty()) {
            format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        }
        return format
    }

    private fun releaseCodecLocked() {
        drainRunning.set(false)
        val c = codec
        codec = null
        val t = drainThread
        drainThread = null
        if (c != null) {
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(200) }
        }
    }

    companion object {
        private const val TAG = "H264SurfaceDecoder"
        private const val INPUT_TIMEOUT_US = 16_000L
        private const val OUTPUT_TIMEOUT_US = 10_000L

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
