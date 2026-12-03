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
import ru.papajon.meshcentralmobile.mesh.MeshCentralClient
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.security.SecureVault
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Explicit loss of access to an Intel AMT computer, end to end through [MeshCentralClient]: a synthetic
 * MeshCentral control channel with a device list, and a hardware relay that streams a real Android
 * bitmap. The server's `removenode`, `deletemesh` of the device's group and an explicit sign-in refusal end
 * the session whatever the list state.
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

    @Test fun deletingTheGroupEndsTheStreamWithEveryAnswerHeld() = fixture { f ->
        val relay = f.stream()
        f.holdNodes = true
        f.event("deletemesh")
        f.event("deletemesh")
        f.assertEnded(relay, R.string.device_missing)
        // The held answers arrive late, still listing the device: neither they nor Retry reopen anything.
        // Wait for a real held request and a new value from the subsequent list, not a flag that was
        // already true before the group deletion.
        await { f.held.isNotEmpty() }
        f.devices[NODE] = f.node(NODE, "Workstation updated")
        f.release()
        await { f.client.clientState.value.devicesCurrent &&
            f.client.clientState.value.devices.any { it.nodeId == NODE && it.name == "Workstation updated" } &&
            f.client.eventSnapshotRefreshIdle }
        f.client.reconnectDesktop()
        Thread.sleep(300)
        assertEquals(1, f.relays.size)
        assertEquals(1, f.failures.size)
    }

    @Test fun deletingTheGroupEndsAStreamOpenedThroughDirectDeviceRights() = fixture(direct = true) { f ->
        val relay = f.stream()
        f.holdNodes = true
        f.event("deletemesh")
        f.assertEnded(relay, R.string.device_missing)
    }

    @Test fun deletingTheGroupWhileTheRelayOpensAndTheListIsUnavailableEndsIt() = fixture { f ->
        f.streamOnOpen = false
        assertNotNull(f.client.connectAmtDesktop(f.listed()))
        await { f.relays.size == 1 }
        val relay = f.relays.single()
        f.holdNodes = true
        f.dropControl()
        await { f.controlOpens.get() == 2 && f.held.isNotEmpty() && !f.client.clientState.value.devicesCurrent }
        f.event("deletemesh")
        await { relay.closed }
        await { f.failures.size == 1 }
        assertEquals(UiText.Resource(R.string.device_missing), f.failures.single().reason)
        assertEquals(ConnectionState.Failed, f.client.desktopState.value.connectionState)
    }

    @Test fun deletingAnotherOrTheFormerGroupLeavesTheStream() = fixture { f ->
        val relay = f.stream()
        f.event("deletemesh", "mesh//unrelated")
        // The server moves the device to the other group, then deletes its former group.
        f.devices[NODE] = f.node(NODE, "Workstation").put("meshid", OTHER)
        f.event("nodemeshchange")
        await { f.listed().meshId == OTHER }
        f.event("deletemesh", MESH)
        Thread.sleep(500)
        assertFalse(relay.closed)
        assertTrue(f.failures.isEmpty())
        assertFalse(f.client.desktopState.value.viewOnly)
        f.event("deletemesh", OTHER)
        f.assertEnded(relay, R.string.device_missing)
    }

    private class Relay(val socket: WebSocket) { @Volatile var closed = false }

    private class Fixture(val client: MeshCentralClient, val scope: CoroutineScope, val direct: Boolean) {
        val server = MockWebServer()
        @Volatile var control: WebSocket? = null
        val controlOpens = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var holdNodes = false
        @Volatile var streamOnOpen = true
        val held = CopyOnWriteArrayList<JSONObject>()
        val relays = CopyOnWriteArrayList<Relay>()
        val failures = CopyOnWriteArrayList<AmtSessionFailure>()
        /** The server's devices, in its order. */
        val devices = java.util.Collections.synchronizedMap(LinkedHashMap<String, JSONObject>())

        private fun links() = JSONObject().put(USER, JSONObject().put("rights", 0xFFFFFFFFL))
        /** With [direct], the account's rights are on the device itself and its groups grant nothing. */
        fun node(id: String, name: String) = JSONObject().put("_id", id).put("name", name).put("meshid", MESH).put("conn", 5)
            .put("mtype", 2).put("agent", JSONObject().put("id", 3).put("caps", 15))
            .put("intelamt", JSONObject().put("state", 2).put("ver", "16.1.25").put("sku", 16392).put("tls", 0).put("user", "admin"))
            .apply { if (direct) put("links", links()) }
        private fun meshes(request: JSONObject? = null) = JSONObject().put("action", "meshes").put("meshes", JSONArray().apply {
            listOf(MESH, OTHER).forEach { put(JSONObject().put("_id", it).put("name", it).put("mtype", 2).put("links", if (direct) JSONObject() else links())) }
        }).apply {
            // The control broker correlates requested mesh snapshots; only the startup message is unsolicited.
            request?.optString("responseid")?.takeIf { it.isNotBlank() }?.let { put("responseid", it) }
        }.toString()

        fun listed(): MeshDevice = client.clientState.value.devices.first { it.nodeId == NODE }
        fun event(action: String, mesh: String = MESH) = control!!.send(JSONObject().put("action", "event").put("event", when (action) {
            "removenode" -> JSONObject().put("action", "removenode").put("nodeid", NODE)
            "deletemesh" -> JSONObject().put("action", "deletemesh").put("meshid", mesh).put("name", mesh).put("mtype", 2)
            "nodemeshchange" -> JSONObject().put("action", "nodemeshchange").put("nodeid", NODE).put("oldMeshId", MESH)
                .put("newMeshId", OTHER).put("node", devices.getValue(NODE))
            else -> JSONObject().put("action", action).put("node", node(NODE, "Workstation"))
        }).toString())

        fun dropControl() { control!!.close(1000, null) }

        /** Answers the held requests late, in order. */
        fun release() {
            holdNodes = false
            held.forEach { control!!.send(if (it.optString("action") == "meshes") meshes(it) else answer(it)) }
            held.clear()
        }

        private fun answer(request: JSONObject): String {
            val id = request.optString("id").takeIf { it.isNotEmpty() }
            val all = synchronized(devices) { devices.values.toList() }.filter { id == null || it.getString("_id") == id }
            return JSONObject().put("action", "nodes").put("responseid", request.optString("responseid")).put("skip", 0)
                .put("limit", LIMIT).put("filter", request.optString("filter")).put("totalcount", all.size)
                .put("nodes", JSONObject().apply {
                    all.take(LIMIT).groupBy { it.getString("meshid") }.forEach { (mesh, nodes) -> put(mesh, JSONArray(nodes)) }
                }).toString()
        }

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.encodedPath == "/webrelay.ashx") {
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
                            webSocket.send("""{"action":"serverinfo","serverinfo":{"maxdeviceview":$LIMIT,"features2":0}}""")
                            webSocket.send("""{"action":"userinfo","userinfo":{"_id":"$USER","name":"lab"}}""")
                            webSocket.send(meshes())
                            webSocket.send("""{"action":"authcookie","cookie":"synthetic-cookie"}""")
                        }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val message = JSONObject(text)
                            when (message.optString("action")) {
                                "nodes" -> if (holdNodes && !message.optString("id").startsWith("android-events-")) held += message
                                    else webSocket.send(answer(message))
                                "meshes" -> if (holdNodes) held += message else webSocket.send(meshes(message))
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

    private fun fixture(direct: Boolean = false, block: (Fixture) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("amt-access-$name", mode)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val vault = SecureVault(isolated)
        val client = MeshCentralClient(vault, scope)
        val f = Fixture(client, scope, direct)
        f.devices[NODE] = f.node(NODE, "Workstation")
        scope.launch(Dispatchers.Unconfined) { client.amtFailures.collect { f.failures += it } }
        f.server.start()
        try {
            client.login(f.server.url("/").toString(), "lab", "synthetic-password")
            await { client.clientState.value.devicesCurrent && client.clientState.value.serverCapabilities.features2 != null &&
                runCatching { f.listed().intelAmt != null }.getOrDefault(false) }
            block(f)
        } finally { client.close(); scope.cancel(); vault.clearCredentials(); f.server.shutdown() }
    }

    companion object {
        private const val NODE = "node//amt"
        private const val MESH = "mesh//lab"
        private const val OTHER = "mesh//other"
        private const val USER = "user//lab"
        private const val LIMIT = 50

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
