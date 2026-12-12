package ru.papajon.meshcentralmobile.mesh

import kotlin.time.TimeSource

/** Temporary, opt-in instrumentation. Nothing in this record comes from a request or a response. */
internal class StoredControlTrace {
    enum class Phase {
        PREPARING, PREPARATION_READY, PREPARATION_STOPPED, NETWORK_WAIT,
        SOCKET_CREATE, SOCKET_OPEN, SOCKET_FAILED_BEFORE_OPEN, STALE_CALLBACK,
    }

    enum class StopReason {
        AUTOMATIC_SIGN_IN_BLOCKED, INVALID_SERVER, BLANK_USERNAME, INITIAL_CREDENTIALS_UNAVAILABLE,
        CREDENTIAL_SNAPSHOT_NOT_CURRENT, CREDENTIAL_REREAD_MISSING, CREDENTIAL_REREAD_UNREADABLE,
        CREDENTIAL_REREAD_UNAVAILABLE, CREDENTIAL_REREAD_MISMATCH, ACCESS_KEY_SNAPSHOT_NOT_CURRENT,
        OPERATION_REPLACED, OPERATION_NOT_CURRENT, SIGN_IN_RECORDS_CHANGED, CONTROL_REQUEST_UNAVAILABLE,
        CANCELLED, INTERNAL_FAILURE,
    }

    data class Event(
        val attempt: Int, val socket: Int, val phase: Phase, val elapsedMs: Long,
        val stopReason: StopReason? = null,
    )

    class Attempt internal constructor(private val trace: StoredControlTrace, private val number: Int) {
        private val started = TimeSource.Monotonic.markNow()
        private var nextSocket = 0
        private var stopped = false

        fun record(phase: Phase) = record(0, phase)

        @Synchronized
        fun stop(reason: StopReason) {
            if (stopped || nextSocket != 0) return
            stopped = true
            record(0, Phase.PREPARATION_STOPPED, reason)
        }

        @Synchronized
        fun newSocket(): Socket = Socket(this, ++nextSocket)

        @Synchronized
        internal fun record(socket: Int, phase: Phase, stopReason: StopReason? = null) {
            trace.add(Event(number, socket, phase, started.elapsedNow().inWholeMilliseconds, stopReason))
        }
    }

    class Socket internal constructor(private val attempt: Attempt, private val number: Int) {
        fun record(phase: Phase) = attempt.record(number, phase)
    }

    private val events = mutableListOf<Event>()
    private var nextAttempt = 0
    private var truncated = false
    private var closed = false

    @Synchronized
    fun begin(): Attempt = Attempt(this, ++nextAttempt).also { it.record(Phase.PREPARING) }

    @Synchronized
    private fun add(event: Event) {
        if (closed) return
        if (events.size < 32) events += event else truncated = true
    }

    @Synchronized
    fun events(): List<Event> = events.toList()

    @Synchronized
    fun finish(): String {
        closed = true
        val entries = events.joinToString(" ") {
            "${it.attempt}:${it.socket}:${it.phase.name}:${it.elapsedMs}" +
                (it.stopReason?.let { reason -> ":${reason.name}" } ?: "")
        }
        return "stored-control-trace truncated=$truncated" + if (entries.isEmpty()) "" else " $entries"
    }
}
