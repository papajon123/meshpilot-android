package ru.papajon.meshcentralmobile.mesh.files

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.session.RelayConnection
import ru.papajon.meshcentralmobile.mesh.session.RelayFrame
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
import ru.papajon.meshcentralmobile.mesh.session.RelayProtocol
import ru.papajon.meshcentralmobile.mesh.session.RelayStatus

/**
 * An agent files relay that the computer refuses, with the orders of events ManagedRelayConnection
 * allows: the refusal can be published while the first command is being sent, and the frame stream
 * is cancelled before the refusal is published. Once ended, close() keeps the published end state.
 */
internal class RefusingRelay(private val refuseOnFirstSend: Boolean = false) : RelayConnection {
    override val protocol = RelayProtocol.AgentFiles
    override val state = MutableStateFlow(RelayStatus())
    val input = Channel<RelayFrame>(16)
    val sent = Channel<ByteArray>(16)
    override val incoming = input.receiveAsFlow()
    @Volatile private var ended = false

    override fun connect() { state.value = RelayStatus(RelayPhase.Connected) }
    override fun sendText(value: String): Boolean = error("Agent files use binary frames")
    override fun sendBinary(value: ByteArray): Boolean {
        if (ended) return false
        if (refuseOnFirstSend) { refuse(); return false }
        return sent.trySend(value).isSuccess
    }
    override fun close() {
        input.close()
        if (!ended) { ended = true; state.value = RelayStatus(RelayPhase.Closed) }
    }

    /** The relay ends: buffered and future frames are dropped (ManagedRelayConnection.finish). */
    fun cancelFrames() { ended = true; input.cancel() }

    /** The agent's refusal reaches the relay state. */
    fun refuse() {
        ended = true
        state.value = RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_agent_refused))
    }
}
