package com.epsonprinterdoctor.ui

import android.app.Application
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.epsonprinterdoctor.protocol.AndroidUsbTransport
import com.epsonprinterdoctor.protocol.DiagnosticReport
import com.epsonprinterdoctor.protocol.DiscoveredNetworkPrinter
import com.epsonprinterdoctor.protocol.DiscoveredUsbPrinter
import com.epsonprinterdoctor.protocol.EpsonCtrl
import com.epsonprinterdoctor.protocol.EpsonPrinter
import com.epsonprinterdoctor.protocol.EpsonTransport
import com.epsonprinterdoctor.protocol.Escp2Commands
import com.epsonprinterdoctor.protocol.MaintenanceOpDef
import com.epsonprinterdoctor.protocol.ModelDatabase
import com.epsonprinterdoctor.protocol.PrintJobSender
import com.epsonprinterdoctor.protocol.PrintTransportPreference
import com.epsonprinterdoctor.protocol.PrinterDiscovery
import com.epsonprinterdoctor.protocol.PrinterModelConfig
import com.epsonprinterdoctor.protocol.SnmpEpsonTransport
import com.epsonprinterdoctor.protocol.UsbD4EpsonTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

enum class ConnectionMode {
    USB, WIFI
}

data class EepromDumpRow(
    val startAddr: Int,
    val values: List<Int?>
)

data class RawCommandOutput(
    val command: String,
    val payloadHex: String,
    val responseHex: String,
    val responseAscii: String
)

data class DoctorUiState(
    val connectionMode: ConnectionMode = ConnectionMode.USB,
    val selectedModel: String = "L3250",
    val ipAddress: String = "",
    val dryRun: Boolean = false,
    val verboseTrace: Boolean = false,
    val liveMonitorActive: Boolean = false,
    val pinnedUsbInterface: Int? = null,
    val printTransportPref: PrintTransportPreference = PrintTransportPreference.AUTO,
    val usbPrinters: List<DiscoveredUsbPrinter> = emptyList(),
    val selectedUsbDeviceName: String? = null,
    val wifiPrinters: List<DiscoveredNetworkPrinter> = emptyList(),
    val busy: Boolean = false,
    val busyLabel: String = "",
    val headline: String = "Ready — tap Detect or choose a printer",
    val report: DiagnosticReport? = null,
    val errorSearchQuery: String = "",
    val errorKindFilter: String? = null,
    val eepromStartHex: String = "0x0000",
    val eepromEndHex: String = "0x003F",
    val eepromDump: List<EepromDumpRow> = emptyList(),
    val eepromWriteAddrHex: String = "0x0030",
    val eepromWriteValHex: String = "0x00",
    val testReadKeyHex: String = "4A 36",
    val rawCmdName: String = "st",
    val rawCmdPayloadHex: String = "01",
    val rawCmdOutput: RawCommandOutput? = null,
    val activityLog: List<String> = emptyList(),
    val statusDialogTitle: String? = null,
    val statusDialogMessage: String? = null
)

class PrinterDoctorViewModel(application: Application) : AndroidViewModel(application) {
    val modelDatabase: ModelDatabase = ModelDatabase.loadFromAssets(application)
    private val discovery = PrinterDiscovery(application, modelDatabase)
    private val usbManager: UsbManager? =
        application.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val _uiState = MutableStateFlow(DoctorUiState())
    val uiState: StateFlow<DoctorUiState> = _uiState.asStateFlow()

    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val reportFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    private var pendingAfterUsbPermission: (() -> Unit)? = null
    private var liveMonitorJob: Job? = null

    init {
        appendLog(
            "Loaded ${modelDatabase.models.size} Epson models, " +
                "${modelDatabase.fatalProfiles.size} fatal profiles, " +
                "${modelDatabase.fatalCatalog.size} error codes."
        )
        refreshUsbList(autoSelect = true)
    }

    fun currentModelConfig(): PrinterModelConfig? = modelDatabase.get(_uiState.value.selectedModel)

    fun setConnectionMode(mode: ConnectionMode) {
        stopLiveMonitor()
        _uiState.update { it.copy(connectionMode = mode) }
        if (mode == ConnectionMode.USB) {
            refreshUsbList(autoSelect = false)
        }
    }

    fun setSelectedModel(model: String) {
        val cfg = modelDatabase.get(model)
        val rkHex = cfg?.let { "%02X %02X".format(it.readKey[0], it.readKey[1]) } ?: _uiState.value.testReadKeyHex
        _uiState.update { it.copy(selectedModel = model, testReadKeyHex = rkHex) }
    }

    fun setIpAddress(ip: String) = _uiState.update { it.copy(ipAddress = ip) }

    fun setDryRun(enabled: Boolean) {
        _uiState.update { it.copy(dryRun = enabled) }
        appendLog(if (enabled) "Dry-run mode ENABLED (writes & maintenance simulated)." else "Dry-run mode disabled.")
    }

