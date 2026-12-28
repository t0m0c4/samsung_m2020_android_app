package com.samsungm2020.usbprint.qpdl

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.random.Random

class QpdlEncoderTest {

    /**
     * Reference decoder for Samsung QPDL algorithm 0x11 (little-endian).
     * Verifies our encoder is 100% lossless and bit-exact.
     */
    private fun decodeAlgo0x11(encoded: ByteArray, expectedSize: Int): ByteArray {
        val uncompSize =
            (encoded[0].toInt() and 0xFF) or
                ((encoded[1].toInt() and 0xFF) shl 8) or
                ((encoded[2].toInt() and 0xFF) shl 16) or
                ((encoded[3].toInt() and 0xFF) shl 24)

        val ptrs = IntArray(64)
        var pos = 4
        for (i in 0 until 64) {
            ptrs[i] = (encoded[pos].toInt() and 0xFF) or ((encoded[pos + 1].toInt() and 0xFF) shl 8)
            pos += 2
        }

        val out = ByteArray(expectedSize)
        System.arraycopy(encoded, pos, out, 0, uncompSize)
        pos += uncompSize
        var outPos = uncompSize

        while (pos < encoded.size) {
            val b0 = encoded[pos++].toInt() and 0xFF
            if ((b0 and 0x80) == 0) {
                val litLen = b0 + 1
                System.arraycopy(encoded, pos, out, outPos, litLen)
                pos += litLen
                outPos += litLen
            } else {
                val b1 = encoded[pos++].toInt() and 0xFF
                val ptrIdx = b1 and 0x3F
                val offset = ptrs[ptrIdx]
                val matchLen = (((b1 and 0xC0) shl 1) or (b0 and 0x7F)) + 3
                for (k in 0 until matchLen) {
                    out[outPos] = out[outPos - offset]
                    outPos++
                }
            }
        }
        assertEquals("Decoded size mismatch", expectedSize, outPos)
        return out
    }

    @Test
    fun emptyBandIsSkipped() {
        val empty = ByteArray(640 * 128)
        assertNull(Algo0x11Encoder.encodeRowMajorBand(empty, 640, 128))
    }

    @Test
    fun roundTripTextPatternBand() {
        val wBytes = 640
        val h = 128
        val rowMajor = ByteArray(wBytes * h)
        // Draw horizontal and vertical stripes simulating text/lines
        for (y in 10 until 100) {
            for (x in 20 until 500) {
                if ((y % 7 == 0) || (x % 13 == 0)) {
                    rowMajor[y * wBytes + x] = 0xAA.toByte()
                }
            }
        }

        val compressed = Algo0x11Encoder.encodeRowMajorBand(rowMajor, wBytes, h)
        assertNotNull(compressed)
        val decodedColMajor = decodeAlgo0x11(compressed!!.data, wBytes * h)

        // Verify column-major + inverted byte mapping matches rowMajor
        for (y in 0 until h) {
            for (x in 0 until wBytes) {
                val expected = rowMajor[y * wBytes + x].toInt().inv().toByte()
                val actual = decodedColMajor[x * h + y]
                assertEquals("Mismatch at x=$x, y=$y", expected, actual)
            }
        }
        // Should compress significantly smaller than raw 81,920 bytes
        assertTrue("Expected compression, got ${compressed.data.size}", compressed.data.size < 20_000)
    }

    @Test
    fun roundTripNoisyDitheredBand() {
        val wBytes = 608
        val h = 128
        val rng = Random(42)
        val rowMajor = ByteArray(wBytes * h) { rng.nextInt(256).toByte() }

        val compressed = Algo0x11Encoder.encodeRowMajorBand(rowMajor, wBytes, h)
        assertNotNull(compressed)
        val decodedColMajor = decodeAlgo0x11(compressed!!.data, wBytes * h)

        val expectedColMajor = ByteArray(wBytes * h)
        for (y in 0 until h) {
            for (x in 0 until wBytes) {
                expectedColMajor[x * h + y] = rowMajor[y * wBytes + x].toInt().inv().toByte()
            }
        }
        assertArrayEquals(expectedColMajor, decodedColMajor)
    }

