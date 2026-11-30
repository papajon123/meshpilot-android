// SPDX-License-Identifier: Apache-2.0
// MeshCentral protocol adaptation (Ylian Saint-Hilaire and contributors).
// Modified for Kotlin/Android; see NOTICE and docs/PROTOCOL.md.
package ru.papajon.meshcentralmobile.mesh.amt

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom

/** Why an Intel AMT session ended before or during the remote desktop. */
enum class AmtFailure {
    /** Intel AMT answered StartRedirectionSession with a non-success status (busy, unsupported). */
    Refused,
    /** Intel AMT does not offer HTTP digest authentication for redirection. */
    DigestUnsupported,
    /** Intel AMT rejected the account the server holds for this device. */
    AuthenticationRejected,
    /** Intel AMT did not start KVM after authentication, or closed RFB security negotiation. */
    KvmRefused,
    /** Unexpected or malformed data on the wire. */
    Protocol,
    /** The remote screen exceeds the app's frame buffer budget ([AmtFrame.MAX_PIXELS]). */
    ScreenTooLarge,
}

class AmtProtocolException(val failure: AmtFailure, message: String) : Exception(message)

/**
 * Intel AMT redirection handshake for KVM, relayed by MeshCentral `webrelay.ashx?p=2`.
 *
 * Byte layouts are copied from MeshCentral 1.3.2 `public/scripts/amt-redir-ws-0.1.0.js`
 * (`xxOnSocketConnected`, `xxOnMessage`). The server's redirection interceptor
 * (`interceptor.js`, `CreateRedirInterceptor`) replaces the digest username and response with the
 * Intel AMT account stored on the server, so this client only ever sends the placeholder
 * account `*` and never holds an Intel AMT password.
 *
 * Feed every inbound WebSocket payload to [receive]; send each returned [Step.Send] in order.
 * After [Step.Streaming] every later byte is RFB and must go to the RFB decoder unchanged.
 */