    fun setVerboseTrace(enabled: Boolean) {
        _uiState.update { it.copy(verboseTrace = enabled) }
        appendLog(if (enabled) "Verbose D4/SNMP/LPR packet trace ENABLED." else "Verbose packet trace disabled.")
    }

    fun setPinnedUsbInterface(ifaceId: Int?) {
        _uiState.update { it.copy(pinnedUsbInterface = ifaceId) }
        appendLog(
            if (ifaceId == null) "USB interface selection set to Auto."
            else "USB interface pinned to #$ifaceId."
        )
    }

    fun setPrintTransportPreference(pref: PrintTransportPreference) {
        _uiState.update { it.copy(printTransportPref = pref) }
        appendLog("Wi-Fi print transport set to ${pref.name}.")
    }

    fun selectUsbDevice(deviceName: String) {
        val found = _uiState.value.usbPrinters.firstOrNull { it.device.deviceName == deviceName }
        _uiState.update {
            it.copy(
                connectionMode = ConnectionMode.USB,
                selectedUsbDeviceName = deviceName,
                selectedModel = found?.detectedModel ?: it.selectedModel
            )
        }
    }

    fun selectWifiPrinter(printer: DiscoveredNetworkPrinter) {
        _uiState.update {
            it.copy(
                connectionMode = ConnectionMode.WIFI,
                ipAddress = printer.ip,
                selectedModel = printer.detectedModel ?: it.selectedModel,
                headline = "Selected ${printer.name} at ${printer.ip}"
            )
        }
        appendLog(
            "Selected Wi-Fi printer ${printer.name} (${printer.ip})" +
                (printer.detectedModel?.let { " -> $it" } ?: "")
        )
    }

    fun setErrorSearchQuery(q: String) = _uiState.update { it.copy(errorSearchQuery = q) }
    fun setErrorKindFilter(kind: String?) = _uiState.update { it.copy(errorKindFilter = kind) }
    fun setEepromStartHex(v: String) = _uiState.update { it.copy(eepromStartHex = v) }
    fun setEepromEndHex(v: String) = _uiState.update { it.copy(eepromEndHex = v) }
    fun setEepromWriteAddrHex(v: String) = _uiState.update { it.copy(eepromWriteAddrHex = v) }
    fun setEepromWriteValHex(v: String) = _uiState.update { it.copy(eepromWriteValHex = v) }
    fun setTestReadKeyHex(v: String) = _uiState.update { it.copy(testReadKeyHex = v) }
    fun setRawCmdName(v: String) = _uiState.update { it.copy(rawCmdName = v.take(2)) }
    fun setRawCmdPayloadHex(v: String) = _uiState.update { it.copy(rawCmdPayloadHex = v) }

    fun dismissDialog() {
        _uiState.update { it.copy(statusDialogTitle = null, statusDialogMessage = null) }
    }

    fun clearLog() {
        _uiState.update { it.copy(activityLog = emptyList()) }
    }

    fun onUsbDeviceAttachedOrPermissionResult(device: UsbDevice?, granted: Boolean? = null) {
        if (device != null && granted != null) {
            appendLog(
                "USB permission ${if (granted) "GRANTED" else "DENIED"} for " +
                    AndroidUsbTransport.deviceLabel(device)
            )
        } else if (device != null) {
            appendLog("USB device attached: ${AndroidUsbTransport.deviceLabel(device)}")
        }
        refreshUsbList(autoSelect = true)
        if (granted == true) {
            val replay = pendingAfterUsbPermission
            pendingAfterUsbPermission = null
            replay?.invoke()
        } else if (granted == false) {
            pendingAfterUsbPermission = null
        }
    }

    fun refreshUsbList(autoSelect: Boolean = false): List<DiscoveredUsbPrinter> {
        val devs = discovery.findUsbEpsonPrinters()
        _uiState.update { state ->
            val currentStillPresent = devs.any { it.device.deviceName == state.selectedUsbDeviceName }
            val picked = if (currentStillPresent) {
                devs.firstOrNull { it.device.deviceName == state.selectedUsbDeviceName }
            } else {
                devs.firstOrNull()
            }
            state.copy(
                usbPrinters = devs,
                selectedUsbDeviceName = picked?.device?.deviceName,
                connectionMode = if (autoSelect && picked != null) ConnectionMode.USB else state.connectionMode,
                selectedModel = if (autoSelect && picked?.detectedModel != null) {
                    picked.detectedModel
                } else state.selectedModel,
                headline = if (autoSelect && picked != null) {
                    "USB: ${picked.detectedModel ?: picked.productName}"
                } else state.headline
            )
        }
        return devs
    }

