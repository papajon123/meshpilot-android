package ru.papajon.meshcentralmobile.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.DesktopTransport
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.RemoteDesktopState
import ru.papajon.meshcentralmobile.mesh.files.FilesState
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.terminal.TerminalState

class SessionRefusalTest {
    private val agentText = UiText.literal("Failed to start remote terminal session, no shell found")

    @Test fun aRefusedTerminalIsClosedWithTheComputersReason() {
        assertEquals(agentText, SessionRefusal.of(TerminalState(phase = RelayPhase.Failed, message = agentText, refused = true)))
        assertEquals(UiText.resource(R.string.relay_agent_refused), SessionRefusal.of(TerminalState(phase = RelayPhase.Failed, refused = true)))
    }

    @Test fun aTerminalThatEndedAfterItWorkedIsNotARefusalWhateverItsReason() {
        assertNull(SessionRefusal.of(TerminalState(phase = RelayPhase.Failed, message = UiText.resource(R.string.relay_agent_refused))))
        assertNull(SessionRefusal.of(TerminalState(phase = RelayPhase.Failed, message = UiText.resource(R.string.consent_denied))))
    }

    @Test fun aRefusedFileSessionIsClosedOnlyOnceItHasEnded() {
        assertEquals(agentText, SessionRefusal.of(FilesState(message = agentText, refused = true)))
        assertNull(SessionRefusal.of(FilesState(message = agentText, refused = true, busy = true)))
        assertNull(SessionRefusal.of(FilesState(message = UiText.resource(R.string.files_disconnected))))
    }

    @Test fun onlyTheRefusedAgentDesktopOfTheSameComputerIsClosed() {
        val device = MeshDevice("node//desktop-a", "mesh//fixture", "Example PC", conn = 1, agentId = 3)
        val refused = RemoteDesktopState(connectionState = ConnectionState.Failed, device = device,
            message = UiText.resource(R.string.consent_denied), refused = true)
        assertEquals(UiText.resource(R.string.consent_denied), SessionRefusal.of(refused, device.nodeId))
        assertNull(SessionRefusal.of(refused, "node//desktop-b"))
        assertNull(SessionRefusal.of(refused.copy(refused = false), device.nodeId))
        assertNull(SessionRefusal.of(refused.copy(transport = DesktopTransport.IntelAmt), device.nodeId))
    }
}
