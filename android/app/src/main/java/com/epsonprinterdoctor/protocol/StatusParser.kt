package com.epsonprinterdoctor.protocol

/**
 * Decoded `@BDC ST2` status response from an Epson printer.
 * Direct port of `EpsonPrinter.status_parser()` in `epson_print_conf.py`.
 */
data class InkLevel(
    val cartridgeCode: Int,
    val inkColorCode: Int,
    val cartridgeName: String,
    val inkColorName: String,
    val percent: Int
)

data class PrinterStatus(
    val statusCode: Int? = null,
    val statusText: String? = null,
    val ready: Boolean = false,
    val errorCode: Int? = null,
    val errorText: String? = null,
    val warnings: List<String> = emptyList(),
    val inkLevels: List<InkLevel> = emptyList(),
    val serialNumberInfo: String? = null,
    val serialShort: String? = null,
    val paperJam: String? = null,
    val paperPath: String? = null,
    val trayOpen: String? = null,
    val temperature: String? = null,
    val interfaceStatus: String? = null,
    val maintenanceBoxes: List<String> = emptyList(),
    val paperCounts: Map<String, Int> = emptyMap(),
    val rawExtras: Map<String, String> = emptyMap()
)

object StatusParser {
    private val COLOUR_IDS = mapOf(
        0x01 to "Black",
        0x03 to "Cyan",
        0x04 to "Magenta",
        0x05 to "Yellow",
        0x06 to "Light Cyan",
        0x07 to "Light Magenta",
        0x0A to "Light Black",
        0x0B to "Matte Black",
        0x0F to "Light Light Black",
        0x10 to "Orange",
        0x11 to "Green"
    )

    private val INK_COLOR_IDS = mapOf(
        0x00 to "Black",
        0x01 to "Cyan",
        0x02 to "Magenta",
        0x03 to "Yellow",
        0x04 to "Light Cyan",
        0x05 to "Light Magenta",
        0x06 to "Dark Yellow",
        0x07 to "Grey",
        0x08 to "Light Black",
        0x09 to "Red",
        0x0A to "Blue",
        0x0B to "Gloss Optimizer",
        0x0C to "Light Grey",
        0x0D to "Orange"
    )

    private val STATUS_IDS = mapOf(
        0x00 to "Error",
        0x01 to "Self Printing",
        0x02 to "Busy",
        0x03 to "Waiting",
        0x04 to "Idle (ready to print)",
        0x05 to "Paused",
        0x07 to "Cleaning",
        0x08 to "Factory shipment (not initialized)",
        0x0A to "Shutdown",
        0x0F to "Nozzle Check",
        0x11 to "Charging"
    )

    private val ERRCODE_IDS = mapOf(
        0x00 to "Fatal error",
        0x01 to "Other I/F is selected",
        0x02 to "Cover Open",
        0x04 to "Paper jam",
        0x05 to "Ink out",
        0x06 to "Paper out",
        0x0C to "Paper size or paper type or paper path error",
        0x10 to "Ink overflow error (Waste ink pad counter overflow)",
        0x11 to "Wait return from the tear-off position",
        0x12 to "Double Feed",
        0x1A to "Cartridge cover is opened error",
        0x1C to "Cutter error (Fatal Error)",
        0x1D to "Cutter jam error (recoverable)",
        0x22 to "Maintenance cartridge is missing error",
        0x25 to "Rear cover is opened error",
        0x29 to "CD-R tray is out error",
        0x2A to "Memory Card loading Error",
        0x2B to "Tray cover is opened",
        0x2C to "Ink cartridge overflow error",
        0x2F to "Battery abnormal voltage error",
        0x30 to "Battery abnormal temperature error",
        0x31 to "Battery is empty error",
        0x33 to "Initial filling is impossible error",
        0x36 to "Maintenance cartridge cover is opened error",
        0x37 to "Scanner or front cover is opened error",
        0x41 to "Maintenance request",
        0x47 to "Printing disable error",
        0x4A to "Maintenance Box near End error",
        0x4B to "Driver mismatch error"
    )

    private val WARNING_IDS = mapOf(
        0x10 to "Ink low (Black or Yellow)",
        0x11 to "Ink low (Magenta)",
        0x12 to "Ink low (Yellow or Cyan)",
        0x13 to "Ink low (Cyan or Matte Black)",
        0x14 to "Ink low (Photo Black)",
        0x15 to "Ink low (Red)",
        0x16 to "Ink low (Blue)",
        0x17 to "Ink low (Gloss optimizer)",
        0x44 to "Black print mode",
        0x51 to "Cleaning Disabled (Cyan)",
        0x52 to "Cleaning Disabled (Magenta)",
        0x53 to "Cleaning Disabled (Yellow)",
        0x54 to "Cleaning Disabled (Black)"
    )