    fun detectPrinters(requestUsbPermission: (UsbDevice) -> Unit) {
        if (_uiState.value.busy) return
        stopLiveMonitor()
        viewModelScope.launch {
            setBusy(true, "Detecting")
            try {
                appendLog("Checking USB OTG for Epson printers (VID 0x04B8)…")
                val usbDevs = refreshUsbList(autoSelect = true)
                if (usbDevs.isNotEmpty()) {
                    val first = usbDevs.first()
                    appendLog(
                        "Found USB: ${first.productName}" +
                            (first.detectedModel?.let { " -> model $it" } ?: " (model pending probe)")
                    )
                    if (!first.hasPermission) {
                        appendLog("Requesting Android USB permission for ${first.productName}…")
                        pendingAfterUsbPermission = {
                            val refreshed = refreshUsbList(autoSelect = true).firstOrNull()
                            if (refreshed != null && refreshed.detectedModel == null && refreshed.hasPermission) {
                                probeUsbModelViaD4(refreshed.device)
                            }
                        }
                        requestUsbPermission(first.device)
                        _uiState.update {
                            it.copy(headline = "Approve USB access for ${first.productName}")
                        }
                    } else {
                        if (first.detectedModel == null) {
                            probeUsbModelViaD4(first.device)
                        } else {
                            _uiState.update {
                                it.copy(headline = "Found ${first.detectedModel} on USB")
                            }
                        }
                    }
                    return@launch
                }

                appendLog("No Epson printer on USB OTG. Scanning Wi-Fi…")
                val netPrinters = discovery.scanWifiPrinters { progress ->
                    appendLog(progress)
                    _uiState.update { it.copy(busyLabel = progress) }
                }
                _uiState.update { it.copy(wifiPrinters = netPrinters) }
                val best = netPrinters.firstOrNull {
                    it.name.contains("EPSON", ignoreCase = true) || it.detectedModel != null
                } ?: netPrinters.firstOrNull()

                if (best != null) {
                    selectWifiPrinter(best)
                    appendLog("Found ${netPrinters.size} network printer(s). Selected ${best.ip}.")
                } else {
                    appendLog("No Epson printer found on USB OTG or Wi-Fi.")
                    _uiState.update { it.copy(headline = "No printer found") }
                }
            } catch (e: Exception) {
                appendLog("Detect error: ${e.message}")
                showDialog("Detection failed", e.message ?: "Unknown error")
            } finally {
                setBusy(false)
            }
        }
    }

    private fun probeUsbModelViaD4(device: UsbDevice) {
        val mgr = usbManager ?: return
        viewModelScope.launch {
            appendLog("Probing USB printer identity via D4 'di'…")
            val detected = withContext(Dispatchers.IO) {
                try {
                    val state = _uiState.value
                    val cfg = modelDatabase.get(state.selectedModel) ?: modelDatabase.models.values.first()
                    val t = UsbD4EpsonTransport(
                        AndroidUsbTransport(mgr, device, pinnedInterfaceId = state.pinnedUsbInterface)
                    )
                    EpsonPrinter(cfg, t).use { p ->
                        val di = p.getDeviceIdentification()
                        val mdl = di["Model"] ?: di["Description"]
                        mdl to modelDatabase.canonicalModel(mdl)
                    }
                } catch (_: Exception) {
                    null to null
                }
            }
            val (rawModel, canonical) = detected
            if (canonical != null) {
                _uiState.update {
                    it.copy(
                        selectedModel = canonical,
                        headline = "Found $canonical on USB"
                    )
                }
                appendLog("D4 Device ID identified model: $rawModel -> $canonical")
            } else if (!rawModel.isNullOrBlank()) {
                appendLog("D4 Device ID reported '$rawModel' (select closest model manually).")
            }
        }
    }

    private fun ensureTransportReady(
        state: DoctorUiState,
        requestUsbPermission: (UsbDevice) -> Unit,
        retryAction: () -> Unit
    ): Boolean {
        if (state.connectionMode == ConnectionMode.USB) {
            val usbDev = resolveUsbDevice(state) ?: return false
            if (usbManager?.hasPermission(usbDev) != true) {
                appendLog("Requesting USB permission before communicating…")
                pendingAfterUsbPermission = retryAction
                requestUsbPermission(usbDev)
                return false
            }
            return true
        } else {
            if (state.ipAddress.isBlank()) {
                showDialog(
                    "IP address required",
                    "Enter the printer's Wi-Fi IP address, switch to USB OTG, or tap Detect."
                )
                return false
            }
            return true
        }
    }

