package ru.papajon.meshcentralmobile.mesh.amt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.amt.AmtRedirectionHandshake.Phase
import ru.papajon.meshcentralmobile.mesh.amt.AmtRedirectionHandshake.Step
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.bytes
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.le32
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.lp

/** Byte layouts from MeshCentral 1.3.2 `amt-redir-ws-0.1.0.js` and `interceptor.js`. */
class AmtRedirectionHandshakeTest {
    private fun sent(steps: List<Step>) = steps.filterIsInstance<Step.Send>().map { it.bytes }

    @Test fun startsKvmRedirection() {
        assertArrayEquals(bytes(0x10, 0x01, 0, 0, 'K'.code, 'V'.code, 'M'.code, 'R'.code), AmtRedirectionHandshake().start())
    }

    @Test fun fullHandshakeSendsExactlyWhatTheWebPanelSends() {
        val handshake = AmtRedirectionHandshake(AmtTestWire.fixedRandom())

        val query = sent(handshake.receive(AmtTestWire.startReply)).single()
        assertArrayEquals(bytes(0x13, 0, 0, 0, 0, 0, 0, 0, 0), query)
        assertEquals(Phase.AwaitAuthQuery, handshake.phase)

        // Initial digest for the placeholder account "*": the server's interceptor swaps in its own.
        val initial = sent(handshake.receive(AmtTestWire.authQueryReply)).single()
        val uri = "/RedirectionService"
        assertArrayEquals(bytes(0x13, 0, 0, 0, 4) + le32(1 + uri.length + 8) + lp("*") + bytes(0, 0) + lp(uri) + bytes(0, 0, 0, 0), initial)

        val response = sent(handshake.receive(AmtTestWire.digestChallenge())).single()
        val cnonce = "a".repeat(32)
        // md5(md5("*:realm:*"):nonce:00000002:cnonce:auth:md5("POST:/RedirectionService")), computed with Python hashlib.
        val digest = "0e7f044adc42ccde4bdae71efb921877"
        val fields = listOf("*", AmtTestWire.REALM, AmtTestWire.NONCE, uri, cnonce, "00000002", digest)
        val body = fields.fold(ByteArray(0)) { acc, field -> acc + lp(field) } + lp("auth")
        val length = fields.sumOf { it.length } + 7 + "auth".length + 1
        assertArrayEquals(bytes(0x13, 0, 0, 0, 4) + le32(length) + body, response)
        assertEquals(Phase.AwaitAuthResult, handshake.phase)

        val start = sent(handshake.receive(AmtTestWire.authSuccess)).single()
        assertArrayEquals(bytes(0x40, 0, 0, 0, 0, 0, 0, 0), start)
        assertEquals(Phase.AwaitKvmStart, handshake.phase)

        val rfb = "RFB 003.008\n".toByteArray()
        val streaming = handshake.receive(AmtTestWire.kvmStartReply + rfb).single() as Step.Streaming
        assertArrayEquals(rfb, streaming.rfb)
        assertEquals(Phase.Streaming, handshake.phase)
    }

    @Test fun legacyDigestWithoutQopMatchesUpstreamFormula() {
        val handshake = AmtRedirectionHandshake(AmtTestWire.fixedRandom())
        handshake.receive(AmtTestWire.startReply)
        handshake.receive(AmtTestWire.authQueryReply)
        val data = lp("R") + lp("N")
        val response = sent(handshake.receive(bytes(0x14, 1, 0, 0, 3) + le32(data.size) + data)).single()
        assertEquals(3, response[4].toInt())
        val text = String(response, Charsets.ISO_8859_1)
        assertTrue(text.contains("3fdef1e81cfbc91a5e0f2685de104001")) // md5(md5("*:R:*"):N:md5("POST:uri"))
    }

    @Test fun recordingMarkerFragmentationAndKeepAliveAreHandled() {
        val handshake = AmtRedirectionHandshake(AmtTestWire.fixedRandom())
        val wire = bytes(0xF0) + AmtTestWire.startReply + AmtTestWire.authQueryReply + AmtTestWire.digestChallenge() +
            bytes(0x2B, 0, 0, 0, 1, 0, 0, 0) + AmtTestWire.authSuccess + AmtTestWire.kvmStartReply
        val steps = wire.flatMap { handshake.receive(byteArrayOf(it)) }
        assertEquals(1, steps.count { it == Step.Recording })
        assertEquals(4, steps.count { it is Step.Send })
        assertTrue(steps.last() is Step.Streaming)
    }

    @Test fun refusedRedirectionIsReported() = expect(AmtFailure.Refused) {
        AmtRedirectionHandshake().receive(bytes(0x11, 2, 0, 0))
    }

    @Test fun noDigestOfferedIsReported() = expect(AmtFailure.DigestUnsupported) {
        val handshake = AmtRedirectionHandshake()
        handshake.receive(AmtTestWire.startReply)
        handshake.receive(bytes(0x14, 0, 0, 0, 0) + le32(1) + bytes(1))
    }

    @Test fun secondChallengeMeansTheStoredAccountWasRejected() = expect(AmtFailure.AuthenticationRejected) {
        val handshake = AmtRedirectionHandshake()
        handshake.receive(AmtTestWire.startReply)
        handshake.receive(AmtTestWire.authQueryReply)
        handshake.receive(AmtTestWire.digestChallenge())
        handshake.receive(AmtTestWire.digestChallenge(nonce = "other"))
    }

    @Test fun unknownCommandBeforeKvmStartIsAKvmRefusal() = expect(AmtFailure.KvmRefused) {
        val handshake = AmtRedirectionHandshake()
        handshake.receive(AmtTestWire.startReply)
        handshake.receive(AmtTestWire.authQueryReply)
        handshake.receive(AmtTestWire.authSuccess)
        handshake.receive(bytes(0x55))
    }

    @Test fun truncatedChallengeIsAProtocolError() = expect(AmtFailure.Protocol) {
        val handshake = AmtRedirectionHandshake()
        handshake.receive(AmtTestWire.startReply)
        handshake.receive(AmtTestWire.authQueryReply)
        handshake.receive(bytes(0x14, 1, 0, 0, 4) + le32(2) + bytes(9, 'x'.code))
    }

    private fun expect(failure: AmtFailure, block: () -> Unit) {
        try {
            block()
            fail("Expected $failure")
        } catch (error: AmtProtocolException) {
            assertEquals(failure, error.failure)
        }
    }
}
