package ru.papajon.meshcentralmobile.security

import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.MainActivity
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import ru.papajon.meshcentralmobile.workspace.ConnectionWorkspace
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class CredentialLifecycleTest {
    @get:Rule val compose = createEmptyComposeRule()
    val inst = InstrumentationRegistry.getInstrumentation()
    val ctx = inst.targetContext
    val settings = SettingsRepository(ctx)

    @Test fun onboardingKeepsItsFormUntilTheAccessKeyIsSaved() {
        val old = settings.activeProfile.id
        val p = settings.createProfile("Setup fixture", "https://setup.example/", false)
        val seed = SecureVault(ctx, p.id)
        seed.saveCredentials("fixture", "synthetic", p.serverUrl)
        inst.runOnMainSync {
            settings.activateProfile(p.id)
            ConnectionWorkspace.existing()?.switchProfile(p.id)
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                val vault = checkNotNull(ConnectionWorkspace.existing()).credentialVault
                val field = SecureVault::class.java.getDeclaredField("keys").apply { isAccessible = true }
                val original = field.get(vault)
                val injected = VaultKeyAccess({ null }, { error("generation should be blocked") }, false)
                field.set(vault, injected)
                try {
                    compose.onNodeWithTag("server-login-key").performScrollTo().performTextInput("synthetic-domain-key")
                    save()
                    expectSaveError()
                    assertFalse(SettingsRepository(ctx).activeProfile.onboardingCompleted)
                    assertTrue(seed.getCredentials(p.serverUrl) != null)
                    field.set(vault, original)
                    save()
                    compose.waitUntil(10_000) { SettingsRepository(ctx).activeProfile.onboardingCompleted }
                    assertTrue(seed.getLoginKey(p.serverUrl) == "synthetic-domain-key")
                } finally { field.set(vault, original) }
            }
        } finally {
            inst.runOnMainSync { settings.activateProfile(old); ConnectionWorkspace.existing()?.switchProfile(old); settings.removeProfile(p.id) }
            seed.clearCredentials()
            seed.clearLoginKey()
        }
    }

    @Test fun recoveryRunsOnlyInTheWindowWithTheCurrentProfileAndAddress() {
        val old = settings.activeProfile.id
        val a = settings.createProfile("Fixture A", "https://a.example/", true)
        val b = settings.createProfile("Fixture B", "https://b.example/", true)
        val prefs = ctx.getSharedPreferences("secure_vault", Context.MODE_PRIVATE)
        val key = "credentials.${b.id}"
        assertTrue(prefs.edit().putString(key, "{").commit())
        inst.runOnMainSync { settings.activateProfile(a.id); ConnectionWorkspace.existing()?.switchProfile(a.id) }
        val vb = SecureVault(ctx, b.id)
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                val w = checkNotNull(ConnectionWorkspace.existing())
                compose.waitUntil(10_000) { CredentialScope.matches(w.client.configuredServerAddress, a.serverUrl) }
                assertTrue(prefs.contains(key))
                inst.runOnMainSync {
                    w.switchProfile(b.id)
                    settings.activateProfile(b.id)
                    assertTrue("The record is untouched until the window observes profile B", prefs.contains(key))
                }
                val notice = ctx.getString(R.string.login_saved_sign_in_unreadable)
                compose.waitUntil(10_000) { compose.onNodeWithText(notice).isDisplayed() }
                assertTrue(CredentialScope.matches(w.client.configuredServerAddress, b.serverUrl))
                assertEquals(b.id, SettingsRepository(ctx).activeProfile.id)
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                val notice = ctx.getString(R.string.login_saved_sign_in_unreadable)
                compose.waitUntil(10_000) { compose.onNodeWithText(notice).isDisplayed() }
                assertFalse(prefs.contains(key))
                assertSame(SavedSignIn.Missing, vb.restoreCredentials(a.serverUrl))
                assertSame(SavedSignIn.Unreadable, vb.restoreCredentials(b.serverUrl))
            }
        } finally {
            inst.runOnMainSync { settings.activateProfile(old); ConnectionWorkspace.existing()?.switchProfile(old); settings.removeProfile(a.id); settings.removeProfile(b.id) }
            vb.clearCredentials()
        }
    }

    @Test fun outdatedServerFormCannotSaveAgainstTheNewActiveProfile() {
        val originalId = settings.activeProfile.id
        val first = settings.createProfile("Setup fixture A", "https://setup-a.example/", false)
        val second = settings.createProfile("Setup fixture B", "https://setup-b.example/", false)
        val firstVault = SecureVault(ctx, first.id)
        val secondVault = SecureVault(ctx, second.id)
        secondVault.saveLoginKey(second.serverUrl, "other-fixture-key")
        inst.runOnMainSync {
            settings.activateProfile(first.id)
            ConnectionWorkspace.existing()?.switchProfile(first.id)
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.onNodeWithTag("server-login-key").performScrollTo().performTextInput("stale-fixture-key")
                val staleSave = compose.onNodeWithText(ctx.getString(R.string.server_save))
                    .performScrollTo().fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                val newerWindow = SettingsRepository(ctx)
                inst.runOnMainSync {
                    checkNotNull(ConnectionWorkspace.existing()).switchProfile(second.id)
                    newerWindow.activateProfile(second.id)
                    staleSave()
                }
                compose.waitForIdle()
                assertTrue(secondVault.getLoginKey(second.serverUrl) == "other-fixture-key")
                assertNull(firstVault.getLoginKey(first.serverUrl))
                assertEquals(second.id, SettingsRepository(ctx).activeProfile.id)
                assertFalse(SettingsRepository(ctx).activeProfile.onboardingCompleted)
            }
        } finally {
            inst.runOnMainSync {
                settings.activateProfile(originalId)
                ConnectionWorkspace.existing()?.switchProfile(originalId)
                settings.removeProfile(first.id)
                settings.removeProfile(second.id)
            }
            firstVault.clearLoginKey()
            secondVault.clearLoginKey()
        }
    }

    @Test fun closingPreparationKeepsTheReplacementRememberedDevice() {
        val name = "review-remembered-" + java.util.UUID.randomUUID()
        val p = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
        val server = "https://remember.example/"
        val material = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
        val hold = java.util.concurrent.atomic.AtomicBoolean(false)
        val reading = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val keys = VaultKeyAccess({
            if (hold.compareAndSet(true, false)) {
                reading.countDown()
                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
            }
            material
        }, { error("unexpected generation") }, false)
        val v = SecureVault(ctx, "fixture", name, false, keys)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
        val client = ru.papajon.meshcentralmobile.mesh.MeshCentralClient(v, scope)
        try {
            v.saveCredentials("user-a", "synthetic", server)
            assertTrue(v.rememberedDevice.save(server, "old-account", "old-fixture-cookie", 1, RememberedDeviceTrust.Platform))
            val jobs = scope.coroutineContext[Job]!!
            val before = jobs.children.toSet()
            hold.set(true)
            inst.runOnMainSync {
                client.configureServer(server)
                client.onNetworkLost()
                client.login(server, "user-a", "synthetic")
            }
            assertTrue(reading.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val attempt = jobs.children.filterNot { it in before }.toList()
            assertTrue(attempt.isNotEmpty())
            inst.runOnMainSync { client.close() }
            val fresh = SecureVault(ctx, "fixture", name, false, keys)
            fresh.saveCredentials("user-b", "synthetic", server)
            assertTrue(fresh.rememberedDevice.save(server, "user-b", "synthetic-cookie", 1, RememberedDeviceTrust.Platform))
            assertNotNull(fresh.rememberedDevice.get(server, "user-b"))
            release.countDown()
            runBlocking { kotlinx.coroutines.withTimeout(5_000) { attempt.joinAll() } }
            assertTrue(p.contains("remembered.credentials.fixture"))
            assertNotNull(fresh.rememberedDevice.get(server, "user-b"))
            assertEquals("user-b", fresh.getCredentials(server)?.username)
        } finally {
            release.countDown()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            ctx.deleteSharedPreferences(name)
        }
    }

    @Test fun guestChoiceCancelsTheSecondReadBeforeAnyRequestIsSent() {
        val socket = java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        val sent = java.util.concurrent.CountDownLatch(1)
        val captured = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = kotlin.concurrent.thread(isDaemon = true) {
            try {
                socket.accept().use { c ->
                    c.soTimeout = 5000
                    val input = c.getInputStream().bufferedReader(Charsets.US_ASCII)
                    while (true) {
                        val h = input.readLine() ?: break
                        if (h.isEmpty()) break
                        if (h.startsWith("x-meshauth:", ignoreCase = true)) captured.set(true)
                    }
                    sent.countDown()
                    c.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                }
            } catch (_: java.io.IOException) { }
        }
        val url = "http://127.0.0.1:${socket.localPort}/"
        val old = settings.activeProfile.id
        val p = settings.createProfile("Guest fixture", url, true)
        val waiting = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val reads = java.util.concurrent.atomic.AtomicInteger(0)
        val gate = java.util.concurrent.atomic.AtomicBoolean(false)
        val material = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
        val keys = VaultKeyAccess({
            if (gate.get() && reads.incrementAndGet() == 2) {
                waiting.countDown()
                check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
            }
            material
        }, { error("unexpected generation") }, false)
        val w = ConnectionWorkspace.get(ctx.applicationContext as android.app.Application)
        inst.runOnMainSync { w.switchProfile(p.id); settings.activateProfile(p.id); settings.updateAllowHttpInDebug(true) }
        val vault = w.credentialVault
        val field = SecureVault::class.java.getDeclaredField("keys").apply { isAccessible = true }
        val original = field.get(vault)
        field.set(vault, keys)
        try {
            vault.saveCredentials("synthetic-user", "synthetic", url)
            gate.set(true)
            ActivityScenario.launch(MainActivity::class.java).use {
                assertTrue("login preparation began", waiting.await(8, java.util.concurrent.TimeUnit.SECONDS))
                val guest = compose.onNodeWithText(ctx.getString(R.string.login_continue_without))
                guest.performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
                assertFalse(captured.get())
                release.countDown()
                assertFalse("No request can be sent after Continue without sign-in",
                    sent.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS))
                assertFalse(captured.get())
                gate.set(false)
                assertTrue(vault.getCredentials(url)?.username == "synthetic-user")
            }
        } finally {
            release.countDown()
            field.set(vault, original)
            inst.runOnMainSync { w.switchProfile(old); settings.activateProfile(old); settings.removeProfile(p.id) }
            vault.clearCredentials()
            socket.close()
            reader.join(2000)
        }
    }

    @Test fun failedAccessKeyReplacementKeepsTheWorkingSession() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"action":"userinfo","userinfo":{"_id":"user/test/fixture","name":"fixture"}}""")
                    webSocket.send("""{"action":"nodes","nodes":{}}""")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            }))
            val originalId = settings.activeProfile.id
            val profile = settings.createProfile("Active fixture", server.url("/").toString(), true)
            val seed = SecureVault(ctx, profile.id)
            seed.saveCredentials("fixture", "synthetic", profile.serverUrl)
            seed.saveLoginKey(profile.serverUrl, "original-fixture-key")
            inst.runOnMainSync {
                settings.activateProfile(profile.id)
                settings.updateAllowHttpInDebug(true)
                ConnectionWorkspace.existing()?.switchProfile(profile.id)
            }
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    val workspace = checkNotNull(ConnectionWorkspace.existing())
                    val client = workspace.client
                    compose.waitUntil(10_000) { !client.clientState.value.requiresSignIn && client.clientState.value.socketConnected }
                    compose.onNodeWithText(ctx.getString(R.string.common_nav_settings)).performClick()
                    compose.onNodeWithText(ctx.getString(R.string.login_edit_server)).performScrollTo().performClick()
                    val field = SecureVault::class.java.getDeclaredField("keys").apply { isAccessible = true }
                    val originalKeys = field.get(workspace.credentialVault)
                    field.set(workspace.credentialVault, VaultKeyAccess({ null }, { error("generation should be blocked") }, false))
                    try {
                        compose.onNodeWithTag("server-login-key").performScrollTo().performTextReplacement("replacement-fixture-key")
                        save()
                        expectSaveError()
                        assertTrue(client.clientState.value.socketConnected)
                        assertFalse(client.clientState.value.requiresSignIn)
                        assertTrue(seed.getLoginKey(profile.serverUrl) == "original-fixture-key")
                    } finally { field.set(workspace.credentialVault, originalKeys) }
                    save()
                    compose.waitUntil(10_000) { client.clientState.value.requiresSignIn }
                    assertTrue(seed.getLoginKey(profile.serverUrl) == "replacement-fixture-key")
                    compose.onNodeWithText(ctx.getString(R.string.login_edit_server)).performScrollTo().performClick()
                    val keyInput = compose.onNodeWithTag("server-login-key")
                    compose.waitUntil(7_500) {
                        compose.onAllNodesWithTag("server-login-key").fetchSemanticsNodes()
                            .singleOrNull()?.config?.get(SemanticsProperties.EditableText)?.text?.isNotEmpty() == true
                    }
                    keyInput.performScrollTo().performTextReplacement("")
                    save()
                    compose.waitUntil(10_000) { seed.getLoginKey(profile.serverUrl) == null }
                }
            } finally {
                inst.runOnMainSync {
                    settings.activateProfile(originalId)
                    ConnectionWorkspace.existing()?.switchProfile(originalId)
                    settings.removeProfile(profile.id)
                }
                seed.clearCredentials()
                seed.clearLoginKey()
            }
        }
    }

    private fun save() {
        compose.onNodeWithText(ctx.getString(R.string.server_save)).performScrollTo().performClick()
    }

    private fun expectSaveError() {
        val error = ctx.getString(R.string.server_login_key_save_failed)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(error).assertExists()
        compose.onNodeWithTag("server-login-key").assertExists()
    }
}
