package ru.papajon.meshcentralmobile.mesh

import android.graphics.Bitmap
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.model.ConnectionState

class DesktopInputSessionTest {
    private fun frame() = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)

    @Test fun deliveryRequiresTheOriginalRelayEvenAfterFastReconnect() {
        val original = RemoteDesktopState(
            connectionState = ConnectionState.Connected, handshakeComplete = true,
            device = MeshDevice("node", "group", "test"), framebuffer = frame(),
            remoteWidth = 2, remoteHeight = 2, frameVersion = 1,
        )
        assertTrue(original.copy(frameVersion = 2).sameInputSession(original))
        assertFalse(original.copy(connectionState = ConnectionState.Failed).sameInputSession(original))
        assertFalse(original.copy(connectionState = ConnectionState.Reconnecting).sameInputSession(original))
        assertFalse(original.copy(handshakeComplete = false).sameInputSession(original))
        // Even a fully restored relay on the same node with the same attempt number must fail.
        assertFalse(original.copy(framebuffer = frame()).sameInputSession(original))
    }
}
