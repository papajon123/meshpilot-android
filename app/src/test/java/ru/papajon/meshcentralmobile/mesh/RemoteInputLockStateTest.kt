package ru.papajon.meshcentralmobile.mesh

import org.junit.Assert.*
import org.junit.Test
import ru.papajon.meshcentralmobile.model.ConnectionState

/** `MNG_KVM_INPUT_LOCK` locks the mouse and keyboard of the person at the computer, not this viewer (issue 62). */
class RemoteInputLockStateTest {
    private val computer = MeshDevice("node//pc", "mesh//test", "Workstation", conn = 1, agentId = 3, rights = 8)
    private val ready = RemoteDesktopState(device = computer, connectionState = ConnectionState.Connected,
        handshakeComplete = true)

    @Test fun computerUserLockKeepsViewerInputEnabled() {
        assertTrue(ready.inputEnabled)
        assertTrue(ready.copy(inputLocked = true).inputEnabled)
    }

    @Test fun otherReasonsStillDisableInputWhileLocked() {
        val locked = ready.copy(inputLocked = true)
        assertFalse(locked.copy(viewOnly = true).inputEnabled)
        assertFalse(locked.copy(handshakeComplete = false).inputEnabled)
        assertFalse(locked.copy(connectionState = ConnectionState.Reconnecting).inputEnabled)
    }
}
