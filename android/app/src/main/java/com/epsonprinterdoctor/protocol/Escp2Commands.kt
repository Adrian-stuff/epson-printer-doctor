package com.epsonprinterdoctor.protocol

import java.io.ByteArrayOutputStream
import java.time.LocalDateTime

/**
 * ESC/P-2 Remote Mode & Service maintenance command generator.
 *
 * Ports `epson_escp2/epson_encode.py` (`clean_nozzles`, `check_nozzles`, `test_color_pattern`)
 * and adds service-mode `ESC |` cleaning/ink-charge sequences plus page feed / printer init.
 */
object Escp2Commands {
    val INITIALIZE_PRINTER: ByteArray = byteArrayOf(0x1B, '@'.code.toByte())
    val FF: ByteArray = byteArrayOf(0x0C)
    val EXIT_PACKET_MODE: ByteArray =
        byteArrayOf(0x00, 0x00, 0x00, 0x1B, 0x01) +
            "@EJL 1284.4\n@EJL     \n".toByteArray(Charsets.US_ASCII)
    val REMOTE_MODE: ByteArray =
        byteArrayOf(0x1B) + remoteCmd("(R", byteArrayOf(0x00) + "REMOTE1".toByteArray(Charsets.US_ASCII))
    val ENTER_REMOTE_MODE: ByteArray = INITIALIZE_PRINTER + INITIALIZE_PRINTER + REMOTE_MODE
    val EXIT_REMOTE_MODE: ByteArray = byteArrayOf(0x1B, 0x00, 0x00, 0x00)
    val JOB_END: ByteArray = remoteCmd("JE", byteArrayOf(0x00))
    val LOAD_DEFAULTS: ByteArray = remoteCmd("LD", ByteArray(0))

    fun remoteCmd(cmd: String, args: ByteArray): ByteArray {
        require(cmd.length == 2) { "ESC/P-2 remote command must be 2 ASCII chars" }
        val len = args.size
        val out = ByteArray(4 + len)
        out[0] = cmd[0].code.toByte()
        out[1] = cmd[1].code.toByte()
        out[2] = (len and 0xFF).toByte()
        out[3] = ((len ushr 8) and 0xFF).toByte()
        System.arraycopy(args, 0, out, 4, len)
        return out
    }

    /**
     * Synchronize printer RTC via `TI` command (matches `EpsonEscp2.set_timer()`).
     */
    fun setTimer(now: LocalDateTime = LocalDateTime.now()): ByteArray {
        val year = now.year
        return remoteCmd(
            "TI",
            byteArrayOf(
                0x00,
                ((year ushr 8) and 0xFF).toByte(),
                (year and 0xFF).toByte(),
                now.monthValue.toByte(),
                now.dayOfMonth.toByte(),
                now.hour.toByte(),
                now.minute.toByte(),
                now.second.toByte()
            )
        )
    }

    /**
     * Standard ESC/P-2 Remote Mode Head Cleaning (`CH`) & Power Cleaning (`group | 0x10`).
     *
     * @param groupIndex 0 = All nozzles, 1 = Black, 2 = Color (C/M/Y), 3..5 = extended groups
     * @param powerClean if true, ORs `0x10` into group to trigger Power Cleaning (heavy ink purge)
     */
    fun cleanNozzles(
        groupIndex: Int = 0,
        powerClean: Boolean = false,
        now: LocalDateTime = LocalDateTime.now()
    ): ByteArray {
        require(groupIndex in 0..5) { "groupIndex must be 0..5, got $groupIndex" }
        val groupByte = (if (powerClean) (groupIndex or 0x10) else groupIndex).toByte()
        val out = ByteArrayOutputStream()
        out.write(EXIT_PACKET_MODE)
        out.write(ENTER_REMOTE_MODE)
        out.write(setTimer(now))
        out.write(remoteCmd("CH", byteArrayOf(0x00, groupByte)))
        out.write(EXIT_REMOTE_MODE)
        out.write(ENTER_REMOTE_MODE)
        out.write(JOB_END)
        out.write(EXIT_REMOTE_MODE)
        return out.toByteArray()
    }

