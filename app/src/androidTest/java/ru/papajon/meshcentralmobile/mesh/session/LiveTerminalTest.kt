package ru.papajon.meshcentralmobile.mesh.session

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTerminalTest {
    private class FakeRelay(val reply: String?) : RelayConnection {
        override val protocol = RelayProtocol.AgentTerminal
        override val state = MutableStateFlow(RelayStatus())
        val frames = Channel<RelayFrame>(Channel.UNLIMITED)
        override val incoming = frames.receiveAsFlow()
        override fun connect() {
            state.value = RelayStatus(RelayPhase.Connected)
            frames.trySend(RelayFrame.Text("control"))
        }
        override fun sendText(value: String) = false
        override fun sendBinary(value: ByteArray): Boolean {
            val command = value.decodeToString()
            frames.trySend(RelayFrame.Binary(value)) // echo is not evidence
            val id = Regex("'([0-9a-f]{32})'").find(command)!!.groupValues[1]
            if (reply != null) {
                frames.trySend(RelayFrame.Binary(reply.toByteArray()))
                frames.trySend(RelayFrame.Binary("$id\r\n".toByteArray()))
            }
            return true
        }
        override fun close() { frames.close() }
    }

    @Test fun controlDoesNotCountAsShellOutput() = runBlocking {
        val terminal = LiveTerminal(FakeRelay(null), this)
        try {
            val failure = runCatching { withTimeout(250) { terminal.prepare("", "") } }.exceptionOrNull()
            assertTrue(failure is TimeoutCancellationException)
            assertEquals("output", terminal.phase)
        } finally { terminal.close() }
    }

    @Test fun distinguishFailedCommandAndLostMarkerFromSplitSuccess() = runBlocking {
        for (reply in listOf("MC_FAILED_", null, "MC_DISK partial ok 28672 match\r\nMC_ANDROID_")) {
            val relay = FakeRelay(reply)
            val terminal = LiveTerminal(relay, this)
            try {
                relay.frames.trySend(RelayFrame.Binary("prompt ".toByteArray()))
                terminal.prepare("", "")
                val result = runCatching { terminal.run("pass", 500) }
                when (reply) {
                    null -> assertTrue(result.exceptionOrNull() is TimeoutCancellationException)
                    "MC_FAILED_" -> assertTrue(result.exceptionOrNull() is LiveTerminal.CommandFailed)
                    else -> assertEquals("partial ok 28672 match", result.getOrThrow())
                }
            } finally { terminal.close() }
        }
    }
}
