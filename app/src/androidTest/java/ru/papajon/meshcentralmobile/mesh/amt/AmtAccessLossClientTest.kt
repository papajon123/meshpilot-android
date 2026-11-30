package ru.papajon.meshcentralmobile.mesh.amt

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.DesktopTransport
import ru.papajon.meshcentralmobile.mesh.DeviceListQuery
import ru.papajon.meshcentralmobile.mesh.MeshCentralClient
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.security.SecureVault
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Loss of access to an Intel AMT computer, end to end through [MeshCentralClient]: a synthetic
 * MeshCentral control channel with a paged device list, and a hardware relay that streams a real
 * Android bitmap. Only a confirmed signal ends the session; a stale, local or partial list does not.
 */
class AmtAccessLossClientTest {
    @Test fun removalEndsAnOpenStreamAndReleasesTheSlotOnce() = fixture { f ->
        val relay = f.stream()
        f.event("removenode")
        f.assertEnded(relay, R.string.device_missing)
    }

    @Test fun removalEndsTheSessionWhileTheListIsStillLoading() = fixture { f ->
        val relay = f.stream()
        f.holdNodes = true
        f.dropControl() // the reconnected list is not answered: devicesCurrent stays false
        await { f.controlOpens.get() == 2 && f.held.isNotEmpty() && !f.client.clientState.value.devicesCurrent }
        assertFalse(relay.closed)
        f.event("removenode")
        f.assertEnded(relay, R.string.device_missing)
    }

    @Test fun aDeviceRemovedAndAddedBackInOneBurstStaysEnded() = fixture { f ->
        val relay = f.stream()
        f.event("removenode")
        f.event("addnode")
        f.assertEnded(relay, R.string.device_missing)
        // A paged list reads the page again for an added device, as the visible device list does.
        f.client.refreshDevices()
        await { f.client.clientState.value.devices.any { it.nodeId == NODE } }
        assertEquals(1, f.failures.size)
        // Retry of the ended session opens nothing; a new open of the listed device does.
        f.client.reconnectDesktop()
        Thread.sleep(300)
        assertEquals(1, f.relays.size)
        assertNotNull(f.client.connectAmtDesktop(f.listed()))
        await { f.relays.size == 2 }
    }

    @Test fun anExplicitSignInRefusalEndsTheSession() = fixture { f ->
        val relay = f.stream()
        f.control!!.send("""{"action":"close","cause":"noauth"}""")
        f.assertEnded(relay, R.string.relay_sign_in_required)
    }

    @Test fun removalWhileTheRelayIsOpeningEndsIt() = fixture { f ->
        f.streamOnOpen = false
        assertNotNull(f.client.connectAmtDesktop(f.listed()))
        await { f.relays.size == 1 }
        val relay = f.relays.single()
        f.event("removenode")
        await { relay.closed }
        await { f.failures.size == 1 }
        assertEquals(UiText.Resource(R.string.device_missing), f.failures.single().reason)
        assertEquals(ConnectionState.Failed, f.client.desktopState.value.connectionState)
    }

    @Test fun openingUsesTheCurrentListNotTheCallersCopy() = fixture { f ->
        val copy = f.listed()
        f.event("removenode")
        await { f.client.clientState.value.devices.none { it.nodeId == NODE } }
        assertNull(f.client.connectAmtDesktop(copy))
        Thread.sleep(300)
        assertTrue(f.relays.isEmpty())
    }

    @Test fun rightsChangesWithoutRemovalAdjustInputAndARevocationEnds() = fixture { f ->
        val relay = f.stream()
        f.rights = 8 or 256 // remote control, view only
        f.control!!.send(f.meshes())
        await { f.client.desktopState.value.viewOnly }
        f.rights = -1
        f.control!!.send(f.meshes())
        await { !f.client.desktopState.value.viewOnly }
        assertFalse(relay.closed)
        assertTrue(f.failures.isEmpty())
        f.rights = 8 or 0x800 // no Intel AMT
        f.control!!.send(f.meshes())
        f.assertEnded(relay, R.string.amt_reason_denied)
    }

