package ru.papajon.meshcentralmobile.ui.screens

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.input.NativeRemoteInputSink
import ru.papajon.meshcentralmobile.mesh.KvmInputEncoder
import ru.papajon.meshcentralmobile.mesh.MouseButton
import ru.papajon.meshcentralmobile.mesh.RemoteDesktopState
import ru.papajon.meshcentralmobile.mesh.RemoteViewport
import ru.papajon.meshcentralmobile.mesh.SessionGesturePolicy
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.model.RemoteControlMode
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Issue 61: a double tap must reach Windows and Linux agents, which ignore the 0x88 marker alone, without
 * turning taps on two different targets into a double click. The double-tap clock is the test's own.
 */
class DoubleTapInputTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val mesh = MeshSink()
    private val zoom = mutableStateOf(1f)
    private val mode = mutableStateOf(RemoteControlMode.DirectTouch)
    private val panX = mutableStateOf(0f)
    private val panY = mutableStateOf(0f)
    private val viewOnly = mutableStateOf(false)
    private val sheetDoubleClick = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var nowMillis = 1_000L

    @Test fun singleTapStaysOneClick() {
        canvas(mesh)
        compose.onNodeWithTag(TAG).performTouchInput { click(center) }
        compose.waitForIdle()
        assertEquals(mesh.packets.toString(), listOf("02", "04"), mesh.buttons().map { it.mask })
    }

    @Test fun doubleTapSendsTheWebClientSequenceAtTheFirstPoint() {
        canvas(mesh)
        tapTwice(offsetDp = 5f)
        val packets = mesh.buttons()
        assertEquals(packets.toString(), listOf("02", "04", "02", "88", "04"), packets.map { it.mask })
        assertEquals(packets.toString(), 1, packets.map { it.point }.toSet().size)
    }

    @Test fun pairingDistanceBoundary() {
        canvas(mesh)
        tapTwice(offsetDp = SessionGesturePolicy.DOUBLE_TAP_PAIR_DP - 1f)
        assertEquals(listOf("02", "04", "02", "88", "04"), mesh.buttons().map { it.mask })
        mesh.packets.clear(); nowMillis += 1_000L
        tapTwice(offsetDp = SessionGesturePolicy.DOUBLE_TAP_PAIR_DP + 1f)
        assertTwoSeparateClicks(mesh.buttons())
    }

    @Test fun timeWindowBoundary() {
        canvas(mesh)
        tapTwice(offsetDp = 0f, gapMillis = SessionGesturePolicy.DOUBLE_TAP_WINDOW_MILLIS)
        assertEquals(listOf("02", "04", "02", "88", "04"), mesh.buttons().map { it.mask })
        mesh.packets.clear(); nowMillis += 1_000L
        tapTwice(offsetDp = 0f, gapMillis = SessionGesturePolicy.DOUBLE_TAP_WINDOW_MILLIS + 1)
        assertEquals(listOf("02", "04", "02", "04"), mesh.buttons().map { it.mask })
    }

    @Test fun aZoomChangeBetweenTheTapsKeepsTwoClicks() {
        canvas(mesh)
        tapTwice(offsetDp = 5f, between = { zoom.value = 1.5f })
        assertTwoSeparateClicks(mesh.buttons())
    }

    @Test fun trackpadDoubleTapWithAStillPointerPairs() {
        canvas(mesh, RemoteControlMode.Trackpad)
        tapTwice(offsetDp = 5f)
        val packets = mesh.buttons()
        assertEquals(listOf("02", "04", "02", "88", "04"), packets.map { it.mask })
        assertEquals(packets.toString(), 1, packets.map { it.point }.toSet().size)
    }

    @Test fun trackpadPointerMovedBetweenTheTapsKeepsTwoClicks() {
        canvas(mesh, RemoteControlMode.Trackpad)
        // SessionGesturePolicyTest pins the pointer check itself; here the pointer moves by a one-finger drag.
        tapTwice(offsetDp = 0f, afterFirst = {
            compose.onNodeWithTag(TAG).performTouchInput { swipe(center, center + Offset(120f, 60f), 200L) }
        })
        assertTwoSeparateClicks(mesh.buttons())
    }

    /** The drawn pointer and the trackpad's origin are where the Mesh Agent click went: the first tap. */
    @Test fun meshPointerAndTrackpadOriginFollowThePairedClick() {
        canvas(mesh)
        tapTwice(offsetDp = 5f, vertical = true)
        val first = mesh.buttons().first().point
        assertEquals(mesh.packets.toString(), setOf(first), mesh.buttons().map { it.point }.toSet())
        assertPointerAndTrackpadOrigin(first) { mesh.buttons().map { it.point } }
    }

    /** Intel AMT clicks at the second tap, so its pointer and trackpad origin stay there. */
    @Test fun intelAmtPointerAndTrackpadOriginStayAtTheSecondTap() {
        val amt = AmtLikeSink()
        canvas(amt)
        tapTwice(offsetDp = 5f, vertical = true)
        val second = amt.calls.last().substringAfter(' ')
        assertTrue(amt.calls.toString(), amt.calls.last().startsWith("double "))
        assertNotEquals(amt.calls.first().substringAfter(' '), second)
        assertPointerAndTrackpadOrigin(amt.point(second)) {
            amt.calls.filter { it.startsWith("click ") }.map { amt.point(it.substringAfter(' ')) }
        }
    }

    /**
     * A trackpad tap clicks at the pointer, so it shows where the pointer is; a horizontal trackpad
     * move then keeps the pointer's row and moves it right: the move starts from there.
     */
    private fun assertPointerAndTrackpadOrigin(expected: String, clicks: () -> List<String>) {
        nowMillis += 1_000L
        compose.runOnIdle { mode.value = RemoteControlMode.Trackpad }
        val before = clicks().size
        compose.onNodeWithTag(TAG).performTouchInput { click(center) }
        compose.waitForIdle()
        assertEquals(expected, clicks().drop(before).first())
        nowMillis += 1_000L
        compose.onNodeWithTag(TAG).performTouchInput { swipe(center, center + Offset(100f, 0f), 300L) }
        val afterSwipe = clicks().size
        compose.onNodeWithTag(TAG).performTouchInput { click(center) }
        compose.waitForIdle()
        val moved = clicks().drop(afterSwipe).first()
        assertEquals(moved, expected.substring(4), moved.substring(4))
        assertTrue("$expected -> $moved", moved.substring(0, 4).toInt(16) > expected.substring(0, 4).toInt(16))
    }

    /** The pointer sheet's Double click goes to the drawn pointer, also with the picture zoomed and panned. */
    @Test fun sheetDoubleClickGoesToThePointerWhenZoomedAndPanned() {
        zoomedAndPanned()
        canvas(mesh)
        compose.onNodeWithTag(TAG).performTouchInput { click(center + Offset(30f, 20f)) }
        compose.waitForIdle()
        val pointer = mesh.buttons().first().point
        mesh.packets.clear(); nowMillis += 1_000L
        pressSheetDoubleClick { mesh.buttons().size >= 5 }
        assertEquals(mesh.packets.toString(), listOf("02", "04", "02", "88", "04"), mesh.buttons().map { it.mask })
        assertEquals(mesh.packets.toString(), setOf(pointer), mesh.buttons().map { it.point }.toSet())
        assertTrackpadTapAt(pointer) { mesh.buttons().map { it.point } }
    }

    /** Before any pointer: the centre of the visible area, not of the whole frame; the pointer moves there. */
    @Test fun sheetDoubleClickWithoutAPointerUsesTheVisibleCentre() {
        zoomedAndPanned()
        canvas(mesh)
        pressSheetDoubleClick { mesh.buttons().size >= 5 }
        // 400 px canvas, scale 0.5 x 2 = 1, left = (400 - 800) / 2 + 60 = -140, top = (400 - 600) / 2 - 40 = -140:
        // the canvas centre (200, 200) is remote (340, 340); the frame's centre (400, 300) is not visible there.
        val centre = "%04x%04x".format(340, 340)
        assertEquals(340 to 340, RemoteViewport(400, 400, 800, 600, zoom = 2f, panX = 60f, panY = -40f).visibleImageCentre())
        assertEquals(mesh.packets.toString(), listOf("02", "04", "02", "88", "04"), mesh.buttons().map { it.mask })
        assertEquals(mesh.packets.toString(), setOf(centre), mesh.buttons().map { it.point }.toSet())
        assertTrackpadTapAt(centre) { mesh.buttons().map { it.point } }
    }

    /** Intel AMT: the same point, with its own double click. */
    @Test fun sheetDoubleClickOnIntelAmtUsesItsDoubleClickAtThePointer() {
        val amt = AmtLikeSink()
        zoomedAndPanned()
        canvas(amt)
        compose.onNodeWithTag(TAG).performTouchInput { click(center + Offset(30f, 20f)) }
        compose.waitForIdle()
        val pointer = amt.calls.single().substringAfter(' ')
        pressSheetDoubleClick { amt.calls.size >= 2 }
        assertEquals(listOf("click $pointer", "double $pointer"), amt.calls.toList())
    }

    /**
     * The centre of the picture on screen, not of the canvas: 1600x400 at scale 0.25 moved down by 140 takes
     * canvas rows 290..390, so the canvas centre would hit remote row 0; the click goes to (800, 200).
     */
    @Test fun sheetDoubleClickWithoutAPointerUsesTheCentreOfThePictureNotOfTheCanvas() {
        panY.value = 140f
        canvas(mesh, remoteWidth = 1600, remoteHeight = 400)
        pressSheetDoubleClick { mesh.buttons().size >= 5 }
        val centre = "%04x%04x".format(800, 200)
        assertEquals(mesh.packets.toString(), setOf(centre), mesh.buttons().map { it.point }.toSet())
        assertTrackpadTapAt(centre) { mesh.buttons().map { it.point } }
    }

    /** No part of the picture on screen: nothing to aim at, so the button sends nothing and the pointer stays unset. */
    @Test fun sheetDoubleClickSendsNothingWhenThePictureIsOffScreen() {
        panY.value = 400f
        canvas(mesh, remoteWidth = 1600, remoteHeight = 400)
        pressSheetDoubleClick()
        assertEquals(emptyList<String>(), mesh.packets.toList())
    }

    @Test fun sheetDoubleClickSendsNothingInViewOnly() {
        viewOnly.value = true
        canvas(mesh)
        pressSheetDoubleClick()
        assertEquals(emptyList<String>(), mesh.packets.toList())
    }

    private fun zoomedAndPanned() { zoom.value = 2f; panX.value = 60f; panY.value = -40f }

    private fun pressSheetDoubleClick(sent: () -> Boolean = { true }) {
        compose.runOnIdle { assertTrue(sheetDoubleClick.tryEmit(Unit)) }
        compose.waitForIdle()
        compose.waitUntil(timeoutMillis = 3_000L) { sent() }
    }

    /** A trackpad tap clicks at the pointer: the pointer and the trackpad's origin are at [expected]. */
    private fun assertTrackpadTapAt(expected: String, clicks: () -> List<String>) {
        nowMillis += 1_000L
        compose.runOnIdle { mode.value = RemoteControlMode.Trackpad }
        val before = clicks().size
        compose.onNodeWithTag(TAG).performTouchInput { click(center) }
        compose.waitForIdle()
        assertEquals(expected, clicks().drop(before).first())
    }

    @Test fun intelAmtKeepsItsDoubleClickAtTheSecondTap() {
        val amt = AmtLikeSink()
        canvas(amt)
        tapTwice(offsetDp = 5f)
        assertEquals(amt.calls.toString(), 2, amt.calls.size)
        val (click, double) = amt.calls
        assertTrue(amt.calls.toString(), click.startsWith("click "))
        assertTrue(amt.calls.toString(), double.startsWith("double "))
        // The second tap's own point, as before issue 61, not the first tap's.
        assertNotEquals(click.substringAfter(' '), double.substringAfter(' '))
    }

    private fun assertTwoSeparateClicks(packets: List<Packet>) {
        assertEquals(packets.toString(), listOf("02", "04", "02", "04"), packets.map { it.mask })
        assertNotEquals(packets.toString(), packets[0].point, packets[2].point)
    }

    private fun tapTwice(
        offsetDp: Float,
        vertical: Boolean = false,
        gapMillis: Long = 100L,
        between: () -> Unit = {},
        afterFirst: () -> Unit = {},
    ) {
        val offsetPx = with(compose.density) { offsetDp.dp.toPx() }
        compose.onNodeWithTag(TAG).performTouchInput { click(center) }
        afterFirst()
        compose.runOnIdle { nowMillis += gapMillis; between() }
        val offset = if (vertical) Offset(0f, offsetPx) else Offset(offsetPx, 0f)
        compose.onNodeWithTag(TAG).performTouchInput { click(center + offset) }
        compose.waitForIdle()
    }

    private fun canvas(
        sink: NativeRemoteInputSink,
        initialMode: RemoteControlMode = RemoteControlMode.DirectTouch,
        remoteWidth: Int = 800,
        remoteHeight: Int = 600,
    ) {
        mode.value = initialMode
        val frame = Bitmap.createBitmap(remoteWidth, remoteHeight, Bitmap.Config.ARGB_8888)
        compose.setContent {
            // 400 px: scale 0.5 for 800 remote pixels (0.25 for 1600), so pointer positions map back exactly.
            val size = with(LocalDensity.current) { 400.toDp() }
            MeshCentralMobileTheme {
                SessionCanvas(
                    desktopState = RemoteDesktopState(
                        connectionState = ConnectionState.Connected,
                        framebuffer = frame,
                        remoteWidth = remoteWidth,
                        remoteHeight = remoteHeight,
                        handshakeComplete = true,
                        viewOnly = viewOnly.value,
                    ),
                    mode = mode.value,
                    dragArmed = false,
                    onDragConsumed = {},
                    zoom = zoom.value,
                    panX = panX.value,
                    panY = panY.value,
                    onViewportChanged = { _, _, _ -> },
                    onCanvasSizeChanged = {},
                    inputSink = sink,
                    modifier = Modifier.requiredSize(size).testTag(TAG),
                    clockMillis = { nowMillis },
                    doubleClickRequests = sheetDoubleClick,
                )
            }
        }
        compose.waitForIdle()
    }

    private data class Packet(val mask: String, val point: String)

    /** Records the exact bytes the Mesh Agent relay would put on the wire for each call. */
    private class MeshSink : NativeRemoteInputSink {
        val packets = CopyOnWriteArrayList<String>()
        fun buttons() = packets.map { Packet(it.substring(10, 12), it.substring(12)) }.filter { it.mask != "00" }
        private fun record(list: List<ByteArray>): Boolean {
            list.forEach { packet -> packets += packet.joinToString("") { "%02x".format(it.toInt() and 255) } }
            return true
        }
        override fun sendMouseMove(x: Int, y: Int) = record(listOf(KvmInputEncoder.mouseMove(x, y)))
        override fun sendMouseButton(x: Int, y: Int, button: MouseButton, down: Boolean) =
            record(listOf(KvmInputEncoder.mouseButton(x, y, button, down)))
        override fun sendMouseClick(x: Int, y: Int, button: MouseButton) = record(KvmInputEncoder.mouseClick(x, y, button))
        override fun sendMouseDoubleClick(x: Int, y: Int) = record(KvmInputEncoder.mouseDoubleClick(x, y))
        // Same choice as MeshDesktopRelay.sendMouseSecondClick.
        override fun sendMouseSecondClick(x: Int, y: Int, first: Pair<Int, Int>?): Pair<Int, Int> {
            record(if (first == null) KvmInputEncoder.mouseClick(x, y) else KvmInputEncoder.mouseSecondClick(first.first, first.second))
            return first ?: (x to y)
        }
        override fun sendMouseScroll(x: Int, y: Int, delta: Float) = record(listOf(KvmInputEncoder.mouseScroll(x, y, delta)))
        override fun sendRemoteKey(remoteKeyCode: Int, down: Boolean, extended: Boolean) = false
        override fun sendUnicodeText(text: String) = 0
        override fun sendCtrlAltDel() = false
    }

    /** Keeps the interface default for the second tap, as AmtDesktopSession does. */
    private class AmtLikeSink : NativeRemoteInputSink {
        val calls = CopyOnWriteArrayList<String>()
        /** "x,y" as the Mesh packet hex "xxxxyyyy", to compare both sinks the same way. */
        fun point(xy: String) = xy.split(',').joinToString("") { "%04x".format(it.toInt()) }
        override fun sendMouseMove(x: Int, y: Int) = true
        override fun sendMouseButton(x: Int, y: Int, button: MouseButton, down: Boolean) = true
        override fun sendMouseClick(x: Int, y: Int, button: MouseButton): Boolean { calls += "click $x,$y"; return true }
        override fun sendMouseDoubleClick(x: Int, y: Int): Boolean { calls += "double $x,$y"; return true }
        override fun sendMouseScroll(x: Int, y: Int, delta: Float) = true
        override fun sendRemoteKey(remoteKeyCode: Int, down: Boolean, extended: Boolean) = false
        override fun sendUnicodeText(text: String) = 0
        override fun sendCtrlAltDel() = false
    }

    private companion object { const val TAG = "remote-canvas" }
}
