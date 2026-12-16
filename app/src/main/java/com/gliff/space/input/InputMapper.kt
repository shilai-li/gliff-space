package com.gliff.space.input

import android.view.MotionEvent
import kotlin.math.sign

/**
 * Pure sink interface so `InputMapper` can be unit-tested on JVM without Android JNI.
 */
interface InputSink {
    fun sendKey(evdevCode: Int, pressed: Boolean)
    fun sendLocks(caps: Boolean, num: Boolean)
    fun sendPointerMotion(x: Double, y: Double)
    fun sendPointerButton(evdevButton: Int, pressed: Boolean)
    fun sendPointerAxis(axis: Int, value: Double, discrete: Int?, stop: Boolean)
    fun onReleaseHotkey()
}

/**
 * Translates keyboard, absolute pointer, captured relative pointer, mouse button, and scroll
 * events into `gliff-proto` evdev / Wayland logical coordinates.
 */
class InputMapper(private val sink: InputSink) {
    companion object {
        const val BTN_LEFT = 0x110
        const val BTN_RIGHT = 0x111
        const val BTN_MIDDLE = 0x112
        const val BTN_SIDE = 0x113
        const val BTN_EXTRA = 0x114

        const val AXIS_VERTICAL = 0
        const val AXIS_HORIZONTAL = 1

        private val BUTTON_BITS = listOf(
            MotionEvent.BUTTON_PRIMARY to BTN_LEFT,
            MotionEvent.BUTTON_SECONDARY to BTN_RIGHT,
            MotionEvent.BUTTON_TERTIARY to BTN_MIDDLE,
            MotionEvent.BUTTON_BACK to BTN_SIDE,
            MotionEvent.BUTTON_FORWARD to BTN_EXTRA
        )
    }

    private val pressedKeys = LinkedHashSet<Int>()
    private var lastButtonMask: Int = 0

    // Remote logical desktop extent (streamWidth / scale, streamHeight / scale)
    var logicalWidth: Double = 1920.0
        private set
    var logicalHeight: Double = 1080.0
        private set

    // Fitted video viewport rect in local SurfaceView pixels
    private var viewLeft: Float = 0f
    private var viewTop: Float = 0f
    private var viewWidth: Float = 1920f
    private var viewHeight: Float = 1080f

    // Virtual cursor position in remote logical coordinates (used for captured relative mouse)
    var cursorX: Double = 960.0
        private set
    var cursorY: Double = 540.0
        private set
    private var hasSentPointer: Boolean = false

    fun updateRemoteGeometry(logicalWidth: Double, logicalHeight: Double) {
        val w = logicalWidth.coerceAtLeast(1.0)
        val h = logicalHeight.coerceAtLeast(1.0)
        this.logicalWidth = w
        this.logicalHeight = h
        cursorX = cursorX.coerceIn(0.0, (w - 1.0).coerceAtLeast(0.0))
        cursorY = cursorY.coerceIn(0.0, (h - 1.0).coerceAtLeast(0.0))
        hasSentPointer = false
    }

    fun updateVideoRect(left: Float, top: Float, width: Float, height: Float) {
        viewLeft = left
        viewTop = top
        viewWidth = width.coerceAtLeast(1f)
        viewHeight = height.coerceAtLeast(1f)
    }

    /**
     * Handle a keyboard press/release.
     * - Detects `Shift + Esc` to release pointer/keyboard capture.
     * - Suppresses Android key auto-repeats (`repeatCount > 0`) because Hyprland repeats keys.
     * - Returns `true` if the event was consumed.
     */
    fun onKeyEvent(
        androidKeyCode: Int,
        scanCode: Int,
        pressed: Boolean,
        repeatCount: Int,
        shiftPressed: Boolean
    ): Boolean {
        val evdev = EvdevKeyMap.toEvdev(androidKeyCode, scanCode) ?: return false

        // Release hotkey: Shift + Esc
        if (pressed && evdev == EvdevKeyMap.KEY_ESC && (shiftPressed || isShiftHeld())) {
            releaseAllHeldKeys()
            sink.onReleaseHotkey()
            return true
        }

        if (pressed) {
            if (repeatCount > 0 || !pressedKeys.add(evdev)) {
                return true
            }
            sink.sendKey(evdev, true)
        } else {
            if (!pressedKeys.remove(evdev)) {
                return true
            }
            sink.sendKey(evdev, false)
        }
        return true
    }

