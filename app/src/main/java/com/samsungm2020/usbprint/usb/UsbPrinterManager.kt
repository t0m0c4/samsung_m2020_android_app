package com.samsungm2020.usbprint.usb

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.IOException
import java.io.OutputStream

data class UsbPrinterInfo(
    val device: UsbDevice,
    val hasPermission: Boolean,
    val displayName: String,
    val vendorIdHex: String,
    val productIdHex: String,
    val serialNumber: String?,
    val ieee1284DeviceId: String?,
    val portStatusSummary: String?,
    val isSamsungM2020: Boolean,
)

class UsbPrinterSession(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val bulkOut: UsbEndpoint,
    val bulkIn: UsbEndpoint?,
) : AutoCloseable {

    fun createOutputStream(
        isCancelled: () -> Boolean = { false },
        onBytesSent: (Long) -> Unit = {},
    ): UsbBulkOutputStream {
        return UsbBulkOutputStream(
            connection = connection,
            bulkOut = bulkOut,
            isCancelled = isCancelled,
            onBytesSent = onBytesSent,
        )
    }

    fun readIeee1284DeviceId(): String? {
        val buf = ByteArray(1024)
        val n = connection.controlTransfer(
            0xA1, // USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_INTERFACE
            0x00, // GET_DEVICE_ID
            0x00, // config index
            usbInterface.id, // interface index
            buf,
            buf.size,
            2000,
        )
        if (n <= 2) return null
        val declaredLen = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
        val payloadLen = minOf(declaredLen, n) - 2
        if (payloadLen <= 0) return null
        return String(buf, 2, payloadLen, Charsets.US_ASCII).trim('\u0000', ' ', '\r', '\n')
    }

    fun readPortStatusSummary(): String? {
        val buf = ByteArray(1)
        val n = connection.controlTransfer(
            0xA1, // USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_INTERFACE
            0x01, // GET_PORT_STATUS
            0x00,
            usbInterface.id,
            buf,
            1,
            2000,
        )
        if (n != 1) return null
        val status = buf[0].toInt() and 0xFF
        val paperEmpty = (status and 0x20) != 0
        val selected = (status and 0x10) != 0
        val noError = (status and 0x08) != 0
        return when {
            paperEmpty -> "Paper Empty"
            !noError -> "Printer Error (0x${status.toString(16)})"
            selected -> "Online & Ready"
            else -> "Standby / Offline (0x${status.toString(16)})"
        }
    }

    override fun close() {
        try {
            connection.releaseInterface(usbInterface)
        } catch (_: Exception) {
        }
        try {
            connection.close()
        } catch (_: Exception) {
        }
    }
}

class UsbBulkOutputStream(
    private val connection: UsbDeviceConnection,
    private val bulkOut: UsbEndpoint,
    private val isCancelled: () -> Boolean,
    private val onBytesSent: (Long) -> Unit,
) : OutputStream() {

    companion object {
        private const val CHUNK_SIZE = 16384 // 32 * 512-byte USB HS packets
        private const val TRANSFER_TIMEOUT_MS = 30_000
        private const val MAX_ZERO_RETRIES = 3
    }

    private val buffer = ByteArray(CHUNK_SIZE)
    private var buffered = 0
    var totalBytesSent: Long = 0L
        private set

    override fun write(b: Int) {
        buffer[buffered++] = b.toByte()
        if (buffered == CHUNK_SIZE) {
            flushBuffer()
        }
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var offset = off
        var remaining = len
        while (remaining > 0) {
            if (isCancelled()) throw IOException("Print job cancelled")
            val space = CHUNK_SIZE - buffered
            val toCopy = minOf(space, remaining)
            System.arraycopy(b, offset, buffer, buffered, toCopy)
            buffered += toCopy
            offset += toCopy
            remaining -= toCopy
            if (buffered == CHUNK_SIZE) {
                flushBuffer()
            }
        }
    }

    override fun flush() {
        if (buffered > 0) {
            flushBuffer()
        }
    }

    private fun flushBuffer() {
        var sent = 0
        var zeroRetries = 0
        while (sent < buffered) {
            if (isCancelled()) throw IOException("Print job cancelled")
            val remaining = buffered - sent
            val n = connection.bulkTransfer(
                bulkOut,
                buffer,
                sent,
                remaining,
                TRANSFER_TIMEOUT_MS,
            )
            when {
                n > 0 -> {
                    sent += n
                    totalBytesSent += n
                    zeroRetries = 0
                    onBytesSent(totalBytesSent)
                }
                n == 0 -> {
                    zeroRetries++
                    if (zeroRetries > MAX_ZERO_RETRIES) {
                        throw IOException("USB write timed out (printer not accepting data)")
                    }
                }
                else -> {
                    throw IOException("USB bulkTransfer failed (code $n). Check USB cable and printer power.")
                }
            }
        }
        buffered = 0
    }
}

