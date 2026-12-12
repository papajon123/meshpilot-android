package ru.papajon.meshcentralmobile.workspace

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import ru.papajon.meshcentralmobile.mesh.MeshClientState

internal enum class StoredSignInDispatch(val label: String) {
    NotAttempted("not_attempted"),
    ReturnedFalse("returned_false"),
    ReturnedTrue("returned_true"),
}

/** Samples client state across the wait. StateFlow may conflate disconnects and reconnects. */
internal class WorkspaceReadinessTrace(
    private val agentNodeId: String,
    private val sshNodeId: String,
    private val elapsedMs: () -> Long,
) {
    private val transport = Observation("transportConnected")
    private val signIn = Observation("clientDoesNotRequireSignIn")
    private val snapshot = Observation("snapshotCurrent")
    private val agent = Observation("agentPresent")
    private val ssh = Observation("sshPresent")

    suspend fun awaitReady(
        states: Flow<MeshClientState>,
        dispatch: StoredSignInDispatch,
        stage: String,
        timeoutMillis: Long,
    ) {
        try {
            withTimeout(timeoutMillis) { states.first(::observe) }
        } catch (_: TimeoutCancellationException) {
            throw AssertionError("Live workspace failed at $stage (TimeoutCancellationException; ${evidence(dispatch)})")
        }
    }

    fun observe(state: MeshClientState): Boolean {
        val now = elapsedMs()
        val agentPresent = state.devices.any { it.nodeId == agentNodeId }
        val sshPresent = state.devices.any { it.nodeId == sshNodeId }
        transport.update(state.socketConnected, now)
        // UserInfo clears this requirement, which can stay cleared when a socket is replaced.
        signIn.update(!state.requiresSignIn, now)
        snapshot.update(state.devicesCurrent, now)
        agent.update(agentPresent, now)
        ssh.update(sshPresent, now)
        return state.socketConnected && !state.requiresSignIn && state.devicesCurrent &&
            agentPresent && sshPresent
    }

    fun evidence(dispatch: StoredSignInDispatch): String {
        val samples = listOf(transport, signIn, snapshot, agent, ssh).joinToString(" ") { it.evidence() }
        return "workspace-readiness scope=client_state storedLogin=${dispatch.label} elapsedMs=${elapsedMs()} $samples"
    }

    private class Observation(private val label: String) {
        private var lastObserved: Boolean? = null
        private var firstObservedMs: Long? = null

        fun update(value: Boolean, elapsedMs: Long) {
            lastObserved = value
            if (value && firstObservedMs == null) firstObservedMs = elapsedMs
        }

        fun evidence(): String = "$label=${lastObserved ?: "unknown"}@${firstObservedMs ?: "-"}"
    }
}
