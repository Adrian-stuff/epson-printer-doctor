package com.epsonprinterdoctor.protocol

import java.io.Closeable
import java.net.DatagramSocket
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Abstraction for sending EPSON-CTRL frames over either Wi-Fi (SNMP) or USB OTG (D4).
 */
interface EpsonTransport : Closeable {
    val description: String
    val isUsb: Boolean

    fun sendFrame(frame: ByteArray, label: String = "cmd"): ByteArray?

    fun sendFrames(frames: List<ByteArray>, label: String = "batch"): List<ByteArray?> =
        frames.map { sendFrame(it, label) }

    fun readSnmpSummary(): Map<String, String> = emptyMap()
}

/**
 * Wi-Fi / LAN transport using UDP SNMP v1 GET over [SnmpClient].
 */
class SnmpEpsonTransport(
    val host: String,
    port: Int = 161,
    timeoutMs: Int = 3000,
    retries: Int = 2,
    bindSocket: ((DatagramSocket) -> Unit)? = null,
    trace: ((String) -> Unit)? = null
) : EpsonTransport {
    private val client = SnmpClient(
        host = host,
        port = port,
        timeoutMs = timeoutMs,
        retries = retries,
        bindSocket = bindSocket,
        trace = trace
    )

    override val description: String = host
    override val isUsb: Boolean = false

    override fun sendFrame(frame: ByteArray, label: String): ByteArray? {
        val oid = EpsonCtrl.snmpOidForFrame(frame)
        val value = client.get(oid)
        return (value as? SnmpClient.SnmpValue.OctetString)?.bytes
    }

    override fun sendFrames(frames: List<ByteArray>, label: String): List<ByteArray?> {
        if (frames.isEmpty()) return emptyList()
        val out = ArrayList<ByteArray?>(frames.size)
        for (chunk in frames.chunked(3)) {
            val oids = chunk.map { EpsonCtrl.snmpOidForFrame(it) }
            val resp = client.getMany(oids)
            if (resp.errorStatus != 0) {
                if (chunk.size > 1) {
                    for (frame in chunk) {
                        out.add(try { sendFrame(frame, label) } catch (_: Exception) { null })
                    }
                } else {
                    out.add(null)
                }
            } else {
                for (i in chunk.indices) {
                    val vb = resp.varBinds.getOrNull(i)?.value
                    out.add((vb as? SnmpClient.SnmpValue.OctetString)?.bytes)
                }
            }
        }
        return out
    }

    override fun readSnmpSummary(): Map<String, String> {
        val mibs = linkedMapOf(
            "SNMP Model" to "1.3.6.1.2.1.25.3.2.1.3.1",
            "Epson Name" to "1.3.6.1.4.1.1248.1.2.2.1.1.1.2.1",
            "MAC Address" to "1.3.6.1.2.1.2.2.1.6.1",
            "Uptime" to "1.3.6.1.2.1.1.3.0",
            "Total Printed Pages (MIB)" to "1.3.6.1.2.1.43.10.2.1.4.1.1"
        )
        val out = linkedMapOf<String, String>()
        for ((name, oid) in mibs) {
            try {
                when (val v = client.get(oid)) {
                    is SnmpClient.SnmpValue.OctetString -> {
                        if (name == "MAC Address" && v.bytes.size == 6) {
                            out[name] = v.bytes.joinToString("-") { "%02X".format(it.toInt() and 0xFF) }
                        } else {
                            val str = String(v.bytes, Charsets.UTF_8).trim('\u0000', ' ')
                            if (str.isNotBlank()) out[name] = str
                        }
                    }
                    is SnmpClient.SnmpValue.IntegerValue -> {
                        if (name == "Uptime") {
                            val totalSec = v.value / 100
                            val h = totalSec / 3600
                            val m = (totalSec % 3600) / 60
                            val s = totalSec % 60
                            out[name] = "%02d:%02d:%02d".format(h, m, s)
                        } else {
                            out[name] = v.value.toString()
                        }
                    }
                    else -> {}
                }
            } catch (_: Exception) {
            }
        }
        return out
    }

    override fun close() {}
}

