// SPDX-License-Identifier: Apache-2.0
// MeshCentral protocol adaptation (Ylian Saint-Hilaire and contributors).
// Modified for Kotlin/Android; see NOTICE and docs/PROTOCOL.md.
package ru.papajon.meshcentralmobile.mesh.amt

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** ARGB pixels of the remote screen; written by the decoder, copied to a bitmap by the session. */
class AmtFrame {
    var width = 0
        private set
    var height = 0
        private set
    var pixels = IntArray(0)
        private set

    /** Dirty region since the last [takeDirty], or null. */
    private var dirtyLeft = Int.MAX_VALUE
    private var dirtyTop = Int.MAX_VALUE
    private var dirtyRight = 0
    private var dirtyBottom = 0

    /**
     * Replaces the screen. The old array is dropped before the new one is allocated, and the dirty
     * region restarts at the new size: an extent left over from a larger screen must never be copied.
     */
    @Synchronized fun resize(newWidth: Int, newHeight: Int) {
        require(fits(newWidth, newHeight)) { "Screen ${newWidth}x$newHeight exceeds the pixel budget" }
        pixels = IntArray(0)
        width = newWidth
        height = newHeight
        pixels = IntArray(newWidth * newHeight).also { it.fill(OPAQUE_BLACK) }
        resetDirty()
        markDirty(0, 0, newWidth, newHeight)
    }

    /** Frees the pixel array when the session ends. */
    @Synchronized fun release() {
        pixels = IntArray(0)
        width = 0
        height = 0
        resetDirty()
    }

    @Synchronized fun put(x: Int, y: Int, tileWidth: Int, tileHeight: Int, tile: IntArray) {
        val right = minOf(x + tileWidth, width)
        val bottom = minOf(y + tileHeight, height)
        if (x >= right || y >= bottom) return
        for (row in 0 until bottom - y) {
            System.arraycopy(tile, row * tileWidth, pixels, (y + row) * width + x, right - x)
        }
        markDirty(x, y, right, bottom)
    }

    @Synchronized fun fill(x: Int, y: Int, tileWidth: Int, tileHeight: Int, color: Int) {
        val right = minOf(x + tileWidth, width)
        val bottom = minOf(y + tileHeight, height)
        if (x >= right || y >= bottom) return
        for (row in y until bottom) pixels.fill(color, row * width + x, row * width + right)
        markDirty(x, y, right, bottom)
    }

    /** Returns `[left, top, right, bottom]` of the changed area and resets it, or null. */
    @Synchronized fun takeDirty(): IntArray? {
        if (dirtyLeft >= dirtyRight || dirtyTop >= dirtyBottom) return null
        val result = intArrayOf(dirtyLeft, dirtyTop, minOf(dirtyRight, width), minOf(dirtyBottom, height))
        resetDirty()
        return result
    }

    private fun resetDirty() {
        dirtyLeft = Int.MAX_VALUE; dirtyTop = Int.MAX_VALUE; dirtyRight = 0; dirtyBottom = 0
    }

    @Synchronized fun pixel(x: Int, y: Int): Int = pixels[y * width + x]

    private fun markDirty(left: Int, top: Int, right: Int, bottom: Int) {
        dirtyLeft = minOf(dirtyLeft, left); dirtyTop = minOf(dirtyTop, top)
        dirtyRight = maxOf(dirtyRight, right); dirtyBottom = maxOf(dirtyBottom, bottom)
    }

    companion object {
        const val OPAQUE_BLACK = 0xFF000000.toInt()

        /**
         * A memory bound of 3840x2160 pixels: at most 32 MiB for this array plus 32 MiB for the
         * Android bitmap, checked before either is allocated. Upstream only notes a frame buffer above
         * 9,216,000 bytes (16-bit 2560x1800) as one Intel AMT itself may not handle
         * (`amt-desktop-0.0.2.js`, disconnect code 50002); it does not refuse it, so neither does the
         * app below this bound.
         */
        const val MAX_PIXELS = 3840 * 2160

        fun fits(width: Int, height: Int): Boolean =
            width in 1..AmtRfbDecoder.MAX_DIMENSION && height in 1..AmtRfbDecoder.MAX_DIMENSION &&
                width.toLong() * height <= MAX_PIXELS
    }
}

