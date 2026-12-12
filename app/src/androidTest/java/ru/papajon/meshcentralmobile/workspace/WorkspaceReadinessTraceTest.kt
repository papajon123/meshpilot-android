package ru.papajon.meshcentralmobile.workspace

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.MeshClientState
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.model.ConnectionState

class WorkspaceReadinessTraceTest {
    private val agent = MeshDevice("fixture-agent-id", "fixture-group", "Fixture agent")
    private val ssh = MeshDevice("fixture-ssh-id", "fixture-group", "Fixture SSH")

    @Test fun eachUnmetConditionKeepsTheGateClosedAndIsReportedSeparately() {
        val ready = MeshClientState(
            socketConnected = true, requiresSignIn = false, devicesCurrent = true, devices = listOf(agent, ssh),
        )
        val cases = mapOf(
            "transportConnected" to ready.copy(socketConnected = false),
            "clientDoesNotRequireSignIn" to ready.copy(requiresSignIn = true),
            "snapshotCurrent" to ready.copy(devicesCurrent = false),
            "agentPresent" to ready.copy(devices = listOf(ssh)),
            "sshPresent" to ready.copy(devices = listOf(agent)),
        )
        for ((missing, state) in cases) {
            val trace = WorkspaceReadinessTrace(agent.nodeId, ssh.nodeId) { 4 }
            assertFalse(missing, trace.observe(state))
            val samples = cases.keys.joinToString(" ") { if (it == missing) "$it=false@-" else "$it=true@4" }
            assertEquals(
                "workspace-readiness scope=client_state storedLogin=returned_true elapsedMs=4 $samples",
                trace.evidence(StoredSignInDispatch.ReturnedTrue),
            )
            assertTrue(trace.observe(ready))
        }
    }

    @Test fun socketUpgradeWhileSignInIsRequiredTimesOutAndAnObservedUpgradeSurvivesDisconnect() {
        val opened = MeshClientState(connectionState = ConnectionState.Authenticated, socketConnected = true)
        val states = MutableStateFlow(opened)
        var elapsed = 3L
        val trace = WorkspaceReadinessTrace(agent.nodeId, ssh.nodeId) { elapsed }
        assertFalse(trace.observe(opened))
        assertNull(runBlocking { withTimeoutOrNull(250) { states.first(trace::observe) } })

        elapsed = 250
        trace.observe(opened.copy(socketConnected = false))
        assertEquals(
            "workspace-readiness scope=client_state storedLogin=returned_true elapsedMs=250 " +
                "transportConnected=false@3 clientDoesNotRequireSignIn=false@- snapshotCurrent=false@- agentPresent=false@- sshPresent=false@-",
            trace.evidence(StoredSignInDispatch.ReturnedTrue),
        )
    }

    @Test fun conflatedReconnectOnlyReportsTheRetainedClientFlag() {
        val accepted = MeshClientState(socketConnected = true, requiresSignIn = false)
        val states = MutableStateFlow(accepted)
        var elapsed = 3L
        val trace = WorkspaceReadinessTrace(agent.nodeId, ssh.nodeId) { elapsed }
        assertFalse(trace.observe(states.value))

        states.value = accepted.copy(socketConnected = false)
        states.value = accepted
        elapsed = 22
        assertFalse(trace.observe(states.value))
        assertEquals(
            "workspace-readiness scope=client_state storedLogin=returned_true elapsedMs=22 " +
                "transportConnected=true@3 clientDoesNotRequireSignIn=true@3 snapshotCurrent=false@- agentPresent=false@- sshPresent=false@-",
            trace.evidence(StoredSignInDispatch.ReturnedTrue),
        )
    }

    @Test fun readinessPublishedAsTheWaitCancelsCannotReplaceItsLastSample() {
        val connected = MeshClientState(socketConnected = true)
        val ready = connected.copy(requiresSignIn = false, devicesCurrent = true, devices = listOf(agent, ssh))
        val states = MutableStateFlow(connected)
        var elapsed = 12L
        val updates = flow {
            try {
                emit(states.value)
                awaitCancellation()
            } finally {
                elapsed = 251
                states.value = ready
            }
        }
        val trace = WorkspaceReadinessTrace(agent.nodeId, ssh.nodeId) { elapsed }
        val failure = assertThrows(AssertionError::class.java) {
            runBlocking {
                trace.awaitReady(updates, StoredSignInDispatch.ReturnedTrue,
                    "authenticate through the Application runtime", timeoutMillis = 250)
            }
        }
        assertEquals(ready, states.value)
        assertEquals(
            "Live workspace failed at authenticate through the Application runtime " +
                "(TimeoutCancellationException; workspace-readiness scope=client_state storedLogin=returned_true elapsedMs=251 " +
                "transportConnected=true@12 clientDoesNotRequireSignIn=false@- snapshotCurrent=false@- agentPresent=false@- sshPresent=false@-)",
            failure.message,
        )
    }
}
