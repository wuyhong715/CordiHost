package io.github.cordihost.ui

import android.view.KeyEvent

/** Map Android keys to X11 keysyms, independent of the user's physical layout.
 * Only keys targeting the desktop get this mapping. Android owns system keys. */
internal object DesktopKeys {
    fun pointerModifiers(state: Int): Int {
        val shift = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
        val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_CTRL_RIGHT_ON
        return (if (state and shift != 0) 1 else 0) or (if (state and ctrl != 0) 2 else 0)
    }

    fun command(code: Int, unicode: Int, modifiers: Int, modern: Boolean): String? {
        val symbol = when (code) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "Return"
            KeyEvent.KEYCODE_DEL -> "BackSpace"
            KeyEvent.KEYCODE_FORWARD_DEL -> "Delete"
            KeyEvent.KEYCODE_INSERT -> "Insert"
            KeyEvent.KEYCODE_ESCAPE -> "Escape"
            KeyEvent.KEYCODE_SPACE -> "space"
            KeyEvent.KEYCODE_TAB -> "Tab"
            KeyEvent.KEYCODE_DPAD_UP -> "Up"
            KeyEvent.KEYCODE_DPAD_DOWN -> "Down"
            KeyEvent.KEYCODE_DPAD_LEFT -> "Left"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "Right"
            KeyEvent.KEYCODE_DPAD_CENTER -> "Return"
            KeyEvent.KEYCODE_PAGE_UP -> "Page_Up"
            KeyEvent.KEYCODE_PAGE_DOWN -> "Page_Down"
            KeyEvent.KEYCODE_MOVE_HOME -> "Home"
            KeyEvent.KEYCODE_MOVE_END -> "End"
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> "F${code - KeyEvent.KEYCODE_F1 + 1}"
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_POWER -> return null
            else -> when {
                unicode in 33..126 -> unicode.toChar().toString()
                code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> ('a' + (code - KeyEvent.KEYCODE_A)).toString()
                else -> return null
            }
        }
        if (modifiers !in 0..15 || (!modern && modifiers > 1)) return null
        return if (modern && modifiers != 0) "chord $modifiers $symbol" else "key $symbol"
    }

    fun map(event: KeyEvent, modern: Boolean): String? {
        if (event.isSystem || KeyEvent.isModifierKey(event.keyCode)) return null
        val mask = (if (event.isShiftPressed) 1 else 0) or (if (event.isCtrlPressed) 2 else 0) or
            (if (event.isAltPressed) 4 else 0) or (if (event.isMetaPressed) 8 else 0)
        // Query the layout without Ctrl/Alt so Ctrl+C doesn't turn into ETX.
        val printable = event.getUnicodeChar(event.metaState and
            (KeyEvent.META_SHIFT_ON or KeyEvent.META_CAPS_LOCK_ON or KeyEvent.META_NUM_LOCK_ON))
        // For a plain printable, XTest derives Shift from its keysym. This also
        // handles Caps Lock + Shift and layouts where punctuation is shifted.
        val mappedMask = if (printable in 33..126 && mask == 1) 0 else mask
        return command(event.keyCode, printable, mappedMask, modern)
    }
}
