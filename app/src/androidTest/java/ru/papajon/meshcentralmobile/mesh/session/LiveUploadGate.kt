package ru.papajon.meshcentralmobile.mesh.session

import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import ru.papajon.meshcentralmobile.mesh.files.AgentFilesProtocol.CHUNK_SIZE

/** Hold a real ack while the independent terminal checks the disk. Never synthesize frames. */
internal class LiveUploadGate(private val relay: RelayConnection) : RelayConnection by relay {
    class Pause(val name: String, protocol: RelayProtocol) {
        // Linux Agent may keep the end of block one in stdio. Leave at least one full block unsent.
        val limit = if (protocol == RelayProtocol.AgentFiles) 2 * CHUNK_SIZE else CHUNK_SIZE
        @Volatile var requestId: Int? = null
        @Volatile var sent = 0
        @Volatile var sentAt = 0L
        val acknowledged = CompletableDeferred<Unit>()
        val cancelSent = CompletableDeferred<Unit>()
        var acknowledgedBytes = 0
        fun withinDeadline() = SystemClock.elapsedRealtime() - sentAt < 15_000
    }

    @Volatile var pause: Pause? = null
    @Volatile var closedByTest = false
        private set
    private var closedByController = false

    @Synchronized override fun close() {
        closedByController = true
        relay.close()
    }

    @Synchronized fun interrupt(current: Pause) {
        check(!closedByController && current.withinDeadline() && relay.state.value.phase == RelayPhase.Connected)
        closedByTest = true
        relay.close()
    }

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

    @Synchronized override fun sendBinary(value: ByteArray): Boolean {
        val current = pause?.takeIf { it.requestId != null } ?: return relay.sendBinary(value)
        check(value.size == CHUNK_SIZE + 1 && value.first() == 0.toByte() && current.sent < current.limit)
        current.sentAt = SystemClock.elapsedRealtime()
        return relay.sendBinary(value).also { if (it) current.sent += value.size - 1 }
    }

    @Synchronized private fun hold(current: Pause): Boolean {
        current.acknowledgedBytes += CHUNK_SIZE
        check(current.sent == current.acknowledgedBytes)
        return current.sent == current.limit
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
        if (reply.optString("action") == "uploadack" && reply.optInt("reqid", -1) == requestId && hold(current)) {
            current.acknowledged.complete(Unit)
            // Closing the relay instead cancels this collector through the controller's state job.
            withTimeout(20_000) { current.cancelSent.await() }
        }
    }
}
