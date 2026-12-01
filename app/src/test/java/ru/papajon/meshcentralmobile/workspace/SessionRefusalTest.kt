package ru.papajon.meshcentralmobile.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.files.FilesState
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
import ru.papajon.meshcentralmobile.terminal.TerminalState

class SessionRefusalTest {
    private val agentText = UiText.literal("Failed to start remote terminal session, no shell found")

    @Test fun aRefusedTerminalIsClosedWithTheComputersReason() {
        assertEquals(agentText, SessionRefusal.of(TerminalState(phase = RelayPhase.Failed, message = agentText, refused = true)))
        assertEquals(UiText.resource(R.string.relay_session_not_started), SessionRefusal.of(TerminalState(phase = RelayPhase.Failed, refused = true)))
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
}
