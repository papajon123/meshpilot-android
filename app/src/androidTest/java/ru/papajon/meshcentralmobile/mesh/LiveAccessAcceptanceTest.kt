package ru.papajon.meshcentralmobile.mesh

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.BuildConfig
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.management.ToastCommand
import ru.papajon.meshcentralmobile.management.tasks.TaskToolsController
import ru.papajon.meshcentralmobile.management.tasks.TaskToolsProtocol
import ru.papajon.meshcentralmobile.security.SecureVault

internal fun ClipboardTransfer.isUsableRead(): Boolean =
    kind == ClipboardKind.Fetch && status == ClipboardStatus.Success && text != null

/** Opt-in only. Exercise the same control client and action gates as the screens, without UI automation. */
abstract class IsolatedControlTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val namespace = UUID.randomUUID().toString()
    private val http = OkHttpClient.Builder().followRedirects(false).build()
    private lateinit var fixture: JSONObject
    protected var stage = "load isolated access fixture"

    protected fun read(path: String): JSONObject =
        http.newCall(Request.Builder().url("http://10.0.2.2:19857/$path").build()).execute().use {
            check(it.isSuccessful)
            JSONObject(requireNotNull(it.body).string())
        }

    protected fun scenario(block: suspend () -> Unit) {
        assumeTrue(BuildConfig.DEBUG && InstrumentationRegistry.getArguments().getString("liveAccess") == "isolated")
        try {
            fixture = read("access")
            runBlocking(Dispatchers.Main) { withTimeout(75_000) { block() } }
        } catch (failure: Exception) {
            // No server strings, account data or authenticator responses in the failure record.
            throw AssertionError("Live fixture step failed: $stage (${failure.javaClass.simpleName})")
        } finally {
            context.deleteSharedPreferences(namespace)
        }
    }

    protected suspend fun client(account: String, block: suspend (MeshCentralClient, CoroutineScope) -> Unit) {
        stage = "open pinned client"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val vault = SecureVault(context, namespace, namespace)
        try {
            MeshCentralClient(vault, scope).use { client ->
                val user = fixture.getJSONObject(account)
                val server = "https://10.0.2.2:19856"
                client.configureServer(server)
                client.setPinnedServerKey(fixture.getString("pin"))
                client.login(server, user.getString("username"), user.getString("password"))
                block(client, scope)
            }
        } finally {
            scope.cancel()
        }
    }

    protected suspend fun online(client: MeshCentralClient, account: String): MeshDevice {
        val id = fixture.getString("node")
        val state = withTimeout(25_000) {
            client.clientState.first { state ->
                state.socketConnected && !state.requiresSignIn && state.devicesCurrent &&
                    state.devices.any { it.nodeId == id && it.connectivityKnown && it.conn and 1 != 0 }
            }
        }
        check(state.userId == "user//" + fixture.getJSONObject(account).getString("username"))
        val device = state.devices.single { it.nodeId == id }
        val expected = when (account) {
            "owner" -> MeshRights.FULL
            "notify" -> MeshRights.REMOTE_VIEW or MeshRights.CHAT_NOTIFY
            else -> MeshRights.REMOTE_VIEW
        }
        assertTrue("Unexpected device rights", device.rights == expected)
        return device
    }

}

class LiveAccessAcceptanceTest : IsolatedControlTest() {
    private fun tasks(services: Boolean) = scenario {
        client("viewer") { client, scope ->
            stage = "load limited device"
            val device = online(client, "viewer")
            val transport = client.taskTools(device.nodeId)
            assertTrue("Expected a visible read only tool", TaskToolsProtocol.visible(device) &&
                TaskToolsProtocol.canRead(device, transport.current) &&
                !TaskToolsProtocol.canMutate(device, transport.current, transport.features2))
            stage = "request read only list"
            TaskToolsController(transport, services, scope).use { controller ->
                controller.refresh()
                val result = controller.state.first { !it.loading && (it.loaded || it.error != null) }
                assertTrue("Services unavailable or no agent response", result.error != R.string.tasks_unsupported)
                assertTrue("Task list timed out", result.error != R.string.tasks_timeout)
                assertTrue("Empty or invalid task snapshot", result.error != R.string.tasks_empty_snapshot)
                assertTrue("No usable task list", result.error == null && result.loaded &&
                    (if (services) result.services.isNotEmpty() else result.processes.isNotEmpty()))
            }
        }
    }