    // A transport drop reconnects the control channel; the session survives every list it gets back
    // unless that list is the server's complete, unfiltered answer without the device.

    @Test fun reconnectWithTheDeviceListedKeepsTheStreamAndRestoresInput() = reconnect(Selection.All, removed = false, ended = false)

    @Test fun reconnectToACompleteListWithoutTheDeviceEndsTheSession() = reconnect(Selection.All, removed = true, ended = true)

    @Test fun reconnectToAPartialPageWithoutTheDeviceKeepsTheStream() = reconnect(Selection.Partial, removed = false, ended = false)

    @Test fun reconnectWithANameFilterThatExcludesTheDeviceKeepsTheStream() = reconnect(Selection.Filtered, removed = true, ended = false)

    @Test fun reconnectWithAnEmptyFavoritesSelectionKeepsTheStream() = reconnect(Selection.EmptyIds, removed = true, ended = false)

    @Test fun reconnectWithAnotherDeviceSelectedByIdKeepsTheStream() = reconnect(Selection.OtherIds, removed = true, ended = false)

    @Test fun reconnectToACompleteCollectedListWithoutTheDeviceEndsTheSession() = reconnect(Selection.Collected, removed = true, ended = true)

    private enum class Selection { All, Partial, Filtered, EmptyIds, OtherIds, Collected }

    private fun reconnect(selection: Selection, removed: Boolean, ended: Boolean) = fixture { f ->
        val relay = f.stream()
        // The next server answer is a first page that is full without the Intel AMT computer.
        if (selection == Selection.Partial) { f.limit = 1; f.putFirst(OTHER, "Another computer") }
        val query = when (selection) {
            Selection.All, Selection.Partial -> null
            Selection.Filtered -> DeviceListQuery("another")
            Selection.EmptyIds -> DeviceListQuery(ids = emptySet())
            Selection.OtherIds -> DeviceListQuery(ids = setOf(OTHER))
            Selection.Collected -> DeviceListQuery(collect = true)
        }?.normalized()
        if (query != null) {
            f.client.searchDevices(query.filter, query.collect, query.ids)
            await { f.client.clientState.value.let { it.devicesCurrent && !it.devicePage.loading && it.devicePage.query == query } }
        }
        Thread.sleep(200)
        assertFalse("The selection alone must not end the session", relay.closed)
        assertTrue(f.failures.isEmpty())
        if (removed) f.devices.remove(NODE)
        f.dropControl()
        await { f.controlOpens.get() == 2 }
        await(10_000) { f.client.clientState.value.devicesCurrent && f.client.clientState.value.socketConnected }
        if (ended) {
            f.assertEnded(relay, R.string.device_missing)
        } else {
            Thread.sleep(500)
            assertFalse("Unconfirmed absence closed the relay", relay.closed)
            assertTrue(f.failures.isEmpty())
            val desktop = f.client.desktopState.value
            assertEquals(ConnectionState.Connected, desktop.connectionState)
            assertNotNull(desktop.framebuffer)
            assertTrue("The open session keeps its device", f.client.clientState.value.devices.any { it.nodeId == NODE })
            if (selection == Selection.All) await { !f.client.desktopState.value.viewOnly }
        }
    }

    private class Relay(val socket: WebSocket) { @Volatile var closed = false }

    private class Fixture(val client: MeshCentralClient, val scope: CoroutineScope) {
        val server = MockWebServer()
        @Volatile var control: WebSocket? = null
        val controlOpens = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var limit = 50
        @Volatile var rights = -1
        @Volatile var holdNodes = false
        @Volatile var streamOnOpen = true
        val held = CopyOnWriteArrayList<JSONObject>()
        val relays = CopyOnWriteArrayList<Relay>()
        val failures = CopyOnWriteArrayList<AmtSessionFailure>()
        /** The server's devices, in its order. */
        val devices = java.util.Collections.synchronizedMap(LinkedHashMap<String, JSONObject>())
        /** Puts a device first in the server's order, so a one-device page leaves the Intel AMT computer out. */
        fun putFirst(id: String, name: String) = synchronized(devices) {
            val rest = LinkedHashMap(devices); devices.clear(); devices[id] = node(id, name); devices.putAll(rest)
        }

