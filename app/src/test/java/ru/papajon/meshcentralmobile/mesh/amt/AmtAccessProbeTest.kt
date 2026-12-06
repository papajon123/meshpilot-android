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
import ru.papajon.meshcentralmobile.mesh.MeshAuthFailure
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateException
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateFailure
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateFailureKind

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
        val snapshot = (probe.await() as AmtProofOutcome.Confirmed).snapshot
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
        assertEquals(AmtProofOutcome.Revoked(AmtAccessLoss.Removed("node//work")), probe.await())
        assertTrue(socket.cancelled)
    }

    @Test fun signInFailuresLeaveDistinctOutcomesAndCloseTheirSocket() = runBlocking {
        val replies = listOf(
            """{"action":"close","cause":"noauth","msg":"tokenrequired","email2fa":true}""" to
                { outcome: AmtProofOutcome -> assertTrue((outcome as AmtProofOutcome.Challenge).challenge.email) },
            """{"action":"close","cause":"noauth","msg":"noauth-2a"}""" to
                { outcome: AmtProofOutcome -> assertEquals(AmtProofOutcome.Rejected(MeshAuthFailure.BadCredentials), outcome) },
            """{"action":"userinfo","userinfo":{"_id":"user//different"}}""" to
                { outcome: AmtProofOutcome -> assertEquals(AmtProofOutcome.IdentityChanged, outcome) },
        )
        for ((reply, check) in replies) {
            lateinit var socket: Socket
            val probe = async(start = CoroutineStart.UNDISPATCHED) {
                readAmtSignedInSnapshot({ req, listener -> Socket(req, listener).also { socket = it } }, request,
                    "user//operator", "node//work", null)
            }
            socket.receive(reply)
            check(probe.await())
            assertTrue(socket.cancelled)
            assertTrue(socket.sent.isEmpty())
        }
    }

    @Test fun trustFailuresAndInterruptedConnectionsPreserveTheirOutcome() = runBlocking {
        val trust = ServerCertificateFailure(ServerCertificateFailureKind.Changed, "a".repeat(64),
            "CN=meshcentral.example.com", 0L, 1L, "meshcentral.example.com:443", "b".repeat(64))
        val failures = listOf(
            javax.net.ssl.SSLHandshakeException("trust").apply { initCause(ServerCertificateException(trust)) } to
                AmtProofOutcome.Trust(trust),
            java.io.IOException("interrupted") to AmtProofOutcome.Unavailable,
        )
        for ((failure, expected) in failures) {
            lateinit var socket: Socket
            val probe = async(start = CoroutineStart.UNDISPATCHED) {
                readAmtSignedInSnapshot({ req, listener -> Socket(req, listener).also { socket = it } }, request,
                    "user//operator", "node//work", null)
            }
            socket.listener.onFailure(socket, failure, null)
            assertEquals(expected, probe.await())
            assertTrue(socket.cancelled)
        }
    }
}