    /**
     * Service-mode cleaning / ink charge / ink flush wrapped in an ESC/P-2 `ESC |` print stream:
     *   `ESC @` + `1B 7C 00 <lenLE16> <readKey[0]> <readKey[1]> 84 7B 42 <data...>`
     * Matches `epson_escp2` lines 1072 / 1077.
     */
    fun serviceCleaningPrintStream(readKey: IntArray, data: ByteArray): ByteArray {
        val payload = EpsonCtrl.serviceCleanPayload(readKey, data)
        val len = payload.size
        val out = ByteArrayOutputStream()
        out.write(EXIT_PACKET_MODE)
        out.write(INITIALIZE_PRINTER)
        out.write(0x1B)
        out.write(0x7C)
        out.write(0x00)
        out.write(len and 0xFF)
        out.write((len ushr 8) and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    /**
     * Print built-in Nozzle Check pattern (`NC`).
     * @param type 0 = standard (`00 00`), 1 = alternate (`00 10`)
     */
    fun nozzleCheck(type: Int = 0): ByteArray {
        val ncArgs = if (type == 1) byteArrayOf(0x00, 0x10) else byteArrayOf(0x00, 0x00)
        val out = ByteArrayOutputStream()
        out.write(EXIT_PACKET_MODE)
        out.write(ENTER_REMOTE_MODE)
        out.write(remoteCmd("NC", ncArgs))
        out.write(EXIT_REMOTE_MODE)
        out.write(JOB_END)
        return out.toByteArray()
    }

    /**
     * Feed / eject the current sheet of paper.
     */
    fun formFeed(): ByteArray =
        EXIT_PACKET_MODE + INITIALIZE_PRINTER + byteArrayOf('\r'.code.toByte()) + FF

    /**
     * Reset printer job state / load defaults cleanly.
     */
    fun resetJobState(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(EXIT_PACKET_MODE)
        out.write(INITIALIZE_PRINTER)
        out.write(REMOTE_MODE)
        out.write(LOAD_DEFAULTS)
        out.write(JOB_END)
        out.write(EXIT_REMOTE_MODE)
        return out.toByteArray()
    }

    /**
     * One-page CMYK color + VSD droplet test pattern ported from `epson_escp2.test_color_pattern()`.
     */
    fun colorTestPattern(): ByteArray {
        val triBlack = hex("1b6900010250008000")
        val triMagenta = hex("1b6901010250002a00")
        val triYellow = hex("1b6904010250002a00")
        val triCyan = hex("1b6902010250002a00")
        val setHPos = hex("1b28240400")
        val setVPos = hex("1b28760400")
        val useMono = hex("1b284b02000001")
        val useColor = hex("1b284b02000000")

        val patLarge = hex("d9ff")
        val patMedium = hex("d9aa")
        val patSmall = hex("d955")
        val patNoDots = hex("d900d900")

        val patLargeAlt = patLarge + patNoDots + patLarge
        val patMediumAlt = patMedium + patNoDots + patMedium
        val patSmallAlt = patSmall + patNoDots + patSmall

        data class Segment(
            val label: ByteArray,
            val vsdByte: Byte,
            val alt: ByteArray,
            val solid: ByteArray
        )

        val segments = listOf(
            Segment(EXIT_REMOTE_MODE + "\r\n\r\nEconomy\r\n".toByteArray(), 0x10, patLargeAlt, patLarge),
            Segment(INITIALIZE_PRINTER + "\r\n\n\n\nVSD1 - Medium - Normal\r\n".toByteArray(), 0x11, patMediumAlt, patMedium),
            Segment(INITIALIZE_PRINTER + "\r\n\n\n\nVSD2 - Medium - Fine\r\n".toByteArray(), 0x12, patMediumAlt, patMedium),
            Segment(INITIALIZE_PRINTER + "\r\n\n\n\nVSD3 - Large - Super Fine\r\n".toByteArray(), 0x13, patLargeAlt, patLarge),
            Segment(INITIALIZE_PRINTER + "\r\n\n\n\nVSD3 - Small - Super Fine\r\n".toByteArray(), 0x13, patSmallAlt, patSmall)
        )

        val out = ByteArrayOutputStream()
        out.write(EXIT_PACKET_MODE)
        out.write(INITIALIZE_PRINTER)
        out.write(REMOTE_MODE)
        out.write(remoteCmd("NC", byteArrayOf(0x00, 0x00)))

        for (seg in segments) {
            out.write(seg.label)
            out.write(hex("1b2847010001")) // Graphics mode
            out.write(hex("1b28550500010101a005")) // 360 DPI units
            out.write(hex("1b28430400c6410000")) // Page length A4
            out.write(hex("1b28630800ffffffffc6410000")) // Page format
            out.write(hex("1b28530800822e0000c6410000")) // Paper dimensions A4
            out.write(hex("1b2844040068010301")) // Raster resolution
            out.write(byteArrayOf(0x1B, 0x28, 0x65, 0x02, 0x00, 0x00, seg.vsdByte)) // Drop size
            out.write(hex("1b5502")) // Auto direction
            out.write(useMono)
            out.write(setVPos + hex("00010000"))

            // Block 1: Black alternating
            out.write(setHPos + hex("00010000"))
            out.write(triBlack)
            repeat(64) { out.write(seg.alt) }

            // Block 2: M/Y/C alternating
            out.write(useColor + setHPos + hex("80060000"))
            out.write(triMagenta)
            repeat(21) { out.write(seg.alt) }
            out.write(setHPos + hex("80060000"))
            out.write(triYellow)
            repeat(21) { out.write(seg.alt) }
            out.write(setHPos + hex("80060000"))
            out.write(triCyan)
            repeat(21) { out.write(seg.alt) }

            // Block 3: Black solid
            out.write(useMono + setHPos + hex("000c0000"))
            out.write(triBlack)
            repeat(256) { out.write(seg.solid) }

            // Block 4: M/Y/C solid
            out.write(useColor + setHPos + hex("80110000"))
            out.write(triMagenta)
            repeat(84) { out.write(seg.solid) }
            out.write(setHPos + hex("80110000"))
            out.write(triYellow)
            repeat(84) { out.write(seg.solid) }
            out.write(setHPos + hex("80110000"))
            out.write(triCyan)
            repeat(84) { out.write(seg.solid) }

            out.write(setVPos + hex("00030000"))
        }

        out.write(INITIALIZE_PRINTER)
        out.write("\r\n\n\nEpson Printer Doctor - Color Test Pattern\r\n".toByteArray(Charsets.US_ASCII))
        out.write(INITIALIZE_PRINTER)
        out.write('\r'.code)
        out.write(FF)
        out.write(INITIALIZE_PRINTER)
        out.write(REMOTE_MODE)
        out.write(LOAD_DEFAULTS)
        out.write(EXIT_REMOTE_MODE)
        out.write(INITIALIZE_PRINTER)
        out.write(REMOTE_MODE)
        out.write(LOAD_DEFAULTS)
        out.write(JOB_END)
        out.write(EXIT_REMOTE_MODE)
        return out.toByteArray()
    }

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