/**
 * Client side of the RFB stream Intel AMT sends after the redirection handshake.
 *
 * Mirrors MeshCentral 1.3.2 `public/scripts/amt-desktop-0.0.2.js` (`ProcessBinaryData`,
 * `_decodeLRE`): RFB 3.8, security type None (redirection already authenticated), shared flag,
 * 16-bit RGB565 little-endian pixels (Intel AMT's default format, which the browser keeps),
 * encodings ZRLE (16) and RAW (0) in tiles of at most 64x64, and the DesktopSize pseudo-encoding.
 * Intel AMT's ZRLE stream is raw deflate (`ZLIB.inflateInit(-15)`), packed-palette pixels are read
 * without per-row padding, and a stored deflate block is decoded directly, exactly as upstream does.
 */
class AmtRfbDecoder(private val frame: AmtFrame) {
    sealed interface Event {
        class Send(val bytes: ByteArray) : Event
        data class Ready(val width: Int, val height: Int) : Event
        data class Resized(val width: Int, val height: Int) : Event
        /** A full FramebufferUpdate was drawn. */
        data object FrameComplete : Event
        data object Bell : Event
    }

    private enum class State { Version, SecurityTypes, SecurityResult, ServerInit, Normal, Rectangles }

    private var state = State.Version
    private var buffer = ByteArray(0)
    private var bufferLength = 0
    private var rectanglesLeft = 0
    private var inflater = Inflater(true)
    private var zlibChecked = false
    private val inflated = ByteArray(MAX_TILE_BYTES + 1)

    val ready: Boolean get() = state == State.Normal || state == State.Rectangles

    fun receive(bytes: ByteArray): List<Event> {
        append(bytes)
        val events = mutableListOf<Event>()
        var offset = 0
        while (offset < bufferLength) {
            val consumed = step(offset, events)
            if (consumed == 0) break
            offset += consumed
        }
        if (offset > 0) {
            System.arraycopy(buffer, offset, buffer, 0, bufferLength - offset)
            bufferLength -= offset
        }
        return events
    }

    fun close() = inflater.end()

    private fun append(bytes: ByteArray) {
        if (bufferLength + bytes.size > MAX_BUFFER) fail("RFB buffer limit exceeded")
        if (bufferLength + bytes.size > buffer.size) buffer = buffer.copyOf(maxOf(bufferLength + bytes.size, buffer.size * 2, 4096))
        System.arraycopy(bytes, 0, buffer, bufferLength, bytes.size)
        bufferLength += bytes.size
    }

    private fun available(offset: Int) = bufferLength - offset

    private fun step(at: Int, events: MutableList<Event>): Int {
        val left = available(at)
        return when (state) {
            State.Version -> {
                if (left < 12) return 0
                if (String(buffer, at, 4, Charsets.ISO_8859_1) != "RFB ") fail("Not an RFB stream")
                events += Event.Send(VERSION.toByteArray(Charsets.ISO_8859_1))
                state = State.SecurityTypes
                12
            }
            State.SecurityTypes -> {
                val size = buffer[at].u8 + 1
                if (left < size) return 0
                if (size == 1) throw AmtProtocolException(AmtFailure.KvmRefused, "RFB connection refused")
                // Security type None: the redirection layer already authenticated the session.
                events += Event.Send(byteArrayOf(SECURITY_NONE))
                state = State.SecurityResult
                size
            }
            State.SecurityResult -> {
                if (left < 4) return 0
                if (be32(at) != 0) throw AmtProtocolException(AmtFailure.KvmRefused, "RFB security refused")
                events += Event.Send(byteArrayOf(1)) // ClientInit: shared desktop
                state = State.ServerInit
                4
            }
            State.ServerInit -> {
                if (left < 24) return 0
                val nameLength = be32(at + 20)
                if (nameLength < 0 || nameLength > MAX_NAME) fail("Invalid desktop name")
                if (left < 24 + nameLength) return 0
                val width = be16(at)
                val height = be16(at + 2)
                checkSize(width, height)
                frame.resize(width, height)
                events += Event.Send(AmtInputEncoder.setEncodings())
                events += Event.Send(AmtInputEncoder.updateRequest(width, height, incremental = false))
                events += Event.Ready(width, height)
                state = State.Normal
                24 + nameLength
            }
            State.Normal -> when (buffer[at].u8) {
                0 -> {
                    if (left < 4) return 0
                    rectanglesLeft = be16(at + 2)
                    state = if (rectanglesLeft == 0) State.Normal else State.Rectangles
                    if (rectanglesLeft == 0) events += Event.FrameComplete
                    4
                }
                2 -> { events += Event.Bell; 1 }
                3 -> {
                    if (left < 8) return 0
                    val length = be32(at + 4)
                    if (length < 0 || length > MAX_CUT_TEXT) fail("Invalid ServerCutText")
                    if (left < 8 + length) return 0
                    8 + length // Upstream uses it only for its in-band data channel, which is not negotiated.
                }
                else -> fail("Unknown RFB message ${buffer[at].u8}")
            }
            State.Rectangles -> rectangle(at, left, events)
        }
    }

