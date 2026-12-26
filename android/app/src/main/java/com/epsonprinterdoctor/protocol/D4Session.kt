package com.epsonprinterdoctor.protocol

import java.io.Closeable

/**
 * Raw bidirectional bulk byte pipe for IEEE 1284.4 ("D4") sessions.
 * Implemented by [AndroidUsbTransport] on hardware and by in-memory mocks in unit tests.
 */
interface D4ByteTransport : Closeable {
    val isOpen: Boolean
    fun open()
    fun write(data: ByteArray, timeoutMs: Int)
    fun read(maxBytes: Int, timeoutMs: Int): ByteArray
    fun describe(): String

    /**
     * Advance to the next candidate USB interface (e.g., if vendor-specific interface 0
     * does not answer D4 and printer-class interface 1 does). Returns false if no more candidates.
     */
    fun nextCandidate(): Boolean = false
}

class D4Exception(message: String, cause: Throwable? = null) : Exception(message, cause)

data class D4Timeouts(
    val drainMs: Int = 300,
    val enterMs: Int = 2500,
    val initMs: Int = 2500,
    val openMs: Int = 2500,
    val creditMs: Int = 1500,
    val creditAckMs: Int = 1200,
    val replyMs: Int = 2000,
    val writeMs: Int = 3000,
    val readMax: Int = 1024,
    val tries: Int = 14,
    val serviceTries: Int = 20,
    val enterPauseMs: Long = 200L
)

data class D4Packet(
    val psid: Int,
    val ssid: Int,
    val length: Int,
    val credit: Int,
    val control: Int,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is D4Packet) return false
        return psid == other.psid && ssid == other.ssid && length == other.length &&
            credit == other.credit && control == other.control &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var r = psid
        r = 31 * r + ssid
        r = 31 * r + length
        r = 31 * r + credit
        r = 31 * r + control
        r = 31 * r + payload.contentHashCode()
        return r
    }

    override fun toString(): String =
        "D4(sock=$psid/$ssid len=$length credit=$credit ctrl=0x%02X payload=${EpsonCtrl.toHex(payload)})".format(control)
}

/**
 * IEEE 1284.4 ("D4") protocol session over USB.
 *
 * Direct Kotlin port of `epson_usb/d4.py` + `macos_usb_fix.py`:
 *  1. Enter D4 with `@EJL 1284.4`
 *  2. Negotiate D4 revision (`0x20`, falling back to printer's advertised revision such as `0x10`)
 *  3. OpenChannel on socket 2 (`EPSON-CTRL`)
 *  4. CreditRequest + CreditGrant before every EPSON-CTRL command
 *  5. Send & receive EPSON-CTRL frames on socket 2
 *
 * Includes the deadline-based zero-length-packet retry loop so USB stacks that return
 * 0-byte reads before the timeout (as seen on macOS and some Android USB host controllers)
 * wait for the actual printer reply.
 */
