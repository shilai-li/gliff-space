package com.gliff.space.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-overhead 48 kHz 16-bit little-endian stereo PCM player backed by Android `AudioTrack`.
 *
 * Key optimizations for PICO Space Pro (48 kHz, 960-frame / 20 ms normal mixer vs 192-frame / 4 ms
 * FastMixer):
 * - Matches `parec`'s 20 ms (3,840 B) chunk cadence using `PERFORMANCE_MODE_NONE` (normal mixer,
 *   960-frame period) so `WRITE_BLOCKING` wakes at 50 Hz instead of 250 Hz (5x fewer kernel futex
 *   wakeups).
 * - Automatically pauses & flushes `AudioTrack` after [IDLE_PAUSE_MS] without chunks (paired with
 *   Rust-side 300 ms silence hangover) and blocks on `queue.take()` for 0 Hz idle wakeups.
 * - Uses a tight bounded queue ([MAX_QUEUED_CHUNKS] = 3, ~60 ms) with recycled byte arrays and no
 *   `ByteBuffer.duplicate()` allocation per chunk; on overflow (e.g. clock drift), drains excess
 *   down to 1 chunk so A/V latency resets cleanly instead of staying pinned at the ceiling.
 */
class PcmAudioPlayer {
    private class PcmChunk(var data: ByteArray, var length: Int = 0)

    private val lock = Any()
    private val queue = ArrayBlockingQueue<PcmChunk>(MAX_QUEUED_CHUNKS)
    private val pool = ArrayBlockingQueue<PcmChunk>(MAX_QUEUED_CHUNKS + 4)
    private val running = AtomicBoolean(false)
    private var track: AudioTrack? = null
    private var writerThread: Thread? = null

    fun enqueue(pcm: ByteBuffer, length: Int) {
        val len = length.coerceAtMost(pcm.capacity())
        if (len <= 0) return
        ensureStarted()

        val chunk = borrowChunk(len)
        // Copy directly from index 0 of the reusable pinned DirectByteBuffer (no `.duplicate()` alloc).
        pcm.get(0, chunk.data, 0, len)
        chunk.length = len

        if (!queue.offer(chunk)) {
            // Drain excess stale chunks down to 1 so clock drift or bursts reset latency cleanly
            // instead of staying permanently pinned at the queue ceiling.
            while (queue.size > 1) {
                queue.poll()?.let { recycleChunk(it) }
            }
            if (!queue.offer(chunk)) {
                queue.poll()?.let { recycleChunk(it) }
                if (!queue.offer(chunk)) {
                    recycleChunk(chunk)
                }
            }
        }
    }

    fun stopAndClear() {
        while (true) {
            val c = queue.poll() ?: break
            recycleChunk(c)
        }
        synchronized(lock) {
            stopLocked()
        }
    }

    fun release() {
        stopAndClear()
        pool.clear()
    }

    private fun borrowChunk(minSize: Int): PcmChunk {
        val recycled = pool.poll()
        if (recycled != null) {
            if (recycled.data.size < minSize) {
                recycled.data = ByteArray(maxOf(minSize, CHUNK_20MS_BYTES))
            }
            return recycled
        }
        return PcmChunk(ByteArray(maxOf(minSize, CHUNK_20MS_BYTES)))
    }

    private fun recycleChunk(chunk: PcmChunk) {
        chunk.length = 0
        pool.offer(chunk)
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
            val bufferBytes = maxOf(minBuf, CHUNK_20MS_BYTES * 2)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                .setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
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
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                    .build()
            }.onFailure { err ->
                Log.w(TAG, "Failed to create AudioTrack: ${err.message}")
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
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                    var pausedForSilence = false
                    var idlePolls = 0
                    while (running.get()) {
                        val chunk = try {
                            if (pausedForSilence) {
                                queue.take()
                            } else {
                                queue.poll(IDLE_POLL_MS, TimeUnit.MILLISECONDS)
                            }
                        } catch (_: InterruptedException) {
                            break
                        }
                        if (chunk == null) {
                            idlePolls++
                            if (!pausedForSilence && idlePolls * IDLE_POLL_MS >= IDLE_PAUSE_MS) {
                                runCatching {
                                    created.pause()
                                    created.flush()
                                }
                                pausedForSilence = true
                            }
                            continue
                        }
                        idlePolls = 0
                        if (!running.get()) {
                            recycleChunk(chunk)
                            break
                        }
                        if (pausedForSilence) {
                            runCatching { created.play() }
                            pausedForSilence = false
                        }
                        val written = try {
                            created.write(chunk.data, 0, chunk.length, AudioTrack.WRITE_BLOCKING)
                        } catch (e: IllegalStateException) {
                            Log.w(TAG, "AudioTrack write stopped: ${e.message}")
                            recycleChunk(chunk)
                            break
                        }
                        recycleChunk(chunk)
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
        private const val MAX_QUEUED_CHUNKS = 3
        private const val IDLE_POLL_MS = 50L
        private const val IDLE_PAUSE_MS = 250L
    }
}
