package ru.papajon.meshcentralmobile.mesh.amt

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.be16
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.bytes
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.pixel

/**
 * A fake MeshCentral `webrelay.ashx?p=2` that plays Intel AMT behind the server's interceptor:
 * the redirection handshake, RFB negotiation and a few frames, over a real WebSocket.
 */
class AmtKvmConnectionTest {
    private val server = MockWebServer()
    private val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()

    @After fun tearDown() {
        client.dispatcher.executorService.shutdown()
        server.shutdown()
    }

    /** The fake AMT: records every client message and replies by script. */
    private inner class FakeAmt(private val script: FakeAmt.(ByteArray) -> Unit) : WebSocketListener() {
        val received = LinkedBlockingQueue<ByteArray>()
        lateinit var socket: WebSocket
        var index = 0
        override fun onOpen(webSocket: WebSocket, response: Response) { socket = webSocket }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val message = bytes.toByteArray()
            received += message
            script(message)
            index++
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        fun send(vararg parts: ByteArray) { socket.send(parts.fold(ByteArray(0)) { a, b -> a + b }.toByteString()) }
        fun next(): ByteArray = requireNotNull(received.poll(5, TimeUnit.SECONDS)) { "No client message" }
    }

    private class Recorder : AmtKvmConnection.Listener {
        val phases = CopyOnWriteArrayList<AmtConnectionPhase>()
        val screens = CopyOnWriteArrayList<Pair<Int, Int>>()
        val frames = LinkedBlockingQueue<Unit>()
        val ended = LinkedBlockingQueue<AmtConnectionEnd>()
        @Volatile var recorded = false
        override fun onPhase(phase: AmtConnectionPhase) { phases += phase }
        override fun onRecording() { recorded = true }
        override fun onScreen(width: Int, height: Int) { screens += width to height }
        override fun onFrame() { frames += Unit }
        override fun onEnded(end: AmtConnectionEnd) { ended += end }
    }

    private fun open(fake: WebSocketListener, recorder: Recorder, frame: AmtFrame = AmtFrame()): AmtKvmConnection {
        server.enqueue(MockResponse().withWebSocketUpgrade(fake))
        server.start()
        val base = server.url("/")
        val connection = AmtKvmConnection(client, frame, recorder, AmtRedirectionHandshake(AmtTestWire.fixedRandom()))
        connection.open(AmtKvmConnection.url(base, "node//fixture", 16994, 0, "synthetic-cookie"))
        return connection
    }

    @Test fun handshakeAndFramesOverAFakeRelay() {
        val red = 0xF800
        val fake = FakeAmt { message ->
            when (index) {
                0 -> send(bytes(0xF0), AmtTestWire.startReply) // recording marker, then StartRedirectionSessionReply
                1 -> send(AmtTestWire.authQueryReply)
                2 -> send(AmtTestWire.digestChallenge())
                3 -> send(AmtTestWire.authSuccess)
                // KVM start reply and the RFB version arrive in one WebSocket frame, as upstream allows.
                4 -> send(AmtTestWire.kvmStartReply, AmtTestWire.rfbVersion)
                5 -> send(AmtTestWire.securityTypes)
                6 -> send(AmtTestWire.securityOk)
                7 -> send(AmtTestWire.serverInit(64, 32))
                // 8 = SetEncodings, 9 = first full FramebufferUpdateRequest.
                9 -> send(AmtTestWire.updateHeader(2), AmtTestWire.zrleStored(0, 0, 32, 32, bytes(1) + pixel(red)),
                    AmtTestWire.rect(32, 0, 1, 1, 0), pixel(0xFFFF))
                10 -> send(AmtTestWire.updateHeader(1), AmtTestWire.rect(0, 0, 80, 40, -223))
                else -> Unit
            }
        }
        val recorder = Recorder()
        val frame = AmtFrame()
        val connection = open(fake, recorder, frame)

        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        val url = request.requestUrl!!
        assertEquals("/webrelay.ashx", url.encodedPath)
        assertEquals(mapOf("p" to "2", "host" to "node//fixture", "port" to "16994", "tls" to "0", "serverauth" to "1", "auth" to "synthetic-cookie"),
            url.queryParameterNames.associateWith { url.queryParameter(it) })

        assertArrayEquals(AmtRedirectionHandshake.START_KVM, fake.next())
        assertArrayEquals(AmtRedirectionHandshake.AUTH_QUERY, fake.next())
        assertEquals("*", String(fake.next(), 10, 1)) // initial digest for the placeholder account
        assertEquals(4, fake.next()[4].toInt())       // digest response
        assertArrayEquals(AmtRedirectionHandshake.KVM_START, fake.next())
        assertArrayEquals("RFB 003.008\n".toByteArray(), fake.next())
        assertArrayEquals(bytes(1), fake.next())
        assertArrayEquals(bytes(1), fake.next())
        assertEquals(2, fake.next()[0].toInt())       // SetEncodings
        assertArrayEquals(bytes(3, 0) + be16(0) + be16(0) + be16(64) + be16(32), fake.next())

        assertNotNull(recorder.frames.poll(5, TimeUnit.SECONDS))
        assertEquals(0xFFFF0000.toInt(), frame.pixel(31, 31))
        assertEquals(0xFFFFFFFF.toInt(), frame.pixel(32, 0))
        // After a drawn frame the client asks for the next incremental update.
        assertArrayEquals(bytes(3, 1) + be16(0) + be16(0) + be16(64) + be16(32), fake.next())
        // DesktopSize: a full-screen request at the new size, then the incremental one.
        assertArrayEquals(bytes(3, 0) + be16(0) + be16(0) + be16(80) + be16(40), fake.next())
        assertArrayEquals(bytes(3, 1) + be16(0) + be16(0) + be16(80) + be16(40), fake.next())
        assertEquals(listOf(64 to 32, 80 to 40), recorder.screens.toList())
        assertTrue(recorder.recorded)
        assertTrue(connection.streaming)
        assertEquals(AmtConnectionPhase.Opening, recorder.phases.first())
        assertTrue(AmtConnectionPhase.Authenticating in recorder.phases && AmtConnectionPhase.Streaming in recorder.phases)

        // Input reaches the fake AMT as RFB events; paused sessions stop asking for frames.
        assertTrue(connection.send(AmtInputEncoder.key(AmtKeysyms.ESCAPE, true)))
        assertArrayEquals(AmtInputEncoder.key(AmtKeysyms.ESCAPE, true), fake.next())
        connection.close()
        assertEquals(AmtConnectionEnd.Closed, recorder.ended.poll(5, TimeUnit.SECONDS))
    }