/**
 * USB OTG transport wrapping a [D4Session].
 */
class UsbD4EpsonTransport(
    private val byteTransport: D4ByteTransport,
    private val timeouts: D4Timeouts = D4Timeouts(),
    private val trace: ((String) -> Unit)? = null
) : EpsonTransport {
    private var session: D4Session? = null

    override val description: String
        get() = "USB (${byteTransport.describe()})"
    override val isUsb: Boolean = true

    private fun ensureSession(): D4Session {
        session?.let { if (it.connected) return it }
        val connected = D4Session.connectWithFallback(byteTransport, timeouts, trace)
        session = connected
        return connected
    }

    override fun sendFrame(frame: ByteArray, label: String): ByteArray? {
        val s = ensureSession()
        val tries = if (frame.size >= 2 && frame[0] == 'r'.code.toByte() && frame[1] == 'w'.code.toByte()) {
            timeouts.serviceTries
        } else {
            timeouts.tries
        }
        return s.request(frame, tries = tries)
    }

    override fun close() {
        session?.close()
        session = null
    }
}

data class FatalErrorEntry(
    val kind: String,
    val slotName: String,
    val hexCode: String,
    val meaning: String,
    val isEmpty: Boolean
)

data class WriteChange(
    val address: Int,
    val previous: Int?,
    val written: Int,
    val changed: Boolean
)

data class ResetResult(
    val success: Boolean,
    val message: String,
    val changes: List<WriteChange> = emptyList()
)

data class DiagnosticReport(
    val model: String,
    val via: String,
    val timestamp: String,
    val status: PrinterStatus?,
    val firmware: String?,
    val serial: String?,
    val headId: String? = null,
    val powerOffTimer: String? = null,
    val cartridges: List<String> = emptyList(),
    val deviceId: Map<String, String> = emptyMap(),
    val snmpInfo: Map<String, String> = emptyMap(),
    val wasteLevels: Map<String, Double>? = null,
    val fatalSupported: Boolean = false,
    val fatalEntries: List<FatalErrorEntry> = emptyList(),
    val counters: Map<String, String> = emptyMap(),
    val problems: List<String> = emptyList()
) {
    val headlineSummary: String
        get() {
            val err = status?.errorText
            if (!err.isNullOrBlank()) return "Error: $err"
            val nonEmptyFatals = fatalEntries.count { !it.isEmpty }
            if (nonEmptyFatals > 0) return "$nonEmptyFatals fatal code(s) logged"
            if (status == null && problems.isNotEmpty()) return "Read failed"
            return "No active errors"
        }
}

/**
 * High-level Epson Printer diagnostics & service client.
 */
