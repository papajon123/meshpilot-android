package ru.papajon.meshcentralmobile.mesh.amt

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.launch
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.DesktopTransport
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.MouseButton
import ru.papajon.meshcentralmobile.mesh.RemoteDesktopState
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.bytes
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.pixel
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateException
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateFailure
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateFailureKind

/**
 * The Android session end to end on the JVM: fake WebSockets driven step by step and a surface that
 * enforces the bounds Android's `Bitmap.setPixels` enforces.
 */
class AmtDesktopSessionTest {
    private class FakeSocket(val request: Request, val listener: WebSocketListener) : WebSocket {
        val sent = mutableListOf<ByteArray>()
        var cancelled = false
        var closed = false
        /** Runs when the session closes or cancels this socket, outside the session's lock. */
        var onClose: () -> Unit = {}
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = !cancelled && !closed
        override fun send(bytes: ByteString): Boolean { if (cancelled || closed) return false; sent += bytes.toByteArray(); return true }
        override fun close(code: Int, reason: String?): Boolean { closed = true; onClose(); return true }
        override fun cancel() { cancelled = true; onClose() }
        fun open() = listener.onOpen(this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Switching Protocols").build())
        fun receive(vararg parts: ByteArray) = listener.onMessage(this, parts.fold(ByteArray(0)) { a, b -> a + b }.toByteString())
        fun pointerEvents() = sent.count { it.size == 6 && it[0].toInt() == 5 }
    }

    /** Fails exactly where `Bitmap.setPixels` throws, so a size mismatch surfaces in the test. */
    private class StrictSurface(override val width: Int, override val height: Int) : AmtSurface {
        val pixels = IntArray(width * height)
        override val bitmap: Bitmap? = null
        override fun setPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
            require(x >= 0 && y >= 0 && x + width <= this.width && y + height <= this.height) { "region outside bitmap" }
            require(stride >= width) { "stride < width" }
            require(offset >= 0 && offset + (height - 1) * stride + width <= pixels.size) { "array too small" }
            for (row in 0 until height) System.arraycopy(pixels, offset + row * stride, this.pixels, (y + row) * this.width + x, width)
        }
    }

    private val sockets = mutableListOf<FakeSocket>()
    private val factory = WebSocket.Factory { request, listener -> FakeSocket(request, listener).also { sockets += it } }
    private val state = MutableStateFlow(RemoteDesktopState())
    private var device = MeshDevice("node//amt", "mesh//group", "Workstation", conn = 4, rights = MeshRights.FULL, agentId = 3, mtype = 2,
        intelAmt = IntelAmtInfo(state = 2, version = "16.1.25", sku = 16392, tls = 0, user = "admin"))
    private var features2: Long? = 0L
    /** False while the device list is loading or does not show the device. */
    private var listed = true
    private val surfaces = mutableListOf<StrictSurface>()
    private var beforeSocket: () -> Unit = {}
    /** Runs at every device lookup, before it answers. */
    private var onLookup: () -> Unit = {}
    private val certificateFailures = mutableListOf<ServerCertificateFailure>()
    private val session = AmtDesktopSession(
        socketFactory = { request, listener -> beforeSocket(); factory.newWebSocket(request, listener) },
        state = state,
        authCookie = { "synthetic-cookie" },
        currentDevice = { id -> onLookup(); device.takeIf { it.nodeId == id && listed } },
        features2 = { features2 },
        onCertificateFailure = { certificateFailures += it },
        surfaceFactory = { w, h -> StrictSurface(w, h).also { surfaces += it } },
    )
    private val base = "https://meshcentral.example.com/".toHttpUrl()

    private fun streaming(width: Int = 64, height: Int = 32): FakeSocket {
        session.connect(base, device)
        val socket = sockets.last()
        socket.open()
        socket.receive(AmtTestWire.startReply)
        socket.receive(AmtTestWire.authQueryReply)
        socket.receive(AmtTestWire.digestChallenge())
        socket.receive(AmtTestWire.authSuccess)
        socket.receive(AmtTestWire.kvmStartReply, AmtTestWire.rfbVersion)
        socket.receive(AmtTestWire.securityTypes)
        socket.receive(AmtTestWire.securityOk)
        socket.receive(AmtTestWire.serverInit(width, height))
        assertEquals(ConnectionState.Connected, state.value.connectionState)
        return socket
    }