    private val HEADER_EXACT = byteArrayOf(0x00) + "@BDC ST2\r\n".toByteArray(Charsets.US_ASCII)
    private val HEADER_SEARCH = "BDC ST2\r\n".toByteArray(Charsets.US_ASCII)

    fun parse(rawData: ByteArray): PrinterStatus? {
        if (rawData.size < 16) return null
        val data = if (rawData.size >= 11 && rawData.copyOfRange(0, 11).contentEquals(HEADER_EXACT)) {
            rawData
        } else {
            val start = indexOf(rawData, HEADER_SEARCH)
            if (start < 0) return null
            byteArrayOf(0x00, 0x00) + rawData.copyOfRange(start, rawData.size)
        }
        if (data.size < 13) return null
        val payloadLen = (data[11].toInt() and 0xFF) or ((data[12].toInt() and 0xFF) shl 8)
        if (data.size - 13 < payloadLen) return null

        var pos = 13
        val end = 13 + payloadLen

        var statusCode: Int? = null
        var statusText: String? = null
        var ready = false
        var errorCode: Int? = null
        var errorText: String? = null
        val warnings = mutableListOf<String>()
        val inkLevels = mutableListOf<InkLevel>()
        var serialNumberInfo: String? = null
        var serialShort: String? = null
        var paperJam: String? = null
        var paperPath: String? = null
        var trayOpen: String? = null
        var temperature: String? = null
        var interfaceStatus: String? = null
        val maintenanceBoxes = mutableListOf<String>()
        val paperCounts = linkedMapOf<String, Int>()
        val rawExtras = linkedMapOf<String, String>()

        while (pos < end) {
            if (end - pos < 2) break
            val ftype = data[pos++].toInt() and 0xFF
            val length = data[pos++].toInt() and 0xFF
            if (pos + length > end) break
            val item = data.copyOfRange(pos, pos + length)
            pos += length

            when (ftype) {
                0x01 -> if (item.isNotEmpty()) {
                    val code = item[0].toInt() and 0xFF
                    statusCode = code
                    statusText = STATUS_IDS[code] ?: "unknown: $code"
                    ready = code == 3 || code == 4
                }
                0x02 -> if (item.isNotEmpty()) {
                    val code = item[0].toInt() and 0xFF
                    errorCode = code
                    errorText = ERRCODE_IDS[code] ?: "unknown: $code"
                }
                0x03 -> if (item.isNotEmpty()) {
                    rawExtras["Self Print"] =
                        if ((item[0].toInt() and 0xFF) == 0) "Nozzle test printing"
                        else EpsonCtrl.toHex(item)
                }
                0x04 -> {
                    for (b in item) {
                        val code = b.toInt() and 0xFF
                        warnings.add(WARNING_IDS[code] ?: "unknown: $code")
                    }
                }
                0x06 -> {
                    paperPath = when {
                        item.contentEquals(byteArrayOf(0x01, 0xFF.toByte())) -> "Cut sheet (Rear)"
                        item.contentEquals(byteArrayOf(0x03, 0x01)) -> "Roll paper"
                        item.contentEquals(byteArrayOf(0x03, 0x02)) -> "Photo Album"
                        item.contentEquals(byteArrayOf(0x02, 0x01, 0x00)) -> "Cut Sheet (Auto Select)"
                        item.contentEquals(byteArrayOf(0x02, 0x01)) -> "CD-R, cardboard"
                        else -> EpsonCtrl.toHex(item)
                    }
                }
                0x0C -> if (item.isNotEmpty()) {
                    rawExtras["Cleaning Time"] = "${readLittleEndianInt(item)} s"
                }
                0x0F -> if (item.isNotEmpty()) {
                    val colourLen = item[0].toInt() and 0xFF
                    if (colourLen >= 3) {
                        var offset = 1
                        while (offset + 2 < length) {
                            val colour = item[offset].toInt() and 0xFF
                            val inkColor = item[offset + 1].toInt() and 0xFF
                            val level = item[offset + 2].toInt() and 0xFF
                            offset += colourLen
                            val cartName = COLOUR_IDS[colour] ?: "0x%X".format(colour)
                            val inkName = INK_COLOR_IDS[inkColor] ?: "0x%X".format(inkColor)
                            inkLevels.add(InkLevel(colour, inkColor, cartName, inkName, level))
                        }
                    }
                }
                0x18 -> {
                    trayOpen = when {
                        item.contentEquals(byteArrayOf(0x02)) -> "Closed"
                        item.contentEquals(byteArrayOf(0x03)) -> "Open"
                        else -> EpsonCtrl.toHex(item)
                    }
                }
                0x1C -> {
                    temperature = when {
                        item.contentEquals(byteArrayOf(0x01)) -> "Higher than 40°C"
                        item.contentEquals(byteArrayOf(0x00)) -> "Lower than 40°C"
                        else -> EpsonCtrl.toHex(item)
                    }
                }
                0x1F -> {
                    serialShort = String(item, Charsets.ISO_8859_1).trim('\u0000', ' ')
                }
                0x35 -> {
                    paperJam = when {
                        item.contentEquals(byteArrayOf(0x00)) -> "No jams"
                        item.contentEquals(byteArrayOf(0x01)) -> "Paper jammed at ejecting"
                        item.contentEquals(byteArrayOf(0x02)) -> "Paper jam in rear ASF or no feed"
                        item.contentEquals(byteArrayOf(0x80.toByte())) -> "No papers at rear ASF"
                        else -> EpsonCtrl.toHex(item)
                    }
                }
                0x36 -> if (length == 20) {
                    paperCounts["Normal"] = readLittleEndianInt(item, 0, 4)
                    paperCounts["Page"] = readLittleEndianInt(item, 4, 4)
                    paperCounts["Color"] = readLittleEndianInt(item, 8, 4)
                    paperCounts["Monochrome"] = readLittleEndianInt(item, 12, 4)
                    paperCounts["Blank"] = readLittleEndianInt(item, 16, 4)
                }
                0x37 -> if (item.isNotEmpty()) {
                    val numBytes = item[0].toInt() and 0xFF
                    if (numBytes in 1..2) {
                        var j = 1
                        var i = 1
                        while (i < length) {
                            val state = item[i].toInt() and 0xFF
                            val label = when (state) {
                                0 -> "not full (0)"
                                1 -> "near full (1)"
                                2 -> "full (2)"
                                else -> "unknown ($state)"
                            }
                            val resets = if (numBytes > 1 && i + 1 < length) {
                                " [resets: ${item[i + 1].toInt() and 0xFF}]"
                            } else ""
                            maintenanceBoxes.add("Box $j: $label$resets")
                            i += numBytes
                            j++
                        }
                    }
                }
                0x3D -> {
                    interfaceStatus = when {
                        item.contentEquals(byteArrayOf(0x00)) -> "Available to accept data and reply"
                        item.contentEquals(byteArrayOf(0x01)) -> "Not available to accept data"
                        else -> EpsonCtrl.toHex(item)
                    }
                }
                0x40 -> {
                    serialNumberInfo = String(item, Charsets.ISO_8859_1).trim('\u0000', ' ')
                }
                0x45 -> if (length == 4) {
                    rawExtras["Ink Replacements"] =
                        "K=${item[0].toInt() and 0xFF}, C=${item[1].toInt() and 0xFF}, " +
                            "M=${item[2].toInt() and 0xFF}, Y=${item[3].toInt() and 0xFF}"
                }
                0x46 -> if (length == 1) {
                    rawExtras["Maintenance Box Replacements"] = "${item[0].toInt() and 0xFF}"
                }
            }
        }

        return PrinterStatus(
            statusCode = statusCode,
            statusText = statusText,
            ready = ready,
            errorCode = errorCode,
            errorText = errorText,
            warnings = warnings,
            inkLevels = inkLevels,
            serialNumberInfo = serialNumberInfo,
            serialShort = serialShort,
            paperJam = paperJam,
            paperPath = paperPath,
            trayOpen = trayOpen,
            temperature = temperature,
            interfaceStatus = interfaceStatus,
            maintenanceBoxes = maintenanceBoxes,
            paperCounts = paperCounts,
            rawExtras = rawExtras
        )
    }

    private fun readLittleEndianInt(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size): Int {
        var result = 0
        for (i in 0 until minOf(len, 4)) {
            result = result or ((bytes[offset + i].toInt() and 0xFF) shl (8 * i))
        }
        return result
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
