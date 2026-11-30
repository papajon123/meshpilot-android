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

/** Progress of one Intel AMT KVM WebSocket, as the session reports it to the user. */
enum class AmtConnectionPhase { Opening, Redirecting, Authenticating, StartingKvm, Negotiating, Streaming }

/** How an Intel AMT KVM WebSocket ended. */
sealed interface AmtConnectionEnd {
    /** The relay closed before Intel AMT sent anything: the server could not route to it. */
    data object NoRoute : AmtConnectionEnd
    /** The server refused the WebSocket session itself (expired or rejected sign-in). */
    data object SessionRejected : AmtConnectionEnd
    data class Protocol(val failure: AmtFailure) : AmtConnectionEnd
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
 */
class AmtKvmConnection(
    private val socketFactory: WebSocket.Factory,
    private val frame: AmtFrame,
    private val listener: Listener,
    private val handshake: AmtRedirectionHandshake = AmtRedirectionHandshake(),
) {
    interface Listener {
        fun onPhase(phase: AmtConnectionPhase)
        fun onRecording()
        fun onScreen(width: Int, height: Int)
        fun onFrame()
        fun onEnded(end: AmtConnectionEnd)
    }

    private val decoder = AmtRfbDecoder(frame)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var ended = false
    @Volatile private var paused = false
    @Volatile var receivedData = false
        private set
    @Volatile var streaming = false
        private set

    fun open(url: String) {
        check(socket == null) { "Already opened" }
        listener.onPhase(AmtConnectionPhase.Opening)
        socket = socketFactory.newWebSocket(Request.Builder().url(url).build(), Callbacks())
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

    fun close() {
        if (ended) return
        ended = true
        socket?.close(NORMAL_CLOSURE, null)
        socket = null
        synchronized(decoder) { decoder.close() }
        listener.onEnded(AmtConnectionEnd.Closed)
    }

    private fun end(value: AmtConnectionEnd) {
        if (ended) return
        ended = true
        socket?.cancel()
        socket = null
        synchronized(decoder) { decoder.close() }
        listener.onEnded(value)
    }

    private inner class Callbacks : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (ended || webSocket !== socket) return
            listener.onPhase(AmtConnectionPhase.Redirecting)
            webSocket.send(handshake.start().toByteString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (ended || webSocket !== socket) return
            // PerformWSRelayAuth reports a refused session as `{action:'close', cause, msg}`.
            val action = runCatching { JSONObject(text).optString("action") }.getOrNull()
            if (action == "close") end(AmtConnectionEnd.SessionRejected)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (ended || webSocket !== socket) return
            receivedData = true
            try {
                synchronized(decoder) { handle(webSocket, bytes.toByteArray()) }
            } catch (error: AmtProtocolException) {
                end(AmtConnectionEnd.Protocol(error.failure))
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
            onClosed(webSocket, code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (ended || webSocket !== socket) return
            end(closedEnd(null))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (ended || webSocket !== socket) return
            end(if (response?.code == 401 || response?.code == 403) AmtConnectionEnd.SessionRejected else closedEnd(t))
        }
    }

    private fun closedEnd(error: Throwable?): AmtConnectionEnd = when {
        streaming -> AmtConnectionEnd.Lost(error)
        !receivedData && error == null -> AmtConnectionEnd.NoRoute
        handshake.phase == AmtRedirectionHandshake.Phase.Streaming -> AmtConnectionEnd.Protocol(AmtFailure.KvmRefused)
        handshake.phase == AmtRedirectionHandshake.Phase.AwaitAuthResult ||
            handshake.phase == AmtRedirectionHandshake.Phase.AwaitChallenge -> AmtConnectionEnd.Protocol(AmtFailure.AuthenticationRejected)
        error != null -> AmtConnectionEnd.Lost(error)
        else -> AmtConnectionEnd.NoRoute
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
