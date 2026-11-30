// SPDX-License-Identifier: Apache-2.0
// MeshCentral protocol adaptation (Ylian Saint-Hilaire and contributors).
// Modified for Kotlin/Android; see NOTICE and docs/PROTOCOL.md.
package ru.papajon.meshcentralmobile.mesh.amt

import ru.papajon.meshcentralmobile.mesh.MouseButton

/**
 * RFB client messages for Intel AMT KVM, byte for byte as MeshCentral 1.3.2
 * `public/scripts/amt-desktop-0.0.2.js` sends them (`ShortToStr`/`IntToStr` are big-endian).
 */
object AmtInputEncoder {
    /**
     * `SetEncodings`: ZRLE (16), RAW (0), DesktopSize (-223). Intel AMT requires RAW to be listed.
     * Upstream also lists 1092, its in-band data channel to a Mesh Agent; that is not used here.
     */
    fun setEncodings(): ByteArray {
        val encodings = intArrayOf(AmtRfbDecoder.ENCODING_ZRLE, AmtRfbDecoder.ENCODING_RAW, AmtRfbDecoder.ENCODING_DESKTOP_SIZE)
        return byteArrayOf(2, 0) + u16(encodings.size) + encodings.fold(ByteArray(0)) { bytes, value -> bytes + u32(value) }
    }

    /** `FramebufferUpdateRequest`: `03 incremental x y w h`. */
    fun updateRequest(width: Int, height: Int, incremental: Boolean = true): ByteArray =
        byteArrayOf(3, if (incremental) 1 else 0) + u16(0) + u16(0) + u16(width) + u16(height)

    /** `KeyEvent`: `04 down 00 00 keysym:u32`. */
    fun key(keysym: Int, down: Boolean): ByteArray = byteArrayOf(4, if (down) 1 else 0, 0, 0) + u32(keysym)

    /** `PointerEvent`: `05 mask x:u16 y:u16`. */
    fun pointer(mask: Int, x: Int, y: Int): ByteArray = byteArrayOf(5, mask.toByte()) + u16(x) + u16(y)

    /** `sendcad`: Control, Alt and Delete down, then up in reverse order. */
    fun ctrlAltDel(): List<ByteArray> = chord(AmtKeysyms.CONTROL_L, AmtKeysyms.ALT_L, AmtKeysyms.DELETE)

    /** Keys pressed in order and released in reverse order. */
    fun chord(vararg keysyms: Int): List<ByteArray> =
        keysyms.map { key(it, true) } + keysyms.reversed().map { key(it, false) }

    /** RFB pointer mask: 1 = left, 2 = middle, 4 = right, 8 = wheel up, 16 = wheel down. */
    fun mask(button: MouseButton): Int = when (button) {
        MouseButton.Left -> 1
        MouseButton.Middle -> 2
        MouseButton.Right -> 4
    }

    const val WHEEL_UP = 8
    const val WHEEL_DOWN = 16

    private fun u16(value: Int): ByteArray {
        val v = value.coerceIn(0, 0xFFFF)
        return byteArrayOf((v shr 8).toByte(), v.toByte())
    }

    private fun u32(value: Int): ByteArray =
        byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())
}

/**
 * X11 keysyms Intel AMT accepts (Latin-1 and miscellany, per the note in amt-desktop-0.0.2.js).
 * The app's input layer produces Windows virtual-key codes, as the Mesh Agent desktop expects;
 * this table translates them with the values upstream's key handlers send.
 */
