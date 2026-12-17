package com.gliff.space

import android.view.KeyEvent
import com.gliff.space.input.EvdevChord
import com.gliff.space.input.EvdevKeyMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    @Test
    fun mapsAllPrintableAsciiAndControlCharsToUsQwertyEvdev() {
        for (code in 32..126) {
            val ch = code.toChar()
            assertNotNull("Missing ASCII mapping for '$ch' ($code)", EvdevKeyMap.charToEvdev(ch))
        }
        assertEquals(EvdevChord(EvdevKeyMap.KEY_ENTER, false), EvdevKeyMap.charToEvdev('\n'))
        assertEquals(EvdevChord(EvdevKeyMap.KEY_TAB, false), EvdevKeyMap.charToEvdev('\t'))
        assertEquals(EvdevChord(EvdevKeyMap.KEY_BACKSPACE, false), EvdevKeyMap.charToEvdev('\b'))
        assertEquals(EvdevChord(30, false), EvdevKeyMap.charToEvdev('a'))
        assertEquals(EvdevChord(30, true), EvdevKeyMap.charToEvdev('A'))
        assertEquals(EvdevChord(3, true), EvdevKeyMap.charToEvdev('@'))
        assertEquals(EvdevChord(41, true), EvdevKeyMap.charToEvdev('~'))
        assertEquals(EvdevChord(53, true), EvdevKeyMap.charToEvdev('?'))
        assertEquals(EvdevChord(43, true), EvdevKeyMap.charToEvdev('|'))
        assertEquals(EvdevChord(3, true), EvdevKeyMap.shiftedKeyCodeToEvdev(KeyEvent.KEYCODE_AT))
        assertEquals(EvdevChord(4, true), EvdevKeyMap.shiftedKeyCodeToEvdev(KeyEvent.KEYCODE_POUND))
        assertEquals(EvdevChord(9, true), EvdevKeyMap.shiftedKeyCodeToEvdev(KeyEvent.KEYCODE_STAR))
        assertEquals(EvdevChord(13, true), EvdevKeyMap.shiftedKeyCodeToEvdev(KeyEvent.KEYCODE_PLUS))
        assertNull(EvdevKeyMap.charToEvdev('你'))
        assertNull(EvdevKeyMap.charToEvdev('é'))
    }
}
