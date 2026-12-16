package com.gliff.space.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Full-bleed transparent overlay that draws the remote cursor directly in `onDraw(Canvas)` above
 * `DesktopSurfaceView`. Invalidates only the dirty union of old and new cursor bounds so cursor
 * motion never triggers full-screen Canvas redraws.
 */
class CursorOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var cursorVisible = false
    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorBitmap: Bitmap? = null
    private var hotX = 0f
    private var hotY = 0f
    private val lastDrawnBounds = Rect()
    private val dirtyBounds = Rect()
    private val nextBounds = Rect()
    private val arrowBounds = RectF()
    private var arrowPadPx = 6

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(14, 17, 22)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.5f * resources.displayMetrics.density
    }
    private val arrowPath = Path()

    init {
        isClickable = false
        isFocusable = false
        rebuildArrowPath()
    }

    private fun rebuildArrowPath() {
        val s = 1.4f * resources.displayMetrics.density
        arrowPath.reset()
        arrowPath.moveTo(0f, 0f)
        arrowPath.lineTo(0f, 20f * s)
        arrowPath.lineTo(5.2f * s, 15.2f * s)
        arrowPath.lineTo(9.0f * s, 23.0f * s)
        arrowPath.lineTo(12.2f * s, 21.4f * s)
        arrowPath.lineTo(8.4f * s, 13.8f * s)
        arrowPath.lineTo(15.2f * s, 13.8f * s)
        arrowPath.close()
        arrowBounds.set(0f, 0f, 15.2f * s, 23.0f * s)
        arrowPadPx = ceil(strokePaint.strokeWidth).toInt() + 4
    }

    private fun computeCurrentBounds(out: Rect) {
        if (!cursorVisible) {
            out.setEmpty()
            return
        }
        val bmp = cursorBitmap
        if (bmp != null && !bmp.isRecycled) {
            val l = floor(cursorX - hotX).toInt() - 2
            val t = floor(cursorY - hotY).toInt() - 2
            out.set(l, t, l + bmp.width + 4, t + bmp.height + 4)
        } else {
            val l = floor(cursorX + arrowBounds.left).toInt() - arrowPadPx
            val t = floor(cursorY + arrowBounds.top).toInt() - arrowPadPx
            val r = ceil(cursorX + arrowBounds.right).toInt() + arrowPadPx
            val b = ceil(cursorY + arrowBounds.bottom).toInt() + arrowPadPx
            out.set(l, t, r, b)
        }
    }

    @Suppress("DEPRECATION")
    private fun invalidateDirtyUnion() {
        dirtyBounds.set(lastDrawnBounds)
        computeCurrentBounds(nextBounds)
        if (!nextBounds.isEmpty) {
            if (dirtyBounds.isEmpty) dirtyBounds.set(nextBounds) else dirtyBounds.union(nextBounds)
        }
        lastDrawnBounds.set(nextBounds)
        if (!dirtyBounds.isEmpty) {
            invalidate(dirtyBounds.left, dirtyBounds.top, dirtyBounds.right, dirtyBounds.bottom)
        }
    }

    fun updateCursor(
        x: Float,
        y: Float,
        visible: Boolean,
        bitmap: Bitmap?,
        hotX: Float,
        hotY: Float
    ) {
        if (cursorVisible == visible &&
            cursorX == x &&
            cursorY == y &&
            cursorBitmap === bitmap &&
            this.hotX == hotX &&
            this.hotY == hotY
        ) {
            return
        }
        cursorX = x
        cursorY = y
        cursorVisible = visible
        cursorBitmap = bitmap
        this.hotX = hotX
        this.hotY = hotY
        invalidateDirtyUnion()
    }

    fun hide() {
        if (cursorVisible) {
            cursorVisible = false
            invalidateDirtyUnion()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!cursorVisible) return

        val bmp = cursorBitmap
        if (bmp != null && !bmp.isRecycled) {
            canvas.drawBitmap(bmp, cursorX - hotX, cursorY - hotY, null)
        } else {
            canvas.save()
            canvas.translate(cursorX, cursorY)
            canvas.drawPath(arrowPath, strokePaint)
            canvas.drawPath(arrowPath, fillPaint)
            canvas.restore()
        }
    }
}
