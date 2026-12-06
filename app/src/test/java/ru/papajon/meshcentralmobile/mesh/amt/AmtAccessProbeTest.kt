package ru.papajon.meshcentralmobile.mesh.amt

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AmtAccessProbeTest {
    private val request = Request.Builder().url("https://meshcentral.example.com/control.ashx").build()

    private class Socket(val req: Request, val listener: WebSocketListener) : WebSocket {
        val sent = mutableListOf<JSONObject>()
        var cancelled = false
        override fun request() = req
        override fun queueSize() = 0L
        override fun send(text: String): Boolean = sent.add(JSONObject(text))
        override fun send(bytes: ByteString) = false
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { cancelled = true }
        fun receive(text: String) = listener.onMessage(this, text)
    }

    @Test fun malformedCorrelatedRepliesCannotCountAsAclSnapshots() {
        assertNull(JSONObject("""{"action":"meshes","meshes":[{"links":{}}]}""").amtMeshes())
        assertNull(JSONObject("""{"action":"meshes","meshes":[{"_id":"mesh//lab","links":[]}]}""").amtMeshes())
        assertNull(JSONObject("""{"action":"meshes","meshes":[{"_id":"mesh//lab"},{"_id":"mesh//lab"}]}""").amtMeshes())
        val badPage = JSONObject("""{"action":"nodes","skip":-1,"nodes":{"mesh//lab":[{"_id":"node//work"}]}}""")
        assertNull(badPage.amtAddressedDevice("node//work"))
        assertTrue(JSONObject("""{"action":"meshes","meshes":[]}""").amtMeshes()?.isEmpty() == true)
    }

    @Test fun probeConfirmsACompleteSnapshotFromItsOwnLoginAndOnlyCorrelatedReplies() = runBlocking {
        lateinit var socket: Socket
        val probe = async(start = CoroutineStart.UNDISPATCHED) {
            readAmtSignedInSnapshot({ req, listener -> Socket(req, listener).also { socket = it } }, request,
                "user//operator", "node//work", "mesh//group")
        }
        socket.receive("""{"action":"userinfo","userinfo":{"_id":"user//operator","siteadmin":4294967295}}""")
        assertTrue(socket.sent.isEmpty())
        socket.receive("""{"action":"serverinfo","serverinfo":{"features2":8192,"manageAllDeviceGroups":true}}""")
        val tag = socket.sent.first().getString("tag")
        assertEquals("node//work", socket.sent.last().getString("id"))
        assertEquals(0, socket.sent.last().getInt("skip"))
        assertEquals("", socket.sent.last().getString("filter"))
        socket.receive("""{"action":"event","event":{"action":"removenode","nodeid":"node//another"}}""")
        socket.receive("""{"action":"meshes","tag":"old-request","meshes":[]}""")
        socket.receive("""{"action":"nodes","responseid":"$tag","nodes":{"mesh//group":[{"_id":"node//work"}]}}""")
        assertFalse(probe.isCompleted)
        socket.receive("""{"action":"meshes","tag":"$tag","meshes":[{"_id":"mesh//group"}]}""")
        val snapshot = requireNotNull(probe.await())
        assertTrue(snapshot.server.manageAllDeviceGroups)
        assertEquals("node//work", snapshot.device.nodeId)
        assertEquals("mesh//group", snapshot.groups.single().id)
        assertTrue(socket.cancelled)
    }

    @Test fun anEventForTheTargetInvalidatesAnInFlightProof() = runBlocking {
        lateinit var socket: Socket
        val probe = async(start = CoroutineStart.UNDISPATCHED) {
            readAmtSignedInSnapshot({ req, listener -> Socket(req, listener).also { socket = it } }, request,
                "user//operator", "node//work", "mesh//group")
        }
        socket.receive("""{"action":"serverinfo","serverinfo":{"features2":0}}""")
        socket.receive("""{"action":"userinfo","userinfo":{"_id":"user//operator"}}""")
        val tag = socket.sent.first().getString("tag")
        socket.receive("""{"action":"meshes","tag":"$tag","meshes":[]}""")
        socket.receive("""{"action":"event","event":{"action":"removenode","nodeid":"node//work"}}""")
        socket.receive("""{"action":"nodes","responseid":"$tag","nodes":{"mesh//group":[{"_id":"node//work"}]}}""")
        assertNull(probe.await())
        assertTrue(socket.cancelled)
    }
}