    fun readPrinter(requestUsbPermission: (UsbDevice) -> Unit) {
        if (_uiState.value.busy) return
        val state = _uiState.value
        val modelCfg = resolveSelectedModel(state.selectedModel) ?: return
        if (!ensureTransportReady(state, requestUsbPermission) { readPrinter(requestUsbPermission) }) return

        viewModelScope.launch {
            setBusy(true, "Reading ${modelCfg.name}…")
            try {
                val report = withContext(Dispatchers.IO) {
                    openPrinter(modelCfg, state).use { printer ->
                        appendLog("Reading ${modelCfg.name} via ${if (state.connectionMode == ConnectionMode.USB) "USB OTG" else state.ipAddress}…")
                        printer.readReport(LocalDateTime.now().format(reportFmt))
                    }
                }
                _uiState.update {
                    it.copy(
                        report = report,
                        headline = report.headlineSummary
                    )
                }
                for (pr in report.problems) {
                    appendLog("WARN: $pr")
                }
                appendLog("Read complete: ${report.headlineSummary}.")
            } catch (e: Exception) {
                appendLog("Read error: ${e.message}")
                showDialog("Read Printer Failed", e.message ?: "Communication error")
            } finally {
                setBusy(false)
            }
        }
    }

    /**
     * Live 3-second polling of `@BDC ST2` status & ink levels — ideal for watching
     * Head Cleaning, Power Cleaning, or Initial Ink Charge progress in real time.
     */
    fun toggleLiveMonitor(requestUsbPermission: (UsbDevice) -> Unit) {
        if (_uiState.value.liveMonitorActive) {
            stopLiveMonitor()
            return
        }
        val state = _uiState.value
        val modelCfg = resolveSelectedModel(state.selectedModel) ?: return
        if (!ensureTransportReady(state, requestUsbPermission) { toggleLiveMonitor(requestUsbPermission) }) return

        _uiState.update { it.copy(liveMonitorActive = true) }
        appendLog("Live status monitor STARTED (polling every 3s).")
        liveMonitorJob = viewModelScope.launch {
            while (isActive && _uiState.value.liveMonitorActive) {
                if (!_uiState.value.busy) {
                    try {
                        val curState = _uiState.value
                        val st = withContext(Dispatchers.IO) {
                            openPrinter(modelCfg, curState).use { it.getPrinterStatus() }
                        }
                        if (st != null) {
                            _uiState.update { s ->
                                val prev = s.report
                                val updatedReport = if (prev != null) {
                                    prev.copy(
                                        status = st,
                                        timestamp = LocalDateTime.now().format(reportFmt)
                                    )
                                } else {
                                    DiagnosticReport(
                                        model = modelCfg.name,
                                        via = if (curState.connectionMode == ConnectionMode.USB) "USB OTG" else curState.ipAddress,
                                        timestamp = LocalDateTime.now().format(reportFmt),
                                        status = st,
                                        firmware = null,
                                        serial = st.serialNumberInfo ?: st.serialShort
                                    )
                                }
                                s.copy(
                                    report = updatedReport,
                                    headline = "Live: ${st.statusText ?: "Unknown"}" +
                                        (st.errorText?.let { " — $it" } ?: "")
                                )
                            }
                        }
                    } catch (e: Exception) {
                        appendLog("Live monitor poll error: ${e.message}")
                    }
                }
                delay(3000L)
            }
        }
    }

    fun stopLiveMonitor() {
        if (_uiState.value.liveMonitorActive) {
            liveMonitorJob?.cancel()
            liveMonitorJob = null
            _uiState.update { it.copy(liveMonitorActive = false) }
            appendLog("Live status monitor stopped.")
        }
    }

    // ------------------------------------------------------------- Head Cleaning, Power Cleaning, Ink Flush & Test Prints

    /**
     * Execute a model-specific cleaning level (Gentle / Normal / Medium / Strong / BLK / YMC / ALL)
     * or Initial Ink Charge / Ink Flush defined in `devices.xml`.
     */
    fun runModelMaintenanceOp(op: MaintenanceOpDef, requestUsbPermission: (UsbDevice) -> Unit) {
        if (_uiState.value.busy) return
        val state = _uiState.value
        val modelCfg = resolveSelectedModel(state.selectedModel) ?: return
        if (!ensureTransportReady(state, requestUsbPermission) { runModelMaintenanceOp(op, requestUsbPermission) }) return

        viewModelScope.launch {
            setBusy(true, "Running ${op.name}…")
            try {
                val message = withContext(Dispatchers.IO) {
                    if (op.type == "service" && op.data.isNotEmpty()) {
                        // First try EPSON-CTRL service command (`||` 0x84 0x7B 0x42 <data>)
                        val ctrlRes = try {
                            openPrinter(modelCfg, state).use { printer ->
                                printer.runServiceCleaning(op.name, op.data, dryRun = state.dryRun)
                            }
                        } catch (e: Exception) {
                            appendLog("EPSON-CTRL service '${op.name}' error (${e.message}); trying ESC/P-2 print stream…")
                            null
                        }
                        if (ctrlRes != null && ctrlRes.success) {
                            ctrlRes.message
                        } else if (state.dryRun) {
                            val stream = Escp2Commands.serviceCleaningPrintStream(modelCfg.readKey, op.data)
                            "Dry run: service '${op.name}' would send ${stream.size}B."
                        } else {
                            // Fallback: send `ESC |` service stream over LPR/RAW/USB Printer Class
                            appendLog("Falling back to ESC/P-2 service stream for '${op.name}'…")
                            val stream = Escp2Commands.serviceCleaningPrintStream(modelCfg.readKey, op.data)
                            val sent = sendPrintBytes(state, stream, op.name)
                            "${op.name} sent via print stream ($sent). Watch printer status."
                        }
                    } else {
                        // Classic cleaning / charging -> standard ESC/P-2 Remote Mode CH
                        val isCharge = op.name.contains("charg", ignoreCase = true) ||
                            op.name.contains("flush", ignoreCase = true)
                        val bytes = Escp2Commands.cleanNozzles(groupIndex = 0, powerClean = isCharge)
                        if (state.dryRun) {
                            "Dry run: '${op.name}' would send ${bytes.size}B ESC/P-2 CH command."
                        } else {
                            val sent = sendPrintBytes(state, bytes, op.name)
                            "${op.name} sent ($sent). Watch printer LEDs or enable Live Monitor."
                        }
                    }
                }
                appendLog(message)
                showDialog(op.name, message)
            } catch (e: Exception) {
                appendLog("${op.name} error: ${e.message}")
                showDialog("${op.name} Failed", e.message ?: "Unknown error")
            } finally {
                setBusy(false)
            }
        }
    }

