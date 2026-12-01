package ru.papajon.meshcentralmobile.mesh.session

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import ru.papajon.meshcentralmobile.localization.UiText

enum class RelayProtocol(val usage: Int) {
    AgentTerminal(1), AgentFiles(5), AgentFileDownload(10), SshTerminal(11), SshFiles(13),
}

enum class RelayPhase { Idle, Connecting, Waiting, Connected, Closed, Failed }

data class RelayStatus(
    val phase: RelayPhase = RelayPhase.Idle,
    val message: UiText? = null,
    val recorded: Boolean = false,
    /**
     * An agent terminal or files session that the computer ended before it delivered its first
     * payload frame (output or a protocol answer, not relay control): the user refused it, the
     * prompt went unanswered, or the agent could not or would not start it. It never worked, so
     * its owner closes it. Never set for SSH/SFTP, a local close or a transport failure.
     */
    val refused: Boolean = false,
    /**
     * How many times the agent granted consent on this connection. Each grant makes the Connected
     * status that follows a new value, so a collector sees it even when it never saw the wait: the
     * agent may have dropped what was sent before consent (no terminal or listing existed yet), and
     * its owner sends the terminal size or the first listing again.
     */
    val consentGrants: Int = 0,
)

/**
 * The connection is over (Closed or Failed). An end is final and is published before a refused send
 * returns, so a send refused while this is false was refused only because the relay was not Connected
 * at that moment (it waited for consent), and reading it later can never contradict that refusal.
 */
val RelayStatus.ended: Boolean get() = phase == RelayPhase.Closed || phase == RelayPhase.Failed

sealed interface RelayFrame {
    data class Text(val value: String) : RelayFrame
    data class Binary(val value: ByteArray) : RelayFrame
}

/** A single-consumer, bounded connection. A new session never replays previous input. */
interface RelayConnection {
    val androidFiles: Boolean get() = false
    val protocol: RelayProtocol
    val state: StateFlow<RelayStatus>
    val incoming: Flow<RelayFrame>
    fun connect()
    /** A protocol string: Agent files encode it as binary UTF-8; SSH/SFTP use WebSocket text. */
    fun sendText(value: String): Boolean
    fun sendBinary(value: ByteArray): Boolean
    fun close()
}
