package com.gliff.space.input

import android.view.KeyEvent

/**
 * Maps Android `KeyEvent.KEYCODE_*` values to Linux evdev keycodes (`input-event-codes.h`),
 * which `gliff-proto` (`ClientMsg::Key`) and `hypr-input` (`zwp_virtual_keyboard_v1`) expect.
 */
data class EvdevChord(val keycode: Int, val shift: Boolean = false)

object EvdevKeyMap {
    const val KEY_ESC = 1
    const val KEY_BACKSPACE = 14
    const val KEY_TAB = 15
    const val KEY_ENTER = 28
    const val KEY_LEFTCTRL = 29
    const val KEY_LEFTSHIFT = 42
    const val KEY_V = 47
    const val KEY_RIGHTSHIFT = 54
    const val KEY_LEFTALT = 56
    const val KEY_RIGHTCTRL = 97
    const val KEY_RIGHTALT = 100
    const val KEY_UP = 103
    const val KEY_LEFT = 105
    const val KEY_RIGHT = 106
    const val KEY_DOWN = 108
    const val KEY_DELETE = 111
    const val KEY_LEFTMETA = 125
    const val KEY_RIGHTMETA = 126

    private val MAP: Map<Int, Int> = mapOf(
        // Escape & function row
        KeyEvent.KEYCODE_ESCAPE to 1,
        KeyEvent.KEYCODE_F1 to 59,
        KeyEvent.KEYCODE_F2 to 60,
        KeyEvent.KEYCODE_F3 to 61,
        KeyEvent.KEYCODE_F4 to 62,
        KeyEvent.KEYCODE_F5 to 63,
        KeyEvent.KEYCODE_F6 to 64,
        KeyEvent.KEYCODE_F7 to 65,
        KeyEvent.KEYCODE_F8 to 66,
        KeyEvent.KEYCODE_F9 to 67,
        KeyEvent.KEYCODE_F10 to 68,
        KeyEvent.KEYCODE_F11 to 87,
        KeyEvent.KEYCODE_F12 to 88,

        // Number row
        KeyEvent.KEYCODE_GRAVE to 41,
        KeyEvent.KEYCODE_1 to 2,
        KeyEvent.KEYCODE_2 to 3,
        KeyEvent.KEYCODE_3 to 4,
        KeyEvent.KEYCODE_4 to 5,
        KeyEvent.KEYCODE_5 to 6,
        KeyEvent.KEYCODE_6 to 7,
        KeyEvent.KEYCODE_7 to 8,
        KeyEvent.KEYCODE_8 to 9,
        KeyEvent.KEYCODE_9 to 10,
        KeyEvent.KEYCODE_0 to 11,
        KeyEvent.KEYCODE_MINUS to 12,
        KeyEvent.KEYCODE_EQUALS to 13,
        KeyEvent.KEYCODE_DEL to 14, // Backspace

        // Top alpha row
        KeyEvent.KEYCODE_TAB to 15,
        KeyEvent.KEYCODE_Q to 16,
        KeyEvent.KEYCODE_W to 17,
        KeyEvent.KEYCODE_E to 18,
        KeyEvent.KEYCODE_R to 19,
        KeyEvent.KEYCODE_T to 20,
        KeyEvent.KEYCODE_Y to 21,
        KeyEvent.KEYCODE_U to 22,
        KeyEvent.KEYCODE_I to 23,
        KeyEvent.KEYCODE_O to 24,
        KeyEvent.KEYCODE_P to 25,
        KeyEvent.KEYCODE_LEFT_BRACKET to 26,
        KeyEvent.KEYCODE_RIGHT_BRACKET to 27,
        KeyEvent.KEYCODE_BACKSLASH to 43,

        // Home row
        KeyEvent.KEYCODE_CAPS_LOCK to 58,
        KeyEvent.KEYCODE_A to 30,
        KeyEvent.KEYCODE_S to 31,
        KeyEvent.KEYCODE_D to 32,
        KeyEvent.KEYCODE_F to 33,
        KeyEvent.KEYCODE_G to 34,
        KeyEvent.KEYCODE_H to 35,
        KeyEvent.KEYCODE_J to 36,
        KeyEvent.KEYCODE_K to 37,
        KeyEvent.KEYCODE_L to 38,
        KeyEvent.KEYCODE_SEMICOLON to 39,
        KeyEvent.KEYCODE_APOSTROPHE to 40,
        KeyEvent.KEYCODE_ENTER to 28,

        // Bottom alpha row
        KeyEvent.KEYCODE_SHIFT_LEFT to 42,
        KeyEvent.KEYCODE_Z to 44,
        KeyEvent.KEYCODE_X to 45,
        KeyEvent.KEYCODE_C to 46,
        KeyEvent.KEYCODE_V to 47,
        KeyEvent.KEYCODE_B to 48,
        KeyEvent.KEYCODE_N to 49,
        KeyEvent.KEYCODE_M to 50,
        KeyEvent.KEYCODE_COMMA to 51,
        KeyEvent.KEYCODE_PERIOD to 52,
        KeyEvent.KEYCODE_SLASH to 53,
        KeyEvent.KEYCODE_SHIFT_RIGHT to 54,

        // Modifiers & space
        KeyEvent.KEYCODE_CTRL_LEFT to 29,
        KeyEvent.KEYCODE_META_LEFT to 125,
        KeyEvent.KEYCODE_ALT_LEFT to 56,
        KeyEvent.KEYCODE_SPACE to 57,
        KeyEvent.KEYCODE_ALT_RIGHT to 100,
        KeyEvent.KEYCODE_META_RIGHT to 126,
        KeyEvent.KEYCODE_MENU to 127, // KEY_COMPOSE
        KeyEvent.KEYCODE_CTRL_RIGHT to 97,

        // Navigation cluster
        KeyEvent.KEYCODE_SYSRQ to 99,
        KeyEvent.KEYCODE_SCROLL_LOCK to 70,
        KeyEvent.KEYCODE_BREAK to 119, // Pause
        KeyEvent.KEYCODE_INSERT to 110,
        KeyEvent.KEYCODE_MOVE_HOME to 102,
        KeyEvent.KEYCODE_PAGE_UP to 104,
        KeyEvent.KEYCODE_FORWARD_DEL to 111, // Delete
        KeyEvent.KEYCODE_MOVE_END to 107,
        KeyEvent.KEYCODE_PAGE_DOWN to 109,
        KeyEvent.KEYCODE_DPAD_UP to 103,
        KeyEvent.KEYCODE_DPAD_DOWN to 108,
        KeyEvent.KEYCODE_DPAD_LEFT to 105,
        KeyEvent.KEYCODE_DPAD_RIGHT to 106,

        // Numpad
        KeyEvent.KEYCODE_NUM_LOCK to 69,
        KeyEvent.KEYCODE_NUMPAD_DIVIDE to 98,
        KeyEvent.KEYCODE_NUMPAD_MULTIPLY to 55,
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT to 74,
        KeyEvent.KEYCODE_NUMPAD_ADD to 78,
        KeyEvent.KEYCODE_NUMPAD_ENTER to 96,
        KeyEvent.KEYCODE_NUMPAD_DOT to 83,
        KeyEvent.KEYCODE_NUMPAD_0 to 82,
        KeyEvent.KEYCODE_NUMPAD_1 to 79,
        KeyEvent.KEYCODE_NUMPAD_2 to 80,
        KeyEvent.KEYCODE_NUMPAD_3 to 81,
        KeyEvent.KEYCODE_NUMPAD_4 to 75,
        KeyEvent.KEYCODE_NUMPAD_5 to 76,
        KeyEvent.KEYCODE_NUMPAD_6 to 77,
        KeyEvent.KEYCODE_NUMPAD_7 to 71,
        KeyEvent.KEYCODE_NUMPAD_8 to 72,
        KeyEvent.KEYCODE_NUMPAD_9 to 73,
        KeyEvent.KEYCODE_NUMPAD_EQUALS to 117,

        // Media & misc
        KeyEvent.KEYCODE_VOLUME_MUTE to 113,
        KeyEvent.KEYCODE_VOLUME_DOWN to 114,
        KeyEvent.KEYCODE_VOLUME_UP to 115,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to 164,
        KeyEvent.KEYCODE_MEDIA_NEXT to 163,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS to 165
    )

