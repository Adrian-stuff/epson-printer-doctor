package com.epsonprinterdoctor.protocol

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Network
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

enum class PrintTransportPreference {
    AUTO, LPR_515, RAW_9100
}

/**
 * Sends raw ESC/P-2 maintenance and raster print streams to an Epson printer over:
 *  - Wi-Fi LPR (RFC 1179, TCP port 515 — matching `epson_print_conf.py` / `pyprintlpr`)
 *  - Wi-Fi RAW AppSocket (TCP port 9100)
 *  - USB OTG Printer Class (`0x07`) Bulk OUT endpoint
 */
object PrintJobSender {

    fun sendOverWifi(
        host: String,
        data: ByteArray,
        jobName: String = "EpsonDoctor",
        preference: PrintTransportPreference = PrintTransportPreference.AUTO,
        wifiNetwork: Network? = null,
        timeoutMs: Int = 10_000,
        trace: ((String) -> Unit)? = null
    ): String {
        return when (preference) {
            PrintTransportPreference.LPR_515 -> {
                sendViaLpr(host, data, jobName, wifiNetwork, timeoutMs, trace)
                "Sent ${data.size} bytes via LPR ($host:515)"
            }
            PrintTransportPreference.RAW_9100 -> {
                sendViaRaw9100(host, data, wifiNetwork, timeoutMs, trace)
                "Sent ${data.size} bytes via RAW ($host:9100)"
            }
            PrintTransportPreference.AUTO -> {
                try {
                    sendViaLpr(host, data, jobName, wifiNetwork, timeoutMs, trace)
                    "Sent ${data.size} bytes via LPR ($host:515)"
                } catch (lprErr: Exception) {
                    trace?.invoke("LPR:515 failed (${lprErr.message}), falling back to RAW:9100…")
                    sendViaRaw9100(host, data, wifiNetwork, timeoutMs, trace)
                    "Sent ${data.size} bytes via RAW ($host:9100)"
                }
            }
        }
    }

    /**
     * Stream a potentially large ESC/P-2 `.prn` file over Wi-Fi without loading it into RAM.
     */
    fun sendFileOverWifi(
        host: String,
        file: File,
        jobName: String = "EpsonDoctor",
        preference: PrintTransportPreference = PrintTransportPreference.AUTO,
        wifiNetwork: Network? = null,
        timeoutMs: Int = 60_000,
        onProgress: ((sentBytes: Long, totalBytes: Long) -> Unit)? = null,
        trace: ((String) -> Unit)? = null
    ): String {
        val total = file.length()
        return when (preference) {
            PrintTransportPreference.LPR_515 -> {
                sendFileViaLpr(host, file, jobName, wifiNetwork, timeoutMs, onProgress, trace)
                "Sent ${total / 1024} KB via LPR ($host:515)"
            }
            PrintTransportPreference.RAW_9100 -> {
                sendFileViaRaw9100(host, file, wifiNetwork, timeoutMs, onProgress, trace)
                "Sent ${total / 1024} KB via RAW ($host:9100)"
            }
            PrintTransportPreference.AUTO -> {
                try {
                    sendFileViaLpr(host, file, jobName, wifiNetwork, timeoutMs, onProgress, trace)
                    "Sent ${total / 1024} KB via LPR ($host:515)"
                } catch (lprErr: Exception) {
                    trace?.invoke("LPR:515 failed (${lprErr.message}), falling back to RAW:9100…")
                    sendFileViaRaw9100(host, file, wifiNetwork, timeoutMs, onProgress, trace)
                    "Sent ${total / 1024} KB via RAW ($host:9100)"
                }
            }
        }
    }

    /**
     * Minimal RFC 1179 LPR client (queue "lp", port 515).
     */
    fun sendViaLpr(
        host: String,
        data: ByteArray,
        jobName: String = "EpsonDoctor",
        wifiNetwork: Network? = null,
        timeoutMs: Int = 10_000,
        trace: ((String) -> Unit)? = null
    ) {
        sendStreamViaLpr(
            host = host,
            contentLength = data.size.toLong(),
            openStream = { data.inputStream() },
            jobName = jobName,
            wifiNetwork = wifiNetwork,
            timeoutMs = timeoutMs,
            onProgress = null,
            trace = trace
        )
    }