object AmtKeysyms {
    const val BACKSPACE = 0xFF08
    const val TAB = 0xFF09
    const val RETURN = 0xFF0D
    const val PAUSE = 0xFF13
    const val SCROLL_LOCK = 0xFF14
    const val ESCAPE = 0xFF1B
    const val HOME = 0xFF50
    const val LEFT = 0xFF51
    const val UP = 0xFF52
    const val RIGHT = 0xFF53
    const val DOWN = 0xFF54
    const val PAGE_UP = 0xFF55
    const val PAGE_DOWN = 0xFF56
    const val END = 0xFF57
    const val PRINT = 0xFF61
    const val INSERT = 0xFF63
    const val MENU = 0xFF67
    const val NUM_LOCK = 0xFF7F
    const val F1 = 0xFFBE
    const val SHIFT_L = 0xFFE1
    const val SHIFT_R = 0xFFE2
    const val CONTROL_L = 0xFFE3
    const val CONTROL_R = 0xFFE4
    const val CAPS_LOCK = 0xFFE5
    const val META_L = 0xFFE7
    const val META_R = 0xFFE8
    const val ALT_L = 0xFFE9
    const val ALT_R = 0xFFEA
    const val DELETE = 0xFFFF
    /** Intel's European 102-key backslash/pipe key (`XK_Intel_EU_102kbd_backslash_pipe_45`). */
    const val INTEL_EU_102_BACKSLASH = 0x17170056

    /**
     * Windows virtual-key code to keysym. Letters follow upstream: lower case unless Shift is held.
     * Returns null for keys Intel AMT cannot receive.
     */
    fun fromVirtualKey(vk: Int, extended: Boolean, shift: Boolean): Int? = when (vk) {
        in 0x41..0x5A -> if (shift) vk else vk + 32
        in 0x30..0x39 -> vk
        in 0x70..0x7B -> F1 + (vk - 0x70)
        in 0x60..0x69 -> '0'.code + (vk - 0x60) // Upstream sends digits for the number pad.
        0x08 -> BACKSPACE
        0x09 -> TAB
        0x0D -> RETURN
        0x10, 0xA0 -> SHIFT_L
        0xA1 -> SHIFT_R
        0x11, 0xA2 -> if (extended) CONTROL_R else CONTROL_L
        0xA3 -> CONTROL_R
        0x12, 0xA4 -> if (extended) ALT_R else ALT_L
        0xA5 -> ALT_R
        0x13 -> PAUSE
        0x14 -> CAPS_LOCK
        0x1B -> ESCAPE
        0x20 -> ' '.code
        0x21 -> PAGE_UP
        0x22 -> PAGE_DOWN
        0x23 -> END
        0x24 -> HOME
        0x25 -> LEFT
        0x26 -> UP
        0x27 -> RIGHT
        0x28 -> DOWN
        0x2C -> PRINT
        0x2D -> INSERT
        0x2E -> DELETE
        0x5B -> META_L
        0x5C -> META_R
        0x5D -> MENU
        0x6A -> '*'.code
        0x6B -> '+'.code
        0x6D -> '-'.code
        0x6E -> '.'.code
        0x6F -> '/'.code
        0x90 -> NUM_LOCK
        0x91 -> SCROLL_LOCK
        0xBA -> ';'.code
        0xBB -> '='.code
        0xBC -> ','.code
        0xBD -> '-'.code
        0xBE -> '.'.code
        0xBF -> '/'.code
        0xC0 -> '`'.code
        0xDB -> '['.code
        0xDC -> '\\'.code
        0xDD -> ']'.code
        0xDE -> '\''.code
        0xE2 -> INTEL_EU_102_BACKSLASH
        else -> null
    }

    /** True for modifier keysyms; their state decides the case of letters. */
    fun isShift(keysym: Int) = keysym == SHIFT_L || keysym == SHIFT_R

    /**
     * A typed character as keysyms on a US layout: Latin-1 maps one to one, characters that need
     * Shift on a US keyboard are wrapped in Shift. Characters outside Latin-1 return null, because
     * Intel AMT ignores Unicode keysyms.
     */
    fun forChar(char: Char): CharKey? {
        val code = char.code
        return when {
            char == '\n' || char == '\r' -> CharKey(RETURN, false)
            char == '\t' -> CharKey(TAB, false)
            char == '\b' -> CharKey(BACKSPACE, false)
            code in 0x20..0x7E -> CharKey(code, char.isUpperCase() || char in US_SHIFTED)
            code in 0xA0..0xFF -> CharKey(code, false)
            else -> null
        }
    }

    data class CharKey(val keysym: Int, val shift: Boolean)

    private const val US_SHIFTED = "~!@#$%^&*()_+{}|:\"<>?"
}
