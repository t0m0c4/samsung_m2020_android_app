package com.samsungm2020.usbprint.qpdl

/**
 * Pure-Kotlin implementation of Samsung QPDL compression algorithm 0x11
 * (ported from OpenPrinting SpliX `algo0x11.cpp` and `compress.cpp`).
 *
 * Input expectations:
 * - Row-major 1-bit monochrome band of size [bandWidthBytes] * [bandHeight]
 * - Bit 1 = black (toner), Bit 0 = white (paper), MSB-first per byte.
 *
 * Internally this encoder:
 * 1. Returns null if the band is completely white (empty bands are skipped in QPDL).
 * 2. Transposes bytes to column-major order (`colMajor[x * bandHeight + y]`)
 *    and inverts every byte (`~b`), matching SpliX's `reverseLineColumn()` + `inverseByte()`.
 * 3. Builds the 64-entry lookback offset table (`_lookupBestOccurs`) and encodes
 *    into the little-endian 0x11 bitstream (matching signature `EF CD AB 09`).
 */
object Algo0x11Encoder {

    private const val COMPRESS_SAMPLE_RATE = 0x800 // 2048
    private const val TABLE_PTR_SIZE = 0x40        // 64
    private const val MAX_UNCOMPRESSED_BYTES = 0x80 // 128
    private const val MAX_COMPRESSED_BYTES = 0x202  // 514
    private const val MIN_COMPRESSED_BYTES = 0x02   // match requires > 2, i.e. >= 3 bytes
    private const val COMPRESSION_FLAG = 0x80

    class CompressedBand(
        val data: ByteArray,
        val payloadChecksum: Long,
    )

    /**
     * Compresses a row-major 1-bit band (1 = black, 0 = white).
     * Returns null if the band is completely blank (all zeros).
     */
    fun encodeRowMajorBand(
        rowMajorBand: ByteArray,
        bandWidthBytes: Int,
        bandHeight: Int,
    ): CompressedBand? {
        val size = bandWidthBytes * bandHeight
        require(rowMajorBand.size == size) {
            "Expected band size $size, got ${rowMajorBand.size}"
        }

        // 1. Check if band is completely empty (all white = 0x00)
        var isEmpty = true
        for (i in 0 until size) {
            if (rowMajorBand[i].toInt() != 0) {
                isEmpty = false
                break
            }
        }
        if (isEmpty) return null

        // 2. Transpose row-major -> column-major AND invert bytes (~b)
        val colMajor = ByteArray(size)
        for (y in 0 until bandHeight) {
            val rowOffset = y * bandWidthBytes
            for (x in 0 until bandWidthBytes) {
                colMajor[x * bandHeight + y] = rowMajorBand[rowOffset + x].toInt().inv().toByte()
            }
        }

        return compressColumnMajor(colMajor)
    }

    /**
     * Compresses an already column-major, inverted byte buffer using QPDL algorithm 0x11.
     */
    internal fun compressColumnMajor(data: ByteArray): CompressedBand {
        val size = data.size
        val ptrArray = lookupBestOccurs(data, size)
        val compressed = compressWithTable(data, size, ptrArray)

        var checksum = 0L
        for (b in compressed) {
            checksum += (b.toInt() and 0xFF)
        }
        return CompressedBand(compressed, checksum and 0xFFFFFFFFL)
    }

    private fun lookupBestOccurs(data: ByteArray, size: Int): IntArray {
        val counts = IntArray(COMPRESS_SAMPLE_RATE)

        var i = COMPRESS_SAMPLE_RATE
        while (i < size) {
            val b = data[i]
            for (j in 1 until COMPRESS_SAMPLE_RATE) {
                if (data[i - j] == b) {
                    counts[j - 1]++
                }
            }
            i += COMPRESS_SAMPLE_RATE
        }

        // Select top TABLE_PTR_SIZE offsets by descending occurrence count.
        // We pack (count, index) or sort indices directly.
        val indices = IntArray(COMPRESS_SAMPLE_RATE) { it }
        // Simple partial selection sort for top 64 entries out of 2048 is O(64 * 2048) ~ 130k ops (<0.2ms)
        val ptrArray = IntArray(TABLE_PTR_SIZE)
        var oneIsPresent = false
        for (k in 0 until TABLE_PTR_SIZE) {
            var bestIdx = k
            var bestCount = counts[indices[k]]
            for (m in (k + 1) until COMPRESS_SAMPLE_RATE) {
                val c = counts[indices[m]]
                if (c > bestCount) {
                    bestCount = c
                    bestIdx = m
                }
            }
            if (bestIdx != k) {
                val tmp = indices[k]
                indices[k] = indices[bestIdx]
                indices[bestIdx] = tmp
            }
            val offset = indices[k] + 1
            ptrArray[k] = offset
            if (offset == 1) {
                oneIsPresent = true
            }
        }

        if (!oneIsPresent) {
            ptrArray[TABLE_PTR_SIZE - 1] = 1
        }
        return ptrArray
    }

