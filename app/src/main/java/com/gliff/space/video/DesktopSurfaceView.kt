package com.gliff.space.video

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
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
    }

    var listener: Listener? = null
    var inputMapper: InputMapper? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingResize: Runnable? = null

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
            requestFocus()
            requestPointerCapture()
        }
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