    @Test
    fun qpdlFrameHeadersAndChecksumAreExact() {
        val baos = ByteArrayOutputStream()
        val encoder = QpdlEncoder(baos, PrintOptions(paperSize = PaperSize.LETTER, copies = 2))
        encoder.writePjlHeader()
        encoder.writePageHeader()

        val band = ByteArray(PaperSize.LETTER.bandWidthBytes600 * PaperSize.BAND_HEIGHT)
        band[0] = 0xFF.toByte()
        band[100] = 0x55.toByte()
        assertTrue(encoder.writeBand(0, band))

        encoder.writePageFooter()
        encoder.writePjlFooter()

        val bytes = baos.toByteArray()
        val text = String(bytes, Charsets.ISO_8859_1)
        assertTrue(text.startsWith("\u001B%-12345X"))
        assertTrue(text.contains("@PJL ENTER LANGUAGE = QPDL\n"))
        assertTrue(text.endsWith("\u0009\u001B%-12345X"))

        // Locate page header right after "@PJL ENTER LANGUAGE = QPDL\n"
        val marker = "@PJL ENTER LANGUAGE = QPDL\n"
        val pageStart = text.indexOf(marker) + marker.length
        assertEquals(0x00, bytes[pageStart + 0].toInt() and 0xFF) // Signature
        assertEquals(6, bytes[pageStart + 1].toInt() and 0xFF)    // 600 DPI Y
        assertEquals(0, bytes[pageStart + 2].toInt() and 0xFF)    // Copies HI
        assertEquals(2, bytes[pageStart + 3].toInt() and 0xFF)    // Copies LO
        assertEquals(0, bytes[pageStart + 4].toInt() and 0xFF)    // Letter = 0
        assertEquals(2550, ((bytes[pageStart + 5].toInt() and 0xFF) shl 8) or (bytes[pageStart + 6].toInt() and 0xFF))
        assertEquals(3300, ((bytes[pageStart + 7].toInt() and 0xFF) shl 8) or (bytes[pageStart + 8].toInt() and 0xFF))
        assertEquals(1, bytes[pageStart + 9].toInt() and 0xFF)    // Auto tray
        assertEquals(0, bytes[pageStart + 10].toInt() and 0xFF)
        assertEquals(1, bytes[pageStart + 11].toInt() and 0xFF)   // Duplex = 1 (simplex)
        assertEquals(0, bytes[pageStart + 12].toInt() and 0xFF)
        assertEquals(0, bytes[pageStart + 13].toInt() and 0xFF)
        assertEquals(3, bytes[pageStart + 14].toInt() and 0xFF)   // QPDL v3
        assertEquals(1, bytes[pageStart + 15].toInt() and 0xFF)
        assertEquals(6, bytes[pageStart + 16].toInt() and 0xFF)   // 600 DPI X

        // Band header starts at pageStart + 17
        val bandStart = pageStart + 17
        assertEquals(0x0C, bytes[bandStart + 0].toInt() and 0xFF)
        assertEquals(0x00, bytes[bandStart + 1].toInt() and 0xFF)
        assertEquals(5120, ((bytes[bandStart + 2].toInt() and 0xFF) shl 8) or (bytes[bandStart + 3].toInt() and 0xFF))
        assertEquals(128, ((bytes[bandStart + 4].toInt() and 0xFF) shl 8) or (bytes[bandStart + 5].toInt() and 0xFF))
        assertEquals(0x11, bytes[bandStart + 6].toInt() and 0xFF)

        val dataSize =
            ((bytes[bandStart + 7].toInt() and 0xFF) shl 24) or
                ((bytes[bandStart + 8].toInt() and 0xFF) shl 16) or
                ((bytes[bandStart + 9].toInt() and 0xFF) shl 8) or
                (bytes[bandStart + 10].toInt() and 0xFF)

        // Subheader signature EF CD AB 09
        val subStart = bandStart + 11
        assertEquals(0xEF, bytes[subStart + 0].toInt() and 0xFF)
        assertEquals(0xCD, bytes[subStart + 1].toInt() and 0xFF)
        assertEquals(0xAB, bytes[subStart + 2].toInt() and 0xFF)
        assertEquals(0x09, bytes[subStart + 3].toInt() and 0xFF)

        // Verify checksum at end of band
        val checksumPos = subStart + dataSize - 4
        var expectedSum = 0L
        for (i in subStart until checksumPos) {
            expectedSum += (bytes[i].toInt() and 0xFF)
        }
        val actualSum =
            (((bytes[checksumPos + 0].toInt() and 0xFF).toLong()) shl 24) or
                (((bytes[checksumPos + 1].toInt() and 0xFF).toLong()) shl 16) or
                (((bytes[checksumPos + 2].toInt() and 0xFF).toLong()) shl 8) or
                ((bytes[checksumPos + 3].toInt() and 0xFF).toLong())
        assertEquals(expectedSum and 0xFFFFFFFFL, actualSum)
    }
}
