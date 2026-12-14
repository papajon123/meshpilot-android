package ru.papajon.meshcentralmobile.mesh.files

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.session.RelayConnection
import ru.papajon.meshcentralmobile.mesh.session.RelayFrame
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
import ru.papajon.meshcentralmobile.mesh.session.RelayProtocol
import ru.papajon.meshcentralmobile.mesh.session.RelayStatus

class UploadCancelReconnectTest {
    @Test fun agentListsAndNavigatesFromTheNewRootAfterCancelTimeout() = runBlocking {
        checkReconnect(RelayProtocol.AgentFiles)
    }

    @Test fun sftpListsAndNavigatesFromTheNewRootAfterCancelTimeout() = runBlocking {
        checkReconnect(RelayProtocol.SshFiles)
    }

    @Test fun sftpCanNavigateAfterCancellingRetryAtTheCredentialPromptAndSigningIn() = runBlocking {
        checkReconnect(RelayProtocol.SshFiles, cancelAtAuth = true)
    }

    private suspend fun checkReconnect(protocol: RelayProtocol, cancelAtAuth: Boolean = false) = withTimeout(12_000) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val old = ListingRelay(protocol)
        val fresh = ListingRelay(protocol)
        val controller = FilesController(old, scope, context, connectionFactory = { fresh },
            operationTimeoutMillis = 8_000, uploadCancelTimeoutMillis = 2_000)
        try {
            controller.connect()
            if (protocol == RelayProtocol.SshFiles) old.receiveText("c")
            old.replyToList(old.next("ls"), "/", "fixture")
            assertLocation(controller, "/", "fixture")
            controller.open(controller.state.value.entries.single())
            val browse = old.next("ls")
            assertEquals("/fixture", browse.getString("path"))
            old.replyToList(browse, "/fixture", "old-item")
            assertLocation(controller, "/fixture", "old-item")

            val source = FixtureDocumentsProvider.addForTest(context, "copy.bin", byteArrayOf(21, 0, 23), true, true)
            val request = requireNotNull(controller.prepareUpload())
            controller.uploadChosen(request, source)
            controller.state.first { it.confirmation != null }
            controller.confirm("copy.bin")
            old.replyToList(old.next("ls"), "/fixture", "old-item")
            val upload = old.next("upload")
            old.uploadEvent("uploadstart", upload)
            assertArrayEquals(byteArrayOf(0, 21, 0, 23), old.chunks.receive())
            controller.batch.cancel()
            old.next("uploadcancel")
            old.uploadEvent("uploadcancel", upload)
            val cleanupListing = old.next("ls")
            assertEquals("/fixture", cleanupListing.getString("path"))
            // The cancellation deadline expires before the cleanup listing is delivered.
            val disconnected = controller.state.first { !it.connected && !it.busy && !it.batchBusy }
            assertEquals(UiText.resource(R.string.files_partial), disconnected.message)
            assertEquals(DownloadStatus.Cancelled, controller.batch.state.value.rows.single().status)

            coroutineScope {
                val reconnect = if (cancelAtAuth) {
                    assertTrue(controller.batch.retry(0))
                    fresh.receiveText(JSONObject().put("action", "sshauth").toString())
                    controller.state.first { it.authRequired && !it.busy }
                    controller.batch.cancel()
                    controller.state.first { !it.batchBusy }
                    assertTrue(controller.state.value.authRequired)
                    controller.authenticatePassword("fixture-user", "fixture-password")
                    fresh.next("sshauth")
                    null
                } else async { controller.reconnectForBatch() }

                if (protocol == RelayProtocol.SshFiles) fresh.receiveText("c")
                val root = fresh.next("ls")
                old.replyToList(cleanupListing, "/fixture", "late-old-item")
                fresh.replyToList(root, "/", "root-item")
                reconnect?.let { assertTrue(it.await()) }
                assertLocation(controller, "/", "root-item")

                controller.open(controller.state.value.entries.single())
                val navigation = fresh.next("ls")
                assertEquals("/root-item", navigation.getString("path"))
                fresh.replyToList(navigation, "/root-item", "child-item")
                assertLocation(controller, "/root-item", "child-item")
            }
        } finally {
            controller.close()
            scope.cancel()
            FixtureDocumentsProvider.resetForTest(context)
        }
    }

    private suspend fun assertLocation(controller: FilesController, path: String, entry: String) {
        val snapshot = controller.state.first { it.connected && !it.busy }
        assertEquals(path, snapshot.path)
        assertEquals(listOf(entry), snapshot.entries.map { it.name })
    }

    private class ListingRelay(override val protocol: RelayProtocol) : RelayConnection {
        override val state = MutableStateFlow(RelayStatus())
        private val frames = Channel<RelayFrame>(16)
        override val incoming = frames.receiveAsFlow()
        private val requests = Channel<JSONObject>(16)
        val chunks = Channel<ByteArray>(8)

        override fun connect() { state.value = RelayStatus(RelayPhase.Connected) }
        override fun close() { state.value = RelayStatus(RelayPhase.Closed) }
        override fun sendText(value: String) = requests.trySend(JSONObject(value)).isSuccess
        override fun sendBinary(value: ByteArray) = chunks.trySend(value).isSuccess

        suspend fun next(action: String): JSONObject = requests.receive().also { assertEquals(action, it.getString("action")) }

        suspend fun replyToList(request: JSONObject, path: String, name: String) = receiveText(
            JSONObject().put("reqid", request.getInt("reqid")).put("path", path)
                .put("dir", JSONArray().put(JSONObject().put("n", name).put("t", 2))).toString(),
        )

        suspend fun uploadEvent(action: String, request: JSONObject) = receiveText(
            JSONObject().put("action", action).put("reqid", request.getInt("reqid")).toString(),
        )

        suspend fun receiveText(value: String) = frames.send(RelayFrame.Text(value))
    }
}
