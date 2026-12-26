package com.epsonprinterdoctor.protocol

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager

/**
 * Android USB OTG Host transport for Epson printers speaking IEEE 1284.4 (D4).
 *
 * Mirrors `epson_usb/backends/libusb.py` candidate interface selection:
 *   1. Find every USB interface that exposes both a Bulk IN and Bulk OUT endpoint.
 *   2. Order vendor-specific interfaces (`interfaceClass == 0xFF`) first, then others
 *      (such as Printer class `0x07`), lowest interface ID and alternateSetting first.
 *   3. When [D4Session.connectWithFallback] gets no D4 response on one interface,
 *      [nextCandidate] releases it and claims the next candidate automatically.
 */
class AndroidUsbTransport(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val pinnedInterfaceId: Int? = null,
    private val trace: ((String) -> Unit)? = null
) : D4ByteTransport {

    data class InterfaceCandidate(
        val usbInterface: UsbInterface,
        val bulkIn: UsbEndpoint,
        val bulkOut: UsbEndpoint
    ) {
        val isVendorSpecific: Boolean
            get() = usbInterface.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC
    }

    private val candidates: List<InterfaceCandidate> = findCandidates(device, pinnedInterfaceId)
    private var candidateIndex = 0
    private var connection: UsbDeviceConnection? = null
    private var activeCandidate: InterfaceCandidate? = null

    override val isOpen: Boolean
        get() = connection != null && activeCandidate != null

    override fun open() {
        if (isOpen) return
        if (candidates.isEmpty()) {
            throw D4Exception(
                "No USB interface with Bulk IN + Bulk OUT endpoints found on ${deviceLabel(device)}"
            )
        }
        if (!usbManager.hasPermission(device)) {
            throw D4Exception(
                "USB permission not granted for ${deviceLabel(device)}. Tap Detect or Allow USB."
            )
        }
        val conn = usbManager.openDevice(device)
            ?: throw D4Exception("Failed to open USB device ${deviceLabel(device)}")
        connection = conn
        claimCurrentCandidate()
    }

    private fun claimCurrentCandidate() {
        val conn = connection ?: throw D4Exception("USB connection is not open")
        while (candidateIndex < candidates.size) {
            val cand = candidates[candidateIndex]
            trace?.invoke(
                "USB claiming iface=${cand.usbInterface.id} alt=${cand.usbInterface.alternateSetting} " +
                    "(class=0x%02X, in=0x%02X, out=0x%02X)".format(
                        cand.usbInterface.interfaceClass,
                        cand.bulkIn.address,
                        cand.bulkOut.address
                    )
            )
            if (conn.claimInterface(cand.usbInterface, true)) {
                if (cand.usbInterface.alternateSetting != 0) {
                    conn.setInterface(cand.usbInterface)
                }
                activeCandidate = cand
                return
            }
            trace?.invoke("USB failed to claim iface=${cand.usbInterface.id}, trying next")
            candidateIndex++
        }
        close()
        throw D4Exception("Could not claim any usable USB interface on ${deviceLabel(device)}")
    }

    override fun nextCandidate(): Boolean {
        val conn = connection ?: return false
        activeCandidate?.let { prev ->
            try {
                conn.releaseInterface(prev.usbInterface)
            } catch (_: Exception) {
            }
            activeCandidate = null
        }
        candidateIndex++
        if (candidateIndex >= candidates.size) return false
        return try {
            claimCurrentCandidate()
            true
        } catch (_: D4Exception) {
            false
        }
    }

    override fun write(data: ByteArray, timeoutMs: Int) {
        val conn = connection ?: throw D4Exception("USB device not open")
        val cand = activeCandidate ?: throw D4Exception("No USB interface claimed")
        var offset = 0
        while (offset < data.size) {
            val chunk = if (offset == 0) data else data.copyOfRange(offset, data.size)
            val written = conn.bulkTransfer(cand.bulkOut, chunk, chunk.size, timeoutMs)
            if (written < 0) {
                throw D4Exception(
                    "USB bulk OUT transfer failed (rc=$written) on iface=${cand.usbInterface.id}"
                )
            }
            if (written == 0) {
                throw D4Exception("USB bulk OUT timed out after $timeoutMs ms")
            }
            offset += written
        }
    }

    override fun read(maxBytes: Int, timeoutMs: Int): ByteArray {
        val conn = connection ?: throw D4Exception("USB device not open")
        val cand = activeCandidate ?: throw D4Exception("No USB interface claimed")
        val buf = ByteArray(maxBytes)
        val n = conn.bulkTransfer(cand.bulkIn, buf, buf.size, timeoutMs.coerceAtLeast(1))
        return if (n > 0) buf.copyOfRange(0, n) else ByteArray(0)
    }

    override fun describe(): String {
        val ifacePart = activeCandidate?.let {
            " iface=${it.usbInterface.id}(cls=0x%02X)".format(it.usbInterface.interfaceClass)
        } ?: ""
        return "${deviceLabel(device)}$ifacePart"
    }

    override fun close() {
        val conn = connection
        val cand = activeCandidate
        activeCandidate = null
        connection = null
        if (conn != null) {
            if (cand != null) {
                try {
                    conn.releaseInterface(cand.usbInterface)
                } catch (_: Exception) {
                }
            }
            try {
                conn.close()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val EPSON_VID = 0x04B8

        fun deviceLabel(device: UsbDevice): String {
            val name = device.productName?.takeIf { it.isNotBlank() } ?: "EPSON USB"
            return "$name (%04X:%04X)".format(device.vendorId, device.productId)
        }

        /**
         * Read standard USB Printer Class IEEE 1284 Device ID string via control transfer
         * (`GET_DEVICE_ID`: bmRequestType=0xA1, bRequest=0x00, wValue=0, wIndex=iface<<8).
         * Useful when a printer reports a generic USB product name like "USB2.0 MFP".
         */
        fun readIeee1284DeviceId(usbManager: UsbManager, device: UsbDevice): String? {
            if (!usbManager.hasPermission(device)) return null
            val printerIface = (0 until device.interfaceCount)
                .map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_PRINTER }
                ?: return null
            val conn = usbManager.openDevice(device) ?: return null
            return try {
                val buf = ByteArray(512)
                val wIndex = (printerIface.id shl 8) or (printerIface.alternateSetting and 0xFF)
                val n = conn.controlTransfer(0xA1, 0x00, 0, wIndex, buf, buf.size, 1500)
                if (n > 2) {
                    val declaredLen = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                    val end = minOf(n, declaredLen.coerceAtLeast(2))
                    String(buf, 2, (end - 2).coerceAtLeast(0), Charsets.ISO_8859_1)
                        .trim('\u0000', ' ')
                        .takeIf { it.isNotBlank() }
                } else null
            } catch (_: Exception) {
                null
            } finally {
                try {
                    conn.close()
                } catch (_: Exception) {
                }
            }
        }

        fun findCandidates(device: UsbDevice, pinnedInterfaceId: Int? = null): List<InterfaceCandidate> {
            val found = mutableListOf<InterfaceCandidate>()
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (pinnedInterfaceId != null && iface.id != pinnedInterfaceId) continue
                var bulkIn: UsbEndpoint? = null
                var bulkOut: UsbEndpoint? = null
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) {
                            bulkIn = ep
                        } else if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) {
                            bulkOut = ep
                        }
                    }
                }
                if (bulkIn != null && bulkOut != null) {
                    found.add(InterfaceCandidate(iface, bulkIn, bulkOut))
                }
            }
            return found.sortedWith(
                compareByDescending<InterfaceCandidate> { it.isVendorSpecific }
                    .thenBy { it.usbInterface.id }
                    .thenBy { it.usbInterface.alternateSetting }
            )
        }
    }
}
