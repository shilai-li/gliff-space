package com.gliff.space

import android.view.KeyEvent
import com.gliff.space.input.EvdevKeyMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EvdevKeyMapTest {
    @Test
    fun mapsCommonDesktopKeysToLinuxEvdevCodes() {
        assertEquals(1, EvdevKeyMap.toEvdev(KeyEvent.KEYCODE_ESCAPE))
        assertEquals(30, EvdevKeyMap.toEvdev(KeyEvent.KEYCODE_A))
        assertEquals(28, EvdevKeyMap.toEvdev(KeyEvent.KEYCODE_ENTER))
        assertEquals(14, EvdevKeyMap.toEvdev(KeyEvent.KEYCODE_DEL))
        assertEquals(42, EvdevKeyMap.toEvdev(KeyEvent.KEYCODE_SHIFT_LEFT))
        assertEquals(125, EvdevKeyMap.toEvdev(KeyEvent.KEYCODE_META_LEFT))
        assertEquals(59, EvdevKeyMap.toEvdev(KeyEvent.KEYCODE_F1))
        assertEquals(88, EvdevKeyMap.toEvdev(KeyEvent.KEYCODE_F12))
    }

    @Test
    fun fallsBackToHardwareScanCodeWhenUnknown() {
        assertEquals(183, EvdevKeyMap.toEvdev(KeyEvent.KEYCODE_UNKNOWN, scanCode = 183))
        assertNull(EvdevKeyMap.toEvdev(KeyEvent.KEYCODE_UNKNOWN, scanCode = 0))
    }
}
