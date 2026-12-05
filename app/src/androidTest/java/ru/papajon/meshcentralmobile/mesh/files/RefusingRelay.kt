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
 * Used directly it is a plain agent relay; wrapped in AndroidFilesConnection, an Android phone's.
 */
internal class RefusingRelay(
    private val refuseOnFirstSend: Boolean = false,
    /** The agent asks for consent just before the first send: the relay waits and refuses that send. */
    @Volatile private var consentOnFirstSend: Boolean = false,
    /**
     * The agent asks for consent just before the first send, the relay refuses it, and this happens
     * before the controller looks at the result: consent granted, refused or timed out.
     */
    @Volatile private var consentThenOnFirstSend: (RefusingRelay.() -> Unit)? = null,
    private val waitOnConnect: Boolean = false,
) : RelayConnection {
    override val protocol = RelayProtocol.AgentFiles
    override val state = MutableStateFlow(RelayStatus())
    val input = Channel<RelayFrame>(16)
    val sent = Channel<ByteArray>(16)
    override val incoming = input.receiveAsFlow()
    @Volatile private var ended = false
    @Volatile var closeCount = 0
        private set

    override fun connect() {
        if (waitOnConnect) ask() else state.value = RelayStatus(RelayPhase.Connected)
    }
    override fun sendText(value: String): Boolean = sendBinary(value.toByteArray(Charsets.UTF_8))
    override fun sendBinary(value: ByteArray): Boolean {
        if (ended) return false
        if (refuseOnFirstSend) { refuse(); return false }
        if (consentOnFirstSend) {
            consentOnFirstSend = false
            state.value = RelayStatus(RelayPhase.Waiting, UiText.resource(R.string.consent_waiting))
        }
        consentThenOnFirstSend?.let { after ->
            consentThenOnFirstSend = null
            state.value = RelayStatus(RelayPhase.Waiting, UiText.resource(R.string.consent_waiting))
            after() // The relay has refused this send; the controller has not seen that yet.
            return false
        }
        // ManagedRelayConnection refuses sends while it waits for consent.
        if (state.value.phase == RelayPhase.Waiting) return false
        return sent.trySend(value).isSuccess
    }
    override fun close() {
        closeCount++
        input.close()
        if (!ended) { ended = true; state.value = RelayStatus(RelayPhase.Closed) }
    }

    /** The relay ends: buffered and future frames are dropped (ManagedRelayConnection.finish). */
    fun cancelFrames() { ended = true; input.cancel() }

    @Volatile private var grants = 0

    /** The agent asks for consent: the relay waits and refuses sends. */
    fun ask() { state.value = RelayStatus(RelayPhase.Waiting, UiText.resource(R.string.consent_waiting)) }

    /** The computer user grants consent: Connected again, a new value for the grant (ManagedRelayConnection). */
    fun grant() { state.value = RelayStatus(RelayPhase.Connected, consentGrants = ++grants) }

    /** The agent's refusal reaches the relay state: it ended the session before its first payload frame. */
    fun refuse(reason: UiText = UiText.resource(R.string.relay_agent_refused)) {
        ended = true
        state.value = RelayStatus(RelayPhase.Failed, reason, refused = true)
    }
}
