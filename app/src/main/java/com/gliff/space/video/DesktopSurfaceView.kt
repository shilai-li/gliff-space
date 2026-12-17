package com.gliff.space.video

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.gliff.space.input.EvdevKeyMap
import com.gliff.space.input.InputMapper

/**
 * Resizable `SurfaceView` hosting the remote Hyprland desktop stream on PICO Space Pro.
 *
 * - Reports debounced surface resizes so `gliff-server --headless` resizes the virtual output to
 *   match the PICO spatial window.
 * - Routes keyboard, absolute pointer/touch/ray, and captured relative mouse (`requestPointerCapture`)
 *   events through `InputMapper`.
 */
class DesktopSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    interface Listener {
        fun onSurfaceReady(surface: Surface, width: Int, height: Int, scale: Float)
        fun onSurfaceResized(width: Int, height: Int, scale: Float)
        fun onSurfaceDestroyed()
        fun onPointerCaptureChanged(captured: Boolean)
        fun onDesktopInteracted() {}
        fun onImeComposingTextChanged(text: String) {}
    }

    var listener: Listener? = null
    var inputMapper: InputMapper? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingResize: Runnable? = null
    private var softKeyboardEnabled: Boolean = false
    private var activeInputConnection: DesktopInputConnection? = null
    private val showImeRunnable = Runnable {
        if (!softKeyboardEnabled) return@Runnable
        if (!hasFocus()) requestFocus()
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.restartInput(this)
        val shown = imm?.showSoftInput(this, 0) == true
        if (!shown) {
            windowInsetsController?.show(WindowInsets.Type.ime())
        }
    }

    private var remoteViewWidth: Int = 0
    private var remoteViewHeight: Int = 0
    private var lastSurfaceWidth: Int = 0
    private var lastSurfaceHeight: Int = 0
    private var lastContainerWidth: Int = 0
    private var lastContainerHeight: Int = 0

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun currentSurfaceSize(): Pair<Int, Int> =
        if (lastContainerWidth >= 64 && lastContainerHeight >= 64) {
            lastContainerWidth to lastContainerHeight
        } else {
            lastSurfaceWidth to lastSurfaceHeight
        }

    fun currentDisplayScale(): Float = 1.0f

    fun updateRemoteViewSize(viewWidth: Int, viewHeight: Int) {
        if (remoteViewWidth == viewWidth && remoteViewHeight == viewHeight) return
        remoteViewWidth = viewWidth
        remoteViewHeight = viewHeight
        requestLayout()
        updateVideoViewportRect()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = MeasureSpec.getSize(widthMeasureSpec)
        val availH = MeasureSpec.getSize(heightMeasureSpec)
        if (availW >= 64 && availH >= 64) {
            val containerChanged = (availW != lastContainerWidth || availH != lastContainerHeight)
            lastContainerWidth = availW
            lastContainerHeight = availH
            if (containerChanged && lastSurfaceWidth > 0) {
                scheduleResize(availW, availH)
            }
        }

        if (remoteViewWidth > 0 && remoteViewHeight > 0 && availW > 0 && availH > 0) {
            val streamAspect = remoteViewWidth.toFloat() / remoteViewHeight.toFloat()
            val availAspect = availW.toFloat() / availH.toFloat()
            val fittedW: Int
            val fittedH: Int
            if (availAspect > streamAspect) {
                fittedH = availH
                fittedW = (availH * streamAspect).toInt().coerceIn(64, availW)
            } else {
                fittedW = availW
                fittedH = (availW / streamAspect).toInt().coerceIn(64, availH)
            }
            setMeasuredDimension(fittedW, fittedH)
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    fun applyRemoteCursor(bitmap: Bitmap?, hotX: Int, hotY: Int) {
        pointerIcon = if (bitmap != null && !hasPointerCapture()) {
            PointerIcon.create(bitmap, hotX.toFloat(), hotY.toFloat())
        } else {
            PointerIcon.getSystemIcon(context, PointerIcon.TYPE_ARROW)
        }
    }

    fun togglePointerCapture() {
        if (hasPointerCapture()) {
            releasePointerCapture()
        } else {
            hideSoftKeyboard()
            requestFocus()
            requestPointerCapture()
        }
    }

    fun showSoftKeyboard() {
        if (hasPointerCapture()) {
            releasePointerCapture()
        }
        softKeyboardEnabled = true
        requestFocus()
        mainHandler.removeCallbacks(showImeRunnable)
        mainHandler.post(showImeRunnable)
    }

    fun hideSoftKeyboard() {
        mainHandler.removeCallbacks(showImeRunnable)
        activeInputConnection?.clearComposing()
        val wasEnabled = softKeyboardEnabled
        softKeyboardEnabled = false
        if (wasEnabled) {
            val imm = context.getSystemService(InputMethodManager::class.java)
            windowToken?.let { imm?.hideSoftInputFromWindow(it, 0) }
            windowInsetsController?.hide(WindowInsets.Type.ime())
            imm?.restartInput(this)
        }
    }

    fun setSoftKeyboardEnabled(enabled: Boolean) {
        if (softKeyboardEnabled == enabled) return
        if (!enabled) {
            mainHandler.removeCallbacks(showImeRunnable)
            activeInputConnection?.clearComposing()
        }
        softKeyboardEnabled = enabled
        context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
    }

    fun flushComposingText() {
        val conn = activeInputConnection ?: return
        if (conn.flushComposing()) {
            context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
        }
    }

    override fun onCheckIsTextEditor(): Boolean = softKeyboardEnabled

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!softKeyboardEnabled) return null
        // Use standard text input (not VISIBLE_PASSWORD / NO_PERSONALIZED_LEARNING) so PicoIME
        // keeps its voice-to-text microphone button and Pinyin/multilingual composition enabled.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_ACTION_DONE
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0
        activeInputConnection?.clearComposing()
        val conn = DesktopInputConnection(this)
        activeInputConnection = conn
        android.util.Log.i(
            "GliffIme",
            "onCreateInputConnection inputType=0x${outAttrs.inputType.toString(16)} imeOptions=0x${outAttrs.imeOptions.toString(16)}"
        )
        return conn
    }

    private class DesktopInputConnection(
        private val target: DesktopSurfaceView
    ) : BaseInputConnection(target, false) {
        private var composing: String = ""

        private fun updateComposing(next: String) {
            if (composing == next) return
            composing = next
            target.notifyComposingChanged(next)
        }

        fun clearComposing() {
            updateComposing("")
        }

        fun flushComposing(): Boolean {
            val pending = composing
            if (pending.isEmpty()) return false
            updateComposing("")
            target.inputMapper?.onCommitText(pending)
            return true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            updateComposing(text?.toString().orEmpty())
            return true
        }

        override fun finishComposingText(): Boolean {
            flushComposing()
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            // Per InputConnection contract, commitText replaces any active composing span.
            updateComposing("")
            if (!text.isNullOrEmpty()) {
                target.inputMapper?.onCommitText(text)
            }
            return true
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            if (n <= 0 || composing.isEmpty()) return ""
            return if (composing.length <= n) composing else composing.substring(composing.length - n)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            var remainingBefore = beforeLength
            if (remainingBefore > 0 && composing.isNotEmpty()) {
                val trim = remainingBefore.coerceAtMost(composing.length)
                updateComposing(composing.dropLast(trim))
                remainingBefore -= trim
            }
            if (remainingBefore > 0 || afterLength > 0) {
                target.inputMapper?.onDeleteSurrounding(remainingBefore, afterLength)
            }
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            when (actionCode) {
                EditorInfo.IME_ACTION_GO,
                EditorInfo.IME_ACTION_SEARCH,
                EditorInfo.IME_ACTION_SEND,
                EditorInfo.IME_ACTION_NEXT,
                EditorInfo.IME_ACTION_DONE -> {
                    flushComposing()
                    target.inputMapper?.tapEvdev(EvdevKeyMap.KEY_ENTER)
                }
                else -> return super.performEditorAction(actionCode)
            }
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (composing.isNotEmpty() && event.action == KeyEvent.ACTION_DOWN) {
                if (event.keyCode == KeyEvent.KEYCODE_DEL) {
                    val end = composing.offsetByCodePoints(composing.length, -1)
                    updateComposing(composing.substring(0, end))
                    return true
                }
                val evdev = EvdevKeyMap.toEvdev(event.keyCode, scanCode = 0)
                if (evdev != null && !EvdevKeyMap.isModifier(evdev)) {
                    flushComposing()
                }
            }
            return target.dispatchImeKeyEvent(event) || super.sendKeyEvent(event)
        }

        override fun closeConnection() {
            clearComposing()
            if (target.activeInputConnection === this) {
                target.activeInputConnection = null
            }
            super.closeConnection()
        }
    }

    private fun notifyComposingChanged(text: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener?.onImeComposingTextChanged(text)
        } else {
            mainHandler.post { listener?.onImeComposingTextChanged(text) }
        }
    }

    internal fun dispatchImeKeyEvent(event: KeyEvent): Boolean {
        val mapper = inputMapper ?: return false
        @Suppress("DEPRECATION")
        if (event.action == KeyEvent.ACTION_MULTIPLE) {
            val chars = event.characters
            if (!chars.isNullOrEmpty()) {
                mapper.onCommitText(chars)
                return true
            }
            return false
        }
        val pressed = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false
        }
        return mapper.onVirtualKeyEvent(event.keyCode, pressed, event.isShiftPressed)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val frame = holder.surfaceFrame
        lastSurfaceWidth = frame.width()
        lastSurfaceHeight = frame.height()
        updateVideoViewportRect()
        listener?.onSurfaceReady(
            holder.surface,
            lastSurfaceWidth,
            lastSurfaceHeight,
            currentDisplayScale()
        )
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (width == lastSurfaceWidth && height == lastSurfaceHeight) return
        lastSurfaceWidth = width
        lastSurfaceHeight = height
        updateVideoViewportRect()
        val targetW = if (lastContainerWidth >= 64) lastContainerWidth else width
        val targetH = if (lastContainerHeight >= 64) lastContainerHeight else height
        scheduleResize(targetW, targetH)
    }

    private fun scheduleResize(width: Int, height: Int) {
        pendingResize?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            listener?.onSurfaceResized(width, height, currentDisplayScale())
        }
        pendingResize = runnable
        mainHandler.postDelayed(runnable, RESIZE_DEBOUNCE_MS)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        pendingResize?.let { mainHandler.removeCallbacks(it) }
        pendingResize = null
        listener?.onSurfaceDestroyed()
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)
        if (!hasCapture) {
            inputMapper?.releaseAllHeldKeys()
            inputMapper?.releaseAllButtons()
        }
        listener?.onPointerCaptureChanged(hasCapture)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            inputMapper?.releaseAllHeldKeys()
            inputMapper?.releaseAllButtons()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val mapper = inputMapper ?: return super.dispatchKeyEvent(event)
        if (event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD) {
            return dispatchImeKeyEvent(event) || super.dispatchKeyEvent(event)
        }
        val pressed = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return super.dispatchKeyEvent(event)
        }
        if (pressed && event.repeatCount == 0) {
            mapper.syncLocks(event.isCapsLockOn, event.isNumLockOn)
        }
        val handled = mapper.onKeyEvent(
            androidKeyCode = event.keyCode,
            scanCode = event.scanCode,
            pressed = pressed,
            repeatCount = event.repeatCount,
            shiftPressed = event.isShiftPressed
        )
        return handled || super.dispatchKeyEvent(event)
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        val mapper = inputMapper ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE -> {
                // In captured mode Android delivers relative deltas in x/y (or AXIS_RELATIVE_X/Y)
                val dx = if (event.getAxisValue(MotionEvent.AXIS_RELATIVE_X) != 0f) {
                    event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                } else {
                    event.x
                }
                val dy = if (event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y) != 0f) {
                    event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                } else {
                    event.y
                }
                mapper.onRelativePointer(dx, dy)
                mapper.syncButtonMask(event.buttonState)
            }
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                mapper.syncButtonMask(event.buttonState)
            }
            MotionEvent.ACTION_SCROLL -> {
                mapper.onScroll(
                    hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL),
                    vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                )
            }
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val mapper = inputMapper ?: return super.onGenericMotionEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_HOVER_ENTER -> {
                mapper.onAbsolutePointer(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_SCROLL -> {
                mapper.onScroll(
                    hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL),
                    vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                )
                return true
            }
            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                requestFocus()
                listener?.onDesktopInteracted()
                mapper.onAbsolutePointer(event.x, event.y)
                mapper.syncButtonMask(event.buttonState)
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val mapper = inputMapper ?: return super.onTouchEvent(event)
        val isMouse = event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                listener?.onDesktopInteracted()
                mapper.onAbsolutePointer(event.x, event.y)
                if (isMouse) {
                    mapper.syncButtonMask(event.buttonState)
                } else {
                    mapper.onTouchButton(true)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                mapper.onAbsolutePointer(event.x, event.y)
                if (isMouse) {
                    mapper.syncButtonMask(event.buttonState)
                }
                return true
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                mapper.onAbsolutePointer(event.x, event.y)
                if (isMouse) {
                    mapper.syncButtonMask(event.buttonState)
                } else {
                    mapper.onTouchButton(false)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateVideoViewportRect() {
        val w = lastSurfaceWidth.toFloat()
        val h = lastSurfaceHeight.toFloat()
        if (w <= 0f || h <= 0f) return
        // SurfaceView scales the decoded H.264 buffer to the Surface bounds.
        inputMapper?.updateVideoRect(0f, 0f, w, h)
    }

    companion object {
        private const val RESIZE_DEBOUNCE_MS = 120L
    }
}
