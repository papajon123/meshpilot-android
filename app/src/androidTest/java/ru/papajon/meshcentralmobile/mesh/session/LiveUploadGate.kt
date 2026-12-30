package ru.papajon.meshcentralmobile.mesh.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * Delay delivery of one real acknowledgement. FilesController sends only one block at a time,
 * so it cannot send block two until we let that acknowledgement through. Never synthesize frames.
 */
internal class LiveUploadGate(private val relay: RelayConnection) : RelayConnection by relay {
    class Pause(val name: String) {
        @Volatile var requestId: Int? = null
        val acknowledged = CompletableDeferred<Unit>()
        val cancelSent = CompletableDeferred<Unit>()
    }

    @Volatile var pause: Pause? = null

    override fun sendText(value: String): Boolean {
        val current = pause ?: return relay.sendText(value)
        val command = JSONObject(value)
        if (command.optString("action") == "upload" && command.optString("name") == current.name) {
            current.requestId = command.getInt("reqid")
        }
        val sent = relay.sendText(value)
        if (sent && command.optString("action") == "uploadcancel" && command.getInt("reqid") == current.requestId) {
            current.cancelSent.complete(Unit)
        }
        return sent
    }

    override val incoming = relay.incoming.onEach { frame ->
        val current = pause ?: return@onEach
        val requestId = current.requestId ?: return@onEach
        val raw = when (frame) {
            is RelayFrame.Text -> frame.value
            is RelayFrame.Binary -> frame.value.toString(Charsets.UTF_8)
        }
        if (!raw.startsWith("{")) return@onEach
        val reply = JSONObject(raw)
        if (reply.optString("action") == "uploadack" && reply.optInt("reqid", -1) == requestId) {
            current.acknowledged.complete(Unit)
            // Closing the relay instead cancels this collector through the controller's state job.
            withTimeout(30_000) { current.cancelSent.await() }
        }
    }
}
