package com.gliff.space.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/**
 * Full-bleed transparent overlay that draws the remote cursor directly in `onDraw(Canvas)` above
 * `DesktopSurfaceView`. Avoids Android `SurfaceView` + `ImageView.translationX/Y` invalidation
 * quirks and guarantees a crisp high-contrast fallback arrow whenever Hyprland emits empty or
 * uniform cursor buffers.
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
    }

    fun updateCursor(
        x: Float,
        y: Float,
        visible: Boolean,
        bitmap: Bitmap?,
        hotX: Float,
        hotY: Float
    ) {
        cursorX = x
        cursorY = y
        cursorVisible = visible
        cursorBitmap = bitmap
        this.hotX = hotX
        this.hotY = hotY
        invalidate()
    }

    fun hide() {
        if (cursorVisible) {
            cursorVisible = false
            invalidate()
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
