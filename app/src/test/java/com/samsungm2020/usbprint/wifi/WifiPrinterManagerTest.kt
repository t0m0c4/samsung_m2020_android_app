package com.samsungm2020.usbprint.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiPrinterManagerTest {

    @Test
    fun parseHostWithoutPortDefaultsTo9100() {
        val res = WifiPrinterManager.parseHostAndPort("192.168.0.42")
        assertTrue(res.isSuccess)
        assertEquals("192.168.0.42" to 9100, res.getOrThrow())
    }

    @Test
    fun parseHostWithCustomPort() {
        val res = WifiPrinterManager.parseHostAndPort("192.168.0.42:9101")
        assertTrue(res.isSuccess)
        assertEquals("192.168.0.42" to 9101, res.getOrThrow())
    }

    @Test
    fun parseInvalidInputsFail() {
        assertTrue(WifiPrinterManager.parseHostAndPort("").isFailure)
        assertTrue(WifiPrinterManager.parseHostAndPort("192.168.0.42:99999").isFailure)
        assertTrue(WifiPrinterManager.parseHostAndPort("192.168.0.42:abc").isFailure)
    }

    @Test
    fun mergePrefersMdnsNameOverGenericPortScan() {
        val scan = WifiPrinterInfo(
            host = "192.168.0.50",
            port = 9100,
            displayName = "Network Printer (192.168.0.50)",
            discoverySource = "Port 9100 Scan",
        )
        val mdns = WifiPrinterInfo(
            host = "192.168.0.50",
            port = 9100,
            displayName = "Samsung M2020 Series",
            discoverySource = "mDNS (Raw 9100)",
        )
        assertEquals("Samsung M2020 Series", WifiPrinterManager.mergeCandidate(scan, mdns).displayName)
        assertEquals("Samsung M2020 Series", WifiPrinterManager.mergeCandidate(mdns, scan).displayName)
    }
}
