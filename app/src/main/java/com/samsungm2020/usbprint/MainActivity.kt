package com.samsungm2020.usbprint

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.samsungm2020.usbprint.qpdl.DitherMode
import com.samsungm2020.usbprint.qpdl.FitMode
import com.samsungm2020.usbprint.qpdl.PaperSize
import com.samsungm2020.usbprint.qpdl.PrintOptions
import com.samsungm2020.usbprint.render.PdfPrintPipeline
import com.samsungm2020.usbprint.usb.UsbPrinterInfo
import com.samsungm2020.usbprint.usb.UsbPrinterManager
import com.samsungm2020.usbprint.wifi.WifiPrinterInfo
import com.samsungm2020.usbprint.wifi.WifiPrinterManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

private enum class ConnectionMode {
    USB,
    WIFI,
}

class MainActivity : ComponentActivity() {

    private lateinit var usbPrinterManager: UsbPrinterManager
    private lateinit var wifiPrinterManager: WifiPrinterManager
    private var printerInfoState = mutableStateOf<UsbPrinterInfo?>(null)
    private var incomingPdfUriState = mutableStateOf<Uri?>(null)
    private var statusMessageState = mutableStateOf<String?>(null)
    private var isErrorMessageState = mutableStateOf(false)

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbPrinterManager.ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    refreshPrinter()
                    if (granted) {
                        statusMessageState.value = "USB permission granted. Printer is ready."
                        isErrorMessageState.value = false
                    } else {
                        statusMessageState.value = "USB permission was denied. Tap Grant Permission to retry."
                        isErrorMessageState.value = true
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    refreshPrinter()
                    statusMessageState.value = "USB printer connected."
                    isErrorMessageState.value = false
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refreshPrinter()
                    statusMessageState.value = "USB printer disconnected. You can switch to Wi-Fi printing."
                    isErrorMessageState.value = false
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbPrinterManager = UsbPrinterManager(this)
        wifiPrinterManager = WifiPrinterManager(this)
        handleIncomingIntent(intent)
        registerUsbReceiver()
        refreshPrinter()

        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF1565C0),
                    secondary = Color(0xFF00796B),
                    surface = Color(0xFFF7F9FC),
                )
            ) {
                MainScreen(
                    usbPrinterInfo = printerInfoState.value,
                    incomingPdfUri = incomingPdfUriState.value,
                    statusMessage = statusMessageState.value,
                    isErrorMessage = isErrorMessageState.value,
                    onRefreshUsbPrinter = { refreshPrinter() },
                    onRequestUsbPermission = { device -> usbPrinterManager.requestPermission(device) },
                    onStatusUpdate = { msg, err ->
                        statusMessageState.value = msg
                        isErrorMessageState.value = err
                    },
                    onConsumeIncomingUri = { incomingPdfUriState.value = null },
                    usbPrinterManager = usbPrinterManager,
                    wifiPrinterManager = wifiPrinterManager,
                    context = this,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
        refreshPrinter()
    }

    override fun onResume() {
        super.onResume()
        refreshPrinter()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            else -> null
        }
        if (uri != null) {
            incomingPdfUriState.value = uri
        }
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(UsbPrinterManager.ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbReceiver, filter)
        }
    }

    private fun refreshPrinter() {
        printerInfoState.value = usbPrinterManager.inspectPrinter()
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun MainScreen(
    usbPrinterInfo: UsbPrinterInfo?,
    incomingPdfUri: Uri?,
    statusMessage: String?,
    isErrorMessage: Boolean,
    onRefreshUsbPrinter: () -> Unit,
    onRequestUsbPermission: (UsbDevice) -> Unit,
    onStatusUpdate: (String?, Boolean) -> Unit,
    onConsumeIncomingUri: () -> Unit,
    usbPrinterManager: UsbPrinterManager,
    wifiPrinterManager: WifiPrinterManager,
    context: Context,
) {
    val scope = rememberCoroutineScope()

    // Connection mode: defaults to USB when attached, Wi-Fi when USB is absent.
    // Strictly in-memory; nothing is ever saved to disk or SharedPreferences.
    var connectionMode by remember {
        mutableStateOf(if (usbPrinterInfo != null) ConnectionMode.USB else ConnectionMode.WIFI)
    }
    var userPinnedMode by remember { mutableStateOf(false) }

    LaunchedEffect(usbPrinterInfo != null) {
        if (usbPrinterInfo != null) {
            connectionMode = ConnectionMode.USB
            userPinnedMode = false
        } else if (!userPinnedMode) {
            connectionMode = ConnectionMode.WIFI
        }
    }

    // Ephemeral Wi-Fi state (RAM only — wiped when app closes or user disconnects)
    var selectedWifiPrinter by remember { mutableStateOf<WifiPrinterInfo?>(null) }
    var discoveredWifiPrinters by remember { mutableStateOf<List<WifiPrinterInfo>>(emptyList()) }
    var isScanningWifi by remember { mutableStateOf(false) }
    var hasScannedWifiOnce by remember { mutableStateOf(false) }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    var scanGeneration by remember { mutableIntStateOf(0) }
    var showManualIp by remember { mutableStateOf(false) }
    var manualIpInput by remember { mutableStateOf("") }
    var isProbingManualIp by remember { mutableStateOf(false) }

    var selectedPdfUri by remember { mutableStateOf<Uri?>(null) }
    var selectedPdfName by remember { mutableStateOf<String?>(null) }
    var pdfPageCount by remember { mutableIntStateOf(0) }
    var previewPageIndex by remember { mutableIntStateOf(0) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }

    var paperSize by remember { mutableStateOf(PaperSize.LETTER) }
    var pageRangeText by remember { mutableStateOf("") }
    var copies by remember { mutableIntStateOf(1) }
    var fitMode by remember { mutableStateOf(FitMode.FIT_TO_MARGINS) }
    var autoRotateLandscape by remember { mutableStateOf(true) }
    var ditherMode by remember { mutableStateOf(DitherMode.FLOYD_STEINBERG) }
    var econoMode by remember { mutableStateOf(false) }
    var density by remember { mutableFloatStateOf(3f) }
    var showRawDeviceId by remember { mutableStateOf(false) }

    var isPrinting by remember { mutableStateOf(false) }
    var progressFraction by remember { mutableFloatStateOf(0f) }
    var progressLabel by remember { mutableStateOf("") }
    var bytesSent by remember { mutableLongStateOf(0L) }
    val cancelFlag = remember { AtomicBoolean(false) }

    fun startWifiScan() {
        val myGen = ++scanGeneration
        scanJob?.cancel()
        isScanningWifi = true
        hasScannedWifiOnce = true
        discoveredWifiPrinters = emptyList()
        onStatusUpdate(null, false)
        scanJob = scope.launch {
            try {
                val results = wifiPrinterManager.discoverPrinters { partial ->
                    if (myGen == scanGeneration) {
                        discoveredWifiPrinters = partial
                    }
                }
                if (myGen != scanGeneration) return@launch
                if (results.isEmpty()) {
                    onStatusUpdate(
                        "No Wi-Fi printers found on port 9100. Make sure the printer is on the same Wi-Fi, or enter its IP manually.",
                        true,
                    )
                } else {
                    onStatusUpdate(
                        "Found ${results.size} Wi-Fi printer${if (results.size == 1) "" else "s"}. Tap one to use for this session.",
                        false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (myGen == scanGeneration) {
                    onStatusUpdate("Wi-Fi scan failed: ${e.message}", true)
                }
            } finally {
                if (myGen == scanGeneration) {
                    isScanningWifi = false
                }
            }
        }
    }

    fun connectManualWifiPrinter() {
        if (isProbingManualIp) return
        isProbingManualIp = true
        onStatusUpdate(null, false)
        scope.launch {
            val res = wifiPrinterManager.probeManualPrinter(manualIpInput)
            isProbingManualIp = false
            if (res.isSuccess) {
                val printer = res.getOrThrow()
                selectedWifiPrinter = printer
                showManualIp = false
                manualIpInput = ""
                onStatusUpdate("Connected to ${printer.host}:${printer.port} for this session (not saved).", false)
            } else {
                onStatusUpdate(res.exceptionOrNull()?.message ?: "Could not connect to printer", true)
            }
        }
    }

    fun loadPdf(uri: Uri) {
        selectedPdfUri = uri
        previewPageIndex = 0
        pageRangeText = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val name = queryDisplayName(context, uri) ?: "Selected Document.pdf"
                    val count = context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        PdfRenderer(pfd).use { it.pageCount }
                    } ?: 0
                    Triple(name, count, null as String?)
                } catch (e: Exception) {
                    Triple(null, 0, "Could not open PDF: ${e.message}")
                }
            }
            if (result.third != null) {
                selectedPdfName = null
                pdfPageCount = 0
                previewBitmap = null
                onStatusUpdate(result.third, true)
            } else {
                selectedPdfName = result.first
                pdfPageCount = result.second
                onStatusUpdate("Loaded ${result.first} (${result.second} page${if (result.second == 1) "" else "s"})", false)
            }
        }
    }

    LaunchedEffect(incomingPdfUri) {
        if (incomingPdfUri != null) {
            loadPdf(incomingPdfUri)
            onConsumeIncomingUri()
        }
    }

    LaunchedEffect(selectedPdfUri, previewPageIndex, pdfPageCount) {
        val uri = selectedPdfUri
        if (uri == null || pdfPageCount <= 0) {
            previewBitmap = null
            return@LaunchedEffect
        }
        val safeIdx = previewPageIndex.coerceIn(0, pdfPageCount - 1)
        val bmp = withContext(Dispatchers.IO) {
            try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        renderer.openPage(safeIdx).use { page ->
                            val targetW = 720
                            val targetH = ((targetW.toFloat() / page.width) * page.height).roundToInt().coerceIn(200, 1400)
                            val b = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                            b.eraseColor(AndroidColor.WHITE)
                            page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            b
                        }
                    }
                }
            } catch (_: Exception) {
                null
            }
        }
        previewBitmap = bmp
    }

    val pdfPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: Exception) {
            }
            loadPdf(uri)
        }
    }

    val isPrinterReady = when (connectionMode) {
        ConnectionMode.USB -> usbPrinterInfo != null && usbPrinterInfo.hasPermission
        ConnectionMode.WIFI -> selectedWifiPrinter != null
    }

    fun startPrintJob(isTestPage: Boolean) {
        val useUsb = connectionMode == ConnectionMode.USB
        val usbInfo = usbPrinterInfo
        val wifiInfo = selectedWifiPrinter

        if (useUsb) {
            if (usbInfo == null) {
                onStatusUpdate("No USB printer found. Connect via USB-C or switch to Wi-Fi.", true)
                return
            }
            if (!usbInfo.hasPermission) {
                onRequestUsbPermission(usbInfo.device)
                return
            }
        } else {
            if (wifiInfo == null) {
                onStatusUpdate("Select a Wi-Fi printer first (tap Scan Wi-Fi).", true)
                return
            }
        }

        val pageIndices = if (isTestPage) {
            listOf(0)
        } else {
            val parsed = PdfPrintPipeline.parsePageRange(pageRangeText, pdfPageCount)
            if (parsed.isFailure) {
                onStatusUpdate(parsed.exceptionOrNull()?.message ?: "Invalid page range", true)
                return
            }
            parsed.getOrThrow()
        }

        val uri = selectedPdfUri
        if (!isTestPage && uri == null) {
            onStatusUpdate("Please choose a PDF file first.", true)
            return
        }

        val options = PrintOptions(
            paperSize = paperSize,
            copies = if (isTestPage) 1 else copies,
            ditherMode = ditherMode,
            fitMode = fitMode,
            autoRotateLandscape = autoRotateLandscape,
            econoMode = econoMode,
            density = density.roundToInt(),
            jobName = if (isTestPage) "M2020 Test Page" else (selectedPdfName ?: "Document.pdf"),
        )

        val targetName = if (useUsb) usbInfo!!.displayName else "${wifiInfo!!.displayName} (${wifiInfo.host})"
        val targetDeviceId = if (useUsb) usbInfo!!.ieee1284DeviceId else "WIFI:${wifiInfo!!.host}:${wifiInfo.port}"

        cancelFlag.set(false)
        isPrinting = true
        progressFraction = 0f
        bytesSent = 0L
        progressLabel = if (useUsb) "Opening USB printer connection…" else "Connecting to ${wifiInfo!!.host}:${wifiInfo.port}…"
        onStatusUpdate(null, false)

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    fun streamJob(outStream: OutputStream) {
                        if (isTestPage) {
                            PdfPrintPipeline.printTestPage(
                                options = options,
                                printerName = targetName,
                                deviceId = targetDeviceId,
                                outputStream = outStream,
                                isCancelled = { cancelFlag.get() },
                                onProgress = { p ->
                                    progressLabel = p.stage
                                    progressFraction = p.currentBand.toFloat() / p.totalBands.coerceAtLeast(1)
                                },
                            )
                        } else {
                            context.contentResolver.openFileDescriptor(uri!!, "r")?.use { pfd ->
                                PdfPrintPipeline.printPdf(
                                    pfd = pfd,
                                    pageIndices = pageIndices,
                                    options = options,
                                    outputStream = outStream,
                                    isCancelled = { cancelFlag.get() },
                                    onProgress = { p ->
                                        progressLabel = p.stage
                                        val pageBase = (p.currentPage - 1).toFloat() / p.totalPages.coerceAtLeast(1)
                                        val bandFrac = (p.currentBand.toFloat() / p.totalBands.coerceAtLeast(1)) / p.totalPages.coerceAtLeast(1)
                                        progressFraction = (pageBase + bandFrac).coerceIn(0f, 1f)
                                    },
                                )
                            } ?: throw IllegalStateException("Unable to open selected PDF file")
                        }
                        outStream.flush()
                    }

                    val totalBytes: Long = if (useUsb) {
                        usbPrinterManager.openSession(usbInfo!!.device).use { session ->
                            session.createOutputStream(
                                isCancelled = { cancelFlag.get() },
                                onBytesSent = { sent -> bytesSent = sent },
                            ).use { usbOut ->
                                streamJob(usbOut)
                                usbOut.totalBytesSent
                            }
                        }
                    } else {
                        wifiPrinterManager.openSession(wifiInfo!!).use { session ->
                            session.createOutputStream(
                                isCancelled = { cancelFlag.get() },
                                onBytesSent = { sent -> bytesSent = sent },
                            ).use { netOut ->
                                streamJob(netOut)
                                netOut.totalBytesSent
                            }
                        }
                    }

                    if (cancelFlag.get()) {
                        Pair("Print job cancelled.", true)
                    } else {
                        val kb = totalBytes / 1024.0
                        val label = if (isTestPage) "Test page" else "${pageIndices.size} page(s)"
                        val via = if (useUsb) "USB" else "Wi-Fi"
                        Pair("Sent $label (${"%.1f".format(kb)} KB) via $via to $targetName!", false)
                    }
                } catch (e: Exception) {
                    Pair("Print failed: ${e.message}", true)
                }
            }
            isPrinting = false
            onStatusUpdate(result.first, result.second)
            if (useUsb) onRefreshUsbPrinter()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("M2020 Print", fontWeight = FontWeight.SemiBold) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = Color.White,
                    actionIconContentColor = Color.White,
                ),
                actions = {
                    TextButton(
                        onClick = {
                            onRefreshUsbPrinter()
                            if (connectionMode == ConnectionMode.WIFI && selectedWifiPrinter == null && !isScanningWifi) {
                                startWifiScan()
                            }
                        },
                    ) {
                        Text("Refresh", color = Color.White)
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Status / Feedback Banner
            if (!statusMessage.isNullOrBlank()) {
                val bg = if (isErrorMessage) Color(0xFFFFEBEE) else Color(0xFFE8F5E9)
                val fg = if (isErrorMessage) Color(0xFFB71C1C) else Color(0xFF1B5E20)
                Surface(
                    color = bg,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, fg.copy(alpha = 0.3f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = statusMessage,
                        color = fg,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            // 1. Printer Connection Card (USB-C or Wi-Fi)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Printer",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        val (badgeText, badgeColor) = when (connectionMode) {
                            ConnectionMode.USB -> when {
                                usbPrinterInfo == null -> "USB Not Connected" to Color(0xFFC62828)
                                !usbPrinterInfo.hasPermission -> "Permission Needed" to Color(0xFFEF6C00)
                                else -> "Ready (USB)" to Color(0xFF2E7D32)
                            }
                            ConnectionMode.WIFI -> when {
                                selectedWifiPrinter != null -> "Ready (Wi-Fi)" to Color(0xFF2E7D32)
                                isScanningWifi -> "Scanning…" to Color(0xFF1565C0)
                                else -> "No Wi-Fi Printer" to Color(0xFF546E7A)
                            }
                        }
                        Surface(
                            color = badgeColor.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(20.dp),
                        ) {
                            Text(
                                text = badgeText,
                                color = badgeColor,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }

                    // Mode Switcher Chips (USB-C / Wi-Fi)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        FilterChip(
                            selected = connectionMode == ConnectionMode.USB,
                            onClick = {
                                connectionMode = ConnectionMode.USB
                                userPinnedMode = true
                                onRefreshUsbPrinter()
                            },
                            enabled = !isPrinting,
                            label = {
                                Text(if (usbPrinterInfo != null) "USB-C (Detected)" else "USB-C")
                            },
                        )
                        FilterChip(
                            selected = connectionMode == ConnectionMode.WIFI,
                            onClick = {
                                connectionMode = ConnectionMode.WIFI
                                userPinnedMode = true
                            },
                            enabled = !isPrinting,
                            label = { Text("Wi-Fi (Port 9100)") },
                        )
                    }

                    if (connectionMode == ConnectionMode.USB) {
                        // --- USB-C SECTION ---
                        if (usbPrinterInfo == null) {
                            Text(
                                text = "No USB printer detected. Plug in your Samsung M2020 via USB-C, or switch to Wi-Fi above.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFF546E7A),
                            )
                        } else {
                            Text(
                                text = usbPrinterInfo.displayName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "USB ${usbPrinterInfo.vendorIdHex}:${usbPrinterInfo.productIdHex}" +
                                    (usbPrinterInfo.portStatusSummary?.let { " • $it" } ?: ""),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF546E7A),
                            )

                            if (!usbPrinterInfo.ieee1284DeviceId.isNullOrBlank()) {
                                TextButton(
                                    onClick = { showRawDeviceId = !showRawDeviceId },
                                    modifier = Modifier.padding(0.dp),
                                ) {
                                    Text(if (showRawDeviceId) "Hide Device ID" else "Show IEEE 1284 Device ID")
                                }
                                if (showRawDeviceId) {
                                    Text(
                                        text = usbPrinterInfo.ieee1284DeviceId,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = Color(0xFF37474F),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(Color(0xFFF1F3F5))
                                            .padding(8.dp),
                                    )
                                }
                            }

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                if (!usbPrinterInfo.hasPermission) {
                                    Button(
                                        onClick = { onRequestUsbPermission(usbPrinterInfo.device) },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text("Grant USB Permission")
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { startPrintJob(isTestPage = true) },
                                        enabled = !isPrinting,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text("Print Test Page")
                                    }
                                }
                            }
                        }
                    } else {
                        // --- WI-FI SECTION (strictly ephemeral, nothing saved) ---
                        val activeWifi = selectedWifiPrinter
                        if (activeWifi != null) {
                            Text(
                                text = activeWifi.displayName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "${activeWifi.host}:${activeWifi.port} • ${activeWifi.discoverySource}",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF546E7A),
                            )
                            Text(
                                text = "Temporary session only — IP is not saved.",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF78909C),
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                OutlinedButton(
                                    onClick = { startPrintJob(isTestPage = true) },
                                    enabled = !isPrinting,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("Print Test Page")
                                }
                                OutlinedButton(
                                    onClick = {
                                        selectedWifiPrinter = null
                                        onStatusUpdate("Cleared Wi-Fi printer from session.", false)
                                    },
                                    enabled = !isPrinting,
                                ) {
                                    Text("Clear")
                                }
                            }
                        } else {
                            Text(
                                text = "Find a Samsung M2020W (or port-9100 printer) on your current Wi-Fi. Printer IPs are never saved.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFF546E7A),
                            )

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Button(
                                    onClick = { startWifiScan() },
                                    enabled = !isScanningWifi && !isPrinting,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    if (isScanningWifi) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp,
                                            color = Color.White,
                                        )
                                        Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                                        Text("Scanning Wi-Fi…")
                                    } else {
                                        Text(if (hasScannedWifiOnce) "Rescan Wi-Fi" else "Scan Wi-Fi Printers")
                                    }
                                }
                                OutlinedButton(
                                    onClick = { showManualIp = !showManualIp },
                                    enabled = !isPrinting,
                                ) {
                                    Text(if (showManualIp) "Hide IP" else "Enter IP")
                                }
                            }

                            if (showManualIp) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    OutlinedTextField(
                                        value = manualIpInput,
                                        onValueChange = { manualIpInput = it },
                                        enabled = !isProbingManualIp && !isPrinting,
                                        label = { Text("Printer IP (e.g. 192.168.0.50)") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Button(
                                        onClick = { connectManualWifiPrinter() },
                                        enabled = !isProbingManualIp && manualIpInput.isNotBlank(),
                                    ) {
                                        Text(if (isProbingManualIp) "…" else "Use")
                                    }
                                }
                            }

                            if (discoveredWifiPrinters.isNotEmpty()) {
                                HorizontalDivider()
                                Text(
                                    text = "Discovered on Wi-Fi (tap to select):",
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    discoveredWifiPrinters.forEach { printer ->
                                        Surface(
                                            color = Color(0xFFF4F7FB),
                                            shape = RoundedCornerShape(8.dp),
                                            border = BorderStroke(1.dp, Color(0xFFD0DCEB)),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable(enabled = !isPrinting) {
                                                    scanGeneration++
                                                    scanJob?.cancel()
                                                    isScanningWifi = false
                                                    selectedWifiPrinter = printer
                                                    onStatusUpdate(
                                                        "Selected ${printer.displayName} (${printer.host}) for this session.",
                                                        false,
                                                    )
                                                },
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(12.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = printer.displayName,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                    )
                                                    Text(
                                                        text = "${printer.host}:${printer.port} • ${printer.discoverySource}",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = Color(0xFF546E7A),
                                                    )
                                                }
                                                Text(
                                                    text = "Select",
                                                    color = MaterialTheme.colorScheme.primary,
                                                    style = MaterialTheme.typography.labelLarge,
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. PDF Document Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "PDF Document",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Button(
                            onClick = { pdfPicker.launch(arrayOf("application/pdf")) },
                            enabled = !isPrinting,
                        ) {
                            Text(if (selectedPdfUri == null) "Pick PDF" else "Change PDF")
                        }
                    }

                    if (selectedPdfUri == null) {
                        Text(
                            text = "Tap Pick PDF, or share/open any PDF from Files, Chrome, or Gmail directly into M2020 Print.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF546E7A),
                        )
                    } else {
                        Text(
                            text = selectedPdfName ?: "Selected PDF",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "$pdfPageCount page${if (pdfPageCount == 1) "" else "s"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF546E7A),
                        )

                        previewBitmap?.let { bmp ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFFECEFF1))
                                    .padding(8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "PDF preview",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxWidth(0.75f)
                                        .aspectRatio(bmp.width.toFloat() / bmp.height.coerceAtLeast(1)),
                                )
                            }
                        }

                        if (pdfPageCount > 1) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedButton(
                                    onClick = { if (previewPageIndex > 0) previewPageIndex-- },
                                    enabled = previewPageIndex > 0,
                                ) {
                                    Text("< Prev")
                                }
                                Text(
                                    text = "Page ${previewPageIndex + 1} / $pdfPageCount",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                OutlinedButton(
                                    onClick = { if (previewPageIndex < pdfPageCount - 1) previewPageIndex++ },
                                    enabled = previewPageIndex < pdfPageCount - 1,
                                ) {
                                    Text("Next >")
                                }
                            }
                        }
                    }
                }
            }

            // 3. Print Settings Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Print Settings",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )

                    Text("Paper Size", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(PaperSize.LETTER, PaperSize.A4, PaperSize.LEGAL, PaperSize.A5).forEach { size ->
                            FilterChip(
                                selected = paperSize == size,
                                onClick = { paperSize = size },
                                enabled = !isPrinting,
                                label = { Text(size.name) },
                            )
                        }
                    }

                    if (pdfPageCount > 1) {
                        OutlinedTextField(
                            value = pageRangeText,
                            onValueChange = { pageRangeText = it },
                            enabled = !isPrinting,
                            label = { Text("Pages (leave blank for all 1-$pdfPageCount)") },
                            placeholder = { Text("e.g. 1-3, 5") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Copies", style = MaterialTheme.typography.bodyLarge)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                onClick = { if (copies > 1) copies-- },
                                enabled = !isPrinting && copies > 1,
                            ) { Text("-") }
                            Text(
                                text = copies.toString(),
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                            OutlinedButton(
                                onClick = { if (copies < 20) copies++ },
                                enabled = !isPrinting && copies < 20,
                            ) { Text("+") }
                        }
                    }

                    HorizontalDivider()

                    Text("Scaling & Quality", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FitMode.entries.forEach { mode ->
                            FilterChip(
                                selected = fitMode == mode,
                                onClick = { fitMode = mode },
                                enabled = !isPrinting,
                                label = { Text(mode.displayName) },
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        DitherMode.entries.forEach { mode ->
                            FilterChip(
                                selected = ditherMode == mode,
                                onClick = { ditherMode = mode },
                                enabled = !isPrinting,
                                label = { Text(mode.displayName) },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Auto-rotate landscape pages", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = autoRotateLandscape,
                            onCheckedChange = { autoRotateLandscape = it },
                            enabled = !isPrinting,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Toner Saver (EconoMode)", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = econoMode,
                            onCheckedChange = { econoMode = it },
                            enabled = !isPrinting,
                        )
                    }

                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Print Density", style = MaterialTheme.typography.bodyMedium)
                            Text("${density.roundToInt()} / 5", fontWeight = FontWeight.SemiBold)
                        }
                        Slider(
                            value = density,
                            onValueChange = { density = it },
                            valueRange = 1f..5f,
                            steps = 3,
                            enabled = !isPrinting,
                        )
                    }
                }
            }

            // 4. Progress & Print Action
            if (isPrinting) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFE3F2FD)),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(progressLabel, fontWeight = FontWeight.SemiBold)
                        LinearProgressIndicator(
                            progress = { progressFraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val transportLabel = if (connectionMode == ConnectionMode.USB) "USB" else "Wi-Fi"
                            Text(
                                text = "$transportLabel sent: ${"%.1f".format(bytesSent / 1024.0)} KB",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            TextButton(
                                onClick = { cancelFlag.set(true) },
                                colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFC62828)),
                            ) {
                                Text("Cancel")
                            }
                        }
                    }
                }
            } else {
                Button(
                    onClick = { startPrintJob(isTestPage = false) },
                    enabled = isPrinterReady && selectedPdfUri != null && pdfPageCount > 0,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    val label = when {
                        selectedPdfUri == null -> "Select a PDF to Print"
                        connectionMode == ConnectionMode.USB -> "Print PDF via USB"
                        else -> "Print PDF via Wi-Fi"
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) return cursor.getString(idx)
        }
    }
    return uri.lastPathSegment
}