    /**
     * Universal ESC/P-2 Remote Mode Head Cleaning (`CH`) & Power Cleaning (`group | 0x10`).
     * Works even on printers whose EEPROM/service mode is locked by firmware.
     */
    fun runEscp2Cleaning(
        groupIndex: Int,
        powerClean: Boolean,
        label: String,
        requestUsbPermission: (UsbDevice) -> Unit
    ) {
        if (_uiState.value.busy) return
        val state = _uiState.value
        if (!ensureTransportReady(state, requestUsbPermission) {
                runEscp2Cleaning(groupIndex, powerClean, label, requestUsbPermission)
            }
        ) return

        viewModelScope.launch {
            setBusy(true, "Sending $label…")
            try {
                val bytes = Escp2Commands.cleanNozzles(groupIndex = groupIndex, powerClean = powerClean)
                val msg = if (state.dryRun) {
                    "Dry run: $label would send ${bytes.size} bytes (group=0x%02X).".format(
                        if (powerClean) (groupIndex or 0x10) else groupIndex
                    )
                } else {
                    val sent = withContext(Dispatchers.IO) { sendPrintBytes(state, bytes, label) }
                    "$label started ($sent). Enable Live Monitor to watch cleaning complete."
                }
                appendLog(msg)
                showDialog(label, msg)
            } catch (e: Exception) {
                appendLog("$label error: ${e.message}")
                showDialog("$label Failed", e.message ?: "Unknown error")
            } finally {
                setBusy(false)
            }
        }
    }

    fun runPrintMaintenanceJob(
        label: String,
        bytesProvider: () -> ByteArray,
        requestUsbPermission: (UsbDevice) -> Unit
    ) {
        if (_uiState.value.busy) return
        val state = _uiState.value
        if (!ensureTransportReady(state, requestUsbPermission) {
                runPrintMaintenanceJob(label, bytesProvider, requestUsbPermission)
            }
        ) return

        viewModelScope.launch {
            setBusy(true, "Sending $label…")
            try {
                val bytes = bytesProvider()
                val msg = if (state.dryRun) {
                    "Dry run: $label would send ${bytes.size} bytes."
                } else {
                    val sent = withContext(Dispatchers.IO) { sendPrintBytes(state, bytes, label) }
                    "$label sent ($sent)."
                }
                appendLog(msg)
                showDialog(label, msg)
            } catch (e: Exception) {
                appendLog("$label error: ${e.message}")
                showDialog("$label Failed", e.message ?: "Unknown error")
            } finally {
                setBusy(false)
            }
        }
    }

    private fun sendPrintBytes(state: DoctorUiState, bytes: ByteArray, jobName: String): String {
        val traceFn: ((String) -> Unit)? = if (state.verboseTrace) {
            { line -> appendLog(line) }
        } else null

        return if (state.connectionMode == ConnectionMode.USB) {
            val mgr = usbManager ?: throw IllegalStateException("Android UsbManager unavailable")
            val dev = resolveUsbDevice(state)
                ?: throw IllegalStateException("No Epson USB printer connected")
            PrintJobSender.sendOverUsb(
                usbManager = mgr,
                device = dev,
                data = bytes,
                pinnedInterfaceId = state.pinnedUsbInterface,
                trace = traceFn
            )
        } else {
            val ip = state.ipAddress.trim()
            require(ip.isNotEmpty()) { "Enter the printer IP address first." }
            PrintJobSender.sendOverWifi(
                host = ip,
                data = bytes,
                jobName = jobName,
                preference = state.printTransportPref,
                wifiNetwork = discovery.findActiveWifiNetwork(),
                trace = traceFn
            )
        }
    }