class D4Session(
    val transport: D4ByteTransport,
    private val timeouts: D4Timeouts = D4Timeouts(),
    private val trace: ((String) -> Unit)? = null
) : Closeable {

    private var buffer = ByteArray(0)
    var revision: Int = INITIAL_REVISION
        private set
    var connected: Boolean = false
        private set

    fun connect(): Int {
        if (!transport.isOpen) {
            transport.open()
        }
        drain()
        trace?.invoke("D4 > ENTER_1284.4 (${D4_ENTER_SEQUENCE.size}B)")
        transport.write(D4_ENTER_SEQUENCE, timeouts.writeMs)
        if (timeouts.enterPauseMs > 0) {
            Thread.sleep(timeouts.enterPauseMs)
        }
        val enterReply = recv(timeouts.enterMs)
        trace?.invoke("D4 < enter: ${enterReply ?: "(none)"}")

        var rev = INITIAL_REVISION
        var ok = false
        for (attempt in 0 until 3) {
            send(0, 0, byteArrayOf(0x00, rev.toByte()), credit = 1)
            val reply = recv(timeouts.initMs)
            val payload = reply?.payload ?: ByteArray(0)
            trace?.invoke("D4 < init(rev=0x%02X): ${EpsonCtrl.toHex(payload)}".format(rev))
            if (payload.size >= 3 && (payload[0].toInt() and 0xFF) == 0x80) {
                if ((payload[1].toInt() and 0xFF) == 0x00) {
                    ok = true
                    break
                }
                val suggested = payload[2].toInt() and 0xFF
                if (suggested != 0 && suggested != rev) {
                    rev = suggested
                    continue
                }
            }
            break
        }
        if (!ok) {
            throw D4Exception(
                "D4 Init failed (printer did not answer D4). Tried revision 0x%02X.".format(rev)
            )
        }
        revision = rev
        openChannel()
        connected = true
        return rev
    }

    private fun openChannel() {
        val payload = if (revision == REVISION_0X10) {
            // Revision 0x10 adds an initCredit field: >BBBHHHH
            byteArrayOf(
                0x01, 0x02, EPSON_CTRL_SOCKET.toByte(),
                0x01, 0x00, // max packet host->printer (256)
                0x01, 0x00, // max packet printer->host (256)
                0x00, 0x00, // max outstanding
                0x00, 0x00  // initCredit
            )
        } else {
            // Standard revision 0x20: >BBBHHH
            byteArrayOf(
                0x01, 0x02, EPSON_CTRL_SOCKET.toByte(),
                0x01, 0x00,
                0x01, 0x00,
                0x00, 0x00
            )
        }
        send(0, 0, payload, credit = 1)
        val reply = recv(timeouts.openMs)
        val rp = reply?.payload ?: ByteArray(0)
        trace?.invoke("D4 < openChannel: ${EpsonCtrl.toHex(rp)}")
        if (rp.size < 2 || (rp[0].toInt() and 0xFF) != 0x81 || (rp[1].toInt() and 0xFF) != 0x00) {
            throw D4Exception(
                "D4 OpenChannel failed on socket $EPSON_CTRL_SOCKET: ${EpsonCtrl.toHex(rp)}"
            )
        }
    }

    private fun creditRequest() {
        val payload = if (revision == REVISION_0X10) {
            // >BBBHH: 0x04, 0x02, socket, 0x0080, 0xFFFF
            byteArrayOf(
                0x04, 0x02, EPSON_CTRL_SOCKET.toByte(),
                0x00, 0x80.toByte(),
                0xFF.toByte(), 0xFF.toByte()
            )
        } else {
            // >BBBH: 0x04, 0x02, socket, 0x0008
            byteArrayOf(0x04, 0x02, EPSON_CTRL_SOCKET.toByte(), 0x00, 0x08)
        }
        send(0, 0, payload, credit = 1)
        for (i in 0 until 4) {
            val reply = recv(timeouts.creditMs) ?: break
            if (reply.payload.isNotEmpty() && (reply.payload[0].toInt() and 0xFF) == 0x84) {
                break
            }
        }
    }

    /**
     * Send one EPSON-CTRL frame on socket 2 and return the printer's response payload, or null.
     */
    fun request(frame: ByteArray, tries: Int = timeouts.tries): ByteArray? {
        creditRequest()
        // Grant the printer reply credit (>BBBH: 0x03, 0x02, socket, 0x0008)
        send(0, 0, byteArrayOf(0x03, 0x02, EPSON_CTRL_SOCKET.toByte(), 0x00, 0x08), credit = 1)
        recv(timeouts.creditAckMs) // CreditReply, ignored

        send(EPSON_CTRL_SOCKET, EPSON_CTRL_SOCKET, frame, credit = 8)
        for (i in 0 until tries) {
            val packet = recv(timeouts.replyMs) ?: continue
            if (packet.psid == EPSON_CTRL_SOCKET && packet.payload.isNotEmpty()) {
                return packet.payload
            }
        }
        return null
    }

    fun drain(ms: Int = timeouts.drainMs) {
        val deadline = System.nanoTime() + ms * 1_000_000L
        while (true) {
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) break
            val chunk = transport.read(timeouts.readMax, remainingMs.coerceAtMost(ms))
            if (chunk.isEmpty()) break
        }
        buffer = ByteArray(0)
    }

    fun send(psid: Int, ssid: Int, payload: ByteArray, credit: Int = 0, control: Int = 0): ByteArray {
        val packet = buildPacket(psid, ssid, payload, credit, control)
        trace?.invoke("D4 > sock=$psid/$ssid len=${packet.size} credit=$credit data=${EpsonCtrl.toHex(payload)}")
        transport.write(packet, timeouts.writeMs)
        return packet
    }

    fun recv(timeoutMs: Int = timeouts.replyMs): D4Packet? {
        while (buffer.size < 6) {
            if (!fill(timeoutMs)) return null
        }
        var decoded = parsePacket(buffer)
        while (decoded == null) {
            if (!fill(timeoutMs)) {
                // Truncated packet: drop header so stream can resync
                buffer = if (buffer.size > 6) buffer.copyOfRange(6, buffer.size) else ByteArray(0)
                return null
            }
            decoded = parsePacket(buffer)
        }
        val (packet, rest) = decoded
        buffer = rest
        trace?.invoke("D4 < $packet")
        return packet
    }

    /**
     * Deadline-based read that tolerates immediate zero-length reads until [timeoutMs] expires.
     */
    private fun fill(timeoutMs: Int): Boolean {
        val effectiveTimeout = timeoutMs.coerceAtLeast(1)
        val deadline = System.nanoTime() + effectiveTimeout * 1_000_000L
        while (true) {
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) return false
            val chunk = transport.read(timeouts.readMax, remainingMs)
            if (chunk.isNotEmpty()) {
                buffer += chunk
                return true
            }
            val sleepMs = minOf(5L, remainingMs.toLong())
            if (sleepMs > 0) Thread.sleep(sleepMs)
        }
    }

    override fun close() {
        connected = false
        try {
            transport.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        val D4_ENTER_SEQUENCE: ByteArray =
            byteArrayOf(0x00, 0x00, 0x00, 0x1B, 0x01) +
                "@EJL 1284.4\n@EJL\n@EJL\n".toByteArray(Charsets.US_ASCII)

        const val EPSON_CTRL_SOCKET = 0x02
        const val INITIAL_REVISION = 0x20
        const val REVISION_0X10 = 0x10

        fun buildPacket(
            psid: Int,
            ssid: Int,
            payload: ByteArray,
            credit: Int = 0,
            control: Int = 0
        ): ByteArray {
            val totalLen = 6 + payload.size
            val out = ByteArray(totalLen)
            out[0] = (psid and 0xFF).toByte()
            out[1] = (ssid and 0xFF).toByte()
            out[2] = ((totalLen ushr 8) and 0xFF).toByte()
            out[3] = (totalLen and 0xFF).toByte()
            out[4] = (credit and 0xFF).toByte()
            out[5] = (control and 0xFF).toByte()
            System.arraycopy(payload, 0, out, 6, payload.size)
            return out
        }

        fun parsePacket(buf: ByteArray): Pair<D4Packet, ByteArray>? {
            if (buf.size < 6) return null
            val psid = buf[0].toInt() and 0xFF
            val ssid = buf[1].toInt() and 0xFF
            val length = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
            val credit = buf[4].toInt() and 0xFF
            val control = buf[5].toInt() and 0xFF
            if (length < 6) {
                val pkt = D4Packet(psid, ssid, length, credit, control, ByteArray(0))
                return pkt to buf.copyOfRange(6, buf.size)
            }
            if (buf.size < length) return null
            val payload = buf.copyOfRange(6, length)
            val rest = buf.copyOfRange(length, buf.size)
            return D4Packet(psid, ssid, length, credit, control, payload) to rest
        }

        /**
         * Connect while walking candidate USB interfaces if the first one does not speak D4
         * (matches `epson-usb` 0.1.2's `_connect_with_fallback`).
         */
        fun connectWithFallback(
            transport: D4ByteTransport,
            timeouts: D4Timeouts = D4Timeouts(),
            trace: ((String) -> Unit)? = null
        ): D4Session {
            var lastError: Exception? = null
            while (true) {
                val session = D4Session(transport, timeouts, trace)
                try {
                    session.connect()
                    return session
                } catch (e: D4Exception) {
                    lastError = e
                    trace?.invoke("D4 handshake failed on ${transport.describe()}: ${e.message}")
                    if (!transport.nextCandidate()) {
                        session.close()
                        throw lastError
                    }
                    trace?.invoke("Retrying D4 handshake on next interface: ${transport.describe()}")
                } catch (e: Exception) {
                    session.close()
                    throw e
                }
            }
        }
    }
}
