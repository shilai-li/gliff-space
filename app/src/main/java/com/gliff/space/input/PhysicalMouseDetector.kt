package com.gliff.space.input

import android.content.Context
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.InputDevice

/**
 * Tracks whether a physical (non-virtual) mouse or touchpad is currently paired/connected to
 * the PICO Space Pro so the bottom bar's **Lock Mouse** (`requestPointerCapture`) button can
 * auto-hide cleanly when using only hand pinch or spatial controllers.
 */
class PhysicalMouseDetector(
    context: Context,
    private val onAvailabilityChanged: (Boolean) -> Unit
) {
    private val inputManager = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var started = false

    @Volatile
    var hasPhysicalMouse: Boolean = false
        private set

    private val listener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refresh()
        override fun onInputDeviceRemoved(deviceId: Int) = refresh()
        override fun onInputDeviceChanged(deviceId: Int) = refresh()
    }

    fun start() {
        if (started) return
        started = true
        refresh()
        inputManager?.registerInputDeviceListener(listener, mainHandler)
    }

    fun stop() {
        if (!started) return
        started = false
        inputManager?.unregisterInputDeviceListener(listener)
    }

    fun refresh() {
        val detected = scanForPhysicalMouse()
        if (detected != hasPhysicalMouse) {
            hasPhysicalMouse = detected
            onAvailabilityChanged(detected)
        }
    }

    private fun scanForPhysicalMouse(): Boolean {
        val mgr = inputManager ?: return false
        for (id in mgr.inputDeviceIds) {
            val dev = mgr.getInputDevice(id) ?: continue
            if (isPhysicalMouseDevice(dev.sources, dev.isVirtual, dev.name)) {
                return true
            }
        }
        return false
    }

    companion object {
        /**
         * Pure classifier shared with unit tests: requires `SOURCE_MOUSE` or `SOURCE_MOUSE_RELATIVE`
         * on a non-virtual device, excluding known synthetic/controller pseudo-mouse nodes.
         */
        fun isPhysicalMouseDevice(sources: Int, isVirtual: Boolean, name: String?): Boolean {
            if (isVirtual) return false
            val hasMouseSource =
                (sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
                    (sources and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE
            if (!hasMouseSource) return false
            val lower = name.orEmpty().lowercase()
            if (lower.contains("uinput") || lower.contains("virtual") || lower.contains("pico controller")) {
                return false
            }
            return true
        }
    }
}
