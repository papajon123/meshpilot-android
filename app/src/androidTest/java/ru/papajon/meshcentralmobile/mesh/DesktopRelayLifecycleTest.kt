package ru.papajon.meshcentralmobile.mesh

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.model.ConnectionState

/** Script the reader callbacks (including retired sockets) independently of the relay timers. */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopRelayLifecycleTest {
    private class Socket(private val request: Request, val listener: WebSocketListener) : WebSocket {
        override fun request() = request
        override fun queueSize() = 0L
        override fun send(text: String) = true
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit

        fun open() = listener.onOpen(this, Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(101).message("Switching Protocols").build())
        fun text(value: String) = listener.onMessage(this, value)
        fun console(id: Int, msg: String = "null") =
            text("""{"ctrlChannel":"102938","type":"console","msgid":$id,"msg":$msg}""")
        fun frame() {
            listener.onMessage(this, desktopTestSize)
            listener.onMessage(this, desktopTestTile)
        }
        fun end() = listener.onClosing(this, 1005, "")
        fun fail() = listener.onFailure(this, IOException("Synthetic drop"), null)
    }

    private class Fixture(scope: TestScope, consent: Boolean = true, agentId: Int = 3) : WebSocket.Factory {
        val sockets = mutableListOf<Socket>()
        val state = MutableStateFlow(RemoteDesktopState())
        val relay = MeshDesktopRelay(this, scope.backgroundScope, consentTimeoutMillis = 12_000,
            _desktopState = state) { true }

        override fun newWebSocket(request: Request, listener: WebSocketListener) =
            Socket(request, listener).also { sockets += it }

        init {
            relay.connect("https://server.example.com/".toHttpUrl(),
                MeshDevice("node//fixture", "mesh//fixture", "Fixture", conn = 1, agentId = agentId), consent)
        }

        fun pair() = sockets.last().apply { open(); text("c") }
    }

    @Test fun phoneNoticesSurviveFramesWithoutChangingInputOrConsent() = runTest {
        val f = Fixture(this, agentId = 14)
        val socket = f.pair()
        socket.console(1)
        socket.console(0, "\"Waiting for remote touch\"")
        assertEquals(UiText.Resource(R.string.consent_waiting), f.state.value.message)
        assertFalse(f.state.value.inputEnabled)
        socket.console(0)
        assertNull(f.state.value.phoneAgentNotice)
        socket.frame()
        for (text in listOf("Waiting for remote touch", "Remote touch allowed", "View only: declined",
            "View only: permission withdrawn", "Screen sharing paused", "<b>plain text</b>")) {
            socket.console(0, "\"$text\"")
            socket.frame()
            assertEquals(text, f.state.value.phoneAgentNotice)
            assertFalse(f.state.value.inputEnabled)
            assertTrue(f.state.value.hasFrame)
            assertEquals(ConnectionState.Connected, f.state.value.connectionState)
        }
        socket.console(0)
        assertNull(f.state.value.phoneAgentNotice)
        for (msg in listOf("\"\"", "\"   \"", "false", "42", "{}", "[]")) {
            socket.console(0, msg)
            assertNull(f.state.value.phoneAgentNotice)
        }
        socket.console(1)
        socket.console(2)
        assertEquals(UiText.Resource(R.string.consent_denied), f.state.value.message)
        assertFalse(f.relay.hasActiveSession())
    }

    @Test fun phoneNoticeDeadlineInSecondsBelongsOnlyToTheLatestNotice() = runTest {
        val f = Fixture(this, agentId = 14)
        val socket = f.pair()
        socket.frame()
        fun timedNotice() = socket.text(
            """{"ctrlChannel":"102938","type":"console","msgid":0,"msg":"View only","timeout":2}""")
        timedNotice()
        advanceTimeBy(1_000)
        timedNotice()
        advanceTimeBy(1_999)
        assertEquals("View only", f.state.value.phoneAgentNotice)
        advanceTimeBy(2)
        assertNull(f.state.value.phoneAgentNotice)
        timedNotice()
        socket.console(0, "\"Paused\"")
        advanceTimeBy(10_000)
        assertEquals("Paused", f.state.value.phoneAgentNotice)
        socket.console(0, "\"\"")
        assertNull(f.state.value.phoneAgentNotice)
        f.relay.disconnect()
    }

    @Test fun retiredPhoneNoticesCannotFollowReconnectDisconnectOrDeviceChange() = runTest {
        val f = Fixture(this, agentId = 14)
        val old = f.pair()
        old.frame()
        old.console(0, "\"First\"")
        assertEquals("First", f.state.value.phoneAgentNotice)
        f.relay.reconnect()
        assertNull(f.state.value.phoneAgentNotice)
        val current = f.pair()
        current.frame()
        current.console(0, "\"Second\"")
        old.console(0, "\"Late\"")
        old.console(0)
        assertEquals("Second", f.state.value.phoneAgentNotice)
        current.end()
        assertNull(f.state.value.phoneAgentNotice)
        f.relay.connect("https://server.example.com/".toHttpUrl(),
            MeshDevice("node//other", "mesh//fixture", "Other", conn = 1, agentId = 14))
        val other = f.pair()
        other.frame()
        current.console(0, "\"Late\"")
        assertNull(f.state.value.phoneAgentNotice)
        other.console(0, "\"Other\"")
        f.relay.disconnect(resetState = false)
        other.console(0, "\"Late\"")
        assertNull(f.state.value.phoneAgentNotice)
    }

    @Test fun computerIgnoresPhoneNotices() = runTest {
        val f = Fixture(this)
        val socket = f.pair()
        socket.frame()
        socket.console(0, "\"View only\"")
        assertNull(f.state.value.phoneAgentNotice)
        assertTrue(f.state.value.hasFrame)
        f.relay.disconnect()
    }

    @Test fun acceptanceBeforeAnyFrameCancelsTheDeadline() = runTest {
        for (msg in listOf("null", "\"\"")) {
            val f = Fixture(this)
            val socket = f.pair()
            socket.console(1)
            advanceTimeBy(11_000)
            socket.console(0, msg)
            advanceTimeBy(2_000)
            assertTrue(f.relay.hasActiveSession())
            assertFalse(f.state.value.inputEnabled)
            socket.frame()
            assertTrue(f.state.value.hasFrame)
            f.relay.disconnect()
        }
    }

    @Test fun deadlineWinsOverLateAcceptanceFrameAndClose() = runTest {
        val f = Fixture(this)
        val socket = f.pair()
        socket.console(1)
        socket.console(0, "\"diagnostic\"")
        advanceTimeBy(12_001)
        socket.console(0)
        socket.frame()
        socket.end()
        assertTrue(f.state.value.endedBeforeFirstFrame)
        assertEquals(UiText.Resource(R.string.consent_timeout), f.state.value.message)
        assertFalse(f.state.value.hasFrame)
    }

    @Test fun emptyCopiesInvalidTilesAndLatePixelsCannotStartASession() = runTest {
        val f = Fixture(this)
        val old = f.pair()
        f.relay.reconnect()
        val socket = f.pair()
        socket.listener.onMessage(socket, desktopTestSize)
        old.frame()
        socket.listener.onMessage(socket, ByteString.of(0, 4, 0, 16, 0, 0, 0, 0, 0, 1, 0, 1, 0, 1, 0, 1))
        socket.listener.onMessage(socket, ByteString.of(0, 3, 0, 9, 0, 0, 0, 0, 1))
        assertFalse(f.state.value.hasFrame)
        assertEquals(0L, f.state.value.frameVersion)
        socket.end()
        socket.frame()
        advanceTimeBy(13_000)
        assertTrue(f.state.value.endedBeforeFirstFrame)
        assertEquals(2, f.sockets.size)
    }

    @Test fun firstTerminalEventWinsBeforeTheFirstPicture() = runTest {
        for (event in listOf<Socket.() -> Unit>(
            { end() }, { fail() }, { console(2) }, { text("""{"ctrlChannel":"102938","type":"close"}""") },
        )) {
            val f = Fixture(this)
            val socket = f.pair()
            socket.event()
            val terminal = f.state.value
            assertTrue(terminal.endedBeforeFirstFrame)
            assertNotNull(terminal.message)
            socket.console(2)
            socket.listener.onClosed(socket, 1000, "late close")
            socket.fail()
            advanceTimeBy(13_000)
            assertSame(terminal, f.state.value)
            assertEquals(1, f.sockets.size)
        }
    }

    @Test fun recoveryWaitsForConsentOnEitherSideOfTheForegroundWatchdog() = runTest {
        for (promptFirst in listOf(false, true)) {
            val f = Fixture(this, consent = promptFirst)
            f.pair().frame()
            f.relay.onAppBackground()
            f.relay.onNetworkLost()
            assertEquals(DesktopResumeAction.WaitForControl, f.relay.resumeAfterBackground(false))
            f.relay.onNetworkAvailable()
            f.relay.onControlAvailable()
            if (promptFirst) f.pair().console(1)
            assertEquals(DesktopResumeAction.WaitForRelay, f.relay.resumeAfterBackground(true))
            if (!promptFirst) f.pair().console(1)
            advanceTimeBy(7_000)
            assertEquals(2, f.sockets.size)
            assertEquals(UiText.Resource(R.string.consent_waiting), f.state.value.message)
            val recovered = f.sockets.last()
            recovered.console(0)
            recovered.frame()
            advanceTimeBy(7_000)
            assertTrue(f.state.value.hasFrame)
            assertEquals(2, f.sockets.size)
            f.relay.disconnect()
        }
    }

    @Test fun aWorkingSessionSurvivesLockAndSubsequentUnpairedDrops() = runTest {
        val f = Fixture(this)
        val old = f.pair()
        old.frame()
        f.relay.setAppLocked(true)
        assertFalse(f.state.value.hasFrame)
        old.end()
        assertEquals(ConnectionState.Reconnecting, f.state.value.connectionState)
        advanceTimeBy(2_000)
        assertEquals(1, f.sockets.size)
        f.relay.setAppLocked(false)
        f.pair().end()
        assertFalse(f.state.value.endedBeforeFirstFrame)
        advanceTimeBy(2_001)
        assertEquals(3, f.sockets.size)
        f.relay.setInputSuppressed(true)
        f.pair().frame()
        assertTrue(f.state.value.hasFrame)
        assertFalse(f.relay.sendRemoteKey(65, true))
    }

    @Test fun retiredSocketCannotMarkTheReplacementOrIntelAmt() = runTest {
        val f = Fixture(this)
        val old = f.pair()
        f.relay.reconnect()
        val replacement = f.pair()
        for (socket in listOf(old, replacement)) {
            if (socket === replacement) {
                f.relay.disconnect()
                f.state.value = RemoteDesktopState(transport = DesktopTransport.IntelAmt)
            }
            val current = f.state.value
            socket.open()
            socket.text("c")
            socket.console(2)
            socket.frame()
            socket.end()
            socket.fail()
            assertSame(current, f.state.value)
        }
        advanceTimeBy(13_000)
        assertEquals(RemoteDesktopState(transport = DesktopTransport.IntelAmt), f.state.value)
    }
}
