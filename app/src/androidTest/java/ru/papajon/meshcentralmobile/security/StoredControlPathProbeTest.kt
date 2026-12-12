package ru.papajon.meshcentralmobile.security

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.MeshCentralClient
import ru.papajon.meshcentralmobile.mesh.MeshClientState
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.workspace.StoredSignInDispatch
import ru.papajon.meshcentralmobile.workspace.WorkspaceReadinessTrace
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlin.time.TimeSource

/** Synthetic control server and isolated credential storage. No test logs request contents. */
class StoredControlPathProbeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    // The existing TaskTools integration test reads this same field on the main thread.
    private val socketField = MeshCentralClient::class.java.getDeclaredField("controlSocket").apply {
        isAccessible = true
    }

    @Test fun failedCredentialRereadStopsPreparationAndFailsTheWorkspaceGate() {
        withClient(failSecondRead = true) { fixture ->
            val preparation = fixture.startStoredLogin()
            fixture.awaitPreparation(preparation)
            assertEquals("The second credential lookup was not reached", 2, fixture.credentialReads.get())
            assertTrue("The client did not stop sign-in preparation",
                fixture.hasStatus(R.string.runtime_session_ended))
            assertFalse("A socket was assigned after preparation stopped", fixture.hasSocket())
            assertEquals("A request escaped stopped preparation", 0, fixture.server.requestCount)
            fixture.expectUnobservedSocket()
        }
    }

    @Test fun preparedLoginWaitsForNetworkAndCanReachReadinessWhenItReturns() {
        withClient(singleAttempt = false) { fixture ->
            fixture.server.enqueue(upgrade())
            instrumentation.runOnMainSync { fixture.client.onNetworkLost() }
            fixture.awaitPreparation(fixture.startStoredLogin())
            assertTrue("The client did not publish the network-wait state",
                fixture.hasStatus(R.string.reliability_waiting_network))
            assertFalse("A socket was assigned while waiting for the network", fixture.hasSocket())
            assertEquals("A request escaped the network-wait gate", 0, fixture.server.requestCount)
            fixture.expectUnobservedSocket()

            instrumentation.runOnMainSync { fixture.client.onNetworkAvailable() }
            fixture.awaitWorkspaceReady()
            assertEquals("Network recovery did not dispatch exactly one handshake", 1, fixture.server.requestCount)
        }
    }

    @Test fun socketCreationCanBeObservedBeforeTheUpgradeCompletes() {
        withClient { fixture ->
            val release = CountDownLatch(1)
            val response = upgrade()
            fixture.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (release.await(10, TimeUnit.SECONDS)) response else MockResponse().setResponseCode(503)
            }
            try {
                fixture.startStoredLogin()
                assertTrue("The handshake request did not reach the fixture",
                    fixture.server.takeRequest(7, TimeUnit.SECONDS) != null)
                assertTrue("The client did not assign a control socket", fixture.hasSocket())
                assertTrue("The client did not publish the opening state",
                    fixture.hasStatus(R.string.runtime_opening_control_channel))
                fixture.expectUnobservedSocket()
            } finally {
                release.countDown()
            }
            fixture.awaitWorkspaceReady()
        }
    }

    @Test fun rejectedUpgradeCreatesASocketAndFailsBeforeItOpens() {
        withClient { fixture ->
            fixture.server.enqueue(MockResponse().setResponseCode(503))
            fixture.startStoredLogin()
            fixture.awaitState { it.connectionState == ConnectionState.Failed && it.lastError != null }
            assertEquals("The failure did not follow one handshake attempt", 1, fixture.server.requestCount)
            assertTrue("The failed socket was never assigned", fixture.hasSocket())
            fixture.expectUnobservedSocket()
        }
    }

    private fun withClient(
        failSecondRead: Boolean = false,
        singleAttempt: Boolean = true,
        check: (Fixture) -> Unit,
    ) {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val serverUrl = server.url("/").toString()
            val preferencesName = "stored-control-probe-${UUID.randomUUID()}"
            val key = KeyGenerator.getInstance("AES").generateKey()
            val reads = AtomicInteger()
            val keys = VaultKeyAccess(
                lookup = { if (reads.incrementAndGet() == 2 && failSecondRead) null else key },
                create = { error("Unexpected key creation") },
                missingIsDefinitive = false,
            )
            val vault = SecureVault(context, "fixture", preferencesName, false, keys)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val client = MeshCentralClient(vault, scope, singleAttempt)
            try {
                vault.saveCredentials("fixture", "synthetic-only", serverUrl)
                reads.set(0)
                check(Fixture(server, serverUrl, client, scope, reads))
            } finally {
                instrumentation.runOnMainSync { client.close() }
                scope.cancel()
                context.deleteSharedPreferences(preferencesName)
            }
        }
    }

    private inner class Fixture(
        val server: MockWebServer,
        private val serverUrl: String,
        val client: MeshCentralClient,
        private val scope: CoroutineScope,
        val credentialReads: AtomicInteger,
    ) {
        private val started = TimeSource.Monotonic.markNow()
        private val trace = WorkspaceReadinessTrace("node//agent", "node//ssh") {
            started.elapsedNow().inWholeMilliseconds
        }

        fun startStoredLogin(): List<Job> {
            val owner = requireNotNull(scope.coroutineContext[Job])
            lateinit var preparation: List<Job>
            instrumentation.runOnMainSync {
                val before = owner.children.toSet()
                assertTrue("Stored sign-in did not return true", client.loginWithStoredCredentials(serverUrl))
                preparation = owner.children.filterNot { it in before }.toList()
            }
            return preparation
        }

        fun awaitPreparation(jobs: List<Job>) {
            assertTrue("No asynchronous preparation job was started", jobs.isNotEmpty())
            runBlocking { withTimeout(7_500) { jobs.joinAll() } }
        }

        fun hasSocket(): Boolean {
            var present = false
            instrumentation.runOnMainSync { present = socketField.get(client) != null }
            return present
        }

        fun hasStatus(resourceId: Int): Boolean = (client.clientState.value.message as? UiText.Resource)?.id == resourceId

        fun awaitState(predicate: (MeshClientState) -> Boolean) {
            runBlocking { withTimeout(7_500) { client.clientState.first(predicate) } }
        }

        fun expectUnobservedSocket() {
            val failure = assertThrows(AssertionError::class.java) { awaitWorkspaceReady(timeoutMillis = 250) }
            val evidence = failure.message.orEmpty()
            assertTrue("The readiness gate failed without the unobserved-socket signature",
                "storedLogin=returned_true" in evidence && "transportConnected=false@-" in evidence)
        }

        fun awaitWorkspaceReady(timeoutMillis: Long = 7_500) = runBlocking {
            trace.awaitReady(client.clientState, StoredSignInDispatch.ReturnedTrue,
                "authenticate through the Application runtime", timeoutMillis)
        }
    }

    private fun upgrade() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""{"action":"userinfo","userinfo":{"_id":"user/test/fixture","name":"Fixture"}}""")
            webSocket.send("""{"action":"nodes","nodes":{"mesh//fixture":[{"_id":"node//agent","name":"Agent"},{"_id":"node//ssh","name":"SSH"}]}}""")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    })
}