    fun sendFileViaLpr(
        host: String,
        file: File,
        jobName: String = "EpsonDoctor",
        wifiNetwork: Network? = null,
        timeoutMs: Int = 60_000,
        onProgress: ((sentBytes: Long, totalBytes: Long) -> Unit)? = null,
        trace: ((String) -> Unit)? = null
    ) {
        sendStreamViaLpr(
            host = host,
            contentLength = file.length(),
            openStream = { BufferedInputStream(FileInputStream(file), 65536) },
            jobName = jobName,
            wifiNetwork = wifiNetwork,
            timeoutMs = timeoutMs,
            onProgress = onProgress,
            trace = trace
        )
    }

    private fun sendStreamViaLpr(
        host: String,
        contentLength: Long,
        openStream: () -> InputStream,
        jobName: String,
        wifiNetwork: Network?,
        timeoutMs: Int,
        onProgress: ((Long, Long) -> Unit)?,
        trace: ((String) -> Unit)?
    ) {
        val sock = wifiNetwork?.socketFactory?.createSocket() ?: Socket()
        sock.use { s ->
            s.soTimeout = timeoutMs
            s.connect(InetSocketAddress(host, 515), minOf(timeoutMs, 15_000))
            val out = s.getOutputStream()
            val inp = s.getInputStream()

            fun expectAck(step: String) {
                val ack = inp.read()
                if (ack != 0) {
                    throw IOException("LPR $step rejected (ack=$ack)")
                }
            }

            // 1. Receive a printer job on queue "lp"
            trace?.invoke("LPR > $host:515 queue=lp (${contentLength}B)")
            out.write("\u0002lp\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            expectAck("queue")

            // 2. Send control file
            val safeJob = jobName.replace(Regex("[^A-Za-z0-9_-]"), "_").take(24).ifEmpty { "doc" }
            val cfContent = "Handroid\nPdoctor\nJ$safeJob\nldfA001android\nUdfA001android\nN$safeJob\n"
                .toByteArray(Charsets.US_ASCII)
            out.write("\u0002${cfContent.size} cfA001android\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            expectAck("control-header")
            out.write(cfContent)
            out.write(0)
            out.flush()
            expectAck("control-body")

            // 3. Stream data file in 16 KB chunks
            out.write("\u0003$contentLength dfA001android\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            expectAck("data-header")

            val buf = ByteArray(16384)
            var sent = 0L
            openStream().use { src ->
                while (true) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    sent += n
                    onProgress?.invoke(sent, contentLength)
                }
            }
            out.write(0)
            out.flush()
            expectAck("data-body")
            trace?.invoke("LPR < $host:515 OK")
        }
    }

    /**
     * Direct RAW AppSocket / JetDirect TCP port 9100 streaming.
     */
    fun sendViaRaw9100(
        host: String,
        data: ByteArray,
        wifiNetwork: Network? = null,
        timeoutMs: Int = 10_000,
        trace: ((String) -> Unit)? = null
    ) {
        val sock = wifiNetwork?.socketFactory?.createSocket() ?: Socket()
        sock.use { s ->
            s.soTimeout = timeoutMs
            s.connect(InetSocketAddress(host, 9100), timeoutMs)
            val out = s.getOutputStream()
            trace?.invoke("RAW > $host:9100 (${data.size}B)")
            out.write(data)
            out.flush()
            trace?.invoke("RAW < $host:9100 flushed")
        }
    }

    fun sendFileViaRaw9100(
        host: String,
        file: File,
        wifiNetwork: Network? = null,
        timeoutMs: Int = 60_000,
        onProgress: ((sentBytes: Long, totalBytes: Long) -> Unit)? = null,
        trace: ((String) -> Unit)? = null
    ) {
        val total = file.length()
        val sock = wifiNetwork?.socketFactory?.createSocket() ?: Socket()
        sock.use { s ->
            s.soTimeout = timeoutMs
            s.connect(InetSocketAddress(host, 9100), minOf(timeoutMs, 15_000))
            val out = s.getOutputStream()
            trace?.invoke("RAW > $host:9100 (${total}B)")
            val buf = ByteArray(16384)
            var sent = 0L
            BufferedInputStream(FileInputStream(file), 65536).use { src ->
                while (true) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    sent += n
                    onProgress?.invoke(sent, total)
                }
            }
            out.flush()
            trace?.invoke("RAW < $host:9100 flushed")
        }
    }

    /**
     * Send raw ESC/P-2 print/maintenance stream over USB OTG.
     * Prefers the standard USB Printer Class (`0x07`) interface Bulk OUT endpoint;
     * falls back to any Bulk OUT endpoint if no class `0x07` interface is exposed.
     */
    fun sendOverUsb(
        usbManager: UsbManager,
        device: UsbDevice,
        data: ByteArray,
        pinnedInterfaceId: Int? = null,
        timeoutMs: Int = 10_000,
        trace: ((String) -> Unit)? = null
    ): String {
        return sendStreamOverUsb(
            usbManager = usbManager,
            device = device,
            contentLength = data.size.toLong(),
            openStream = { data.inputStream() },
            pinnedInterfaceId = pinnedInterfaceId,
            timeoutMs = timeoutMs,
            onProgress = null,
            trace = trace
        )
    }

    fun sendFileOverUsb(
        usbManager: UsbManager,
        device: UsbDevice,
        file: File,
        pinnedInterfaceId: Int? = null,
        timeoutMs: Int = 30_000,
        onProgress: ((sentBytes: Long, totalBytes: Long) -> Unit)? = null,
        trace: ((String) -> Unit)? = null
    ): String {
        return sendStreamOverUsb(
            usbManager = usbManager,
            device = device,
            contentLength = file.length(),
            openStream = { BufferedInputStream(FileInputStream(file), 65536) },
            pinnedInterfaceId = pinnedInterfaceId,
            timeoutMs = timeoutMs,
            onProgress = onProgress,
            trace = trace
        )
    }

    private fun sendStreamOverUsb(
        usbManager: UsbManager,
        device: UsbDevice,
        contentLength: Long,
        openStream: () -> InputStream,
        pinnedInterfaceId: Int?,
        timeoutMs: Int,
        onProgress: ((Long, Long) -> Unit)?,
        trace: ((String) -> Unit)?
    ): String {
        if (!usbManager.hasPermission(device)) {
            throw IOException("USB permission not granted for ${AndroidUsbTransport.deviceLabel(device)}")
        }
        val candidates = AndroidUsbTransport.findCandidates(device, pinnedInterfaceId)
            .sortedWith(
                compareByDescending<AndroidUsbTransport.InterfaceCandidate> {
                    it.usbInterface.interfaceClass == UsbConstants.USB_CLASS_PRINTER
                }.thenBy { it.usbInterface.id }
            )
        if (candidates.isEmpty()) {
            throw IOException("No Bulk OUT USB interface found on ${AndroidUsbTransport.deviceLabel(device)}")
        }
        val conn = usbManager.openDevice(device)
            ?: throw IOException("Could not open USB device ${AndroidUsbTransport.deviceLabel(device)}")
        try {
            var claimed: AndroidUsbTransport.InterfaceCandidate? = null
            for (cand in candidates) {
                if (conn.claimInterface(cand.usbInterface, true)) {
                    if (cand.usbInterface.alternateSetting != 0) {
                        conn.setInterface(cand.usbInterface)
                    }
                    claimed = cand
                    break
                }
            }
            val active = claimed ?: throw IOException("Could not claim USB printer interface")
            try {
                trace?.invoke(
                    "USB-PRINT > iface=${active.usbInterface.id}(cls=0x%02X) (${contentLength}B)"
                        .format(active.usbInterface.interfaceClass)
                )
                val buf = ByteArray(16384)
                var sent = 0L
                openStream().use { src ->
                    while (true) {
                        val read = src.read(buf)
                        if (read <= 0) break
                        var off = 0
                        while (off < read) {
                            val chunkLen = minOf(4096, read - off)
                            val written = conn.bulkTransfer(active.bulkOut, buf, off, chunkLen, timeoutMs)
                            if (written <= 0) {
                                throw IOException("USB print bulk OUT failed (rc=$written) at offset $sent")
                            }
                            off += written
                            sent += written
                        }
                        onProgress?.invoke(sent, contentLength)
                    }
                }
                trace?.invoke("USB-PRINT < sent ${sent}B OK")
                return if (sent >= 10240) {
                    "Sent ${sent / 1024} KB over USB iface=#${active.usbInterface.id}"
                } else {
                    "Sent $sent bytes over USB iface=#${active.usbInterface.id}"
                }
            } finally {
                try {
                    conn.releaseInterface(active.usbInterface)
                } catch (_: Exception) {
                }
            }
        } finally {
            try {
                conn.close()
            } catch (_: Exception) {
            }
        }
    }
}
