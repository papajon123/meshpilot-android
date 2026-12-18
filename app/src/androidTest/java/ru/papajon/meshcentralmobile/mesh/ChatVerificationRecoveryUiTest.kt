package ru.papajon.meshcentralmobile.mesh

import android.app.Application
import android.net.ConnectivityManager
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.WebSocket
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.mesh.chat.ChatController
import ru.papajon.meshcentralmobile.mesh.chat.ChatPhase
import ru.papajon.meshcentralmobile.mesh.tls.spkiSha256
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.settings.AppLockController
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import ru.papajon.meshcentralmobile.ui.MeshCentralApp
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme
import ru.papajon.meshcentralmobile.update.UpdatePreferences
import ru.papajon.meshcentralmobile.update.UpdatePreferencesStore
import ru.papajon.meshcentralmobile.workspace.ConnectionWorkspace
import ru.papajon.meshcentralmobile.workspace.DefaultNetworkChanges

/** The normal workspace, device list and sign-in form against a synthetic MeshCentral server. */
class ChatVerificationRecoveryUiTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private lateinit var fixture: ChatRelayFixture
    private lateinit var workspace: ConnectionWorkspace
    private lateinit var settings: SettingsRepository
    private lateinit var originalProfile: String
    private lateinit var testProfile: String
    private lateinit var updates: UpdatePreferencesStore
    private lateinit var savedUpdates: UpdatePreferences
    private lateinit var chat: ChatController
    private lateinit var primary: WebSocket
    private val code = "412376"

    @Before fun openChat() {
        fixture = ChatRelayFixture()
        val app = ui.activity.application as Application
        updates = UpdatePreferencesStore(app)
        savedUpdates = updates.load()
        updates.save(savedUpdates.copy(enabled = false, consentVersionCode = 1))
        settings = SettingsRepository(app)
        originalProfile = settings.activeProfile.id
        testProfile = settings.createProfile("Chat verification test", fixture.url, onboardingCompleted = true).id
        assertTrue(settings.activateProfile(testProfile))
        settings.updatePinnedServerKey(spkiSha256(fixture.certificate.certificate))
        ui.runOnIdle {
            workspace = ConnectionWorkspace.get(app)
            workspace.switchProfile(testProfile)
            workspace.message = null
        }
        val vault = workspace.credentialVault
        val lock = AppLockController(settings, vault)
        ui.setContent {
            MeshCentralMobileTheme {
                MeshCentralApp(settingsRepository = settings, secureVault = vault, appLockController = lock,
                    onScreenshotBlockingChanged = {}, onBiometricUnlockRequested = { it(false, null) },
                    onRemoteFullscreenChanged = {})
            }
        }
        ui.runOnIdle { workspace.client.login(fixture.url, "fixture-admin", "synthetic-password", rememberDevice = false) }
        until { workspace.client.clientState.value.devicesCurrent }
        primary = fixture.controls.single()

        val deviceTag = "device-row-${ChatRelayFixture.NODE_ID}"
        ui.onNodeWithTag("devices-list").performScrollToNode(hasTestTag(deviceTag))
        ui.onNodeWithTag(deviceTag).performClick()
        ui.onNodeWithTag("device-tool-Chat").performScrollTo().performClick()
        until { workspace.selectedSession?.chat?.state?.value?.phase == ChatPhase.Connected }
        chat = requireNotNull(workspace.selectedSession?.chat)
        ui.onNodeWithTag("chat-input").performTextInput("Sent before handoff")
        ui.onNodeWithTag("chat-input").performImeAction()
        until { outgoingCount() == 1 }
        ui.onNodeWithTag("chat-input").performTextInput("Unsent draft")

        fixture.reopenBrowserAfterLoss = true
        ui.runOnIdle { workspace.client.onDefaultNetworkChanged() }
        fixture.issuedAdminCookie = "synthetic-route-cookie"
        fixture.requiredAdminCookie = fixture.issuedAdminCookie
        fixture.dropRelays()
        until { fixture.adminRequests.size == 2 && chat.state.value.phase == ChatPhase.Connected &&
            fixture.liveControls == setOf(primary) }
    }

    @After fun cleanup() {
        ui.activityRule.scenario.close()
        if (::workspace.isInitialized) InstrumentationRegistry.getInstrumentation().runOnMainSync {
            workspace.client.logout(true)
            workspace.switchProfile(originalProfile)
            workspace.message = null
        }
        if (::testProfile.isInitialized) {
            settings.activateProfile(originalProfile)
            settings.removeProfile(testProfile)
        }
        if (::savedUpdates.isInitialized) updates.save(savedUpdates)
        if (::fixture.isInitialized) fixture.close()
    }

    @Test fun closedChatCanReauthenticateFromDeviceListAfterOffline() {
        challengeChat()
        text(R.string.chat_close).performClick()
        ui.onNodeWithTag("chat-confirm-close").performClick()
        until { chat.state.value.phase == ChatPhase.Closed && workspace.sessions.none { it.chat != null } }
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.device_back)).performClick()
        ui.onNodeWithTag("devices-list").assertIsDisplayed()
        text(R.string.devices_sign_in_action).assertDoesNotExist()
        assertEquals(setOf(primary), fixture.liveControls)
        assertTrue(workspace.client.clientState.value.devicesCurrent)

        disconnectAndRestoreNetwork()
        openVerificationFromUnavailableScreen()
        cancelVerification()
        openVerificationFromUnavailableScreen()
        submitVerificationCode()
    }

    @Test fun openChatCanReauthenticateAfterOfflineAndCancelBackToUnavailableDevice() {
        challengeChat()
        disconnectAndRestoreNetwork()
        assertEquals(ChatPhase.SignInRequired, chat.state.value.phase)
        assertEquals("Unsent draft", chat.state.value.draft)
        ui.onNodeWithTag("chat-sign-in").assertIsEnabled().performClick()
        assertVerificationForm()
        cancelVerification()
        until { chat.state.value.phase == ChatPhase.Closed }
        openVerificationFromUnavailableScreen()
        submitVerificationCode()
    }

    @Test fun interruptedChatCodeAllowsFreshManualSignInAfterNetworkReturns() {
        openChatCodeForm()
        val client = workspace.client
        assertTrue(settings.allowsAutomaticSignIn(testProfile))
        fixture.holdUserInfo = true
        enterCode(code)
        awaitCodeDispatch()

        val network = requireNotNull(ui.activity.getSystemService(ConnectivityManager::class.java).activeNetwork)
        val changes = DefaultNetworkChanges(network, workspace.scope,
            client::onDefaultNetworkLossPending, client::onNetworkAvailable,
            client::onNetworkLost, client::onDefaultNetworkChanged)
        ui.runOnIdle {
            client.onAppBackground()
            changes.onLost(network)
        }
        until { fixture.liveControls.isEmpty() }
        ui.runOnIdle {
            client.onAppForeground()
            changes.onAvailable(network)
            client.onAppForeground()
        }
        ui.runOnIdle {
            assertEquals(ConnectionState.Failed, client.clientState.value.connectionState)
            assertTrue(client.clientState.value.controlVerificationRequired)
            assertEquals(4, fixture.controlRequests.size)
        }
        text(R.string.login_action_sign_in_with_code).performScrollTo().assertIsNotEnabled()
        fixture.holdUserInfo = false
        val freshCode = "823914"
        fixture.requiredControlCode = freshCode
        submitVerificationCode(freshCode, expectedRequests = 5)
    }

    @Test fun offlineSubmissionDispatchesOnceAndAcceptsDelayedReplyAcrossBriefHandoff() {
        openChatCodeForm()
        val client = workspace.client
        fixture.holdUserInfo = true
        ui.runOnIdle { client.onNetworkLost() }
        enterCode(code)
        until { client.clientState.value.connectionState == ConnectionState.Reconnecting }
        assertEquals(3, fixture.controlRequests.size)
        ui.runOnIdle { client.onNetworkAvailable() }
        awaitCodeDispatch()
        val socket = fixture.liveControls.single()
        ui.runOnIdle {
            client.onDefaultNetworkLossPending()
            client.onDefaultNetworkChanged()
        }
        fixture.publishUserInfo()
        until { client.clientState.value.devicesCurrent && !client.clientState.value.chatVerificationPending }
        assertEquals(setOf(socket), fixture.liveControls)
        assertEquals(4, fixture.controlRequests.size)
    }

    @Test fun cancellingDispatchedCodeCannotResumeOnNetworkReturn() {
        openChatCodeForm()
        fixture.holdUserInfo = true
        enterCode(code)
        awaitCodeDispatch()
        cancelVerification(expectedRequests = 4)
        until { fixture.liveControls.isEmpty() }
        ui.runOnIdle {
            workspace.client.onNetworkLost()
            workspace.client.onNetworkAvailable()
            workspace.client.onAppForeground()
        }
        text(R.string.login_two_factor_title).assertDoesNotExist()
        assertTrue(workspace.client.clientState.value.controlVerificationRequired)
        assertEquals(4, fixture.controlRequests.size)
    }

    private fun openChatCodeForm() {
        challengeChat()
        disconnectAndRestoreNetwork()
        ui.onNodeWithTag("chat-sign-in").assertIsEnabled().performClick()
        assertVerificationForm()
    }

    private fun awaitCodeDispatch() {
        until { fixture.controlRequests.size == 4 && fixture.liveControls.size == 1 &&
            workspace.client.clientState.value.socketConnected }
        assertTrue(workspace.client.clientState.value.chatVerificationPending)
        assertEquals(MeshAuth.headerValue("fixture-admin", "synthetic-password", code),
            fixture.controlRequests.last().getHeader(MeshCentralClient.HEADER_MESH_AUTH))
    }

    @Test fun verificationAfterSilentHandoffDoesNotFollowAProfileSwitch() {
        challengeChat()
        fixture.answerControlChecks = false
        ui.runOnIdle { workspace.client.onDefaultNetworkChanged() }
        until { workspace.client.clientState.value.controlVerificationRequired && fixture.liveControls.isEmpty() }
        assertEquals(3, fixture.controlRequests.size)
        val oldClient = workspace.client
        ChatRelayFixture().use { replacement ->
            val next = settings.createProfile("Other verification test", replacement.url, onboardingCompleted = true).id
            try {
                ui.runOnIdle {
                    assertTrue(settings.activateProfile(next))
                    workspace.switchProfile(next)
                    settings.updatePinnedServerKey(spkiSha256(replacement.certificate.certificate))
                }
                until { chat.state.value.phase == ChatPhase.Closed }
                ui.runOnIdle {
                    assertFalse(oldClient.beginControlSignIn())
                    assertFalse(workspace.client.beginControlSignIn())
                    workspace.client.configureServer(replacement.url)
                    workspace.client.setPinnedServerKey(spkiSha256(replacement.certificate.certificate))
                    workspace.client.login(replacement.url, "second-admin", "synthetic-new-password", rememberDevice = false)
                }
                until { workspace.client.clientState.value.devicesCurrent }
                assertFalse(workspace.client.clientState.value.chatVerificationPending)
                assertNull(workspace.client.clientState.value.twoFactorChallenge)
                assertEquals(3, fixture.controlRequests.size)
                assertEquals(MeshAuth.headerValue("second-admin", "synthetic-new-password"),
                    replacement.controlRequests.single().getHeader(MeshCentralClient.HEADER_MESH_AUTH))
            } finally {
                ui.runOnIdle {
                    workspace.client.logout(true)
                    settings.activateProfile(testProfile)
                    workspace.switchProfile(testProfile)
                }
                settings.removeProfile(next)
            }
        }
    }

    private fun challengeChat() {
        fixture.requiredControlCode = code
        ui.runOnIdle { workspace.client.onDefaultNetworkChanged() }
        fixture.dropRelays()
        until { chat.state.value.phase == ChatPhase.SignInRequired }
        until { text(R.string.chat_sign_in_required).isDisplayed() }
        assertEquals(setOf(primary), fixture.liveControls)
        assertEquals(3, fixture.controlRequests.size)
        assertTrue(workspace.client.clientState.value.devicesCurrent)
        assertFalse(workspace.client.clientState.value.controlVerificationRequired)
    }

    private fun disconnectAndRestoreNetwork() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("realOffline") == "true") {
            val connectivity = ui.activity.getSystemService(ConnectivityManager::class.java)
            fun svc(command: String) {
                ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("svc $command"))
                    .use { it.readBytes() }
            }
            try {
                assertNotNull(connectivity.activeNetwork)
                svc("data disable")
                svc("wifi disable")
                until { connectivity.activeNetwork == null && fixture.liveControls.isEmpty() }
            } finally {
                svc("data enable")
                svc("wifi enable")
            }
            until { connectivity.activeNetwork != null }
        } else {
            ui.runOnIdle { workspace.client.onNetworkLost() }
            until { fixture.liveControls.isEmpty() }
            ui.runOnIdle { workspace.client.onNetworkAvailable() }
        }
        until { workspace.client.clientState.value.connectionState == ConnectionState.Failed }
        assertTrue(workspace.client.clientState.value.controlVerificationRequired)
        assertFalse(workspace.client.clientState.value.devicesCurrent)
        assertEquals(3, fixture.controlRequests.size)
    }

    private fun openVerificationFromUnavailableScreen() {
        until { text(R.string.runtime_auth_two_factor_required).isDisplayed() }
        text(R.string.devices_sign_in_action).assertIsEnabled().performClick()
        assertVerificationForm()
    }

    private fun assertVerificationForm() {
        text(R.string.login_two_factor_title).performScrollTo().assertIsDisplayed()
        text(R.string.login_action_sign_in_with_code).performScrollTo().assertIsNotEnabled()
        assertTrue(fixture.liveControls.isEmpty())
        assertEquals(3, fixture.controlRequests.size)
    }

    private fun cancelVerification(expectedRequests: Int = 3) {
        text(R.string.login_continue_without).performScrollTo().performClick()
        text(R.string.login_two_factor_title).assertDoesNotExist()
        assertTrue(workspace.client.clientState.value.controlVerificationRequired)
        assertEquals(expectedRequests, fixture.controlRequests.size)
    }

    private fun enterCode(value: String) {
        ui.onNode(hasSetTextAction()).performTextInput(value)
        text(R.string.login_action_sign_in_with_code).performScrollTo().assertIsEnabled().performClick()
    }

    private fun submitVerificationCode(value: String = code, expectedRequests: Int = 4) {
        enterCode(value)
        until { workspace.client.clientState.value.devicesCurrent && !workspace.client.clientState.value.chatVerificationPending }
        assertEquals(expectedRequests, fixture.controlRequests.size)
        assertEquals(MeshAuth.headerValue("fixture-admin", "synthetic-password", value),
            fixture.controlRequests.last().getHeader(MeshCentralClient.HEADER_MESH_AUTH))
        assertNull(workspace.client.clientState.value.twoFactorChallenge)
        assertEquals(1, outgoingCount())
    }

    private fun outgoingCount() = fixture.chatFrames.count { JSONObject(it).optString("msg") == "Sent before handoff" }
    private fun until(predicate: () -> Boolean) = ui.waitUntil(15_000, predicate)
    private fun text(id: Int) = ui.onNodeWithText(ui.activity.getString(id))
}
