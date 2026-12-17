package com.gliff.space.input

import android.util.Log
import android.view.KeyCharacterMap
import android.view.KeyEvent

/**
 * In-process bridge between the active focused `MainActivity` and `GliffKeyCaptureService`
 * (`AccessibilityService`).
 *
 * Why this exists: Android's `PhoneWindowManager.interceptKeyBeforeDispatching()` intercepts
 * hardware keyboard shortcuts like `Super+Space` (keyboard layout switch), `Super+Enter` (Home),
 * `Super+B` (Browser), `Super+Tab`, and `Alt+Tab` before an Activity ever sees them.
 * Android's `AccessibilityInputFilter` runs upstream of `InputDispatcher` / `PhoneWindowManager`,
 * so intercepting keyboard events here when `gliff-space` is actively focused and streaming lets
 * all Hyprland shortcuts pass straight through without triggering PICO OS actions.
 */
object GliffKeyCaptureBridge {

    private const val TAG = "GliffKey"

    interface Target {
        fun onCapturedKeyEvent(
            androidKeyCode: Int,
            scanCode: Int,
            pressed: Boolean,
            repeatCount: Int,
            shiftPressed: Boolean,
            capsLockOn: Boolean,
            numLockOn: Boolean
        ): Boolean
    }

    interface ServiceStateListener {
        fun onServiceConnectionChanged(connected: Boolean)
    }

    private val SYSTEM_RESERVED_KEYCODES = setOf(
        KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_SLEEP,
        KeyEvent.KEYCODE_WAKEUP,
        KeyEvent.KEYCODE_SOFT_SLEEP,
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_BRIGHTNESS_DOWN,
        KeyEvent.KEYCODE_BRIGHTNESS_UP,
        KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_APP_SWITCH,
        KeyEvent.KEYCODE_HEADSETHOOK
    )

    @Volatile
    var isServiceConnected: Boolean = false
        private set

    private var activeTarget: Target? = null
    private var serviceStateListener: ServiceStateListener? = null
    private val interceptedDownEvdev = HashSet<Int>()

    @Synchronized
    fun setServiceConnected(connected: Boolean) {
        isServiceConnected = connected
        if (!connected) {
            interceptedDownEvdev.clear()
        }
        serviceStateListener?.onServiceConnectionChanged(connected)
    }

    @Synchronized
    fun setServiceStateListener(listener: ServiceStateListener?) {
        serviceStateListener = listener
    }

    @Synchronized
    fun setActiveTarget(target: Target?) {
        activeTarget = target
    }

    /**
     * Pure helper so JVM unit tests can exercise key filtering without Android `KeyEvent` mocking.
     */
    fun shouldInterceptKeyCode(androidKeyCode: Int, scanCode: Int): Boolean {
        if (androidKeyCode in SYSTEM_RESERVED_KEYCODES) return false
        if (androidKeyCode in KeyEvent.KEYCODE_BUTTON_A..KeyEvent.KEYCODE_BUTTON_MODE) return false
        // Only treat Android BACK as remote Escape if it carries physical evdev scanCode 1 (KEY_ESC).
        if (androidKeyCode == KeyEvent.KEYCODE_BACK && scanCode != EvdevKeyMap.KEY_ESC) {
            return false
        }
        return EvdevKeyMap.toEvdev(androidKeyCode, scanCode) != null
    }

    /**
     * Pure dispatch path used by both `GliffKeyCaptureService.onKeyEvent` and JVM unit tests.
     * Returns `true` when the event was consumed and must not continue to `PhoneWindowManager`.
     */
    @Synchronized
    fun handleKeyEvent(
        androidKeyCode: Int,
        scanCode: Int,
        pressed: Boolean,
        repeatCount: Int,
        shiftPressed: Boolean,
        capsLockOn: Boolean,
        numLockOn: Boolean
    ): Boolean {
        if (!shouldInterceptKeyCode(androidKeyCode, scanCode)) return false
        val evdev = EvdevKeyMap.toEvdev(androidKeyCode, scanCode) ?: return false

        val target = activeTarget
        if (target == null) {
            // If we intercepted the DOWN before losing focus/pausing, swallow the matching UP so
            // Android doesn't see an unmatched key release (which can trigger standalone Meta).
            return !pressed && interceptedDownEvdev.remove(evdev)
        }

        if (pressed) {
            val consumed = target.onCapturedKeyEvent(
                androidKeyCode = androidKeyCode,
                scanCode = scanCode,
                pressed = true,
                repeatCount = repeatCount,
                shiftPressed = shiftPressed,
                capsLockOn = capsLockOn,
                numLockOn = numLockOn
            )
            if (consumed) {
                interceptedDownEvdev.add(evdev)
            }
            return consumed
        } else {
            val wasIntercepted = interceptedDownEvdev.remove(evdev)
            val consumed = target.onCapturedKeyEvent(
                androidKeyCode = androidKeyCode,
                scanCode = scanCode,
                pressed = false,
                repeatCount = repeatCount,
                shiftPressed = shiftPressed,
                capsLockOn = capsLockOn,
                numLockOn = numLockOn
            )
            return consumed || wasIntercepted
        }
    }

    fun onAccessibilityKeyEvent(event: KeyEvent): Boolean {
        // Leave synthetic virtual-keyboard events to the Activity's InputConnection / virtual path.
        if (event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD) return false
        val pressed = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false
        }
        val consumed = handleKeyEvent(
            androidKeyCode = event.keyCode,
            scanCode = event.scanCode,
            pressed = pressed,
            repeatCount = event.repeatCount,
            shiftPressed = event.isShiftPressed,
            capsLockOn = event.isCapsLockOn,
            numLockOn = event.isNumLockOn
        )
        if (consumed && event.repeatCount == 0 && (
                event.isMetaPressed ||
                    event.keyCode == KeyEvent.KEYCODE_META_LEFT ||
                    event.keyCode == KeyEvent.KEYCODE_META_RIGHT ||
                    event.isAltPressed
                )
        ) {
            Log.i(
                TAG,
                "Captured shortcut key=${KeyEvent.keyCodeToString(event.keyCode)} scan=${event.scanCode} down=$pressed meta=${event.isMetaPressed} alt=${event.isAltPressed}"
            )
        }
        return consumed
    }
}
