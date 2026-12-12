package ru.papajon.meshcentralmobile.workspace

import android.app.Application
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.MeshCentralClient
import ru.papajon.meshcentralmobile.model.ProfileCatalog
import ru.papajon.meshcentralmobile.model.ServerProfile
import ru.papajon.meshcentralmobile.security.SecureVault
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import java.util.UUID

class LiveWorkspaceFixtureProfileTest {
    @Test fun retainedWorkspaceCanStartStoredLoginAfterFixtureSettingsAreRestored() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val application = context.applicationContext as Application
        val preferencesName = "live-profile-proof-${UUID.randomUUID()}"
        val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
        val fixture = ServerProfile(UUID.randomUUID().toString(), "Fixture",
            "https://127.0.0.1:1/", onboardingCompleted = true)
        val initial = fixture.copy(serverUrl = "https://127.0.0.1:2/")
        fun restoreProfile(profile: ServerProfile) {
            assertTrue(preferences.edit().clear()
                .putString("server_profiles_v1", ProfileCatalog.encode(listOf(profile)))
                .putString("active_server_profile", profile.id)
                .putString("server_url", profile.serverUrl)
                .commit())
        }

        lateinit var workspace: ConnectionWorkspace
        var previousId: String? = null
        lateinit var retainedClient: MeshCentralClient
        lateinit var preparedClient: MeshCentralClient
        val vault = SecureVault(context, fixture.id)
        try {
            restoreProfile(fixture)
            val previousSettings = SettingsRepository(context, preferencesName)
            instrumentation.runOnMainSync {
                workspace = ConnectionWorkspace.get(application)
                previousId = workspace.profileId
                workspace.refreshProfile(previousSettings)
                retainedClient = workspace.client
            }

            // The previous case restores settings while the Application runtime survives.
            // The next case then writes the fixture endpoint back to the same profile.
            restoreProfile(initial)
            val settings = SettingsRepository(context, preferencesName)
            settings.updateServerUrl(fixture.serverUrl)
            settings.updateTrustSelfSignedCertificates(true)
            vault.saveCredentials("fixture", "synthetic-only", fixture.serverUrl)

            var submitted = false
            var status: Int? = null
            instrumentation.runOnMainSync {
                workspace.prepareLiveFixtureProfile(settings)
                preparedClient = workspace.client
                // The normal network gate exposes progress without opening a connection.
                preparedClient.onNetworkLost()
                submitted = preparedClient.loginWithStoredCredentials(fixture.serverUrl)
                status = (preparedClient.clientState.value.message as? UiText.Resource)?.id
            }

            assertSame(retainedClient, preparedClient)
            assertTrue("The saved sign-in call did not return true", submitted)
            assertEquals("The saved sign-in did not reach the network gate",
                R.string.reliability_waiting_network, status)
        } finally {
            previousId?.let { restoreId ->
                instrumentation.runOnMainSync {
                    workspace.client.logout(clearStoredCredentials = false)
                    workspace.switchProfile(restoreId)
                }
            }
            vault.clearCredentials()
            context.deleteSharedPreferences(preferencesName)
        }
    }
}
