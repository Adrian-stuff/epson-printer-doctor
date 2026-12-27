package com.epsonprinterdoctor.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class EpsonProtocolTest {

    @Test
    fun epsonCtrlOpcodeAndCaesarParityWithPython() {
        assertEquals("41 BE A0", EpsonCtrl.toHex(EpsonCtrl.opcodeTriplet('A'.code)))
        assertEquals("42 BD 21", EpsonCtrl.toHex(EpsonCtrl.opcodeTriplet('B'.code)))

        // Caesar cipher: "Maribaya" -> "Nbsjcbzb", zero stays zero
        assertEquals(
            "Nbsjcbzb",
            String(EpsonCtrl.caesar("Maribaya".toByteArray(Charsets.US_ASCII)), Charsets.US_ASCII)
        )
        assertArrayEquals(
            byteArrayOf(0x00, 0x42, 0x00),
            EpsonCtrl.caesar(byteArrayOf(0x00, 0x41, 0x00))
        )
    }

    @Test
    fun epsonCtrlFramesAndOidsMatchUpstream() {
        assertEquals(
            "1.3.6.1.4.1.1248.1.2.2.44.1.1.2.1.115.116.1.0.1",
            EpsonCtrl.snmpOidForFrame(EpsonCtrl.statusFrame())
        )

        val readFrame = EpsonCtrl.eepromReadFrame(intArrayOf(0x4A, 0x36), 0x0030)
        assertEquals("7C 7C 07 00 4A 36 41 BE A0 30 00", EpsonCtrl.toHex(readFrame))
        assertEquals(
            "1.3.6.1.4.1.1248.1.2.2.44.1.1.2.1.124.124.7.0.74.54.65.190.160.48.0",
            EpsonCtrl.snmpOidForFrame(readFrame)
        )

        // Round-trip OID -> bytes
        val parsed = EpsonCtrl.parseSnmpOid(EpsonCtrl.snmpOidForFrame(readFrame))
        assertArrayEquals(readFrame, parsed)

        val writeFrame = EpsonCtrl.eepromWriteFrame(
            intArrayOf(0x4A, 0x36),
            "Maribaya".toByteArray(Charsets.US_ASCII),
            0x0030,
            0x00
        )
        // 7C 7C 10 00 4A 36 42 BD 21 30 00 00 + "Nbsjcbzb"
        assertEquals(20, writeFrame.size)
        assertEquals("7C 7C 10 00 4A 36 42 BD 21 30 00 00", EpsonCtrl.toHex(writeFrame.copyOfRange(0, 12)))
        assertEquals("Nbsjcbzb", String(writeFrame.copyOfRange(12, 20), Charsets.US_ASCII))
    }

    @Test
    fun epsonCtrlReplyParsingHandlesPaddedUnpaddedAndRefusals() {
        val padded = byteArrayOf(0x00) + "@BDC PS\r\nEE:0032AC;\u000C".toByteArray(Charsets.ISO_8859_1)
        assertEquals(0x0032 to 0xAC, EpsonCtrl.parseEepromReply(padded))

        val unpadded = "@BDC PS\r\nEE:01660F;\u000C".toByteArray(Charsets.ISO_8859_1)
        assertEquals(0x0166 to 0x0F, EpsonCtrl.parseEepromReply(unpadded))

        val refusal = "||:41:NA;\u000C".toByteArray(Charsets.ISO_8859_1)
        assertFalse(EpsonCtrl.isInvalidResponse(refusal))
        assertNull(EpsonCtrl.parseEepromReply(refusal))

        val writeOk = "||:42:OK;\u000C".toByteArray(Charsets.ISO_8859_1)
        assertTrue(EpsonCtrl.writeConfirmed(writeOk))
        assertFalse(EpsonCtrl.writeConfirmed(refusal))
    }

    @Test
    fun snmpOidAndResponseBerRoundTrip() {
        val oid = "1.3.6.1.4.1.1248.1.2.2.44.1.1.2.1.124.124.7.0.74.54.65.190.160.48.0"
        val encodedOidTlv = SnmpClient.encodeOid(oid)
        // Strip TLV header (tag 0x06 + length)
        val oidContent = encodedOidTlv.copyOfRange(2, encodedOidTlv.size)
        assertEquals(oid, SnmpClient.decodeOid(oidContent))

        // Verify GET request encoding produces valid ASN.1 sequence
        val req = SnmpClient.encodeGetRequest(42, "public", listOf(oid))
        assertEquals(0x30, req[0].toInt() and 0xFF)

        // Build a synthetic SNMP v1 GetResponse PDU and decode it
        val payload = byteArrayOf(0x00) + "@BDC PS\r\nEE:00303B;\u000C".toByteArray(Charsets.ISO_8859_1)
        val respPacket = buildSyntheticSnmpResponse(42, oid, payload)
        val decoded = SnmpClient.decodeGetResponse(respPacket)
        assertEquals(42, decoded.requestId)
        assertEquals(0, decoded.errorStatus)
        assertEquals(1, decoded.varBinds.size)
        assertEquals(oid, decoded.varBinds[0].oid)
        val octets = decoded.varBinds[0].value as SnmpClient.SnmpValue.OctetString
        assertArrayEquals(payload, octets.bytes)
    }

    @Test
    fun d4SessionNegotiatesRev10HandlesZlpAndFallsBackAcrossInterfaces() {
        val mockTransport = FakeD4Transport(
            silentInterfaces = 1, // iface 0 stays silent, iface 1 speaks D4 rev 0x10
            zlpBeforeEachPacket = 2
        )
        val fastTimeouts = D4Timeouts(
            drainMs = 10,
            enterMs = 50,
            initMs = 80,
            openMs = 80,
            creditMs = 50,
            creditAckMs = 30,
            replyMs = 100,
            writeMs = 100,
            enterPauseMs = 0
        )

        val session = D4Session.connectWithFallback(mockTransport, fastTimeouts)
        session.use { s ->
            assertTrue(s.connected)
            assertEquals(D4Session.REVISION_0X10, s.revision)
            assertEquals(1, mockTransport.currentInterface)

            val reply = s.request(EpsonCtrl.versionFrame())
            assertNotNull(reply)
            assertTrue(String(reply!!, Charsets.ISO_8859_1).contains("vi:00:RF11I5;"))
        }
    }

    @Test
    fun statusParserDecodesSt2BinaryPayload() {
        val st2 = buildSt2Payload(
            status = 0x00, // Error
            errCode = 0x10, // Waste ink pad overflow
            warnings = byteArrayOf(0x10, 0x12),
            inks = listOf(
                Triple(0x01, 0x00, 82),
                Triple(0x03, 0x01, 45),
                Triple(0x04, 0x02, 12),
                Triple(0x05, 0x03, 60)
            ),
            serial = "X58K012345"
        )
        val parsed = StatusParser.parse(st2)
        assertNotNull(parsed)
        assertEquals("Error", parsed!!.statusText)
        assertFalse(parsed.ready)
        assertEquals("Ink overflow error (Waste ink pad counter overflow)", parsed.errorText)
        assertEquals(2, parsed.warnings.size)
        assertEquals(4, parsed.inkLevels.size)
        assertEquals("Black", parsed.inkLevels[0].inkColorName)
        assertEquals(82, parsed.inkLevels[0].percent)
        assertEquals("Magenta", parsed.inkLevels[2].inkColorName)
        assertEquals(12, parsed.inkLevels[2].percent)
        assertEquals("X58K012345", parsed.serialNumberInfo)
    }

    @Test
    fun modelDatabaseAndEndToEndPrinterDiagnosticsAndWasteReset() {
        val assetsDir = findAssetsDir()
        val db = ModelDatabase.parse(
            File(assetsDir, "models.json").readText(),
            File(assetsDir, "fatal_codes.json").readText()
        )
        assertTrue("Expected >200 models in models.json", db.models.size > 200)
        assertEquals("L3250", db.canonicalModel("EPSON L3250 Series"))
        assertEquals("L3110", db.canonicalModel("EPSON_L3110_Series"))
        assertEquals("XP-205", db.canonicalModel("XP-205"))

        val l3250 = db.get("L3250")!!
        val fakeEeprom = mutableMapOf<Int, Int>()
        // Seed main_waste oids for L3250 (e.g. raw = 5000)
        val mainWasteOids = l3250.waste["main_waste"]!!.oids
        fakeEeprom[mainWasteOids[0]] = 0x88
        fakeEeprom[mainWasteOids[1]] = 0x13
        if (mainWasteOids.size > 2) fakeEeprom[mainWasteOids[2]] = 0x00

        // Seed borderless & third waste to 0
        l3250.waste.values.forEach { w -> w.oids.forEach { fakeEeprom.putIfAbsent(it, 0) } }
        // Seed raw_waste_reset cells
        l3250.rawWasteReset.keys.forEach { fakeEeprom.putIfAbsent(it, 0x11) }
        // Seed first fatal log slot to 0x0002, rest to 0x0000
        l3250.fatalLog.forEachIndexed { idx, slot ->
            slot.registers.forEachIndexed { rIdx, reg ->
                fakeEeprom[reg] = if (idx == 0 && rIdx == slot.registers.lastIndex) 0x02 else 0x00
            }
        }
        // Seed serial number
        val serialText = "X58K012345"
        l3250.serialNumberGroups.forEach { grp ->
            grp.forEachIndexed { idx, reg ->
                fakeEeprom[reg] = serialText.getOrElse(idx) { '0' }.code
            }
        }
        // Seed stats
        l3250.stats.values.flatten().forEach { fakeEeprom.putIfAbsent(it, 0) }

        val transport = InMemoryEpsonTransport(l3250, fakeEeprom)
        val printer = EpsonPrinter(
            config = l3250,
            transport = transport,
            fatalCodeMeanings = mapOf("0x0002" to "CR PID excess speed error")
        )

        val rep = printer.readReport("2026-12-26 10:00")
        assertEquals("L3250", rep.model)
        assertEquals("Idle (ready to print)", rep.status?.statusText)
        assertEquals("X58K012345", rep.serial)
        assertTrue(rep.firmware!!.startsWith("RF11I5"))
        assertNotNull(rep.wasteLevels)
        assertTrue(rep.wasteLevels!!["main_waste"]!! > 50.0)
        assertTrue(rep.fatalSupported)
        assertEquals("CR PID excess speed error", rep.fatalEntries.first().meaning)

        // Reset waste ink levels & verify EEPROM actually changed to 0
        val resetRes = printer.resetWasteInkLevels(dryRun = false)
        assertTrue(resetRes.message, resetRes.success)
        val afterWaste = printer.getWasteInkLevels()!!
        assertEquals(0.0, afterWaste["main_waste"]!!, 0.01)

        // Simulate firmware that answers :OK; while discarding writes -> must report failure!
        transport.discardWrites = true
        assertFalse(printer.writeEeprom(mainWasteOids[0], 0x55, verify = true))

        // Simulate locked EEPROM (reads return NA) -> temporaryResetWaste falls back to ST2 serial!
        transport.lockEeprom = true
        val tempRes = printer.temporaryResetWaste(mode = 1, dryRun = false)
        assertTrue(tempRes.message, tempRes.success)
    }

    @Test
    fun flatFatalErrorsFallbackAndWasteResetCommitMaskWork() {
        val assetsDir = findAssetsDir()
        val db = ModelDatabase.parse(
            File(assetsDir, "models.json").readText(),
            File(assetsDir, "fatal_codes.json").readText()
        )

        // L386 has last_printer_fatal_errors without structured fatal_log
        val l386 = db.get("L386")!!
        assertTrue(l386.fatalLog.isEmpty())
        assertTrue(l386.lastPrinterFatalErrors.isNotEmpty())
        val l386Eeprom = mutableMapOf<Int, Int>()
        l386Eeprom[l386.lastPrinterFatalErrors.first()] = 0x5C
        val l386Printer = EpsonPrinter(l386, InMemoryEpsonTransport(l386, l386Eeprom))
        val (supported, entries) = l386Printer.getFatalErrorLog()
        assertTrue(supported)
        assertNotNull(entries)
        assertEquals("0x5C", entries!!.first().hexCode)
        assertFalse(entries.first().isEmpty)

        // L1210 has waste_reset_commit bitmasks
        val l1210 = db.get("L1210")!!
        assertTrue(l1210.wasteResetCommit.isNotEmpty())
        val l1210Eeprom = mutableMapOf<Int, Int>()
        l1210.rawWasteReset.keys.forEach { l1210Eeprom[it] = 0x22 }
        l1210.wasteResetCommit.keys.forEach { l1210Eeprom[it] = 0xFF }
        val l1210Printer = EpsonPrinter(l1210, InMemoryEpsonTransport(l1210, l1210Eeprom))
        val reset = l1210Printer.resetWasteInkLevels(dryRun = false)
        assertTrue(reset.message, reset.success)
        for ((addr, mask) in l1210.wasteResetCommit) {
            assertEquals(0xFF and mask, l1210Eeprom[addr])
        }
    }

    @Test
    fun loopbackUdpSnmpTransportBatchAndFallbackWorkEndToEnd() {
        val serverSocket = java.net.DatagramSocket(0, java.net.InetAddress.getByName("127.0.0.1"))
        val port = serverSocket.localPort
        serverSocket.soTimeout = 3000

        val serverThread = Thread {
            val buf = ByteArray(4096)
            // Handle 4 requests: 1 multi-OID batch (returns errorStatus=2 to trigger fallback),
            // followed by 3 single-OID retries that succeed!
            for (reqNum in 0 until 4) {
                val pkt = java.net.DatagramPacket(buf, buf.size)
                try {
                    serverSocket.receive(pkt)
                } catch (_: Exception) {
                    break
                }
                val raw = pkt.data.copyOfRange(0, pkt.length)
                // Extract request ID & OIDs from incoming GetRequest by swapping tag A0 -> A2
                val resp = buildLoopbackReply(raw, failBatch = (reqNum == 0))
                val outPkt = java.net.DatagramPacket(resp, resp.size, pkt.address, pkt.port)
                serverSocket.send(outPkt)
            }
            serverSocket.close()
        }
        serverThread.start()

        try {
            val transport = SnmpEpsonTransport(host = "127.0.0.1", port = port, timeoutMs = 1500, retries = 0)
            val frames = listOf(
                EpsonCtrl.eepromReadFrame(intArrayOf(0x4A, 0x36), 0x0030),
                EpsonCtrl.eepromReadFrame(intArrayOf(0x4A, 0x36), 0x0031),
                EpsonCtrl.eepromReadFrame(intArrayOf(0x4A, 0x36), 0x0032)
            )
            val replies = transport.sendFrames(frames, "test_fallback")
            assertEquals(3, replies.size)
            assertEquals(0x0030 to 0xAA, EpsonCtrl.parseEepromReply(replies[0]))
            assertEquals(0x0031 to 0xAA, EpsonCtrl.parseEepromReply(replies[1]))
            assertEquals(0x0032 to 0xAA, EpsonCtrl.parseEepromReply(replies[2]))
        } finally {
            serverThread.join(3000)
            if (!serverSocket.isClosed) serverSocket.close()
        }
    }

    private fun buildLoopbackReply(reqBytes: ByteArray, failBatch: Boolean): ByteArray {
        // Re-parse the GetRequest using decodeGetResponse by flipping 0xA0 -> 0xA2 temporarily
        val patched = reqBytes.copyOf()
        for (i in patched.indices) {
            if ((patched[i].toInt() and 0xFF) == 0xA0) {
                patched[i] = 0xA2.toByte()
                break
            }
        }
        val req = SnmpClient.decodeGetResponse(patched)
        if (failBatch && req.varBinds.size > 1) {
            return buildSyntheticSnmpResponse(req.requestId, req.varBinds[0].oid, ByteArray(0), errorStatus = 2)
        }
        val oid = req.varBinds[0].oid
        val frame = EpsonCtrl.parseSnmpOid(oid)
        val (_, payload) = EpsonCtrl.parseFrame(frame)
        val addr = (payload[5].toInt() and 0xFF) or ((payload[6].toInt() and 0xFF) shl 8)
        val replyBytes = byteArrayOf(0x00) + "@BDC PS\r\nEE:%04XAA;\u000C".format(addr).toByteArray(Charsets.ISO_8859_1)
        return buildSyntheticSnmpResponse(req.requestId, oid, replyBytes, errorStatus = 0)
    }

    @Test
    fun serviceCleaningEscp2PowerCleanNozzleCheckAndColorPatternBytesMatchUpstream() {
        // Service cleaning opcode triplet 0x84 -> 84 7B 42
        assertEquals("84 7B 42", EpsonCtrl.toHex(EpsonCtrl.opcodeTriplet(0x84)))

        // Matches epson_escp2 line 1072/1077 for XP-205 (read_key=[0x19, 0x07], data=0x02 / 0x0A)
        val xp205Stream = Escp2Commands.serviceCleaningPrintStream(intArrayOf(0x19, 0x07), byteArrayOf(0x02))
        val hex = EpsonCtrl.toHex(xp205Stream)
        assertTrue(hex.endsWith("1B 40 1B 7C 00 06 00 19 07 84 7B 42 02"))

        val l3250FlushFrame = EpsonCtrl.serviceCleanFrame(intArrayOf(0x4A, 0x36), byteArrayOf(0xFF.toByte()))
        assertEquals("7C 7C 06 00 4A 36 84 7B 42 FF", EpsonCtrl.toHex(l3250FlushFrame))

        // ESC/P-2 Remote Mode CH cleaning & Power Cleaning (0x10 bit set)
        val normalClean = Escp2Commands.cleanNozzles(groupIndex = 0, powerClean = false)
        assertTrue(EpsonCtrl.toHex(normalClean).contains("43 48 02 00 00 00")) // CH len=2 00 00
        val powerCleanColor = Escp2Commands.cleanNozzles(groupIndex = 2, powerClean = true)
        assertTrue(EpsonCtrl.toHex(powerCleanColor).contains("43 48 02 00 00 12")) // CH len=2 00 12

        // Nozzle check standard & alternate
        val nc0 = Escp2Commands.nozzleCheck(0)
        assertTrue(EpsonCtrl.toHex(nc0).contains("4E 43 02 00 00 00"))
        val nc1 = Escp2Commands.nozzleCheck(1)
        assertTrue(EpsonCtrl.toHex(nc1).contains("4E 43 02 00 00 10"))

        // Color test pattern builds non-trivial ESC/P-2 job
        val colorPat = Escp2Commands.colorTestPattern()
        assertTrue("Color pattern should be >2KB", colorPat.size > 2000)
        assertTrue(EpsonCtrl.toHex(colorPat).contains("1B 69 00 01 02"))
    }

    @Test
    fun fatalErrorDatabaseDecodesPerModelCodesAndOfflineSearchWorks() {
        val assetsDir = findAssetsDir()
        val db = ModelDatabase.parse(
            File(assetsDir, "models.json").readText(),
            File(assetsDir, "fatal_codes.json").readText(),
            File(assetsDir, "fatal_codes_db.json").readText()
        )
        assertTrue("Expected >400 catalog codes", db.fatalCatalog.size >= 400)

        val l3250 = db.get("L3250")!!
        assertEquals(4, l3250.cleanings.size)
        assertEquals(1, l3250.chargings.size)
        assertEquals(0xFF, l3250.chargings.first().data.first().toInt() and 0xFF)

        // Model-specific fatal error decoding (printer 0x01, general 0x0A3C)
        val p01 = db.lookupFatalMeaning(l3250, "printer", "0x0001")
        assertNotNull(p01)
        assertTrue(p01!!.contains("CR", ignoreCase = true) || p01.contains("PID", ignoreCase = true))

        val wifiErr = db.lookupFatalMeaning(l3250, "general", "0x0A3C")
        assertNotNull(wifiErr)
        assertTrue(wifiErr!!.contains("Wi-Fi", ignoreCase = true))

        // Offline search by keyword & hex
        val wifiHits = db.searchFatalCatalog("Wi-Fi")
        assertTrue(wifiHits.any { it.code.equals("0x0A3C", ignoreCase = true) })
        val scannerHits = db.searchFatalCatalog("0x02", kindFilter = "SCANNER")
        assertTrue(scannerHits.isNotEmpty())
    }

    @Test
    fun serviceCleaningAndExtendedDiagnosticsWorkOverEpsonPrinter() {
        val assetsDir = findAssetsDir()
        val db = ModelDatabase.parse(
            File(assetsDir, "models.json").readText(),
            File(assetsDir, "fatal_codes.json").readText(),
            File(assetsDir, "fatal_codes_db.json").readText()
        )
        val l3250 = db.get("L3250")!!
        val transport = InMemoryEpsonTransport(l3250, mutableMapOf())
        val printer = EpsonPrinter(
            config = l3250,
            transport = transport,
            fatalLookup = { kind, code -> db.lookupFatalMeaning(l3250, kind, code) }
        )
        val cleanRes = printer.runServiceCleaning("Strong Cleaning", byteArrayOf(0x04), dryRun = false)
        assertTrue(cleanRes.message, cleanRes.success)
        assertEquals(listOf("T00V1", "T00V2", "T00V3", "T00V4"), printer.getCartridges())
        assertEquals("30 minutes", printer.getPowerOffTimer())
    }

    // --- Helpers & Fakes ---

    private fun findAssetsDir(): File {
        val candidates = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
            File("android/app/src/main/assets")
        )
        return candidates.firstOrNull { File(it, "models.json").exists() }
            ?: error("Could not locate assets/models.json from ${File(".").absolutePath}")
    }

    private fun buildSt2Payload(
        status: Int,
        errCode: Int?,
        warnings: ByteArray,
        inks: List<Triple<Int, Int, Int>>,
        serial: String
    ): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(byteArrayOf(0x01, 0x01, status.toByte()))
        if (errCode != null) body.write(byteArrayOf(0x02, 0x01, errCode.toByte()))
        if (warnings.isNotEmpty()) {
            body.write(0x04)
            body.write(warnings.size)
            body.write(warnings)
        }
        val inkBuf = ByteArrayOutputStream()
        inkBuf.write(3) // colourlen
        for ((cart, col, lvl) in inks) {
            inkBuf.write(cart)
            inkBuf.write(col)
            inkBuf.write(lvl)
        }
        val inkBytes = inkBuf.toByteArray()
        body.write(0x0F)
        body.write(inkBytes.size)
        body.write(inkBytes)

        val serBytes = serial.toByteArray(Charsets.US_ASCII)
        body.write(0x40)
        body.write(serBytes.size)
        body.write(serBytes)

        val payload = body.toByteArray()
        val header = byteArrayOf(0x00) + "@BDC ST2\r\n".toByteArray(Charsets.US_ASCII) +
            byteArrayOf((payload.size and 0xFF).toByte(), ((payload.size ushr 8) and 0xFF).toByte())
        return header + payload
    }

    private fun buildSyntheticSnmpResponse(
        reqId: Int,
        oid: String,
        octetValue: ByteArray,
        errorStatus: Int = 0
    ): ByteArray {
        fun tlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            if (content.size < 128) {
                out.write(content.size)
            } else {
                out.write(0x82)
                out.write((content.size ushr 8) and 0xFF)
                out.write(content.size and 0xFF)
            }
            out.write(content)
            return out.toByteArray()
        }
        fun berInt(v: Int): ByteArray {
            val bytes = mutableListOf<Byte>()
            var n = v
            do {
                bytes.add((n and 0xFF).toByte())
                n = n shr 8
            } while (n != 0 && n != -1)
            if (v >= 0 && (bytes.last().toInt() and 0x80) != 0) bytes.add(0x00)
            bytes.reverse()
            return tlv(0x02, bytes.toByteArray())
        }
        val oidTlv = SnmpClient.encodeOid(oid)
        val valTlv = tlv(0x04, octetValue)
        val vb = tlv(0x30, oidTlv + valTlv)
        val vbList = tlv(0x30, vb)
        val pdu = tlv(
            0xA2,
            berInt(reqId) +
                berInt(errorStatus) +
                berInt(0) +
                vbList
        )
        return tlv(
            0x30,
            berInt(0) +
                tlv(0x04, "public".toByteArray(Charsets.US_ASCII)) +
                pdu
        )
    }

    private class FakeD4Transport(
        private val silentInterfaces: Int = 0,
        private val zlpBeforeEachPacket: Int = 0
    ) : D4ByteTransport {
        var currentInterface = 0
        override var isOpen = false
        private val replyQueue = ArrayDeque<ByteArray>()
        private var pendingZlp = 0

        override fun open() {
            isOpen = true
        }

        override fun nextCandidate(): Boolean {
            if (currentInterface >= silentInterfaces) return false
            currentInterface++
            replyQueue.clear()
            return true
        }

        override fun write(data: ByteArray, timeoutMs: Int) {
            if (currentInterface < silentInterfaces) return // silent interface
            if (data.contentEquals(D4Session.D4_ENTER_SEQUENCE)) {
                return
            }
            val parsed = D4Session.parsePacket(data) ?: return
            val pkt = parsed.first
            if (pkt.psid == 0 && pkt.ssid == 0 && pkt.payload.isNotEmpty()) {
                when (pkt.payload[0].toInt() and 0xFF) {
                    0x00 -> { // Init
                        val offered = pkt.payload[1].toInt() and 0xFF
                        val resp = if (offered == 0x20) {
                            byteArrayOf(0x80.toByte(), 0x05, 0x10) // reject 0x20, suggest 0x10
                        } else {
                            byteArrayOf(0x80.toByte(), 0x00, 0x10) // accept 0x10
                        }
                        enqueue(D4Session.buildPacket(0, 0, resp, credit = 1))
                    }
                    0x01 -> { // OpenChannel
                        enqueue(D4Session.buildPacket(0, 0, byteArrayOf(0x81.toByte(), 0x00, 0x02, 0x02), credit = 1))
                    }
                    0x04 -> { // CreditRequest
                        enqueue(D4Session.buildPacket(0, 0, byteArrayOf(0x84.toByte(), 0x00, 0x02, 0x02, 0x00, 0x08), credit = 1))
                    }
                    0x03 -> { // Credit grant
                        enqueue(D4Session.buildPacket(0, 0, byteArrayOf(0x83.toByte(), 0x00), credit = 1))
                    }
                }
            } else if (pkt.psid == D4Session.EPSON_CTRL_SOCKET) {
                val reply = byteArrayOf(0x00) + "@BDC PS\r\nvi:00:RF11I5;\u000C".toByteArray(Charsets.ISO_8859_1)
                enqueue(D4Session.buildPacket(D4Session.EPSON_CTRL_SOCKET, D4Session.EPSON_CTRL_SOCKET, reply, credit = 1))
            }
        }

        private fun enqueue(packet: ByteArray) {
            replyQueue.addLast(packet)
            pendingZlp = zlpBeforeEachPacket
        }

        override fun read(maxBytes: Int, timeoutMs: Int): ByteArray {
            if (replyQueue.isEmpty()) return ByteArray(0)
            if (pendingZlp > 0) {
                pendingZlp--
                return ByteArray(0) // Simulate ZLP
            }
            return replyQueue.removeFirst()
        }

        override fun describe(): String = "FakeUSB iface=$currentInterface"
        override fun close() {
            isOpen = false
        }
    }

    private inner class InMemoryEpsonTransport(
        private val config: PrinterModelConfig,
        private val eeprom: MutableMap<Int, Int>
    ) : EpsonTransport {
        var discardWrites = false
        var lockEeprom = false
        override val description: String = "mock"
        override val isUsb: Boolean = true

        override fun sendFrame(frame: ByteArray, label: String): ByteArray? {
            val (cmd, payload) = EpsonCtrl.parseFrame(frame)
            return when (cmd) {
                "st" -> buildSt2Payload(
                    status = 0x04,
                    errCode = null,
                    warnings = ByteArray(0),
                    inks = listOf(Triple(0x01, 0x00, 90)),
                    serial = "X58K012345"
                )
                "vi" -> byteArrayOf(0x00) + "@BDC PS\r\nvi:00:RF11I5;\u000C".toByteArray(Charsets.ISO_8859_1)
                "di" -> byteArrayOf(0x00) + "@BDC PS\r\nMFG:EPSON;MDL:${config.name};\u000C".toByteArray(Charsets.ISO_8859_1)
                "ia" -> byteArrayOf(0x00) + "@BDC PS\r\nIA:00;T00V1,T00V2,T00V3,T00V4;\u000C".toByteArray(Charsets.ISO_8859_1)
                "ot" -> byteArrayOf(0x00) + "@BDC PS\r\not:011E00;\u000C".toByteArray(Charsets.ISO_8859_1)
                "rw" -> byteArrayOf(0x00) + "@BDC PS\r\nrw:01:OK;\u000C".toByteArray(Charsets.ISO_8859_1)
                "||" -> {
                    if (lockEeprom) {
                        return byteArrayOf(0x00) + "@BDC PS\r\n||:NA;\u000C".toByteArray(Charsets.ISO_8859_1)
                    }
                    val op = payload[2].toInt() and 0xFF
                    if (op == 0x84) {
                        return byteArrayOf(0x00) + "@BDC PS\r\n||:84:OK;\u000C".toByteArray(Charsets.ISO_8859_1)
                    }
                    val addr = (payload[5].toInt() and 0xFF) or ((payload[6].toInt() and 0xFF) shl 8)
                    if (op == 'A'.code) {
                        val v = eeprom[addr] ?: 0
                        byteArrayOf(0x00) + "@BDC PS\r\nEE:%04X%02X;\u000C".format(addr, v).toByteArray(Charsets.ISO_8859_1)
                    } else if (op == 'B'.code) {
                        val newVal = payload[7].toInt() and 0xFF
                        if (!discardWrites) {
                            eeprom[addr] = newVal
                        }
                        byteArrayOf(0x00) + "@BDC PS\r\n||:42:OK;\u000C".toByteArray(Charsets.ISO_8859_1)
                    } else null
                }
                else -> null
            }
        }

        override fun close() {}
    }

    @Test
    fun escp2RasterRleRoundTripAndQualityBorderlessEncoding() {
        // 1. PackBits RLE round-trip across runs, literals, and mixed sequences
        val sample = ByteArray(400) { i ->
            when {
                i in 0 until 50 -> 0x00
                i in 50 until 90 -> (i * 17 and 0xFF).toByte()
                i in 90 until 260 -> 0xAA.toByte()
                else -> (i and 0xFF).toByte()
            }
        }
        val encoded = Escp2RasterEncoder.rleEncode(sample)
        assertTrue("RLE should compress repeated runs", encoded.size < sample.size)
        // Decode back
        val decoded = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < encoded.size) {
            val ctrl = encoded[i++].toInt() and 0xFF
            if (ctrl <= 127) {
                val cnt = ctrl + 1
                decoded.write(encoded, i, cnt)
                i += cnt
            } else {
                val cnt = 257 - ctrl
                val b = encoded[i++]
                repeat(cnt) { decoded.write(b.toInt() and 0xFF) }
            }
        }
        assertArrayEquals(sample, decoded.toByteArray())

        // 2. Borderless 4x6 Glossy Best Photo encoding
        val borderlessSettings = PrintJobSettings(
            quality = PrintQuality.BEST,
            paperSize = PaperSize.PHOTO_4X6,
            mediaType = MediaType.GLOSSY,
            borderless = true,
            borderlessExpansion = BorderlessExpansion.STANDARD,
            monochrome = false,
            direction = PrintDirection.UNIDIRECTIONAL,
            quietMode = true,
            scaleMode = ImageScaleMode.FILL
        )
        val tinyImg = TestChartGenerator.generate(TestChartKind.BORDERLESS_CALIBRATION, 96, 128)
        val borderlessBytes = Escp2RasterEncoder.encodeImage(tinyImg, borderlessSettings)
        val borderlessHex = EpsonCtrl.toHex(borderlessBytes)

        // MI: 00 01 02(Glossy) 0A(4x6)
        assertTrue("Expected MI glossy 4x6", borderlessHex.contains("4D 49 04 00 00 01 02 0A"))
        // US 00 02 (Borderless)
        assertTrue("Expected US 00 02 borderless", borderlessHex.contains("55 53 03 00 00 00 02"))
        // US 05 01 (Quiet)
        assertTrue("Expected US 05 01 quiet", borderlessHex.contains("55 53 03 00 00 05 01"))
        // FP 00 B0 FF (Borderless horizontal print position)
        assertTrue("Expected FP 0xFFB0 borderless", borderlessHex.contains("46 50 03 00 00 B0 FF"))
        // ESC U 01 (Uni-directional)
        assertTrue("Expected ESC U 01 unidi", borderlessHex.contains("1B 55 01"))
        // ESC ( K 02 00 00 02 (Color)
        assertTrue("Expected ESC ( K color", borderlessHex.contains("1B 28 4B 02 00 00 02"))
        // ESC ( D: 14400 (40 38), v=14400/360=40 (28), h=14400/720=20 (14)
        assertTrue("Expected ESC ( D 720x360", borderlessHex.contains("1B 28 44 04 00 40 38 28 14"))
        // ESC ( m 0x13 (super fine) & ESC ( e 0x13 (VSD3)
        assertTrue("Expected ESC ( m 0x13", borderlessHex.contains("1B 28 6D 01 00 13"))
        assertTrue("Expected ESC ( e 0x13", borderlessHex.contains("1B 28 65 02 00 00 13"))
        // Contains all 4 CMYK ESC i channels
        assertTrue(borderlessHex.contains("1B 69 00 01 02"))
        assertTrue(borderlessHex.contains("1B 69 02 01 02"))
        assertTrue(borderlessHex.contains("1B 69 01 01 02"))
        assertTrue(borderlessHex.contains("1B 69 04 01 02"))

        // 3. Standard Margin Draft Monochrome A4 encoding
        val monoSettings = PrintJobSettings(
            quality = PrintQuality.DRAFT,
            paperSize = PaperSize.A4,
            mediaType = MediaType.PLAIN,
            borderless = false,
            monochrome = true,
            direction = PrintDirection.BIDIRECTIONAL,
            quietMode = false
        )
        val cmykChart = TestChartGenerator.generate(TestChartKind.CMYK_GRADIENT, 80, 100)
        val monoBytes = Escp2RasterEncoder.encodeImage(cmykChart, monoSettings)
        val monoHex = EpsonCtrl.toHex(monoBytes)

        assertTrue("Expected US 00 00 standard margin", monoHex.contains("55 53 03 00 00 00 00"))
        assertTrue("Expected US 04 00 economy fast", monoHex.contains("55 53 03 00 00 04 00"))
        assertTrue("Expected FP 00 00 00 standard", monoHex.contains("46 50 03 00 00 00 00"))
        assertTrue("Expected ESC ( K mono", monoHex.contains("1B 28 4B 02 00 00 01"))
        // ESC ( D: 14400 (40 38), v=14400/120=120 (78), h=14400/360=40 (28)
        assertTrue("Expected ESC ( D 360x120", monoHex.contains("1B 28 44 04 00 40 38 78 28"))
        // Only Black channel emitted in monochrome mode
        assertTrue(monoHex.contains("1B 69 00 01 02"))
        assertFalse(monoHex.contains("1B 69 02 01 02"))

        // 4. Banding & alignment chart produces non-empty raster
        val banding = TestChartGenerator.generate(TestChartKind.BANDING_ALIGNMENT, 120, 160)
        assertEquals(120 * 160, banding.argb.size)
        val bandingBytes = Escp2RasterEncoder.encodeImage(
            banding,
            PrintJobSettings(quality = PrintQuality.HIGH, paperSize = PaperSize.PHOTO_4X6)
        )
        assertTrue(bandingBytes.size > 500)
    }

    @Test
    fun bestPhotoA4BorderlessStreamsWithoutOom() {
        // Reproduces the exact Best Photo (720x360) A4 Borderless case (~6240x4380 = 27.3M pixels)
        // that previously OOM'd Android when allocating 4x full-page FloatArrays (~450 MB).
        val settings = PrintJobSettings(
            quality = PrintQuality.BEST,
            paperSize = PaperSize.A4,
            mediaType = MediaType.GLOSSY,
            borderless = true,
            borderlessExpansion = BorderlessExpansion.MAX,
            monochrome = false,
            direction = PrintDirection.UNIDIRECTIONAL,
            scaleMode = ImageScaleMode.STRETCH
        )
        val (targetW, targetH) = Escp2RasterEncoder.computeTargetSize(settings)
        assertTrue("Expected >6000px wide for A4 Best Photo Borderless", targetW >= 6000)
        assertTrue("Expected >4200px tall for A4 Best Photo Borderless", targetH >= 4200)

        val src = TestChartGenerator.generate(TestChartKind.CMYK_GRADIENT, 1130, 1600)
        val tmpFile = File.createTempFile("epson_best_photo_test", ".prn")
        val progressEvents = mutableListOf<Int>()
        try {
            java.io.BufferedOutputStream(java.io.FileOutputStream(tmpFile), 65536).use { out ->
                Escp2RasterEncoder.encodeImageToStream(
                    source = src,
                    settings = settings,
                    out = out,
                    alreadyResampled = false,
                    onProgress = { progressEvents.add(it) }
                )
            }
            assertTrue("Expected non-trivial ESC/P-2 output file", tmpFile.length() > 100_000L)
            assertTrue("Expected progress updates reaching 100%", progressEvents.lastOrNull() == 100)
            // Verify header contains borderless FP 0xFFB0 & 720x360 ESC ( D
            val head = ByteArray(256)
            java.io.FileInputStream(tmpFile).use { it.read(head) }
            val headHex = EpsonCtrl.toHex(head)
            assertTrue(headHex.contains("46 50 03 00 00 B0 FF"))
            assertTrue(headHex.contains("1B 28 44 04 00 40 38 28 14"))
        } finally {
            tmpFile.delete()
        }
    }
}
