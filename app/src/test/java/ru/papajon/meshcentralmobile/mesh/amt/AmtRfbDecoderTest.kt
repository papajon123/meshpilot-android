package ru.papajon.meshcentralmobile.mesh.amt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.amt.AmtRfbDecoder.Event
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.be16
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.be32
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.bytes
import ru.papajon.meshcentralmobile.mesh.amt.AmtTestWire.pixel

/** RFB as `amt-desktop-0.0.2.js` drives it against Intel AMT. */
class AmtRfbDecoderTest {
    private val red = 0xF800
    private val green = 0x07E0
    private val blue = 0x001F
    private val white = 0xFFFF
    private val argbRed = 0xFFFF0000.toInt()
    private val argbGreen = 0xFF00FF00.toInt()
    private val argbBlue = 0xFF0000FF.toInt()
    private val argbWhite = 0xFFFFFFFF.toInt()

    private fun sent(events: List<Event>) = events.filterIsInstance<Event.Send>().map { it.bytes }

    private fun negotiated(width: Int = 128, height: Int = 64): Pair<AmtRfbDecoder, AmtFrame> {
        val frame = AmtFrame()
        val decoder = AmtRfbDecoder(frame)
        decoder.receive(AmtTestWire.rfbVersion + AmtTestWire.securityTypes + AmtTestWire.securityOk + AmtTestWire.serverInit(width, height))
        return decoder to frame
    }

    @Test fun negotiationRepliesLikeTheBrowser() {
        val frame = AmtFrame()
        val decoder = AmtRfbDecoder(frame)
        assertArrayEquals("RFB 003.008\n".toByteArray(), sent(decoder.receive(AmtTestWire.rfbVersion)).single())
        assertArrayEquals(bytes(1), sent(decoder.receive(AmtTestWire.securityTypes)).single()) // None
        assertArrayEquals(bytes(1), sent(decoder.receive(AmtTestWire.securityOk)).single()) // shared
        val events = decoder.receive(AmtTestWire.serverInit(1024, 768))
        val (encodings, request) = sent(events)
        // SetEncodings: ZRLE 16, RAW 0, DesktopSize -223 (0xFFFFFF21), big-endian.
        assertArrayEquals(bytes(2, 0) + be16(3) + be32(16) + be32(0) + be32(-223), encodings)
        assertArrayEquals(bytes(3, 0) + be16(0) + be16(0) + be16(1024) + be16(768), request)
        assertTrue(Event.Ready(1024, 768) in events)
        assertEquals(1024, frame.width)
        assertTrue(decoder.ready)
    }

    @Test fun rawTileIsLittleEndianRgb565() {
        val (decoder, frame) = negotiated()
        frame.takeDirty() // The ServerInit resize marks the whole screen.
        val tile = pixel(red) + pixel(green) + pixel(blue) + pixel(white)
        val events = decoder.receive(AmtTestWire.updateHeader(1) + AmtTestWire.rect(10, 20, 2, 2, 0) + tile)
        assertTrue(Event.FrameComplete in events)
        assertEquals(argbRed, frame.pixel(10, 20))
        assertEquals(argbGreen, frame.pixel(11, 20))
        assertEquals(argbBlue, frame.pixel(10, 21))
        assertEquals(argbWhite, frame.pixel(11, 21))
        assertArrayEquals(intArrayOf(10, 20, 12, 22), frame.takeDirty())
        assertEquals(null, frame.takeDirty())
    }

    @Test fun storedZrleSubencodingsDecodeAsUpstream() {
        val (decoder, frame) = negotiated()
        // Solid (1), raw (0), packed palette 2 colours = 1 bit (2), plain RLE (128), palette RLE (130).
        val solid = AmtTestWire.zrleStored(0, 0, 4, 4, bytes(1) + pixel(green))
        val raw = AmtTestWire.zrleStored(4, 0, 2, 1, bytes(0) + pixel(red) + pixel(blue))
        val packed = AmtTestWire.zrleStored(0, 4, 8, 1, bytes(2) + pixel(red) + pixel(blue) + bytes(0b10100101))
        val rle = AmtTestWire.zrleStored(0, 5, 8, 1, bytes(128) + pixel(white) + bytes(2) + pixel(blue) + bytes(4))
        val paletteRle = AmtTestWire.zrleStored(0, 6, 8, 1, bytes(130) + pixel(red) + pixel(green) + bytes(0x80, 5, 1, 1))
        val events = decoder.receive(AmtTestWire.updateHeader(5) + solid + raw + packed + rle + paletteRle)
        assertEquals(1, events.count { it == Event.FrameComplete })
        assertEquals(argbGreen, frame.pixel(3, 3))
        assertEquals(argbRed, frame.pixel(4, 0)); assertEquals(argbBlue, frame.pixel(5, 0))
        val packedRow = (0 until 8).map { frame.pixel(it, 4) }
        assertEquals(listOf(argbBlue, argbRed, argbBlue, argbRed, argbRed, argbBlue, argbRed, argbBlue), packedRow)
        assertEquals(List(3) { argbWhite } + List(5) { argbBlue }, (0 until 8).map { frame.pixel(it, 5) })
        assertEquals(List(6) { argbRed } + List(2) { argbGreen }, (0 until 8).map { frame.pixel(it, 6) })
    }

