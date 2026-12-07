package ru.papajon.meshcentralmobile.security

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.MeshCentralClient
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import java.util.UUID

class CredentialAcceptanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun delayedAcceptanceOfSavedLoginKeepsIndependentlyWrittenRecord() =
        verifyIndependentReplacement(useStoredLogin = true)

    @Test fun delayedAcceptanceOfTypedLoginKeepsIndependentlyWrittenRecord() =
        verifyIndependentReplacement(useStoredLogin = false)

    private fun verifyIndependentReplacement(useStoredLogin: Boolean) = withRecoveredClient { fixture ->
        val firstSocket = fixture.start("fixture-a", useStoredLogin)
        SecureVault(context, fixture.id).saveCredentials("fixture-b", "synthetic", fixture.serverUrl)
        assertEquals("fixture-b", fixture.vault.getCredentials(fixture.serverUrl)?.username)
        assertFalse(fixture.settings.allowsAutomaticSignIn(fixture.id))

        assertTrue(firstSocket.send(acceptance("fixture-a")))
        assertEquals("user/test/fixture-a", fixture.awaitAcceptedUser())
        assertEquals("fixture-b", fixture.vault.getCredentials(fixture.serverUrl)?.username)
        assertFalse(SettingsRepository(context, fixture.settingsName).allowsAutomaticSignIn(fixture.id))
    }

    @Test fun newExplicitAttemptCanSaveAfterReplacingThePreviousAttempt() = withRecoveredClient { fixture ->
        val firstSocket = fixture.start("fixture-a", useStoredLogin = true)
        val secondSocket = fixture.start("fixture-b", useStoredLogin = false)
        firstSocket.send(acceptance("fixture-a"))
        assertFalse(fixture.settings.allowsAutomaticSignIn(fixture.id))
        assertTrue(secondSocket.send(acceptance("fixture-b")))
        assertEquals("user/test/fixture-b", fixture.awaitAcceptedUser())
        assertEquals("fixture-b", fixture.vault.getCredentials(fixture.serverUrl)?.username)
        assertTrue(SettingsRepository(context, fixture.settingsName).allowsAutomaticSignIn(fixture.id))
    }

    private fun withRecoveredClient(check: (RecoveredClient) -> Unit) {
        MockWebServer().use { listener ->
            val preferencesName = "accepted-record-" + UUID.randomUUID()
            val initial = SettingsRepository(context, preferencesName)
            val profile = initial.createProfile("Accepted record fixture", "https://archive.example.invalid/", true)
            val serverUrl = listener.url("/").toString()
            val vault = SecureVault(context, profile.id)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val client = MeshCentralClient(vault, scope)
            try {
                initial.activateProfile(profile.id)
                initial.updateServerUrl(serverUrl)
                val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
                assertTrue(preferences.edit().putString("server_profiles_v1", "{").commit())
                val settings = SettingsRepository(context, preferencesName)
                settings.saveServerAddress(serverUrl, completeSetup = true)
                val operation = settings.credentialOperation(CredentialOperation(), settings.activeProfile)
                vault.saveCredentials("fixture-a", "synthetic", serverUrl)
                assertFalse(settings.allowsAutomaticSignIn(profile.id))
                instrumentation.runOnMainSync {
                    client.configureProfileServer(serverUrl, operation,
                        allowsAutomaticSignIn = { settings.allowsAutomaticSignIn(profile.id) },
                        explicitSignInChallenge = { settings.explicitSignInChallenge(profile.id) },
                    )
                }
                check(RecoveredClient(profile.id, serverUrl, preferencesName, settings, vault, operation, client, listener))
            } finally {
                instrumentation.runOnMainSync { client.close() }
                scope.cancel()
                vault.clearCredentials()
                context.deleteSharedPreferences(preferencesName)
            }
        }
    }

    private inner class RecoveredClient(
        val id: String, val serverUrl: String, val settingsName: String, val settings: SettingsRepository,
        val vault: SecureVault, val operation: CredentialOperation, val client: MeshCentralClient,
        val listener: MockWebServer,
    ) {
        fun start(account: String, useStoredLogin: Boolean): WebSocket {
            val opened = CompletableDeferred<WebSocket>()
            val before = listener.requestCount
            listener.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened.complete(webSocket)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            }))
            instrumentation.runOnMainSync {
                client.loginFrom(operation, serverUrl, account, "synthetic", checkSavedCredentials = useStoredLogin)
            }
            return runBlocking { withTimeout(7_500) { opened.await() } }.also {
                assertEquals(before + 1, listener.requestCount)
            }
        }

        fun awaitAcceptedUser(): String? = runBlocking {
            withTimeout(7_500) { client.clientState.first { !it.requiresSignIn }.userId }
        }
    }

    private fun acceptance(account: String) =
        """{"action":"userinfo","userinfo":{"_id":"user/test/$account","name":"$account"}}"""
}
