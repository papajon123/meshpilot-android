// SPDX-License-Identifier: Apache-2.0
// MeshCentral protocol adaptation (Ylian Saint-Hilaire and contributors).
// Modified for Kotlin/Android; see NOTICE and docs/PROTOCOL.md.
package ru.papajon.meshcentralmobile.mesh.amt

import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Progress of one Intel AMT KVM WebSocket, as the session reports it to the user. */
enum class AmtConnectionPhase { Opening, Redirecting, Authenticating, StartingKvm, Negotiating, Streaming }

/** How an Intel AMT KVM WebSocket ended. */
sealed interface AmtConnectionEnd {
    /**
     * The relay closed before Intel AMT answered StartRedirectionSession. Either the server could not
     * route to Intel AMT, or Intel AMT refused the session: the server's interceptor
     * (`interceptor.js`, `processAmtDataEx`) forwards only a successful start reply, so BUSY and
     * UNSUPPORTED arrive as zero bytes followed by a closed relay. The two cannot be told apart.
     */
    data object NoRouteOrRefused : AmtConnectionEnd
    /** Intel AMT did not finish the handshake and RFB negotiation within the deadline. */
    data object Timeout : AmtConnectionEnd
    /** The server refused the WebSocket session itself (expired or rejected sign-in). */
    data object SessionRejected : AmtConnectionEnd
    /**
     * The WebSocket never opened: DNS, TCP or TLS failed, including a rejected or changed server
     * certificate. The typed error is kept so the app's certificate handling sees it; this is not the
     * "relay closed without Intel AMT data" case and is never retried.
     */
    data class ConnectFailed(val error: Throwable, val httpCode: Int?) : AmtConnectionEnd
    /** Intel AMT answered with an explicit refusal or data the client cannot accept. */
    data class Protocol(val failure: AmtFailure) : AmtConnectionEnd
    /** The connection failed or closed during sign-in or KVM start, without an explicit refusal. */
    data class Interrupted(val error: Throwable?) : AmtConnectionEnd
    /** The WebSocket failed or closed after the desktop was shown. */
    data class Lost(val error: Throwable?) : AmtConnectionEnd
    data object Closed : AmtConnectionEnd
}

/**
 * One MeshCentral `webrelay.ashx?p=2` WebSocket carrying an Intel AMT KVM session.
 *
 * The URL follows MeshCentral 1.3.2 `amt-redir-ws-0.1.0.js` `Start()` as the web panel calls it
 * (`connectDesktop`, `contype == 2`): `host` is the device node id, `port` 16994 (16995 with TLS),
 * `serverauth=1` asks the server to authenticate to Intel AMT, and `auth` is the user's
 * server-issued authcookie. Inbound data is decoded on OkHttp's reader thread; callbacks run there.
 *
 * A healthy WebSocket can keep answering pings while Intel AMT makes no progress, so the
 * redirection handshake and RFB negotiation share one deadline. [open] and [close] are atomic: a
 * connection closed before or during [open] cancels the socket it created and reports nothing.
 */
