package com.gliff.space

import android.view.KeyEvent
import android.view.MotionEvent
import com.gliff.space.input.EvdevKeyMap
import com.gliff.space.input.GliffKeyCaptureBridge
import com.gliff.space.input.InputMapper
import com.gliff.space.input.InputSink
import com.gliff.space.video.H264SurfaceDecoder
import com.gliff.space.video.SpatialWindowSizing
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputMapperTest {

    private class RecordingSink : InputSink {
        val keys = mutableListOf<Pair<Int, Boolean>>()
        val motions = mutableListOf<Pair<Double, Double>>()
        val buttons = mutableListOf<Pair<Int, Boolean>>()
        val axes = mutableListOf<Triple<Int, Double, Int?>>()
        val unicodeChunks = mutableListOf<String>()
        val stickySnapshots = mutableListOf<Set<Int>>()
        var releaseCount = 0

        override fun sendKey(evdevCode: Int, pressed: Boolean) {
            keys += evdevCode to pressed
        }

        override fun sendLocks(caps: Boolean, num: Boolean) {}

        override fun sendPointerMotion(x: Double, y: Double) {
            motions += x to y
        }

        override fun sendPointerButton(evdevButton: Int, pressed: Boolean) {
            buttons += evdevButton to pressed
        }

        override fun sendPointerAxis(axis: Int, value: Double, discrete: Int?, stop: Boolean) {
            axes += Triple(axis, value, discrete)
        }

        override fun sendUnicodeText(text: String) {
            unicodeChunks += text
        }

        override fun onStickyModifiersChanged(activeEvdev: Set<Int>) {
            stickySnapshots += activeEvdev
        }

        override fun onReleaseHotkey() {
            releaseCount++
        }
    }

    @Test
    fun filtersKeyRepeatsAndTriggersShiftEscReleaseHotkey() {
        val sink = RecordingSink()
        val mapper = InputMapper(sink)

        mapper.onKeyEvent(KeyEvent.KEYCODE_SHIFT_LEFT, 0, true, 0, true)
        mapper.onKeyEvent(KeyEvent.KEYCODE_A, 0, true, 0, true)
        // Auto-repeat press must be suppressed
        mapper.onKeyEvent(KeyEvent.KEYCODE_A, 0, true, 1, true)
        assertEquals(listOf(42 to true, 30 to true), sink.keys)

        // Shift + Esc releases all held keys and invokes release callback
        mapper.onKeyEvent(KeyEvent.KEYCODE_ESCAPE, 0, true, 0, true)
        assertEquals(1, sink.releaseCount)
        assertEquals(listOf(42 to true, 30 to true, 42 to false, 30 to false), sink.keys)
    }

    @Test
    fun mapsAbsoluteAndRelativePointerMotionWithinLogicalBounds() {
        val sink = RecordingSink()
        val mapper = InputMapper(sink)
        mapper.updateRemoteGeometry(1600.0, 1000.0)
        mapper.updateVideoRect(0f, 0f, 800f, 500f)

        mapper.onAbsolutePointer(400f, 250f)
        val ax = mapper.cursorX
        val ay = mapper.cursorY
        assertEquals(799.5, ax, 0.5)
        assertEquals(499.5, ay, 0.5)

        mapper.onRelativePointer(100f, -50f)
        assertEquals(ax + 100.0, mapper.cursorX, 0.01)
        assertEquals(ay - 50.0, mapper.cursorY, 0.01)

        // Clamps to desktop edges
        mapper.onRelativePointer(10_000f, -10_000f)
        assertEquals(1599.0, mapper.cursorX, 0.01)
        assertEquals(0.0, mapper.cursorY, 0.01)

        // Duplicate identical absolute or clamped relative pointer coordinates are deduplicated
        val beforeCount = sink.motions.size
        mapper.onRelativePointer(500f, -500f)
        mapper.onAbsolutePointer(800f, 0f)
        assertEquals(beforeCount, sink.motions.size)
    }

    @Test
    fun diffsButtonMaskAndInvertsVerticalScrollForWayland() {
        val sink = RecordingSink()
        val mapper = InputMapper(sink)

        mapper.syncButtonMask(MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY)
        mapper.syncButtonMask(MotionEvent.BUTTON_SECONDARY)
        mapper.syncButtonMask(0)

        assertEquals(
            listOf(
                InputMapper.BTN_LEFT to true,
                InputMapper.BTN_RIGHT to true,
                InputMapper.BTN_LEFT to false,
                InputMapper.BTN_RIGHT to false
            ),
            sink.buttons
        )

        // Android +1.0 vertical scroll = scroll up => Wayland negative value
        mapper.onScroll(hScroll = 1.0f, vScroll = 1.0f)
        assertEquals(2, sink.axes.size)
        assertEquals(Triple(InputMapper.AXIS_VERTICAL, -15.0, -1), sink.axes[0])
        assertEquals(Triple(InputMapper.AXIS_HORIZONTAL, 15.0, 1), sink.axes[1])
    }

    @Test
    fun extractsAnnexBSpsAndPpsFromKeyframePayload() {
        val sample = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28, // SPS
            0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C, // PPS
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte() // IDR
        )
        val (sps, pps) = H264SurfaceDecoder.extractSpsPps(sample)
        assertTrue(sps != null && pps != null)
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28), sps)
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEE.toByte(), 0x3C), pps)
    }

    @Test
    fun resolvesSpatialWindowDpMatchingComputerAspectRatio() {
        // 3072x1920 @ 2.0x -> exact 1536x960 dp (16:10)
        val (w1, h1) = SpatialWindowSizing.resolveDp(3072, 1920, 2000)
        assertEquals(1536f, w1, 0.5f)
        assertEquals(960f, h1, 0.5f)

        // 3840x2160 @ 1.0x exceeds PICO OS 6.3 max width (2700dp) -> clamps to 2700x1518.75 preserving 16:9
        val (w2, h2) = SpatialWindowSizing.resolveDp(3840, 2160, 1000)
        assertEquals(2700f, w2, 0.5f)
        assertEquals(1518.75f, h2, 0.5f)
    }

    @Test
    fun capturesSuperSpaceAndSuperEnterThroughAccessibilityBridgeWithoutSwallowingSystemButtons() {
        val sink = RecordingSink()
        val mapper = InputMapper(sink)
        val target = object : GliffKeyCaptureBridge.Target {
            override fun onCapturedKeyEvent(
                androidKeyCode: Int,
                scanCode: Int,
                pressed: Boolean,
                repeatCount: Int,
                shiftPressed: Boolean,
                capsLockOn: Boolean,
                numLockOn: Boolean
            ): Boolean = mapper.onKeyEvent(androidKeyCode, scanCode, pressed, repeatCount, shiftPressed)
        }

        try {
            GliffKeyCaptureBridge.setActiveTarget(target)

            // Super + Space -> evdev 125 + 57
            assertTrue(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_META_LEFT, 125, true, 0, false, false, false))
            assertTrue(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_SPACE, 57, true, 0, false, false, false))
            assertTrue(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_SPACE, 57, false, 0, false, false, false))
            // Super + Enter -> evdev 125 + 28
            assertTrue(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_ENTER, 28, true, 0, false, false, false))
            assertTrue(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_ENTER, 28, false, 0, false, false, false))
            assertTrue(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_META_LEFT, 125, false, 0, false, false, false))

            assertEquals(
                listOf(
                    125 to true,
                    57 to true,
                    57 to false,
                    28 to true,
                    28 to false,
                    125 to false
                ),
                sink.keys
            )

            // Power, Volume, and controller Back/Home must NEVER be intercepted
            assertFalse(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_POWER, 116, true, 0, false, false, false))
            assertFalse(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_VOLUME_UP, 115, true, 0, false, false, false))
            assertFalse(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_HOME, 102, true, 0, false, false, false))
            assertFalse(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_BACK, 158, true, 0, false, false, false))

            // When target becomes inactive mid-hold, matching UP is still swallowed cleanly
            assertTrue(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_META_LEFT, 125, true, 0, false, false, false))
            GliffKeyCaptureBridge.setActiveTarget(null)
            assertTrue(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_META_LEFT, 125, false, 0, false, false, false))
            // Subsequent unrelated presses pass through to Android when inactive
            assertFalse(GliffKeyCaptureBridge.handleKeyEvent(KeyEvent.KEYCODE_SPACE, 57, true, 0, false, false, false))
        } finally {
            GliffKeyCaptureBridge.setActiveTarget(null)
        }
    }

    @Test
    fun commitsAsciiTextWithShiftAndRoutesNonAsciiToUnicodeSink() {
        val sink = RecordingSink()
        val mapper = InputMapper(sink)

        mapper.onCommitText("aA@\r\n")
        assertEquals(
            listOf(
                30 to true, 30 to false, // a
                42 to true, 30 to true, 30 to false, 42 to false, // A
                42 to true, 3 to true, 3 to false, 42 to false, // @
                28 to true, 28 to false // CRLF -> single Enter
            ),
            sink.keys
        )
        assertTrue(sink.unicodeChunks.isEmpty())

        sink.keys.clear()
        mapper.onCommitText("hi你好!")
        assertEquals(listOf("你好"), sink.unicodeChunks)
        assertEquals(
            listOf(
                35 to true, 35 to false, // h
                23 to true, 23 to false, // i
                42 to true, 2 to true, 2 to false, 42 to false // !
            ),
            sink.keys
        )
    }

    @Test
    fun stickyModifiersLatchUntilNextNonModifierKeyAndVirtualKeysWork() {
        val sink = RecordingSink()
        val mapper = InputMapper(sink)

        // Sticky Ctrl + committed 'c' -> Ctrl down, c down, c up, Ctrl up
        mapper.toggleStickyModifier(EvdevKeyMap.KEY_LEFTCTRL)
        assertEquals(setOf(EvdevKeyMap.KEY_LEFTCTRL), mapper.activeStickyModifiers())
        mapper.onCommitText("c")
        assertTrue(mapper.activeStickyModifiers().isEmpty())
        assertEquals(
            listOf(
                29 to true,
                46 to true, 46 to false,
                29 to false
            ),
            sink.keys
        )

        // Sticky Shift does not emit duplicate Shift when typing uppercase 'A'
        sink.keys.clear()
        mapper.toggleStickyModifier(EvdevKeyMap.KEY_LEFTSHIFT)
        mapper.onCommitText("A")
        assertEquals(
            listOf(
                42 to true,
                30 to true, 30 to false,
                42 to false
            ),
            sink.keys
        )

        // Sticky modifier toggled twice cancels cleanly
        sink.keys.clear()
        mapper.toggleStickyModifier(EvdevKeyMap.KEY_LEFTMETA)
        mapper.toggleStickyModifier(EvdevKeyMap.KEY_LEFTMETA)
        assertEquals(listOf(125 to true, 125 to false), sink.keys)

        // Virtual shifted KeyEvent & delete surrounding
        sink.keys.clear()
        assertTrue(mapper.onVirtualKeyEvent(KeyEvent.KEYCODE_A, pressed = true, shiftPressed = true))
        assertTrue(mapper.onVirtualKeyEvent(KeyEvent.KEYCODE_A, pressed = false, shiftPressed = true))
        assertTrue(mapper.onVirtualKeyEvent(KeyEvent.KEYCODE_AT, pressed = true, shiftPressed = false))
        mapper.onDeleteSurrounding(beforeLength = 2, afterLength = 1)
        assertEquals(
            listOf(
                42 to true, 30 to true, 30 to false, 42 to false,
                42 to true, 3 to true, 3 to false, 42 to false,
                14 to true, 14 to false,
                14 to true, 14 to false,
                111 to true, 111 to false
            ),
            sink.keys
        )
    }
}
