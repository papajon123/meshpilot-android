package ru.papajon.meshcentralmobile.workspace

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.files.AndroidFilesConnection
import ru.papajon.meshcentralmobile.mesh.files.FilesController
import ru.papajon.meshcentralmobile.mesh.session.RelayConnection
import ru.papajon.meshcentralmobile.mesh.session.RelayFrame
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
import ru.papajon.meshcentralmobile.mesh.session.RelayProtocol
import ru.papajon.meshcentralmobile.mesh.session.RelayStatus
import ru.papajon.meshcentralmobile.ui.DeviceTab

/** A file session the computer refuses must leave the session list and free its slot (issue 18). */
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
        val (control, id) = openFiles()
        control.state.value = RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_agent_refused))

        await { onMainValue { workspace.sessions.none { it.id == id } } }
        assertEquals(UiText.resource(R.string.relay_agent_refused), onMainValue { workspace.message })
        // The slot is free again: two new sessions fit.
        assertTrue(onMainValue { workspace.admitForTest(session("node//refusal-b")) })
        assertTrue(onMainValue { workspace.admitForTest(session("node//refusal-c")) })
    }

    @Test fun ordinaryDisconnectKeepsTheFilesSession() {
        val (control, id) = openFiles()
        control.state.value = RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_remote_closed))

        val files = onMainValue { workspace.sessions.single { it.id == id }.files!! }
        await { files.state.value.message == UiText.resource(R.string.files_disconnected) }
        Thread.sleep(200)
        assertTrue(onMainValue { workspace.sessions.any { it.id == id } })
    }

    private fun openFiles(): Pair<Fake, String> {
        val control = Fake()
        val session = session("node//refusal-a", control)
        onMain {
            assertTrue(workspace.admitForTest(session))
            session.files!!.connect()
        }
        return control to session.id
    }

    private fun session(nodeId: String, control: Fake = Fake()) = OpenSession("$nodeId|${DeviceTab.Files.name}",
        nodeId, "Example PC", DeviceTab.Files,
        files = FilesController(AndroidFilesConnection(control, scope) { error("Unexpected download") }, scope, app))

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

    private class Fake : RelayConnection {
        override val protocol = RelayProtocol.AgentFiles
        override val state = MutableStateFlow(RelayStatus())
        val input = Channel<RelayFrame>(16)
        val sent = Channel<ByteArray>(16)
        override val incoming = input.receiveAsFlow()
        override fun connect() { state.value = RelayStatus(RelayPhase.Connected) }
        override fun sendText(value: String): Boolean = error("p5 must use binary")
        override fun sendBinary(value: ByteArray) = sent.trySend(value).isSuccess
        override fun close() { input.close(); state.value = RelayStatus(RelayPhase.Closed) }
    }
}