    private fun rectangle(at: Int, left: Int, events: MutableList<Event>): Int {
        if (left < 12) return 0
        val x = be16(at)
        val y = be16(at + 2)
        val width = be16(at + 4)
        val height = be16(at + 6)
        val encoding = be32(at + 8)
        val consumed = when (encoding) {
            ENCODING_DESKTOP_SIZE -> {
                checkSize(width, height)
                frame.resize(width, height)
                events += Event.Resized(width, height)
                events += Event.Send(AmtInputEncoder.updateRequest(width, height, incremental = false))
                12
            }
            ENCODING_RAW -> {
                checkTile(width, height)
                val size = 12 + width * height * BYTES_PER_PIXEL
                if (left < size) return 0
                val tile = IntArray(width * height)
                var pointer = at + 12
                for (i in tile.indices) { tile[i] = rgb565(buffer[pointer].u8 or (buffer[pointer + 1].u8 shl 8)); pointer += 2 }
                frame.put(x, y, width, height, tile)
                size
            }
            ENCODING_ZRLE -> {
                checkTile(width, height)
                if (left < 16) return 0
                val length = be32(at + 12)
                if (length < 0 || length > MAX_ZRLE) fail("Invalid ZRLE length")
                if (left < 16 + length) return 0
                zrle(at + 16, length, x, y, width, height)
                16 + length
            }
            else -> fail("Unsupported RFB encoding $encoding")
        }
        if (--rectanglesLeft == 0) {
            state = State.Normal
            events += Event.FrameComplete
        }
        return consumed
    }

    private fun zrle(at: Int, length: Int, x: Int, y: Int, width: Int, height: Int) {
        // A single stored deflate block (00, LEN, NLEN, data): upstream decodes it in place.
        if (length > 5 && buffer[at].u8 == 0 && (buffer[at + 1].u8 or (buffer[at + 2].u8 shl 8)) == length - 5) {
            decodeTile(buffer, at + 5, at + length, x, y, width, height)
            return
        }
        if (!zlibChecked) {
            zlibChecked = true
            // Tolerate a standard zlib header (RFC 1950) in case a firmware sends one.
            if (length >= 2 && buffer[at].u8 and 0x0F == 8 && ((buffer[at].u8 shl 8) or buffer[at + 1].u8) % 31 == 0) {
                inflater.end()
                inflater = Inflater(false)
            }
        }
        inflater.setInput(buffer, at, length)
        val out = ByteArrayOutputStream()
        try {
            while (true) {
                val count = inflater.inflate(inflated)
                if (count > 0) out.write(inflated, 0, count)
                if (out.size() > MAX_TILE_BYTES) fail("Oversized ZRLE tile")
                if (count == 0 && inflater.needsDictionary()) fail("Unexpected deflate dictionary")
                if (count == 0) break
            }
        } catch (error: DataFormatException) {
            fail("Invalid deflate data")
        }
        val data = out.toByteArray()
        if (data.isEmpty()) fail("Empty ZRLE tile")
        decodeTile(data, 0, data.size, x, y, width, height)
    }