    @Test fun fullRightsInAViewOnlyDomainSendNoInput() {
        features2 = 0x2000L
        val socket = streaming()
        assertTrue(state.value.viewOnly)
        assertFalse(session.sendMouseMove(5, 5))
        assertFalse(session.sendMouseButton(5, 5, MouseButton.Left, true))
        assertFalse(session.sendRemoteKey(0x41, true, false))
        assertEquals(0, session.sendUnicodeText("abc"))
        assertFalse(session.sendCtrlAltDel())
        assertTrue(socket.sent.none { it[0].toInt() == 4 || it[0].toInt() == 5 })
    }

    @Test fun aGrantRestrictedDuringTheSessionStopsInputAndReleasesHeldButtons() {
        val socket = streaming()
        assertTrue(session.sendMouseButton(5, 5, MouseButton.Left, true))
        assertTrue(session.sendRemoteKey(0x41, true, false))
        device = device.copy(rights = MeshRights.REMOTE_CONTROL or MeshRights.REMOTE_VIEW)
        val before = socket.sent.size
        assertFalse(session.sendMouseMove(6, 6))
        session.refreshPolicy()
        assertTrue(state.value.viewOnly)
        // The held key and button are released; nothing new is pressed.
        val released = socket.sent.drop(before)
        assertTrue(released.any { it[0].toInt() == 4 && it[1].toInt() == 0 })
        assertTrue(released.any { it[0].toInt() == 5 && it[1].toInt() == 0 })
        assertFalse(session.sendRemoteKey(0x42, true, false))
    }

    /** Issue 61 changes the Mesh Agent double tap only: Intel AMT still double-clicks at the second tap. */
    @Test fun aDoubleTapKeepsItsIntelAmtPointerEventsAndPoint() {
        val socket = streaming()
        val before = socket.sent.size
        // The pointer stays where Intel AMT clicked: the second tap's point.
        assertEquals(30 to 20, session.sendMouseSecondClick(30, 20, first = 10 to 10))
        val tap = socket.sent.drop(before).map { it.toList() }
        val reference = socket.sent.size
        assertTrue(session.sendMouseDoubleClick(30, 20))
        assertEquals(socket.sent.drop(reference).map { it.toList() }, tap)
        assertEquals(4, tap.size)
        assertTrue(tap.all { it[0].toInt() == 5 && it.subList(2, 6) == listOf<Byte>(0, 30, 0, 20) })
    }

    @Test fun retryUsesTheCurrentDeviceAndHonoursRevokedCredentials() {
        streaming()
        val socketsBefore = sockets.size
        device = device.copy(intelAmt = device.intelAmt!!.copy(user = null))
        assertNull(session.reconnect())
        assertEquals(socketsBefore, sockets.size)
        assertEquals(ConnectionState.Failed, state.value.connectionState)
        assertEquals(UiText.Resource(R.string.amt_reason_no_credentials), state.value.message)
        assertEquals(0, session.retainedPixels)
    }

    @Test fun disconnectFreesBothFrameBuffers() {
        streaming(width = 640, height = 480)
        assertEquals(640 * 480 * 2, session.retainedPixels)
        session.disconnect()
        assertEquals(0, session.retainedPixels)
        assertEquals(RemoteDesktopState(), state.value)
    }

    @Test fun twoShrinksInOneMessageKeepTheSurfaceAndPixelsTheSameSize() {
        val socket = streaming(width = 64, height = 32)
        socket.receive(AmtTestWire.updateHeader(3), AmtTestWire.rect(0, 0, 1024, 768, -223),
            AmtTestWire.rect(0, 0, 640, 480, -223), AmtTestWire.zrleStored(600, 440, 64, 64, bytes(1) + pixel(0xF800)))
        assertEquals(ConnectionState.Connected, state.value.connectionState)
        assertEquals(640 to 480, state.value.remoteWidth to state.value.remoteHeight)
        val surface = surfaces.last()
        assertEquals(640 to 480, surface.width to surface.height)
        assertEquals(0xFFFF0000.toInt(), surface.pixels[479 * 640 + 639])
        // Then growing again works the same way.
        socket.receive(AmtTestWire.updateHeader(1), AmtTestWire.rect(0, 0, 800, 600, -223))
        assertEquals(800 to 600, surfaces.last().width to surfaces.last().height)
    }

