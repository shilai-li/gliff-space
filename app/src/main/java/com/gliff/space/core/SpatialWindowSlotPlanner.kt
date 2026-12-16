package com.gliff.space.core

import java.util.concurrent.CopyOnWriteArraySet

enum class WindowSide {
    LEFT,
    RIGHT;

    val containerId: String
        get() = when (this) {
            LEFT -> SpatialWindowSlotPlanner.WINDOW_ID_WING_LEFT
            RIGHT -> SpatialWindowSlotPlanner.WINDOW_ID_WING_RIGHT
        }

    val containerTag: String
        get() = when (this) {
            LEFT -> "wing-left"
            RIGHT -> "wing-right"
        }

    companion object {
        fun fromNameOrNull(raw: String?): WindowSide? =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
    }
}

data class WingSizeDp(
    val widthDp: Float,
    val heightDp: Float
)

/**
 * Coordinates the Left and Right wing windows anchored to the primary Center window in PICO OS 6.3
 * Shared Space. Tracks which wing slots are open across active [com.gliff.space.MainActivity]
 * instances and stores each side's requested initial dp size for the PICO `WindowContainer` DSL
 * (non-destructive peek because PICO invokes the `properties` lambda multiple times per open).
 */
object SpatialWindowSlotPlanner {
    const val WINDOW_ID_WING_LEFT = "gliff_wing_left"
    const val WINDOW_ID_WING_RIGHT = "gliff_wing_right"
    const val GAP_DP = 56f

    private val lock = Any()
    private val openSides = LinkedHashSet<WindowSide>()
    private val requestedSizes = HashMap<WindowSide, WingSizeDp>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun isWingContainerId(id: String?): Boolean =
        id == WINDOW_ID_WING_LEFT || id == WINDOW_ID_WING_RIGHT

    fun setRequestedSize(side: WindowSide, widthDp: Float, heightDp: Float) {
        synchronized(lock) {
            requestedSizes[side] = WingSizeDp(widthDp = widthDp, heightDp = heightDp)
        }
    }

    fun peekRequestedSize(side: WindowSide): WingSizeDp? = synchronized(lock) {
        requestedSizes[side]
    }

    fun markOpen(side: WindowSide) {
        val changed = synchronized(lock) { openSides.add(side) }
        if (changed) notifyListeners()
    }

    fun markClosed(side: WindowSide) {
        val changed = synchronized(lock) { openSides.remove(side) }
        if (changed) notifyListeners()
    }

    fun isOpen(side: WindowSide): Boolean = synchronized(lock) {
        openSides.contains(side)
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    internal fun resetForTesting() {
        synchronized(lock) {
            openSides.clear()
            requestedSizes.clear()
        }
        listeners.clear()
    }

    private fun notifyListeners() {
        listeners.forEach { it.invoke() }
    }
}
