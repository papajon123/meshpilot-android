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

    // A complete list without the device only starts the addressed check: two reads by ID a second apart.

    @Test fun aDatabaseErrorAnsweredAsAnEmptyListEndsNoSession() = fixture { f ->
        val relay = f.stream()
        val agent = f.agentSessions()
        f.emptyNextListing = true
        val listings = f.listings.get()
        f.client.refreshDevices()
        await { f.listings.get() > listings && f.readsById.get() >= 1 }
        await { f.client.clientState.value.resolvingDeviceIds.isEmpty() }
        f.assertAlive(relay, agent)
    }

    @Test fun aDeviceThatShiftsBetweenCollectedPagesEndsNoSession() = fixture { f ->
        val relay = f.stream()
        val agent = f.agentSessions()
        // A one-device page: the first read returns the other computer, which then disappears, so the
        // Intel AMT computer shifts onto the page that was already read.
        f.limit = 1
        f.putFirst(OTHER, "Another computer")
        f.afterListing = { f.afterListing = null; f.devices.remove(OTHER) }
        f.client.searchDevices("", true)
        await { f.client.clientState.value.let { it.devicesCurrent && it.devicePage.collecting && !it.devicePage.loading } }
        await { f.readsById.get() >= 1 && f.client.clientState.value.resolvingDeviceIds.isEmpty() }
        f.assertAlive(relay, agent)
    }

    @Test fun aCompleteListWithoutTheDeviceEndsTheSessionOnlyAfterTheCheckConfirmsIt() = fixture { f ->
        val relay = f.stream()
        f.devices.remove(NODE)
        f.client.refreshDevices()
        f.assertEnded(relay, R.string.device_missing)
        assertTrue("Absence is confirmed by two reads by ID", f.readsById.get() >= 2)
    }

    @Test fun aCompleteListWithoutTheDeviceWhileTheCheckFindsItEndsNoSession() = fixture { f ->
        val relay = f.stream()
        val agent = f.agentSessions()
        f.hideFromListings = true
        f.client.refreshDevices()
        await { f.readsById.get() >= 1 && f.client.clientState.value.resolvingDeviceIds.isEmpty() }
        f.assertAlive(relay, agent)
    }

    // A record kept across a reconnect keeps the session and its picture, never the input: that waits for
    // the new socket's authorization, the group rights and the device itself.

    @Test fun reconnectWithAnEmptySelectionResumesInputOnlyAfterAuthorization() = authorizationHeld(rights = -1) { f, relay ->
        await { !f.client.desktopState.value.viewOnly && f.client.sendMouseMove(5, 5) }
        assertTrue(f.readsById.get() >= 1)
        assertTrue(f.client.sendRemoteKey(0x41, true, false))
        assertTrue(f.client.sendRemoteKey(0x41, false, false))
        assertFalse(relay.closed)
        assertTrue(f.failures.isEmpty())
    }

    @Test fun reconnectAuthorizedWithViewOnlyRightsKeepsInputOff() = authorizationHeld(rights = 8 or 256) { f, relay ->
        await { f.readsById.get() >= 1 && f.client.clientState.value.confirmedDeviceGroups[NODE] != null }
        Thread.sleep(300)
        assertTrue(f.client.desktopState.value.viewOnly)
        assertFalse(f.client.sendMouseMove(5, 5))
        assertFalse(f.client.sendRemoteKey(0x41, true, false))
        assertFalse(relay.closed)
        assertTrue(f.failures.isEmpty())
    }

    @Test fun reconnectAuthorizedWithIntelAmtRevokedEndsTheSession() = authorizationHeld(rights = 8 or 0x800) { f, relay ->
        f.assertEnded(relay, R.string.amt_reason_denied)
    }

    /**
     * An open stream, a saved empty Favorites selection and a reconnect whose `userinfo` and `meshes`
     * are held: the local list is current at once, yet input stays off. [rights] then arrive with them.
     */
    private fun authorizationHeld(rights: Int, after: (Fixture, Relay) -> Unit) = fixture { f ->
        val relay = f.stream()
        val query = DeviceListQuery(ids = emptySet()).normalized()
        f.client.searchDevices(query.filter, query.collect, query.ids)
        await { f.client.clientState.value.let { it.devicesCurrent && it.devicePage.query == query } }
        f.holdAuthorization = true
        f.dropControl()
        await { f.controlOpens.get() == 2 }
        await { f.client.clientState.value.let { it.socketConnected && it.devicesCurrent } }
        await { f.client.desktopState.value.viewOnly }
        Thread.sleep(300)
        assertFalse(relay.closed)
        assertEquals(ConnectionState.Connected, f.client.desktopState.value.connectionState)
        assertNotNull("The picture stays", f.client.desktopState.value.framebuffer)
        assertTrue("The kept record is still listed", f.client.clientState.value.devices.any { it.nodeId == NODE })
        assertFalse("No pointer input before authorization", f.client.sendMouseMove(5, 5))
        assertFalse("No keyboard input before authorization", f.client.sendRemoteKey(0x41, true, false))
        assertTrue(f.failures.isEmpty())
        f.rights = rights
        f.releaseAuthorization()
        after(f, relay)
    }

    // A group whose rights this socket has not received makes access unknown: view-only, never an end.

    @Test fun aMoveToAGroupWithoutRightsYetIsViewOnlyAndResumesWithAccess() = moved(to = MESH2, rights = -1) { f, relay ->
        await { !f.client.desktopState.value.viewOnly && f.client.sendMouseMove(5, 5) }
        assertFalse(relay.closed)
        assertTrue(f.failures.isEmpty())
    }

    @Test fun aMoveToAGroupWithoutRightsYetEndsWhenItsRightsDenyAccess() = moved(to = MESH2, rights = null) { f, relay ->
        f.assertEnded(relay, R.string.amt_reason_denied)
    }

    @Test fun aMoveAfterAReconnectBeforeTheReadByIdKeepsInputOff() = fixture { f ->
        val relay = f.stream()
        f.dropControl()
        await { f.controlOpens.get() == 2 }
        await { f.client.clientState.value.let { it.socketConnected && it.devicesCurrent && !f.client.desktopState.value.viewOnly } }
        // The new socket listed the device; it moves, and every answer that could confirm it in the new
        // group (the list and the read by ID) is held. The new group's rights themselves are known.
        f.holdNodes = true
        f.otherGroups[MESH2] = -1
        f.move(MESH2, notify = true)
        await { f.client.desktopState.value.viewOnly }
        Thread.sleep(500)
        assertFalse(f.client.sendMouseMove(5, 5))
        assertFalse(f.client.sendRemoteKey(0x41, true, false))
        assertFalse(relay.closed)
        assertTrue(f.failures.isEmpty())
        f.releaseNodes()
        await { !f.client.desktopState.value.viewOnly && f.client.sendMouseMove(6, 6) }
        assertTrue(f.failures.isEmpty())
    }

    @Test fun aPositiveReadByIdBeforeTheGroupsRightsIsViewOnly() = fixture { f ->
        val relay = f.stream()
        // The server moved the computer without an event; a complete list leaves it out, the read by ID
        // finds it in a group whose rights this socket has not received yet.
        f.otherGroups[MESH2] = -1
        f.holdMeshes = true
        f.move(MESH2, notify = false)
        f.hideFromListings = true
        f.client.refreshDevices()
        await { f.readsById.get() >= 1 && f.client.clientState.value.devices.any { it.nodeId == NODE && it.meshId == MESH2 } }
        Thread.sleep(500)
        assertTrue(f.client.desktopState.value.viewOnly)
        assertFalse(f.client.sendMouseMove(5, 5))
        assertFalse(relay.closed)
        assertTrue(f.failures.isEmpty())
        assertNotNull(f.client.desktopState.value.framebuffer)
        f.releaseMeshes()
        await { !f.client.desktopState.value.viewOnly && f.client.sendMouseMove(6, 6) }
        assertTrue(f.failures.isEmpty())
    }

    /**
     * An open stream; the server moves the computer to [to] and sends the move event while `meshes`
     * answers are held. The session stays, view-only. Then `meshes` arrives with [rights] in the new
     * group (null: no membership there).
     */
    private fun moved(to: String, rights: Int?, after: (Fixture, Relay) -> Unit) = fixture { f ->
        val relay = f.stream()
        f.holdMeshes = true
        f.move(to, notify = true)
        await { f.client.desktopState.value.viewOnly }
        await { f.readsById.get() >= 1 && f.client.clientState.value.devices.any { it.nodeId == NODE && it.meshId == to } }
        Thread.sleep(500)
        assertTrue("Unknown rights in the new group are view-only", f.client.desktopState.value.viewOnly)
        assertFalse(f.client.sendMouseMove(5, 5))
        assertFalse(f.client.sendRemoteKey(0x41, true, false))
        assertFalse("Unknown rights never end the session", relay.closed)
        assertTrue(f.failures.isEmpty())
        assertNotNull(f.client.desktopState.value.framebuffer)
        if (rights != null) f.otherGroups[to] = rights
        f.releaseMeshes()
        after(f, relay)
    }

    // Any server event that may change access to the computer's group makes its rights unknown at once.

    // `meshes` arrives once, before the device, without its group; every later `meshes` is held, so only
    // the grant in the device record itself can confirm the rights.
    @Test fun aDirectGrantWithoutGroupMembershipOpensWithInput() = fixture({ it.member = false; it.directRights = 8; it.meshesAnswers = 1 }) { f ->
        val relay = f.stream()
        assertTrue(f.client.sendMouseMove(5, 5))
        assertFalse(relay.closed)
        assertTrue(f.failures.isEmpty())
    }

    @Test fun aDeletedGroupStopsInputAtOnceAndEndsOnceConfirmed() = fixture { f ->
        val relay = f.stream()
        f.holdNodes = true
        f.holdMeshes = true
        f.groupEvent(JSONObject().put("action", "deletemesh").put("meshid", MESH))
        f.assertViewOnly(relay)
        // The server then deletes the group and its devices; the held reads answer without the computer.
        f.member = false
        f.devices.remove(NODE)
        f.releaseMeshes()
        f.releaseNodes()
        f.assertEnded(relay, R.string.device_missing)
    }

    @Test fun aGroupChangeDenyingIntelAmtStopsInputAtOnceAndEnds() = fixture { f ->
        val relay = f.stream()
        f.holdMeshes = true
        f.rights = 8 or 0x800
        f.groupEvent(JSONObject().put("action", "meshchange").put("meshid", MESH)
            .put("links", JSONObject().put(USER, JSONObject().put("rights", (8 or 0x800).toLong()))))
        f.assertViewOnly(relay)
        f.releaseMeshes()
        f.assertEnded(relay, R.string.amt_reason_denied)
    }

    // A grant on the computer itself confirms the record again at once; the group's part must already be
    // the one the event states, or the old group rights would keep input.
    @Test fun aGroupChangeLeavesADirectGrantOnlyItsOwnRights() = fixture({ it.directRights = 4 }) { f ->
        val relay = f.stream()
        assertTrue(f.client.sendMouseMove(5, 5))
        f.holdMeshes = true
        f.rights = 0
        f.groupEvent(JSONObject().put("action", "meshchange").put("meshid", MESH).put("links", JSONObject()))
        f.assertEnded(relay, R.string.amt_reason_denied)
    }

    @Test fun aRevokedOnlyMembershipStopsInputAtOnceAndEnds() = fixture { f ->
        val relay = f.stream()
        f.holdMeshes = true
        f.member = false
        f.groupEvent(JSONObject().put("action", "accountchange").put("account", JSONObject().put("_id", USER).put("links", JSONObject())))
        f.assertViewOnly(relay)
        f.releaseMeshes()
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
        /** False: the user is not a member of the computer's group, which `meshes` then leaves out. */
        @Volatile var member = true
        /** Rights granted to the user on the computer itself (`links` of its record), or none. */
        @Volatile var directRights: Int? = null
        /** Rights of other groups this user is a member of; a group absent here is not sent in `meshes`. */
        val otherGroups = java.util.concurrent.ConcurrentHashMap<String, Int>()
        /** `meshes` requests beyond this many answers are held as with [holdMeshes]. */
        @Volatile var meshesAnswers = Int.MAX_VALUE
        /** `meshes` requests wait for [releaseMeshes]. */
        @Volatile var holdMeshes = false
        private val heldMeshes = CopyOnWriteArrayList<String>()
        @Volatile var holdNodes = false
        @Volatile var streamOnOpen = true
        /** Listings (not reads by ID) leave the Intel AMT computer out, though it is reachable. */
        @Volatile var hideFromListings = false
        /** Answers the held list requests and reads by ID with the devices as they are now. */
        fun releaseNodes() { holdNodes = false; held.forEach { control!!.send(answer(it)) }; held.clear() }
        /** The next control socket gets `userinfo` and `meshes` only on [releaseAuthorization]. */
        @Volatile var holdAuthorization = false
        /** The next listing is MeshCentral's answer to a database error: an ordinary, empty `nodes`. */
        @Volatile var emptyNextListing = false
        /** Runs after a listing is answered, before the next request: lets devices shift between pages. */
        @Volatile var afterListing: (() -> Unit)? = null
        val listings = java.util.concurrent.atomic.AtomicInteger()
        val readsById = java.util.concurrent.atomic.AtomicInteger()
        /** Mesh Agent terminal and file relays, server side. */
        val agentRelays = CopyOnWriteArrayList<WebSocket>()
        val held = CopyOnWriteArrayList<JSONObject>()
        val relays = CopyOnWriteArrayList<Relay>()
        val failures = CopyOnWriteArrayList<AmtSessionFailure>()
        /** The server's devices, in its order. */
        val devices = java.util.Collections.synchronizedMap(LinkedHashMap<String, JSONObject>())
        /** Puts a device first in the server's order, so a one-device page leaves the Intel AMT computer out. */
        fun putFirst(id: String, name: String) = synchronized(devices) {
            val rest = LinkedHashMap(devices); devices.clear(); devices[id] = node(id, name); devices.putAll(rest)
        }

        fun node(id: String, name: String) = JSONObject().put("_id", id).put("name", name).put("meshid", MESH).put("conn", 5)
            .put("mtype", 2).put("agent", JSONObject().put("id", 3).put("caps", 15))
            .put("intelamt", JSONObject().put("state", 2).put("ver", "16.1.25").put("sku", 16392).put("tls", 0).put("user", "admin"))
            .apply { directRights?.let { put("links", JSONObject().put(USER, JSONObject().put("rights", it.toLong() and 0xFFFFFFFFL))) } }
        fun groupEvent(event: JSONObject) = control!!.send(JSONObject().put("action", "event").put("event", event).toString())
        private fun group(id: String, rights: Int) = JSONObject().put("_id", id).put("name", id.substringAfterLast('/')).put("mtype", 2)
            .put("links", JSONObject().put(USER, JSONObject().put("rights", rights.toLong() and 0xFFFFFFFFL)))
        fun meshes(responseId: String? = null) = JSONObject().put("action", "meshes").put("meshes", JSONArray()
            .apply { if (member) put(group(MESH, rights)); otherGroups.forEach { (id, r) -> put(group(id, r)) } })
            .apply { if (responseId != null) put("responseid", responseId) }.toString()
        /** Answers the held `meshes` requests with the rights as they are now. */
        fun releaseMeshes() { holdMeshes = false; heldMeshes.forEach { control!!.send(meshes(it.ifEmpty { null })) }; heldMeshes.clear() }
        /** Moves the computer to [meshId] on the server; with [notify] the server also sends the move event. */
        fun move(meshId: String, notify: Boolean) {
            devices[NODE] = node(NODE, "Workstation").put("meshid", meshId)
            if (notify) control!!.send(JSONObject().put("action", "event").put("event", JSONObject().put("action", "nodemeshchange")
                .put("nodeid", NODE).put("newMeshId", meshId)).toString())
        }

        fun listed(): MeshDevice = client.clientState.value.devices.first { it.nodeId == NODE }
        fun event(action: String) = control!!.send(JSONObject().put("action", "event").put("event", when (action) {
            "removenode" -> JSONObject().put("action", "removenode").put("nodeid", NODE)
            else -> JSONObject().put("action", action).put("node", node(NODE, "Workstation"))
        }).toString())

        fun dropControl() { control!!.close(1000, null) }

        private fun authorize(socket: WebSocket) {
            socket.send("""{"action":"userinfo","userinfo":{"_id":"$USER","name":"lab"}}""")
            socket.send(meshes())
        }
        fun releaseAuthorization() { holdAuthorization = false; authorize(control!!) }

        private fun answer(request: JSONObject): String {
            val id = request.optString("id").takeIf { it.isNotEmpty() }
            val filter = request.optString("filter").lowercase()
            val skip = request.optInt("skip", 0)
            if (id == null) listings.incrementAndGet() else if (!id.startsWith("android-events-")) readsById.incrementAndGet()
            val databaseError = id == null && emptyNextListing.also { if (it) emptyNextListing = false }
            val all = if (databaseError) emptyList() else synchronized(devices) { devices.values.toList() }
                .filter { (id == null || it.getString("_id") == id) && (filter.isEmpty() || it.getString("name").lowercase().contains(filter)) }
                .filter { id != null || !hideFromListings || it.getString("_id") != NODE }
            return JSONObject().put("action", "nodes").put("responseid", request.optString("responseid")).put("skip", skip)
                .put("limit", limit).put("filter", request.optString("filter")).put("totalcount", all.size)
                .put("nodes", JSONObject().apply {
                    all.drop(skip).take(limit).groupBy { it.getString("meshid") }.forEach { (mesh, nodes) -> put(mesh, JSONArray(nodes)) }
                }).toString()
        }

        init {
            devices[NODE] = node(NODE, "Workstation")
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath
                    if (path == "/meshrelay.ashx") {
                        return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) { agentRelays += webSocket; webSocket.send("c") }
                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                        })
                    }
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
                            if (!holdAuthorization) authorize(webSocket)
                            webSocket.send("""{"action":"authcookie","cookie":"synthetic-cookie"}""")
                        }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val message = JSONObject(text)
                            when (message.optString("action")) {
                                "nodes" -> if (holdNodes && !message.optString("id").startsWith("android-events-")) held += message
                                    else { webSocket.send(answer(message)); if (message.optString("id").isEmpty()) afterListing?.invoke() }
                                "meshes" -> if (holdMeshes || meshesAnswers <= 0) heldMeshes += message.optString("responseid")
                                    else { meshesAnswers--; webSocket.send(meshes(message.optString("responseid").ifEmpty { null })) }
                            }
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                    })
                }
            }
        }

        /** Input is refused at once while the session, its relay and picture stay. */
        fun assertViewOnly(relay: Relay) {
            await { client.desktopState.value.viewOnly }
            assertFalse(client.sendMouseMove(5, 5))
            assertFalse(client.sendRemoteKey(0x41, true, false))
            Thread.sleep(300)
            assertFalse("Unknown rights never end the session", relay.closed)
            assertTrue(failures.isEmpty())
            assertNotNull(client.desktopState.value.framebuffer)
        }

        /** Opens a Mesh Agent terminal and file session on the same computer; both reach Connected. */
        fun agentSessions(): List<ru.papajon.meshcentralmobile.mesh.session.RelayConnection> {
            val opened = listOf(ru.papajon.meshcentralmobile.mesh.session.RelayProtocol.AgentTerminal,
                ru.papajon.meshcentralmobile.mesh.session.RelayProtocol.AgentFiles).map { client.createRelayConnection(listed(), it).also { c -> c.connect() } }
            await { opened.all { it.state.value.phase == ru.papajon.meshcentralmobile.mesh.session.RelayPhase.Connected } && agentRelays.size == 2 }
            return opened
        }

        /**
         * Nothing ended: the Intel AMT relay is open with its frame and input, no failure was reported,
         * the device is listed, and both agent sessions take a frame after the list update.
         */
        fun assertAlive(relay: Relay, agent: List<ru.papajon.meshcentralmobile.mesh.session.RelayConnection>) {
            await { client.clientState.value.devices.any { it.nodeId == NODE } && !client.desktopState.value.viewOnly }
            agentRelays.forEach { it.send(ByteString.of(1, 2, 3)) }
            Thread.sleep(500)
            assertFalse("The Intel AMT relay was closed", relay.closed)
            assertTrue(failures.isEmpty())
            assertEquals(ConnectionState.Connected, client.desktopState.value.connectionState)
            assertNotNull(client.desktopState.value.framebuffer)
            agent.forEach { assertEquals("${it.protocol} ended", ru.papajon.meshcentralmobile.mesh.session.RelayPhase.Connected, it.state.value.phase) }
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

    private fun fixture(configure: (Fixture) -> Unit = {}, block: (Fixture) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("amt-access-$name", mode)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val vault = SecureVault(isolated)
        val client = MeshCentralClient(vault, scope)
        val f = Fixture(client, scope).also(configure)
        f.devices[NODE] = f.node(NODE, "Workstation")
        scope.launch(Dispatchers.Unconfined) { client.amtFailures.collect { f.failures += it } }
        f.server.start()
        try {
            client.login(f.server.url("/").toString(), "lab", "synthetic-password")
            await { client.clientState.value.devicesCurrent && client.clientState.value.devices.any { it.nodeId == NODE } &&
                client.clientState.value.serverCapabilities.features2 != null }
            await { runCatching { f.listed().intelAmt != null }.getOrDefault(false) && client.clientState.value.confirmedDeviceGroups[NODE] == MESH }
            block(f)
        } finally { client.close(); scope.cancel(); vault.clearCredentials(); f.server.shutdown() }
    }

    companion object {
        private const val NODE = "node//amt"
        private const val OTHER = "node//aaa-other"
        private const val MESH = "mesh//lab"
        private const val MESH2 = "mesh//moved"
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
