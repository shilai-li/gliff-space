package com.gliff.space.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Accessibility service that intercepts physical keyboard shortcuts (`Super+Space`, `Super+Enter`,
 * `Super+B`, `Alt+Tab`, etc.) upstream of `PhoneWindowManager` while `gliff-space` is actively
 * focused and streaming a remote Hyprland desktop.
 *
 * When `gliff-space` is not focused, not connected, or paused via `Shift+Esc`, all key events pass
 * straight through untouched (`return false`).
 */
class GliffKeyCaptureService : AccessibilityService() {

    companion object {
        private const val TAG = "GliffKeyService"
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo?.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
        GliffKeyCaptureBridge.setServiceConnected(true)
        Log.i(TAG, "GliffKeyCaptureService connected (FLAG_REQUEST_FILTER_KEY_EVENTS active)")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        return GliffKeyCaptureBridge.onAccessibilityKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Key filtering only; no UI inspection performed.
    }

    override fun onInterrupt() {
        // Nothing to interrupt.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        GliffKeyCaptureBridge.setServiceConnected(false)
        Log.i(TAG, "GliffKeyCaptureService unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        GliffKeyCaptureBridge.setServiceConnected(false)
        super.onDestroy()
    }
}