class EpsonPrinter(
    val config: PrinterModelConfig,
    private val transport: EpsonTransport,
    private val fatalCodeMeanings: Map<String, String> = emptyMap(),
    private val fatalLookup: ((kind: String, hexCode: String) -> String?)? = null,
    private val log: ((String) -> Unit)? = null
) : Closeable {

    fun getPrinterStatus(): PrinterStatus? {
        val reply = transport.sendFrame(EpsonCtrl.statusFrame(), "get_printer_status") ?: return null
        return StatusParser.parse(reply)
    }

    fun getFirmwareVersion(): String? {
        val reply = transport.sendFrame(EpsonCtrl.versionFrame(), "get_firmware_version") ?: return null
        val text = String(reply, Charsets.ISO_8859_1)
        val match = Regex("vi:00:(.{6})").find(text) ?: return null
        val code = match.groupValues[1]
        return try {
            val year = code[4].code + 1945
            val month = code.substring(5, 6).toInt(16)
            val day = code.substring(2, 4).toInt()
            val date = LocalDate.of(year, month, day)
            val formatted = date.format(DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.US))
            "$code $formatted"
        } catch (_: Exception) {
            code
        }
    }

    fun getDeviceIdentification(): Map<String, String> {
        val reply = transport.sendFrame(EpsonCtrl.deviceIdFrame(), "get_device_id") ?: return emptyMap()
        val text = String(reply, Charsets.ISO_8859_1)
        val start = text.indexOf("MFG:").let { if (it >= 0) it else text.indexOf('\n').let { n -> if (n >= 0) n + 1 else 0 } }
        val body = text.substring(start).trim('\u000C', '\r', '\n', ' ', '\u0000')
        val keyMap = mapOf(
            "MFG" to "Manufacturer",
            "CMD" to "Commands",
            "MDL" to "Model",
            "CLS" to "Class",
            "DES" to "Description"
        )
        val out = linkedMapOf<String, String>()
        for (part in body.split(';')) {
            val idx = part.indexOf(':')
            if (idx > 0) {
                val k = part.substring(0, idx).trim()
                val v = part.substring(idx + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    out[keyMap[k] ?: k] = v
                }
            }
        }
        return out
    }

    fun getCartridges(): List<String> {
        val reply = transport.sendFrame(EpsonCtrl.cartridgesFrame(), "get_cartridges") ?: return emptyList()
        val text = String(reply, Charsets.ISO_8859_1)
        val idx = text.indexOf("IA:00;")
        if (idx < 0) return emptyList()
        val tail = text.substring(idx + 6)
        val end = tail.indexOf(';')
        val body = if (end >= 0) tail.substring(0, end) else tail
        return body.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun getPowerOffTimer(): String? {
        val reply = transport.sendFrame(EpsonCtrl.powerOffTimerFrame(), "get_power_off_timer") ?: return null
        val text = String(reply, Charsets.ISO_8859_1)
        val match = Regex("ot:01([0-9A-Fa-f]{2,4});").find(text) ?: return null
        val hex = match.groupValues[1]
        return try {
            val bytes = ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            var mins = 0
            for (i in bytes.indices) {
                mins = mins or ((bytes[i].toInt() and 0xFF) shl (8 * i))
            }
            if (mins == 0) "Disabled (0 min)" else "$mins minutes"
        } catch (_: Exception) {
            null
        }
    }

    fun getPrinterHeadId(): String? {
        if (config.printerHeadIdH.isEmpty() || config.printerHeadIdF.isEmpty()) return null
        val a = readEepromMany(config.printerHeadIdH, "printer_head_id_h")
        val b = readEepromMany(config.printerHeadIdF, "printer_head_id_f")
        if (a.any { it == null } || b.any { it == null }) return null
        val partA = a.joinToString("") { "%02X".format(it) }
        val partB = b.joinToString("") { "%02X".format(it) }
        return "$partA - $partB"
    }

    fun getWifiMacFromEeprom(): String? {
        if (config.wifiMacAddress.isEmpty()) return null
        val bytes = readEepromMany(config.wifiMacAddress, "wifi_mac_address")
        if (bytes.any { it == null }) return null
        return bytes.joinToString("-") { "%02X".format(it) }
    }

    fun readEeprom(address: Int): Int? {
        val frame = EpsonCtrl.eepromReadFrame(config.readKey, address)
        val reply = transport.sendFrame(frame, "read_eeprom(0x%04X)".format(address)) ?: return null
        val (gotAddr, value) = EpsonCtrl.parseEepromReply(reply) ?: return null
        if (gotAddr != address) {
            log?.invoke("EEPROM address mismatch: expected 0x%04X, got 0x%04X".format(address, gotAddr))
            return null
        }
        return value
    }

    /**
     * Test an arbitrary 2-byte EEPROM read key against address 0x0000 (for debugging unknown models).
     */
    fun testReadKey(r1: Int, r2: Int, address: Int = 0x0000): Int? {
        val frame = EpsonCtrl.eepromReadFrame(intArrayOf(r1 and 0xFF, r2 and 0xFF), address)
        val reply = transport.sendFrame(frame, "test_read_key") ?: return null
        val parsed = EpsonCtrl.parseEepromReply(reply) ?: return null
        return if (parsed.first == address) parsed.second else null
    }

    fun readEepromMany(addresses: List<Int>, label: String = "read_eeprom_many"): List<Int?> {
        if (addresses.isEmpty()) return emptyList()
        val frames = addresses.map { EpsonCtrl.eepromReadFrame(config.readKey, it) }
        val replies = transport.sendFrames(frames, label)
        return addresses.mapIndexed { idx, expectedAddr ->
            val reply = replies.getOrNull(idx)
            val parsed = EpsonCtrl.parseEepromReply(reply)
            if (parsed != null && parsed.first == expectedAddr) parsed.second else null
        }
    }

    fun dumpEeprom(start: Int, end: Int): Map<Int, Int?> {
        val addrs = (start..end).toList()
        val values = readEepromMany(addrs, "dump_eeprom")
        return addrs.zip(values).toMap(LinkedHashMap())
    }

    fun writeEeprom(
        address: Int,
        value: Int,
        verify: Boolean = true,
        dryRun: Boolean = false,
        report: MutableList<WriteChange>? = null
    ): Boolean {
        val writeKey = config.writeKey
        if (writeKey == null || writeKey.isEmpty()) {
            log?.invoke("Model ${config.name} has no EEPROM write_key defined.")
            return false
        }
        val previous = if (!dryRun) readEeprom(address) else null
        if (dryRun) {
            log?.invoke(
                "DRY-RUN write EEPROM 0x%04X (%d) <- 0x%02X (%d)".format(address, address, value, value)
            )
            val cur = readEeprom(address)
            report?.add(WriteChange(address, cur, value, cur != value))
            return cur != null
        }

        val frame = EpsonCtrl.eepromWriteFrame(config.readKey, writeKey, address, value)
        val reply = transport.sendFrame(frame, "write_eeprom(0x%04X=0x%02X)".format(address, value))
        if (!EpsonCtrl.writeConfirmed(reply)) {
            log?.invoke(
                "EEPROM write refused at 0x%04X (reply=%s)".format(
                    address,
                    reply?.let { String(it, Charsets.ISO_8859_1) } ?: "none"
                )
            )
            return false
        }

        if (!verify) {
            report?.add(WriteChange(address, previous, value, previous != value))
            return true
        }

        val readBack = readEeprom(address)
        if (readBack == null || readBack != value) {
            log?.invoke(
                "EEPROM write NOT committed at 0x%04X: read back %s, expected 0x%02X".format(
                    address,
                    readBack?.let { "0x%02X".format(it) } ?: "null",
                    value
                )
            )
            return false
        }
        report?.add(WriteChange(address, previous, value, previous != value))
        return true
    }

    /**
     * Trigger service-mode Head Cleaning or Initial Ink Charge / Ink Flush over EPSON-CTRL
     * (`||` opcode `0x84 0x7B 0x42 <data...>`). Works over USB D4 and Wi-Fi SNMP.
     */
    fun runServiceCleaning(
        opName: String,
        data: ByteArray,
        dryRun: Boolean = false
    ): ResetResult {
        val frame = EpsonCtrl.serviceCleanFrame(config.readKey, data)
        if (dryRun) {
            return ResetResult(
                true,
                "Dry run: would send service command '$opName' (${EpsonCtrl.toHex(frame)})."
            )
        }
        val reply = transport.sendFrame(frame, "service_clean($opName)")
        val text = reply?.let { String(it, Charsets.ISO_8859_1) } ?: ""
        return when {
            EpsonCtrl.writeConfirmed(reply) -> ResetResult(
                true,
                "$opName accepted by printer (${text.trim()}). Watch printer LEDs or enable Live Monitor."
            )
            EpsonCtrl.writeRejected(reply) -> ResetResult(
                false,
                "$opName refused by printer (${text.trim()}). Printer may be busy, in error state, " +
                    "or firmware blocks service-mode cleaning over Wi-Fi — try USB OTG or ESC/P-2 Cleaning below."
            )
            reply != null && reply.isNotEmpty() -> ResetResult(
                true,
                "$opName command sent (reply: ${text.trim().ifBlank { EpsonCtrl.toHex(reply) }})."
            )
            else -> ResetResult(
                false,
                "No reply to service command '$opName'. Try ESC/P-2 Head Cleaning / Power Cleaning below."
            )
        }
    }

    fun getSerialNumber(): String? {
        if (config.serialNumberGroups.isEmpty()) return null
        var firstVal: String? = null
        for (group in config.serialNumberGroups) {
            val bytes = readEepromMany(group, "serial_number")
            if (bytes.any { it == null }) return null
            val str = bytes.joinToString("") { (it ?: 0x3F).toChar().toString() }
            if (firstVal != null && firstVal != str) return null
            firstVal = str
        }
        return firstVal
    }

    fun getWasteInkLevels(): Map<String, Double>? {
        if (!config.waste.containsKey("main_waste") && config.waste.isEmpty()) return null
        val order = listOf("main_waste", "borderless_waste", "first_waste", "second_waste", "third_waste")
        val results = linkedMapOf<String, Double>()
        for (key in order) {
            val def = config.waste[key] ?: continue
            val bytes = readEepromMany(def.oids, key)
            if (bytes.any { it == null }) return null
            var raw = 0L
            for (i in bytes.indices.reversed()) {
                raw = (raw shl 8) or ((bytes[i] ?: 0) and 0xFF).toLong()
            }
            val pct = ((raw.toDouble() / def.divider) * 100.0).roundToInt() / 100.0
            results[key] = pct
        }
        return results
    }

    private fun resolveFatalMeaning(kind: String, code: String): String {
        fatalLookup?.invoke(kind, code)?.let { return it }
        fatalCodeMeanings[code]?.let { return it }
        return "Unknown code — check service manual"
    }

    fun getFatalErrorLog(): Pair<Boolean, List<FatalErrorEntry>?> {
        if (config.fatalLog.isNotEmpty()) {
            val entries = mutableListOf<FatalErrorEntry>()
            for (slot in config.fatalLog) {
                val bytes = readEepromMany(slot.registers, slot.name)
                if (bytes.any { it == null }) {
                    return true to null
                }
                var value = 0L
                for (b in bytes) {
                    value = (value shl 8) or ((b ?: 0) and 0xFF).toLong()
                }
                val width = 2 * slot.registers.size
                val code = "0x%0${width}X".format(value)
                val allOnes = (1L shl (8 * slot.registers.size)) - 1L
                val isEmpty = value == 0L || value == allOnes
                val meaning = if (isEmpty) "no error recorded" else resolveFatalMeaning(slot.kind, code)
                entries.add(FatalErrorEntry(slot.kind, slot.name, code, meaning, isEmpty))
            }
            return true to entries
        }

        if (config.lastPrinterFatalErrors.isNotEmpty()) {
            val bytes = readEepromMany(config.lastPrinterFatalErrors, "last_printer_fatal_errors")
            if (bytes.any { it == null }) return true to null
            val entries = config.lastPrinterFatalErrors.mapIndexed { idx, reg ->
                val v = bytes[idx] ?: 0
                val code = "0x%02X".format(v)
                val isEmpty = v == 0 || v == 0xFF
                val meaning = if (isEmpty) "no error recorded" else resolveFatalMeaning("printer", code)
                FatalErrorEntry(
                    kind = "printer",
                    slotName = "Fatal register #${idx + 1} (0x%04X)".format(reg),
                    hexCode = code,
                    meaning = meaning,
                    isEmpty = isEmpty
                )
            }
            return true to entries
        }

        return false to emptyList()
    }

    fun getStats(): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for ((name, oids) in config.stats) {
            val bytes = readEepromMany(oids, name)
            if (bytes.any { it == null }) continue
            var total = 0L
            for (b in bytes) {
                total = (total shl 8) or ((b ?: 0) and 0xFF).toLong()
            }
            val formatted = when (name) {
                "MAC Address" -> {
                    (5 downTo 0).joinToString("-") { shift ->
                        "%02X".format((total ushr (shift * 8)) and 0xFF)
                    }
                }
                "First TI received time" -> decodeFirstTiDate(total.toInt())
                else -> total.toString()
            }
            out[name] = formatted
        }
        // Include ink replacement counters when defined (batched for SNMP speed)
        if (config.inkReplacementCounters.isNotEmpty()) {
            val entries = mutableListOf<Pair<String, Int>>()
            for ((color, subMap) in config.inkReplacementCounters) {
                for ((slotLabel, reg) in subMap) {
                    entries.add("Ink replacement ($color $slotLabel)" to reg)
                }
            }
            val vals = readEepromMany(entries.map { it.second }, "ink_replacement_counters")
            entries.forEachIndexed { idx, (label, _) ->
                vals.getOrNull(idx)?.let { out[label] = it.toString() }
            }
        }
        return out
    }

    fun readReport(timestamp: String): DiagnosticReport {
        val problems = mutableListOf<String>()

        val status = runSafe("Could not read printer status") { getPrinterStatus() }
            .also { (res, err) ->
                if (res == null) problems.add(err ?: "Could not read printer status (no answer)")
            }.first

        val (fatalSupported, fatalEntries) = runSafe("Could not read fatal error log") {
            getFatalErrorLog()
        }.let { (res, err) ->
            if (res == null) {
                if (err != null) problems.add(err)
                (config.fatalLog.isNotEmpty() || config.lastPrinterFatalErrors.isNotEmpty()) to emptyList()
            } else if (res.second == null) {
                problems.add(
                    "Could not read the fatal error log from EEPROM " +
                        "(no answer, or firmware blocks EEPROM reads over Wi-Fi; try USB OTG)."
                )
                res.first to emptyList()
            } else {
                res.first to (res.second ?: emptyList())
            }
        }

        val waste = runSafe("Could not read waste ink counters") { getWasteInkLevels() }.first
        if (waste == null && config.waste.isNotEmpty()) {
            problems.add("Could not read waste ink counters from EEPROM (try USB OTG).")
        }

        val firmware = runSafe("firmware") { getFirmwareVersion() }.first
        val serial = status?.serialNumberInfo?.takeIf { it.isNotBlank() }
            ?: runSafe("serial") { getSerialNumber() }.first
            ?: status?.serialShort?.takeIf { it.isNotBlank() }

        val headId = runSafe("head_id") { getPrinterHeadId() }.first
        val powerOffTimer = runSafe("power_off_timer") { getPowerOffTimer() }.first
        val cartridges = runSafe("cartridges") { getCartridges() }.first ?: emptyList()
        val deviceId = runSafe("device_id") { getDeviceIdentification() }.first ?: emptyMap()
        val snmpInfo = if (!transport.isUsb) {
            runSafe("snmp_info") { transport.readSnmpSummary() }.first ?: emptyMap()
        } else {
            val eepromMac = runSafe("wifi_mac") { getWifiMacFromEeprom() }.first
            if (eepromMac != null) mapOf("Wi-Fi MAC (EEPROM)" to eepromMac) else emptyMap()
        }
        val counters = runSafe("stats") { getStats() }.first ?: emptyMap()

        return DiagnosticReport(
            model = config.name,
            via = transport.description,
            timestamp = timestamp,
            status = status,
            firmware = firmware,
            serial = serial,
            headId = headId,
            powerOffTimer = powerOffTimer,
            cartridges = cartridges,
            deviceId = deviceId,
            snmpInfo = snmpInfo,
            wasteLevels = waste,
            fatalSupported = fatalSupported,
            fatalEntries = fatalEntries,
            counters = counters,
            problems = problems
        )
    }

    fun resetWasteInkLevels(dryRun: Boolean = false): ResetResult {
        if (!config.canWriteEeprom) {
            return ResetResult(false, "Model ${config.name} has no EEPROM write key configured.")
        }
        if (config.rawWasteReset.isEmpty() && !config.waste.containsKey("main_waste")) {
            return ResetResult(false, "Model ${config.name} has no waste counter definition.")
        }

        val changes = mutableListOf<WriteChange>()
        if (dryRun) {
            val targets = if (config.rawWasteReset.isNotEmpty()) {
                config.rawWasteReset
            } else {
                buildMap {
                    config.waste["main_waste"]?.oids?.forEach { put(it, 0) }
                    config.waste["borderless_waste"]?.oids?.forEach { put(it, 0) }
                }
            }
            for ((addr, v) in targets) {
                writeEeprom(addr, v, verify = true, dryRun = true, report = changes)
            }
            return ResetResult(
                true,
                "Dry run complete: verified ${changes.size} EEPROM cell(s) would be written.",
                changes
            )
        }

        for (addr in config.wasteResetCommit.keys) {
            if (readEeprom(addr) == null) {
                return ResetResult(
                    false,
                    "Cannot read waste reset completion flag at 0x%04X; aborting before writing.".format(addr)
                )
            }
        }

        if (config.rawWasteReset.isNotEmpty()) {
            for ((addr, v) in config.rawWasteReset) {
                if (!writeEeprom(addr, v, verify = true, dryRun = false, report = changes)) {
                    return ResetResult(
                        false,
                        "Printer rejected or did not commit write at EEPROM 0x%04X. " +
                            "On newer firmware use USB OTG, or try Temporary Reset.".format(addr),
                        changes
                    )
                }
            }
        } else {
            val oids = (config.waste["main_waste"]?.oids ?: emptyList()) +
                (config.waste["borderless_waste"]?.oids ?: emptyList())
            for (addr in oids) {
                if (!writeEeprom(addr, 0, verify = true, dryRun = false, report = changes)) {
                    return ResetResult(
                        false,
                        "Printer rejected or did not commit write at EEPROM 0x%04X.".format(addr),
                        changes
                    )
                }
            }
        }

        for ((addr, mask) in config.wasteResetCommit) {
            val prev = readEeprom(addr) ?: return ResetResult(
                false,
                "Could not read completion flag at 0x%04X after reset.".format(addr),
                changes
            )
            val next = prev and mask
            if (next != prev) {
                if (!writeEeprom(addr, next, verify = true, dryRun = false, report = changes)) {
                    return ResetResult(
                        false,
                        "Failed to commit waste reset flag at 0x%04X.".format(addr),
                        changes
                    )
                }
            }
        }

        return ResetResult(
            true,
            "Waste ink counters reset and verified (${changes.count { it.changed }}/${changes.size} cells changed). " +
                "Turn the printer off and back on.",
            changes
        )
    }

    fun temporaryResetWaste(mode: Int = 1, dryRun: Boolean = false): ResetResult {
        var serial = runSafe("serial") { getSerialNumber() }.first
        if (serial.isNullOrBlank() || serial.contains('?')) {
            val st = runSafe("status") { getPrinterStatus() }.first
            serial = st?.serialNumberInfo?.takeIf { it.isNotBlank() }
                ?: st?.serialShort?.takeIf { it.isNotBlank() }
        }
        if (serial.isNullOrBlank() || serial.contains('?')) {
            return ResetResult(false, "Could not determine the printer's serial number for temporary reset.")
        }
        if (dryRun) {
            return ResetResult(true, "Dry run: would send temporary reset (rw, mode=$mode) for serial $serial.")
        }
        val frame = EpsonCtrl.rwFrame(serial, mode = mode)
        val reply = transport.sendFrame(frame, "temporary_reset_waste")
        val text = reply?.let { String(it, Charsets.ISO_8859_1) } ?: ""
        val ok = text.contains("rw:") && text.contains(":OK;")
        return if (ok) {
            ResetResult(true, "Temporary reset accepted (serial $serial). Turn the printer off and back on.")
        } else {
            ResetResult(
                false,
                "Printer did not confirm temporary reset (reply: ${text.ifBlank { "none" }})."
            )
        }
    }

    fun sendRawCommand(command: String, payload: ByteArray): ByteArray? {
        val frame = EpsonCtrl.packetCommand(command, payload)
        return transport.sendFrame(frame, "raw($command)")
    }

    private inline fun <T> runSafe(label: String, block: () -> T): Pair<T?, String?> {
        return try {
            block() to null
        } catch (e: Exception) {
            log?.invoke("$label: ${e.message}")
            null to "$label: ${e.message}"
        }
    }

    override fun close() {
        transport.close()
    }

    companion object {
        val WASTE_LABELS = mapOf(
            "main_waste" to "Main pad",
            "borderless_waste" to "Borderless pad",
            "first_waste" to "First pad",
            "second_waste" to "Second pad",
            "third_waste" to "Third pad"
        )

        fun decodeFirstTiDate(ftrt: Int): String {
            return try {
                val year = 2000 + ftrt / (16 * 32)
                val month = (ftrt - (year - 2000) * 16 * 32) / 32
                val day = ftrt - (year - 2000) * 16 * 32 - 32 * month
                LocalDate.of(year, month, day)
                    .format(DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.US))
            } catch (_: Exception) {
                "?"
            }
        }

        fun formatReportText(rep: DiagnosticReport): String = buildString {
            appendLine("Epson Printer Doctor report — ${rep.model} via ${rep.via} — ${rep.timestamp}")
            appendLine("Firmware: ${rep.firmware ?: "?"}   Serial: ${rep.serial ?: "?"}")
            rep.headId?.let { appendLine("Printhead ID: $it") }
            rep.powerOffTimer?.let { appendLine("Power-off timer: $it") }
            if (rep.cartridges.isNotEmpty()) appendLine("Cartridges: ${rep.cartridges.joinToString(", ")}")
            appendLine()
            appendLine("Status:   ${rep.status?.statusText ?: "no answer"}")
            appendLine("Error:    ${rep.status?.errorText ?: "none"}")
            if (!rep.status?.warnings.isNullOrEmpty()) {
                appendLine("Warnings: ${rep.status?.warnings?.joinToString("; ")}")
            }
            rep.status?.paperJam?.let { appendLine("Paper jam: $it") }
            rep.status?.trayOpen?.let { appendLine("Tray:      $it") }
            rep.status?.temperature?.let { appendLine("Temp:      $it") }
            if (rep.deviceId.isNotEmpty()) {
                appendLine("Device ID:")
                for ((k, v) in rep.deviceId) appendLine("  $k: $v")
            }
            if (rep.snmpInfo.isNotEmpty()) {
                appendLine("SNMP Info:")
                for ((k, v) in rep.snmpInfo) appendLine("  $k: $v")
            }
            if (rep.fatalSupported) {
                if (rep.fatalEntries.isNotEmpty()) {
                    appendLine("Fatal error log (#1 = most recent):")
                    for (f in rep.fatalEntries) {
                        appendLine("  %-36s %-8s %s".format(f.slotName, f.hexCode, f.meaning))
                    }
                }
            } else {
                appendLine("Fatal error log: not defined for this model")
            }
            for (pr in rep.problems) {
                appendLine("! $pr")
            }
            appendLine()
            appendLine("Ink:")
            for (ink in rep.status?.inkLevels ?: emptyList()) {
                appendLine("  ${ink.inkColorName}: ${ink.percent}%")
            }
            appendLine("Waste ink pads:")
            for ((k, v) in rep.wasteLevels ?: emptyMap()) {
                appendLine("  ${WASTE_LABELS[k] ?: k}: $v%")
            }
            appendLine("Counters:")
            for ((k, v) in rep.counters) {
                appendLine("  $k: $v")
            }
        }
    }
}
