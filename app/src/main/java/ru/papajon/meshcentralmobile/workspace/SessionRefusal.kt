package ru.papajon.meshcentralmobile.workspace

import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.DesktopTransport
import ru.papajon.meshcentralmobile.mesh.RemoteDesktopState
import ru.papajon.meshcentralmobile.mesh.files.FilesState
import ru.papajon.meshcentralmobile.terminal.TerminalState

/**
 * The computer ended an agent session before it ever worked: its user rejected or did not answer the
 * permission prompt, or the agent could not or would not start it (with or without saying why).
 *
 * Such a session has nothing to keep and can never become usable, so the workspace closes it instead
 * of letting a dead entry keep a session slot (and the "Sessions" counter) occupied, and shows the
 * reason. A session that worked and then ended stays for an explicit reconnect.
 * Each function returns that reason, or null while the session is not refused.
 */
internal object SessionRefusal {
    fun of(state: TerminalState): UiText? = if (state.refused) state.message ?: fallback() else null

    fun of(state: FilesState): UiText? =
        if (state.refused && !state.connected && !state.busy) state.message ?: fallback() else null

    /** Only the agent desktop of [nodeId]: Intel AMT reports its own ends (AmtSlotRelease). */
    fun of(state: RemoteDesktopState, nodeId: String): UiText? =
        if (state.refused && state.transport == DesktopTransport.Agent && state.device?.nodeId == nodeId)
            state.message ?: fallback() else null

    private fun fallback(): UiText = UiText.resource(R.string.relay_agent_refused)
}
