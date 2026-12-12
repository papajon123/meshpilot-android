package ru.papajon.meshcentralmobile.workspace

import ru.papajon.meshcentralmobile.mesh.MeshClientState

internal enum class StoredSignInDispatch(val label: String) {
    NotAttempted("not_attempted"),
    ReturnedFalse("returned_false"),
    ReturnedTrue("returned_true"),
}

/** Records only the test's view of client state, which may omit intermediate socket transitions. */
internal class WorkspaceReadinessTrace(
    private val agentNodeId: String,
    private val sshNodeId: String,
    private val elapsedMs: () -> Long,
) {
    private val transport = Observation("transportConnected")
    private val signIn = Observation("signInAccepted")
    private val snapshot = Observation("snapshotCurrent")
    private val agent = Observation("agentPresent")
    private val ssh = Observation("sshPresent")

    fun observe(state: MeshClientState): Boolean {
        val now = elapsedMs()
        transport.update(state.socketConnected, now)
        // WebSocket upgrade precedes authentication. UserInfo clears requiresSignIn after a clean logout.
        // The flag can carry over during an automatic reconnect, so this is not per-socket proof.
        signIn.update(!state.requiresSignIn, now)
        snapshot.update(state.devicesCurrent, now)
        agent.update(state.devices.any { it.nodeId == agentNodeId }, now)
        ssh.update(state.devices.any { it.nodeId == sshNodeId }, now)
        return transport.current && signIn.current && snapshot.current && agent.current && ssh.current
    }

    fun evidence(dispatch: StoredSignInDispatch): String {
        val samples = listOf(transport, signIn, snapshot, agent, ssh).joinToString(" ") { it.evidence() }
        return "workspace-readiness storedLogin=${dispatch.label} elapsedMs=${elapsedMs()} $samples"
    }

    private class Observation(private val label: String) {
        var current = false
            private set
        private var firstObservedMs: Long? = null

        fun update(value: Boolean, elapsedMs: Long) {
            current = value
            if (value && firstObservedMs == null) firstObservedMs = elapsedMs
        }

        fun evidence(): String = "$label=$current@${firstObservedMs ?: "-"}"
    }
}
