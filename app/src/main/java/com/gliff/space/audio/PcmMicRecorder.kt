package com.gliff.space.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency 48 kHz mono 16-bit PCM headset microphone recorder for streaming PICO Space Pro's
 * microphone into a remote Omarchy PipeWire virtual source (`PICO-Mic`).
 *
 * Enables Android's hardware Acoustic Echo Canceler and Noise Suppressor when available so
 * headset speaker playback does not feed back into remote voice calls or dictation.
 */
class PcmMicRecorder(
    private val onPcmChunk: (ByteArray, Int) -> Unit
) {
    private val lock = Any()
    private val running = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var captureThread: Thread? = null

    val isRecording: Boolean
        get() = running.get()

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        synchronized(lock) {
            if (running.get()) return true
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                Log.w(TAG, "AudioRecord unsupported (minBuf=$minBuf)")
                return false
            }
            val bufBytes = maxOf(minBuf * 2, CHUNK_BYTES * 4)
            val rec = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
            }.getOrNull()

            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "Failed to initialize AudioRecord")
                runCatching { rec?.release() }
                return false
            }

            val sessionId = rec.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = runCatching {
                    AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = runCatching {
                    NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                }.getOrNull()
            }

            try {
                rec.startRecording()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord.startRecording failed", e)
                releaseEffectsLocked()
                runCatching { rec.release() }
                return false
            }

            recorder = rec
            running.set(true)
            val t = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                    val chunk = ByteArray(CHUNK_BYTES)
                    while (running.get()) {
                        val read = try {
                            rec.read(chunk, 0, chunk.size)
                        } catch (_: IllegalStateException) {
                            break
                        }
                        if (read > 0) {
                            onPcmChunk(chunk, read)
                        } else if (read < 0) {
                            Log.w(TAG, "AudioRecord read error: $read")
                            break
                        }
                    }
                },
                "gliff-mic-in"
            )
            t.isDaemon = true
            captureThread = t
            t.start()
            Log.i(TAG, "Headset microphone capture started (48kHz mono s16le)")
            return true
        }
    }

    fun stop() {
        val threadToJoin: Thread?
        synchronized(lock) {
            running.set(false)
            val rec = recorder
            recorder = null
            threadToJoin = captureThread
            captureThread = null
            if (rec != null) {
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
            releaseEffectsLocked()
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            runCatching { threadToJoin.join(300) }
        }
    }

    private fun releaseEffectsLocked() {
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
    }

    companion object {
        private const val TAG = "PcmMicRecorder"
        private const val SAMPLE_RATE = 48_000
        // 20 ms at 48 kHz mono 16-bit = 960 samples = 1920 bytes
        private const val CHUNK_BYTES = 1920
    }
}
