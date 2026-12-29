package ru.papajon.meshcentralmobile.mesh

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.ui.rememberHistorySession
import ru.papajon.meshcentralmobile.ui.screens.management.DeviceInspectorScreen
import ru.papajon.meshcentralmobile.ui.screens.management.DeviceInspectorTab
import ru.papajon.meshcentralmobile.ui.screens.management.DeviceInspectorTestTags
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme
import ru.papajon.meshcentralmobile.management.*
import ru.papajon.meshcentralmobile.security.SecureVault
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Exact 1.3.1 shapes; reserved/synthetic identities only. Never touches real agents. */
class ParityControlIntegrationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @OptIn(ExperimentalTestApi::class)
    @Test fun historyReloadsAfterControlReconnectBetweenFrames() = fixture { f ->
        val controller = DeviceInspectorController(f.client, "node//example", f.scope)
        try {
            compose.setContent {
                val state = f.client.clientState.collectAsState().value
                MeshCentralMobileTheme {
                    DeviceInspectorScreen(
                        snapshot = null, services = emptyList(), processes = emptyList(), loading = false,
                        error = null, availablePowerActions = emptySet(), canManageServices = false,
                        onRefresh = {}, onLoadServices = {}, onLoadProcesses = {}, onPower = {},
                        onServiceAction = { _, _ -> }, onBack = {}, device = state.devices.single(),
                        devicesCurrent = state.devicesCurrent,
                        historySession = rememberHistorySession(controller, "fixture", state),
                        onLoadHistory = controller::loadHistory,
                    )
                }
            }
            compose.onNodeWithTag(DeviceInspectorTestTags.tab(DeviceInspectorTab.History)).performScrollTo().performClick()
            compose.waitForIdle()
            val first = f.historyRequests()
            f.answerHistory(first, "Before reconnect")
            compose.waitUntilExactlyOneExists(hasText("Before reconnect"), 5000)

            // The real control socket is replaced while Compose cannot render the disconnected state.
            compose.mainClock.autoAdvance = false
            val next = try {
                assertTrue(f.socket.close(1000, null))
                f.reconnected()
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.onNodeWithText("Before reconnect").assertDoesNotExist()
            val second = next.historyRequests()
            assertTrue(first.values.toSet().intersect(second.values.toSet()).isEmpty())
            // Replies carrying the old tags must not satisfy the replacement reads.
            next.answerHistory(first, "Late reply")
            next.answerHistory(second, "After reconnect")
            compose.waitUntilExactlyOneExists(hasText("After reconnect"), 5000)
            compose.onNodeWithText("After reconnect").assertIsDisplayed()
            compose.onNodeWithText("Late reply").assertDoesNotExist()
            assertTrue(next.commands.none { it.optString("action") in second.keys })
        } finally { controller.close() }
    }

    @Test fun permissionsAndOfflineNodesReachTheController() = fixture { f ->
        f.send("""{"action":"userinfo","userinfo":{"_id":"user//fixture","siteadmin":4294967295,"removeRights":425984}}""")
        await { f.client.clientState.value.devices.single().rights == 1589487 }
        val denied = f.client.clientState.value.devices.single()
        assertFalse(RunCommand.allowed(denied, true))
        assertTrue(DeviceRemovalCommand.available(denied, true).isEmpty())
        f.send("""{"action":"nodes","nodes":{"mesh//example":[{"_id":"node//example","name":"Example","agent":{"id":6},"osdesc":"Linux"}]}}""")
        await { f.client.clientState.value.devices.single().conn == 0 }
        val offline = f.client.clientState.value.devices.single()
        assertTrue(offline.connectivityKnown)
        assertEquals(setOf(DevicePowerAction.Wake), DevicePowerCommand.available(offline, true))
        assertEquals(RemovalObservation.Disconnected, DeviceRemovalCommand.observe(DeviceRemovalAction.UninstallAgent, true, offline))
    }

    @Test fun lateToastDenialCpuRoutingErrorAndLargeCommandOutputRemainScoped() = fixture { f ->
        val controller = DeviceInspectorController(f.client, "node//example", f.scope)
        try {
            controller.sendToast("Title", "Message")
            val toast = f.command("toast")
            f.reply("toast", toast, "ok")
            await { controller.state.value.notice != null && !controller.state.value.loading }
            f.reply("toast", toast, "Access Denied")
            await { controller.state.value.error != null }
            assertNull(controller.state.value.notice)
            assertTrue(controller.state.value.error.toString().contains("Access Denied"))

            controller.loadMetrics()
            val cpu = f.command("msg")
            f.reply("msg", cpu, "Unable to route") // No nodeid and no type, as in meshuser.js:1100.
            await { !controller.state.value.loading && controller.state.value.metricsError }
            assertTrue(controller.state.value.error.toString().contains("Unable to route"))

            val history = f.scope.async { controller.loadHistory().last() }
            val events = f.command("events")
            val timeline = f.command("powertimeline")
            assertFalse(controller.state.value.loading) // History must not block the other tabs.
            f.send(JSONObject().put("action", "events").put("nodeid", "node//example").put("tag", events.getString("tag"))
                .put("events", org.json.JSONArray()).toString())
            f.send(JSONObject().put("action", "powertimeline").put("nodeid", "node//example").put("tag", timeline.getString("tag"))
                .put("timeline", org.json.JSONArray()).toString())
            val result = runBlocking { withTimeout(5000) { history.await() } }
            // A prior CPU refusal is not a history failure.
            assertTrue((result.power as HistorySection.Records).items.isEmpty())
            assertTrue((result.events as HistorySection.Records).items.isEmpty())

            controller.runCommand("echo PARITY_OK")
            val command = f.command("runcommands")
            val before = f.client.clientState.value.message
            f.send(JSONObject().put("action", "msg").put("type", "runcommands").put("result", "x".repeat(1024 * 1024))
                .put("responseid", command.getString("responseid")).put("nodeid", "node//example").toString())
            await { controller.state.value.commandOutput != null }
            assertEquals(65536, controller.state.value.commandOutput!!.length)
            assertTrue(controller.state.value.commandOutputTruncated)
            assertEquals(before, f.client.clientState.value.message)
            assertNull(controller.state.value.error)
        } finally { controller.close() }
    }

    private fun fixture(block: (Fixture) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("parity-fixes-$name", mode)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val vault = SecureVault(isolated)
        val client = MeshCentralClient(vault, scope)
        val server = MockWebServer()
        val sockets = LinkedBlockingQueue<Fixture>()
        try {
            fun connected(): Fixture {
                val f = requireNotNull(sockets.poll(10, TimeUnit.SECONDS))
                f.send("""{"action":"userinfo","userinfo":{"_id":"user//fixture"}}""")
                f.send("""{"action":"meshes","meshes":[{"_id":"mesh//example","name":"Example","links":{"user//fixture":{"rights":4294967295}}}]}""")
                f.send("""{"action":"nodes","nodes":{"mesh//example":[{"_id":"node//example","name":"Example","agent":{"id":6},"osdesc":"Linux","conn":1}]}}""")
                runBlocking {
                    withTimeout(8000) {
                        client.clientState.first { it.socketConnected && it.devicesCurrent && it.userId == "user//fixture" &&
                            it.devices.singleOrNull()?.rights == MeshRights.FULL }
                    }
                }
                return f
            }
            repeat(2) {
                server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    private val commands = LinkedBlockingQueue<JSONObject>()
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        sockets.offer(Fixture(client, scope, webSocket, commands, ::connected))
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) { commands.offer(JSONObject(text)) }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                }))
            }
            server.start()
            client.login(server.url("/").toString(), "fixture-user", "fixture-password")
            block(connected())
        } finally { client.close(); scope.cancel(); vault.clearCredentials(); server.shutdown() }
    }
    private class Fixture(val client: MeshCentralClient, val scope: CoroutineScope, val socket: WebSocket,
        val commands: LinkedBlockingQueue<JSONObject>, val reconnected: () -> Fixture) {
        fun historyRequests(): Map<String, String> {
            val requests = List(2) { command("events", "powertimeline") }
            assertTrue(requests.all { it.getString("nodeid") == "node//example" })
            assertEquals(setOf("events", "powertimeline"), requests.map { it.getString("action") }.toSet())
            return requests.associate { it.getString("action") to it.getString("tag") }
        }
        fun answerHistory(tags: Map<String, String>, message: String) {
            send("""{"action":"events","nodeid":"node//example","tag":"${tags.getValue("events")}","events":[{"msg":"$message"}]}""")
            send("""{"action":"powertimeline","nodeid":"node//example","tag":"${tags.getValue("powertimeline")}","timeline":[]}""")
        }
        fun send(text: String) { assertTrue(socket.send(text)) }
        fun reply(action: String, command: JSONObject, result: String) = send(JSONObject().put("action", action)
            .put("responseid", command.getString("responseid")).put("result", result).toString())
        fun command(vararg actions: String): JSONObject {
            val end = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < end) {
                val candidate = commands.poll(end - System.currentTimeMillis(), TimeUnit.MILLISECONDS) ?: break
                if (candidate.optString("action") in actions) return candidate
            }
            error("Synthetic command did not arrive")
        }
    }
    private fun await(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 8000
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("Synthetic control state timed out", condition())
    }
}
