package ru.papajon.meshcentralmobile.mesh

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.security.SecureVault

/** One request per connection. Never read or write the Android system clipboard. */
class ClipboardResponseTest {
    private fun transfer(kind: ClipboardKind, reply: JSONObject? = null): ClipboardTransfer {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = UUID.randomUUID().toString()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val server = MockWebServer()
        val received = CompletableDeferred<String>()
        try {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"action":"userinfo","userinfo":{"_id":"user//fixture"}}""")
                    val rights = if (kind == ClipboardKind.Fetch) MeshRights.REMOTE_VIEW else MeshRights.REMOTE_CONTROL
                    webSocket.send("""{"action":"meshes","meshes":[{"_id":"mesh//test","links":{"user//fixture":{"rights":$rights}}}]}""")
                    webSocket.send("""{"action":"nodes","nodes":{"mesh//test":[{"_id":"node//test","name":"Fixture","conn":1}]}}""")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val request = JSONObject(text)
                    val type = request.optString("type")
                    if (request.optString("action") != "msg" || type !in listOf("getclip", "setclip")) return
                    received.complete(type)
                    if (reply != null) webSocket.send(reply.put("action", "msg").put("type", type).toString())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }))
            server.start()
            val url = server.url("/").toString()
            return MeshCentralClient(SecureVault(context, namespace, namespace), scope).use { client ->
                runBlocking(Dispatchers.Main) {
                    withTimeout(30_000) {
                        client.login(url, "fixture", "synthetic-password")
                        val device = client.clientState.first { it.devicesCurrent && it.devices.size == 1 }.devices.single()
                        when (kind) {
                            ClipboardKind.Fetch -> assertTrue(client.fetchClipboardFromRemote(device))
                            ClipboardKind.Send -> assertTrue(client.sendClipboardToRemote(device, "synthetic"))
                        }
                        assertEquals(if (kind == ClipboardKind.Fetch) "getclip" else "setclip", received.await())
                        requireNotNull(client.clipboardState.first { it != null && it.status != ClipboardStatus.Pending })
                    }
                }
            }
        } finally {
            scope.cancel()
            server.shutdown()
            context.deleteSharedPreferences(namespace)
        }
    }

    private fun failed(result: ClipboardTransfer, reason: Int) {
        assertFalse(result.isUsableRead())
        assertEquals(ClipboardStatus.Failed, result.status)
        assertEquals(UiText.Resource(reason), result.detail)
    }

    @Test fun missingDataFailsEvenWithPositiveFlag() {
        failed(transfer(ClipboardKind.Fetch, JSONObject().put("success", true)), R.string.runtime_clipboard_empty_response)
    }

    @Test fun explicitRejectionOverridesData() {
        failed(transfer(ClipboardKind.Fetch, JSONObject().put("success", false).put("data", "ignored")),
            R.string.runtime_clipboard_rejected)
    }

    private fun exactRead(text: String) {
        val result = transfer(ClipboardKind.Fetch, JSONObject().put("data", text))
        assertTrue(result.isUsableRead())
        assertEquals(text, result.text)
        assertEquals(UiText.resource(R.string.runtime_clipboard_received_chars, text.length), result.detail)
    }

    @Test fun negativeWriteReplyDoesNotIdentifyAPermissionDenial() {
        val result = transfer(ClipboardKind.Send, JSONObject().put("success", false))
        failed(result, R.string.runtime_clipboard_rejected)
        assertEquals("rejected", result.comparisonOutcome(started = true))
    }

    private fun unacknowledgedWrite(reply: JSONObject) {
        val result = transfer(ClipboardKind.Send, reply)
        failed(result, R.string.runtime_clipboard_send_invalid_reply)
        assertEquals(ClipboardKind.Send, result.kind)
        assertNull(result.text)
        assertEquals("failed", result.comparisonOutcome(started = true))
    }

    @Test fun writeReplyWithMissingSuccessIsNotAcknowledged() =
        unacknowledgedWrite(JSONObject().put("tag", "android-1"))

    @Test fun writeReplyWithNullSuccessIsNotAcknowledged() =
        unacknowledgedWrite(JSONObject().put("success", JSONObject.NULL))

    @Test fun writeReplyWithStringSuccessIsNotAcknowledged() =
        unacknowledgedWrite(JSONObject().put("success", "true"))

    @Test fun writeReplyWithNumericSuccessIsNotAcknowledged() =
        unacknowledgedWrite(JSONObject().put("success", 1))

    @Test fun malformedSuccessDoesNotAffectReads() {
        for (success in listOf<Any>(JSONObject.NULL, "true", 1)) {
            val result = transfer(ClipboardKind.Fetch, JSONObject().put("data", "synthetic").put("success", success))
            assertTrue(result.isUsableRead())
            assertEquals("synthetic", result.text)
            assertEquals(
                UiText.resource(R.string.runtime_clipboard_received_chars, "synthetic".length),
                result.detail,
            )
        }
    }

    @Test fun writeAcknowledgementIsNotAReadback() {
        val result = transfer(ClipboardKind.Send, JSONObject().put("success", true))
        assertEquals(ClipboardKind.Send, result.kind)
        assertEquals(ClipboardStatus.Success, result.status)
        assertEquals(UiText.Resource(R.string.runtime_clipboard_sent), result.detail)
        assertEquals("acknowledged", result.comparisonOutcome(started = true))
        assertEquals("failed", result.comparisonOutcome(started = false))
        assertFalse(result.isUsableRead())
    }

    @Test fun emptyStringIsValid() = exactRead("")
    @Test fun syntheticTextIsPreserved() = exactRead(" MeshPilot\n✓ ")
    @Test fun silentReadTimesOut() = failed(transfer(ClipboardKind.Fetch), R.string.runtime_clipboard_fetch_timeout)
    @Test fun silentWriteIsUnconfirmed() {
        val result = transfer(ClipboardKind.Send)
        failed(result, R.string.runtime_clipboard_send_unconfirmed)
        assertEquals("unconfirmed", result.comparisonOutcome(started = true))
    }

    @Test fun onlyAnUnsentRestrictedWriteIsLocal() {
        val restricted = ClipboardTransfer(
            kind = ClipboardKind.Send, nodeId = "node//test", status = ClipboardStatus.Failed,
            detail = UiText.Resource(R.string.session_clipboard_write_restricted),
        )
        assertEquals("failed", restricted.comparisonOutcome(started = true))
        val localized = InstrumentationRegistry.getInstrumentation().targetContext
            .getString(R.string.session_clipboard_write_restricted)
        for (other in listOf(
            restricted.copy(kind = ClipboardKind.Fetch),
            restricted.copy(status = ClipboardStatus.Success),
            restricted.copy(detail = UiText.Literal(localized)),
            restricted.copy(detail = UiText.Resource(R.string.runtime_control_channel_not_connected)),
            restricted.copy(detail = UiText.Resource(R.string.runtime_capability_no_permission)),
        )) assertEquals("failed", other.comparisonOutcome(started = false))
    }
}
