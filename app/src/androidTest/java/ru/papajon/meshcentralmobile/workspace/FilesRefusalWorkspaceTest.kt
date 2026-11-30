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
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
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

    @Before fun prepare() = onMain { workspace.closeAll(); workspace.message = null }
    @After fun cleanup() {
        onMain { workspace.closeAll(); workspace.message = null }
        scope.cancel()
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
        relay.input.close(failure)
        failure.awaitHeld() // The frame handler caught the failure and has not taken the mutex.
        // Hold the main thread, where the refusal watcher runs, until the held handler has finished.
        val mainHeld = CountDownLatch(1)
        val mainRelease = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { mainHeld.countDown(); mainRelease.await(10, TimeUnit.SECONDS) }
        assertTrue(mainHeld.await(5, TimeUnit.SECONDS))
        try {
            relay.refuse()
            await { files.state.value.message == UiText.resource(R.string.relay_agent_refused) }
            runBlocking { files.reserveBatch(false, Any()) } // The refusal's handler has released the mutex.
            val pending = controllerJobs(scope)
            failure.release()
            await { pending.all { it.isCompleted } }
        } finally { mainRelease.countDown() }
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

    private fun assertClosedWithRefusalAndSlotsFree() {
        await { onMainValue { workspace.sessions.none { it.id == ID } } }
        assertEquals(UiText.resource(R.string.relay_agent_refused), onMainValue { workspace.message })
        assertNotNull(onMainValue { workspace.admitSession("node//refusal-b|Files") { session("node//refusal-b") } })
        assertNotNull(onMainValue { workspace.admitSession("node//refusal-c|Files") { session("node//refusal-c") } })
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