    @Test fun relayClosingWithoutDataMeansNoRouteOrRefusal() {
        val fake = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { webSocket.close(1000, null) }
        }
        val recorder = Recorder()
        open(fake, recorder)
        assertEquals(AmtConnectionEnd.NoRouteOrRefused, recorder.ended.poll(5, TimeUnit.SECONDS))
    }

    @Test fun rejectedAccountEndsTheSessionWithAReason() {
        val fake = FakeAmt {
            when (index) {
                0 -> send(AmtTestWire.startReply)
                1 -> send(AmtTestWire.authQueryReply)
                2 -> send(AmtTestWire.digestChallenge())
                3 -> send(AmtTestWire.digestChallenge(nonce = "second")) // Intel AMT rejected the server's digest
                else -> Unit
            }
        }
        val recorder = Recorder()
        val connection = open(fake, recorder)
        assertEquals(AmtConnectionEnd.Protocol(AmtFailure.AuthenticationRejected), recorder.ended.poll(5, TimeUnit.SECONDS))
        assertTrue(!connection.send(bytes(4, 1, 0, 0, 0, 0, 0, 0x61)))
    }

    @Test fun refusedServerSessionIsReported() {
        val fake = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"action":"close","cause":"noauth","msg":"noauth-2b"}""")
                webSocket.close(1000, null)
            }
        }
        val recorder = Recorder()
        open(fake, recorder)
        assertEquals(AmtConnectionEnd.SessionRejected, recorder.ended.poll(5, TimeUnit.SECONDS))
    }

    @Test fun aStalledHandshakeEndsAtTheDeadline() {
        // The socket stays healthy, but Intel AMT never answers StartRedirectionSession.
        val fake = object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = Unit
        }
        val recorder = Recorder()
        server.enqueue(MockResponse().withWebSocketUpgrade(fake))
        server.start()
        val connection = AmtKvmConnection(client, AmtFrame(), recorder, AmtRedirectionHandshake(), negotiationTimeoutMillis = 300)
        connection.open(AmtKvmConnection.url(server.url("/"), "node//fixture", 16994, 0, "synthetic-cookie"))
        assertEquals(AmtConnectionEnd.Timeout, recorder.ended.poll(5, TimeUnit.SECONDS))
        assertTrue(!connection.streaming)
    }

    @Test fun refusalSwallowedByTheServerInterceptorIsNotCalledNoRoute() {
        // interceptor.js forwards only a successful start reply: BUSY is zero bytes, then the relay closes.
        // The recording marker can precede it; the result must still name both possibilities.
        val fake = FakeAmt { if (index == 0) { send(bytes(0xF0)); socket.close(1000, null) } }
        val recorder = Recorder()
        open(fake, recorder)
        assertEquals(AmtConnectionEnd.NoRouteOrRefused, recorder.ended.poll(5, TimeUnit.SECONDS))
        assertTrue(recorder.recorded)
    }

    @Test fun transportFailureDuringSignInIsNotACredentialRejection() {
        val fake = FakeAmt {
            when (index) {
                0 -> send(AmtTestWire.startReply)
                1 -> send(AmtTestWire.authQueryReply)
                2 -> socket.cancel() // the relay drops while the challenge is awaited
                else -> Unit
            }
        }
        val recorder = Recorder()
        open(fake, recorder)
        val end = recorder.ended.poll(5, TimeUnit.SECONDS)
        assertTrue("$end", end is AmtConnectionEnd.Interrupted)
    }

    @Test fun closingBeforeTheSocketExistsCancelsTheLateSocket() {
        val cancelled = CopyOnWriteArrayList<Boolean>()
        val recorder = Recorder()
        lateinit var connection: AmtKvmConnection
        // The owner closes while newWebSocket is still running, as a retry racing a user Close would.
        val factory = WebSocket.Factory { request, listener ->
            connection.close()
            val real = client.newWebSocket(request, listener)
            object : WebSocket by real {
                override fun cancel() { cancelled += true; real.cancel() }
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        server.start()
        connection = AmtKvmConnection(factory, AmtFrame(), recorder)
        connection.open(AmtKvmConnection.url(server.url("/"), "node//fixture", 16994, 0, "synthetic-cookie"))
        assertEquals(AmtConnectionEnd.Closed, recorder.ended.poll(5, TimeUnit.SECONDS))
        assertEquals(listOf(true), cancelled.toList())
        assertEquals(null, recorder.ended.poll(300, TimeUnit.MILLISECONDS))
    }
}