    @Test fun anOversizedScreenEndsTheSessionWithAReasonAndFreesTheSlot() {
        val generation = session.connect(base, device)
        val socket = sockets.last()
        socket.open()
        socket.receive(AmtTestWire.startReply, AmtTestWire.authQueryReply)
        socket.receive(AmtTestWire.digestChallenge())
        socket.receive(AmtTestWire.authSuccess)
        socket.receive(AmtTestWire.kvmStartReply, AmtTestWire.rfbVersion, AmtTestWire.securityTypes, AmtTestWire.securityOk,
            AmtTestWire.serverInit(8192, 8192))
        assertEquals(UiText.Resource(R.string.amt_error_screen_too_large), state.value.message)
        assertEquals(AmtSessionFailure(generation, device.nodeId, UiText.Resource(R.string.amt_error_screen_too_large)),
            session.failures.replayCache.single())
        assertTrue(socket.cancelled)
        assertEquals(0, session.retainedPixels)
    }

    @Test fun aRefusedSessionIsTerminalAndReportsTheAmbiguityHonestly() {
        val generation = session.connect(base, device)
        sockets.last().open()
        sockets.last().listener.onClosed(sockets.last(), 1000, "") // first attempt: nothing from Intel AMT
        assertEquals(2, sockets.size)
        assertTrue(sockets.last().request.url.queryParameter("tls1only") == "1")
        sockets.last().open()
        sockets.last().listener.onClosed(sockets.last(), 1000, "")
        assertEquals(2, sockets.size)
        val failure = session.failures.replayCache.single()
        assertEquals(generation, failure.generation)
        assertEquals(UiText.Resource(R.string.amt_error_no_route), failure.reason)
        assertEquals(ConnectionState.Failed, state.value.connectionState)
    }

    @Test fun aDroppedDesktopKeepsItsSlotForRetry() {
        val socket = streaming()
        socket.listener.onFailure(socket, java.io.IOException("reset"), null)
        assertEquals(ConnectionState.Failed, state.value.connectionState)
        assertEquals(UiText.Resource(R.string.amt_error_lost), state.value.message)
        assertTrue(session.failures.replayCache.isEmpty())
        assertTrue(session.active)
        assertNotNull(session.reconnect())
    }

    @Test fun networkLossClosesTheRelayAtOnce() {
        val socket = streaming()
        session.onNetworkLost()
        assertTrue(socket.closed)
        assertEquals(ConnectionState.Failed, state.value.connectionState)
        assertFalse(session.sendMouseMove(1, 1))
        // A late callback from the closed socket changes nothing.
        socket.receive(AmtTestWire.updateHeader(1), AmtTestWire.rect(0, 0, 1, 1, 0), pixel(0))
        assertEquals(ConnectionState.Failed, state.value.connectionState)
    }

    @Test fun closeDuringTheAutomaticRetryLeavesNoSocketBehind() {
        session.connect(base, device)
        sockets.last().open()
        // The retry starts on the reader thread; the user closes the session while its socket is created.
        beforeSocket = { beforeSocket = {}; session.disconnect() }
        sockets.last().listener.onClosed(sockets.last(), 1000, "")
        assertEquals(2, sockets.size)
        assertTrue(sockets.last().cancelled)
        assertEquals(RemoteDesktopState(), state.value)
        assertFalse(session.active)
    }

    @Test fun aLateCallbackAfterSwitchingTransportsDoesNotWriteTheSharedState() {
        val socket = streaming()
        session.disconnect()
        val agentState = RemoteDesktopState(transport = DesktopTransport.Agent, remoteWidth = 7)
        state.value = agentState
        socket.receive(AmtTestWire.updateHeader(1), AmtTestWire.rect(0, 0, 640, 480, -223))
        socket.listener.onFailure(socket, java.io.IOException("late"), null)
        assertEquals(agentState, state.value)
    }

