package ru.papajon.meshcentralmobile.mesh.session

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.files.AgentFilesProtocol.CHUNK_SIZE

class LiveUploadGateTest {
    private class Relay(override val protocol: RelayProtocol) : RelayConnection {
        override val state = MutableStateFlow(RelayStatus(RelayPhase.Connected))
        val frames = Channel<RelayFrame>(Channel.UNLIMITED)
        override val incoming = frames.receiveAsFlow()
        override fun connect() = Unit
        override fun sendText(value: String) = true
        override fun sendBinary(value: ByteArray) = true
        override fun close() { state.value = RelayStatus(RelayPhase.Closed) }
    }

    @Test fun agentPassesFirstAckAndHoldsSecondWhileSftpHoldsFirst() = runBlocking {
        withTimeout(5_000) {
            for (protocol in listOf(RelayProtocol.AgentFiles, RelayProtocol.SshFiles)) {
                val relay = Relay(protocol)
                val gate = LiveUploadGate(relay)
                val pause = LiveUploadGate.Pause("copy", protocol)
                gate.pause = pause
                val delivered = Channel<RelayFrame>(Channel.UNLIMITED)
                val reader = launch { gate.incoming.collect { delivered.send(it) } }
                gate.sendText("""{"action":"upload","name":"copy","reqid":7}""")
                val ack = RelayFrame.Text("""{"action":"uploadack","reqid":7}""")
                val block = ByteArray(CHUNK_SIZE + 1)
                if (protocol == RelayProtocol.AgentFiles) {
                    gate.sendBinary(block)
                    relay.frames.send(ack)
                    assertEquals(ack, delivered.receive())
                    assertFalse(pause.acknowledged.isCompleted)
                }
                gate.sendBinary(block)
                relay.frames.send(ack)
                pause.acknowledged.await()
                assertEquals(if (protocol == RelayProtocol.AgentFiles) 32760 else 16380, pause.sent)
                assertTrue(delivered.tryReceive().isFailure)
                gate.sendText("""{"action":"uploadcancel","reqid":7}""")
                assertEquals(ack, delivered.receive())
                reader.cancel()
            }
        }
        Unit
    }

    @Test fun stalePauseOrControllerCloseCannotCountAsExplicitDisconnect() {
        val gate = LiveUploadGate(Relay(RelayProtocol.AgentFiles))
        val pause = LiveUploadGate.Pause("copy", gate.protocol)
        pause.sentAt = android.os.SystemClock.elapsedRealtime() - 30_000
        assertTrue(runCatching { gate.interrupt(pause) }.isFailure)
        pause.sentAt = android.os.SystemClock.elapsedRealtime()
        gate.close()
        assertTrue(runCatching { gate.interrupt(pause) }.isFailure)
        assertFalse(gate.closedByTest)
    }
}