    /**
     * Resolve an Android keyCode (and optional hardware evdev scanCode) to a Linux evdev keycode.
     */
    fun toEvdev(androidKeyCode: Int, scanCode: Int = 0): Int? {
        MAP[androidKeyCode]?.let { return it }
        if (scanCode in 1..248) return scanCode
        return null
    }

    fun isModifier(evdevCode: Int): Boolean = when (evdevCode) {
        KEY_LEFTSHIFT, KEY_RIGHTSHIFT,
        KEY_LEFTCTRL, KEY_RIGHTCTRL,
        KEY_LEFTALT, KEY_RIGHTALT,
        KEY_LEFTMETA, KEY_RIGHTMETA -> true
        else -> false
    }

    /**
     * Android virtual keyboards occasionally emit dedicated keycodes for shifted US-QWERTY symbols
     * (`@`, `#`, `*`, `+`) instead of `commitText`.
     */
    fun shiftedKeyCodeToEvdev(androidKeyCode: Int): EvdevChord? = when (androidKeyCode) {
        KeyEvent.KEYCODE_AT -> EvdevChord(3, shift = true) // Shift+2
        KeyEvent.KEYCODE_POUND -> EvdevChord(4, shift = true) // Shift+3
        KeyEvent.KEYCODE_STAR -> EvdevChord(9, shift = true) // Shift+8
        KeyEvent.KEYCODE_PLUS -> EvdevChord(13, shift = true) // Shift+=
        else -> null
    }