    @Test fun revokingIntelAmtOrDesktopAccessEndsTheRunningSession() {
        for (revoked in listOf(MeshRights.REMOTE_CONTROL or MeshRights.NO_AMT, MeshRights.REMOTE_CONTROL or MeshRights.NO_DESKTOP)) {
            device = device.copy(rights = MeshRights.FULL)
            val socket = streaming()
            val generation = session.failures.replayCache.firstOrNull()?.generation
            device = device.copy(rights = revoked)
            // Input stops at once, even before the policy observer runs.
            assertFalse(session.sendMouseMove(3, 3))
            assertFalse(session.sendRemoteKey(0x41, true, false))
            session.refreshPolicy()
            assertTrue(socket.closed || socket.cancelled)
            assertEquals(ConnectionState.Failed, state.value.connectionState)
            assertEquals(UiText.Resource(R.string.amt_reason_denied), state.value.message)
            val failure = session.failures.replayCache.single()
            assertTrue(failure.generation != generation)
            assertEquals(UiText.Resource(R.string.amt_reason_denied), failure.reason)
            assertEquals(0, session.retainedPixels)
        }
    }

    @Test fun aChangedCertificateBeforeTheRelayOpensReachesTheTrustHandlerWithoutARetry() {
        val changed = ServerCertificateFailure(ServerCertificateFailureKind.Changed, "a".repeat(64), "CN=meshcentral.example.com",
            0L, 1L, "meshcentral.example.com:443", "b".repeat(64), previousSpkiSha256 = "c".repeat(64))
        session.connect(base, device)
        val socket = sockets.single()
        // OkHttp reports the TLS rejection wrapped, before onOpen.
        socket.listener.onFailure(socket, javax.net.ssl.SSLHandshakeException("handshake").apply { initCause(ServerCertificateException(changed)) }, null)
        assertEquals(1, sockets.size)
        assertEquals(listOf(changed), certificateFailures)
        assertEquals(ru.papajon.meshcentralmobile.mesh.MeshConnectionError.describeCertificate(changed), state.value.message)
        assertEquals(ConnectionState.Failed, state.value.connectionState)
    }

    @Test fun aConnectFailureBeforeTheRelayOpensIsReportedAsSuchAndNotRetried() {
        session.connect(base, device)
        sockets.single().listener.onFailure(sockets.single(), java.net.ConnectException("refused"), null)
        assertEquals(1, sockets.size)
        assertTrue(certificateFailures.isEmpty())
        assertEquals(UiText.Resource(R.string.runtime_error_unreachable), state.value.message)
    }

    /** Every failure the workspace would see; a replayed or repeated one is counted, unlike `replayCache`. */
    private val reported = java.util.concurrent.CopyOnWriteArrayList<AmtSessionFailure>()
    private val subscriber = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        .launch { session.failures.collect { reported += it } }

    /**
     * The session ended for good: relay closed, both frame buffers freed (the JVM surface has no bitmap,
     * so the freed pixels are the evidence), the shared state cleared, and exactly one failure that
     * releases the slot.
     */
    private fun assertEnded(socket: FakeSocket, generation: Long, reason: Int) {
        assertTrue(socket.closed || socket.cancelled)
        assertEquals(ConnectionState.Failed, state.value.connectionState)
        assertFalse(state.value.handshakeComplete)
        assertNull(state.value.framebuffer)
        assertEquals(UiText.Resource(reason), state.value.message)
        assertEquals(0, session.retainedPixels)
        assertEquals(listOf(AmtSessionFailure(generation, device.nodeId, UiText.Resource(reason))), reported.toList())
        assertFalse(session.sendMouseMove(2, 2))
        assertFalse(session.sendRemoteKey(0x41, true, false))
        // A late frame on the closed relay draws nothing.
        val version = state.value.frameVersion
        socket.receive(AmtTestWire.updateHeader(1), AmtTestWire.rect(0, 0, 64, 32, -223))
        assertEquals(version, state.value.frameVersion)
        assertEquals(0, session.retainedPixels)
    }