class AmtRedirectionHandshake(
    private val random: SecureRandom = SecureRandom(),
    private val user: String = SERVER_ACCOUNT,
    private val password: String = SERVER_ACCOUNT,
) {
    sealed interface Step {
        class Send(val bytes: ByteArray) : Step
        /** `0xF0`: the server records this session. */
        data object Recording : Step
        /** Authenticated; KVM has started. [rfb] holds RFB bytes that arrived in the same frame. */
        class Streaming(val rfb: ByteArray) : Step
    }

    enum class Phase { AwaitStartReply, AwaitAuthQuery, AwaitChallenge, AwaitAuthResult, AwaitKvmStart, Streaming }

    var phase: Phase = Phase.AwaitStartReply
        private set
    private var buffer = ByteArray(0)
    private var challengesAnswered = 0

    /** `StartRedirectionSession` for KVM: `10 01 00 00 'KVMR'`. */
    fun start(): ByteArray = START_KVM.copyOf()

    /** Consumes inbound bytes; throws [AmtProtocolException] when the session cannot continue. */
    fun receive(bytes: ByteArray): List<Step> {
        check(phase != Phase.Streaming) { "Handshake already finished" }
        buffer += bytes
        if (buffer.size > MAX_HANDSHAKE_BUFFER) fail(AmtFailure.Protocol, "Oversized handshake")
        val steps = mutableListOf<Step>()
        while (buffer.isNotEmpty() && phase != Phase.Streaming) {
            val consumed = step(steps)
            if (consumed == 0) break
            buffer = buffer.copyOfRange(consumed, buffer.size)
        }
        if (phase == Phase.Streaming) {
            val rest = buffer
            buffer = ByteArray(0)
            steps += Step.Streaming(rest)
        }
        return steps
    }

    /** Returns the number of bytes consumed from [buffer], or 0 when more data is needed. */
    private fun step(steps: MutableList<Step>): Int {
        val b = buffer
        return when (b[0].u8) {
            RECORDING -> { steps += Step.Recording; 1 }
            START_REPLY -> {
                if (phase != Phase.AwaitStartReply) fail(AmtFailure.Protocol, "Unexpected start reply")
                if (b.size < 4) return 0
                if (b[1].u8 != STATUS_SUCCESS) fail(AmtFailure.Refused, "Redirection refused (${b[1].u8})")
                if (b.size < 13) return 0
                val size = 13 + b[12].u8
                if (b.size < size) return 0
                steps += Step.Send(AUTH_QUERY.copyOf())
                phase = Phase.AwaitAuthQuery
                size
            }
            AUTH_REPLY -> {
                if (b.size < 9) return 0
                val length = le32(b, 5)
                if (length < 0 || length > MAX_HANDSHAKE_BUFFER) fail(AmtFailure.Protocol, "Invalid authentication length")
                if (b.size < 9 + length) return 0
                handleAuthReply(b[1].u8, b[4].u8, b.copyOfRange(9, 9 + length), steps)
                9 + length
            }
            KVM_START_REPLY -> {
                if (phase != Phase.AwaitKvmStart) fail(AmtFailure.Protocol, "Unexpected KVM start")
                if (b.size < 8) return 0
                phase = Phase.Streaming
                8
            }
            KEEP_ALIVE -> if (b.size < 8) 0 else 8
            else -> fail(if (phase == Phase.AwaitKvmStart) AmtFailure.KvmRefused else AmtFailure.Protocol,
                "Unknown Intel AMT command ${b[0].u8}")
        }
    }

    private fun handleAuthReply(status: Int, type: Int, data: ByteArray, steps: MutableList<Step>) {
        when {
            type == AUTH_QUERY_TYPE && phase == Phase.AwaitAuthQuery -> {
                // Upstream supports only "good" digest (4) and treats anything else as fatal.
                if (data.none { it.u8 == AUTH_DIGEST }) fail(AmtFailure.DigestUnsupported, "Digest authentication not offered")
                steps += Step.Send(initialDigest())
                phase = Phase.AwaitChallenge
            }
            (type == AUTH_DIGEST || type == AUTH_BAD_DIGEST) && status == AUTH_STATUS_FAILURE -> {
                // The first failure carries the challenge; another one means the account was rejected.
                if (phase != Phase.AwaitChallenge || challengesAnswered > 0) {
                    fail(AmtFailure.AuthenticationRejected, "Intel AMT rejected the stored account")
                }
                steps += Step.Send(digestResponse(type, data))
                challengesAnswered++
                phase = Phase.AwaitAuthResult
            }
            status == AUTH_STATUS_SUCCESS && type != AUTH_QUERY_TYPE -> {
                if (phase != Phase.AwaitAuthResult && phase != Phase.AwaitChallenge) fail(AmtFailure.Protocol, "Unexpected authentication success")
                steps += Step.Send(KVM_START.copyOf())
                phase = Phase.AwaitKvmStart
            }
            else -> fail(AmtFailure.AuthenticationRejected, "Authentication failed ($status/$type)")
        }
    }

    /** `13 00 00 00 04 len:u32le [user] 00 00 [uri] 00 00 00 00` — asks for the digest challenge. */
    private fun initialDigest(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(AUTHENTICATE, 0, 0, 0, AUTH_DIGEST.toByte()))
        out.write(le32(user.length + AUTH_URI.length + 8))
        out.lengthPrefixed(user)
        out.write(byteArrayOf(0, 0))
        out.lengthPrefixed(AUTH_URI)
        out.write(byteArrayOf(0, 0, 0, 0))
        return out.toByteArray()
    }

    private fun digestResponse(type: Int, data: ByteArray): ByteArray {
        var pointer = 0
        fun field(): String {
            if (pointer >= data.size) fail(AmtFailure.Protocol, "Truncated digest challenge")
            val length = data[pointer].u8
            if (pointer + 1 + length > data.size) fail(AmtFailure.Protocol, "Truncated digest challenge")
            return String(data, pointer + 1, length, Charsets.ISO_8859_1).also { pointer += 1 + length }
        }
        val realm = field()
        val nonce = field()
        val qop = if (type == AUTH_DIGEST) field() else null
        val cnonce = randomHex(32)
        val extra = if (qop != null) "$NONCE_COUNT:$cnonce:$qop:" else ""
        val digest = md5Hex(md5Hex("$user:$realm:$password") + ":" + nonce + ":" + extra + md5Hex("POST:$AUTH_URI"))
        var total = user.length + realm.length + nonce.length + AUTH_URI.length + cnonce.length + NONCE_COUNT.length + digest.length + 7
        if (qop != null) total += qop.length + 1
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(AUTHENTICATE, 0, 0, 0, type.toByte()))
        out.write(le32(total))
        for (value in listOf(user, realm, nonce, AUTH_URI, cnonce, NONCE_COUNT, digest)) out.lengthPrefixed(value)
        if (qop != null) out.lengthPrefixed(qop)
        return out.toByteArray()
    }

    private fun randomHex(length: Int): String {
        val alphabet = "abcdef0123456789"
        return String(CharArray(length) { alphabet[random.nextInt(alphabet.length)] })
    }

    private fun fail(failure: AmtFailure, message: String): Nothing = throw AmtProtocolException(failure, message)

    companion object {
        /** The placeholder account the web panel sends; the server substitutes its stored account. */
        const val SERVER_ACCOUNT = "*"
        const val AUTH_URI = "/RedirectionService"
        private const val NONCE_COUNT = "00000002"

        private const val START_REPLY = 0x11
        private const val AUTHENTICATE: Byte = 0x13
        private const val AUTH_REPLY = 0x14
        private const val KVM_START_REPLY = 0x41
        private const val KEEP_ALIVE = 0x2B
        private const val RECORDING = 0xF0
        private const val STATUS_SUCCESS = 0
        private const val AUTH_QUERY_TYPE = 0
        private const val AUTH_BAD_DIGEST = 3
        private const val AUTH_DIGEST = 4
        private const val AUTH_STATUS_SUCCESS = 0
        private const val AUTH_STATUS_FAILURE = 1
        private const val MAX_HANDSHAKE_BUFFER = 64 * 1024

        val START_KVM = byteArrayOf(0x10, 0x01, 0x00, 0x00, 0x4B, 0x56, 0x4D, 0x52)
        val AUTH_QUERY = byteArrayOf(0x13, 0, 0, 0, 0, 0, 0, 0, 0)
        val KVM_START = byteArrayOf(0x40, 0, 0, 0, 0, 0, 0, 0)

        fun md5Hex(value: String): String = MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(Charsets.ISO_8859_1)).joinToString("") { "%02x".format(it) }

        private fun le32(bytes: ByteArray, offset: Int): Int =
            bytes[offset].u8 or (bytes[offset + 1].u8 shl 8) or (bytes[offset + 2].u8 shl 16) or (bytes[offset + 3].u8 shl 24)

        private fun le32(value: Int): ByteArray =
            byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte(), (value shr 24).toByte())

        private fun ByteArrayOutputStream.lengthPrefixed(value: String) {
            val bytes = value.toByteArray(Charsets.ISO_8859_1)
            write(bytes.size)
            write(bytes)
        }
    }
}

internal val Byte.u8: Int get() = toInt() and 0xff
