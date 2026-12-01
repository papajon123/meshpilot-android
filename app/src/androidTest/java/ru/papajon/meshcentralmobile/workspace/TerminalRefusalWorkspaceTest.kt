package ru.papajon.meshcentralmobile.workspace

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.session.RelayConnection
import ru.papajon.meshcentralmobile.mesh.session.RelayFrame
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
import ru.papajon.meshcentralmobile.mesh.session.RelayProtocol
import ru.papajon.meshcentralmobile.mesh.session.RelayStatus
import ru.papajon.meshcentralmobile.terminal.TerminalController
import ru.papajon.meshcentralmobile.ui.DeviceTab

/**
 * An agent terminal that the computer ends before it ever worked leaves the session list, frees its
 * slot and shows the computer's reason (issue 18), whatever the agent said and in whatever order.
 * One that worked and then dropped stays for an explicit reconnect.
 */
class TerminalRefusalWorkspaceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val workspace get() = ConnectionWorkspace.get(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val agents = mutableListOf<ScriptedAgent>()

    @Before fun prepare() = onMain { workspace.closeAll(); workspace.message = null }
    @After fun cleanup() {
        onMain { workspace.closeAll(); workspace.message = null }
        agents.forEach { it.close() }
        scope.cancel()
    }

    @Test fun agentTextWithoutACodeThenCloseClosesTheTerminalWithThatText() {
        val agent = openScripted()
        // meshcore.js 1.3.2 terminal_promise_connection_rejected: no msgid for "Failed to start…", then ws.end().
        agent.text("""{"ctrlChannel":"102938","type":"console","msg":"Failed to start remote terminal session, no shell found"}""")
        agent.end()
        assertClosedAndSlotsFree(UiText.literal("Failed to start remote terminal session, no shell found"))
    }

    @Test fun aSilentEndOrADropBeforeTheFirstFrameClosesTheTerminalWithANeutralReason() {
        val agent = openScripted()
        agent.text("""{"ctrlChannel":"102938","type":"console","msg":null,"msgid":0}""")
        // No terminal rights, or the agent's own connection dropped: meshrelay.js closes both alike.
        agent.end()
        assertClosedAndSlotsFree(UiText.resource(R.string.relay_session_not_started))
    }

    @Test fun consentCodeThenCloseClosesTheTerminalWithTheAgentsText() {
        val agent = openScripted()
        agent.text("""{"ctrlChannel":"102938","type":"console","msg":"PowerShell is not supported on this version of windows","msgid":1}""")
        agent.end()
        assertClosedAndSlotsFree(UiText.literal("PowerShell is not supported on this version of windows"))
    }

    @Test fun refusalPublishedDuringTheFirstSendClosesTheTerminal() {
        // The computer ends the session between Connected and the terminal size: the send fails.
        val relay = FirstSendRefusingRelay()
        open(relay)
        // Not the terminal's phase: the workspace may already have closed the refused session.
        assertClosedAndSlotsFree(FirstSendRefusingRelay.REASON)
        assertTrue(relay.sends > 0)
    }

    @Test fun aTerminalThatWorkedAndThenDroppedKeepsItsSession() {
        val agent = openScripted()
        agent.binary("example@pc:~$ ")
        agent.end()
        val terminal = requireNotNull(onMainValue { workspace.sessions.single { it.id == ID }.terminal })
        // Wait for the end itself: the collector publishes the Failed phase just before finish() does.
        await { terminal.state.value.canReconnect }
        assertEquals(RelayPhase.Failed, terminal.state.value.phase)
        assertFalse(terminal.state.value.refused)
        assertEquals(UiText.resource(R.string.relay_remote_closed), terminal.state.value.message)
        // The refusal watcher runs on the main thread: let it observe the final state first.
        instrumentation.waitForIdleSync()
        assertTrue(onMainValue { workspace.sessions.any { it.id == ID } })
        assertEquals(null, onMainValue { workspace.message })
    }

    /** Opens the terminal on a scripted agent and waits for its first message: the session is Connected. */
    private fun openScripted(): ScriptedAgent {
        val agent = ScriptedAgent(RelayProtocol.AgentTerminal).also { agents += it }
        open(agent.relay)
        agent.start()
        agent.awaitSent("termsize")
        return agent
    }

    /** Opens a terminal session through the same registration as a selected Terminal tab. */
    private fun open(relay: RelayConnection): TerminalController {
        val opened = onMainValue {
            workspace.admitSession(ID) {
                OpenSession(ID, NODE, "Example PC", DeviceTab.Terminal,
                    terminal = TerminalController(relay, scope, connectionFactory = { null }))
            }
        }
        val terminal = requireNotNull(opened?.terminal)
        onMain { terminal.connect() }
        return terminal
    }

    private fun assertClosedAndSlotsFree(reason: UiText) {
        await { onMainValue { workspace.sessions.none { it.id == ID } } }
        assertEquals(reason, onMainValue { workspace.message })
        assertNotNull(onMainValue { workspace.admitSession("node//terminal-b|Files") { placeholder("node//terminal-b") } })
        assertNotNull(onMainValue { workspace.admitSession("node//terminal-c|Files") { placeholder("node//terminal-c") } })
    }

    private fun placeholder(nodeId: String) = OpenSession("$nodeId|${DeviceTab.Files.name}", nodeId, "Example PC", DeviceTab.Files)

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun <T> onMainValue(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun await(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("Workspace state timed out", condition())
    }

    /**
     * ManagedRelayConnection's order when the computer ends a session while the terminal is sending its
     * size: the relay has already published its refusal, then rejects the send.
     */
    private class FirstSendRefusingRelay : RelayConnection {
        override val protocol = RelayProtocol.AgentTerminal
        override val state = MutableStateFlow(RelayStatus())
        private val frames = Channel<RelayFrame>(Channel.UNLIMITED)
        override val incoming = frames.receiveAsFlow()
        @Volatile private var ended = false
        @Volatile var sends = 0
            private set
        override fun connect() { state.value = RelayStatus(RelayPhase.Connected) }
        override fun sendText(value: String): Boolean {
            sends++
            if (!ended) { ended = true; frames.cancel(); state.value = RelayStatus(RelayPhase.Failed, REASON, refused = true) }
            return false
        }
        override fun sendBinary(value: ByteArray) = sendText("")
        override fun close() { if (!ended) { ended = true; frames.cancel(); state.value = RelayStatus(RelayPhase.Closed) } }

        companion object { val REASON: UiText = UiText.literal("Failed to start user terminal session, no user is logged in.") }
    }

    private companion object {
        const val NODE = "node//terminal-a"
        val ID = "$NODE|${DeviceTab.Terminal.name}"
    }
}