    // ------------------------------------------------------------- Waste Resets

    fun resetWasteCounters(requestUsbPermission: (UsbDevice) -> Unit) {
        if (_uiState.value.busy) return
        val state = _uiState.value
        val modelCfg = resolveSelectedModel(state.selectedModel) ?: return
        if (!ensureTransportReady(state, requestUsbPermission) { resetWasteCounters(requestUsbPermission) }) return

        viewModelScope.launch {
            setBusy(true, if (state.dryRun) "Dry-run waste reset…" else "Resetting waste counters…")
            try {
                val result = withContext(Dispatchers.IO) {
                    openPrinter(modelCfg, state).use { printer ->
                        printer.resetWasteInkLevels(dryRun = state.dryRun)
                    }
                }
                appendLog(result.message)
                showDialog(
                    if (result.success) "Waste Reset Complete" else "Waste Reset Failed",
                    result.message
                )
            } catch (e: Exception) {
                appendLog("Reset error: ${e.message}")
                showDialog("Waste Reset Failed", e.message ?: "Unknown error")
            } finally {
                setBusy(false)
            }
        }
    }

    fun temporaryResetWaste(requestUsbPermission: (UsbDevice) -> Unit) {
        if (_uiState.value.busy) return
        val state = _uiState.value
        val modelCfg = resolveSelectedModel(state.selectedModel) ?: return
        if (!ensureTransportReady(state, requestUsbPermission) { temporaryResetWaste(requestUsbPermission) }) return

        viewModelScope.launch {
            setBusy(true, "Sending temporary reset…")
            try {
                val result = withContext(Dispatchers.IO) {
                    openPrinter(modelCfg, state).use { printer ->
                        printer.temporaryResetWaste(mode = 1, dryRun = state.dryRun)
                    }
                }
                appendLog(result.message)
                showDialog(
                    if (result.success) "Temporary Reset Accepted" else "Temporary Reset Failed",
                    result.message
                )
            } catch (e: Exception) {
                appendLog("Temporary reset error: ${e.message}")
                showDialog("Temporary Reset Failed", e.message ?: "Unknown error")
            } finally {
                setBusy(false)
            }
        }
    }

    // ------------------------------------------------------------- EEPROM & Low-Level Debug Tools

    fun dumpEepromRange(requestUsbPermission: (UsbDevice) -> Unit) {
        if (_uiState.value.busy) return
        val state = _uiState.value
        val modelCfg = resolveSelectedModel(state.selectedModel) ?: return
        val start = parseHexOrDec(state.eepromStartHex)
        val end = parseHexOrDec(state.eepromEndHex)
        if (start == null || end == null || start < 0 || end > 0xFFFF || end < start) {
            showDialog("Invalid range", "Enter valid EEPROM addresses between 0x0000 and 0xFFFF (start <= end).")
            return
        }
        if (end - start > 511) {
            showDialog("Range too large", "Limit each EEPROM dump to 512 bytes (e.g. 0x0000 to 0x01FF).")
            return
        }
        if (!ensureTransportReady(state, requestUsbPermission) { dumpEepromRange(requestUsbPermission) }) return

        viewModelScope.launch {
            setBusy(true, "Reading EEPROM 0x%04X..0x%04X…".format(start, end))
            try {
                val dump = withContext(Dispatchers.IO) {
                    openPrinter(modelCfg, state).use { printer ->
                        printer.dumpEeprom(start, end)
                    }
                }
                val rows = mutableListOf<EepromDumpRow>()
                var addr = start
                while (addr <= end) {
                    val rowVals = mutableListOf<Int?>()
                    for (offset in 0 until 8) {
                        val a = addr + offset
                        if (a <= end) rowVals.add(dump[a])
                    }
                    rows.add(EepromDumpRow(addr, rowVals))
                    addr += 8
                }
                val okCount = dump.values.count { it != null }
                _uiState.update { it.copy(eepromDump = rows) }
                appendLog("EEPROM dump 0x%04X..0x%04X: read $okCount/${dump.size} bytes.".format(start, end))
            } catch (e: Exception) {
                appendLog("EEPROM dump error: ${e.message}")
                showDialog("EEPROM Read Failed", e.message ?: "Unknown error")
            } finally {
                setBusy(false)
            }
        }
    }

