package ru.papajon.meshcentralmobile.mesh

import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class StylusRelayInputTest {
    @Test fun inputSuppressionReleasesEveryOwnedPenButtonOnTheSameSocket() = withRelay { relay, _, packets ->
        for (button in MouseButton.entries) assertTrue(relay.sendMouseButton(10, 20, button, true))
        repeat(3) { assertNotNull(packets.poll(3, TimeUnit.SECONDS)) }
        assertTrue(relay.sendMouseMove(100, 200))
        assertEquals("0002000a0000006400c8", packets.poll(3, TimeUnit.SECONDS))
        relay.setInputSuppressed(true)
        val releases = (1..3).map { packets.poll(3, TimeUnit.SECONDS) }.toSet()
        assertEquals(setOf("0002000a0004006400c8", "0002000a0010006400c8", "0002000a0040006400c8"), releases)
        assertFalse(relay.sendMouseButton(999, 999, MouseButton.Left, false))
        assertFalse(relay.sendMouseButton(999, 999, MouseButton.Left, true))
        assertNull(packets.poll(100, TimeUnit.MILLISECONDS))
    }

    /** The agent's input lock blocks the person at the computer; this viewer keeps its buttons and input (issue 62). */
    @Test fun computerUserLockKeepsHeldButtonAndStillSendsClicks() = withRelay { relay, socket, packets ->
        assertTrue(relay.sendMouseButton(10, 20, MouseButton.Left, true))
        assertEquals("0002000a0002000a0014", packets.poll(3, TimeUnit.SECONDS))
        socket.send(byteArrayOf(0, 87, 0, 5, 1).toByteString())
        val deadline = System.currentTimeMillis() + 3000
        while (!relay.desktopState.value.inputLocked && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(relay.desktopState.value.inputLocked)
        assertTrue(relay.desktopState.value.inputEnabled)
        assertNull(packets.poll(200, TimeUnit.MILLISECONDS))
        assertTrue(relay.sendMouseButton(10, 20, MouseButton.Left, false))
        assertEquals("0002000a0004000a0014", packets.poll(3, TimeUnit.SECONDS))
        assertTrue(relay.sendMouseClick(30, 40, MouseButton.Left))
        assertEquals("0002000a0002001e0028", packets.poll(3, TimeUnit.SECONDS))
        assertEquals("0002000a0004001e0028", packets.poll(3, TimeUnit.SECONDS))
    }

    @Test fun backgroundPauseReleasesPenBeforePausingStream() = withRelay { relay, _, packets ->
        assertTrue(relay.sendMouseButton(10, 20, MouseButton.Right, true))
        assertEquals("0002000a0008000a0014", packets.poll(3, TimeUnit.SECONDS))
        assertTrue(relay.setPaused(true))
        assertEquals("0002000a0010000a0014", packets.poll(3, TimeUnit.SECONDS))
    }

    /** The pointer sheet's Double click button and a double tap's second tap (issue 61). */
    @Test fun doubleClickSendsFullClicksBeforeTheMarker() = withRelay { relay, _, packets ->
        val down = "0002000a0002006400c8"; val up = "0002000a0004006400c8"; val marker = "0002000a0088006400c8"
        assertTrue(relay.sendDoubleClick(100, 200))
        assertEquals(listOf(down, up, down, marker, up), (1..5).map { packets.poll(3, TimeUnit.SECONDS) })
        // A paired second tap goes to the first tap's point, wherever the finger landed.
        assertEquals(100 to 200, relay.sendMouseSecondClick(103, 202, first = 100 to 200))
        assertEquals(listOf(down, marker, up), (1..3).map { packets.poll(3, TimeUnit.SECONDS) })
        // An unpaired one is an ordinary click where it landed.
        assertEquals(10 to 20, relay.sendMouseSecondClick(10, 20, first = null))
        assertEquals(listOf("0002000a0002000a0014", "0002000a0004000a0014"), (1..2).map { packets.poll(3, TimeUnit.SECONDS) })
        assertNull(packets.poll(100, TimeUnit.MILLISECONDS))
    }

    private fun withRelay(check: (MeshDesktopRelay, WebSocket, LinkedBlockingQueue<String>) -> Unit) {
        val server = MockWebServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val http = OkHttpClient()
        val relay = MeshDesktopRelay(http, scope, sendControlMessage = { true })
        val packets = LinkedBlockingQueue<String>()
        val sockets = LinkedBlockingQueue<WebSocket>()
        val computer = MeshDevice("node//stylus", "mesh//fixture", "Stylus fixture", agentId = 3, conn = 1, rights = 8)
        try {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { sockets.offer(webSocket); webSocket.send("c") }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text == "2") webSocket.send(byteArrayOf(0, 7, 0, 8, 3, 32, 2, 88).toByteString())
                }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (bytes.size >= 4 && bytes[1].toInt() == 2) packets.offer(bytes.hex())
                }
            }))
            server.start()
            relay.connect(server.url("/"), computer)
            val socket = requireNotNull(sockets.poll(3, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 5000
            while (!relay.desktopState.value.inputEnabled && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertTrue(relay.desktopState.value.inputEnabled)
            check(relay, socket, packets)
        } finally {
            relay.disconnect(); scope.cancel()
            http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll(); server.shutdown()
        }
    }
}
