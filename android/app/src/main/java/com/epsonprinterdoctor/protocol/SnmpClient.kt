package com.epsonprinterdoctor.protocol

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight, zero-dependency SNMP v1 UDP GET client with ASN.1 BER encoding/decoding.
 *
 * Accepts an optional [bindSocket] hook so Android callers can bind UDP sockets directly
 * to the active Wi-Fi [android.net.Network] (essential for Epson Wi-Fi Direct hotspots
 * and offline routers when Cellular Data is enabled).
 */
class SnmpClient(
    private val host: String,
    private val port: Int = 161,
    private val community: String = "public",
    private val timeoutMs: Int = 3000,
    private val retries: Int = 2,
    private val bindSocket: ((DatagramSocket) -> Unit)? = null,
    private val trace: ((String) -> Unit)? = null
) {
    sealed class SnmpValue {
        data class OctetString(val bytes: ByteArray) : SnmpValue() {
            override fun equals(other: Any?): Boolean =
                other is OctetString && bytes.contentEquals(other.bytes)
            override fun hashCode(): Int = bytes.contentHashCode()
        }
        data class IntegerValue(val value: Long) : SnmpValue()
        data class ObjectIdentifier(val oid: String) : SnmpValue()
        data object NullValue : SnmpValue()
        data class ErrorValue(val code: Int, val detail: String) : SnmpValue()
    }

    data class VarBind(val oid: String, val value: SnmpValue)

    data class SnmpResponse(
        val requestId: Int,
        val errorStatus: Int,
        val errorIndex: Int,
        val varBinds: List<VarBind>
    )

    class SnmpTimeoutException(message: String) : Exception(message)
    class SnmpProtocolException(message: String) : Exception(message)

    fun get(oid: String): SnmpValue? {
        val resp = getMany(listOf(oid))
        if (resp.errorStatus != 0) return null
        return resp.varBinds.firstOrNull()?.value
    }

    fun getMany(oids: List<String>): SnmpResponse {
        require(oids.isNotEmpty()) { "SNMP GET requires at least one OID" }
        val reqId = nextRequestId()
        val pdu = encodeGetRequest(reqId, community, oids)
        val address = InetAddress.getByName(host)

        var lastError: Exception? = null
        val attempts = retries.coerceAtLeast(0) + 1
        for (attempt in 1..attempts) {
            try {
                DatagramSocket().use { socket ->
                    bindSocket?.invoke(socket)
                    socket.soTimeout = timeoutMs
                    val sendPacket = DatagramPacket(pdu, pdu.size, address, port)
                    socket.send(sendPacket)
                    trace?.invoke("SNMP > $host:$port reqId=$reqId oids=${oids.size} (${pdu.size}B)")

                    val recvBuf = ByteArray(8192)
                    val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                    socket.receive(recvPacket)
                    val data = recvBuf.copyOfRange(0, recvPacket.length)
                    trace?.invoke("SNMP < $host:$port (${data.size}B)")
                    val decoded = decodeGetResponse(data)
                    if (decoded.requestId == reqId) {
                        return decoded
                    }
                    lastError = SnmpProtocolException(
                        "SNMP request ID mismatch: expected $reqId, got ${decoded.requestId}"
                    )
                }
            } catch (e: SocketTimeoutException) {
                lastError = SnmpTimeoutException("SNMP timeout waiting for $host:$port (attempt $attempt/$attempts)")
            } catch (e: Exception) {
                lastError = e
                if (attempt == attempts) break
            }
        }
        throw lastError ?: SnmpTimeoutException("SNMP request failed for $host:$port")
    }

    companion object {
        private val requestIdCounter = AtomicInteger(1000)
        private fun nextRequestId(): Int = requestIdCounter.getAndIncrement() and 0x7FFFFFFF

        private const val TAG_INTEGER = 0x02
        private const val TAG_OCTET_STRING = 0x04
        private const val TAG_NULL = 0x05
        private const val TAG_OID = 0x06
        private const val TAG_SEQUENCE = 0x30
        private const val TAG_IP_ADDRESS = 0x40
        private const val TAG_COUNTER32 = 0x41
        private const val TAG_GAUGE32 = 0x42
        private const val TAG_TIMETICKS = 0x43
        private const val TAG_OPAQUE = 0x44
        private const val TAG_GET_REQUEST = 0xA0
        private const val TAG_GET_RESPONSE = 0xA2

        fun encodeGetRequest(requestId: Int, community: String, oids: List<String>): ByteArray {
            val varBindListContent = ByteArrayOutputStream()
            for (oid in oids) {
                val oidBytes = encodeOid(oid)
                val nullBytes = encodeTlv(TAG_NULL, ByteArray(0))
                varBindListContent.write(encodeTlv(TAG_SEQUENCE, oidBytes + nullBytes))
            }
            val varBindList = encodeTlv(TAG_SEQUENCE, varBindListContent.toByteArray())

            val pduContent = ByteArrayOutputStream()
            pduContent.write(encodeInteger(requestId.toLong()))
            pduContent.write(encodeInteger(0))
            pduContent.write(encodeInteger(0))
            pduContent.write(varBindList)
            val pdu = encodeTlv(TAG_GET_REQUEST, pduContent.toByteArray())

            val msgContent = ByteArrayOutputStream()
            msgContent.write(encodeInteger(0)) // SNMPv1 = 0
            msgContent.write(encodeTlv(TAG_OCTET_STRING, community.toByteArray(Charsets.US_ASCII)))
            msgContent.write(pdu)
            return encodeTlv(TAG_SEQUENCE, msgContent.toByteArray())
        }

        fun decodeGetResponse(data: ByteArray): SnmpResponse {
            val root = BerReader(data)
            val msg = root.readElement(TAG_SEQUENCE)
            val msgReader = BerReader(msg)
            msgReader.readInteger() // version
            msgReader.readElement(TAG_OCTET_STRING) // community
            val pduBytes = msgReader.readElement(TAG_GET_RESPONSE)

            val pduReader = BerReader(pduBytes)
            val reqId = pduReader.readInteger().toInt()
            val errorStatus = pduReader.readInteger().toInt()
            val errorIndex = pduReader.readInteger().toInt()
            val vbListBytes = pduReader.readElement(TAG_SEQUENCE)

            val vbListReader = BerReader(vbListBytes)
            val varBinds = mutableListOf<VarBind>()
            while (vbListReader.hasRemaining()) {
                val vbBytes = vbListReader.readElement(TAG_SEQUENCE)
                val vbReader = BerReader(vbBytes)
                val oid = decodeOid(vbReader.readElement(TAG_OID))
                val (valTag, valBytes) = vbReader.readRawElement()
                val value = when (valTag) {
                    TAG_OCTET_STRING, TAG_OPAQUE, TAG_IP_ADDRESS -> SnmpValue.OctetString(valBytes)
                    TAG_INTEGER, TAG_COUNTER32, TAG_GAUGE32, TAG_TIMETICKS ->
                        SnmpValue.IntegerValue(decodeIntegerValue(valBytes, signed = valTag == TAG_INTEGER))
                    TAG_OID -> SnmpValue.ObjectIdentifier(decodeOid(valBytes))
                    TAG_NULL -> SnmpValue.NullValue
                    0x80 -> SnmpValue.ErrorValue(0x80, "noSuchObject")
                    0x81 -> SnmpValue.ErrorValue(0x81, "noSuchInstance")
                    0x82 -> SnmpValue.ErrorValue(0x82, "endOfMibView")
                    else -> SnmpValue.OctetString(valBytes)
                }
                varBinds.add(VarBind(oid, value))
            }
            return SnmpResponse(reqId, errorStatus, errorIndex, varBinds)
        }

        fun encodeOid(oid: String): ByteArray {
            val parts = oid.trim().trimStart('.').split('.').map { it.toLong() }
            require(parts.size >= 2) { "OID must have at least 2 arcs: $oid" }
            val out = ByteArrayOutputStream()
            out.write(((parts[0] * 40) + parts[1]).toInt())
            for (i in 2 until parts.size) {
                encodeBase128(parts[i], out)
            }
            return encodeTlv(TAG_OID, out.toByteArray())
        }

        fun decodeOid(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            val sb = StringBuilder()
            val first = bytes[0].toInt() and 0xFF
            sb.append(first / 40).append('.').append(first % 40)
            var value = 0L
            for (i in 1 until bytes.size) {
                val b = bytes[i].toInt() and 0xFF
                value = (value shl 7) or (b and 0x7F).toLong()
                if ((b and 0x80) == 0) {
                    sb.append('.').append(value)
                    value = 0L
                }
            }
            return sb.toString()
        }

        private fun encodeBase128(value: Long, out: ByteArrayOutputStream) {
            if (value == 0L) {
                out.write(0)
                return
            }
            val tmp = ByteArray(10)
            var count = 0
            var v = value
            while (v > 0) {
                tmp[count++] = (v and 0x7F).toByte()
                v = v ushr 7
            }
            for (i in count - 1 downTo 0) {
                val b = tmp[i].toInt() and 0x7F
                out.write(if (i > 0) (b or 0x80) else b)
            }
        }

        private fun encodeInteger(value: Long): ByteArray {
            val bytes = mutableListOf<Byte>()
            var v = value
            do {
                bytes.add((v and 0xFF).toByte())
                v = v shr 8
            } while (v != 0L && v != -1L)
            val top = bytes.last().toInt() and 0xFF
            if (value >= 0 && (top and 0x80) != 0) {
                bytes.add(0x00)
            } else if (value < 0 && (top and 0x80) == 0) {
                bytes.add(0xFF.toByte())
            }
            bytes.reverse()
            return encodeTlv(TAG_INTEGER, bytes.toByteArray())
        }

        private fun decodeIntegerValue(bytes: ByteArray, signed: Boolean): Long {
            if (bytes.isEmpty()) return 0L
            var result = if (signed && (bytes[0].toInt() and 0x80) != 0) -1L else 0L
            for (b in bytes) {
                result = (result shl 8) or (b.toInt() and 0xFF).toLong()
            }
            return result
        }

        private fun encodeTlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(2 + content.size + 4)
            out.write(tag)
            val len = content.size
            when {
                len < 0x80 -> out.write(len)
                len <= 0xFF -> {
                    out.write(0x81)
                    out.write(len)
                }
                len <= 0xFFFF -> {
                    out.write(0x82)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(0x83)
                    out.write((len ushr 16) and 0xFF)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
            }
            out.write(content)
            return out.toByteArray()
        }

        private class BerReader(private val data: ByteArray) {
            private var pos = 0

            fun hasRemaining(): Boolean = pos < data.size

            fun readRawElement(): Pair<Int, ByteArray> {
                if (pos >= data.size) throw SnmpProtocolException("Unexpected end of BER data")
                val tag = data[pos++].toInt() and 0xFF
                val length = readLength()
                if (pos + length > data.size) {
                    throw SnmpProtocolException(
                        "BER length $length exceeds remaining ${data.size - pos} bytes"
                    )
                }
                val content = data.copyOfRange(pos, pos + length)
                pos += length
                return tag to content
            }

            fun readElement(expectedTag: Int): ByteArray {
                val (tag, content) = readRawElement()
                if (tag != expectedTag) {
                    throw SnmpProtocolException(
                        "Expected BER tag 0x%02X, got 0x%02X".format(expectedTag, tag)
                    )
                }
                return content
            }

            fun readInteger(): Long = decodeIntegerValue(readElement(TAG_INTEGER), signed = true)

            private fun readLength(): Int {
                if (pos >= data.size) throw SnmpProtocolException("Truncated BER length")
                val first = data[pos++].toInt() and 0xFF
                if ((first and 0x80) == 0) return first
                val numBytes = first and 0x7F
                if (numBytes == 0 || numBytes > 4 || pos + numBytes > data.size) {
                    throw SnmpProtocolException("Invalid BER length prefix 0x%02X".format(first))
                }
                var length = 0
                repeat(numBytes) {
                    length = (length shl 8) or (data[pos++].toInt() and 0xFF)
                }
                return length
            }
        }
    }
}
