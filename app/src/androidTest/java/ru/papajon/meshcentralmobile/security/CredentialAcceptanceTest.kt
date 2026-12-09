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
import ru.papajon.meshcentralmobile.model.StoredCredentials
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import java.security.ProviderException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator

class CredentialAcceptanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val previousCredentials = StoredCredentials("fixture-a", "synthetic-previous")
    private val newCredentials = StoredCredentials("fixture-b", "synthetic-new")

    @Test fun delayedAcceptanceOfSavedLoginKeepsIndependentlyWrittenRecord() =
        verifyIndependentReplacement(useStoredLogin = true)

    @Test fun delayedAcceptanceOfTypedLoginKeepsIndependentlyWrittenRecord() =
        verifyIndependentReplacement(useStoredLogin = false)

    private fun verifyIndependentReplacement(useStoredLogin: Boolean) = withProfileClient { fixture ->
        val firstSocket = fixture.start(previousCredentials, useStoredLogin)
        SecureVault(context, fixture.id).saveCredentials(newCredentials.username, newCredentials.password, fixture.serverUrl)
        fixture.assertStoredCredentials(newCredentials)
        assertFalse(fixture.settings.allowsAutomaticSignIn(fixture.id))

        assertTrue(firstSocket.send(acceptance("fixture-a")))
        assertEquals("user/test/fixture-a", fixture.awaitAcceptedUser())
        fixture.assertStoredCredentials(newCredentials)
        assertFalse(SettingsRepository(context, fixture.settingsName).allowsAutomaticSignIn(fixture.id))
    }

    @Test fun newExplicitAttemptCanSaveAfterReplacingThePreviousAttempt() = withProfileClient { fixture ->
        val firstSocket = fixture.start(previousCredentials, useStoredLogin = true)
        val secondSocket = fixture.start(newCredentials, useStoredLogin = false)
        firstSocket.send(acceptance("fixture-a"))
        assertFalse(fixture.settings.allowsAutomaticSignIn(fixture.id))
        assertTrue(secondSocket.send(acceptance("fixture-b")))
        assertEquals("user/test/fixture-b", fixture.awaitAcceptedUser())
        fixture.assertStoredCredentials(newCredentials)
        assertTrue(SettingsRepository(context, fixture.settingsName).allowsAutomaticSignIn(fixture.id))
    }

    @Test fun ordinarySignInPublishesAfterCredentialSave() = verifySaveOrdering(failSave = false)

    @Test fun ordinarySignInPublishesAfterFailedCredentialSave() = verifySaveOrdering(failSave = true)

    private fun verifySaveOrdering(failSave: Boolean) {
        val material = KeyGenerator.getInstance("AES").generateKey()
        val armed = AtomicBoolean(false)
        val saving = CountDownLatch(1)
        val release = CountDownLatch(1)
        val keys = VaultKeyAccess({
            if (armed.get()) {
                // Hold only the local write so the observation cannot depend on storage speed.
                saving.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                if (failSave) throw ProviderException()
            }
            material
        }, { error("Unexpected key creation") }, false)
        withProfileClient(recoverAddress = false, keys = keys) { fixture ->
            val socket = fixture.start(newCredentials, useStoredLogin = false)
            armed.set(true)
            try {
                assertTrue(socket.send(acceptance("fixture-b")))
                assertTrue("Credential save was not attempted", saving.await(5, TimeUnit.SECONDS))
                assertTrue("Accepted state appeared before save completed", fixture.client.clientState.value.requiresSignIn)
                assertNull(fixture.client.clientState.value.userId)
            } finally {
                release.countDown()
            }
            assertEquals("user/test/fixture-b", fixture.awaitAcceptedUser())
            armed.set(false)
            fixture.assertStoredCredentials(if (failSave) previousCredentials else newCredentials)
            assertEquals(failSave, fixture.client.consumeSavedSignInWriteFailure())
        }
    }

    private fun withProfileClient(
        recoverAddress: Boolean = true, keys: VaultKeyAccess? = null, check: (ProfileClient) -> Unit,
    ) {
        MockWebServer().use { listener ->
            val preferencesName = "accepted-record-" + UUID.randomUUID()
            val initial = SettingsRepository(context, preferencesName)
            val profile = initial.createProfile("Accepted record fixture", "https://archive.example.invalid/", true)
            val serverUrl = listener.url("/").toString()
            val vaultPreferences = "$preferencesName-vault"
            val vault = if (keys == null) SecureVault(context, profile.id)
                else SecureVault(context, profile.id, vaultPreferences, false, keys)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val client = MeshCentralClient(vault, scope)
            try {
                initial.activateProfile(profile.id)
                initial.updateServerUrl(serverUrl)
                val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
                if (recoverAddress) assertTrue(preferences.edit().putString("server_profiles_v1", "{").commit())
                val settings = SettingsRepository(context, preferencesName)
                if (recoverAddress) settings.saveServerAddress(serverUrl, completeSetup = true)
                val operation = settings.credentialOperation(CredentialOperation(), settings.activeProfile)
                vault.saveCredentials(previousCredentials.username, previousCredentials.password, serverUrl)
                assertEquals(!recoverAddress, settings.allowsAutomaticSignIn(profile.id))
                instrumentation.runOnMainSync {
                    client.configureProfileServer(serverUrl, operation,
                        allowsAutomaticSignIn = { settings.allowsAutomaticSignIn(profile.id) },
                        explicitSignInChallenge = { settings.explicitSignInChallenge(profile.id) },
                    )
                }
                check(ProfileClient(profile.id, serverUrl, preferencesName, settings, vault, operation, client, listener))
            } finally {
                instrumentation.runOnMainSync { client.close() }
                scope.cancel()
                vault.clearCredentials()
                if (keys != null) context.deleteSharedPreferences(vaultPreferences)
                context.deleteSharedPreferences(preferencesName)
            }
        }
    }

    private inner class ProfileClient(
        val id: String, val serverUrl: String, val settingsName: String, val settings: SettingsRepository,
        val vault: SecureVault, val operation: CredentialOperation, val client: MeshCentralClient,
        val listener: MockWebServer,
    ) {
        fun start(credentials: StoredCredentials, useStoredLogin: Boolean): WebSocket {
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
                client.loginFrom(operation, serverUrl, credentials.username, credentials.password, checkSavedCredentials = useStoredLogin)
            }
            return runBlocking { withTimeout(7_500) { opened.await() } }.also {
                assertEquals(before + 1, listener.requestCount)
            }
        }

        fun assertStoredCredentials(expected: StoredCredentials) {
            // Compare both fields without including either record in assertion output.
            assertTrue("Stored credentials did not match the expected record", expected == vault.getCredentials(serverUrl))
        }

        fun awaitAcceptedUser(): String? = runBlocking {
            withTimeout(7_500) { client.clientState.first { !it.requiresSignIn }.userId }
        }
    }

    private fun acceptance(account: String) =
        """{"action":"userinfo","userinfo":{"_id":"user/test/$account","name":"$account"}}"""
}