    fun writeSingleEepromByte(requestUsbPermission: (UsbDevice) -> Unit) {
        if (_uiState.value.busy) return
        val state = _uiState.value
        val modelCfg = resolveSelectedModel(state.selectedModel) ?: return
        val addr = parseHexOrDec(state.eepromWriteAddrHex)
        val value = parseHexOrDec(state.eepromWriteValHex)
        if (addr == null || addr !in 0..0xFFFF || value == null || value !in 0..0xFF) {
            showDialog("Invalid address/value", "Address must be 0x0000..0xFFFF and value must be 0x00..0xFF.")
            return
        }
        if (!ensureTransportReady(state, requestUsbPermission) { writeSingleEepromByte(requestUsbPermission) }) return

        viewModelScope.launch {
            setBusy(true, "Writing EEPROM 0x%04X…".format(addr))
            try {
                val ok = withContext(Dispatchers.IO) {
                    openPrinter(modelCfg, state).use { printer ->
                        printer.writeEeprom(addr, value, verify = true, dryRun = state.dryRun)
                    }
                }
                val msg = if (ok) {
                    if (state.dryRun) {
                        "Dry run verified: address 0x%04X is readable (would write 0x%02X).".format(addr, value)
                    } else {
                        "Wrote 0x%02X to EEPROM 0x%04X and verified read-back.".format(value, addr)
                    }
                } else {
                    "EEPROM write to 0x%04X failed or did not commit.".format(addr)
                }
                appendLog(msg)
                showDialog(if (ok) "EEPROM Write OK" else "EEPROM Write Failed", msg)
            } catch (e: Exception) {
                appendLog("EEPROM write error: ${e.message}")
                showDialog("EEPROM Write Failed", e.message ?: "Unknown error")
            } finally {
                setBusy(false)
            }
        }
    }

    fun testCustomReadKey(requestUsbPermission: (UsbDevice) -> Unit) {
        if (_uiState.value.busy) return
        val state = _uiState.value
        val modelCfg = resolveSelectedModel(state.selectedModel) ?: return
        val keyBytes = parseHexBytes(state.testReadKeyHex)
        if (keyBytes == null || keyBytes.size != 2) {
            showDialog("Invalid Read Key", "Enter exactly 2 hex bytes separated by space (e.g. 4A 36 or 97 07).")
            return
        }
        if (!ensureTransportReady(state, requestUsbPermission) { testCustomReadKey(requestUsbPermission) }) return

        val r1 = keyBytes[0].toInt() and 0xFF
        val r2 = keyBytes[1].toInt() and 0xFF
        viewModelScope.launch {
            setBusy(true, "Testing read key %02X %02X…".format(r1, r2))
            try {
                val v = withContext(Dispatchers.IO) {
                    openPrinter(modelCfg, state).use { it.testReadKey(r1, r2, 0x0000) }
                }
                val msg = if (v != null) {
                    "Read key [%02X %02X] VALID! EEPROM[0x0000] = 0x%02X.".format(r1, r2, v)
                } else {
                    "Read key [%02X %02X] rejected or EEPROM locked on this transport.".format(r1, r2)
                }
                appendLog(msg)
                showDialog("Read Key Test", msg)
            } catch (e: Exception) {
                appendLog("Read key test error: ${e.message}")
                showDialog("Read Key Test Failed", e.message ?: "Unknown error")
            } finally {
                setBusy(false)
            }
        }
    }

    fun sendRawEpsonCtrl(requestUsbPermission: (UsbDevice) -> Unit) {
        if (_uiState.value.busy) return
        val state = _uiState.value
        val modelCfg = resolveSelectedModel(state.selectedModel) ?: return
        val cmd = state.rawCmdName
        if (cmd.length != 2) {
            showDialog("Invalid command", "EPSON-CTRL command must be exactly 2 characters (e.g. st, vi, di, ia, ot).")
            return
        }
        val payload = parseHexBytes(state.rawCmdPayloadHex)
        if (payload == null) {
            showDialog("Invalid hex payload", "Enter space-separated hex bytes (e.g. 01 or 01 01), or leave empty.")
            return
        }
        if (!ensureTransportReady(state, requestUsbPermission) { sendRawEpsonCtrl(requestUsbPermission) }) return

        viewModelScope.launch {
            setBusy(true, "Sending '$cmd'…")
            try {
                val reply = withContext(Dispatchers.IO) {
                    openPrinter(modelCfg, state).use { printer ->
                        printer.sendRawCommand(cmd, payload)
                    }
                }
                val output = if (reply != null) {
                    val ascii = reply.map { b ->
                        val c = b.toInt() and 0xFF
                        if (c in 32..126 || c == '\n'.code || c == '\r'.code) c.toChar() else '.'
                    }.joinToString("")
                    RawCommandOutput(
                        command = cmd,
                        payloadHex = EpsonCtrl.toHex(payload),
                        responseHex = EpsonCtrl.toHex(reply),
                        responseAscii = ascii
                    )
                } else {
                    RawCommandOutput(cmd, EpsonCtrl.toHex(payload), "(no reply)", "")
                }
                _uiState.update { it.copy(rawCmdOutput = output) }
                appendLog("Raw '$cmd' (${payload.size}B) -> ${reply?.size ?: 0}B reply.")
            } catch (e: Exception) {
                appendLog("Raw command error: ${e.message}")
                showDialog("Raw Command Failed", e.message ?: "Unknown error")
            } finally {
                setBusy(false)
            }
        }
    }

