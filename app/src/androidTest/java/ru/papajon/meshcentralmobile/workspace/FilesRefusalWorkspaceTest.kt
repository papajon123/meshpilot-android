package ru.papajon.meshcentralmobile.workspace

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.files.AndroidFilesConnection
import ru.papajon.meshcentralmobile.mesh.files.FilesController
import ru.papajon.meshcentralmobile.mesh.files.HeldFailure
import ru.papajon.meshcentralmobile.mesh.files.RefusingRelay
import ru.papajon.meshcentralmobile.mesh.files.controllerJobs
import ru.papajon.meshcentralmobile.mesh.session.RelayFrame
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
import ru.papajon.meshcentralmobile.mesh.session.RelayProtocol
import ru.papajon.meshcentralmobile.mesh.session.RelayStatus
import ru.papajon.meshcentralmobile.ui.DeviceTab

/**
 * A file session the computer refuses must leave the session list and free its slot (issue 18),
 * whatever the order in which the relay ends and publishes the refusal.
 */
class FilesRefusalWorkspaceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val workspace get() = ConnectionWorkspace.get(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val agents = mutableListOf<ScriptedAgent>()

    @Before fun prepare() = onMain { workspace.closeAll(); workspace.message = null }
    @After fun cleanup() {
        onMain { workspace.closeAll(); workspace.message = null }
        agents.forEach { it.close() }
        scope.cancel()
    }

    // The three ways meshcore.js 1.3.2 ends a session it does not start, through the real relay.

    @Test fun agentTextWithoutACodeThenCloseClosesTheSessionWithThatText() {
        val agent = openScripted()
        agent.text("""{"ctrlChannel":"102938","type":"console","msg":"Failed to start remote files session"}""")
        agent.end()
        assertClosedAndSlotsFree(UiText.literal("Failed to start remote files session"))
    }

    @Test fun aSilentEndOrADropBeforeTheFirstFrameClosesTheSessionWithANeutralReason() {
        val agent = openScripted()
        agent.text("""{"ctrlChannel":"102938","type":"console","msg":null}""")
        agent.binary("\u0000") // The Android agent's keepalive is not an answer either.
        // No files rights, or the agent's own connection dropped: meshrelay.js closes both alike.
        agent.end()
        assertClosedAndSlotsFree(UiText.resource(R.string.relay_session_not_started))
    }

    @Test fun aRefusalAfterAWorkingSessionReconnectedKeepsTheSession() {
        val old = RefusingRelay()
        val fresh = RefusingRelay(refuseOnFirstSend = true)
        val opened = onMainValue { workspace.admitSession(ID) {
            OpenSession(ID, NODE, "Example PC", DeviceTab.Files,
                files = FilesController(old, scope, app, connectionFactory = { fresh }))
        } }
        val files = requireNotNull(opened?.files)
        onMain { files.connect() }
        val request = org.json.JSONObject(runBlocking { withTimeout(3000) { old.sent.receive() } }.toString(Charsets.UTF_8))
        runBlocking { old.input.send(RelayFrame.Binary(request.put("dir", org.json.JSONArray()).toString().toByteArray())) }
        await { files.state.value.connected && !files.state.value.busy } // The session works.
        old.state.value = RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_remote_closed))
        await { files.state.value.message == UiText.resource(R.string.files_disconnected) }

        // The queue reconnects; the computer refuses the new connection before its first answer.
        assertFalse(runBlocking { files.reconnectForBatch() })
        // The generic send failure comes first; the computer's reason replaces it right after.
        await { files.state.value.message == UiText.resource(R.string.relay_agent_refused) }
        assertFalse(files.state.value.refused)
        // The refusal watcher runs on the main thread: let it observe the final state first.
        instrumentation.waitForIdleSync()
        assertTrue(onMainValue { workspace.sessions.any { it.id == ID } })
    }

    @Test fun consentCodeThenCloseClosesTheSessionWithTheAgentsText() {
        val agent = openScripted()
        agent.text("""{"ctrlChannel":"102938","type":"console","msg":"The computer cannot ask for consent","msgid":1}""")
        agent.end()
        assertClosedAndSlotsFree(UiText.literal("The computer cannot ask for consent"))
    }

    @Test fun aFilesSessionThatWorkedAndThenDroppedKeepsItsSession() {
        val agent = openScripted { agent, listing ->
            // Answer the first listing: the session works.
            agent.binary(org.json.JSONObject(listing).put("dir", org.json.JSONArray()).toString())
        }
        val files = requireNotNull(onMainValue { workspace.sessions.single { it.id == ID }.files })
        await { files.state.value.connected && !files.state.value.busy }
        agent.end()
        await { files.state.value.message == UiText.resource(R.string.files_disconnected) }
        assertFalse(files.state.value.refused)
        // The refusal watcher runs on the main thread: let it observe the final state first.
        instrumentation.waitForIdleSync()
        assertTrue(onMainValue { workspace.sessions.any { it.id == ID } })
    }

    @Test fun agentRefusedFilesSessionIsClosedWithItsReason() {
        val relay = RefusingRelay()
        open(relay)
        relay.refuse()
        assertClosedWithRefusalAndSlotsFree()
    }

    @Test fun refusalPublishedDuringFirstSendClosesTheSession() {
        open(RefusingRelay(refuseOnFirstSend = true))
        assertClosedWithRefusalAndSlotsFree()
    }

    @Test fun refusalPublishedAfterFramesWereCancelledClosesTheSession() {
        val relay = RefusingRelay()
        val files = open(relay)
        runBlocking { withTimeout(3000) { relay.sent.receive() } } // The first listing is in flight.
        relay.cancelFrames()
        await { files.state.value.message == UiText.resource(R.string.files_disconnected) }
        relay.refuse()
        assertClosedWithRefusalAndSlotsFree()
    }

    @Test fun heldFrameFailureDoesNotHideTheRefusalFromTheWorkspace() {
        val relay = RefusingRelay()
        val files = open(relay, phone = false)
        runBlocking { withTimeout(3000) { relay.sent.receive() } } // The first listing is in flight.
        val failure = HeldFailure()
        val mainRelease = CountDownLatch(1)
        try {
            relay.input.close(failure)
            failure.awaitHeld() // The frame handler caught the failure and has not taken the mutex.
            // Hold the main thread, where the refusal watcher runs, until the held handler has finished.
            val mainHeld = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post { mainHeld.countDown(); mainRelease.await(10, TimeUnit.SECONDS) }
            assertTrue(mainHeld.await(5, TimeUnit.SECONDS))
            relay.refuse()
            await { files.state.value.message == UiText.resource(R.string.relay_agent_refused) }
            runBlocking { files.reserveBatch(false, Any()) } // The refusal's handler has released the mutex.
            val pending = controllerJobs(scope)
            failure.release()
            await { pending.all { it.isCompleted } }
            failure.assertHeldUntilReleased()
        } finally { failure.release(); mainRelease.countDown() }
        assertClosedWithRefusalAndSlotsFree()
    }

    @Test fun ordinaryDisconnectKeepsTheFilesSession() {
        val relay = RefusingRelay()
        val files = open(relay)
        relay.state.value = RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_remote_closed))

        await { files.state.value.message == UiText.resource(R.string.files_disconnected) }
        // The refusal watcher runs on the main thread: let it observe the final state first.
        instrumentation.waitForIdleSync()
        assertTrue(onMainValue { workspace.sessions.any { it.id == ID } })
    }

    private fun assertClosedWithRefusalAndSlotsFree() = assertClosedAndSlotsFree(UiText.resource(R.string.relay_agent_refused))

    private fun assertClosedAndSlotsFree(reason: UiText) {
        await { onMainValue { workspace.sessions.none { it.id == ID } } }
        assertEquals(reason, onMainValue { workspace.message })
        assertNotNull(onMainValue { workspace.admitSession("node//refusal-b|Files") { session("node//refusal-b") } })
        assertNotNull(onMainValue { workspace.admitSession("node//refusal-c|Files") { session("node//refusal-c") } })
    }

    /** Opens a computer's file session on a scripted agent and waits for its first listing: it is Connected. */
    private fun openScripted(answer: (ScriptedAgent, String) -> Unit = { _, _ -> }): ScriptedAgent {
        val agent = ScriptedAgent(RelayProtocol.AgentFiles).also { agents += it }
        val opened = onMainValue { workspace.admitSession(ID) {
            OpenSession(ID, NODE, "Example PC", DeviceTab.Files, files = FilesController(agent.relay, scope, app))
        } }
        onMain { requireNotNull(opened?.files).connect() }
        agent.start()
        answer(agent, agent.awaitSent("\"ls\""))
        return agent
    }

    /** Opens a file session through the same registration as a selected Files tab. */
    private fun open(relay: RefusingRelay, phone: Boolean = true): FilesController {
        val opened = onMainValue { workspace.admitSession(ID) { session(NODE, relay, phone) } }
        val files = requireNotNull(opened?.files)
        onMain { files.connect() }
        return files
    }

    /** A phone's file session goes through AndroidFilesConnection; [phone] false is a computer's agent. */
    private fun session(nodeId: String, relay: RefusingRelay = RefusingRelay(), phone: Boolean = true) =
        OpenSession("$nodeId|${DeviceTab.Files.name}", nodeId, "Example PC", DeviceTab.Files,
            files = FilesController(if (phone) AndroidFilesConnection(relay, scope) { error("Unexpected download") } else relay,
                scope, app))

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun <T> onMainValue(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun await(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("Workspace state timed out", condition())
    }

    private companion object {
        const val NODE = "node//refusal-a"
        val ID = "$NODE|${DeviceTab.Files.name}"
    }
}
