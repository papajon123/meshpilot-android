package ru.papajon.meshcentralmobile.mesh

import kotlin.time.TimeSource

/** Temporary, opt-in instrumentation. Nothing in this record comes from a request or a response. */
internal class StoredControlTrace {
    enum class Phase {
        PREPARING, PREPARATION_READY, PREPARATION_STOPPED, NETWORK_WAIT,
        SOCKET_CREATE, SOCKET_OPEN, SOCKET_FAILED_BEFORE_OPEN, STALE_CALLBACK,
    }

    data class Event(val attempt: Int, val socket: Int, val phase: Phase, val elapsedMs: Long)

    class Attempt internal constructor(private val trace: StoredControlTrace, private val number: Int) {
        private val started = TimeSource.Monotonic.markNow()
        private var nextSocket = 0
        private var stopped = false

        @Synchronized
        fun record(phase: Phase) {
            if (phase == Phase.PREPARATION_STOPPED) {
                if (stopped) return
                stopped = true
            }
            record(0, phase)
        }

        @Synchronized
        fun newSocket(): Socket = Socket(this, ++nextSocket)

        @Synchronized
        internal fun record(socket: Int, phase: Phase) {
            trace.add(Event(number, socket, phase, started.elapsedNow().inWholeMilliseconds))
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
        val entries = events.joinToString(" ") { "${it.attempt}:${it.socket}:${it.phase.name}:${it.elapsedMs}" }
        return "stored-control-trace truncated=$truncated" + if (entries.isEmpty()) "" else " $entries"
    }
}