    @Test fun compressedZrleKeepsOneDeflateStreamAcrossTiles() {
        val (decoder, frame) = negotiated(width = 128, height = 64)
        val stream = AmtTestWire.ZrleStream()
        val first = stream.rect(0, 0, 64, 64, bytes(1) + pixel(blue))
        val secondTile = java.io.ByteArrayOutputStream().apply {
            write(0)
            repeat(64 * 64) { write(pixel(if (it % 2 == 0) red else white)) }
        }.toByteArray()
        val second = stream.rect(64, 0, 64, 64, secondTile)
        decoder.receive(AmtTestWire.updateHeader(2) + first)
        val events = decoder.receive(second)
        assertTrue(Event.FrameComplete in events)
        assertEquals(argbBlue, frame.pixel(63, 63))
        assertEquals(argbRed, frame.pixel(64, 0))
        assertEquals(argbWhite, frame.pixel(65, 0))
    }

    @Test fun desktopSizeResizesAndAsksForAFullFrame() {
        val (decoder, frame) = negotiated()
        val events = decoder.receive(AmtTestWire.updateHeader(1) + AmtTestWire.rect(0, 0, 640, 480, -223))
        assertTrue(Event.Resized(640, 480) in events)
        assertArrayEquals(bytes(3, 0) + be16(0) + be16(0) + be16(640) + be16(480), sent(events).single())
        assertEquals(640 to 480, frame.width to frame.height)
    }

    @Test fun bellAndCutTextAreConsumedInsideFragments() {
        val (decoder, _) = negotiated()
        val wire = bytes(2) + bytes(3, 0, 0, 0) + be32(3) + "abc".toByteArray() + AmtTestWire.updateHeader(0)
        val events = wire.flatMap { decoder.receive(byteArrayOf(it)) }
        assertTrue(Event.Bell in events)
        assertTrue(Event.FrameComplete in events)
    }

    @Test fun refusedSecurityIsAKvmRefusal() {
        val decoder = AmtRfbDecoder(AmtFrame())
        try {
            decoder.receive(AmtTestWire.rfbVersion + AmtTestWire.securityTypes + bytes(0, 0, 0, 1))
            fail()
        } catch (error: AmtProtocolException) {
            assertEquals(AmtFailure.KvmRefused, error.failure)
        }
    }

    @Test fun oversizedTilesAndUnknownEncodingsAreRejected() {
        for (rect in listOf(AmtTestWire.rect(0, 0, 65, 1, 0), AmtTestWire.rect(0, 0, 1, 1, 5))) {
            val (decoder, _) = negotiated()
            try {
                decoder.receive(AmtTestWire.updateHeader(1) + rect)
                fail()
            } catch (error: AmtProtocolException) {
                assertEquals(AmtFailure.Protocol, error.failure)
            }
        }
    }

    @Test fun tilesOutsideTheScreenAreClipped() {
        val (decoder, frame) = negotiated(width = 3, height = 1)
        decoder.receive(AmtTestWire.updateHeader(1) + AmtTestWire.zrleStored(2, 0, 4, 2, bytes(1) + pixel(red)))
        assertEquals(argbRed, frame.pixel(2, 0))
    }

    @Test fun rgb565UsesBitReplication() {
        assertEquals(0xFF000000.toInt(), AmtRfbDecoder.rgb565(0))
        assertEquals(argbWhite, AmtRfbDecoder.rgb565(0xFFFF))
        assertEquals(0xFF848284.toInt(), AmtRfbDecoder.rgb565(0x8410))
    }

    @Test fun screenSizeIsBoundedByTotalPixelsBeforeAnyAllocation() {
        // Each axis is within the old per-axis limit; together they would need 256 MiB.
        for (wire in listOf(AmtTestWire.serverInit(8192, 8192), AmtTestWire.serverInit(3841, 2160))) {
            val frame = AmtFrame()
            val decoder = AmtRfbDecoder(frame)
            try {
                decoder.receive(AmtTestWire.rfbVersion + AmtTestWire.securityTypes + AmtTestWire.securityOk + wire)
                fail()
            } catch (error: AmtProtocolException) {
                assertEquals(AmtFailure.ScreenTooLarge, error.failure)
            }
            assertEquals(0, frame.pixels.size)
        }
        val (decoder, _) = negotiated()
        try {
            decoder.receive(AmtTestWire.updateHeader(1) + AmtTestWire.rect(0, 0, 8192, 8192, -223))
            fail()
        } catch (error: AmtProtocolException) {
            assertEquals(AmtFailure.ScreenTooLarge, error.failure)
        }
        val (fits, frame) = negotiated()
        fits.receive(AmtTestWire.updateHeader(1) + AmtTestWire.rect(0, 0, 3840, 2160, -223))
        assertEquals(3840 * 2160, frame.pixels.size)
        frame.release()
        assertEquals(0, frame.pixels.size)
        assertEquals(null, frame.takeDirty())
    }

    @Test fun shrinkingTwiceKeepsTheDirtyRegionInsideTheNewScreen() {
        val (decoder, frame) = negotiated(width = 64, height = 64)
        frame.takeDirty()
        // A display-mode switch: two DesktopSize rectangles and a tile, all in one update.
        decoder.receive(AmtTestWire.updateHeader(3) + AmtTestWire.rect(0, 0, 1024, 768, -223) +
            AmtTestWire.rect(0, 0, 640, 480, -223) + AmtTestWire.zrleStored(600, 440, 64, 64, bytes(1) + pixel(red)))
        assertEquals(640 to 480, frame.width to frame.height)
        val dirty = frame.takeDirty()!!
        assertTrue(dirty.contentToString(), dirty[2] <= 640 && dirty[3] <= 480)
        assertEquals(argbRed, frame.pixel(639, 479))
    }
}
