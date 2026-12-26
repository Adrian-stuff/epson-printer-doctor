package com.epsonprinterdoctor.protocol

import java.security.MessageDigest

/**
 * EPSON-CTRL command framing and reply parsing.
 *
 * Mirrors `epson_print_conf.py` and `epson_usb/epson_ctrl.py` byte-for-byte:
 *   Frame layout: 2-byte ASCII command name + 2-byte LE length + payload.
 *   Over USB D4: sent directly on EPSON-CTRL socket (0x02).
 *   Over SNMP:   encoded as numeric tail under [SNMP_OID_PREFIX].
 */
object EpsonCtrl {
    const val SNMP_OID_PREFIX = "1.3.6.1.4.1.1248.1.2.2.44.1.1.2.1"
    const val TERMINATOR: Byte = 0x0C

    private const val READ_LETTER = 'A'.code   // 0x41
    private const val WRITE_LETTER = 'B'.code  // 0x42

    private val EEPROM_REPLY_REGEX = Regex("EE:([0-9A-Fa-f]{6})")
    private val VALID_ELEMENT_REGEX = Regex("[A-Za-z|]{2}:[^;]*;")

    fun packetCommand(name: String, payload: ByteArray = ByteArray(0)): ByteArray {
        require(name.length == 2) { "EPSON-CTRL command name must be 2 ASCII chars, got '$name'" }
        val len = payload.size
        val out = ByteArray(4 + len)
        out[0] = name[0].code.toByte()
        out[1] = name[1].code.toByte()
        out[2] = (len and 0xFF).toByte()
        out[3] = ((len ushr 8) and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 4, len)
        return out
    }

    fun parseFrame(frame: ByteArray): Pair<String, ByteArray> {
        require(frame.size >= 4) { "EPSON-CTRL frame too short (${frame.size} bytes)" }
        val name = String(frame, 0, 2, Charsets.US_ASCII)
        val len = (frame[2].toInt() and 0xFF) or ((frame[3].toInt() and 0xFF) shl 8)
        require(frame.size >= 4 + len) {
            "EPSON-CTRL frame declares $len payload bytes but carries ${frame.size - 4}"
        }
        return name to frame.copyOfRange(4, 4 + len)
    }

    /**
     * Three-byte opcode triplet documented in Epson service manuals:
     *   'A' -> 41 BE A0
     *   'B' -> 42 BD 21
     */
    fun opcodeTriplet(letter: Int): ByteArray {
        val b0 = letter and 0xFF
        val b1 = letter.inv() and 0xFF
        val b2 = ((letter ushr 1) and 0x7F) or ((letter shl 7) and 0x80)
        return byteArrayOf(b0.toByte(), b1.toByte(), b2.toByte())
    }

    /**
     * Obfuscate the model's 8-byte write_key the same way `epson_print_conf.caesar()` does:
     * zero bytes stay 0x00, non-zero bytes become (b + 1) & 0xFF.
     */
    fun caesar(writeKey: ByteArray): ByteArray {
        return ByteArray(writeKey.size) { i ->
            val v = writeKey[i].toInt() and 0xFF
            if (v == 0) 0 else ((v + 1) and 0xFF).toByte()
        }
    }

    fun eepromReadPayload(readKey: IntArray, addr: Int): ByteArray {
        require(readKey.size >= 2) { "readKey must have 2 bytes" }
        require(addr in 0..0xFFFF) { "EEPROM address out of range: $addr" }
        val triplet = opcodeTriplet(READ_LETTER)
        return byteArrayOf(
            (readKey[0] and 0xFF).toByte(),
            (readKey[1] and 0xFF).toByte(),
            triplet[0],
            triplet[1],
            triplet[2],
            (addr and 0xFF).toByte(),
            ((addr ushr 8) and 0xFF).toByte()
        )
    }

    fun eepromWritePayload(
        readKey: IntArray,
        writeKey: ByteArray,
        addr: Int,
        value: Int,
        applyCaesar: Boolean = true
    ): ByteArray {
        require(readKey.size >= 2) { "readKey must have 2 bytes" }
        require(addr in 0..0xFFFF) { "EEPROM address out of range: $addr" }
        require(value in 0..0xFF) { "EEPROM value must be 0..255, got $value" }
        val triplet = opcodeTriplet(WRITE_LETTER)
        val encodedKey = if (applyCaesar) caesar(writeKey) else writeKey
        val out = ByteArray(8 + encodedKey.size)
        out[0] = (readKey[0] and 0xFF).toByte()
        out[1] = (readKey[1] and 0xFF).toByte()
        out[2] = triplet[0]
        out[3] = triplet[1]
        out[4] = triplet[2]
        out[5] = (addr and 0xFF).toByte()
        out[6] = ((addr ushr 8) and 0xFF).toByte()
        out[7] = (value and 0xFF).toByte()
        System.arraycopy(encodedKey, 0, out, 8, encodedKey.size)
        return out
    }

    fun eepromReadFrame(readKey: IntArray, addr: Int): ByteArray =
        packetCommand("||", eepromReadPayload(readKey, addr))

    fun eepromWriteFrame(
        readKey: IntArray,
        writeKey: ByteArray,
        addr: Int,
        value: Int,
        applyCaesar: Boolean = true
    ): ByteArray = packetCommand("||", eepromWritePayload(readKey, writeKey, addr, value, applyCaesar))

