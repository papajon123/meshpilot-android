package ru.papajon.meshcentralmobile.ui.screens

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.input.NativeRemoteInputSink
import ru.papajon.meshcentralmobile.mesh.KvmInputEncoder
import ru.papajon.meshcentralmobile.mesh.MouseButton
import ru.papajon.meshcentralmobile.mesh.RemoteDesktopState
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.model.RemoteControlMode
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme
import java.util.concurrent.CopyOnWriteArrayList

/** Issue 61: a double tap must reach Windows and Linux agents, which ignore the 0x88 marker alone. */
class DoubleTapInputTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val input = Sink()

    @Test fun doubleTapSendsTwoFullClicksAtTheFirstPointThenTheMarker() {
        canvas()
        compose.onNodeWithTag("remote-canvas").performTouchInput {
            click(center)
            advanceEventTime(100)
            // A second tap a few pixels off must still repeat the first point: the OS pairs only close clicks.
            click(center + Offset(4f, 3f))
        }
        compose.runOnIdle {
            val packets = input.packets.toList()
            assertEquals(packets.toString(), listOf("02", "04", "02", "04", "88"), packets.map { it.substring(10, 12) })
            assertEquals(packets.toString(), 1, packets.map { it.substring(12) }.toSet().size)
        }
    }

    @Test fun singleTapStaysOneClick() {
        canvas()
        compose.onNodeWithTag("remote-canvas").performTouchInput { click(center) }
        compose.runOnIdle {
            assertEquals(input.packets.toString(), listOf("02", "04"), input.packets.map { it.substring(10, 12) })
        }
    }

    private fun canvas() {
        val frame = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        compose.setContent {
            MeshCentralMobileTheme {
                SessionCanvas(
                    desktopState = RemoteDesktopState(
                        connectionState = ConnectionState.Connected,
                        framebuffer = frame,
                        remoteWidth = 800,
                        remoteHeight = 600,
                        handshakeComplete = true,
                    ),
                    mode = RemoteControlMode.DirectTouch,
                    dragArmed = false,
                    onDragConsumed = {},
                    zoom = 1f,
                    panX = 0f,
                    panY = 0f,
                    onViewportChanged = { _, _, _ -> },
                    onCanvasSizeChanged = {},
                    inputSink = input,
                    modifier = Modifier.fillMaxSize().testTag("remote-canvas"),
                )
            }
        }
        compose.waitForIdle()
    }

    /** Records the exact Mesh Agent bytes each call would put on the wire. */
    private class Sink : NativeRemoteInputSink {
        val packets = CopyOnWriteArrayList<String>()
        private fun record(packets: List<ByteArray>): Boolean {
            packets.forEach { packet -> this.packets += packet.joinToString("") { "%02x".format(it.toInt() and 255) } }
            return true
        }
        override fun sendMouseMove(x: Int, y: Int) = record(listOf(KvmInputEncoder.mouseMove(x, y)))
        override fun sendMouseButton(x: Int, y: Int, button: MouseButton, down: Boolean) =
            record(listOf(KvmInputEncoder.mouseButton(x, y, button, down)))
        override fun sendMouseClick(x: Int, y: Int, button: MouseButton) = record(KvmInputEncoder.mouseClick(x, y, button))
        override fun sendMouseDoubleClick(x: Int, y: Int) = record(KvmInputEncoder.mouseDoubleClick(x, y))
        override fun sendMouseSecondClick(x: Int, y: Int) = record(KvmInputEncoder.mouseSecondClick(x, y))
        override fun sendMouseScroll(x: Int, y: Int, delta: Float) = record(listOf(KvmInputEncoder.mouseScroll(x, y, delta)))
        override fun sendRemoteKey(remoteKeyCode: Int, down: Boolean, extended: Boolean) = false
        override fun sendUnicodeText(text: String) = 0
        override fun sendCtrlAltDel() = false
    }
}
