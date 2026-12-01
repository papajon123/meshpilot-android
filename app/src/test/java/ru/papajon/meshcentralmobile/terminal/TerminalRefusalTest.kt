package ru.papajon.meshcentralmobile.terminal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.session.RelayConnection
import ru.papajon.meshcentralmobile.mesh.session.RelayFrame
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
import ru.papajon.meshcentralmobile.mesh.session.RelayProtocol
import ru.papajon.meshcentralmobile.mesh.session.RelayStatus

/** Issue 18: a terminal the computer ends before it ever worked is refused; its owner closes it. */
class TerminalRefusalTest {
    private val reason = UiText.literal("Failed to start remote terminal session, no shell found")

    /** Keeps its published end, as ManagedRelayConnection does: close() after an end changes nothing. */
    private class Relay(override val protocol: RelayProtocol) : RelayConnection {
        override val state = MutableStateFlow(RelayStatus())
        val frames = Channel<RelayFrame>(Channel.UNLIMITED)
        override val incoming = frames.receiveAsFlow()
        /** The computer ends the session while the terminal sends: publish this end, then reject the send. */
        var endOnSend: RelayStatus? = null
        /** The agent asks for consent just before the first send: the relay waits and refuses the send. */
        var consentOnSend = false
        /**
         * The agent asks for consent just before the first send, the relay refuses it, and [after] happens
         * before the terminal looks at the result: consent granted, refused or timed out.
         */
        var consentThen: (Relay.() -> Unit)? = null
        var sends = 0
        val sent = mutableListOf<String>()
        private var ended = false
        override fun connect() { state.value = RelayStatus(RelayPhase.Connected) }
        override fun sendText(value: String): Boolean {
            sends++
            endOnSend?.let { end(it) }
            if (consentOnSend) {
                consentOnSend = false
                state.value = RelayStatus(RelayPhase.Waiting, UiText.resource(R.string.consent_waiting))
            }
            consentThen?.let { after ->
                consentThen = null
                state.value = RelayStatus(RelayPhase.Waiting, UiText.resource(R.string.consent_waiting))
                after() // The relay has refused this send; the terminal has not seen that yet.
                return false
            }
            if (ended || state.value.phase != RelayPhase.Connected) return false
            sent += value
            return true
        }
        override fun sendBinary(value: ByteArray) = sendText("")
        private var grants = 0
        /** The agent asks for consent: the relay waits and refuses sends. */
        fun ask() { state.value = RelayStatus(RelayPhase.Waiting, UiText.resource(R.string.consent_waiting)) }
        /** The agent grants consent: Connected again, a new value for the grant (ManagedRelayConnection). */
        fun grant() { state.value = RelayStatus(RelayPhase.Connected, consentGrants = ++grants) }
        fun termsizes() = sent.filter { it.contains("termsize") }.map { JSONObject(it) }
        override fun close() = end(RelayStatus(RelayPhase.Closed))
        fun end(status: RelayStatus) {
            if (ended) return
            ended = true
            frames.cancel()
            state.value = status
        }
    }

    private fun withTerminal(protocol: RelayProtocol = RelayProtocol.AgentTerminal, block: (Relay, TerminalController) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val relay = Relay(protocol)
        val controller = TerminalController(relay, scope, inputDispatcher = Dispatchers.Unconfined, connectionFactory = { null })
        try { block(relay, controller) } finally { controller.close(); scope.cancel() }
    }

    @Test fun aRefusedEndKeepsTheComputersReasonAndMarksTheTerminalRefused() = withTerminal { relay, controller ->
        controller.connect()
        relay.end(RelayStatus(RelayPhase.Failed, reason, refused = true))
        assertEquals(RelayPhase.Failed, controller.state.value.phase)
        assertTrue(controller.state.value.refused)
        assertEquals(reason, controller.state.value.message)
    }

    @Test fun aRefusalPublishedDuringTheFirstSendIsStillARefusal() = withTerminal { relay, controller ->
        relay.endOnSend = RelayStatus(RelayPhase.Failed, reason, refused = true)
        controller.connect() // Connected: the terminal sends its size, and that send fails.
        assertEquals(1, relay.sends)
        assertEquals(RelayPhase.Failed, controller.state.value.phase)
        assertTrue(controller.state.value.refused)
        assertEquals(reason, controller.state.value.message)
    }