        fun node(id: String, name: String) = JSONObject().put("_id", id).put("name", name).put("meshid", MESH).put("conn", 4)
            .put("mtype", 2).put("agent", JSONObject().put("id", 3).put("caps", 15))
            .put("intelamt", JSONObject().put("state", 2).put("ver", "16.1.25").put("sku", 16392).put("tls", 0).put("user", "admin"))
        fun meshes(responseId: String? = null) = JSONObject().put("action", "meshes").put("meshes", JSONArray().put(JSONObject()
            .put("_id", MESH).put("name", "Lab").put("mtype", 2)
            .put("links", JSONObject().put(USER, JSONObject().put("rights", rights.toLong() and 0xFFFFFFFFL)))))
            .apply { if (responseId != null) put("responseid", responseId) }.toString()

        fun listed(): MeshDevice = client.clientState.value.devices.first { it.nodeId == NODE }
        fun event(action: String) = control!!.send(JSONObject().put("action", "event").put("event", when (action) {
            "removenode" -> JSONObject().put("action", "removenode").put("nodeid", NODE)
            else -> JSONObject().put("action", action).put("node", node(NODE, "Workstation"))
        }).toString())

        fun dropControl() { control!!.close(1000, null) }

        private fun answer(request: JSONObject): String {
            val id = request.optString("id").takeIf { it.isNotEmpty() }
            val filter = request.optString("filter").lowercase()
            val skip = request.optInt("skip", 0)
            val all = synchronized(devices) { devices.values.toList() }
                .filter { (id == null || it.getString("_id") == id) && (filter.isEmpty() || it.getString("name").lowercase().contains(filter)) }
            return JSONObject().put("action", "nodes").put("responseid", request.optString("responseid")).put("skip", skip)
                .put("limit", limit).put("filter", request.optString("filter")).put("totalcount", all.size)
                .put("nodes", JSONObject().put(MESH, JSONArray(all.drop(skip).take(limit)))).toString()
        }

