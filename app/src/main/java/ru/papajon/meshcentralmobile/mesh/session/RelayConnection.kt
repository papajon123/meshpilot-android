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
)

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