    @Test fun viewOnlyProcesses() = tasks(false)
    @Test fun viewOnlyServices() = tasks(true)

    @Test fun viewOnlyClipboardRead() = scenario {
        client("viewer") { client, _ ->
            stage = "load limited device"
            val device = online(client, "viewer")
            stage = "request clipboard"
            check(client.fetchClipboardFromRemote(device))
            val result = requireNotNull(client.clipboardState.first { it != null && it.status != ClipboardStatus.Pending })
            val reason = (result.detail as? UiText.Resource)?.id
            assertTrue("No agent response to clipboard read", reason != R.string.runtime_clipboard_fetch_timeout)
            assertTrue("Clipboard read rejected without permission reason", reason != R.string.runtime_clipboard_rejected)
            assertTrue("No usable clipboard response", result.isUsableRead())
        }
    }

    @Test fun viewOnlyClipboardWriteExplainsDenial() = scenario {
        client("viewer") { client, _ ->
            stage = "load limited device"
            val device = online(client, "viewer")
            stage = "send synthetic clipboard text"
            check(client.sendClipboardToRemote(device, "MeshPilot acceptance"))
            val result = requireNotNull(client.clipboardState.first { it != null && it.status != ClipboardStatus.Pending })
            assertTrue("Unexpected clipboard success", result.status == ClipboardStatus.Failed)
            val reason = (result.detail as? UiText.Resource)?.id
            assertTrue("Clipboard update unconfirmed without permission reason", reason != R.string.runtime_clipboard_send_unconfirmed)
            assertTrue("Clipboard rejected without permission reason", reason != R.string.runtime_clipboard_rejected)
            assertTrue("No explicit clipboard permission denial", reason == R.string.runtime_capability_no_permission)
        }
    }

    @Test fun viewOnlyMessageActionUnavailable() = scenario {
        client("viewer") { client, _ ->
            stage = "load limited device"
            val device = online(client, "viewer")
            assertTrue("Message action exposed without permission", !ToastCommand.allowed(device, true))
        }
    }

    @Test fun limitedNotificationAcknowledged() = scenario {
        client("notify") { client, _ ->
            stage = "load notification device"
            val device = online(client, "notify")
            stage = "request notification acknowledgement"
            val command = ToastCommand.create(device, true, "MeshPilot", "Synthetic acceptance")
            val response = client.requestControl(command, "toast", device.nodeId)
            assertTrue("Missing notification acknowledgement", response.optString("result") == "ok")
        }
    }

    private fun signIn(remember: Boolean) = scenario {
        val account = if (remember) "trusted" else "ordinary"
        client(account) { client, _ ->
            stage = "wait for authenticator challenge"
            val challenge = client.clientState.first { it.awaitingTwoFactor || !it.requiresSignIn }
            check(challenge.awaitingTwoFactor && challenge.requiresSignIn)
            stage = "complete authenticator sign in"
            val code = withContext(Dispatchers.IO) { read(account).getString("code") }
            client.submitTwoFactorCode(code, remember)
            online(client, account)
            if (remember) {
                stage = "persist remembered device"
                client.clientState.first { (it.rememberedDeviceExpiresAt ?: 0) > System.currentTimeMillis() }
            }
        }
        // New socket, cookie jar, vault instance and password login. No code supplied this time.
        client(account) { next, _ ->
            stage = "check repeat sign in"
            val state = next.clientState.first { it.awaitingTwoFactor || !it.requiresSignIn }
            if (remember) {
                assertTrue("Remembered sign in challenged again", !state.awaitingTwoFactor)
                online(next, account)
            } else {
                assertTrue("Unchecked device skipped challenge", state.requiresSignIn && state.awaitingTwoFactor)
            }
        }
    }

    @Test fun ordinaryAuthenticatorSignIn() = signIn(false)
    @Test fun rememberedAuthenticatorSignIn() = signIn(true)
}