    /**
     * Epson service-mode head cleaning / ink charge / ink flush payload:
     *   `<r1> <r2> 84 7B 42 <data...>`
     * Matches `dd4_command_clean_basic = 0x84 0x7B 0x42` in `data/devices.xml`.
     */
    fun serviceCleanPayload(readKey: IntArray, data: ByteArray): ByteArray {
        require(readKey.size >= 2) { "readKey must have 2 bytes" }
        require(data.isNotEmpty()) { "service cleaning data must not be empty" }
        val triplet = opcodeTriplet(0x84) // 84 7B 42
        val out = ByteArray(5 + data.size)
        out[0] = (readKey[0] and 0xFF).toByte()
        out[1] = (readKey[1] and 0xFF).toByte()
        out[2] = triplet[0]
        out[3] = triplet[1]
        out[4] = triplet[2]
        System.arraycopy(data, 0, out, 5, data.size)
        return out
    }

    fun serviceCleanFrame(readKey: IntArray, data: ByteArray): ByteArray =
        packetCommand("||", serviceCleanPayload(readKey, data))

    /**
     * `rw` temporary waste reset command payload:
     *   mode != null (epson_print_conf default mode=1) -> LE16(mode) + SHA1(serial) (22 bytes)
     *   mode == null (reinkpy legacy)                  -> 0x00 + SHA1(serial) (21 bytes)
     */
    fun rwPayload(serial: String, mode: Int? = 1): ByteArray {
        val digest = MessageDigest.getInstance("SHA-1").digest(serial.toByteArray(Charsets.US_ASCII))
        return if (mode == null) {
            byteArrayOf(0x00) + digest
        } else {
            byteArrayOf(
                (mode and 0xFF).toByte(),
                ((mode ushr 8) and 0xFF).toByte()
            ) + digest
        }
    }

    fun rwFrame(serial: String, mode: Int? = 1): ByteArray =
        packetCommand("rw", rwPayload(serial, mode))

    fun statusFrame(): ByteArray = packetCommand("st", byteArrayOf(0x01))
    fun deviceIdFrame(): ByteArray = packetCommand("di", byteArrayOf(0x01))
    fun versionFrame(): ByteArray = packetCommand("vi", byteArrayOf(0x00))
    fun cartridgesFrame(): ByteArray = packetCommand("ia", byteArrayOf(0x00))
    fun inkInfoFrame(slot: Int): ByteArray = packetCommand("ii", byteArrayOf(0x01, (slot and 0xFF).toByte()))
    fun powerOffTimerFrame(): ByteArray = packetCommand("ot", byteArrayOf(0x01, 0x01))

    fun snmpOidForFrame(frame: ByteArray): String {
        val sb = StringBuilder(SNMP_OID_PREFIX.length + frame.size * 4)
        sb.append(SNMP_OID_PREFIX)
        for (b in frame) {
            sb.append('.')
            sb.append(b.toInt() and 0xFF)
        }
        return sb.toString()
    }

    fun snmpOid(command: String, payload: ByteArray): String =
        snmpOidForFrame(packetCommand(command, payload))

    fun isEpsonCtrlOid(oid: String): Boolean = oid.startsWith("$SNMP_OID_PREFIX.")

    fun parseSnmpOid(oid: String): ByteArray {
        require(isEpsonCtrlOid(oid)) { "Not an EPSON-CTRL OID: $oid" }
        val tail = oid.substring(SNMP_OID_PREFIX.length + 1)
        val parts = tail.split('.').filter { it.isNotEmpty() }
        return ByteArray(parts.size) { i ->
            val v = parts[i].toInt()
            require(v in 0..255) { "Invalid byte $v in EPSON-CTRL OID" }
            v.toByte()
        }
    }

    fun isInvalidResponse(response: ByteArray?): Boolean {
        if (response == null || response.size < 2) return true
        if (response.last() != TERMINATOR) return true
        val text = String(response, Charsets.ISO_8859_1)
        if (text.contains(":NA;")) return false
        return !VALID_ELEMENT_REGEX.containsMatchIn(text)
    }

    /**
     * Extract (address, value) from an `@BDC PS ... EE:xxxxxx;` reply.
     */
    fun parseEepromReply(reply: ByteArray?): Pair<Int, Int>? {
        if (reply == null || isInvalidResponse(reply)) return null
        val text = String(reply, Charsets.ISO_8859_1)
        val match = EEPROM_REPLY_REGEX.find(text) ?: return null
        val hex = match.groupValues[1]
        val addr = hex.substring(0, 4).toInt(16)
        val value = hex.substring(4, 6).toInt(16)
        return addr to value
    }

    fun writeConfirmed(reply: ByteArray?): Boolean {
        if (reply == null || isInvalidResponse(reply)) return false
        return String(reply, Charsets.ISO_8859_1).contains(":OK;")
    }

    fun writeRejected(reply: ByteArray?): Boolean {
        if (reply == null) return false
        return String(reply, Charsets.ISO_8859_1).contains(":NA;")
    }

    fun toHex(bytes: ByteArray, sep: String = " "): String =
        bytes.joinToString(sep) { "%02X".format(it.toInt() and 0xFF) }
}
