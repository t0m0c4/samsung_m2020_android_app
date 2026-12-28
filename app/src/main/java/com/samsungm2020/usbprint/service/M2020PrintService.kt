package com.samsungm2020.usbprint.service

import android.os.ParcelFileDescriptor
import android.print.PrintAttributes
import android.print.PrintJobInfo
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import com.samsungm2020.usbprint.qpdl.PaperSize
import com.samsungm2020.usbprint.qpdl.PrintOptions
import com.samsungm2020.usbprint.render.PdfPrintPipeline
import com.samsungm2020.usbprint.usb.UsbPrinterManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native Android PrintService allowing any Android app (Chrome, Docs, Drive, Photos)
 * to print directly to a USB-C connected Samsung M2020 Series printer.
 */
class M2020PrintService : PrintService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancelledJobs = ConcurrentHashMap<String, AtomicBoolean>()
    private lateinit var usbPrinterManager: UsbPrinterManager

    override fun onCreate() {
        super.onCreate()
        usbPrinterManager = UsbPrinterManager(this)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession {
        return M2020DiscoverySession()
    }

    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        val key = printJob.id.toString()
        cancelledJobs[key]?.set(true)
        printJob.cancel()
    }

    override fun onPrintJobQueued(printJob: PrintJob) {
        val jobKey = printJob.id.toString()
        val cancelFlag = AtomicBoolean(false)
        cancelledJobs[jobKey] = cancelFlag

        val device = usbPrinterManager.findPrinterDevice()
        if (device == null) {
            printJob.fail("No USB printer connected. Plug in the Samsung M2020 via USB-C.")
            cancelledJobs.remove(jobKey)
            return
        }
        if (!usbPrinterManager.hasPermission(device)) {
            printJob.fail("USB permission not granted. Open M2020 USB Print app and tap Grant USB Permission.")
            cancelledJobs.remove(jobKey)
            return
        }

        val info = printJob.info
        val paperSize = mapMediaSize(info.attributes.mediaSize)
        val copies = info.copies.coerceIn(1, 99)
        val options = PrintOptions(
            paperSize = paperSize,
            copies = copies,
            jobName = info.label ?: "Android Print Job",
        )

        // Copy printJob.document.data pipe to a seekable temp PDF file for PdfRenderer
        val sourcePfd = printJob.document.data
        if (sourcePfd == null) {
            printJob.fail("Print document stream was empty.")
            cancelledJobs.remove(jobKey)
            return
        }

        printJob.start()

        scope.launch {
            val tempFile = File.createTempFile("printjob_", ".pdf", cacheDir)
            try {
                sourcePfd.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { input ->
                        FileOutputStream(tempFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                }

                ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY).use { seekablePfd ->
                    val pageCount = android.graphics.pdf.PdfRenderer(
                        ParcelFileDescriptor.dup(seekablePfd.fileDescriptor)
                    ).use { it.pageCount }

                    val pageIndices = (0 until pageCount).toList()

                    usbPrinterManager.openSession(device).use { session ->
                        session.createOutputStream(
                            isCancelled = { cancelFlag.get() },
                        ).use { usbOut ->
                            PdfPrintPipeline.printPdf(
                                pfd = seekablePfd,
                                pageIndices = pageIndices,
                                options = options,
                                outputStream = usbOut,
                                isCancelled = { cancelFlag.get() },
                            )
                            usbOut.flush()
                        }
                    }
                }

                if (cancelFlag.get()) {
                    printJob.cancel()
                } else {
                    printJob.complete()
                }
            } catch (e: Exception) {
                if (cancelFlag.get()) {
                    printJob.cancel()
                } else {
                    printJob.fail(e.message ?: "USB printing failed")
                }
            } finally {
                tempFile.delete()
                cancelledJobs.remove(jobKey)
            }
        }
    }

    private fun mapMediaSize(mediaSize: PrintAttributes.MediaSize?): PaperSize {
        return when (mediaSize) {
            PrintAttributes.MediaSize.ISO_A4 -> PaperSize.A4
            PrintAttributes.MediaSize.NA_LEGAL -> PaperSize.LEGAL
            PrintAttributes.MediaSize.ISO_A5 -> PaperSize.A5
            PrintAttributes.MediaSize.JIS_B5 -> PaperSize.B5
            else -> PaperSize.LETTER
        }
    }

    private inner class M2020DiscoverySession : PrinterDiscoverySession() {
        private val printerId: PrinterId = generatePrinterId("samsung_m2020_usb")

        override fun onStartPrinterDiscovery(priorityList: MutableList<PrinterId>) {
            refreshPrinters()
        }

        override fun onStopPrinterDiscovery() = Unit

        override fun onValidatePrinters(printerIds: MutableList<PrinterId>) {
            refreshPrinters()
        }

        override fun onStartPrinterStateTracking(printerId: PrinterId) {
            refreshPrinters()
        }

        override fun onStopPrinterStateTracking(printerId: PrinterId) = Unit

        override fun onDestroy() = Unit

        private fun refreshPrinters() {
            val info = usbPrinterManager.inspectPrinter()
            if (info == null) {
                removePrinters(listOf(printerId))
                return
            }

            val capabilities = PrinterCapabilitiesInfo.Builder(printerId)
                .addMediaSize(PrintAttributes.MediaSize.NA_LETTER, true)
                .addMediaSize(PrintAttributes.MediaSize.ISO_A4, false)
                .addMediaSize(PrintAttributes.MediaSize.NA_LEGAL, false)
                .addMediaSize(PrintAttributes.MediaSize.ISO_A5, false)
                .addResolution(
                    PrintAttributes.Resolution("600dpi", "600 × 600 DPI", 600, 600),
                    true,
                )
                .setColorModes(
                    PrintAttributes.COLOR_MODE_MONOCHROME,
                    PrintAttributes.COLOR_MODE_MONOCHROME,
                )
                .setMinMargins(PrintAttributes.Margins(174, 174, 174, 174)) // ~12.5 pt in mils
                .build()

            val description = when {
                !info.hasPermission -> "Tap M2020 USB Print app to grant USB permission"
                info.portStatusSummary != null -> "USB-C • ${info.portStatusSummary}"
                else -> "Connected via USB-C"
            }

            val printer = PrinterInfo.Builder(
                printerId,
                "${info.displayName} (USB)",
                if (info.hasPermission) PrinterInfo.STATUS_IDLE else PrinterInfo.STATUS_UNAVAILABLE,
            )
                .setDescription(description)
                .setCapabilities(capabilities)
                .build()

            addPrinters(listOf(printer))
        }
    }
}
