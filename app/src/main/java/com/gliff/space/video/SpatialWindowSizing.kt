package com.gliff.space.video

import kotlin.math.roundToInt

/**
 * Computes PICO OS 6.3 planar `WindowContainer` dimensions (in dp and px) that strictly preserve
 * the remote computer's display aspect ratio while staying within PICO's planar window bounds
 * (`320x180 dp` to `2400x1600 dp`).
 */
object SpatialWindowSizing {
    const val MIN_WIDTH_DP = 320f
    const val MIN_HEIGHT_DP = 180f
    const val MAX_WIDTH_DP = 2400f
    const val MAX_HEIGHT_DP = 1600f

    fun resolveDp(viewWidth: Int, viewHeight: Int, scaleMilli: Int): Pair<Float, Float> {
        if (viewWidth <= 0 || viewHeight <= 0) {
            return 1536f to 960f
        }
        val ratio = viewWidth.toFloat() / viewHeight.toFloat()
        val scale = (scaleMilli.coerceAtLeast(500) / 1000f)

        // Start from the computer's exact logical desktop size (e.g. 3072x1920 @ 2.0 -> 1536x960 dp)
        var w = (viewWidth / scale).coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP)
        var h = w / ratio

        if (h > MAX_HEIGHT_DP) {
            h = MAX_HEIGHT_DP
            w = h * ratio
        } else if (h < MIN_HEIGHT_DP) {
            h = MIN_HEIGHT_DP
            w = h * ratio
        }

        if (w > MAX_WIDTH_DP) {
            w = MAX_WIDTH_DP
            h = (w / ratio).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)
        } else if (w < MIN_WIDTH_DP) {
            w = MIN_WIDTH_DP
            h = (w / ratio).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)
        }

        return w to h
    }

    fun resolvePx(
        viewWidth: Int,
        viewHeight: Int,
        scaleMilli: Int,
        density: Float
    ): Pair<Int, Int> {
        val (wDp, hDp) = resolveDp(viewWidth, viewHeight, scaleMilli)
        val d = density.coerceAtLeast(1f)
        val wPx = ((wDp * d).roundToInt() and 1.inv()).coerceAtLeast(320)
        val hPx = ((hDp * d).roundToInt() and 1.inv()).coerceAtLeast(180)
        return wPx to hPx
    }
}
