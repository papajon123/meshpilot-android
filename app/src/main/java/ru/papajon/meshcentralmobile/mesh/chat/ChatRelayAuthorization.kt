package ru.papajon.meshcentralmobile.mesh.chat

import kotlinx.coroutines.CompletableDeferred
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent
import ru.papajon.meshcentralmobile.mesh.MeshControlMessages
import ru.papajon.meshcentralmobile.mesh.MeshControlParser
import ru.papajon.meshcentralmobile.mesh.control.ControlFrameDecoder

internal sealed interface ChatRelayAuthorization {
    data class Cookie(val value: String) : ChatRelayAuthorization
    data class SignInRequired(val rejection: MeshControlEvent.Close) : ChatRelayAuthorization
}

/** Issue the IP-bound relay cookie on a fresh socket without replacing the main control channel. */
internal suspend fun readChatRelayAuthorization(
    factory: WebSocket.Factory, request: Request, owner: String,
): ChatRelayAuthorization? {
    val result = CompletableDeferred<ChatRelayAuthorization?>()
    val socket = factory.newWebSocket(request, object : WebSocketListener() {
        private var requested = false

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = ControlFrameDecoder.decode(text) ?: return
            when (frame.optString("action")) {
                "userinfo" -> {
                    val user = MeshControlParser.parse(frame) as? MeshControlEvent.UserInfo
                    if (user?.userId != owner) result.complete(null)
                    else if (!requested) {
                        requested = webSocket.send(MeshControlMessages.authCookie().toString())
                        if (!requested) result.complete(null)
                    }
                }
                "authcookie" -> if (requested) {
                    val reply = MeshControlParser.parse(frame) as? MeshControlEvent.AuthCookie
                    result.complete(reply?.cookie?.takeIf(String::isNotBlank)?.let { ChatRelayAuthorization.Cookie(it) })
                }
                "close" -> {
                    val rejection = MeshControlParser.parse(frame) as? MeshControlEvent.Close
                    result.complete(rejection?.takeIf { it.twoFactorChallenge != null }
                        ?.let { ChatRelayAuthorization.SignInRequired(it) })
                }
                "stopped" -> result.complete(null)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            result.complete(null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            result.complete(null)
        }
    })
    return try {
        result.await()
    } finally {
        socket.cancel()
    }
}
