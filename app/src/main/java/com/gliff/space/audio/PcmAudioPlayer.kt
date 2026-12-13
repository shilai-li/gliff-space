package com.gliff.space.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency 48 kHz 16-bit little-endian stereo PCM player backed by Android `AudioTrack`.
 *
 * Uses a bounded non-blocking queue and a dedicated `gliff-audio-out` writer thread so
 * `AudioTrack.write` never stalls the Rust JNI video/FrameAck callback thread, and drops
 * stale chunks if network jitter piles up > ~120 ms of audio.
 */
class PcmAudioPlayer {
    private val lock = Any()
    private val queue = ArrayBlockingQueue<ByteArray>(MAX_QUEUED_CHUNKS)
    private val running = AtomicBoolean(false)
    private var track: AudioTrack? = null
    private var writerThread: Thread? = null

    fun enqueue(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        ensureStarted()
        if (!queue.offer(pcm)) {
            // Drop oldest queued chunk to keep A/V latency tight
            queue.poll()
            queue.offer(pcm)
        }
    }

    fun stopAndClear() {
        queue.clear()
        synchronized(lock) {
            stopLocked()
        }
    }

    fun release() {
        stopAndClear()
    }

    private fun ensureStarted() {
        if (running.get()) return
        synchronized(lock) {
            if (running.get()) return
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                Log.w(TAG, "AudioTrack.getMinBufferSize failed: $minBuf")
                return
            }
            val bufferBytes = maxOf(minBuf, CHUNK_20MS_BYTES * 4)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE_HZ)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()

            val created = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
            }.onFailure { err ->
                Log.w(TAG, "Failed to create low-latency AudioTrack: ${err.message}")
            }.getOrNull() ?: return

            if (created.state != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "AudioTrack failed to initialize (state=${created.state})")
                runCatching { created.release() }
                return
            }

            created.play()
            track = created
            running.set(true)

            val t = Thread(
                {
                    while (running.get()) {
                        val chunk = try {
                            queue.poll(50, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            break
                        } ?: continue
                        if (!running.get()) break
                        val written = try {
                            created.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                        } catch (e: IllegalStateException) {
                            Log.w(TAG, "AudioTrack write stopped: ${e.message}")
                            break
                        }
                        if (written < 0) {
                            Log.w(TAG, "AudioTrack write error: $written")
                            break
                        }
                    }
                },
                "gliff-audio-out"
            )
            t.priority = Thread.MAX_PRIORITY
            t.isDaemon = true
            t.start()
            writerThread = t
            Log.i(TAG, "AudioTrack started (${SAMPLE_RATE_HZ}Hz stereo s16le, buf=${bufferBytes}B)")
        }
    }

    private fun stopLocked() {
        running.set(false)
        val t = writerThread
        writerThread = null
        val tr = track
        track = null
        if (tr != null) {
            runCatching { tr.pause() }
            runCatching { tr.flush() }
            runCatching { tr.stop() }
            runCatching { tr.release() }
        }
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            runCatching { t.join(200) }
        }
    }

    companion object {
        private const val TAG = "PcmAudioPlayer"
        const val SAMPLE_RATE_HZ = 48_000
        private const val CHUNK_20MS_BYTES = 3840
        private const val MAX_QUEUED_CHUNKS = 6
    }
}
