package com.samsungm2020.usbprint.qpdl

import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Streams a complete Samsung Xpress M2020 QPDL v3 (SPL3) print job to an [OutputStream].
 *
 * Wire format matches OpenPrinting SpliX (`qpdl.cpp` + `printer.cpp` + `m2020.ppd`):
 * - QPDLVersion = 3
 * - ColorDevice = false (monochrome)
 * - Compression = 0x11
 * - DocHeaderValues = <0><0><1>
 * - BandSize = 128 at 600x600 DPI
 * - SpecialBandWidth = True
 */
class QpdlEncoder(
    private val out: OutputStream,
    private val options: PrintOptions,
) {
    companion object {
        private const val QPDL_VERSION = 3
        private const val COMPRESSION_ALGO_0X11 = 0x11
        private const val PAPER_SOURCE_AUTO = 1
        private const val SUBHEADER_CHECKSUM = 0xEFL + 0xCDL + 0xABL + 0x09L
        private val SUBHEADER_LE = byteArrayOf(
            0xEF.toByte(),
            0xCD.toByte(),
            0xAB.toByte(),
            0x09.toByte(),
        )
    }

    fun writePjlHeader() {
        val dateStr = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val safeJobName = options.jobName
            .replace("\"", "")
            .replace("\r", "")
            .replace("\n", "")
            .take(64)
            .ifBlank { "Document" }
        val density = options.density.coerceIn(1, 5)

        val sb = StringBuilder()
        sb.append("\u001B%-12345X")
        sb.append("@PJL DEFAULT SERVICEDATE=$dateStr\n")
        sb.append("@PJL SET USERNAME=\"Android\"\n")
        sb.append("@PJL SET JOBNAME=\"$safeJobName\"\n")
        if (options.econoMode) {
            sb.append("@PJL SET ECONOMODE=ON\n")
        } else {
            sb.append("@PJL SET ECONOMODE=OFF\n")
        }
        sb.append("@PJL SET JAMRECOVERY=OFF\n")
        sb.append("@PJL SET DUPLEX=OFF\n")
        sb.append("@PJL SET PAPERTYPE=OFF\n")
        sb.append("@PJL SET ALTITUDE=LOW\n")
        sb.append("@PJL SET DENSITY=$density\n")
        sb.append("@PJL SET RET=NORMAL\n")
        sb.append("@PJL ENTER LANGUAGE = QPDL\n")

        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    fun writePageHeader() {
        val paper = options.paperSize
        val copies = options.copies.coerceIn(1, 999)
        val width300 = paper.headerWidth300
        val height300 = paper.headerHeight300
        val resByte = (PaperSize.DPI / 100).toByte() // 6 for 600 DPI

        val header = ByteArray(17)
        header[0x00] = 0x00                                  // Page start signature
        header[0x01] = resByte                               // Y resolution / 100
        header[0x02] = ((copies ushr 8) and 0xFF).toByte()   // Copies high byte
        header[0x03] = (copies and 0xFF).toByte()            // Copies low byte
        header[0x04] = paper.paperType.toByte()              // Paper size code
        header[0x05] = ((width300 ushr 8) and 0xFF).toByte() // Printable width (300 DPI) high
        header[0x06] = (width300 and 0xFF).toByte()          // Printable width (300 DPI) low
        header[0x07] = ((height300 ushr 8) and 0xFF).toByte()// Printable height (300 DPI) high
        header[0x08] = (height300 and 0xFF).toByte()         // Printable height (300 DPI) low
        header[0x09] = PAPER_SOURCE_AUTO.toByte()            // Paper source (1 = Auto)
        header[0x0A] = 0x00                                  // DocHeaderValues[0]
        header[0x0B] = 0x01                                  // Duplex = 1 for simplex (non-0x15)
        header[0x0C] = 0x00                                  // Tumble = 0
        header[0x0D] = 0x00                                  // DocHeaderValues[1]
        header[0x0E] = QPDL_VERSION.toByte()                 // QPDL Version = 3
        header[0x0F] = 0x01                                  // DocHeaderValues[2]
        header[0x10] = resByte                               // X resolution / 100

        out.write(header)
    }

    /**
     * Compresses and writes a single 128-row monochrome band if non-empty.
     *
     * @param bandNumber 0-based band index from top of printable area.
     * @param rowMajorBand Row-major 1-bit monochrome buffer (`1` = black, `0` = white),
     *                     of length `paper.bandWidthBytes600 * PaperSize.BAND_HEIGHT`.
     * @return true if band had content and was written; false if skipped as blank.
     */
    fun writeBand(bandNumber: Int, rowMajorBand: ByteArray): Boolean {
        val paper = options.paperSize
        val bandWidthBytes = paper.bandWidthBytes600
        val bandWidthPx = paper.bandWidthPx
        val bandHeight = PaperSize.BAND_HEIGHT

        val compressed = Algo0x11Encoder.encodeRowMajorBand(
            rowMajorBand = rowMajorBand,
            bandWidthBytes = bandWidthBytes,
            bandHeight = bandHeight,
        ) ?: return false

        // Data size includes 4-byte sub-header signature + compressed payload + 4-byte checksum
        val dataSize = compressed.data.size + 8
        val header = ByteArray(11)
        header[0x00] = 0x0C                                       // Band signature
        header[0x01] = (bandNumber and 0xFF).toByte()             // Band number
        header[0x02] = ((bandWidthPx ushr 8) and 0xFF).toByte()   // Band width px high
        header[0x03] = (bandWidthPx and 0xFF).toByte()            // Band width px low
        header[0x04] = ((bandHeight ushr 8) and 0xFF).toByte()    // Band height px high
        header[0x05] = (bandHeight and 0xFF).toByte()             // Band height px low
        header[0x06] = COMPRESSION_ALGO_0X11.toByte()             // Compression algorithm 0x11
        header[0x07] = ((dataSize ushr 24) and 0xFF).toByte()     // Data size BE32
        header[0x08] = ((dataSize ushr 16) and 0xFF).toByte()
        header[0x09] = ((dataSize ushr 8) and 0xFF).toByte()
        header[0x0A] = (dataSize and 0xFF).toByte()

        val checksum = (compressed.payloadChecksum + SUBHEADER_CHECKSUM) and 0xFFFFFFFFL
        val checksumBytes = byteArrayOf(
            ((checksum ushr 24) and 0xFF).toByte(),
            ((checksum ushr 16) and 0xFF).toByte(),
            ((checksum ushr 8) and 0xFF).toByte(),
            (checksum and 0xFF).toByte(),
        )

        out.write(header)
        out.write(SUBHEADER_LE)
        out.write(compressed.data)
        out.write(checksumBytes)
        return true
    }

    fun writePageFooter() {
        val copies = options.copies.coerceIn(1, 999)
        val footer = byteArrayOf(
            0x01,
            ((copies ushr 8) and 0xFF).toByte(),
            (copies and 0xFF).toByte(),
        )
        out.write(footer)
    }

    fun writePjlFooter() {
        out.write("\u0009\u001B%-12345X".toByteArray(Charsets.US_ASCII))
        out.flush()
    }
}
