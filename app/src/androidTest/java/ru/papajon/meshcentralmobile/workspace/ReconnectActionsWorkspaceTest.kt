package ru.papajon.meshcentralmobile.workspace

import android.app.Application
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.files.FileChange
import ru.papajon.meshcentralmobile.settings.AppLockController
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import ru.papajon.meshcentralmobile.terminal.TerminalWebRenderer
import ru.papajon.meshcentralmobile.ui.DeviceTab
import ru.papajon.meshcentralmobile.ui.MeshCentralApp
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme

/** The real screens and control client, with a server that can withhold the next nodes reply. */
class ReconnectActionsWorkspaceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var fixture: Fixture
    private lateinit var settings: SettingsRepository
    private lateinit var workspace: ConnectionWorkspace
    private lateinit var originalProfile: String
    private lateinit var profile: String

    @Before fun prepare() {
        fixture = Fixture()
        val app = compose.activity.application as Application
        settings = SettingsRepository(app)
        originalProfile = settings.activeProfile.id
        profile = settings.createProfile("Reconnect fixture", fixture.url, onboardingCompleted = true).id
        assertTrue(settings.activateProfile(profile))
        settings.updateAllowHttpInDebug(true)
        compose.runOnIdle {
            workspace = ConnectionWorkspace.get(app)
            workspace.switchProfile(profile)
            workspace.message = null
        }
        val vault = workspace.credentialVault
        val lock = AppLockController(settings, vault)
        compose.setContent {
            MeshCentralMobileTheme {
                MeshCentralApp(settingsRepository = settings, secureVault = vault,
                    appLockController = lock, onScreenshotBlockingChanged = {},
                    onBiometricUnlockRequested = { it(false, null) }, onRemoteFullscreenChanged = {})
            }
        }
        compose.runOnIdle { workspace.client.login(fixture.url, "fixture", "synthetic-password", rememberDevice = false) }
        compose.waitUntil(15_000) {
            workspace.client.clientState.value.let { it.devicesCurrent && !it.requiresSignIn && it.userId == USER }
        }
    }

    @After fun cleanup() {
        compose.activityRule.scenario.close()
        if (::workspace.isInitialized) {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                workspace.client.logout(true)
                workspace.switchProfile(originalProfile)
                workspace.message = null
            }
        }
        if (::profile.isInitialized) {
            settings.activateProfile(originalProfile)
            settings.removeProfile(profile)
        }
        if (::fixture.isInitialized) fixture.close()
    }

    @Test fun terminalReconnectWaitsForNodesAndKeepsScrollbackWithoutResendingInput() {
        val webViewVersion = runCatching { WebView.getCurrentWebViewPackage()?.versionName }.getOrNull()
        val webViewMajor = webViewVersion?.substringBefore('.')?.toIntOrNull()
        assumeFalse("The terminal renderer needs Chromium 80 or newer ($webViewVersion)", webViewMajor != null && webViewMajor < 80)
        val session = open(DeviceTab.Terminal)
        val terminal = requireNotNull(session.terminal)
        lateinit var renderer: TerminalWebRenderer
        compose.runOnIdle { renderer = requireNotNull(terminal.renderer(compose.activity)) }
        compose.waitUntil(15_000) { terminal.state.value.ready && script(renderer, "typeof window.meshTerminal") == "object" }
        awaitOutput(renderer, "before-drop-120")
        compose.runOnIdle { assertTrue(terminal.sendInput(COMMAND)) }
        compose.waitUntil(10_000) { fixture.terminalInput == listOf(COMMAND) }
        script(renderer, "window.meshTerminal.scrollToLine(3); true")
        val before = viewport(renderer)
        assertTrue(before.getInt("y") < before.getInt("base"))

        interruptAndAwaitStaleList()
        compose.waitUntil(10_000) { terminal.state.value.canReconnect }
        val reconnect = button(R.string.terminal_reconnect)
        // Reproduces the original silent action if the screen still offers an enabled button.
        if (!reconnect.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)) reconnect.performClick()
        button(R.string.devices_syncing).assertIsDisplayed()
        reconnect.assertIsNotEnabled()
        assertEquals(1, fixture.terminalRelays.get())
        assertEquals(0, script(renderer, "window.meshTerminal.sessionSerial").toInt())
        assertEquals(before.getInt("y"), viewport(renderer).getInt("y"))

        fixture.releaseNodes()
        awaitCurrentList()
        reconnect.assertIsEnabled().performClick()
        awaitOutput(renderer, "after-reconnect")
        assertEquals(1, script(renderer, "window.meshTerminal.sessionSerial").toInt())
        assertEquals(before.getInt("y"), viewport(renderer).getInt("y"))
        awaitOutput(renderer, FIRST_OUTPUT)
        compose.runOnIdle {
            assertSame(session, workspace.selectedSession)
            assertSame(renderer, terminal.renderer(compose.activity))
        }
        assertEquals(2, fixture.terminalRelays.get())
        assertEquals(listOf(COMMAND), fixture.terminalInput)

        // Ordinary manual reconnect also works with a current list and only the tool relay lost.
        fixture.closeTerminal()
        compose.waitUntil(10_000) { terminal.state.value.canReconnect }
        assertTrue(workspace.client.clientState.value.devicesCurrent)
        reconnect.assertIsEnabled().performClick()
        compose.waitUntil(10_000) { terminal.state.value.ready && fixture.terminalRelays.get() == 3 }
        assertEquals(listOf(COMMAND), fixture.terminalInput)
    }

    @Test fun filesKeepTheirWindowAndFolderUntilTheListPermitsANewSession() {
        val session = open(DeviceTab.Files)
        val files = requireNotNull(session.files)
        val otherSession = compose.runOnIdle {
            requireNotNull(workspace.admitSession("node//other|Files") {
                OpenSession("node//other|Files", "node//other", "Other fixture PC", DeviceTab.Files)
            })
        }
        compose.waitUntil(10_000) { files.state.value.entries.any { it.name == FOLDER } }
        files.open(files.state.value.entries.single { it.name == FOLDER })
        compose.waitUntil(10_000) { files.state.value.path == FOLDER && !files.state.value.busy }
        files.propose(FileChange.CreateDirectory)
        compose.waitUntil(10_000) { files.state.value.confirmation != null }
        files.confirm(NEW_FOLDER)
        compose.waitUntil(10_000) { files.state.value.entries.any { it.name == NEW_FOLDER } }
        val oldEntries = files.state.value.entries

        interruptAndAwaitStaleList()
        compose.waitUntil(10_000) { files.state.value.let { !it.connected && !it.busy } }
        val reopen = button(R.string.workspace_reopen)
        // The original handler closed the files window and selected Overview at this point.
        if (!reopen.fetchSemanticsNode().config.contains(SemanticsProperties.Disabled)) reopen.performClick()
        compose.runOnIdle {
            assertSame("The disconnected files session still owns the tab", session, workspace.selectedSession)
            assertEquals(FOLDER, files.state.value.path)
            assertEquals(oldEntries, files.state.value.entries)
        }
        button(R.string.devices_syncing).assertIsDisplayed()
        reopen.assertIsNotEnabled()
        assertEquals(1, fixture.filesRelays.get())

        // Current metadata can still deny access. A usable snapshot must not override that restriction.
        fixture.releaseNodes(MeshRights.REMOTE_CONTROL or MeshRights.NO_FILES)
        awaitCurrentList()
        reopen.assertIsNotEnabled()
        button(R.string.runtime_capability_no_permission).assertIsDisplayed()
        compose.runOnIdle { assertSame(session, workspace.selectedSession) }
        assertEquals(1, fixture.filesRelays.get())

        interruptAndAwaitStaleList()
        fixture.releaseNodes(present = false)
        awaitCurrentList()
        reopen.assertIsNotEnabled()
        button(R.string.device_missing).assertIsDisplayed()
        compose.runOnIdle {
            assertSame(session, workspace.selectedSession)
            assertEquals(oldEntries, files.state.value.entries)
        }

        interruptAndAwaitStaleList()
        fixture.releaseNodes()
        awaitCurrentList()
        fixture.refuseNextFiles = true
        reopen.assertIsEnabled().performClick()
        compose.waitUntil(10_000) {
            files.state.value.message == UiText.literal(FILES_REFUSAL)
        }
        buttonText(FILES_REFUSAL).assertIsDisplayed()
        compose.runOnIdle {
            assertSame(session, workspace.selectedSession)
            assertEquals(FOLDER, files.state.value.path)
            assertEquals(oldEntries, files.state.value.entries)
        }
        assertEquals(2, fixture.filesRelays.get())

        // The rejected replacement did not close the old window, even with no list refresh underway.
        reopen.assertIsEnabled().performClick()
        compose.waitUntil(10_000) {
            val state = compose.runOnUiThread { workspace.selectedSession?.files?.state?.value }
            state?.connected == true && !state.busy && fixture.filesRelays.get() == 3
        }
        compose.runOnIdle {
            assertEquals(DeviceTab.Files, workspace.deviceTab)
            assertEquals(listOf(session, otherSession), workspace.sessions)
        }
        assertEquals(listOf("$FOLDER/$NEW_FOLDER"), fixture.createdPaths)
        assertEquals(listOf("ls"), fixture.successfulReplacementFileActions)
    }

    private fun open(tab: DeviceTab): OpenSession = compose.runOnIdle {
        workspace.openDevice(workspace.client.clientState.value.devices.single { it.nodeId == NODE })
        assertTrue(workspace.selectTab(tab))
        requireNotNull(workspace.selectedSession)
    }

    private fun interruptAndAwaitStaleList() {
        fixture.interrupt()
        compose.waitUntil(15_000) {
            fixture.nodesWithheld && workspace.client.clientState.value.let { it.socketConnected && !it.devicesCurrent }
        }
    }

    private fun awaitCurrentList() = compose.waitUntil(10_000) { workspace.client.clientState.value.devicesCurrent }
    private fun button(resource: Int) = buttonText(compose.activity.getString(resource))
    private fun buttonText(text: String) = compose.onNodeWithText(text)

    private fun awaitOutput(renderer: TerminalWebRenderer, text: String) = compose.waitUntil(10_000) {
        script(renderer, "window.meshTerminal.selectAll(); window.meshTerminal.selection()").contains(text)
    }

    private fun viewport(renderer: TerminalWebRenderer) = JSONObject(script(renderer, "JSON.stringify(window.meshTerminal.viewport())"))

    private fun script(renderer: TerminalWebRenderer, source: String): String {
        val done = CountDownLatch(1)
        var result = ""
        compose.runOnUiThread {
            renderer.view.evaluateJavascript(source) {
                result = JSONTokener(it).nextValue().toString()
                done.countDown()
            }
        }
        assertTrue("Terminal JavaScript reply timed out", done.await(5, TimeUnit.SECONDS))
        return result
    }

    private class Fixture : AutoCloseable {
        private val server = MockWebServer()
        private val sockets = CopyOnWriteArrayList<WebSocket>()
        private var rights = MeshRights.REMOTE_CONTROL
        private var present = true
        private var hold = false
        private var pendingNodes: Pair<WebSocket, JSONObject>? = null
        @Volatile private var control: WebSocket? = null
        @Volatile private var terminal: WebSocket? = null
        @Volatile var refuseNextFiles = false
        val nodesWithheld: Boolean get() = synchronized(this) { pendingNodes != null }
        val url: String get() = server.url("/").toString()
        val terminalRelays = AtomicInteger()
        val filesRelays = AtomicInteger()
        val terminalInput = CopyOnWriteArrayList<String>()
        val createdPaths = CopyOnWriteArrayList<String>()
        val successfulReplacementFileActions = CopyOnWriteArrayList<String>()

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = requireNotNull(request.requestUrl)
                    val listener = when (url.encodedPath) {
                        "/control.ashx" -> controlListener()
                        "/meshrelay.ashx" -> when (url.queryParameter("p")) {
                            "1" -> terminalListener()
                            "5" -> filesListener()
                            else -> return MockResponse().setResponseCode(404)
                        }
                        else -> return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().withWebSocketUpgrade(listener)
                }
            }
            server.start()
        }

        @Synchronized fun interrupt() {
            hold = true
            check(requireNotNull(control).close(1000, null))
        }

        fun closeTerminal() { check(requireNotNull(terminal).close(1000, null)) }

        @Synchronized fun releaseNodes(rights: Int = MeshRights.REMOTE_CONTROL, present: Boolean = true) {
            this.rights = rights
            this.present = present
            hold = false
            val (socket, request) = requireNotNull(pendingNodes)
            pendingNodes = null
            publishNodes(socket, request)
        }

        private fun publishNodes(socket: WebSocket, request: JSONObject) {
            val device = JSONObject().put("_id", NODE).put("name", "Reconnect fixture PC").put("meshid", GROUP)
                .put("mtype", 2).put("conn", 1).put("agent", JSONObject().put("id", 3).put("caps", 7))
            val groups = """{"action":"meshes","meshes":[{"_id":"$GROUP","mtype":2,"name":"Fixture","links":{"$USER":{"rights":$rights}}}]}"""
            socket.send(groups)
            val nodes = if (present) JSONArray().put(device) else JSONArray()
            socket.send(JSONObject().put("action", "nodes").put("nodes", JSONObject().put(GROUP, nodes))
                .put("responseid", request.opt("responseid")).toString())
        }

        private fun controlListener() = object : FixtureListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                super.onOpen(webSocket, response)
                control = webSocket
                webSocket.send("""{"action":"userinfo","userinfo":{"_id":"$USER","name":"Fixture"}}""")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val request = JSONObject(text)
                when (request.optString("action")) {
                    "authcookie" -> webSocket.send("""{"action":"authcookie","cookie":"synthetic-cookie","rcookie":"synthetic-relay"}""")
                    "nodes" -> synchronized(this@Fixture) {
                        if (hold) pendingNodes = webSocket to request else publishNodes(webSocket, request)
                    }
                }
            }
        }

        private fun terminalListener() = object : FixtureListener() {
            private var number = 0

            override fun onOpen(webSocket: WebSocket, response: Response) {
                super.onOpen(webSocket, response)
                number = terminalRelays.incrementAndGet()
                terminal = webSocket
                webSocket.send("c")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text == "1") {
                    val output = if (number == 1) "$FIRST_OUTPUT\r\n" + (1..120).joinToString("\r\n") { "before-drop-$it" }
                    else "after-reconnect"
                    webSocket.send("$output\r\n".encodeUtf8())
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { terminalInput += bytes.utf8() }
        }

        private fun filesListener() = object : FixtureListener() {
            private var number = 0
            private var refuse = false

            override fun onOpen(webSocket: WebSocket, response: Response) {
                super.onOpen(webSocket, response)
                number = filesRelays.incrementAndGet()
                refuse = refuseNextFiles
                refuseNextFiles = false
                webSocket.send("c")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (refuse && text == "5") {
                    webSocket.send("""{"ctrlChannel":"102938","type":"console","msg":"$FILES_REFUSAL"}""")
                    webSocket.close(1000, null)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val request = JSONObject(bytes.utf8())
                val action = request.getString("action")
                if (refuse) return
                if (number > 1) successfulReplacementFileActions += action
                when (action) {
                    "mkdir" -> createdPaths += request.getString("path")
                    "ls" -> {
                        val entries = JSONArray()
                        when (request.getString("path")) {
                            "" -> entries.put(JSONObject().put("n", FOLDER).put("t", 2))
                            FOLDER -> if (createdPaths.contains("$FOLDER/$NEW_FOLDER")) {
                                entries.put(JSONObject().put("n", NEW_FOLDER).put("t", 2))
                            }
                        }
                        webSocket.send(request.put("dir", entries).toString().encodeUtf8())
                    }
                }
            }
        }

        private open inner class FixtureListener : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { sockets += webSocket }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        }

        override fun close() {
            sockets.forEach { it.close(1000, null) }
            server.close()
        }
    }

    private companion object {
        const val GROUP = "mesh//fixture"
        const val NODE = "node//fixture"
        const val USER = "user//fixture"
        const val FOLDER = "workspace"
        const val NEW_FOLDER = "created-once"
        const val COMMAND = "echo synthetic-input\r"
        const val FIRST_OUTPUT = "first-shell-output"
        const val FILES_REFUSAL = "Fixture declined the new file session"
    }
}