        init {
            devices[NODE] = node(NODE, "Workstation")
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath
                    if (path == "/webrelay.ashx") {
                        assertEquals("2", request.requestUrl?.queryParameter("p"))
                        assertEquals(NODE, request.requestUrl?.queryParameter("host"))
                        return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            private lateinit var relay: Relay
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                relay = Relay(webSocket).also { relays += it }
                                if (streamOnOpen) handshake.forEach { webSocket.send(it.toByteString()) }
                            }
                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { relay.closed = true; webSocket.close(1000, null) }
                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { relay.closed = true }
                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { relay.closed = true }
                        })
                    }
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            control = webSocket
                            controlOpens.incrementAndGet()
                            webSocket.send("""{"action":"serverinfo","serverinfo":{"maxdeviceview":$limit,"features2":0}}""")
                            webSocket.send("""{"action":"userinfo","userinfo":{"_id":"$USER","name":"lab"}}""")
                            webSocket.send(meshes())
                            webSocket.send("""{"action":"authcookie","cookie":"synthetic-cookie"}""")
                        }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val message = JSONObject(text)
                            when (message.optString("action")) {
                                "nodes" -> if (holdNodes && !message.optString("id").startsWith("android-events-")) held += message
                                    else webSocket.send(answer(message))
                                "meshes" -> if (message.has("responseid")) webSocket.send(meshes(message.getString("responseid")))
                            }
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                    })
                }
            }
        }

        /** Opens the Intel AMT desktop and waits for a drawn frame in a real bitmap. */
        fun stream(): Relay {
            assertNotNull(client.connectAmtDesktop(listed()))
            await { client.desktopState.value.connectionState == ConnectionState.Connected && client.desktopState.value.framebuffer != null }
            assertEquals(DesktopTransport.IntelAmt, client.desktopState.value.transport)
            assertFalse(client.desktopState.value.viewOnly)
            return relays.single()
        }

        /**
         * Relay closed by the client, frame gone from the shared state, reason shown, and exactly one
         * failure that the workspace's slot watcher ([awaitAmtTerminalFailure]) accepts.
         */
        fun assertEnded(relay: Relay, reason: Int) {
            val since = failures.firstOrNull()?.generation ?: 1L
            val slot = scope.async { awaitAmtTerminalFailure(client.amtFailures, NODE, since) }
            await { relay.closed }
            await { failures.isNotEmpty() && slot.isCompleted }
            val desktop = client.desktopState.value
            assertEquals(ConnectionState.Failed, desktop.connectionState)
            assertNull("The last frame must not stay on screen", desktop.framebuffer)
            assertFalse(desktop.handshakeComplete)
            assertEquals(UiText.Resource(reason), desktop.message)
            Thread.sleep(500) // later list updates and duplicate signals must not report again
            assertEquals(listOf(UiText.Resource(reason)), failures.map { it.reason })
            assertTrue("No relay may stay open or be reopened", relays.all { it.closed })
        }
    }

    private fun fixture(block: (Fixture) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("amt-access-$name", mode)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val vault = SecureVault(isolated)
        val client = MeshCentralClient(vault, scope)
        val f = Fixture(client, scope)
        scope.launch(Dispatchers.Unconfined) { client.amtFailures.collect { f.failures += it } }
        f.server.start()
        try {
            client.login(f.server.url("/").toString(), "lab", "synthetic-password")
            await { client.clientState.value.devicesCurrent && client.clientState.value.devices.any { it.nodeId == NODE } &&
                client.clientState.value.serverCapabilities.features2 != null }
            await { runCatching { f.listed().intelAmt != null }.getOrDefault(false) }
            block(f)
        } finally { client.close(); scope.cancel(); vault.clearCredentials(); f.server.shutdown() }
    }

    companion object {
        private const val NODE = "node//amt"
        private const val OTHER = "node//aaa-other"
        private const val MESH = "mesh//lab"
        private const val USER = "user//lab"

        private fun be16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
        private fun be32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
        private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        private fun lp(s: String) = byteArrayOf(s.length.toByte()) + s.toByteArray()
        private fun rect(x: Int, y: Int, w: Int, h: Int, e: Int) = be16(x) + be16(y) + be16(w) + be16(h) + be32(e)

        /** Intel AMT redirection, digest authentication, KVM start, RFB setup and one 64x32 frame. */
        private val handshake: List<ByteArray> = run {
            val challenge = lp("Digest:0") + lp("n") + lp("auth")
            val red = bytes(1, 0x00, 0xF8)
            val tile = bytes(0) + bytes(red.size, 0, red.size.inv() and 0xff, 0xff) + red
            listOf(
                bytes(0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
                bytes(0x14, 0, 0, 0, 0) + le32(1) + bytes(4),
                bytes(0x14, 1, 0, 0, 4) + le32(challenge.size) + challenge,
                bytes(0x14, 0, 0, 0, 4) + le32(0),
                bytes(0x41, 0, 0, 0, 0, 0, 0, 0) + "RFB 003.008\n".toByteArray(),
                bytes(1, 1),
                bytes(0, 0, 0, 0),
                be16(64) + be16(32) + bytes(16, 16, 0, 1) + be16(31) + be16(63) + be16(31) + bytes(11, 5, 0, 0, 0, 0) + be32(0),
                bytes(0, 0) + be16(1) + rect(0, 0, 64, 32, 16) + be32(tile.size) + tile,
            )
        }

        private fun await(timeoutMillis: Long = 8000, condition: () -> Boolean) {
            val end = System.currentTimeMillis() + timeoutMillis
            while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
            assertTrue("Fixture did not reach the expected state", condition())
        }
    }
}
