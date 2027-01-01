package ru.papajon.meshcentralmobile.workspace

import android.app.Application
import android.app.Activity
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.printToString
import androidx.test.espresso.Espresso.pressBack
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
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
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.input.testKeyboardId
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.KvmInputEncoder
import ru.papajon.meshcentralmobile.mesh.KvmPacketParser
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.MeshCentralClient
import ru.papajon.meshcentralmobile.mesh.TerminalShell
import ru.papajon.meshcentralmobile.mesh.desktopTestSize
import ru.papajon.meshcentralmobile.mesh.sendDesktopFrame
import ru.papajon.meshcentralmobile.mesh.files.FileChange
import ru.papajon.meshcentralmobile.mesh.files.FixtureDocumentsProvider
import ru.papajon.meshcentralmobile.settings.AppLockController
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import ru.papajon.meshcentralmobile.terminal.TerminalWebRenderer
import ru.papajon.meshcentralmobile.ui.DeviceTab
import ru.papajon.meshcentralmobile.ui.MeshCentralApp
import ru.papajon.meshcentralmobile.ui.screens.session.RemoteInputField
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme
import ru.papajon.meshcentralmobile.update.UpdatePreferences
import ru.papajon.meshcentralmobile.update.UpdatePreferencesStore

/** The real screens and control client, with a server that can withhold the next nodes reply. */
class ReconnectActionsWorkspaceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var fixture: Fixture
    private lateinit var settings: SettingsRepository
    private lateinit var workspace: ConnectionWorkspace
    private lateinit var originalProfile: String
    private lateinit var profile: String
    private lateinit var updates: UpdatePreferencesStore
    private lateinit var originalUpdates: UpdatePreferences
    private val showScreens = mutableStateOf(true)
    private val pickerOwner = mutableStateOf(PickerRegistry())
    private val pickers get() = pickerOwner.value

    @Before fun prepare() {
        fixture = Fixture()
        val app = compose.activity.application as Application
        updates = UpdatePreferencesStore(app)
        originalUpdates = updates.load()
        updates.save(originalUpdates.copy(enabled = false, consentVersionCode = 1))
        settings = SettingsRepository(app)
        originalProfile = settings.activeProfile.id
        profile = settings.createProfile("Reconnect fixture", fixture.url, onboardingCompleted = true).id
        assertTrue(settings.activateProfile(profile))
        settings.updateAllowHttpInDebug(true)
        compose.runOnIdle {
            // Match MainActivity so Compose receives the window's IME insets.
            compose.activity.enableEdgeToEdge()
            @Suppress("DEPRECATION")
            compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            workspace = ConnectionWorkspace.get(app)
            workspace.switchProfile(profile)
            workspace.message = null
        }
        val vault = workspace.credentialVault
        val lock = AppLockController(settings, vault)
        compose.setContent {
            if (showScreens.value) {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides pickers) {
                    MeshCentralMobileTheme {
                        MeshCentralApp(settingsRepository = settings, secureVault = vault,
                            appLockController = lock, onScreenshotBlockingChanged = {},
                            onBiometricUnlockRequested = { it(false, null) }, onRemoteFullscreenChanged = {})
                    }
                }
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
        if (::originalUpdates.isInitialized) updates.save(originalUpdates)
        FixtureDocumentsProvider.resetForTest(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext)
        if (::fixture.isInitialized) fixture.close()
    }

    @Test fun terminalReconnectWaitsForNodesAndKeepsScrollbackWithoutResendingInput() {
        requireModernTerminal()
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

        handoffAndAwaitStaleList(newNetworkFirst = true)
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
        assertEquals(2, fixture.controlConnections.get())
        assertEquals(listOf(COMMAND), fixture.terminalInput)

        // Ordinary manual reconnect also works with a current list and only the tool relay lost.
        fixture.closeTerminal()
        compose.waitUntil(10_000) { terminal.state.value.canReconnect }
        assertTrue(workspace.client.clientState.value.devicesCurrent)
        reconnect.assertIsEnabled().performClick()
        compose.waitUntil(10_000) { terminal.state.value.ready && fixture.terminalRelays.get() == 3 }
        assertEquals(listOf(COMMAND), fixture.terminalInput)
    }

    @Test fun mobileToWifiRecoversSilentControlWhileKeepingTheTerminalWindow() = androidHandoff(toWifi = true)

    @Test fun wifiToMobileRecoversSilentControlWhileKeepingTheTerminalWindow() = androidHandoff(toWifi = false)

    private fun androidHandoff(toWifi: Boolean) {
        // Run on a dedicated emulator with both transports available and the source transport active.
        assumeTrue(InstrumentationRegistry.getArguments().getString("networkHandoff") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val connectivity = compose.activity.getSystemService(ConnectivityManager::class.java)
        val defaultNetworks = CopyOnWriteArrayList<String>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { defaultNetworks += "available:$network" }
            override fun onLost(network: Network) { defaultNetworks += "lost:$network" }
        }
        fun wifi(enabled: Boolean) {
            instrumentation.uiAutomation.executeShellCommand("svc wifi " + if (enabled) "enable" else "disable")
                .let { ParcelFileDescriptor.AutoCloseInputStream(it).use { stream -> stream.readBytes() } }
        }
        fun defaultUses(transport: Int) = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasTransport(transport) == true
        val source = if (toWifi) NetworkCapabilities.TRANSPORT_CELLULAR else NetworkCapabilities.TRANSPORT_WIFI
        val destination = if (toWifi) NetworkCapabilities.TRANSPORT_WIFI else NetworkCapabilities.TRANSPORT_CELLULAR
        connectivity.registerDefaultNetworkCallback(callback)
        try {
            compose.waitUntil(20_000) { defaultUses(source) }
            val old = requireNotNull(connectivity.activeNetwork)
            compose.waitUntil(5_000) { "available:$old" in defaultNetworks }
            val session = open(DeviceTab.Terminal)
            val terminal = requireNotNull(session.terminal)
            compose.waitUntil(10_000) { terminal.state.value.ready }
            compose.runOnIdle { assertTrue(terminal.sendInput(COMMAND)) }
            compose.waitUntil(5_000) { fixture.terminalInput == listOf(COMMAND) }
            fixture.silenceControl()

            wifi(toWifi)
            compose.waitUntil(20_000) { defaultUses(destination) }
            val replacement = requireNotNull(connectivity.activeNetwork)
            compose.waitUntil(5_000) { "available:$replacement" in defaultNetworks }
            Log.i("MeshPilotHandoffTest", "Android default-network callbacks: $defaultNetworks")
            if (toWifi) {
                assertTrue("Expected a direct default handoff, saw $defaultNetworks",
                    "lost:$old" !in defaultNetworks ||
                        defaultNetworks.indexOf("available:$replacement") < defaultNetworks.indexOf("lost:$old"))
            }
            compose.waitUntil("previous channel receives a health check", 4_000) { fixture.controlChecks.size == 1 }
            assertEquals(1, fixture.controlConnections.get())
            assertTrue(workspace.client.clientState.value.devicesCurrent)
            compose.waitUntil("device list becomes stale and recovery requests a fresh snapshot", 12_000) {
                fixture.nodesWithheld && !workspace.client.clientState.value.devicesCurrent
            }
            compose.waitUntil(5_000) { terminal.state.value.canReconnect }
            assertSame(session, compose.runOnIdle { workspace.selectedSession })
            assertEquals(1, fixture.terminalRelays.get())
            fixture.releaseNodes()
            awaitCurrentList()
            button(R.string.terminal_reconnect).assertIsEnabled().performClick()
            compose.waitUntil(10_000) { terminal.state.value.ready && fixture.terminalRelays.get() == 2 }
            assertEquals(2, fixture.controlConnections.get())
            assertEquals(listOf(COMMAND), fixture.terminalInput)
        } finally {
            connectivity.unregisterNetworkCallback(callback)
            wifi(!toWifi)
        }
    }

    @Test fun eitherCallbackOrderKeepsHealthyTerminalAndFilesRelays() {
        // Exercise the real workspace and relays independently of Chromium. The API 26
        // system image cannot render xterm, and renderer failure deliberately closes the shell.
        compose.runOnIdle { showScreens.value = false }
        val terminalSession = open(DeviceTab.Terminal)
        val terminal = requireNotNull(terminalSession.terminal)
        compose.runOnIdle { terminal.connect() }
        compose.waitUntil(10_000) { terminal.state.value.ready }
        compose.runOnIdle { assertTrue(terminal.sendInput(COMMAND)) }
        val filesSession = openFilesInFolder(connectWithoutScreen = true)
        val files = requireNotNull(filesSession.files)
        val groups = workspace.client.clientState.value.groups
        files.propose(FileChange.CreateDirectory)
        compose.waitUntil(5_000) { files.state.value.confirmation != null }
        files.confirm(NEW_FOLDER)
        compose.waitUntil(5_000) { files.state.value.entries.any { it.name == NEW_FOLDER } }

        val old = syntheticNetwork(201)
        val replacement = syntheticNetwork(202)
        val changes = networkChanges(old)
        compose.runOnIdle {
            changes.onAvailable(replacement)
            changes.onLost(old)
            changes.onAvailable(replacement)
        }
        compose.waitUntil(5_000) { fixture.controlChecks.size == 1 }
        compose.runOnIdle {
            changes.onLost(replacement)
            changes.onAvailable(old)
        }
        compose.waitUntil(5_000) { fixture.controlChecks.size == 2 }
        // A false timeout must be observable even after the second probe's deadline.
        SystemClock.sleep(5_500)

        compose.runOnIdle {
            assertTrue(workspace.client.clientState.value.devicesCurrent)
            assertEquals(groups, workspace.client.clientState.value.groups)
            assertEquals(setOf(terminalSession, filesSession), workspace.sessions.toSet())
            assertSame(filesSession, workspace.selectedSession)
        }
        assertTrue(terminal.state.value.ready)
        assertTrue(files.state.value.connected)
        assertEquals(FOLDER, files.state.value.path)
        assertEquals(1, fixture.controlConnections.get())
        assertEquals(1, fixture.terminalRelays.get())
        assertEquals(1, fixture.filesRelays.get())
        assertEquals(listOf(COMMAND), fixture.terminalInput)
        assertEquals(listOf("$FOLDER/$NEW_FOLDER"), fixture.createdPaths)
    }

    @Test fun offlineWaitsAndReturnsThroughTheUsualRecoveryPath() {
        val old = syntheticNetwork(201)
        val changes = networkChanges(old)
        compose.runOnIdle { changes.onLost(old) }
        compose.waitUntil(5_000) {
            workspace.client.clientState.value.let { !it.socketConnected && !it.devicesCurrent }
        }
        SystemClock.sleep(1_200)
        assertEquals(1, fixture.controlConnections.get())

        compose.runOnIdle { changes.onAvailable(syntheticNetwork(202)) }
        awaitCurrentList()
        assertEquals(2, fixture.controlConnections.get())
        assertEquals(0, fixture.controlChecks.size)
    }

    @Test fun lateMeshesAndUnsolicitedPongCannotConfirmTheLatestHandoff() {
        val changes = networkChanges(syntheticNetwork(201))
        fixture.silenceControl()
        compose.runOnIdle { changes.onAvailable(syntheticNetwork(202)) }
        compose.waitUntil(5_000) { fixture.controlChecks.size == 1 }
        compose.runOnIdle { changes.onAvailable(syntheticNetwork(203)) }
        compose.waitUntil(5_000) { fixture.controlChecks.size == 2 }
        val first = fixture.controlChecks[0]
        val latest = fixture.controlChecks[1]
        assertSame(first.first, latest.first)
        assertNotEquals(first.second, latest.second)
        fixture.replyToControlCheck(first)
        assertTrue(first.first.send("""{"action":"pong"}"""))
        compose.waitUntil(10_000) { fixture.nodesWithheld && !workspace.client.clientState.value.devicesCurrent }
        assertEquals(2, fixture.controlConnections.get())
        fixture.releaseNodes()
        awaitCurrentList()
    }

    @Test fun losingTheDefaultDuringAProbeDefersControlUntilTheNetworkReturns() {
        val initial = syntheticNetwork(201)
        val switched = syntheticNetwork(202)
        val changes = networkChanges(initial)
        fixture.silenceControl()
        compose.runOnIdle {
            changes.onAvailable(switched)
            workspace.scope.launch {
                delay(4_800)
                changes.onLost(switched)
            }
        }
        compose.waitUntil(5_000) { fixture.controlChecks.size == 1 }
        compose.waitUntil(10_000) {
            workspace.client.clientState.value.let { !it.devicesCurrent && !it.socketConnected }
        }
        assertEquals(1, fixture.controlConnections.get())
        compose.runOnIdle { changes.onAvailable(syntheticNetwork(203)) }
        compose.waitUntil(10_000) { fixture.nodesWithheld && !workspace.client.clientState.value.devicesCurrent }
        fixture.releaseNodes()
        awaitCurrentList()
        assertEquals(2, fixture.controlConnections.get())
    }

    @Test fun minimizedDesktopKeepsKeyboardCaptureOff() {
        val window = Any()
        fun action(id: Int) = compose.onNodeWithContentDescription(compose.activity.getString(id))
        fun minimize() {
            action(R.string.workspace_minimize).performClick()
            action(R.string.session_dock_more).assertDoesNotExist()
            assertNull(compose.runOnIdle { workspace.selectedDeviceId })
        }
        val keyboardId = testKeyboardId()
        val windowView = compose.activity.window.decorView
        fun imeVisible() = ViewCompat.getRootWindowInsets(windowView)?.isVisible(WindowInsetsCompat.Type.ime())
        fun state() = compose.runOnIdle {
            "sessions=${workspace.sessions.map { it.tab }}, tab=${workspace.deviceTab}, " +
                "deviceSelected=${workspace.selectedDeviceId != null}, ime=${imeVisible()}, " +
                "windowFocus=${windowView.hasWindowFocus()}, focus=${compose.activity.currentFocus?.javaClass?.simpleName}"
        }
        fun resumeDesktop(expected: OpenSession) {
            val sessions = compose.activity.getString(R.string.workspace_sessions_count, 1)
            compose.runOnIdle {
                assertSame(expected, workspace.sessions.single())
            }
            compose.onNodeWithTag("main-navigation-Devices").assertIsSelected()
            // The session strip must appear without the test dismissing the IME.
            Log.i("DesktopResume", "keyboard=$keyboardId, ${state()}, strip=" +
                compose.onAllNodesWithText(sessions).fetchSemanticsNodes().size)
            compose.waitUntil(5_000) { compose.onAllNodesWithText(sessions).fetchSemanticsNodes().isNotEmpty() }
            buttonText(sessions).assertIsDisplayed().performClick()
            button(R.string.workspace_switch).performClick()
            compose.waitForIdle()
            compose.waitUntil(5_000) { windowView.hasWindowFocus() }
            compose.onNodeWithTag("main-navigation-Session").assertIsSelected()
            assertSame(expected, compose.runOnIdle { workspace.selectedSession })
        }
        fun capture() = compose.onNodeWithTag("desktop_keyboard_capture").performScrollTo()
            .assertTextEquals(compose.activity.getString(R.string.desktop_keyboard_capture))
        fun dismissOptions() {
            // Back can be consumed by the IME while it is hiding. Dismiss the sheet directly.
            compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            compose.onNodeWithTag("desktop_keyboard_capture").assertDoesNotExist()
            compose.waitUntil(5_000) { compose.activity.window.decorView.hasWindowFocus() }
        }
        fun down(code: Int, meta: Int = 0) = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta,
            keyboardId, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val letter = down(KeyEvent.KEYCODE_A)
        val copy = down(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON)
        fun typeBoth(dispatch: (KeyEvent) -> Boolean) {
            for (event in listOf(letter, copy)) {
                dispatch(event)
                dispatch(KeyEvent.changeAction(event, KeyEvent.ACTION_UP))
            }
        }
        // The relay processes frames in order. Wait for a following display query before checking silence.
        fun keys(): List<ByteString> {
            val before = fixture.displayRequests.get()
            assertTrue(workspace.client.requestRemoteDisplays())
            compose.waitUntil(5_000) { fixture.displayRequests.get() > before }
            return fixture.desktopKeys.toList()
        }
        compose.runOnIdle { workspace.appLock.onWindowStarted(window, false) }
        try {
            val session = open(DeviceTab.Desktop)
            compose.waitUntil(10_000) { workspace.client.desktopState.value.hasFrame && fixture.displayRequests.get() > 0 }
            resumeDesktop(session)
            action(R.string.session_dock_more).performClick()
            capture().assertIsSelected().performClick().assertIsNotSelected()
            dismissOptions()
            minimize()
            resumeDesktop(session)
            assertEquals(1, fixture.desktopRelays.get())
            val initial = keys()
            compose.runOnIdle { typeBoth(compose.activity.window.callback::dispatchKeyEvent) }
            action(R.string.session_dock_typing).performClick()
            compose.waitUntil(5_000) { compose.activity.currentFocus is RemoteInputField }
            compose.runOnIdle {
                typeBoth(compose.activity.window.callback::dispatchKeyEvent)
                typeBoth((compose.activity.currentFocus as RemoteInputField)::dispatchKeyEvent)
            }
            action(R.string.session_dock_typing).performClick()
            action(R.string.session_dock_more).performClick()
            assertEquals(initial, keys())
            capture().assertIsNotSelected().performClick().assertIsSelected()
            dismissOptions()
            action(R.string.session_dock_typing).performClick()
            compose.waitUntil(5_000) { compose.activity.currentFocus is RemoteInputField }
            compose.runOnIdle {
                val field = compose.activity.currentFocus as RemoteInputField
                field.dispatchKeyEvent(letter)
                field.dispatchKeyEvent(KeyEvent.changeAction(letter, KeyEvent.ACTION_UP))
            }
            action(R.string.session_dock_typing).performClick()
            compose.runOnIdle { compose.activity.window.callback.dispatchKeyEvent(copy) }
            minimize()
            val released = keys()
            val pressed = KvmInputEncoder.unicodeChar('a') + listOf(
                KvmInputEncoder.key(17, true), KvmInputEncoder.key(67, true))
            // Pause and focus loss may race. Each held key must be released exactly once.
            assertEquals(initial + pressed.map { it.toByteString() }, released.dropLast(2))
            assertEquals(listOf(17, 67).map { KvmInputEncoder.key(it, false).toByteString() }, released.takeLast(2).sorted())
            resumeDesktop(session)
            compose.runOnIdle {
                val callback = compose.activity.window.callback
                callback.dispatchKeyEvent(KeyEvent.changeTimeRepeat(copy, 1, 1))
                callback.dispatchKeyEvent(KeyEvent.changeAction(copy, KeyEvent.ACTION_UP))
            }
            assertEquals(released, keys())

            // A new connection to the same computer reuses the id, but not the capture choice.
            action(R.string.session_dock_more).performClick()
            capture().assertIsSelected().performClick().assertIsNotSelected()
            dismissOptions()
            compose.onNodeWithTag("session-end").performClick()
            val next = open(DeviceTab.Desktop)
            assertNotSame(session, next)
            assertEquals(session.id, next.id)
            compose.waitUntil(10_000) { workspace.client.desktopState.value.hasFrame }
            resumeDesktop(next)
            action(R.string.session_dock_more).performClick()
            capture().assertIsSelected()
            dismissOptions()
        } catch (failure: Throwable) {
            // Keep navigation and selection in the report without dumping text fields or server data.
            val snapshot = runCatching { state() }.getOrElse { "State unavailable: ${it.javaClass.simpleName}" }
            val tree = runCatching {
                compose.onAllNodes(isRoot(), useUnmergedTree = true).printToString(maxDepth = 30)
                    .lineSequence().filter { "Node #" in it || "Selected =" in it || "Focused =" in it }
                    .joinToString("\n")
            }.getOrElse { "UI unavailable: ${it.javaClass.simpleName}" }
            throw AssertionError("${failure.javaClass.simpleName}: $snapshot\n$tree", failure)
        } finally {
            compose.runOnIdle { workspace.appLock.onWindowStopped(window) }
        }
    }

    @Test fun hiddenDesktopWaitsForVisibilityAndCanRecoverInPassivePip() {
        val window = Any()
        compose.runOnIdle { workspace.appLock.onWindowStarted(window, false) }
        try {
            val session = open(DeviceTab.Desktop)
            val desktop = workspace.client.desktopState
            compose.waitUntil(10_000) { desktop.value.hasFrame }
            compose.runOnIdle { workspace.appLock.onWindowStopped(window) }
            handoffAndAwaitStaleList(newNetworkFirst = true)
            fixture.releaseNodes()
            awaitCurrentList()
            assertEquals(1, fixture.desktopRelays.get())
            assertFalse(desktop.value.handshakeComplete)

            compose.runOnIdle {
                workspace.client.setRemotePaused(true)
                workspace.appLock.onWindowStarted(window, false)
            }
            assertEquals("Foreground on another screen must not reopen the desktop", 1, fixture.desktopRelays.get())
            compose.runOnIdle {
                workspace.appLock.onWindowStopped(window)
                workspace.client.setRemotePaused(false)
                workspace.appLock.onWindowStarted(window, true)
            }
            compose.waitUntil(10_000) { desktop.value.hasFrame }
            assertSame(session, compose.runOnIdle { workspace.selectedSession })
            assertEquals(2, fixture.controlConnections.get())
            assertEquals(2, fixture.desktopRelays.get())
            assertFalse(compose.runOnIdle { workspace.appLock.hasInteractiveWindow })
            assertFalse(compose.runOnIdle { workspace.client.sendRemoteKey(65, down = true, extended = false) })
        } finally {
            compose.runOnIdle { workspace.appLock.onWindowStopped(window) }
        }
    }

    @Test fun refusedDesktopShowsTheReasonAndAnotherSessionCanTakeItsSlot() {
        assertDesktopSlotReleased(UiText.Resource(R.string.consent_denied)) { fixture.denyDesktop() }
    }

    @Test fun closingAfterSizeWithoutPixelsImmediatelyFreesTheSlotAndKeepsTheReason() {
        val reason = "Screen unavailable"
        assertDesktopSlotReleased(UiText.Literal(reason)) { fixture.closeAfterSize(reason) }
        assertEquals(1, fixture.desktopRelays.get())
    }

    private fun assertDesktopSlotReleased(reason: UiText, terminate: () -> Unit) {
        fixture.holdDesktopApproval = true
        val other = open(DeviceTab.Files)
        val desktop = open(DeviceTab.Desktop)
        compose.waitUntil(10_000) {
            workspace.client.desktopState.value.message == UiText.Resource(R.string.consent_waiting)
        }
        terminate()
        compose.waitUntil(10_000) { desktop !in workspace.sessions }
        compose.runOnIdle {
            assertEquals(reason, workspace.message)
            assertEquals(listOf(other), workspace.sessions)
            assertNotNull(workspace.admitSession("node//replacement|Files") {
                OpenSession("node//replacement|Files", "node//replacement", "Replacement", DeviceTab.Files)
            })
            assertEquals(2, workspace.sessions.size)
        }
    }

    @Test fun desktopRecoveryStillWaitsForAgentApproval() {
        val originalConsent = settings.currentRequestUserConsent()
        try {
            compose.runOnIdle { settings.updateRequestUserConsent(true) }
            val session = open(DeviceTab.Desktop)
            val desktop = workspace.client.desktopState
            compose.waitUntil(10_000) { desktop.value.hasFrame }
            fixture.holdDesktopApproval = true
            handoffAndAwaitStaleList(newNetworkFirst = true)
            compose.waitUntil(10_000) {
                fixture.desktopRelays.get() == 2 && desktop.value.message == UiText.Resource(R.string.consent_waiting)
            }
            assertFalse(desktop.value.handshakeComplete)
            assertFalse(desktop.value.inputEnabled)
            assertSame(session, compose.runOnIdle { workspace.selectedSession })
            fixture.releaseNodes()
            awaitCurrentList()
            fixture.approveDesktop()
            compose.waitUntil(10_000) { desktop.value.hasFrame }
            assertEquals(2, fixture.controlConnections.get())
            assertEquals(2, fixture.desktopRelays.get())
            assertEquals(listOf(0x08, 0x08), fixture.desktopConsentFlags)
        } finally {
            compose.runOnIdle { settings.updateRequestUserConsent(originalConsent) }
        }
    }

    @Test fun aPendingHandoffCannotReconnectAnOldProfileOrAffectItsReplacement() {
        Fixture().use { replacement ->
            val newProfile = settings.createProfile("Replacement fixture", replacement.url, onboardingCompleted = true).id
            try {
                val old = syntheticNetwork(201)
                val changes = networkChanges(old)
                fixture.silenceControl()
                compose.runOnIdle { changes.onAvailable(syntheticNetwork(202)) }
                compose.waitUntil(5_000) { fixture.controlChecks.size == 1 }
                assertTrue(settings.activateProfile(newProfile))
                compose.runOnIdle {
                    workspace.switchProfile(newProfile)
                    workspace.client.login(replacement.url, "replacement", "synthetic-password", rememberDevice = false)
                }
                awaitCurrentList()
                SystemClock.sleep(5_500)
                assertEquals(1, fixture.controlConnections.get())
                assertEquals(1, replacement.controlConnections.get())
                assertEquals(0, replacement.controlChecks.size)
                assertEquals(newProfile, compose.runOnIdle { workspace.profileId })
                assertTrue(workspace.client.clientState.value.devicesCurrent)
            } finally {
                assertTrue(settings.activateProfile(profile))
                compose.runOnIdle { workspace.switchProfile(profile) }
                settings.removeProfile(newProfile)
            }
        }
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

        handoffAndAwaitStaleList(newNetworkFirst = false)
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
        assertEquals(4, fixture.controlConnections.get())
    }

    @Test fun failedReplacementListingsKeepTheOldFolderReadOnly() {
        val session = openFilesInFolder()
        val files = requireNotNull(session.files)
        val oldEntries = files.state.value.entries
        interruptAndAwaitStaleList()
        fixture.releaseNodes()
        awaitCurrentList()
        for (reply in listOf(FileReply.Invalid, FileReply.Oversized)) {
            fixture.fileReply = reply
            button(R.string.workspace_reopen).assertIsEnabled().performClick()
            compose.waitUntil(10_000) { files.state.value.message == UiText.resource(R.string.files_directory_failed) }
            button(R.string.files_refresh).assertIsNotEnabled()
            button(R.string.files_upload).assertIsNotEnabled()
            assertEquals(FOLDER, files.state.value.path)
            assertEquals(oldEntries, files.state.value.entries)
            compose.runOnIdle { assertSame(session, workspace.selectedSession) }
        }
        fixture.fileReply = FileReply.Normal
        button(R.string.workspace_reopen).assertIsEnabled().performClick()
        compose.waitUntil(10_000) { files.state.value.connected && !files.state.value.busy }
        assertEquals("", files.state.value.path)
        button(R.string.files_refresh).assertIsEnabled()
        assertEquals(listOf("ls", "ls", "ls"), fixture.successfulReplacementFileActions)
        assertTrue(fixture.createdPaths.isEmpty())
    }

    @Test fun invalidListingInAnOrdinarySessionKeepsTheRefreshAction() {
        val files = requireNotNull(openFilesInFolder().files)
        fixture.fileReply = FileReply.Invalid
        button(R.string.files_refresh).performClick()
        compose.waitUntil(10_000) { files.state.value.message == UiText.resource(R.string.files_directory_failed) }
        assertEquals(FOLDER, files.state.value.path)
        button(R.string.files_refresh).assertIsEnabled()
        fixture.fileReply = FileReply.Normal
        button(R.string.files_refresh).performClick()
        compose.waitUntil(10_000) { !files.state.value.busy && files.state.value.message == null }
    }

    @Test fun routingFailureDuringReplacementKeepsItsSpecificReason() {
        val session = openFilesInFolder()
        fixture.failRoute = true
        fixture.fileReply = FileReply.Hold
        interruptAndAwaitStaleList()
        fixture.releaseNodes()
        awaitCurrentList()
        button(R.string.workspace_reopen).performClick()
        compose.waitUntil(10_000) { session.files?.state?.value?.message == UiText.resource(R.string.relay_routing_failed) }
        button(R.string.relay_routing_failed).assertIsDisplayed()
        compose.runOnIdle { assertSame(session, workspace.selectedSession) }
        button(R.string.workspace_reopen).assertIsEnabled()
    }

    @Test fun refusalAfterInterruptedFirstListingPreservesTheExistingWindow() {
        fixture.fileReply = FileReply.Hold
        val session = open(DeviceTab.Files)
        compose.waitUntil(10_000) { fixture.heldList != null }
        interruptAndAwaitStaleList()
        fixture.releaseNodes()
        awaitCurrentList()
        fixture.refuseNextFiles = true
        button(R.string.workspace_reopen).performClick()
        compose.waitUntil(10_000) { session.files?.state?.value?.message == UiText.literal(FILES_REFUSAL) }
        buttonText(FILES_REFUSAL).assertIsDisplayed()
        compose.runOnIdle { assertSame(session, workspace.selectedSession) }
        button(R.string.workspace_reopen).assertIsEnabled()
    }

    @Test fun replacementListingTimeoutKeepsTheFolderAndRepeatedTapsOpenOneRelay() {
        val session = openFilesInFolder()
        val files = requireNotNull(session.files)
        interruptAndAwaitStaleList()
        fixture.releaseNodes()
        awaitCurrentList()
        fixture.fileReply = FileReply.Hold
        compose.runOnIdle {
            workspace.reopenFiles(session)
            workspace.reopenFiles(session)
        }
        compose.waitUntil(10_000) { fixture.heldList != null }
        button(R.string.files_refresh).assertIsNotEnabled()
        compose.waitUntil(45_000) { files.state.value.message == UiText.resource(R.string.files_timeout) }
        assertEquals(2, fixture.filesRelays.get())
        assertEquals(FOLDER, files.state.value.path)
        fixture.fileReply = FileReply.Normal
        button(R.string.workspace_reopen).assertIsEnabled().performClick()
        compose.waitUntil(10_000) { files.state.value.connected && !files.state.value.busy }
        assertEquals(listOf("ls", "ls"), fixture.successfulReplacementFileActions)
    }

    @Test fun callbacksFromAClosedWindowLeaveTheNewSessionWithTheSameIdAlone() {
        val old = openFilesInFolder()
        interruptAndAwaitStaleList()
        fixture.releaseNodes()
        awaitCurrentList()
        fixture.fileReply = FileReply.Hold
        button(R.string.workspace_reopen).performClick()
        compose.waitUntil(10_000) { fixture.heldList != null }
        val (socket, reply) = requireNotNull(fixture.heldList)
        compose.runOnIdle { workspace.closeSession(old.id) }
        fixture.fileReply = FileReply.Normal
        val current = open(DeviceTab.Files)
        compose.waitUntil(10_000) { current.files?.state?.value?.entries?.any { it.name == FOLDER } == true }
        socket.send(reply.put("dir", JSONArray()).toString().encodeUtf8())
        compose.runOnIdle {
            workspace.reopenFiles(old)
            assertEquals(old.id, current.id)
            assertSame(current, workspace.selectedSession)
        }
        assertEquals(3, fixture.filesRelays.get())
    }

    @Test fun lateSystemFileResultCannotConsumeTheNewPickerAfterReconnect() {
        val files = requireNotNull(openFilesInFolder().files)
        val context = compose.activity.applicationContext
        val oldUri = FixtureDocumentsProvider.addForTest(context, "old-source.bin", byteArrayOf(1), true, true)
        val newUri = FixtureDocumentsProvider.addForTest(context, "new-source.bin", byteArrayOf(2), true, true)
        button(R.string.files_upload).performClick()
        compose.waitUntil(10_000) { pickers.launched.size == 1 }
        val oldRequest = requireNotNull(files.state.value.uploadPickerRequest)
        interruptAndAwaitStaleList()
        fixture.releaseNodes()
        awaitCurrentList()
        button(R.string.workspace_reopen).performClick()
        compose.waitUntil(10_000) { files.state.value.connected && !files.state.value.busy }
        button(R.string.files_upload).performClick()
        compose.waitUntil(10_000) { pickers.launched.size == 2 }
        val newRequest = requireNotNull(files.state.value.uploadPickerRequest)
        assertNotEquals(pickers.launched[0], pickers.launched[1])
        compose.runOnIdle { pickers.deliver(0, oldUri) }
        files.uploadChosen(oldRequest, oldUri)
        assertSame(newRequest, files.state.value.uploadPickerRequest)
        assertNull(files.state.value.confirmation)
        val requestCode = pickers.launched[1]
        compose.runOnIdle {
            val saved = Bundle()
            pickers.activityResultRegistry.onSaveInstanceState(saved)
            pickerOwner.value = PickerRegistry().apply { activityResultRegistry.onRestoreInstanceState(saved) }
        }
        compose.runOnIdle {
            assertTrue("Restoring the registry must not relaunch the picker", pickers.launched.isEmpty())
            pickers.deliverCode(requestCode, newUri)
        }
        compose.waitUntil(10_000) { files.state.value.confirmation != null }
        assertEquals(newUri, files.state.value.confirmation?.source)
        assertEquals(listOf("ls"), fixture.successfulReplacementFileActions)
    }

    @Test fun pickerResultAndReopenFromAnOldProfileLeaveTheNewProfileAlone() {
        val session = openFilesInFolder()
        val files = requireNotNull(session.files)
        button(R.string.files_upload).performClick()
        compose.waitUntil(10_000) { pickers.launched.size == 1 }
        compose.runOnIdle {
            settings.activateProfile(originalProfile)
            workspace.switchProfile(originalProfile)
            workspace.reopenFiles(session)
        }
        val context = compose.activity.applicationContext
        val uri = FixtureDocumentsProvider.addForTest(context, "previous-profile.bin", byteArrayOf(3), true, true)
        compose.runOnIdle {
            pickers.deliver(0, uri)
            assertNull(workspace.selectedSession)
            assertTrue(workspace.sessions.isEmpty())
        }
        assertEquals(1, fixture.filesRelays.get())
        assertNull(files.state.value.confirmation)
    }

    private fun otherShell() = compose.runOnIdle {
        if (workspace.terminalShells[NODE] == TerminalShell.User) TerminalShell.Default else TerminalShell.User
    }

    private fun chooseShell(shell: TerminalShell) {
        compose.onNodeWithTag("terminal-shell").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("terminal-shell-${shell.name}").performClick()
    }

    @Test fun liveShellSwitchPreservesHistoryAndControlUntilConfirmedOnce() {
        requireModernTerminal()
        val session = open(DeviceTab.Terminal)
        val terminal = requireNotNull(session.terminal)
        val renderer = compose.runOnIdle { requireNotNull(terminal.renderer(compose.activity)) }
        compose.waitUntil(15_000) { terminal.state.value.ready && script(renderer, "typeof window.meshTerminal") == "object" }
        awaitOutput(renderer, FIRST_OUTPUT)
        compose.runOnIdle { assertTrue(terminal.sendInput("unfinished")) }
        compose.waitUntil(10_000) { fixture.terminalInput == listOf("unfinished") }
        val target = otherShell()
        val label = if (target == TerminalShell.User) R.string.terminal_shell_user else R.string.terminal_shell_default
        val warning = compose.activity.getString(R.string.terminal_shell_switch_warning, compose.activity.getString(label))
        val confirm = button(R.string.terminal_shell_switch)
        chooseShell(if (target == TerminalShell.User) TerminalShell.Default else TerminalShell.User)
        confirm.assertDoesNotExist()
        val ctrl = button(R.string.terminal_ctrl)
        ctrl.performScrollTo().performClick()
        chooseShell(target)
        buttonText(warning).assertIsDisplayed()
        button(R.string.terminal_cancel).performClick()
        confirm.assertDoesNotExist()
        chooseShell(target)
        buttonText(warning).assertIsDisplayed()
        pressBack()
        confirm.assertDoesNotExist()
        ctrl.assertIsSelected()
        compose.runOnIdle {
            assertSame(session, workspace.selectedSession)
            assertSame(renderer, terminal.renderer(compose.activity))
            assertTrue(terminal.state.value.ready)
            renderer.key("c")
        }
        compose.waitUntil(5_000) { fixture.terminalInput == listOf("unfinished", "\u0003") }
        awaitOutput(renderer, FIRST_OUTPUT)
        assertEquals(1, fixture.terminalRelays.get())

        chooseShell(target)
        val click = requireNotNull(confirm.assertIsDisplayed().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle { click(); click() }
        compose.waitUntil(10_000) { fixture.terminalUsages.size == 2 }
        compose.runOnIdle {
            assertNotSame(session, workspace.selectedSession)
            assertEquals(target, workspace.terminalShells[NODE])
        }
        assertEquals(target.usage, fixture.terminalUsages.last())
        assertEquals(2, fixture.terminalRelays.get())
        assertEquals(listOf("unfinished", "\u0003"), fixture.terminalInput)
    }

    @Test fun lateShellConfirmationCannotReplaceAReturnedTabOrReconnectedShell() {
        requireModernTerminal()
        val session = open(DeviceTab.Terminal)
        val terminal = requireNotNull(session.terminal)
        compose.waitUntil(15_000) { terminal.state.value.ready }
        val confirm = button(R.string.terminal_shell_switch)
        fun request(): () -> Boolean {
            chooseShell(otherShell())
            return requireNotNull(confirm.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        }
        val oldTabClick = request()
        compose.runOnIdle {
            assertTrue(workspace.selectTab(DeviceTab.Overview))
            oldTabClick() // The original button is still attached until the next frame.
            assertEquals(DeviceTab.Overview, workspace.deviceTab)
        }
        confirm.assertDoesNotExist()
        compose.runOnIdle { assertSame(session, workspace.selectSession(session.id)) }
        confirm.assertDoesNotExist()

        val oldRelayClick = request()
        compose.runOnIdle {
            terminal.disconnect()
            assertTrue(terminal.reconnect("fresh shell"))
            oldRelayClick() // Before Compose gets a chance to remove the old dialog.
        }
        confirm.assertDoesNotExist()
        compose.waitUntil(10_000) { terminal.state.value.ready }
        compose.runOnIdle { assertSame(session, workspace.selectedSession) }
        assertEquals(2, fixture.terminalRelays.get())
        assertTrue(fixture.terminalInput.isEmpty())
    }

    @Test fun blockedShellSwitchKeepsTheTerminalAndAnAllowedSwitchStartsAFreshShell() {
        requireModernTerminal()
        val session = open(DeviceTab.Terminal)
        val terminal = requireNotNull(session.terminal)
        val renderer = compose.runOnIdle { requireNotNull(terminal.renderer(compose.activity)) }
        compose.waitUntil(15_000) { terminal.state.value.ready && script(renderer, "typeof window.meshTerminal") == "object" }
        awaitOutput(renderer, FIRST_OUTPUT)
        compose.runOnIdle { assertTrue(terminal.sendInput(COMMAND)) }
        compose.waitUntil(10_000) { fixture.terminalInput == listOf(COMMAND) }
        interruptAndAwaitStaleList()
        val picker = compose.onNodeWithTag("terminal-shell")
        picker.assertIsNotEnabled()
        compose.runOnIdle {
            assertFalse(workspace.selectTerminalShell(session, TerminalShell.User))
            assertSame(session, workspace.selectedSession)
            workspace.message = null
        }
        fixture.releaseNodes(MeshRights.REMOTE_CONTROL or MeshRights.NO_TERMINAL)
        awaitCurrentList()
        picker.assertIsNotEnabled()
        compose.runOnIdle {
            assertFalse(workspace.selectTerminalShell(session, TerminalShell.User))
            assertSame(session, workspace.selectedSession)
            workspace.message = null
        }
        awaitOutput(renderer, FIRST_OUTPUT)
        interruptAndAwaitStaleList()
        fixture.releaseNodes()
        awaitCurrentList()
        compose.runOnIdle {
            assertTrue(workspace.selectTab(DeviceTab.Files))
            assertSame(session, workspace.selectSession(session.id))
        }
        assertTrue(terminal.state.value.canReconnect)
        chooseShell(otherShell())
        button(R.string.terminal_shell_switch).assertDoesNotExist()
        compose.waitUntil(10_000) { fixture.terminalRelays.get() == 2 }
        compose.runOnIdle {
            val replacement = requireNotNull(workspace.selectedSession)
            assertNotSame(session, replacement)
            workspace.browseDevices()
            workspace.openDevice(workspace.client.clientState.value.devices.single { it.nodeId == NODE })
            assertSame(replacement, workspace.selectedSession)
        }
        assertEquals(listOf(COMMAND), fixture.terminalInput)
    }

    private fun requireModernTerminal() {
        val version = runCatching { WebView.getCurrentWebViewPackage()?.versionName }.getOrNull()
        val major = version?.substringBefore('.')?.toIntOrNull()
        assumeFalse("The terminal renderer needs Chromium 80 or newer ($version)", major != null && major < 80)
    }

    private fun openFilesInFolder(connectWithoutScreen: Boolean = false): OpenSession {
        val session = open(DeviceTab.Files)
        val files = requireNotNull(session.files)
        if (connectWithoutScreen) compose.runOnIdle { files.connect() }
        compose.waitUntil(10_000) { files.state.value.entries.any { it.name == FOLDER } }
        files.open(files.state.value.entries.single { it.name == FOLDER })
        compose.waitUntil(10_000) { files.state.value.path == FOLDER && !files.state.value.busy }
        return session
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

    private fun handoffAndAwaitStaleList(newNetworkFirst: Boolean) {
        val old = syntheticNetwork(201)
        val replacement = syntheticNetwork(202)
        val changes = networkChanges(old)
        fixture.silenceControl()
        compose.runOnIdle {
            if (newNetworkFirst) changes.onAvailable(replacement)
            changes.onLost(old)
            if (!newNetworkFirst) changes.onAvailable(replacement)
        }
        compose.waitUntil(5_000) { fixture.controlChecks.size == 1 }
        assertEquals(1, fixture.controlConnections.get())
        assertTrue(workspace.client.clientState.value.devicesCurrent)
        compose.waitUntil(12_000) {
            fixture.nodesWithheld && workspace.client.clientState.value.let { it.socketConnected && !it.devicesCurrent }
        }
    }

    private fun networkChanges(initial: Network) = DefaultNetworkChanges(
        initial, workspace.scope,
        onLossPending = { workspace.client.onDefaultNetworkLossPending() },
        onOnline = { workspace.client.onNetworkAvailable() },
        onOffline = { workspace.client.onNetworkLost() },
        onHandoff = { workspace.client.onDefaultNetworkChanged() },
    )

    private fun syntheticNetwork(id: Int): Network {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeInt(id)
            parcel.setDataPosition(0)
            Network.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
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

    private class PickerRegistry : ActivityResultRegistryOwner {
        val launched = CopyOnWriteArrayList<Int>()
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                options: ActivityOptionsCompat?,
            ) {
                check(contract is ActivityResultContracts.OpenDocument)
                launched += requestCode
            }
        }

        fun deliver(index: Int, uri: Uri) = deliverCode(launched[index], uri)

        fun deliverCode(requestCode: Int, uri: Uri) {
            assertTrue(activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri)))
        }
    }

    private enum class FileReply { Normal, Hold, Invalid, Oversized }

    private class Fixture : AutoCloseable {
        private val server = MockWebServer()
        private val sockets = CopyOnWriteArrayList<WebSocket>()
        private var rights = MeshRights.REMOTE_CONTROL
        private var present = true
        private var hold = false
        private var pendingNodes: Pair<WebSocket, JSONObject>? = null
        @Volatile private var control: WebSocket? = null
        @Volatile private var silentControl: WebSocket? = null
        @Volatile private var terminal: WebSocket? = null
        @Volatile private var waitingDesktop: WebSocket? = null
        @Volatile var holdDesktopApproval = false
        @Volatile var refuseNextFiles = false
        @Volatile var fileReply = FileReply.Normal
        @Volatile var heldList: Pair<WebSocket, JSONObject>? = null
        @Volatile var failRoute = false
        val nodesWithheld: Boolean get() = synchronized(this) { pendingNodes != null }
        val url: String get() = server.url("/").toString()
        val controlConnections = AtomicInteger()
        val controlChecks = CopyOnWriteArrayList<Pair<WebSocket, String>>()
        val desktopRelays = AtomicInteger()
        val desktopKeys = CopyOnWriteArrayList<ByteString>()
        val displayRequests = AtomicInteger()
        val desktopConsentFlags = CopyOnWriteArrayList<Int>()
        val terminalRelays = AtomicInteger()
        val terminalUsages = CopyOnWriteArrayList<Int>()
        val filesRelays = AtomicInteger()
        val terminalInput = CopyOnWriteArrayList<String>()
        val createdPaths = CopyOnWriteArrayList<String>()
        val successfulReplacementFileActions = CopyOnWriteArrayList<String>()

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = requireNotNull(request.requestUrl)
                    val listener = when (url.encodedPath) {
                        "/control.ashx" -> {
                            controlConnections.incrementAndGet()
                            controlListener()
                        }
                        "/meshrelay.ashx" -> when (url.queryParameter("p")) {
                            "1", "8" -> terminalListener()
                            "2" -> desktopListener()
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

        @Synchronized fun silenceControl() {
            hold = true
            silentControl = checkNotNull(control)
        }

        fun replyToControlCheck(probe: Pair<WebSocket, String>) {
            val (socket, tag) = probe
            check(socket.send(JSONObject().put("action", "meshes").put("tag", tag).put("meshes", JSONArray()).toString()))
        }

        fun closeTerminal() { check(requireNotNull(terminal).close(1000, null)) }

        fun denyDesktop() {
            check(requireNotNull(waitingDesktop).send("""{"ctrlChannel":"102938","type":"console","msgid":2}"""))
        }

        fun closeAfterSize(reason: String) {
            val socket = requireNotNull(waitingDesktop)
            check(socket.send(desktopTestSize))
            check(socket.close(1000, reason))
        }

        fun approveDesktop() = requireNotNull(waitingDesktop).sendDesktopFrame()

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
                val tag = request.optString("tag")
                if (request.optString("action") == "meshes" && tag.startsWith(MeshCentralClient.CONTROL_HANDOFF_TAG_PREFIX)) {
                    val check = webSocket to tag
                    controlChecks += check
                    if (webSocket !== silentControl) replyToControlCheck(check)
                    return
                }
                if (webSocket === silentControl) return
                when (request.optString("action")) {
                    "msg" -> if (failRoute && request.optString("type") == "tunnel") {
                        webSocket.send(JSONObject().put("action", "msg").put("responseid", request.getString("responseid"))
                            .put("result", "No route").toString())
                    }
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
                if (text == "1" || text == "8") {
                    terminalUsages += text.toInt()
                    val output = if (number == 1) "$FIRST_OUTPUT\r\n" + (1..120).joinToString("\r\n") { "before-drop-$it" }
                    else "after-reconnect"
                    webSocket.send("$output\r\n".encodeUtf8())
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { terminalInput += bytes.utf8() }
        }

        private fun desktopListener() = object : FixtureListener() {
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                when (bytes[1].toInt()) {
                    KvmPacketParser.COMMAND_INPUT_KEY, KvmPacketParser.COMMAND_UNICODE -> desktopKeys += bytes
                    KvmPacketParser.COMMAND_DISPLAYS -> displayRequests.incrementAndGet()
                }
            }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                super.onOpen(webSocket, response)
                desktopRelays.incrementAndGet()
                webSocket.send("c")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.startsWith("{")) {
                    val options = JSONObject(text)
                    if (options.optString("type") == "options") desktopConsentFlags += options.optInt("consent")
                }
                if (text != "2") return
                if (holdDesktopApproval) {
                    waitingDesktop = webSocket
                    webSocket.send("""{"ctrlChannel":"102938","type":"console","msgid":1}""")
                } else {
                    webSocket.sendDesktopFrame()
                }
            }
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
                        val dir = when (fileReply) {
                            FileReply.Hold -> { heldList = webSocket to request; return }
                            FileReply.Invalid -> JSONObject.NULL
                            FileReply.Oversized -> JSONArray().apply {
                                repeat(20_001) { put(JSONObject().put("n", "entry-$it").put("t", 3)) }
                            }
                            FileReply.Normal -> JSONArray().apply {
                                when (request.getString("path")) {
                                    "" -> put(JSONObject().put("n", FOLDER).put("t", 2))
                                    FOLDER -> {
                                        put(JSONObject().put("n", "old-file.bin").put("t", 3).put("s", 1))
                                        if (createdPaths.contains("$FOLDER/$NEW_FOLDER")) {
                                            put(JSONObject().put("n", NEW_FOLDER).put("t", 2))
                                        }
                                    }
                                }
                            }
                        }
                        webSocket.send(request.put("dir", dir).toString().encodeUtf8())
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
