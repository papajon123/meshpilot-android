package ru.papajon.meshcentralmobile.mesh

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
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
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.security.SecureVault
import ru.papajon.meshcentralmobile.ui.screens.session.ClipboardSheet
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme

class ClipboardSheetTest {
    @get:Rule val compose = createComposeRule()

    @Test fun changedRightsControlTheHintAndTheActualWireRequest() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = UUID.randomUUID().toString()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val server = MockWebServer()
        val socket = CompletableDeferred<WebSocket>()
        val messages = Channel<JSONObject>(Channel.UNLIMITED)
        fun meshes(mask: Long?) = """{"action":"meshes","meshes":[{"_id":"mesh//test",
            "links":${if (mask == null) "{}" else """{"user//fixture":{"rights":$mask}}"""}}]}"""
        try {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    socket.complete(webSocket)
                    webSocket.send("""{"action":"userinfo","userinfo":{"_id":"user//fixture"}}""")
                    webSocket.send(meshes(8))
                    webSocket.send("""{"action":"nodes","nodes":{"mesh//test":[
                        {"_id":"node//test","name":"First","conn":1},
                        {"_id":"node//other","name":"Other","conn":1,"links":{"user//fixture":{"rights":4294967295}}}
                    ]}}""")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val request = JSONObject(text)
                    val type = request.optString("type")
                    if (type !in listOf("getclip", "setclip")) return
                    messages.trySend(request)
                    webSocket.send("""{"action":"msg","type":"$type","data":"readback","success":true}""")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }))
            server.start()
            val url = server.url("/").toString()
            MeshCentralClient(SecureVault(context, namespace, namespace), scope).use { client ->
                fun <T> onMain(block: suspend () -> T) = runBlocking(Dispatchers.Main) { withTimeout(30_000) { block() } }
                val devices = onMain {
                    client.login(url, "fixture", "synthetic-password")
                    client.clientState.first { it.devicesCurrent && it.devices.size == 2 }.devices
                }
                val first = devices.single { it.nodeId == "node//test" }
                val other = devices.single { it.nodeId != first.nodeId }
                val selected = mutableStateOf(first)
                compose.setContent {
                    MeshCentralMobileTheme { ClipboardSheet(client, selected.value) {} }
                }
                val hint = context.getString(R.string.session_clipboard_write_restricted)
                val send = context.getString(R.string.session_clipboard_send)
                compose.onNodeWithText(send).assertHasClickAction()
                fun change(mask: Long?) = onMain {
                    assertTrue(socket.await().send(meshes(mask)))
                    client.clientState.first { it.groups.singleOrNull()?.rightsByUser?.get("user//fixture") == mask?.toInt() }
                        .devices.single { it.nodeId == first.nodeId }
                }
                val viewer = change(256)
                compose.onNodeWithText(hint).assertIsDisplayed()
                compose.onNodeWithText(send).assertHasNoClickAction()
                onMain {
                    // The desktop still holds the old device. Do not even read the Android clipboard.
                    assertFalse(client.sendClipboardToRemote(first) { error("unexpected clipboard access") })
                    assertFalse(client.sendClipboardToRemote(first, "never transmit"))
                    val local = requireNotNull(client.clipboardState.value)
                    assertEquals(ClipboardStatus.Failed, local.status)
                    assertEquals(UiText.Resource(R.string.session_clipboard_write_restricted), local.detail)
                    assertNull(local.text)
                }

                compose.onNodeWithText(context.getString(R.string.session_clipboard_get)).performClick()
                onMain {
                    // Ordered WebSocket barrier: neither blocked attempt may precede the read.
                    assertEquals("getclip", messages.receive().getString("type"))
                    client.clipboardState.first { it?.isUsableRead() == true }
                }
                compose.onNodeWithText("readback").assertExists()
                compose.runOnIdle { selected.value = other }
                compose.onNodeWithText("readback").assertDoesNotExist()
                compose.onNodeWithText(hint).assertDoesNotExist()
                compose.onNodeWithText(send).assertHasClickAction()
                compose.runOnIdle { selected.value = first }
                compose.onNodeWithText(hint).assertExists()

                for (mask in listOf(8L, 4294967295L, null)) {
                    change(mask)
                    compose.onNodeWithText(hint).assertDoesNotExist()
                    onMain {
                        assertTrue(client.sendClipboardToRemote(viewer, "synthetic"))
                        val request = messages.receive()
                        assertEquals("setclip", request.getString("type"))
                        assertEquals(first.nodeId, request.getString("nodeid"))
                        assertEquals("synthetic", request.getString("data"))
                        client.clipboardState.first { it?.kind == ClipboardKind.Send && it.status == ClipboardStatus.Success }
                    }
                }
            }
        } finally {
            scope.cancel()
            server.shutdown()
            context.deleteSharedPreferences(namespace)
        }
    }
}
