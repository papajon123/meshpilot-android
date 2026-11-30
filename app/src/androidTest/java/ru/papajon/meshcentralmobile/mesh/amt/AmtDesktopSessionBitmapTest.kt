package ru.papajon.meshcentralmobile.mesh.amt

import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.RemoteDesktopState
import ru.papajon.meshcentralmobile.model.ConnectionState

/** The real Android bitmap through consecutive screen-size changes delivered in one WebSocket message. */
class AmtDesktopSessionBitmapTest {
    private class Socket(val request: Request, val listener: WebSocketListener) : WebSocket {
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = true
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
        fun receive(vararg parts: ByteArray) = listener.onMessage(this, parts.fold(ByteArray(0)) { a, b -> a + b }.toByteString())
    }

    private fun be16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun be32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun lp(s: String) = byteArrayOf(s.length.toByte()) + s.toByteArray()
    private fun rect(x: Int, y: Int, w: Int, h: Int, e: Int) = be16(x) + be16(y) + be16(w) + be16(h) + be32(e)

    @Test fun consecutiveShrinksAndAGrowKeepTheBitmapAtTheDecodedSize() {
        var socket: Socket? = null
        val state = MutableStateFlow(RemoteDesktopState())
        val device = MeshDevice("node//amt", "mesh//group", "Workstation", conn = 4, rights = MeshRights.FULL, agentId = 3, mtype = 2,
            intelAmt = IntelAmtInfo(state = 2, version = "16.1.25", sku = 16392, tls = 0, user = "admin"))
        val session = AmtDesktopSession(
            socketFactory = { request, listener -> Socket(request, listener).also { socket = it } },
            state = state, authCookie = { "synthetic-cookie" }, deviceAccess = { AmtDeviceAccess.Current(device) }, features2 = { 0L },
        )
        session.connect("https://meshcentral.example.com/".toHttpUrl(), device)
        val s = requireNotNull(socket)
        s.listener.onOpen(s, Response.Builder().request(s.request).protocol(Protocol.HTTP_1_1).code(101).message("Switching Protocols").build())
        val challenge = lp("Digest:0") + lp("n") + lp("auth")
        s.receive(bytes(0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
        s.receive(bytes(0x14, 0, 0, 0, 0) + le32(1) + bytes(4))
        s.receive(bytes(0x14, 1, 0, 0, 4) + le32(challenge.size) + challenge)
        s.receive(bytes(0x14, 0, 0, 0, 4) + le32(0))
        s.receive(bytes(0x41, 0, 0, 0, 0, 0, 0, 0) + "RFB 003.008\n".toByteArray())
        s.receive(bytes(1, 1))
        s.receive(bytes(0, 0, 0, 0))
        s.receive(be16(64) + be16(32) + bytes(16, 16, 0, 1) + be16(31) + be16(63) + be16(31) + bytes(11, 5, 0, 0, 0, 0) + be32(0))
        val red = bytes(1, 0x00, 0xF8)
        val tile = bytes(0) + bytes(red.size, 0, red.size.inv() and 0xff, 0xff) + red
        s.receive(bytes(0, 0) + be16(3), rect(0, 0, 1024, 768, -223), rect(0, 0, 640, 480, -223),
            rect(600, 440, 64, 64, 16) + be32(tile.size) + tile)
        assertEquals(ConnectionState.Connected, state.value.connectionState)
        val bitmap = requireNotNull(state.value.framebuffer)
        assertEquals(640 to 480, bitmap.width to bitmap.height)
        assertEquals(0xFFFF0000.toInt(), bitmap.getPixel(639, 479))
        s.receive(bytes(0, 0) + be16(1), rect(0, 0, 800, 600, -223))
        assertEquals(800 to 600, state.value.framebuffer!!.width to state.value.framebuffer!!.height)
        session.disconnect()
        assertEquals(0, session.retainedPixels)
    }
}