    private fun compressWithTable(data: ByteArray, size: Int, ptrArray: IntArray): ByteArray {
        // Generous upper bound so even an incompressible band never overflows
        val maxOutputSize = size + (size / MAX_UNCOMPRESSED_BYTES) + 512
        val out = ByteArray(maxOutputSize)

        var w = 4
        var uncompSize = 0
        for (i in 0 until TABLE_PTR_SIZE) {
            val ptr = ptrArray[i]
            out[w] = (ptr and 0xFF).toByte()
            out[w + 1] = ((ptr ushr 8) and 0xFF).toByte()
            w += 2
            if (ptr > uncompSize) {
                uncompSize = ptr
            }
        }

        if (uncompSize > MAX_UNCOMPRESSED_BYTES) {
            uncompSize = MAX_UNCOMPRESSED_BYTES
        }
        if (uncompSize > size) {
            uncompSize = size
        }

        // Write little-endian uint32 uncompSize at out[0..3]
        out[0] = (uncompSize and 0xFF).toByte()
        out[1] = ((uncompSize ushr 8) and 0xFF).toByte()
        out[2] = ((uncompSize ushr 16) and 0xFF).toByte()
        out[3] = ((uncompSize ushr 24) and 0xFF).toByte()

        // Copy initial uncompressed prefix
        System.arraycopy(data, 0, out, w, uncompSize)
        var r = uncompSize
        w += uncompSize

        var rawDataCounter = 0
        var rawDataCounterPtr = 0

        while (true) {
            val remaining = size - r
            val maxCompSize = if (remaining > MAX_COMPRESSED_BYTES) MAX_COMPRESSED_BYTES else remaining

            if (maxCompSize == 0) {
                if (rawDataCounter > 0) {
                    out[rawDataCounterPtr] = (rawDataCounter - 1).toByte()
                }
                break
            }

            if (maxCompSize > MIN_COMPRESSED_BYTES) {
                var bestCompCounter = 0
                var bestPtr = 0
                val firstByte = data[r]

                for (i in 0 until TABLE_PTR_SIZE) {
                    val offset = ptrArray[i]
                    if (offset > r) continue
                    val rTmp = r - offset
                    if (data[rTmp] != firstByte) continue

                    var counter = 1
                    while (counter < maxCompSize && data[r + counter] == data[rTmp + counter]) {
                        counter++
                    }
                    if (counter > bestCompCounter) {
                        bestCompCounter = counter
                        bestPtr = i
                        if (counter == maxCompSize) break
                    }
                }

                if (bestCompCounter > MIN_COMPRESSED_BYTES) {
                    r += bestCompCounter
                    val encodedLen = bestCompCounter - 3
                    out[w] = (COMPRESSION_FLAG or (encodedLen and 0x7F)).toByte()
                    out[w + 1] = (((encodedLen ushr 1) and 0xC0) or (bestPtr and 0x3F)).toByte()
                    w += 2
                    if (rawDataCounter > 0) {
                        out[rawDataCounterPtr] = (rawDataCounter - 1).toByte()
                        rawDataCounter = 0
                    }
                    continue
                }
            }

            // Write literal byte
            rawDataCounter++
            if (rawDataCounter == 1) {
                rawDataCounterPtr = w
                w++
            } else if (rawDataCounter == MAX_UNCOMPRESSED_BYTES) {
                out[rawDataCounterPtr] = 0x7F
                rawDataCounter = 0
            }
            out[w] = data[r]
            w++
            r++
        }

        return out.copyOf(w)
    }
}