    /** `_decodeLRE` for 16-bit pixels. */
    private fun decodeTile(data: ByteArray, start: Int, end: Int, x: Int, y: Int, width: Int, height: Int) {
        var p = start
        val count = width * height
        fun byte(): Int { if (p >= end) fail("Truncated ZRLE tile"); return data[p++].u8 }
        fun pixel(): Int { val low = byte(); return rgb565(low or (byte() shl 8)) }
        val sub = byte()
        when {
            sub == 0 -> frame.put(x, y, width, height, IntArray(count) { pixel() })
            sub == 1 -> frame.fill(x, y, width, height, pixel())
            sub in 2..16 -> {
                val palette = IntArray(sub) { pixel() }
                val bits = when { sub == 2 -> 1; sub <= 4 -> 2; else -> 4 }
                val mask = (1 shl bits) - 1
                val tile = IntArray(count)
                var written = 0
                // Upstream reads the indices as one continuous bit stream, without row padding.
                while (written < count && p < end) {
                    val value = byte()
                    var shift = 8 - bits
                    while (shift >= 0 && written < count) {
                        tile[written++] = palette.getOrElse((value shr shift) and mask) { AmtFrame.OPAQUE_BLACK }
                        shift -= bits
                    }
                }
                frame.put(x, y, width, height, tile)
            }
            sub == 128 -> {
                val tile = IntArray(count)
                var written = 0
                while (written < count && p < end) {
                    val color = pixel()
                    var run = 1
                    do { val r = byte(); run += r } while (r == 255)
                    val stop = minOf(count, written + run)
                    tile.fill(color, written, stop)
                    written = stop
                }
                frame.put(x, y, width, height, tile)
            }
            sub > 129 -> {
                val palette = IntArray(sub - 128) { pixel() }
                val tile = IntArray(count)
                var written = 0
                while (written < count && p < end) {
                    val index = byte()
                    var run = 1
                    if (index > 127) { do { val r = byte(); run += r } while (r == 255) }
                    val color = palette.getOrElse(index % 128) { AmtFrame.OPAQUE_BLACK }
                    val stop = minOf(count, written + run)
                    tile.fill(color, written, stop)
                    written = stop
                }
                frame.put(x, y, width, height, tile)
            }
            else -> fail("Invalid ZRLE subencoding $sub")
        }
    }

    /** Checked before any allocation; a screen beyond the budget ends the session with a reason. */
    private fun checkSize(width: Int, height: Int) {
        if (width < 1 || height < 1) fail("Invalid screen size ${width}x$height")
        if (!AmtFrame.fits(width, height)) throw AmtProtocolException(AmtFailure.ScreenTooLarge, "Screen ${width}x$height is too large")
    }

    private fun checkTile(width: Int, height: Int) {
        if (width !in 1..MAX_TILE || height !in 1..MAX_TILE) fail("Invalid tile size ${width}x$height")
    }

    private fun be16(at: Int) = (buffer[at].u8 shl 8) or buffer[at + 1].u8
    private fun be32(at: Int) = (buffer[at].u8 shl 24) or (buffer[at + 1].u8 shl 16) or (buffer[at + 2].u8 shl 8) or buffer[at + 3].u8

    private fun fail(message: String): Nothing = throw AmtProtocolException(AmtFailure.Protocol, message)

    companion object {
        const val VERSION = "RFB 003.008\n"
        const val ENCODING_RAW = 0
        const val ENCODING_ZRLE = 16
        const val ENCODING_DESKTOP_SIZE = -223
        private const val SECURITY_NONE: Byte = 1
        private const val BYTES_PER_PIXEL = 2
        const val MAX_TILE = 64
        private const val MAX_TILE_BYTES = 1 + MAX_TILE * MAX_TILE * BYTES_PER_PIXEL * 2
        const val MAX_DIMENSION = 8192
        private const val MAX_NAME = 4096
        private const val MAX_CUT_TEXT = 1 shl 20
        private const val MAX_ZRLE = 1 shl 20
        private const val MAX_BUFFER = 8 shl 20

        /** RGB565 to opaque ARGB with bit replication, so white stays white. */
        fun rgb565(value: Int): Int {
            val r = (value shr 11) and 0x1F
            val g = (value shr 5) and 0x3F
            val b = value and 0x1F
            return (0xFF shl 24) or (((r shl 3) or (r shr 2)) shl 16) or (((g shl 2) or (g shr 4)) shl 8) or ((b shl 3) or (b shr 2))
        }
    }
}
