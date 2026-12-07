package ru.papajon.meshcentralmobile.security

import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.MainActivity
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.mesh.MeshCentralClient
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import ru.papajon.meshcentralmobile.ui.screens.profiles.ServerProfilesTestTags
import ru.papajon.meshcentralmobile.workspace.ConnectionWorkspace
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.concurrent.thread

class ProfileWindowTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val settings = SettingsRepository(context)

    @Test fun resumingTheSameWindowKeepsThePersistedKeyPolicy() {
        val originalId = settings.activeProfile.id
        val profile = settings.createProfile("Policy fixture", "https://trust-policy.example.invalid/", true)
        val oldPin = "1".repeat(64)
        val currentPin = "2".repeat(64)
        val field = MeshCentralClient::class.java.getDeclaredField("pinnedSpkiSha256").apply { isAccessible = true }
        try {
            instrumentation.runOnMainSync {
                settings.activateProfile(profile.id)
                settings.updatePinnedServerKey(oldPin)
                ConnectionWorkspace.existing()?.switchProfile(profile.id)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val client = checkNotNull(ConnectionWorkspace.existing()).client
                lateinit var window: MainActivity
                scenario.onActivity { window = it }
                compose.waitUntil(7_500) { field.get(client) == oldPin }
                scenario.moveToState(Lifecycle.State.CREATED)
                instrumentation.runOnMainSync {
                    SettingsRepository(context).updatePinnedServerKey(currentPin)
                    client.setPinnedServerKey(currentPin)
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { assertSame(window, it) }
                compose.waitForIdle()
                assertTrue(field.get(client) == currentPin)
                assertTrue(SettingsRepository(context).activeProfile.pinnedSpkiSha256 == currentPin)
                scenario.moveToState(Lifecycle.State.CREATED)
                val nextPin = "3".repeat(64)
                instrumentation.runOnMainSync { SettingsRepository(context).updatePinnedServerKey(nextPin) }
                scenario.moveToState(Lifecycle.State.RESUMED)
                assertTrue(field.get(client) == nextPin)
            }
        } finally {
            restoreProfiles(originalId, profile.id)
        }
    }

    @Test fun returningWindowUsesTheCurrentProfileAndCanChooseGuestOrSwitchAgain() {
        val originalId = settings.activeProfile.id
        val a = settings.createProfile("Window fixture A", "https://window-a.example.invalid/", true)
        val b = settings.createProfile("Window fixture B", "https://window-b.example.invalid/", true)
        try {
            instrumentation.runOnMainSync { settings.activateProfile(a.id) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val workspace = checkNotNull(ConnectionWorkspace.existing())
                lateinit var window: MainActivity
                scenario.onActivity { window = it }
                compose.onNodeWithText(a.serverUrl).assertIsDisplayed()
                scenario.moveToState(Lifecycle.State.CREATED)
                instrumentation.runOnMainSync {
                    workspace.switchProfile(b.id)
                    SettingsRepository(context).activateProfile(b.id)
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { assertSame(window, it) }
                compose.onNodeWithText(b.serverUrl).assertIsDisplayed()
                assertTrue(CredentialScope.matches(workspace.client.configuredServerAddress, b.serverUrl))
                openProfilesFromLogin()
                chooseProfile(a.id)
                compose.onNodeWithText(a.serverUrl).assertIsDisplayed()
                compose.onNodeWithText(context.getString(R.string.login_continue_without)).performScrollTo().performClick()
                compose.onNodeWithText(context.getString(R.string.login_continue_without)).assertDoesNotExist()
                compose.onNodeWithText(context.getString(R.string.common_nav_settings)).assertIsDisplayed()
                assertEquals(a.id, SettingsRepository(context).activeProfile.id)
            }
        } finally {
            restoreProfiles(originalId, a.id, b.id)
        }
    }

    @Test fun recoveredAddressAllowsProfileSelectionAndExplicitConfirmationWithoutAutoSignIn() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            val originalId = settings.activeProfile.id
            val restored = settings.createProfile("Restored fixture", "https://restored.example.invalid/", true)
            val other = settings.createProfile("Other fixture", "https://other.example.invalid/", true)
            val latest = server.url("/").toString()
            val vault = SecureVault(context, restored.id)
            val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            try {
                lateinit var previousCatalog: String
                instrumentation.runOnMainSync {
                    settings.activateProfile(restored.id)
                    settings.updateAllowHttpInDebug(true)
                    previousCatalog = checkNotNull(prefs.getString("server_profiles_v1", null))
                    settings.updateServerUrl(latest)
                }
                vault.saveCredentials("fixture", "synthetic", latest)
                assertEquals(latest, prefs.getString("server_url", null))
                assertTrue(prefs.edit().putString("server_profiles_v1", "{")
                    .putString("server_profiles_v1_previous", previousCatalog).commit())
                ActivityScenario.launch(MainActivity::class.java).use {
                    val awaitingConfirmation = SettingsRepository(context)
                    assertEquals(restored.serverUrl, awaitingConfirmation.activeProfile.serverUrl)
                    assertEquals(latest, awaitingConfirmation.recoveredServerAddress(restored.id))
                    compose.onNodeWithText(context.getString(R.string.server_confirm_restored_address))
                        .performScrollTo().assertIsDisplayed()
                    assertEquals(0, server.requestCount)
                    compose.onNodeWithText(context.getString(R.string.profile_sheet_title))
                        .performScrollTo().performClick()
                    chooseProfile(other.id)
                    compose.onNodeWithText(other.serverUrl).assertIsDisplayed()
                    assertEquals(latest, SettingsRepository(context).recoveredServerAddress(restored.id))
                    openProfilesFromLogin()
                    chooseProfile(restored.id)
                    compose.onNodeWithText(latest).performScrollTo().performClick()
                    compose.onNodeWithText(context.getString(R.string.server_save)).performScrollTo().performClick()
                    val signIn = context.getString(R.string.login_saved_credentials, "fixture")
                    compose.waitUntil(7_500) { compose.onAllNodes(hasText(signIn)).fetchSemanticsNodes().isNotEmpty() }
                    val confirmed = SettingsRepository(context)
                    assertTrue(confirmed.activeProfile.onboardingCompleted)
                    assertEquals(latest, confirmed.activeProfile.serverUrl)
                    assertNull(confirmed.recoveredServerAddress(restored.id))
                    assertNull(server.takeRequest(500, MILLISECONDS))
                    compose.onNodeWithText(signIn).performScrollTo().performClick()
                    assertNotNull(server.takeRequest(5, SECONDS))
                }
            } finally {
                restoreProfiles(originalId, restored.id, other.id)
                vault.clearCredentials()
            }
        }
    }

    @Test fun cancellingTheWindowDoesNotWaitForKeyCreationOrPublishTheAbandonedSave() {
        val name = "window-key-" + UUID.randomUUID()
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = prefs
        }
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val key = AtomicReference<SecretKey?>()
        val generation = KeyGenerator.getInstance("AES").generateKey()
        val source = VaultKeyAccess(key::get, {
            started.countDown()
            check(released.await(5, SECONDS))
            generation.also(key::set)
        }, false)
        val window = CredentialOperation()
        val vault = SecureVault(isolated, "fixture", name, false, source)
        val published = AtomicBoolean(false)
        val saved = AtomicBoolean(true)
        val endpoint = "https://key-cancel.example.invalid/"
        val worker = thread {
            saved.set(vault.saveServerSettings(endpoint, "synthetic", CredentialOperation(window)) {
                published.set(true)
            })
        }
        try {
            try {
                assertTrue(started.await(5, SECONDS))
                Handler(Looper.getMainLooper()).post { window.cancel(); cancelled.countDown() }
                assertTrue("The main thread must be able to cancel while Keystore is still running", cancelled.await(1, SECONDS))
            } finally {
                released.countDown()
                worker.join(5_000)
            }
            assertFalse(worker.isAlive)
            assertFalse(saved.get())
            assertFalse(published.get())
            assertNull(vault.getLoginKey(endpoint))
            assertSame(generation, key.get())
            assertTrue(vault.saveServerSettings(endpoint, "synthetic", CredentialOperation()) {})
            assertTrue(vault.getLoginKey(endpoint) == "synthetic")
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    private fun restoreProfiles(originalId: String, vararg removed: String) {
        instrumentation.runOnMainSync {
            val current = SettingsRepository(context)
            current.activateProfile(originalId)
            ConnectionWorkspace.existing()?.switchProfile(originalId)
            removed.forEach { current.removeProfile(it) }
        }
    }

    private fun openProfilesFromLogin() {
        compose.onNodeWithContentDescription(context.getString(R.string.login_edit_server))
            .performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun chooseProfile(id: String) {
        val tag = ServerProfilesTestTags.activate(id)
        compose.onNodeWithTag(ServerProfilesTestTags.Sheet).performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
    }
}
