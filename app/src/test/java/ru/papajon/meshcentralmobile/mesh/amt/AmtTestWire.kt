package ru.papajon.meshcentralmobile.mesh.amt

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.zip.Deflater

/** Synthetic Intel AMT wire messages, built from the layouts in amt-redir-ws / amt-desktop. */
internal object AmtTestWire {
    const val REALM = "Digest:4A3B0000000000000000000000000000"
    const val NONCE = "f0e1d2c3b4a5"

    /** cnonce becomes 32 x 'a', so digests are reproducible. */
    fun fixedRandom() = object : SecureRandom() { override fun nextInt(bound: Int): Int = 0 }

    fun hex(value: String): ByteArray = value.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    fun le32(v: Int) = bytes(v and 0xff, (v shr 8) and 0xff, (v shr 16) and 0xff, (v shr 24) and 0xff)
    fun be16(v: Int) = bytes((v shr 8) and 0xff, v and 0xff)
    fun be32(v: Int) = bytes((v shr 24) and 0xff, (v shr 16) and 0xff, (v shr 8) and 0xff, v and 0xff)

    /** StartRedirectionSessionReply: status 0, 8 reserved bytes, OEM length 0. */
    val startReply = bytes(0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

    /** AuthenticateSessionReply to the query: status 0, type 0, offered types 1, 3, 4. */
    val authQueryReply = bytes(0x14, 0, 0, 0, 0) + le32(3) + bytes(1, 3, 4)

    /** Digest challenge: status 1 (failure), type 4, realm, nonce, qop. */
    fun digestChallenge(realm: String = REALM, nonce: String = NONCE, qop: String = "auth"): ByteArray {
        val data = lp(realm) + lp(nonce) + lp(qop)
        return bytes(0x14, 1, 0, 0, 4) + le32(data.size) + data
    }

    val authSuccess = bytes(0x14, 0, 0, 0, 4) + le32(0)
    val kvmStartReply = bytes(0x41, 0, 0, 0, 0, 0, 0, 0)

    fun lp(value: String): ByteArray = byteArrayOf(value.length.toByte()) + value.toByteArray(Charsets.ISO_8859_1)

    // RFB server side
    val rfbVersion = "RFB 003.008\n".toByteArray(Charsets.ISO_8859_1)
    val securityTypes = bytes(1, 1)
    val securityOk = bytes(0, 0, 0, 0)

    fun serverInit(width: Int, height: Int, name: String = "Intel(r) AMT KVM"): ByteArray =
        be16(width) + be16(height) + bytes(16, 16, 0, 1) + be16(31) + be16(63) + be16(31) + bytes(11, 5, 0, 0, 0, 0) +
            be32(name.length) + name.toByteArray(Charsets.ISO_8859_1)

    fun updateHeader(rectangles: Int) = bytes(0, 0) + be16(rectangles)

    fun rect(x: Int, y: Int, w: Int, h: Int, encoding: Int) = be16(x) + be16(y) + be16(w) + be16(h) + be32(encoding)

    fun pixel(rgb565: Int) = bytes(rgb565 and 0xff, (rgb565 shr 8) and 0xff)

    /** ZRLE rectangle whose data is one stored deflate block, the form upstream decodes in place. */
    fun zrleStored(x: Int, y: Int, w: Int, h: Int, tile: ByteArray): ByteArray {
        val block = bytes(0) + bytes(tile.size and 0xff, tile.size shr 8) + bytes(tile.size.inv() and 0xff, (tile.size.inv() shr 8) and 0xff) + tile
        return rect(x, y, w, h, 16) + be32(block.size) + block
    }

    /** One continuous raw deflate stream (`inflateInit(-15)`), sync-flushed after each tile. */
    class ZrleStream {
        private val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        fun rect(x: Int, y: Int, w: Int, h: Int, tile: ByteArray): ByteArray {
            deflater.setInput(tile)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(65536)
            while (true) {
                val n = deflater.deflate(buffer, 0, buffer.size, Deflater.SYNC_FLUSH)
                out.write(buffer, 0, n)
                if (n < buffer.size) break
            }
            val data = out.toByteArray()
            return AmtTestWire.rect(x, y, w, h, 16) + be32(data.size) + data
        }
    }
}
