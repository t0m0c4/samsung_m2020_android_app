package com.samsungm2020.usbprint.wifi

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ephemeral in-memory descriptor for a discovered or manually entered Wi-Fi printer.
 * Never persisted to disk, SharedPreferences, or backup.
 */
data class WifiPrinterInfo(
    val host: String,
    val port: Int = DEFAULT_RAW_PORT,
    val displayName: String,
    val discoverySource: String,
    val modelDetails: String? = null,
) {
    companion object {
        const val DEFAULT_RAW_PORT = 9100
    }
}

class WifiPrinterSession(
    private val socket: Socket,
) : AutoCloseable {

    fun createOutputStream(
        isCancelled: () -> Boolean = { false },
        onBytesSent: (Long) -> Unit = {},
    ): CountingNetworkOutputStream {
        return CountingNetworkOutputStream(
            delegate = BufferedOutputStream(socket.getOutputStream(), 16384),
            isCancelled = isCancelled,
            onBytesSent = onBytesSent,
        )
    }

    override fun close() {
        try {
            if (!socket.isClosed && !socket.isOutputShutdown) {
                socket.shutdownOutput()
            }
        } catch (_: Exception) {
        }
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}

class CountingNetworkOutputStream(
    private val delegate: OutputStream,
    private val isCancelled: () -> Boolean,
    private val onBytesSent: (Long) -> Unit,
) : OutputStream() {

    var totalBytesSent: Long = 0L
        private set

    override fun write(b: Int) {
        if (isCancelled()) throw IOException("Print job cancelled")
        delegate.write(b)
        totalBytesSent++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (isCancelled()) throw IOException("Print job cancelled")
        delegate.write(b, off, len)
        totalBytesSent += len
        onBytesSent(totalBytesSent)
    }

    override fun flush() {
        if (isCancelled()) throw IOException("Print job cancelled")
        delegate.flush()
        onBytesSent(totalBytesSent)
    }

    override fun close() {
        try {
            delegate.flush()
        } catch (_: Exception) {
        }
    }
}

class WifiPrinterManager(private val context: Context) {

    companion object {
        private val MDNS_SERVICE_TYPES = listOf(
            "_pdl-datastream._tcp.",
            "_printer._tcp.",
            "_ipp._tcp.",
        )

        /**
         * Parses a user-entered "host" or "host:port" string.
         * Defaults to port 9100 when port is omitted.
         */
        fun parseHostAndPort(input: String): Result<Pair<String, Int>> {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) {
                return Result.failure(IllegalArgumentException("Enter a printer IP address or hostname"))
            }
            val colonIdx = trimmed.lastIndexOf(':')
            val host: String
            val port: Int
            if (colonIdx > 0 && trimmed.indexOf(':') == colonIdx) {
                host = trimmed.substring(0, colonIdx).trim()
                val parsedPort = trimmed.substring(colonIdx + 1).trim().toIntOrNull()
                    ?: return Result.failure(IllegalArgumentException("Invalid port number"))
                if (parsedPort !in 1..65535) {
                    return Result.failure(IllegalArgumentException("Port must be between 1 and 65535"))
                }
                port = parsedPort
            } else {
                host = trimmed
                port = WifiPrinterInfo.DEFAULT_RAW_PORT
            }
            if (host.isEmpty() || host.any { it.isWhitespace() }) {
                return Result.failure(IllegalArgumentException("Invalid host address"))
            }
            return Result.success(host to port)
        }

        /**
         * Merges a newly found printer entry into an existing map keyed by host IP.
         * Prefers rich mDNS entries (with model names) over generic port-scan entries.
         */
        internal fun mergeCandidate(
            existing: WifiPrinterInfo?,
            incoming: WifiPrinterInfo,
        ): WifiPrinterInfo {
            if (existing == null) return incoming
            val existingIsMdns = existing.discoverySource.startsWith("mDNS")
            val incomingIsMdns = incoming.discoverySource.startsWith("mDNS")
            return when {
                incomingIsMdns && !existingIsMdns -> incoming
                existingIsMdns && !incomingIsMdns -> existing
                incoming.discoverySource == "mDNS (Raw 9100)" -> incoming
                else -> existing
            }
        }
    }

    /**
     * Discovers Wi-Fi printers on the local network using both:
     * 1. Android NsdManager (mDNS / Bonjour) for `_pdl-datastream._tcp`, `_printer._tcp`, `_ipp._tcp`
     * 2. Fast parallel `/24` subnet TCP port 9100 sweep as a fallback when mDNS is disabled
     *
     * Emits deduplicated lists via [onUpdate] as printers are discovered.
     * Holds no persistent state.
     */
    suspend fun discoverPrinters(
        durationMs: Long = 2800L,
        onUpdate: (List<WifiPrinterInfo>) -> Unit,
    ): List<WifiPrinterInfo> = withContext(Dispatchers.IO) {
        val found = ConcurrentHashMap<String, WifiPrinterInfo>()
        val mainHandler = Handler(Looper.getMainLooper())

        fun emitSnapshot() {
            val sorted = found.values.sortedWith(
                compareByDescending<WifiPrinterInfo> {
                    it.displayName.contains("2020", ignoreCase = true) ||
                        it.displayName.contains("Samsung", ignoreCase = true)
                }.thenByDescending {
                    it.discoverySource.startsWith("mDNS")
                }.thenBy { it.host }
            )
            mainHandler.post { onUpdate(sorted) }
        }

        fun record(candidate: WifiPrinterInfo) {
            found.compute(candidate.host) { _, existing ->
                mergeCandidate(existing, candidate)
            }
            emitSnapshot()
        }

        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = try {
            wifiManager?.createMulticastLock("M2020WifiScan")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }

        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        val activeListeners = mutableListOf<NsdManager.DiscoveryListener>()
        val activeInfoCallbacks = mutableListOf<Any>()
        val scanActive = AtomicBoolean(true)
        // Non-terminating executor so late async NsdManager callbacks (e.g. onServiceInfoCallbackUnregistered)
        // can never throw RejectedExecutionException on ConnectivityThread.
        val callbackExecutor = Executor { runnable ->
            try {
                runnable.run()
            } catch (_: Throwable) {
            }
        }

        try {
            coroutineScope {
                val scanScope = this
                // 1. Start mDNS discovery across printer service types
                if (nsdManager != null) {
                    for (serviceType in MDNS_SERVICE_TYPES) {
                        val listener = object : NsdManager.DiscoveryListener {
                            override fun onStartDiscoveryFailed(type: String, errorCode: Int) = Unit
                            override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit
                            override fun onDiscoveryStarted(type: String) = Unit
                            override fun onDiscoveryStopped(type: String) = Unit
                            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

                            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                                if (!scanActive.get()) return
                                try {
                                    resolveMdnsService(
                                        nsdManager = nsdManager,
                                        serviceInfo = serviceInfo,
                                        callbackExecutor = callbackExecutor,
                                        activeInfoCallbacks = activeInfoCallbacks,
                                        scanActive = scanActive,
                                    ) { resolvedHost, resolvedPort, name, details ->
                                        if (!scanActive.get()) return@resolveMdnsService
                                        try {
                                            scanScope.launch {
                                                val rawPort = if (serviceType == "_pdl-datastream._tcp." && resolvedPort > 0) {
                                                    resolvedPort
                                                } else {
                                                    WifiPrinterInfo.DEFAULT_RAW_PORT
                                                }
                                                val rawOpen = if (serviceType == "_pdl-datastream._tcp.") {
                                                    true
                                                } else {
                                                    isTcpPortOpen(resolvedHost, rawPort, timeoutMs = 400)
                                                }
                                                if (rawOpen && scanActive.get()) {
                                                    val source = if (serviceType == "_pdl-datastream._tcp.") {
                                                        "mDNS (Raw $rawPort)"
                                                    } else {
                                                        "mDNS + Port $rawPort"
                                                    }
                                                    record(
                                                        WifiPrinterInfo(
                                                            host = resolvedHost,
                                                            port = rawPort,
                                                            displayName = name.ifBlank { "Network Printer ($resolvedHost)" },
                                                            discoverySource = source,
                                                            modelDetails = details,
                                                        )
                                                    )
                                                }
                                            }
                                        } catch (_: Throwable) {
                                        }
                                    }
                                } catch (_: Throwable) {
                                }
                            }
                        }
                        try {
                            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                            activeListeners.add(listener)
                        } catch (_: Exception) {
                        }
                    }
                }

                // 2. Parallel /24 local subnet port 9100 sweep
                val subnetJob = launch {
                    val localIp = findLocalIpv4Address() ?: return@launch
                    val prefix = localIp.substringBeforeLast('.')
                    val selfOctet = localIp.substringAfterLast('.').toIntOrNull() ?: -1
                    val semaphore = Semaphore(64)

                    coroutineScope {
                        for (octet in 1..254) {
                            if (octet == selfOctet) continue
                            val candidateHost = "$prefix.$octet"
                            launch {
                                semaphore.withPermit {
                                    if (scanActive.get() && isTcpPortOpen(candidateHost, WifiPrinterInfo.DEFAULT_RAW_PORT, timeoutMs = 350)) {
                                        record(
                                            WifiPrinterInfo(
                                                host = candidateHost,
                                                port = WifiPrinterInfo.DEFAULT_RAW_PORT,
                                                displayName = "Network Printer ($candidateHost)",
                                                discoverySource = "Port 9100 Scan",
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                delay(durationMs)
                withTimeoutOrNull(1500L) {
                    subnetJob.join()
                }
                subnetJob.cancel()
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            scanActive.set(false)
            if (nsdManager != null) {
                for (listener in activeListeners) {
                    try {
                        nsdManager.stopServiceDiscovery(listener)
                    } catch (_: Exception) {
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val callbacksCopy = synchronized(activeInfoCallbacks) { activeInfoCallbacks.toList() }
                    for (cb in callbacksCopy) {
                        try {
                            nsdManager.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            try {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            } catch (_: Exception) {
            }
        }

        val finalList = found.values.sortedWith(
            compareByDescending<WifiPrinterInfo> {
                it.displayName.contains("2020", ignoreCase = true) ||
                    it.displayName.contains("Samsung", ignoreCase = true)
            }.thenByDescending {
                it.discoverySource.startsWith("mDNS")
            }.thenBy { it.host }
        )
        mainHandler.post { onUpdate(finalList) }
        finalList
    }

    /**
     * Verifies a manually entered host:port accepts TCP connections (raw print port 9100).
     */
    suspend fun probeManualPrinter(input: String): Result<WifiPrinterInfo> = withContext(Dispatchers.IO) {
        val parsed = parseHostAndPort(input)
        if (parsed.isFailure) {
            return@withContext Result.failure(parsed.exceptionOrNull()!!)
        }
        val (host, port) = parsed.getOrThrow()
        if (!isTcpPortOpen(host, port, timeoutMs = 2500)) {
            return@withContext Result.failure(
                IOException("Cannot reach $host:$port. Check that the printer is on the same Wi-Fi and port $port is open.")
            )
        }
        Result.success(
            WifiPrinterInfo(
                host = host,
                port = port,
                displayName = "Wi-Fi Printer ($host)",
                discoverySource = "Manual",
            )
        )
    }

    /**
     * Opens a raw TCP socket session to the selected Wi-Fi printer for streaming QPDL v3 data.
     */
    fun openSession(printer: WifiPrinterInfo): WifiPrinterSession {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(printer.host, printer.port), 10_000)
            socket.tcpNoDelay = true
            socket.soTimeout = 30_000
            return WifiPrinterSession(socket)
        } catch (e: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            throw IOException("Failed to connect to ${printer.host}:${printer.port}: ${e.message}", e)
        }
    }

    private fun resolveMdnsService(
        nsdManager: NsdManager,
        serviceInfo: NsdServiceInfo,
        callbackExecutor: Executor,
        activeInfoCallbacks: MutableList<Any>,
        scanActive: AtomicBoolean,
        onResolved: (host: String, port: Int, name: String, details: String?) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cb = object : NsdManager.ServiceInfoCallback {
                private var delivered = false
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                override fun onServiceLost() = Unit
                override fun onServiceInfoCallbackUnregistered() = Unit
                override fun onServiceUpdated(updated: NsdServiceInfo) {
                    if (delivered || !scanActive.get()) return
                    val ipv4 = updated.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress ?: return
                    delivered = true
                    val details = extractTxtDetails(updated)
                    val display = updated.serviceName.ifBlank { details ?: "Network Printer" }
                    onResolved(ipv4, updated.port, display, details)
                }
            }
            try {
                synchronized(activeInfoCallbacks) {
                    activeInfoCallbacks.add(cb)
                }
                nsdManager.registerServiceInfoCallback(serviceInfo, callbackExecutor, cb)
            } catch (_: Exception) {
            }
        } else {
            @Suppress("DEPRECATION")
            try {
                nsdManager.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            if (!scanActive.get()) return
                            val ipv4 = resolved.host?.takeIf { it is Inet4Address }?.hostAddress ?: return
                            val details = extractTxtDetails(resolved)
                            val display = resolved.serviceName.ifBlank { details ?: "Network Printer" }
                            onResolved(ipv4, resolved.port, display, details)
                        }
                    },
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun extractTxtDetails(info: NsdServiceInfo): String? {
        val attrs = info.attributes ?: return null
        val ty = attrs["ty"]?.let { String(it, Charsets.UTF_8).trim() }?.takeIf { it.isNotEmpty() }
        val mdl = attrs["usb_MDL"]?.let { String(it, Charsets.UTF_8).trim() }?.takeIf { it.isNotEmpty() }
        val mfg = attrs["usb_MFG"]?.let { String(it, Charsets.UTF_8).trim() }?.takeIf { it.isNotEmpty() }
        val product = attrs["product"]?.let { String(it, Charsets.UTF_8).trim('(', ')', ' ') }?.takeIf { it.isNotEmpty() }
        return listOfNotNull(
            ty,
            if (mfg != null && mdl != null) "$mfg $mdl" else mdl,
            product,
        ).distinct().firstOrNull()
    }

    private fun isTcpPortOpen(host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun findLocalIpv4Address(): String? {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        // Prefer wlan* / wifi interfaces first
        val sorted = interfaces.sortedByDescending { it.name.startsWith("wlan") }
        for (iface in sorted) {
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            for (addr in iface.inetAddresses.toList()) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                    return addr.hostAddress
                }
            }
        }
        return null
    }
}