class AmtKvmConnection(
    private val socketFactory: WebSocket.Factory,
    private val frame: AmtFrame,
    private val listener: Listener,
    private val handshake: AmtRedirectionHandshake = AmtRedirectionHandshake(),
    private val negotiationTimeoutMillis: Long = NEGOTIATION_TIMEOUT_MILLIS,
    private val scheduler: ScheduledExecutorService = DEADLINES,
) {
    interface Listener {
        fun onPhase(phase: AmtConnectionPhase)
        fun onRecording()
        fun onScreen(width: Int, height: Int)
        fun onFrame()
        fun onEnded(end: AmtConnectionEnd)
    }

    private val lock = Any()
    private val decoder = AmtRfbDecoder(frame)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var ended = false
    @Volatile private var opened = false
    /** onOpen was delivered: the relay WebSocket to the server was established. */
    @Volatile private var relayOpened = false
    @Volatile private var paused = false
    private var deadline: ScheduledFuture<*>? = null
    @Volatile var receivedData = false
        private set
    @Volatile var streaming = false
        private set

    fun open(url: String) {
        synchronized(lock) {
            check(!opened) { "Already opened" }
            opened = true
            if (ended) return
        }
        listener.onPhase(AmtConnectionPhase.Opening)
        val created = socketFactory.newWebSocket(Request.Builder().url(url).build(), Callbacks())
        synchronized(lock) {
            if (ended) {
                // Closed while the socket was being created: its owner has already discarded us.
                created.cancel()
                return
            }
            socket = created
            deadline = scheduler.schedule({ if (!streaming) end(AmtConnectionEnd.Timeout) }, negotiationTimeoutMillis, TimeUnit.MILLISECONDS)
        }
    }

    /** Sends an RFB client message once the desktop is negotiated. */
    fun send(bytes: ByteArray): Boolean = streaming && !ended && socket?.send(bytes.toByteString()) == true

    /** While paused no FramebufferUpdateRequest is sent, so Intel AMT stops sending the screen. */
    fun setPaused(value: Boolean) {
        val resumed = paused && !value
        paused = value
        if (resumed) requestFull()
    }

    fun requestFull(): Boolean = frame.width > 0 && send(AmtInputEncoder.updateRequest(frame.width, frame.height, incremental = false))

    /** Ends the session on the owner's request; reports [AmtConnectionEnd.Closed] once. */
    fun close() {
        val previous = synchronized(lock) {
            if (ended) return
            ended = true
            deadline?.cancel(false)
            socket.also { socket = null }
        }
        previous?.close(NORMAL_CLOSURE, null)
        releaseDecoder()
        listener.onEnded(AmtConnectionEnd.Closed)
    }

    private fun end(value: AmtConnectionEnd) {
        val previous = synchronized(lock) {
            if (ended) return
            ended = true
            deadline?.cancel(false)
            socket.also { socket = null }
        }
        previous?.cancel()
        releaseDecoder()
        listener.onEnded(value)
    }

    private fun releaseDecoder() {
        // A frame being decoded on the reader thread finishes first; the inflater is then released.
        synchronized(decoder) { decoder.close() }
    }

    /** Each connection owns exactly one socket, so only the end of the connection matters. */
    @Suppress("UNUSED_PARAMETER")
    private fun current(webSocket: WebSocket) = !ended

    private inner class Callbacks : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // onOpen can race with the assignment after newWebSocket returns; adopt the socket here.
            synchronized(lock) {
                if (ended) { webSocket.cancel(); return }
                socket = webSocket
                relayOpened = true
            }
            listener.onPhase(AmtConnectionPhase.Redirecting)
            webSocket.send(handshake.start().toByteString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!current(webSocket)) return
            // PerformWSRelayAuth reports a refused session as `{action:'close', cause, msg}`.
            val action = runCatching { JSONObject(text).optString("action") }.getOrNull()
            if (action == "close") end(AmtConnectionEnd.SessionRejected)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!current(webSocket)) return
            receivedData = true
            try {
                synchronized(decoder) { if (!ended) handle(webSocket, bytes.toByteArray()) }
            } catch (error: AmtProtocolException) {
                end(AmtConnectionEnd.Protocol(error.failure))
            } catch (error: RuntimeException) {
                // Never let a decoding or drawing failure escape OkHttp's reader thread.
                end(AmtConnectionEnd.Protocol(AmtFailure.Protocol))
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
            onClosed(webSocket, code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!current(webSocket)) return
            end(closedEnd(null))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!current(webSocket)) return
            end(when {
                response?.code == 401 || response?.code == 403 -> AmtConnectionEnd.SessionRejected
                !relayOpened -> AmtConnectionEnd.ConnectFailed(t, response?.code)
                else -> closedEnd(t)
            })
        }
    }

    /** Only an explicit Intel AMT message proves a refusal; a closed or failed transport does not. */
    internal fun closedEnd(error: Throwable?): AmtConnectionEnd = when {
        streaming -> AmtConnectionEnd.Lost(error)
        handshake.phase == AmtRedirectionHandshake.Phase.AwaitStartReply ->
            if (error != null && receivedData) AmtConnectionEnd.Interrupted(error) else AmtConnectionEnd.NoRouteOrRefused
        handshake.phase == AmtRedirectionHandshake.Phase.Streaming && error == null -> AmtConnectionEnd.Protocol(AmtFailure.KvmRefused)
        else -> AmtConnectionEnd.Interrupted(error)
    }

    private fun handle(webSocket: WebSocket, bytes: ByteArray) {
        if (handshake.phase != AmtRedirectionHandshake.Phase.Streaming) {
            for (step in handshake.receive(bytes)) {
                when (step) {
                    is AmtRedirectionHandshake.Step.Send -> webSocket.send(step.bytes.toByteString())
                    AmtRedirectionHandshake.Step.Recording -> listener.onRecording()
                    is AmtRedirectionHandshake.Step.Streaming -> {
                        listener.onPhase(AmtConnectionPhase.Negotiating)
                        if (step.rfb.isNotEmpty()) rfb(webSocket, step.rfb)
                    }
                }
            }
            when (handshake.phase) {
                AmtRedirectionHandshake.Phase.AwaitAuthQuery, AmtRedirectionHandshake.Phase.AwaitChallenge,
                AmtRedirectionHandshake.Phase.AwaitAuthResult -> listener.onPhase(AmtConnectionPhase.Authenticating)
                AmtRedirectionHandshake.Phase.AwaitKvmStart -> listener.onPhase(AmtConnectionPhase.StartingKvm)
                else -> Unit
            }
            return
        }
        rfb(webSocket, bytes)
    }

    private fun rfb(webSocket: WebSocket, bytes: ByteArray) {
        var drawn = false
        for (event in decoder.receive(bytes)) {
            when (event) {
                is AmtRfbDecoder.Event.Send -> webSocket.send(event.bytes.toByteString())
                is AmtRfbDecoder.Event.Ready -> {
                    streaming = true
                    synchronized(lock) { deadline?.cancel(false) }
                    listener.onPhase(AmtConnectionPhase.Streaming)
                    listener.onScreen(event.width, event.height)
                }
                is AmtRfbDecoder.Event.Resized -> listener.onScreen(event.width, event.height)
                AmtRfbDecoder.Event.FrameComplete -> {
                    drawn = true
                    // Upstream asks for the next incremental update as soon as one is drawn.
                    if (!paused) webSocket.send(AmtInputEncoder.updateRequest(frame.width, frame.height).toByteString())
                }
                AmtRfbDecoder.Event.Bell -> Unit
            }
        }
        if (drawn) listener.onFrame()
    }

    companion object {
        private const val NORMAL_CLOSURE = 1000
        /** Covers routing, the digest exchange, KVM start and RFB negotiation. */
        const val NEGOTIATION_TIMEOUT_MILLIS = 45_000L

        private val DEADLINES: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "amt-deadline").apply { isDaemon = true }
        }

        /** `wss://<server>/<domain>/webrelay.ashx?p=2&host=<nodeid>&port=&tls=&serverauth=1&auth=`. */
        fun url(baseUrl: HttpUrl, nodeId: String, port: Int, tls: Int, authCookie: String, tls1Only: Boolean = false): String {
            val builder = baseUrl.newBuilder()
                .encodedPath(baseUrl.encodedPath.trimEnd('/') + "/webrelay.ashx")
                .query(null)
                .addQueryParameter("p", "2")
                .addQueryParameter("host", nodeId)
                .addQueryParameter("port", port.toString())
                .addQueryParameter("tls", tls.toString())
            if (tls1Only) builder.addQueryParameter("tls1only", "1")
            builder.addQueryParameter("serverauth", "1").addQueryParameter("auth", authCookie)
            val http = builder.build().toString()
            return if (baseUrl.isHttps) "wss://" + http.removePrefix("https://") else "ws://" + http.removePrefix("http://")
        }
    }
}