    fun releaseAllHeldKeys() {
        if (pressedKeys.isEmpty()) return
        val copy = pressedKeys.toList()
        pressedKeys.clear()
        for (code in copy) {
            sink.sendKey(code, false)
        }
    }

    fun releaseAllButtons() {
        syncButtonMask(0)
    }

    fun syncLocks(caps: Boolean, num: Boolean) {
        sink.sendLocks(caps, num)
    }

    /**
     * Map an absolute pointer coordinate (hover / touch / PICO ray) in view pixels to remote
     * logical space and send `PointerMotion`.
     */
    fun onAbsolutePointer(viewX: Float, viewY: Float): Pair<Double, Double> {
        val nx = ((viewX - viewLeft) / viewWidth).toDouble().coerceIn(0.0, 1.0)
        val ny = ((viewY - viewTop) / viewHeight).toDouble().coerceIn(0.0, 1.0)
        val rx = nx * (logicalWidth - 1.0).coerceAtLeast(0.0)
        val ry = ny * (logicalHeight - 1.0).coerceAtLeast(0.0)
        if (hasSentPointer && rx == cursorX && ry == cursorY) {
            return rx to ry
        }
        cursorX = rx
        cursorY = ry
        hasSentPointer = true
        sink.sendPointerMotion(rx, ry)
        return rx to ry
    }

    /**
     * Apply a relative mouse delta from `requestPointerCapture()` onto the virtual cursor and
     * send absolute logical `PointerMotion` (the only motion message `gliff-proto` speaks).
     */
    fun onRelativePointer(dx: Float, dy: Float): Pair<Double, Double> {
        if (dx == 0f && dy == 0f) return cursorX to cursorY
        val maxX = (logicalWidth - 1.0).coerceAtLeast(0.0)
        val maxY = (logicalHeight - 1.0).coerceAtLeast(0.0)
        val nx = (cursorX + dx.toDouble()).coerceIn(0.0, maxX)
        val ny = (cursorY + dy.toDouble()).coerceIn(0.0, maxY)
        if (hasSentPointer && nx == cursorX && ny == cursorY) {
            return cursorX to cursorY
        }
        cursorX = nx
        cursorY = ny
        hasSentPointer = true
        sink.sendPointerMotion(cursorX, cursorY)
        return cursorX to cursorY
    }

    /**
     * Diff Android `MotionEvent.buttonState` bitmask and emit individual evdev button presses and
     * releases.
     */
    fun syncButtonMask(buttonMask: Int) {
        val changed = buttonMask xor lastButtonMask
        if (changed == 0) return
        for ((androidBit, evdevBtn) in BUTTON_BITS) {
            if ((changed and androidBit) != 0) {
                val pressed = (buttonMask and androidBit) != 0
                sink.sendPointerButton(evdevBtn, pressed)
            }
        }
        lastButtonMask = buttonMask
    }

    fun onTouchButton(pressed: Boolean) {
        val mask = if (pressed) {
            lastButtonMask or MotionEvent.BUTTON_PRIMARY
        } else {
            lastButtonMask and MotionEvent.BUTTON_PRIMARY.inv()
        }
        syncButtonMask(mask)
    }

    /**
     * Forward mouse wheel / touchpad scroll axes.
     * Android `AXIS_VSCROLL` is positive for scroll UP, whereas Wayland/gliff vertical axis is
     * positive for scroll DOWN, so we invert `vScroll`.
     */
    fun onScroll(hScroll: Float, vScroll: Float) {
        if (vScroll != 0f) {
            val waylandDy = -vScroll.toDouble()
            sink.sendPointerAxis(
                axis = AXIS_VERTICAL,
                value = waylandDy * 15.0,
                discrete = waylandDy.sign.toInt(),
                stop = false
            )
        }
        if (hScroll != 0f) {
            val waylandDx = hScroll.toDouble()
            sink.sendPointerAxis(
                axis = AXIS_HORIZONTAL,
                value = waylandDx * 15.0,
                discrete = waylandDx.sign.toInt(),
                stop = false
            )
        }
    }

    private fun isShiftHeld(): Boolean =
        pressedKeys.contains(EvdevKeyMap.KEY_LEFTSHIFT) ||
            pressedKeys.contains(EvdevKeyMap.KEY_RIGHTSHIFT)
}
