package ru.papajon.meshcentralmobile.workspace

import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.files.FilesState
import ru.papajon.meshcentralmobile.terminal.TerminalState

/**
 * The computer ended an agent session before it ever worked: its user rejected or did not answer the
 * permission prompt, the agent could not or would not start it (with or without saying why), or the
 * agent's own connection dropped first. The server reports the last two with the same close, so they
 * cannot be told apart; both get a neutral reason ("the computer closed the connection").
 *
 * Such a session has nothing to keep, so the workspace closes it instead of letting a dead entry keep
 * a session slot (and the "Sessions" counter) occupied, and shows the reason. A session that worked on
 * any of its connections and then ended stays for an explicit reconnect.
 * Each function returns that reason, or null while the session is not refused.
 */
internal object SessionRefusal {
    fun of(state: TerminalState): UiText? = if (state.refused) state.message ?: fallback() else null

    fun of(state: FilesState): UiText? =
        if (state.refused && !state.connected && !state.busy) state.message ?: fallback() else null

    private fun fallback(): UiText = UiText.resource(R.string.relay_session_not_started)
}
