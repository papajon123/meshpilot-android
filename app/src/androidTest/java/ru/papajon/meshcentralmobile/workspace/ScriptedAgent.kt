package ru.papajon.meshcentralmobile.workspace

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertNotNull
import ru.papajon.meshcentralmobile.mesh.session.ManagedRelayConnection
import ru.papajon.meshcentralmobile.mesh.session.RelayCredentials
import ru.papajon.meshcentralmobile.mesh.session.RelayProtocol
import ru.papajon.meshcentralmobile.mesh.session.SessionAvailability

/**
 * The real agent relay over a scripted WebSocket: the test plays the MeshCentral relay and agent,
 * one frame at a time, so every order of events is exact and nothing waits on a clock.
 * Synthetic endpoint and cookies only.
 */
internal class ScriptedAgent(protocol: RelayProtocol) : AutoCloseable {
    // Unconfined: connect() opens the socket before it returns, so the script can start at once.
    private val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val socket = Socket()
    private lateinit var listener: WebSocketListener
    /** Everything the app sent through the relay: text frames and UTF-8 binary frames. */
    val sent = LinkedBlockingQueue<String>()

    val relay = ManagedRelayConnection(protocol, "node//scripted", object : WebSocket.Factory {
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this@ScriptedAgent.listener = listener
            return socket
        }
    }, relayScope,
        credentials = { RelayCredentials("https://meshcentral.example.com/".toHttpUrl(), "synthetic-cookie", "synthetic-relay") },
        validSession = { true }, availability = { SessionAvailability.Available }, sendControl = { true }, onFinished = {})

    /** The relay pairs the tunnel and the agent accepts the protocol: the session is Connected. */
    fun start() {
        listener.onOpen(socket, Response.Builder().request(socket.request()).protocol(Protocol.HTTP_1_1)
            .code(101).message("Switching Protocols").build())
        listener.onMessage(socket, "c")
    }
    fun text(value: String) = listener.onMessage(socket, value)
    fun binary(value: String) = listener.onMessage(socket, value.toByteArray().toByteString())
    /** The agent ends the tunnel; meshrelay.js closes the app's side without a status. */
    fun end() = listener.onClosing(socket, 1005, "")
    /** Waits for the app to send a message containing [part], such as the terminal size or the first listing. */
    fun awaitSent(part: String): String {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val value = sent.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS)
            assertNotNull("The app did not send $part", value)
            if (value!!.contains(part)) return value
        }
    }

    override fun close() { relay.close(); relayScope.cancel() }

    private inner class Socket : WebSocket {
        override fun request() = Request.Builder().url("https://meshcentral.example.com/meshrelay.ashx").build()
        override fun queueSize() = 0L
        override fun send(text: String): Boolean { sent.add(text); return true }
        override fun send(bytes: ByteString): Boolean { sent.add(bytes.utf8()); return true }
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
    }
}
