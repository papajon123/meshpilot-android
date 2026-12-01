package ru.papajon.meshcentralmobile.input

import ru.papajon.meshcentralmobile.mesh.MouseButton

interface NativeRemoteInputSink {
    fun sendRemoteKey(remoteKeyCode: Int, down: Boolean, extended: Boolean = false): Boolean
    fun sendUnicodeText(text: String): Int
    fun sendCtrlAltDel(): Boolean
    fun sendMouseMove(x: Int, y: Int): Boolean
    fun sendMouseButton(x: Int, y: Int, button: MouseButton, down: Boolean): Boolean
    fun sendMouseClick(x: Int, y: Int, button: MouseButton = MouseButton.Left): Boolean
    fun sendMouseDoubleClick(x: Int, y: Int): Boolean

    /**
     * Second tap of a double tap at ([x], [y]); the first tap has already sent its click. [first] is
     * the first click's point when the taps pair into a double click, or null when they stay two
     * clicks. Returns the remote point the click went to, where the pointer is now, or null when
     * nothing was sent. The default sends the sink's own double click at the second tap's point, as
     * every double tap did before issue 61; Intel AMT keeps it.
     */
    fun sendMouseSecondClick(x: Int, y: Int, first: Pair<Int, Int>?): Pair<Int, Int>? =
        if (sendMouseDoubleClick(x, y)) x to y else null

    fun sendMouseScroll(x: Int, y: Int, delta: Float): Boolean
}
