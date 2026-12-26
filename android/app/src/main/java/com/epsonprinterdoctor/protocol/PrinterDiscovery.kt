package com.epsonprinterdoctor.protocol

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import kotlin.coroutines.resume

data class DiscoveredUsbPrinter(
    val device: UsbDevice,
    val productName: String,
    val detectedModel: String?,
    val hasPermission: Boolean
)

data class DiscoveredNetworkPrinter(
    val ip: String,
    val name: String,
    val detectedModel: String?,
    val source: String
)

/**
 * Discovers Epson printers over USB OTG (`UsbManager`) and Wi-Fi (NSD/mDNS + subnet port/SNMP scan).
 *
 * Automatically binds Wi-Fi sockets to the active `TRANSPORT_WIFI` [Network] when present so
 * Epson Wi-Fi Direct hotspots and offline routers work even while Mobile Data is active.
 */
class PrinterDiscovery(
    private val context: Context,
    private val modelDatabase: ModelDatabase
) {
    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    @Suppress("DEPRECATION")
    fun findActiveWifiNetwork(): Network? {
        val cm = connectivityManager ?: return null
        return try {
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun wifiSocketBinder(): ((DatagramSocket) -> Unit)? {
        val wifiNet = findActiveWifiNetwork() ?: return null
        return { sock ->
            try {
                wifiNet.bindSocket(sock)
            } catch (_: Exception) {
            }
        }
    }

    fun findUsbEpsonPrinters(): List<DiscoveredUsbPrinter> {
        val mgr = usbManager ?: return emptyList()
        return mgr.deviceList.values
            .filter { it.vendorId == AndroidUsbTransport.EPSON_VID }
            .map { dev ->
                val hasPerm = mgr.hasPermission(dev)
                val rawName = dev.productName?.takeIf { it.isNotBlank() }
                    ?: dev.deviceName
                    ?: "EPSON USB"
                var model = modelDatabase.canonicalModel(rawName)
                    ?: modelDatabase.findByUsbProductId(dev.productId)
                var displayName = rawName
                if (model == null && hasPerm) {
                    val devId = AndroidUsbTransport.readIeee1284DeviceId(mgr, dev)
                    if (!devId.isNullOrBlank()) {
                        val mdlMatch = Regex("MDL:([^;]+)").find(devId)?.groupValues?.getOrNull(1)?.trim()
                        if (!mdlMatch.isNullOrBlank()) {
                            displayName = mdlMatch
                            model = modelDatabase.canonicalModel(mdlMatch)
                        }
                        if (model == null) {
                            model = modelDatabase.canonicalModel(devId)
                        }
                    }
                }
                DiscoveredUsbPrinter(
                    device = dev,
                    productName = displayName,
                    detectedModel = model,
                    hasPermission = hasPerm
                )
            }
    }

    fun querySnmpPrinterName(ip: String, timeoutMs: Int = 1200): String? {
        val client = SnmpClient(
            host = ip,
            timeoutMs = timeoutMs,
            retries = 1,
            bindSocket = wifiSocketBinder()
        )
        val oids = listOf(
            "1.3.6.1.2.1.25.3.2.1.3.1",          // hrDeviceDescr (Model)
            "1.3.6.1.4.1.1248.1.2.2.1.1.1.2.1",  // Epson Printer Name
            "1.3.6.1.2.1.1.1.0"                  // sysDescr
        )
        for (oid in oids) {
            try {
                val value = client.get(oid)
                if (value is SnmpClient.SnmpValue.OctetString) {
                    val str = String(value.bytes, Charsets.UTF_8).trim('\u0000', ' ')
                    if (str.isNotBlank()) return str
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    suspend fun scanWifiPrinters(
        onProgress: (String) -> Unit = {}
    ): List<DiscoveredNetworkPrinter> = withContext(Dispatchers.IO) {
        val found = linkedMapOf<String, DiscoveredNetworkPrinter>()
        val wifiNet = findActiveWifiNetwork()

        // 1. Quick mDNS / NSD browse (serialized resolveService to avoid FAILURE_ALREADY_ACTIVE)
        onProgress("Checking mDNS / Bonjour printers…")
        val nsdIps = browseNsdPrinters(durationMs = 2000L)
        for ((ip, serviceName) in nsdIps) {
            val snmpName = querySnmpPrinterName(ip) ?: serviceName
            val model = modelDatabase.canonicalModel(snmpName)
                ?: modelDatabase.canonicalModel(serviceName)
            found[ip] = DiscoveredNetworkPrinter(ip, snmpName, model, "mDNS")
        }

        // 2. Check Epson Wi-Fi Direct default gateway (192.168.223.1) immediately if reachable
        val localIps = getLocalIpv4Addresses(wifiNet)
        if (localIps.any { it.startsWith("192.168.223.") } && !found.containsKey("192.168.223.1")) {
            onProgress("Probing Epson Wi-Fi Direct (192.168.223.1)…")
            if (hasOpenPrinterPort("192.168.223.1", wifiNet)) {
                val snmpName = querySnmpPrinterName("192.168.223.1") ?: "Epson Wi-Fi Direct"
                found["192.168.223.1"] = DiscoveredNetworkPrinter(
                    ip = "192.168.223.1",
                    name = snmpName,
                    detectedModel = modelDatabase.canonicalModel(snmpName),
                    source = "Wi-Fi Direct"
                )
            }
        }

        if (localIps.isEmpty()) {
            onProgress("No local Wi-Fi IPv4 interface detected.")
            return@withContext found.values.toList()
        }

        // 3. Parallel /24 subnet scan on common printer ports (9100, 515, 631)
        val semaphore = Semaphore(48)
        for (localIp in localIps) {
            val prefix = localIp.substringBeforeLast('.') + "."
            onProgress("Scanning ${prefix}1–254 for printers…")
            val candidates = coroutineScope {
                (1..254).map { host ->
                    val ip = "$prefix$host"
                    async {
                        if (ip == localIp || found.containsKey(ip)) return@async null
                        semaphore.withPermit {
                            if (hasOpenPrinterPort(ip, wifiNet)) ip else null
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            for (ip in candidates) {
                val snmpName = querySnmpPrinterName(ip) ?: "Printer at $ip"
                val model = modelDatabase.canonicalModel(snmpName)
                found[ip] = DiscoveredNetworkPrinter(ip, snmpName, model, "SNMP")
            }
        }

        found.values.sortedWith(
            compareByDescending<DiscoveredNetworkPrinter> {
                it.name.contains("EPSON", ignoreCase = true) || it.detectedModel != null
            }.thenBy { it.ip }
        )
    }

    private fun hasOpenPrinterPort(ip: String, wifiNet: Network?): Boolean {
        for (port in PRINTER_PORTS) {
            try {
                val sock = wifiNet?.socketFactory?.createSocket() ?: Socket()
                sock.use { s ->
                    s.connect(InetSocketAddress(ip, port), 350)
                    return true
                }
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun getLocalIpv4Addresses(wifiNet: Network?): List<String> {
        val out = mutableListOf<String>()
        // Prefer Wi-Fi LinkProperties first so Cellular IPs are not scanned
        if (wifiNet != null && connectivityManager != null) {
            try {
                val props = connectivityManager.getLinkProperties(wifiNet)
                for (la in props?.linkAddresses ?: emptyList()) {
                    val addr = la.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("127.") && !ip.startsWith("169.254.") && ip !in out) {
                            out.add(ip)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        if (out.isNotEmpty()) return out

        try {
            val ifaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val n = iface.name.lowercase()
                // Skip cellular interfaces (rmnet, ccmni, pdp)
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp")) continue
                for (addr in Collections.list(iface.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("127.") && !ip.startsWith("169.254.") && ip !in out) {
                            out.add(ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    @Suppress("DEPRECATION")
    private suspend fun browseNsdPrinters(durationMs: Long): Map<String, String> {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return emptyMap()
        val foundServices = Collections.synchronizedList(mutableListOf<NsdServiceInfo>())
        val listeners = mutableListOf<NsdManager.DiscoveryListener>()
        val serviceTypes = listOf("_pdl-datastream._tcp.", "_ipp._tcp.")

        for (type in serviceTypes) {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                override fun onDiscoveryStarted(serviceType: String?) {}
                override fun onDiscoveryStopped(serviceType: String?) {}
                override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    foundServices.add(serviceInfo)
                }
            }
            try {
                nsdManager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
                listeners.add(listener)
            } catch (_: Exception) {
            }
        }

        delay(durationMs)
        for (l in listeners) {
            try {
                nsdManager.stopServiceDiscovery(l)
            } catch (_: Exception) {
            }
        }

        // Resolve discovered services serially under a Mutex to avoid NsdManager.FAILURE_ALREADY_ACTIVE
        val resolveMutex = Mutex()
        val resolved = linkedMapOf<String, String>()
        val uniqueServices = foundServices.distinctBy { "${it.serviceName}|${it.serviceType}" }
        for (svc in uniqueServices) {
            val info = resolveMutex.withLock {
                withTimeoutOrNull(1200L) {
                    suspendCancellableCoroutine<NsdServiceInfo?> { cont ->
                        try {
                            nsdManager.resolveService(svc, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                                    if (cont.isActive) cont.resume(null)
                                }
                                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                                    if (cont.isActive) cont.resume(serviceInfo)
                                }
                            })
                        } catch (_: Exception) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }
            }
            val host = info?.host?.hostAddress
            if (!host.isNullOrBlank()) {
                resolved[host] = info.serviceName ?: "Network Printer"
            }
        }
        return resolved
    }

    companion object {
        private val PRINTER_PORTS = listOf(9100, 515, 631)
    }
}