    @Test fun aSendFailureWithoutARefusalStaysAnOrdinaryFailure() = withTerminal { relay, controller ->
        relay.endOnSend = RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_connection_failed))
        controller.connect()
        assertFalse(controller.state.value.refused)
        assertEquals(UiText.resource(R.string.terminal_send_failed), controller.state.value.message)
        assertTrue(controller.state.value.canReconnect)
    }

    @Test fun aTerminalThatWorkedIsNotRefusedWhenItsRelayEnds() = withTerminal { relay, controller ->
        controller.connect()
        relay.frames.trySend(RelayFrame.Binary("example@pc:~$ ".toByteArray()))
        relay.end(RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_remote_closed)))
        assertFalse(controller.state.value.refused)
        assertTrue(controller.state.value.canReconnect)
        assertEquals(UiText.resource(R.string.relay_remote_closed), controller.state.value.message)
    }

    @Test fun aReconnectClearsTheRefusal() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val first = Relay(RelayProtocol.AgentTerminal)
        val second = Relay(RelayProtocol.AgentTerminal)
        val controller = TerminalController(first, scope, inputDispatcher = Dispatchers.Unconfined, connectionFactory = { second })
        try {
            controller.connect()
            first.end(RelayStatus(RelayPhase.Failed, reason, refused = true))
            assertTrue(controller.state.value.refused)
            assertTrue(controller.reconnect("Reconnected"))
            assertFalse(controller.state.value.refused)
        } finally { controller.close(); scope.cancel() }
    }

    // The agent asks for consent after the relay reported Connected, so the terminal's first send is
    // refused while the relay waits. That must not end the session before its real end arrives.

    @Test fun consentAskedAfterConnectedThenDeniedIsARefusal() = withTerminal { relay, controller ->
        relay.consentOnSend = true
        controller.connect()
        assertEquals(1, relay.sends)
        assertEquals(RelayPhase.Waiting, relay.state.value.phase) // The terminal did not close the relay.
        relay.end(RelayStatus(RelayPhase.Failed, UiText.resource(R.string.consent_denied), refused = true))
        assertTrue(controller.state.value.refused)
        assertEquals(UiText.resource(R.string.consent_denied), controller.state.value.message)
    }

    @Test fun consentAskedAfterConnectedThenTimedOutIsARefusal() = withTerminal { relay, controller ->
        relay.consentOnSend = true
        controller.connect()
        relay.end(RelayStatus(RelayPhase.Failed, UiText.resource(R.string.consent_timeout), refused = true))
        assertTrue(controller.state.value.refused)
        assertEquals(UiText.resource(R.string.consent_timeout), controller.state.value.message)
    }

    @Test fun consentAskedAfterConnectedThenGrantedSendsTheSizeAndWorks() = withTerminal { relay, controller ->
        relay.consentOnSend = true
        controller.connect()
        assertFalse(controller.state.value.ready)
        assertFalse(controller.sendInput("early input")) // Dropped while waiting; the session goes on.
        assertEquals(RelayPhase.Waiting, relay.state.value.phase)
        relay.state.value = RelayStatus(RelayPhase.Connected) // Consent granted.
        assertEquals(1, relay.sent.count { it.contains("termsize") })
        assertTrue(controller.state.value.ready)
        assertTrue(controller.sendInput("ls\r"))
    }

    // The relay refused the first send while it waited for consent, and the consent result arrived
    // before the terminal looked at the refusal. Only that result decides the session.

    @Test fun consentGrantedBeforeTheRefusedSendIsCheckedKeepsTheSessionAndSendsTheSizeOnce() = withTerminal { relay, controller ->
        // Waiting and Connected again before the state collector reads: it sees Connected, equal to the
        // status it already handled, so it never hears about consent. The size still goes out, once.
        relay.consentThen = { state.value = RelayStatus(RelayPhase.Connected) }
        controller.connect()
        assertEquals(RelayPhase.Connected, controller.state.value.phase)
        assertFalse(controller.state.value.refused)
        assertEquals(1, relay.sent.count { it.contains("termsize") })
        assertTrue(controller.state.value.ready)
        assertTrue(controller.sendInput("ls\r"))
    }

    @Test fun consentDeniedBeforeTheRefusedSendIsCheckedIsARefusal() = withTerminal { relay, controller ->
        relay.consentThen = { end(RelayStatus(RelayPhase.Failed, UiText.resource(R.string.consent_denied), refused = true)) }
        controller.connect()
        assertEquals(RelayPhase.Failed, controller.state.value.phase)
        assertTrue(controller.state.value.refused)
        assertEquals(UiText.resource(R.string.consent_denied), controller.state.value.message)
        assertTrue(relay.sent.none { it.contains("termsize") })
    }

    @Test fun consentTimedOutBeforeTheRefusedSendIsCheckedIsARefusal() = withTerminal { relay, controller ->
        relay.consentThen = { end(RelayStatus(RelayPhase.Failed, UiText.resource(R.string.consent_timeout), refused = true)) }
        controller.connect()
        assertTrue(controller.state.value.refused)
        assertEquals(UiText.resource(R.string.consent_timeout), controller.state.value.message)
    }

    @Test fun inputRefusedWhileConsentIsGrantedIsDroppedNotAnEnd() = withTerminal { relay, controller ->
        controller.connect()
        relay.consentThen = { state.value = RelayStatus(RelayPhase.Connected) }
        assertFalse(controller.sendInput("typed during the prompt"))
        assertEquals(RelayPhase.Connected, controller.state.value.phase)
        assertTrue(controller.sendInput("ls\r"))
    }

    @Test fun aRefusalAfterAWorkingTerminalReconnectedKeepsTheSession() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val first = Relay(RelayProtocol.AgentTerminal)
        val second = Relay(RelayProtocol.AgentTerminal)
        val controller = TerminalController(first, scope, inputDispatcher = Dispatchers.Unconfined, connectionFactory = { second })
        try {
            controller.connect()
            first.frames.trySend(RelayFrame.Binary("example@pc:~$ ".toByteArray()))
            first.end(RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_remote_closed)))
            assertTrue(controller.reconnect("Reconnected"))
            second.end(RelayStatus(RelayPhase.Failed, reason, refused = true))
            // The scrollback is worth keeping: the reason is shown, the session stays for another reconnect.
            assertFalse(controller.state.value.refused)
            assertEquals(reason, controller.state.value.message)
            assertTrue(controller.state.value.canReconnect)
        } finally { controller.close(); scope.cancel() }
    }

    // The first size was accepted before the agent asked for consent; the agent may have dropped it
    // (no terminal existed yet). After the grant it gets the latest size once.

    @Test fun aResizeDuringAConsentWaitIsSentOnceWithTheNewSizeAfterTheGrant() = withTerminal { relay, controller ->
        controller.connect()
        assertEquals(1, relay.termsizes().size)
        relay.ask()
        assertFalse(controller.state.value.ready)
        controller.resize(120, 40, 1200, 800)
        assertEquals(1, relay.termsizes().size) // Stored while the relay waits.
        relay.grant()
        val sizes = relay.termsizes()
        assertEquals(2, sizes.size)
        assertEquals(120, sizes.last().getInt("cols"))
        assertEquals(40, sizes.last().getInt("rows"))
        assertTrue(controller.state.value.ready)
    }

    @Test fun theSizeIsSentAgainOnceAfterAGrant() = withTerminal { relay, controller ->
        controller.connect()
        relay.ask()
        relay.grant()
        val sizes = relay.termsizes()
        assertEquals(2, sizes.size)
        assertEquals(sizes.first().toString(), sizes.last().toString())
    }

    @Test fun aGrantWhoseWaitTheTerminalNeverSawStillResendsTheSizeOnce() = withTerminal { relay, controller ->
        controller.connect()
        relay.grant() // The wait and the grant came between two reads of the state.
        assertEquals(2, relay.termsizes().size)
    }

    @Test fun anSshTerminalIsNeverRefused() = withTerminal(RelayProtocol.SshTerminal) { relay, controller ->
        controller.connect()
        relay.end(RelayStatus(RelayPhase.Failed, reason, refused = true))
        assertFalse(controller.state.value.refused)
    }
}
