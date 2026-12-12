package ru.papajon.meshcentralmobile.workspace

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
            "signInAccepted" to ready.copy(requiresSignIn = true),
            "snapshotCurrent" to ready.copy(devicesCurrent = false),
            "agentPresent" to ready.copy(devices = listOf(ssh)),
            "sshPresent" to ready.copy(devices = listOf(agent)),
        )
        for ((missing, state) in cases) {
            val trace = WorkspaceReadinessTrace(agent.nodeId, ssh.nodeId) { 4 }
            assertFalse(missing, trace.observe(state))
            val samples = cases.keys.joinToString(" ") { if (it == missing) "$it=false@-" else "$it=true@4" }
            assertEquals(
                "workspace-readiness storedLogin=returned_true elapsedMs=4 $samples",
                trace.evidence(StoredSignInDispatch.ReturnedTrue),
            )
            assertTrue(trace.observe(ready))
        }
    }

    @Test fun socketUpgradeWithoutAcceptedSignInTimesOutAndAnObservedUpgradeSurvivesDisconnect() {
        val opened = MeshClientState(connectionState = ConnectionState.Authenticated, socketConnected = true)
        val states = MutableStateFlow(opened)
        var elapsed = 3L
        val trace = WorkspaceReadinessTrace(agent.nodeId, ssh.nodeId) { elapsed }
        assertFalse(trace.observe(opened))
        assertNull(runBlocking { withTimeoutOrNull(250) { states.first(trace::observe) } })

        elapsed = 250
        trace.observe(opened.copy(socketConnected = false))
        assertEquals(
            "workspace-readiness storedLogin=returned_true elapsedMs=250 " +
                "transportConnected=false@3 signInAccepted=false@- snapshotCurrent=false@- agentPresent=false@- sshPresent=false@-",
            trace.evidence(StoredSignInDispatch.ReturnedTrue),
        )
    }
}