    private val CHAR_MAP: Array<EvdevChord?> = arrayOfNulls<EvdevChord>(128).apply {
        fun bind(ch: Char, keycode: Int, shift: Boolean = false) {
            this[ch.code] = EvdevChord(keycode, shift)
        }
        fun bindPair(unshifted: Char, shifted: Char, keycode: Int) {
            bind(unshifted, keycode, shift = false)
            bind(shifted, keycode, shift = true)
        }

        // Control & whitespace
        bind('\b', KEY_BACKSPACE)
        bind('\t', KEY_TAB)
        bind('\n', KEY_ENTER)
        bind('\r', KEY_ENTER)
        bind(' ', 57)

        // Number row (US-QWERTY)
        bindPair('`', '~', 41)
        val digits = "1234567890"
        val shiftedDigits = "!@#$%^&*()"
        for (i in digits.indices) {
            bindPair(digits[i], shiftedDigits[i], 2 + i)
        }
        bindPair('-', '_', 12)
        bindPair('=', '+', 13)

        // Top alpha row
        val rowQ = "qwertyuiop"
        for (i in rowQ.indices) {
            bindPair(rowQ[i], rowQ[i].uppercaseChar(), 16 + i)
        }
        bindPair('[', '{', 26)
        bindPair(']', '}', 27)
        bindPair('\\', '|', 43)

        // Home row
        val rowA = "asdfghjkl"
        for (i in rowA.indices) {
            bindPair(rowA[i], rowA[i].uppercaseChar(), 30 + i)
        }
        bindPair(';', ':', 39)
        bindPair('\'', '"', 40)

        // Bottom alpha row
        val rowZ = "zxcvbnm"
        for (i in rowZ.indices) {
            bindPair(rowZ[i], rowZ[i].uppercaseChar(), 44 + i)
        }
        bindPair(',', '<', 51)
        bindPair('.', '>', 52)
        bindPair('/', '?', 53)
    }

    /**
     * Map an ASCII character (US-QWERTY) to its Linux evdev keycode and Shift state, or `null` for
     * non-ASCII characters (which require clipboard paste because `gliff-proto` carries evdev only).
     */
    fun charToEvdev(ch: Char): EvdevChord? {
        val code = ch.code
        return if (code in 0 until CHAR_MAP.size) CHAR_MAP[code] else null
    }
}