class UsbPrinterManager(private val context: Context) {

    companion object {
        const val ACTION_USB_PERMISSION = "com.samsungm2020.usbprint.USB_PERMISSION"
        const val SAMSUNG_VENDOR_ID = 0x04E8 // 1256
        const val M2020_PRODUCT_ID = 0x3321  // 13089
    }

    private val usbManager: UsbManager =
        context.getSystemService(Context.USB_SERVICE) as UsbManager

    fun findPrinterDevice(): UsbDevice? {
        val devices = usbManager.deviceList.values
        // 1. Exact Samsung M2020 match
        devices.firstOrNull {
            it.vendorId == SAMSUNG_VENDOR_ID && it.productId == M2020_PRODUCT_ID
        }?.let { return it }

        // 2. Any USB Printer Class device
        return devices.firstOrNull { device ->
            (0 until device.interfaceCount).any { idx ->
                device.getInterface(idx).interfaceClass == UsbConstants.USB_CLASS_PRINTER
            }
        }
    }

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    fun requestPermission(device: UsbDevice) {
        val intent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(context.packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
        usbManager.requestPermission(device, pendingIntent)
    }

    fun inspectPrinter(): UsbPrinterInfo? {
        val device = findPrinterDevice() ?: return null
        val granted = usbManager.hasPermission(device)
        val isM2020 = device.vendorId == SAMSUNG_VENDOR_ID && device.productId == M2020_PRODUCT_ID
        val vidHex = "%04X".format(device.vendorId)
        val pidHex = "%04X".format(device.productId)

        var ieeeId: String? = null
        var status: String? = null
        var serial: String? = null

        if (granted) {
            serial = try {
                device.serialNumber
            } catch (_: SecurityException) {
                null
            }
            try {
                openSession(device).use { session ->
                    ieeeId = session.readIeee1284DeviceId()
                    status = session.readPortStatusSummary()
                }
            } catch (_: Exception) {
                status = "Connected (status unavailable)"
            }
        }

        val name = buildString {
            val mfg = device.manufacturerName?.takeIf { it.isNotBlank() }
            val prod = device.productName?.takeIf { it.isNotBlank() }
            if (mfg != null && prod != null) {
                append(if (prod.contains("Samsung", ignoreCase = true)) prod else "Samsung $prod")
            } else if (prod != null) {
                append(prod)
            } else if (isM2020) {
                append("Samsung M2020 Series")
            } else {
                append("USB Printer ($vidHex:$pidHex)")
            }
        }

        return UsbPrinterInfo(
            device = device,
            hasPermission = granted,
            displayName = name,
            vendorIdHex = vidHex,
            productIdHex = pidHex,
            serialNumber = serial,
            ieee1284DeviceId = ieeeId,
            portStatusSummary = status,
            isSamsungM2020 = isM2020,
        )
    }

    fun openSession(device: UsbDevice): UsbPrinterSession {
        if (!usbManager.hasPermission(device)) {
            throw IOException("USB permission not granted for ${device.productName ?: "printer"}")
        }

        val usbInterface = findPrinterInterface(device)
            ?: throw IOException("No USB Printer interface found on device")

        val bulkOut = findBulkEndpoint(usbInterface, UsbConstants.USB_DIR_OUT)
            ?: throw IOException("No Bulk OUT endpoint found on printer interface")
        val bulkIn = findBulkEndpoint(usbInterface, UsbConstants.USB_DIR_IN)

        val connection = usbManager.openDevice(device)
            ?: throw IOException("Failed to open USB device connection")

        if (!connection.claimInterface(usbInterface, true)) {
            connection.close()
            throw IOException("Failed to claim USB printer interface (another app may hold it)")
        }

        return UsbPrinterSession(
            connection = connection,
            usbInterface = usbInterface,
            bulkOut = bulkOut,
            bulkIn = bulkIn,
        )
    }

    private fun findPrinterInterface(device: UsbDevice): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_PRINTER) {
                return iface
            }
        }
        return if (device.interfaceCount > 0) device.getInterface(0) else null
    }

    private fun findBulkEndpoint(iface: UsbInterface, direction: Int): UsbEndpoint? {
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == direction) {
                return ep
            }
        }
        return null
    }
}