    @Test fun aRemovalEndsAnOpenStreamAtOnceAndForGood() {
        val socket = streaming(width = 640, height = 480)
        assertEquals(640 * 480 * 2, session.retainedPixels)
        session.onAccessLost(AmtAccessLoss.Removed(device.nodeId))
        assertEnded(socket, 1L, R.string.device_missing)
        // The list still showing the device, a repeated signal and Retry change nothing.
        session.refreshPolicy()
        session.onAccessLost(AmtAccessLoss.Removed(device.nodeId))
        assertNull(session.reconnect())
        assertEquals(1, sockets.size)
        assertEquals(1, reported.size)
        // Only a new open does.
        session.connect(base, device)
        assertEquals(2, sockets.size)
    }

    @Test fun aSignInRefusalEndsTheSession() {
        val socket = streaming()
        session.onAccessLost(AmtAccessLoss.SignInRefused)
        assertEnded(socket, 1L, R.string.relay_sign_in_required)
    }

    @Test fun aSignalForAnotherDeviceLeavesTheSessionAlone() {
        val socket = streaming()
        session.onAccessLost(AmtAccessLoss.Removed("node//other"))
        assertFalse(socket.closed || socket.cancelled)
        assertTrue(reported.isEmpty())
        session.onAccessLost(AmtAccessLoss.Removed(device.nodeId))
        assertEnded(socket, 1L, R.string.device_missing)
    }

    @Test fun aLossDuringTheRelayOpeningEndsItBeforeAnyFrame() {
        session.connect(base, device)
        val socket = sockets.single()
        socket.open()
        session.onAccessLost(AmtAccessLoss.Removed(device.nodeId))
        assertTrue(socket.closed || socket.cancelled)
        assertEquals(UiText.Resource(R.string.device_missing), state.value.message)
        assertEquals(1, reported.size)
        // The rest of the handshake arriving late opens nothing.
        socket.receive(AmtTestWire.startReply)
        assertEquals(ConnectionState.Failed, state.value.connectionState)
    }

    @Test fun aDroppedDesktopWaitingForRetryIsReleasedByALoss() {
        val socket = streaming()
        socket.listener.onFailure(socket, java.io.IOException("reset"), null)
        assertTrue(reported.isEmpty())
        session.onAccessLost(AmtAccessLoss.Removed(device.nodeId))
        assertEquals(listOf(UiText.Resource(R.string.device_missing)), reported.map { it.reason })
        assertNull(session.reconnect())
        assertEquals(1, sockets.size)
    }

    @Test fun aLossBetweenPublishingAnOpenAndCreatingItsSocketCreatesNoSocket() {
        val first = streaming()
        // The new open closes the previous relay outside the lock, after publishing itself: deliver the loss there.
        first.onClose = { first.onClose = {}; session.onAccessLost(AmtAccessLoss.Removed(device.nodeId)) }
        val generation = session.connect(base, device)
        assertEquals(1, sockets.size)
        assertEquals(ConnectionState.Failed, state.value.connectionState)
        assertEquals(listOf(AmtSessionFailure(generation, device.nodeId, UiText.Resource(R.string.device_missing))), reported.toList())
        assertNull(session.reconnect())
        assertEquals(1, sockets.size)
    }

    @Test fun aLossBeforeOrDuringRetryCreatesNoSocket() {
        val socket = streaming()
        session.onNetworkLost()
        // During: Retry has read the session and looks the device up when the loss arrives.
        onLookup = { onLookup = {}; session.onAccessLost(AmtAccessLoss.Removed(device.nodeId)) }
        assertNull(session.reconnect())
        assertEquals(1, sockets.size)
        assertEquals(listOf(UiText.Resource(R.string.device_missing)), reported.map { it.reason })
        assertEquals(UiText.Resource(R.string.device_missing), state.value.message)
        // Before: a later Retry stays refused.
        assertNull(session.reconnect())
        assertEquals(1, sockets.size)
        assertEquals(1, reported.size)
        assertTrue(socket.closed || socket.cancelled)
    }

