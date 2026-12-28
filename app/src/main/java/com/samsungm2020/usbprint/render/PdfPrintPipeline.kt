package com.samsungm2020.usbprint.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.samsungm2020.usbprint.qpdl.DitherMode
import com.samsungm2020.usbprint.qpdl.FitMode
import com.samsungm2020.usbprint.qpdl.PaperSize
import com.samsungm2020.usbprint.qpdl.PrintOptions
import com.samsungm2020.usbprint.qpdl.QpdlEncoder
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.min

data class PrintProgress(
    val currentPage: Int,
    val totalPages: Int,
    val currentBand: Int,
    val totalBands: Int,
    val stage: String,
)

object PdfPrintPipeline {

    /**
     * Parses a user-entered 1-based page range string such as "1-3, 5, 8-10"
     * into a sorted, deduplicated list of 0-based page indices.
     * Blank input returns all pages `0 until pageCount`.
     */
    fun parsePageRange(rangeText: String, pageCount: Int): Result<List<Int>> {
        if (pageCount <= 0) return Result.failure(IllegalArgumentException("PDF has no pages"))
        val trimmed = rangeText.trim()
        if (trimmed.isEmpty()) {
            return Result.success((0 until pageCount).toList())
        }
        val result = linkedSetOf<Int>()
        for (token in trimmed.split(",")) {
            val part = token.trim()
            if (part.isEmpty()) continue
            if ("-" in part) {
                val bounds = part.split("-")
                if (bounds.size != 2) {
                    return Result.failure(IllegalArgumentException("Invalid range '$part'"))
                }
                val start = bounds[0].trim().toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("Invalid page '${bounds[0]}'"))
                val end = bounds[1].trim().toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("Invalid page '${bounds[1]}'"))
                if (start < 1 || end < start || end > pageCount) {
                    return Result.failure(
                        IllegalArgumentException("Range $start-$end out of bounds (1-$pageCount)")
                    )
                }
                for (p in start..end) result.add(p - 1)
            } else {
                val p = part.toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("Invalid page '$part'"))
                if (p < 1 || p > pageCount) {
                    return Result.failure(
                        IllegalArgumentException("Page $p out of bounds (1-$pageCount)")
                    )
                }
                result.add(p - 1)
            }
        }
        if (result.isEmpty()) {
            return Result.failure(IllegalArgumentException("No valid pages specified"))
        }
        return Result.success(result.toList())
    }

    /**
     * Streams the selected pages of a PDF directly into QPDL v3 bytes on [outputStream].
     * Uses band-by-band rendering (128 rows at a time, ~2.6 MB bitmap) so peak RAM stays tiny.
     */
    fun printPdf(
        pfd: ParcelFileDescriptor,
        pageIndices: List<Int>,
        options: PrintOptions,
        outputStream: OutputStream,
        isCancelled: () -> Boolean = { false },
        onProgress: (PrintProgress) -> Unit = {},
    ) {
        val paper = options.paperSize
        val bandWidthPx = paper.bandWidthPx
        val bandWidthBytes = paper.bandWidthBytes600
        val bandHeight = PaperSize.BAND_HEIGHT
        val printableHeightPx = paper.printableHeightPx
        val totalBands = ceil(printableHeightPx.toDouble() / bandHeight).toInt()
        val activeWidthPx = min(bandWidthPx, paper.pageWidthPx - paper.hardMarginXPx)

        val encoder = QpdlEncoder(outputStream, options)
        encoder.writePjlHeader()

        val bandBitmap = Bitmap.createBitmap(bandWidthPx, bandHeight, Bitmap.Config.ARGB_8888)
        val pixelRow = IntArray(bandWidthPx)
        val rowMajorBand = ByteArray(bandWidthBytes * bandHeight)
        var errCurr = IntArray(bandWidthPx + 2)
        var errNext = IntArray(bandWidthPx + 2)

        try {
            PdfRenderer(pfd).use { renderer ->
                for ((idx, pageIndex) in pageIndices.withIndex()) {
                    if (isCancelled()) return
                    val displayPage = idx + 1
                    onProgress(
                        PrintProgress(
                            currentPage = displayPage,
                            totalPages = pageIndices.size,
                            currentBand = 0,
                            totalBands = totalBands,
                            stage = "Rendering page $displayPage of ${pageIndices.size}…",
                        )
                    )

                    renderer.openPage(pageIndex).use { page ->
                        val pageMatrix = buildPageMatrix(
                            pdfWidthPt = page.width.toFloat(),
                            pdfHeightPt = page.height.toFloat(),
                            paper = paper,
                            fitMode = options.fitMode,
                            autoRotate = options.autoRotateLandscape,
                        )

                        errCurr.fill(0)
                        errNext.fill(0)
                        encoder.writePageHeader()

                        val bandMatrix = Matrix()
                        for (bandNr in 0 until totalBands) {
                            if (isCancelled()) return
                            val yStart = bandNr * bandHeight
                            val localHeight = min(bandHeight, printableHeightPx - yStart)

                            bandBitmap.eraseColor(Color.WHITE)
                            bandMatrix.set(pageMatrix)
                            bandMatrix.postTranslate(0f, -yStart.toFloat())

                            val clip = Rect(0, 0, activeWidthPx, localHeight)
                            page.render(
                                bandBitmap,
                                clip,
                                bandMatrix,
                                PdfRenderer.Page.RENDER_MODE_FOR_PRINT,
                            )

                            rowMajorBand.fill(0)
                            val swapped = convertBandTo1Bit(
                                bitmap = bandBitmap,
                                activeWidthPx = activeWidthPx,
                                localHeight = localHeight,
                                bandWidthBytes = bandWidthBytes,
                                ditherMode = options.ditherMode,
                                pixelRow = pixelRow,
                                outBand = rowMajorBand,
                                errCurr = errCurr,
                                errNext = errNext,
                            )
                            errCurr = swapped.first
                            errNext = swapped.second

                            encoder.writeBand(bandNr, rowMajorBand)

                            if (bandNr % 4 == 0 || bandNr == totalBands - 1) {
                                onProgress(
                                    PrintProgress(
                                        currentPage = displayPage,
                                        totalPages = pageIndices.size,
                                        currentBand = bandNr + 1,
                                        totalBands = totalBands,
                                        stage = "Printing page $displayPage/${pageIndices.size} (${((bandNr + 1) * 100) / totalBands}%)",
                                    )
                                )
                            }
                        }

                        encoder.writePageFooter()
                    }
                }
            }
            encoder.writePjlFooter()
        } finally {
            bandBitmap.recycle()
        }
    }

    /**
     * Generates and streams a crisp 600 DPI calibration & test page directly to the printer.
     */
    fun printTestPage(
        options: PrintOptions,
        printerName: String,
        deviceId: String?,
        outputStream: OutputStream,
        isCancelled: () -> Boolean = { false },
        onProgress: (PrintProgress) -> Unit = {},
    ) {
        val paper = options.paperSize
        val bandWidthPx = paper.bandWidthPx
        val bandWidthBytes = paper.bandWidthBytes600
        val bandHeight = PaperSize.BAND_HEIGHT
        val printableHeightPx = paper.printableHeightPx
        val totalBands = ceil(printableHeightPx.toDouble() / bandHeight).toInt()
        val activeWidthPx = min(bandWidthPx, paper.pageWidthPx - paper.hardMarginXPx)

        val encoder = QpdlEncoder(outputStream, options.copy(copies = 1, jobName = "M2020 Test Page"))
        encoder.writePjlHeader()
        encoder.writePageHeader()

        val bandBitmap = Bitmap.createBitmap(bandWidthPx, bandHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bandBitmap)
        val pixelRow = IntArray(bandWidthPx)
        val rowMajorBand = ByteArray(bandWidthBytes * bandHeight)
        var errCurr = IntArray(bandWidthPx + 2)
        var errNext = IntArray(bandWidthPx + 2)
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        try {
            for (bandNr in 0 until totalBands) {
                if (isCancelled()) return
                val yStart = bandNr * bandHeight
                val localHeight = min(bandHeight, printableHeightPx - yStart)

                bandBitmap.eraseColor(Color.WHITE)
                canvas.save()
                canvas.translate(0f, -yStart.toFloat())
                drawTestPageContent(
                    canvas = canvas,
                    paper = paper,
                    printerName = printerName,
                    deviceId = deviceId,
                    timestamp = timestamp,
                )
                canvas.restore()

                rowMajorBand.fill(0)
                val swapped = convertBandTo1Bit(
                    bitmap = bandBitmap,
                    activeWidthPx = activeWidthPx,
                    localHeight = localHeight,
                    bandWidthBytes = bandWidthBytes,
                    ditherMode = options.ditherMode,
                    pixelRow = pixelRow,
                    outBand = rowMajorBand,
                    errCurr = errCurr,
                    errNext = errNext,
                )
                errCurr = swapped.first
                errNext = swapped.second

                encoder.writeBand(bandNr, rowMajorBand)

                if (bandNr % 4 == 0 || bandNr == totalBands - 1) {
                    onProgress(
                        PrintProgress(
                            currentPage = 1,
                            totalPages = 1,
                            currentBand = bandNr + 1,
                            totalBands = totalBands,
                            stage = "Sending test page (${((bandNr + 1) * 100) / totalBands}%)",
                        )
                    )
                }
            }
            encoder.writePageFooter()
            encoder.writePjlFooter()
        } finally {
            bandBitmap.recycle()
        }
    }

    private fun drawTestPageContent(
        canvas: Canvas,
        paper: PaperSize,
        printerName: String,
        deviceId: String?,
        timestamp: String,
    ) {
        // Coordinates are in printer band space: (0,0) is physical (hardMarginX, hardMarginY)
        val contentW = paper.safePrintableWidthPx.toFloat()
        val contentH = paper.safePrintableHeightPx.toFloat()
        val pad = 120f

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 10f
        }
        canvas.drawRect(pad, pad, contentW - pad, contentH - pad, borderPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 180f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 84f
            typeface = Typeface.SANS_SERIF
        }
        val monoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 64f
            typeface = Typeface.MONOSPACE
        }

        val left = pad + 140f
        var y = pad + 320f
        canvas.drawText("Samsung M2020 USB Print", left, y, titlePaint)
        y += 110f
        val linePaint = Paint().apply {
            color = Color.BLACK
            strokeWidth = 6f
        }
        canvas.drawLine(left, y, contentW - pad - 140f, y, linePaint)
        y += 150f

        canvas.drawText("Direct USB-C QPDL v3 (Algo 0x11) Test Page", left, y, bodyPaint)
        y += 130f
        canvas.drawText("Printer: $printerName", left, y, bodyPaint)
        y += 110f
        canvas.drawText("Paper: ${paper.displayName} @ ${PaperSize.DPI} DPI", left, y, bodyPaint)
        y += 110f
        canvas.drawText("Printed: $timestamp", left, y, bodyPaint)
        y += 140f

        if (!deviceId.isNullOrBlank()) {
            canvas.drawText("IEEE 1284 Device ID:", left, y, bodyPaint)
            y += 95f
            val chunks = deviceId.chunked(56)
            for (chunk in chunks) {
                canvas.drawText(chunk, left, y, monoPaint)
                y += 80f
            }
            y += 60f
        }

        // Grayscale gradient bar to verify Floyd-Steinberg dithering
        canvas.drawText("Halftone / Dithering Gradient Test:", left, y, bodyPaint)
        y += 70f
        val barRight = contentW - pad - 140f
        val gradPaint = Paint().apply {
            shader = LinearGradient(
                left, y, barRight, y,
                Color.BLACK, Color.WHITE,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(left, y, barRight, y + 320f, gradPaint)
        canvas.drawRect(left, y, barRight, y + 320f, borderPaint)
        y += 480f

        // Crisp text sample at small sizes
        val sizes = listOf(100f, 75f, 55f, 40f)
        for (sz in sizes) {
            val pt = (sz * 72f / PaperSize.DPI).toInt()
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = sz
                typeface = Typeface.SERIF
            }
            canvas.drawText("${pt}pt — The quick brown fox jumps over the lazy dog 0123456789", left, y, p)
            y += sz * 1.6f
        }
    }

    /**
     * Builds the transform mapping PDF page points `(0..pdfWidthPt, 0..pdfHeightPt)` into
     * printer band coordinates where `(0, 0)` is the top-left of the printable area
     * `(paper.hardMarginXPx, paper.hardMarginYPx)` on the physical sheet.
     */
    private fun buildPageMatrix(
        pdfWidthPt: Float,
        pdfHeightPt: Float,
        paper: PaperSize,
        fitMode: FitMode,
        autoRotate: Boolean,
    ): Matrix {
        val matrix = Matrix()
        val rotate = autoRotate && pdfWidthPt > pdfHeightPt

        val effWidthPt: Float
        val effHeightPt: Float
        if (rotate) {
            // Rotate 90° clockwise: (x, y) -> (pdfHeightPt - y, x)
            matrix.postRotate(90f)
            matrix.postTranslate(pdfHeightPt, 0f)
            effWidthPt = pdfHeightPt
            effHeightPt = pdfWidthPt
        } else {
            effWidthPt = pdfWidthPt
            effHeightPt = pdfHeightPt
        }

        val safeW = paper.safePrintableWidthPx.toFloat()
        val safeH = paper.safePrintableHeightPx.toFloat()

        val scale = when (fitMode) {
            FitMode.FIT_TO_MARGINS -> min(safeW / effWidthPt, safeH / effHeightPt)
            FitMode.ACTUAL_SIZE -> PaperSize.DPI.toFloat() / 72f
        }

        matrix.postScale(scale, scale)

        val renderedW = effWidthPt * scale
        val renderedH = effHeightPt * scale
        // Center inside the safe printable area (which starts at (0, 0) in band coordinates!)
        val offsetX = (safeW - renderedW) / 2f
        val offsetY = (safeH - renderedH) / 2f
        matrix.postTranslate(offsetX, offsetY)

        return matrix
    }

    /**
     * Converts [localHeight] rows of ARGB_8888 [bitmap] into packed 1-bit monochrome bytes
     * (`1` = black, `0` = white, MSB first) in [outBand].
     */
    private fun convertBandTo1Bit(
        bitmap: Bitmap,
        activeWidthPx: Int,
        localHeight: Int,
        bandWidthBytes: Int,
        ditherMode: DitherMode,
        pixelRow: IntArray,
        outBand: ByteArray,
        errCurr: IntArray,
        errNext: IntArray,
    ): Pair<IntArray, IntArray> {
        var curErr = errCurr
        var nxtErr = errNext

        if (ditherMode == DitherMode.THRESHOLD) {
            for (y in 0 until localHeight) {
                bitmap.getPixels(pixelRow, 0, activeWidthPx, 0, y, activeWidthPx, 1)
                val rowByteOffset = y * bandWidthBytes
                var byteVal = 0
                var bitMask = 0x80
                var byteIdx = 0

                for (x in 0 until activeWidthPx) {
                    val px = pixelRow[x]
                    val r = (px ushr 16) and 0xFF
                    val g = (px ushr 8) and 0xFF
                    val b = px and 0xFF
                    // BT.601 luma
                    val luma = (77 * r + 150 * g + 29 * b) ushr 8
                    if (luma < 170) {
                        byteVal = byteVal or bitMask
                    }
                    bitMask = bitMask ushr 1
                    if (bitMask == 0) {
                        outBand[rowByteOffset + byteIdx] = byteVal.toByte()
                        byteIdx++
                        byteVal = 0
                        bitMask = 0x80
                    }
                }
                if (bitMask != 0x80 && byteIdx < bandWidthBytes) {
                    outBand[rowByteOffset + byteIdx] = byteVal.toByte()
                }
            }
            return Pair(curErr, nxtErr)
        }

        // Floyd-Steinberg error diffusion (integer arithmetic, scaled by 16)
        for (y in 0 until localHeight) {
            bitmap.getPixels(pixelRow, 0, activeWidthPx, 0, y, activeWidthPx, 1)
            nxtErr.fill(0)
            val rowByteOffset = y * bandWidthBytes
            var byteVal = 0
            var bitMask = 0x80
            var byteIdx = 0

            for (x in 0 until activeWidthPx) {
                val px = pixelRow[x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val luma = (77 * r + 150 * g + 29 * b) ushr 8

                val adjusted = (luma + (curErr[x + 1] shr 4)).coerceIn(0, 255)
                val newVal: Int
                if (adjusted < 128) {
                    byteVal = byteVal or bitMask
                    newVal = 0
                } else {
                    newVal = 255
                }

                val err = adjusted - newVal
                if (err != 0) {
                    curErr[x + 2] += err * 7
                    nxtErr[x] += err * 3
                    nxtErr[x + 1] += err * 5
                    nxtErr[x + 2] += err
                }

                bitMask = bitMask ushr 1
                if (bitMask == 0) {
                    outBand[rowByteOffset + byteIdx] = byteVal.toByte()
                    byteIdx++
                    byteVal = 0
                    bitMask = 0x80
                }
            }
            if (bitMask != 0x80 && byteIdx < bandWidthBytes) {
                outBand[rowByteOffset + byteIdx] = byteVal.toByte()
            }

            // Swap error rows for next scanline (also carries seamlessly into the next band!)
            val tmp = curErr
            curErr = nxtErr
            nxtErr = tmp
        }

        return Pair(curErr, nxtErr)
    }
}
