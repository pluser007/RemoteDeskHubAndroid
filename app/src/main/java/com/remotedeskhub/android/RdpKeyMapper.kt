package com.remotedeskhub.android

import android.view.KeyEvent

/** Maps Android KeyEvent key codes to Windows virtual-key codes used by FreeRDP JNI. */
object RdpKeyMapper {
    private const val EXT = 0x00010000

    fun map(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_0 -> 0x30
        KeyEvent.KEYCODE_1 -> 0x31
        KeyEvent.KEYCODE_2 -> 0x32
        KeyEvent.KEYCODE_3 -> 0x33
        KeyEvent.KEYCODE_4 -> 0x34
        KeyEvent.KEYCODE_5 -> 0x35
        KeyEvent.KEYCODE_6 -> 0x36
        KeyEvent.KEYCODE_7 -> 0x37
        KeyEvent.KEYCODE_8 -> 0x38
        KeyEvent.KEYCODE_9 -> 0x39
        KeyEvent.KEYCODE_A -> 0x41
        KeyEvent.KEYCODE_B -> 0x42
        KeyEvent.KEYCODE_C -> 0x43
        KeyEvent.KEYCODE_D -> 0x44
        KeyEvent.KEYCODE_E -> 0x45
        KeyEvent.KEYCODE_F -> 0x46
        KeyEvent.KEYCODE_G -> 0x47
        KeyEvent.KEYCODE_H -> 0x48
        KeyEvent.KEYCODE_I -> 0x49
        KeyEvent.KEYCODE_J -> 0x4A
        KeyEvent.KEYCODE_K -> 0x4B
        KeyEvent.KEYCODE_L -> 0x4C
        KeyEvent.KEYCODE_M -> 0x4D
        KeyEvent.KEYCODE_N -> 0x4E
        KeyEvent.KEYCODE_O -> 0x4F
        KeyEvent.KEYCODE_P -> 0x50
        KeyEvent.KEYCODE_Q -> 0x51
        KeyEvent.KEYCODE_R -> 0x52
        KeyEvent.KEYCODE_S -> 0x53
        KeyEvent.KEYCODE_T -> 0x54
        KeyEvent.KEYCODE_U -> 0x55
        KeyEvent.KEYCODE_V -> 0x56
        KeyEvent.KEYCODE_W -> 0x57
        KeyEvent.KEYCODE_X -> 0x58
        KeyEvent.KEYCODE_Y -> 0x59
        KeyEvent.KEYCODE_Z -> 0x5A

        KeyEvent.KEYCODE_DEL -> 0x08
        KeyEvent.KEYCODE_TAB -> 0x09
        KeyEvent.KEYCODE_ENTER -> 0x0D
        KeyEvent.KEYCODE_SHIFT_LEFT -> 0xA0
        KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xA1
        KeyEvent.KEYCODE_CTRL_LEFT -> 0xA2
        KeyEvent.KEYCODE_CTRL_RIGHT -> 0xA3
        KeyEvent.KEYCODE_ALT_LEFT -> 0xA4
        KeyEvent.KEYCODE_ALT_RIGHT -> 0xA5
        KeyEvent.KEYCODE_META_LEFT -> 0x5B
        KeyEvent.KEYCODE_META_RIGHT -> 0x5C
        KeyEvent.KEYCODE_CAPS_LOCK -> 0x14
        KeyEvent.KEYCODE_ESCAPE -> 0x1B
        KeyEvent.KEYCODE_SPACE -> 0x20
        KeyEvent.KEYCODE_PAGE_UP -> 0x21 or EXT
        KeyEvent.KEYCODE_PAGE_DOWN -> 0x22 or EXT
        KeyEvent.KEYCODE_MOVE_END -> 0x23 or EXT
        KeyEvent.KEYCODE_MOVE_HOME -> 0x24 or EXT
        KeyEvent.KEYCODE_DPAD_LEFT -> 0x25 or EXT
        KeyEvent.KEYCODE_DPAD_UP -> 0x26 or EXT
        KeyEvent.KEYCODE_DPAD_RIGHT -> 0x27 or EXT
        KeyEvent.KEYCODE_DPAD_DOWN -> 0x28 or EXT
        KeyEvent.KEYCODE_INSERT -> 0x2D or EXT
        KeyEvent.KEYCODE_FORWARD_DEL -> 0x2E or EXT
        KeyEvent.KEYCODE_NUM_LOCK -> 0x90
        KeyEvent.KEYCODE_SCROLL_LOCK -> 0x91

        KeyEvent.KEYCODE_MINUS -> 0xBD
        KeyEvent.KEYCODE_EQUALS -> 0xBB
        KeyEvent.KEYCODE_LEFT_BRACKET -> 0xDB
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 0xDD
        KeyEvent.KEYCODE_BACKSLASH -> 0xDC
        KeyEvent.KEYCODE_SEMICOLON -> 0xBA
        KeyEvent.KEYCODE_APOSTROPHE -> 0xDE
        KeyEvent.KEYCODE_GRAVE -> 0xC0
        KeyEvent.KEYCODE_COMMA -> 0xBC
        KeyEvent.KEYCODE_PERIOD -> 0xBE
        KeyEvent.KEYCODE_SLASH -> 0xBF

        KeyEvent.KEYCODE_F1 -> 0x70
        KeyEvent.KEYCODE_F2 -> 0x71
        KeyEvent.KEYCODE_F3 -> 0x72
        KeyEvent.KEYCODE_F4 -> 0x73
        KeyEvent.KEYCODE_F5 -> 0x74
        KeyEvent.KEYCODE_F6 -> 0x75
        KeyEvent.KEYCODE_F7 -> 0x76
        KeyEvent.KEYCODE_F8 -> 0x77
        KeyEvent.KEYCODE_F9 -> 0x78
        KeyEvent.KEYCODE_F10 -> 0x79
        KeyEvent.KEYCODE_F11 -> 0x7A
        KeyEvent.KEYCODE_F12 -> 0x7B

        KeyEvent.KEYCODE_NUMPAD_0 -> 0x60
        KeyEvent.KEYCODE_NUMPAD_1 -> 0x61
        KeyEvent.KEYCODE_NUMPAD_2 -> 0x62
        KeyEvent.KEYCODE_NUMPAD_3 -> 0x63
        KeyEvent.KEYCODE_NUMPAD_4 -> 0x64
        KeyEvent.KEYCODE_NUMPAD_5 -> 0x65
        KeyEvent.KEYCODE_NUMPAD_6 -> 0x66
        KeyEvent.KEYCODE_NUMPAD_7 -> 0x67
        KeyEvent.KEYCODE_NUMPAD_8 -> 0x68
        KeyEvent.KEYCODE_NUMPAD_9 -> 0x69
        KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 0x6F or EXT
        KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 0x6A
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 0x6D
        KeyEvent.KEYCODE_NUMPAD_ADD -> 0x6B
        KeyEvent.KEYCODE_NUMPAD_DOT -> 0x6E or EXT
        KeyEvent.KEYCODE_NUMPAD_ENTER -> 0x0D or EXT

        else -> 0
    }
}