    fun buildShareableReportText(): String? {
        val rep = _uiState.value.report ?: return null
        return EpsonPrinter.formatReportText(rep)
    }

    fun buildShareableEepromDumpText(): String? {
        val state = _uiState.value
        if (state.eepromDump.isEmpty()) return null
        return buildString {
            appendLine("Epson Printer Doctor EEPROM Backup — ${state.selectedModel} — ${LocalDateTime.now().format(reportFmt)}")
            appendLine("Range: ${state.eepromStartHex}..${state.eepromEndHex}")
            appendLine()
            for (row in state.eepromDump) {
                val hexPart = row.values.joinToString(" ") { v -> v?.let { "%02X".format(it) } ?: "--" }
                val asciiPart = row.values.joinToString("") { v ->
                    if (v != null && v in 32..126) v.toChar().toString() else "."
                }
                appendLine("%04X: %-23s | %s".format(row.startAddr, hexPart, asciiPart))
            }
        }
    }

    private fun resolveSelectedModel(name: String) =
        modelDatabase.get(name) ?: run {
            showDialog("Unsupported model", "Pick a supported Epson model first (e.g. L3250, L3110, XP-205).")
            null
        }

    private fun resolveUsbDevice(state: DoctorUiState): UsbDevice? {
        val dev = state.usbPrinters.firstOrNull { it.device.deviceName == state.selectedUsbDeviceName }?.device
            ?: state.usbPrinters.firstOrNull()?.device
        if (dev == null) {
            showDialog(
                "No Epson USB printer",
                "Plug in your Epson printer with a USB OTG adapter/cable, turn it on, and tap Detect."
            )
        }
        return dev
    }

    private fun openPrinter(
        modelCfg: PrinterModelConfig,
        state: DoctorUiState
    ): EpsonPrinter {
        val traceFn: ((String) -> Unit)? = if (state.verboseTrace) {
            { line -> appendLog(line) }
        } else null

        val transport: EpsonTransport = if (state.connectionMode == ConnectionMode.USB) {
            val mgr = usbManager ?: throw IllegalStateException("Android UsbManager unavailable")
            val dev = resolveUsbDevice(state)
                ?: throw IllegalStateException("No Epson USB device connected")
            val usbTransport = AndroidUsbTransport(
                usbManager = mgr,
                device = dev,
                pinnedInterfaceId = state.pinnedUsbInterface,
                trace = traceFn
            )
            UsbD4EpsonTransport(usbTransport, trace = traceFn)
        } else {
            val ip = state.ipAddress.trim()
            require(ip.isNotEmpty()) { "Enter the printer IP address first." }
            SnmpEpsonTransport(
                host = ip,
                bindSocket = discovery.wifiSocketBinder(),
                trace = traceFn
            )
        }
        return EpsonPrinter(
            config = modelCfg,
            transport = transport,
            fatalCodeMeanings = modelDatabase.fatalCodeMeanings,
            fatalLookup = { kind, code -> modelDatabase.lookupFatalMeaning(modelCfg, kind, code) },
            log = { msg -> appendLog(msg) }
        )
    }

    private fun setBusy(busy: Boolean, label: String = "") {
        _uiState.update { it.copy(busy = busy, busyLabel = label) }
    }

    private fun showDialog(title: String, message: String) {
        _uiState.update { it.copy(statusDialogTitle = title, statusDialogMessage = message) }
    }

    private fun appendLog(msg: String) {
        val line = "${LocalTime.now().format(timeFmt)}  $msg"
        _uiState.update { state ->
            val updated = (state.activityLog + line).takeLast(500)
            state.copy(activityLog = updated)
        }
    }

    override fun onCleared() {
        stopLiveMonitor()
        super.onCleared()
    }

    companion object {
        fun parseHexOrDec(input: String): Int? {
            val s = input.trim()
            if (s.isEmpty()) return null
            return try {
                if (s.startsWith("0x", ignoreCase = true)) {
                    s.substring(2).toInt(16)
                } else {
                    s.toInt(10)
                }
            } catch (_: NumberFormatException) {
                null
            }
        }

        fun parseHexBytes(input: String): ByteArray? {
            val s = input.trim()
            if (s.isEmpty()) return ByteArray(0)
            val tokens = s.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
            return try {
                ByteArray(tokens.size) { idx ->
                    val cleaned = tokens[idx].removePrefix("0x").removePrefix("0X")
                    val v = cleaned.toInt(16)
                    require(v in 0..0xFF)
                    v.toByte()
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
