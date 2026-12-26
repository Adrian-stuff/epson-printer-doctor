package com.epsonprinterdoctor.protocol

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Network
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

enum class PrintTransportPreference {
    AUTO, LPR_515, RAW_9100
}

/**
 * Sends raw ESC/P-2 maintenance and test-pattern streams to an Epson printer over:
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
        val sock = wifiNetwork?.socketFactory?.createSocket() ?: Socket()
        sock.use { s ->
            s.soTimeout = timeoutMs
            s.connect(InetSocketAddress(host, 515), timeoutMs)
            val out = s.getOutputStream()
            val inp = s.getInputStream()

            fun expectAck(step: String) {
                val ack = inp.read()
                if (ack != 0) {
                    throw IOException("LPR $step rejected (ack=$ack)")
                }
            }

            // 1. Receive a printer job on queue "lp"
            trace?.invoke("LPR > $host:515 queue=lp (${data.size}B)")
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

            // 3. Send data file
            out.write("\u0003${data.size} dfA001android\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            expectAck("data-header")
            out.write(data)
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
                    "USB-PRINT > iface=${active.usbInterface.id}(cls=0x%02X) (${data.size}B)"
                        .format(active.usbInterface.interfaceClass)
                )
                val chunkSize = 4096
                var offset = 0
                while (offset < data.size) {
                    val end = minOf(offset + chunkSize, data.size)
                    val slice = data.copyOfRange(offset, end)
                    val written = conn.bulkTransfer(active.bulkOut, slice, slice.size, timeoutMs)
                    if (written <= 0) {
                        throw IOException("USB print bulk OUT failed (rc=$written) at offset $offset")
                    }
                    offset += written
                }
                trace?.invoke("USB-PRINT < sent ${data.size}B OK")
                return "Sent ${data.size} bytes over USB iface=#${active.usbInterface.id}"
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