    @Test fun deletingTheDevicesGroupEndsAnOpenStreamAtOnceAndForGood() {
        val socket = streaming(width = 640, height = 480)
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//group"))
        assertEnded(socket, 1L, R.string.device_missing)
        // The list still showing the device, a duplicate event and Retry change nothing.
        session.refreshPolicy()
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//group"))
        assertNull(session.reconnect())
        assertEquals(1, sockets.size)
        assertEquals(1, reported.size)
    }

    @Test fun deletingTheGroupWhileTheRelayOpensAndTheListLoadsEndsIt() {
        session.connect(base, device)
        val socket = sockets.single()
        socket.open()
        listed = false
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//group"))
        assertTrue(socket.closed || socket.cancelled)
        assertEquals(listOf(UiText.Resource(R.string.device_missing)), reported.map { it.reason })
        socket.receive(AmtTestWire.startReply)
        assertEquals(ConnectionState.Failed, state.value.connectionState)
        assertNull(session.reconnect())
        assertEquals(1, sockets.size)
    }

    @Test fun deletingAnotherGroupOrAGroupWithoutIdLeavesTheSessionAlone() {
        val socket = streaming()
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//other"))
        session.onAccessLost(AmtAccessLoss.GroupDeleted(""))
        assertFalse(socket.closed || socket.cancelled)
        assertTrue(reported.isEmpty())
        assertTrue(session.sendMouseMove(3, 3))
    }

    @Test fun theFormerGroupOfAMovedDeviceIsNotItsGroup() {
        val socket = streaming()
        // Moved while the list does not show it: only the move event knows the new group.
        listed = false
        session.onDeviceMoved("node//other", "mesh//elsewhere")
        session.onDeviceMoved(device.nodeId, "mesh//new")
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//group"))
        assertFalse(socket.closed || socket.cancelled)
        assertTrue(reported.isEmpty())
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//new"))
        assertEnded(socket, 1L, R.string.device_missing)
    }

    @Test fun aListConfirmingAnotherGroupDoesNotRestoreTheFormerGroupWhenUnavailable() {
        val socket = streaming()
        device = device.copy(meshId = "mesh//listed")
        session.refreshPolicy()
        assertEquals(ConnectionState.Connected, state.value.connectionState)
        listed = false
        session.refreshPolicy()
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//group"))
        assertFalse(socket.closed || socket.cancelled)
        assertTrue(reported.isEmpty())
        assertEquals(ConnectionState.Connected, state.value.connectionState)

        // The ordinary session controls still work when the current list returns.
        listed = true
        session.refreshPolicy()
        assertTrue(session.sendMouseMove(3, 3))
        session.disconnect()
        assertTrue(socket.closed || socket.cancelled)
        assertTrue(reported.isEmpty())
    }

    @Test fun listConfirmationSurvivesAMissedPolicyRefresh() {
        val socket = streaming()
        device = device.copy(meshId = "mesh//listed")
        session.onDeviceListUpdated(listOf(device))
        listed = false // the policy observer has not seen the intermediate current list
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//group"))
        assertFalse(socket.closed || socket.cancelled)
        assertTrue(reported.isEmpty())
        assertEquals(ConnectionState.Connected, state.value.connectionState)
    }

    @Test fun anAmbiguousGroupLeavesTheSessionToTheList() {
        val socket = streaming()
        // The current list places the device in another group than the session knows: neither deletion closes.
        device = device.copy(meshId = "mesh//listed")
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//group"))
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//listed"))
        // A move to a group the server did not name leaves no group to match.
        device = device.copy(meshId = "mesh//group")
        session.onDeviceMoved(device.nodeId, null)
        session.onAccessLost(AmtAccessLoss.GroupDeleted("mesh//group"))
        assertFalse(socket.closed || socket.cancelled)
        assertTrue(reported.isEmpty())
        // The explicit signals of #82 still apply.
        session.onAccessLost(AmtAccessLoss.Removed(device.nodeId))
        assertEnded(socket, 1L, R.string.device_missing)
    }
}
