package com.gliff.space.core

import java.nio.ByteBuffer

/**
 * Callbacks invoked by the Rust `gliff_space_core` JNI dispatcher threads.
 */
interface SessionCallback {
    fun onConnecting()
    fun onHostKeyFingerprint(fingerprint: String)
    fun onConnected(outputName: String, headless: Boolean, serverPipeline: String)
    fun onStreamConfig(
        codecMime: String,
        width: Int,
        height: Int,
        viewWidth: Int,
        viewHeight: Int,
        scaleMilli: Int,
        fpsCap: Int,
        extradata: ByteArray
    )
    fun onVideoFrame(frameId: Long, ptsUs: Long, keyframe: Boolean, data: ByteBuffer): Boolean
    fun onCursorShape(
        id: Int,
        width: Int,
        height: Int,
        hotX: Int,
        hotY: Int,
        bgra: ByteArray
    )
    fun onCursorPos(x: Double, y: Double, shapeId: Int, visible: Boolean)
    fun onClipboardText(text: String)
    fun onAudioPcm(pcm: ByteBuffer, length: Int)
    fun onStats(fps: Float, mbit: Float)
    fun onError(code: Int, message: String, fatal: Boolean)
    fun onClosed()
}

/**
 * JNI bridge to `libgliff_space_core.so`.
 */
object NativeBridge {
    init {
        System.loadLibrary("gliff_space_core")
    }

    external fun nativeStartTcpSession(
        addr: String,
        initWidth: Int,
        initHeight: Int,
        initScale: Float,
        maxWidth: Int,
        maxHeight: Int,
        callback: SessionCallback
    ): Long

    external fun nativeStartSshSession(
        host: String,
        port: Int,
        username: String,
        privateKeyPem: String,
        passphrase: String,
        password: String,
        remoteCommand: String,
        expectedFingerprint: String,
        initWidth: Int,
        initHeight: Int,
        initScale: Float,
        maxWidth: Int,
        maxHeight: Int,
        monitorSide: String,
        anchorOutput: String,
        callback: SessionCallback
    ): Long

    external fun nativeSendResize(handle: Long, width: Int, height: Int, scale: Float)
    external fun nativeSendKey(handle: Long, keycode: Int, pressed: Boolean)
    external fun nativeSendLocks(handle: Long, caps: Boolean, num: Boolean)
    external fun nativeSendPointerMotion(handle: Long, x: Double, y: Double)
    external fun nativeSendPointerButton(handle: Long, button: Int, pressed: Boolean)
    external fun nativeSendPointerAxis(
        handle: Long,
        axis: Int,
        value: Double,
        hasDiscrete: Boolean,
        discrete: Int,
        stop: Boolean
    )
    external fun nativeSendRequestKeyframe(handle: Long)
    external fun nativeSendClipboardText(handle: Long, text: String)
    external fun nativeSetVideoActive(handle: Long, active: Boolean)
    external fun nativeSetAudioEnabled(handle: Long, enabled: Boolean)
    external fun nativeDisconnect(handle: Long)
    external fun nativeDestroy(handle: Long)
}
