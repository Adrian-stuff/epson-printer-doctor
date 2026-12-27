package com.epsonprinterdoctor.ui

import android.hardware.usb.UsbDevice
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.epsonprinterdoctor.protocol.BorderlessExpansion
import com.epsonprinterdoctor.protocol.DiagnosticReport
import com.epsonprinterdoctor.protocol.EpsonPrinter
import com.epsonprinterdoctor.protocol.Escp2Commands
import com.epsonprinterdoctor.protocol.Escp2RasterEncoder
import com.epsonprinterdoctor.protocol.FatalCatalogEntry
import com.epsonprinterdoctor.protocol.ImageScaleMode
import com.epsonprinterdoctor.protocol.MaintenanceOpDef
import com.epsonprinterdoctor.protocol.MediaType
import com.epsonprinterdoctor.protocol.PaperSize
import com.epsonprinterdoctor.protocol.PrintDirection
import com.epsonprinterdoctor.protocol.PrintQuality
import com.epsonprinterdoctor.protocol.PrintTransportPreference
import com.epsonprinterdoctor.protocol.PrinterModelConfig
import com.epsonprinterdoctor.protocol.TestChartKind

private sealed class PendingConfirmAction {
    data object ResetWaste : PendingConfirmAction()
    data object TempReset : PendingConfirmAction()
    data object RawWrite : PendingConfirmAction()
    data class PowerClean(val group: Int, val label: String) : PendingConfirmAction()
    data class InkCharge(val op: MaintenanceOpDef) : PendingConfirmAction()
}

private val TechnicalInputOptions = KeyboardOptions(
    keyboardType = KeyboardType.Uri,
    autoCorrectEnabled = false
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DoctorApp(
    viewModel: PrinterDoctorViewModel,
    onRequestUsbPermission: (UsbDevice) -> Unit,
    onPickImage: () -> Unit,
    onShareText: (title: String, text: String) -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }
    var showModelPicker by remember { mutableStateOf(false) }
    var pendingConfirm by remember { mutableStateOf<PendingConfirmAction?>(null) }

    val modelConfig = remember(state.selectedModel) { viewModel.currentModelConfig() }
    val catalogResults = remember(state.errorSearchQuery, state.errorKindFilter) {
        viewModel.modelDatabase.searchFatalCatalog(state.errorSearchQuery, state.errorKindFilter)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Epson Printer Doctor",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (state.busy && state.busyLabel.isNotBlank()) state.busyLabel else state.headline,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = MaterialTheme.colorScheme.onPrimary,
                    actionIconContentColor = MaterialTheme.colorScheme.onPrimary
                ),
                actions = {
                    if (state.report != null) {
                        IconButton(onClick = {
                            viewModel.buildShareableReportText()?.let { txt ->
                                onShareText("Epson Printer Doctor Report (${state.selectedModel})", txt)
                            }
                        }) {
                            Icon(Icons.Default.Share, contentDescription = "Share Report")
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (state.busy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            ConnectionCard(
                state = state,
                onModeChange = viewModel::setConnectionMode,
                onOpenModelPicker = { showModelPicker = true },
                onIpChange = viewModel::setIpAddress,
                onSelectUsb = viewModel::selectUsbDevice,
                onRequestUsbPermission = onRequestUsbPermission,
                onSelectWifi = viewModel::selectWifiPrinter,
                onDetect = { viewModel.detectPrinters(onRequestUsbPermission) },
                onRead = { viewModel.readPrinter(onRequestUsbPermission) }
            )

            TabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("Status", maxLines = 1, fontSize = 11.sp) },
                    icon = { Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(18.dp)) }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text("Print", maxLines = 1, fontSize = 11.sp) },
                    icon = { Icon(Icons.Default.Print, contentDescription = null, modifier = Modifier.size(18.dp)) }
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    text = { Text("Clean", maxLines = 1, fontSize = 11.sp) },
                    icon = { Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(18.dp)) }
                )
                Tab(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    text = { Text("Errors", maxLines = 1, fontSize = 11.sp) },
                    icon = { Icon(Icons.Default.ErrorOutline, contentDescription = null, modifier = Modifier.size(18.dp)) }
                )
                Tab(
                    selected = selectedTab == 4,
                    onClick = { selectedTab = 4 },
                    text = { Text("Debug", maxLines = 1, fontSize = 11.sp) },
                    icon = { Icon(Icons.Default.BugReport, contentDescription = null, modifier = Modifier.size(18.dp)) }
                )
            }

            when (selectedTab) {
                0 -> OverviewTab(
                    state = state,
                    onToggleLiveMonitor = { viewModel.toggleLiveMonitor(onRequestUsbPermission) },
                    onShareReport = {
                        viewModel.buildShareableReportText()?.let { txt ->
                            onShareText("Epson Printer Doctor Report (${state.selectedModel})", txt)
                        }
                    }
                )
                1 -> PrintTestTab(
                    state = state,
                    onSelectChart = viewModel::setTestChartKind,
                    onPickImage = onPickImage,
                    onQualityChange = viewModel::setPrintQuality,
                    onPaperSizeChange = viewModel::setPaperSize,
                    onMediaTypeChange = viewModel::setMediaType,
                    onBorderlessChange = viewModel::setBorderless,
                    onBorderlessExpansionChange = viewModel::setBorderlessExpansion,
                    onScaleModeChange = viewModel::setImageScaleMode,
                    onDirectionChange = viewModel::setPrintDirection,
                    onMonochromeChange = viewModel::setMonochrome,
                    onQuietModeChange = viewModel::setQuietMode,
                    onPrint = { viewModel.printImageTest(onRequestUsbPermission) }
                )
                2 -> MaintenanceTab(
                    state = state,
                    modelConfig = modelConfig,
                    onRunServiceClean = { op -> viewModel.runModelMaintenanceOp(op, onRequestUsbPermission) },
                    onRequestInkCharge = { op -> pendingConfirm = PendingConfirmAction.InkCharge(op) },
                    onRunEscp2Clean = { group, label ->
                        viewModel.runEscp2Cleaning(group, powerClean = false, label = label, onRequestUsbPermission)
                    },
                    onRequestPowerClean = { group, label ->
                        pendingConfirm = PendingConfirmAction.PowerClean(group, label)
                    },
                    onNozzleCheck = { alt ->
                        viewModel.runPrintMaintenanceJob(
                            label = if (alt) "Nozzle Check (Alt)" else "Nozzle Check",
                            bytesProvider = { Escp2Commands.nozzleCheck(if (alt) 1 else 0) },
                            requestUsbPermission = onRequestUsbPermission
                        )
                    },
                    onColorTestPattern = {
                        viewModel.runPrintMaintenanceJob(
                            label = "CMYK Color Test Pattern",
                            bytesProvider = { Escp2Commands.colorTestPattern() },
                            requestUsbPermission = onRequestUsbPermission
                        )
                    },
                    onPaperFeed = {
                        viewModel.runPrintMaintenanceJob(
                            label = "Paper Feed / Eject",
                            bytesProvider = { Escp2Commands.formFeed() },
                            requestUsbPermission = onRequestUsbPermission
                        )
                    },
                    onResetJobState = {
                        viewModel.runPrintMaintenanceJob(
                            label = "Reset Printer Job State",
                            bytesProvider = { Escp2Commands.resetJobState() },
                            requestUsbPermission = onRequestUsbPermission
                        )
                    },
                    onResetWaste = { pendingConfirm = PendingConfirmAction.ResetWaste },
                    onTempReset = { pendingConfirm = PendingConfirmAction.TempReset }
                )
                3 -> ErrorsAndStatsTab(
                    state = state,
                    catalogResults = catalogResults,
                    onSearchQueryChange = viewModel::setErrorSearchQuery,
                    onKindFilterChange = viewModel::setErrorKindFilter
                )
                4 -> DebugTab(
                    state = state,
                    onDryRunChange = viewModel::setDryRun,
                    onVerboseTraceChange = viewModel::setVerboseTrace,
                    onPinnedUsbInterfaceChange = viewModel::setPinnedUsbInterface,
                    onPrintPrefChange = viewModel::setPrintTransportPreference,
                    onEepromStartChange = viewModel::setEepromStartHex,
                    onEepromEndChange = viewModel::setEepromEndHex,
                    onDumpEeprom = { viewModel.dumpEepromRange(onRequestUsbPermission) },
                    onShareEepromDump = {
                        viewModel.buildShareableEepromDumpText()?.let { txt ->
                            onShareText("EEPROM Backup (${state.selectedModel})", txt)
                        }
                    },
                    onWriteAddrChange = viewModel::setEepromWriteAddrHex,
                    onWriteValChange = viewModel::setEepromWriteValHex,
                    onRequestWrite = { pendingConfirm = PendingConfirmAction.RawWrite },
                    onTestReadKeyHexChange = viewModel::setTestReadKeyHex,
                    onTestReadKey = { viewModel.testCustomReadKey(onRequestUsbPermission) },
                    onRawCmdChange = viewModel::setRawCmdName,
                    onRawPayloadChange = viewModel::setRawCmdPayloadHex,
                    onSendRaw = { viewModel.sendRawEpsonCtrl(onRequestUsbPermission) },
                    onClearLog = viewModel::clearLog,
                    onShareLog = {
                        onShareText(
                            "Epson Printer Doctor Debug Log",
                            state.activityLog.joinToString("\n")
                        )
                    }
                )
            }
        }
    }

    if (showModelPicker) {
        ModelPickerDialog(
            allModels = viewModel.modelDatabase.search(""),
            selectedModel = state.selectedModel,
            onSelect = {
                viewModel.setSelectedModel(it)
                showModelPicker = false
            },
            onDismiss = { showModelPicker = false }
        )
    }

    pendingConfirm?.let { action ->
        val (title, body, confirmLabel) = when (action) {
            PendingConfirmAction.ResetWaste -> Triple(
                if (state.dryRun) "Dry-Run Waste Counter Reset?" else "Reset Waste Ink Counters?",
                "This writes the waste ink counters in the ${state.selectedModel}'s EEPROM back to 0%.\n\n" +
                    "Only do this after replacing the waste ink pad or fitting an external waste ink tank. " +
                    "Otherwise ink can overflow inside the printer.",
                if (state.dryRun) "Run Dry-Run" else "Reset to 0%"
            )
            PendingConfirmAction.TempReset -> Triple(
                "Send Temporary Waste Reset?",
                "This sends Epson's temporary waste reset command (rw). It lets the printer work again " +
                    "for a limited time without writing to EEPROM.\n\n" +
                    "Only do this if the waste ink pad has capacity or an external tank is installed.",
                if (state.dryRun) "Run Dry-Run" else "Send Reset"
            )
            PendingConfirmAction.RawWrite -> Triple(
                if (state.dryRun) "Dry-Run Raw EEPROM Write?" else "Write Raw EEPROM Byte?",
                "Address: ${state.eepromWriteAddrHex}\nValue: ${state.eepromWriteValHex}\n" +
                    "Model: ${state.selectedModel}\n\n" +
                    "Writing the wrong EEPROM address can break calibration or brick the printer. " +
                    "Every write is read back to verify.",
                if (state.dryRun) "Simulate Write" else "Write Byte"
            )
            is PendingConfirmAction.PowerClean -> Triple(
                "Start ${action.label}?",
                "Power Cleaning uses significantly more ink than standard head cleaning and fills the " +
                    "waste ink pad faster.\n\n" +
                    "Make sure all ink tanks are at least 1/3 full before starting, and wait at least " +
                    "12 hours before running another Power Clean.",
                if (state.dryRun) "Simulate" else "Start Power Clean"
            )
            is PendingConfirmAction.InkCharge -> Triple(
                "Start ${action.op.name} / Ink Flush?",
                "Ink Flush / Initial Ink Charge performs a heavy purge through the ink lines and printhead.\n\n" +
                    "• Consumes a large amount of ink\n" +
                    "• Significantly increases the waste ink pad counter\n" +
                    "• Takes several minutes — do NOT power off the printer while running\n\n" +
                    "Ensure ink tanks are well-filled before continuing.",
                if (state.dryRun) "Simulate" else "Start Ink Flush"
            )
        }
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            icon = { Icon(Icons.Default.Warning, contentDescription = null, tint = StatusOrange) },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = StatusRed),
                    onClick = {
                        pendingConfirm = null
                        when (action) {
                            PendingConfirmAction.ResetWaste -> viewModel.resetWasteCounters(onRequestUsbPermission)
                            PendingConfirmAction.TempReset -> viewModel.temporaryResetWaste(onRequestUsbPermission)
                            PendingConfirmAction.RawWrite -> viewModel.writeSingleEepromByte(onRequestUsbPermission)
                            is PendingConfirmAction.PowerClean -> viewModel.runEscp2Cleaning(
                                action.group,
                                powerClean = true,
                                label = action.label,
                                requestUsbPermission = onRequestUsbPermission
                            )
                            is PendingConfirmAction.InkCharge -> viewModel.runModelMaintenanceOp(
                                action.op,
                                onRequestUsbPermission
                            )
                        }
                    }
                ) { Text(confirmLabel) }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) { Text("Cancel") }
            }
        )
    }

    if (state.statusDialogTitle != null && state.statusDialogMessage != null) {
        AlertDialog(
            onDismissRequest = viewModel::dismissDialog,
            title = { Text(state.statusDialogTitle!!) },
            text = { Text(state.statusDialogMessage!!) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissDialog) { Text("OK") }
            }
        )
    }
}

@Composable
private fun ConnectionCard(
    state: DoctorUiState,
    onModeChange: (ConnectionMode) -> Unit,
    onOpenModelPicker: () -> Unit,
    onIpChange: (String) -> Unit,
    onSelectUsb: (String) -> Unit,
    onRequestUsbPermission: (UsbDevice) -> Unit,
    onSelectWifi: (com.epsonprinterdoctor.protocol.DiscoveredNetworkPrinter) -> Unit,
    onDetect: () -> Unit,
    onRead: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = state.connectionMode == ConnectionMode.USB,
                    onClick = { onModeChange(ConnectionMode.USB) },
                    label = { Text("USB OTG") },
                    leadingIcon = { Icon(Icons.Default.Usb, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                FilterChip(
                    selected = state.connectionMode == ConnectionMode.WIFI,
                    onClick = { onModeChange(ConnectionMode.WIFI) },
                    label = { Text("Wi-Fi") },
                    leadingIcon = { Icon(Icons.Default.Wifi, contentDescription = null, modifier = Modifier.size(16.dp)) }
                )
                Spacer(modifier = Modifier.weight(1f))
                OutlinedButton(
                    onClick = onOpenModelPicker,
                    enabled = !state.busy
                ) {
                    Text(
                        text = state.selectedModel.ifBlank { "Pick Model" },
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }

            if (state.connectionMode == ConnectionMode.USB) {
                if (state.usbPrinters.isEmpty()) {
                    Text(
                        text = "No Epson USB printer detected. Connect via USB OTG cable & tap Detect.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    for (dev in state.usbPrinters) {
                        val selected = dev.device.deviceName == state.selectedUsbDeviceName
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surfaceVariant
                                )
                                .clickable { onSelectUsb(dev.device.deviceName) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = dev.productName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "VID:PID %04X:%04X • %s".format(
                                        dev.device.vendorId,
                                        dev.device.productId,
                                        if (dev.hasPermission) "USB Permitted" else "Needs Permission"
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (dev.hasPermission) StatusGreen else StatusOrange
                                )
                            }
                            if (!dev.hasPermission) {
                                TextButton(onClick = { onRequestUsbPermission(dev.device) }) {
                                    Text("Allow")
                                }
                            }
                        }
                    }
                }
            } else {
                OutlinedTextField(
                    value = state.ipAddress,
                    onValueChange = onIpChange,
                    label = { Text("Printer IP Address (e.g. 192.168.1.50 or 192.168.223.1)") },
                    singleLine = true,
                    keyboardOptions = TechnicalInputOptions,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !state.busy
                )
                if (state.wifiPrinters.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        for (p in state.wifiPrinters) {
                            FilterChip(
                                selected = p.ip == state.ipAddress,
                                onClick = { onSelectWifi(p) },
                                label = { Text("${p.detectedModel ?: p.name} (${p.ip})") }
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onDetect,
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Detect")
                }
                Button(
                    onClick = onRead,
                    enabled = !state.busy,
                    modifier = Modifier.weight(1.4f)
                ) {
                    if (state.busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    } else {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    Text("Read Printer")
                }
            }
        }
    }
}

@Composable
private fun OverviewTab(
    state: DoctorUiState,
    onToggleLiveMonitor: () -> Unit,
    onShareReport: () -> Unit
) {
    val report = state.report
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SectionCard(
            title = "Status & Errors",
            trailing = {
                FilterChip(
                    selected = state.liveMonitorActive,
                    onClick = onToggleLiveMonitor,
                    label = { Text(if (state.liveMonitorActive) "Live ON" else "Live 3s") }
                )
            }
        ) {
            val st = report?.status
            KeyValueRow("Status", st?.statusText ?: "–")
            KeyValueRow(
                label = "Current error",
                value = st?.errorText ?: if (report != null) "None" else "–",
                valueColor = when {
                    st?.errorText != null -> StatusRed
                    report != null -> StatusGreen
                    else -> MaterialTheme.colorScheme.onSurface
                },
                bold = st?.errorText != null
            )
            KeyValueRow(
                "Warnings",
                st?.warnings?.takeIf { it.isNotEmpty() }?.joinToString("; ")
                    ?: if (report != null) "None" else "–"
            )
            KeyValueRow(
                "Firmware / Serial",
                if (report != null) "${report.firmware ?: "?"}  /  ${report.serial ?: "?"}" else "–"
            )
            report?.headId?.let { KeyValueRow("Printhead ID", it) }
            report?.powerOffTimer?.let { KeyValueRow("Power-off timer", it) }
            if (!report?.cartridges.isNullOrEmpty()) {
                KeyValueRow("Cartridges (ia)", report!!.cartridges.joinToString(", "))
            }
            st?.paperJam?.let { KeyValueRow("Paper jam", it) }
            st?.trayOpen?.let { KeyValueRow("Tray", it) }
            st?.temperature?.let { KeyValueRow("Temperature", it) }
            if (!st?.maintenanceBoxes.isNullOrEmpty()) {
                KeyValueRow("Maintenance box", st!!.maintenanceBoxes.joinToString("; "))
            }
            if (!report?.problems.isNullOrEmpty()) {
                Spacer(Modifier.height(4.dp))
                for (problem in report!!.problems) {
                    Text(
                        text = "⚠ $problem",
                        style = MaterialTheme.typography.bodySmall,
                        color = StatusOrange
                    )
                }
            }
        }

        SectionCard(title = "Ink Levels") {
            val inks = report?.status?.inkLevels
            if (inks.isNullOrEmpty()) {
                Text(
                    text = if (report == null) "Read the printer to view ink levels." else "No ink levels reported.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                for (ink in inks) {
                    val colorName = ink.inkColorName.ifBlank { ink.cartridgeName }
                    LevelBarRow(
                        label = colorName,
                        percent = ink.percent.toDouble(),
                        barColor = inkColorFor(colorName),
                        note = if (ink.percent < 15) "LOW" else ""
                    )
                }
            }
        }

        SectionCard(title = "Waste Ink Pads") {
            val waste = report?.wasteLevels
            if (report == null) {
                Text(
                    text = "Read the printer to inspect waste ink pad counters.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else if (waste == null || waste.isEmpty()) {
                Text(
                    text = "Not readable from EEPROM (newer firmware blocks Wi-Fi EEPROM reads — try USB OTG).",
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusOrange
                )
            } else {
                for ((k, pct) in waste) {
                    val barColor = when {
                        pct >= 100.0 -> StatusRed
                        pct >= 85.0 -> StatusOrange
                        else -> StatusGreen
                    }
                    LevelBarRow(
                        label = EpsonPrinter.WASTE_LABELS[k] ?: k,
                        percent = pct,
                        barColor = barColor,
                        note = if (pct >= 100.0) "FULL" else ""
                    )
                }
            }
        }

        if (report != null && (report.deviceId.isNotEmpty() || report.snmpInfo.isNotEmpty())) {
            SectionCard(title = "Device Identity & Network") {
                for ((k, v) in report.deviceId) KeyValueRow(k, v)
                for ((k, v) in report.snmpInfo) KeyValueRow(k, v)
            }
        }

        if (report != null) {
            OutlinedButton(
                onClick = onShareReport,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Export / Share Diagnostic Report")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrintTestTab(
    state: DoctorUiState,
    onSelectChart: (TestChartKind) -> Unit,
    onPickImage: () -> Unit,
    onQualityChange: (PrintQuality) -> Unit,
    onPaperSizeChange: (PaperSize) -> Unit,
    onMediaTypeChange: (MediaType) -> Unit,
    onBorderlessChange: (Boolean) -> Unit,
    onBorderlessExpansionChange: (BorderlessExpansion) -> Unit,
    onScaleModeChange: (ImageScaleMode) -> Unit,
    onDirectionChange: (PrintDirection) -> Unit,
    onMonochromeChange: (Boolean) -> Unit,
    onQuietModeChange: (Boolean) -> Unit,
    onPrint: () -> Unit
) {
    val settings = state.printSettings
    val (targetW, targetH) = remember(settings) { Escp2RasterEncoder.computeTargetSize(settings) }
    val paperAspect = remember(settings.paperSize) {
        (settings.paperSize.widthMm / settings.paperSize.heightMm).toFloat()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (state.dryRun) {
            Text(
                text = "Dry-run mode is ON — image rasterization will run & report exact ESC/P-2 size without printing.",
                style = MaterialTheme.typography.labelMedium,
                color = StatusOrange
            )
        }

        // 1. Live Page Preview Card
        SectionCard(
            title = "Print Preview",
            trailing = {
                Text(
                    text = if (settings.borderless) "BORDERLESS" else "MARGIN ${settings.marginMm.toInt()}mm",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (settings.borderless) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        ) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .height(210.dp)
                        .aspectRatio(paperAspect)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.White)
                        .border(
                            width = 1.5.dp,
                            color = if (settings.borderless) MaterialTheme.colorScheme.primary else Color(0xFFBDBDBD),
                            shape = RoundedCornerShape(4.dp)
                        )
                        .padding(if (settings.borderless) 0.dp else 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = state.previewBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "Print test preview",
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
            }
            Text(
                text = "Output: ${targetW}×${targetH} px @ ${settings.quality.hDpi}×${settings.quality.vDpi} DPI • " +
                    "${settings.paperSize.label} • ${if (settings.monochrome) "Mono (K)" else "CMYK 2-bit VSD"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // 2. Test Chart or Custom Photo Source
        SectionCard(title = "Test Image / Diagnostic Chart") {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (kind in listOf(
                    TestChartKind.CMYK_GRADIENT,
                    TestChartKind.BORDERLESS_CALIBRATION,
                    TestChartKind.BANDING_ALIGNMENT,
                    TestChartKind.CUSTOM_IMAGE
                )) {
                    FilterChip(
                        selected = state.selectedChart == kind,
                        onClick = { onSelectChart(kind) },
                        label = { Text(kind.label, fontSize = 12.sp) }
                    )
                }
            }
            OutlinedButton(
                onClick = onPickImage,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    if (state.customImageName != null) {
                        "Picked: ${state.customImageName} (${state.customImageWidth}×${state.customImageHeight})"
                    } else {
                        "Pick Photo / Image from Device…"
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // 3. Quality Level
        SectionCard(title = "Print Quality Level") {
            Text(
                text = "Controls ESC/P-2 raster DPI (ESC ( D), print method (ESC ( m), and variable droplet size (ESC ( e).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (q in PrintQuality.entries) {
                    FilterChip(
                        selected = settings.quality == q,
                        onClick = { onQualityChange(q) },
                        label = { Text(q.label, fontSize = 12.sp) }
                    )
                }
            }
        }

        // 4. Borderless & Scaling
        SectionCard(title = "Borderless & Image Scaling") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Borderless Printing (Full Bleed)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Sends US 00 02 + FP 0xFFB0 & expands image past paper edges to eliminate white borders.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.borderless,
                    onCheckedChange = onBorderlessChange,
                    enabled = !state.busy
                )
            }

            if (settings.borderless) {
                Text(
                    text = "Overspray / Bleed Expansion",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (exp in BorderlessExpansion.entries) {
                        FilterChip(
                            selected = settings.borderlessExpansion == exp,
                            onClick = { onBorderlessExpansionChange(exp) },
                            label = { Text(exp.label, fontSize = 12.sp) }
                        )
                    }
                }
            }

            Text(
                text = "Image Scaling",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                for (mode in ImageScaleMode.entries) {
                    FilterChip(
                        selected = settings.scaleMode == mode,
                        onClick = { onScaleModeChange(mode) },
                        label = { Text(mode.label, fontSize = 12.sp) }
                    )
                }
            }
        }

        // 5. Paper Size, Media Type & Head Options
        SectionCard(title = "Paper, Media & Printhead Options") {
            Text(
                text = "Paper Size",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (p in PaperSize.entries) {
                    FilterChip(
                        selected = settings.paperSize == p,
                        onClick = { onPaperSizeChange(p) },
                        label = { Text(p.label, fontSize = 12.sp) }
                    )
                }
            }

            Text(
                text = "Media Type",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (m in MediaType.entries) {
                    FilterChip(
                        selected = settings.mediaType == m,
                        onClick = { onMediaTypeChange(m) },
                        label = { Text(m.label, fontSize = 12.sp) }
                    )
                }
            }

            Text(
                text = "Print Direction (ESC U)",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (d in PrintDirection.entries) {
                    FilterChip(
                        selected = settings.direction == d,
                        onClick = { onDirectionChange(d) },
                        label = { Text(d.label, fontSize = 12.sp) }
                    )
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Monochrome (Black Ink Only)", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Prints pure K channel (ESC ( K = 01) for crisp text & B&W nozzle verification.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.monochrome,
                    onCheckedChange = onMonochromeChange,
                    enabled = !state.busy
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Quiet / Silent Mode (US 05)", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Reduces carriage speed and acoustic noise during printing.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.quietMode,
                    onCheckedChange = onQuietModeChange,
                    enabled = !state.busy
                )
            }
        }

        // 6. Primary Action Button
        Button(
            onClick = onPrint,
            enabled = !state.busy,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
        ) {
            Icon(Icons.Default.Print, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (state.dryRun) {
                    "Simulate Print Test (${settings.quality.label})"
                } else {
                    "Print Image Test (${settings.quality.label})"
                },
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MaintenanceTab(
    state: DoctorUiState,
    modelConfig: PrinterModelConfig?,
    onRunServiceClean: (MaintenanceOpDef) -> Unit,
    onRequestInkCharge: (MaintenanceOpDef) -> Unit,
    onRunEscp2Clean: (group: Int, label: String) -> Unit,
    onRequestPowerClean: (group: Int, label: String) -> Unit,
    onNozzleCheck: (alt: Boolean) -> Unit,
    onColorTestPattern: () -> Unit,
    onPaperFeed: () -> Unit,
    onResetJobState: () -> Unit,
    onResetWaste: () -> Unit,
    onTempReset: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (state.dryRun) {
            Text(
                text = "Dry-run mode is ON — cleaning, flush, test print, and reset commands are simulated.",
                style = MaterialTheme.typography.labelMedium,
                color = StatusOrange
            )
        }

        // 1. Model-specific Head Cleaning Levels (from devices.xml service mode)
        val modelCleanings = modelConfig?.cleanings.orEmpty()
        SectionCard(title = "Head Cleaning — ${state.selectedModel} Levels (Service Mode)") {
            if (modelCleanings.isEmpty()) {
                Text(
                    text = "No model-specific service cleaning levels defined for ${state.selectedModel}. Use Universal ESC/P-2 Cleaning below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    text = "Exact per-model cleaning intensities from Epson service tables (Gentle → Strong).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (op in modelCleanings) {
                        val isStrong = op.name.contains("strong", ignoreCase = true)
                        Button(
                            onClick = { onRunServiceClean(op) },
                            enabled = !state.busy,
                            colors = if (isStrong) ButtonDefaults.buttonColors(containerColor = StatusOrange)
                            else ButtonDefaults.buttonColors()
                        ) {
                            Text(op.name)
                        }
                    }
                }
            }
        }

        // 2. Universal ESC/P-2 Head Cleaning & Power Cleaning
        SectionCard(title = "Universal Head Cleaning & Power Cleaning (ESC/P-2)") {
            Text(
                text = "Works over USB OTG or Wi-Fi (LPR/RAW), even on newer firmware that locks EEPROM service mode.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Standard Cleaning",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(
                    onClick = { onRunEscp2Clean(0, "Clean All Nozzles") },
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f)
                ) { Text("All", maxLines = 1) }
                OutlinedButton(
                    onClick = { onRunEscp2Clean(1, "Clean Black") },
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f)
                ) { Text("Black", maxLines = 1) }
                OutlinedButton(
                    onClick = { onRunEscp2Clean(2, "Clean Color") },
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f)
                ) { Text("Color", maxLines = 1) }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = "Power Cleaning (Heavy Purge)",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = StatusOrange
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(
                    onClick = { onRequestPowerClean(0, "Power Clean All") },
                    enabled = !state.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = StatusOrange),
                    modifier = Modifier.weight(1f)
                ) { Text("Power All", maxLines = 1, fontSize = 12.sp) }
                Button(
                    onClick = { onRequestPowerClean(1, "Power Clean Black") },
                    enabled = !state.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = StatusOrange),
                    modifier = Modifier.weight(1f)
                ) { Text("Power K", maxLines = 1, fontSize = 12.sp) }
                Button(
                    onClick = { onRequestPowerClean(2, "Power Clean Color") },
                    enabled = !state.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = StatusOrange),
                    modifier = Modifier.weight(1f)
                ) { Text("Power CMY", maxLines = 1, fontSize = 12.sp) }
            }
        }

        // 3. Ink Flush / Initial Ink Charge
        val modelChargings = modelConfig?.chargings.orEmpty()
        SectionCard(title = "Ink Flush / Initial Ink Charge") {
            Text(
                text = "Purges air bubbles from ink tubes and performs a deep printhead charge. Uses heavy ink & waste pad capacity.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (modelChargings.isEmpty()) {
                Button(
                    onClick = { onRequestPowerClean(0, "Heavy Ink Flush (ESC/P-2 Power Clean)") },
                    enabled = !state.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = StatusRed),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Heavy Ink Flush (Power Clean)…")
                }
            } else {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (ch in modelChargings) {
                        Button(
                            onClick = { onRequestInkCharge(ch) },
                            enabled = !state.busy,
                            colors = ButtonDefaults.buttonColors(containerColor = StatusRed)
                        ) {
                            Text("${ch.name} / Ink Flush…")
                        }
                    }
                }
            }
        }

        // 4. Test Patterns & Paper Control
        SectionCard(title = "Test Patterns & Paper Control") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { onNozzleCheck(false) },
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f)
                ) { Text("Nozzle Check", maxLines = 1) }
                OutlinedButton(
                    onClick = { onNozzleCheck(true) },
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f)
                ) { Text("Nozzle (Alt)", maxLines = 1) }
            }
            OutlinedButton(
                onClick = onColorTestPattern,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Print CMYK Color & Droplet Test Pattern") }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onPaperFeed,
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f)
                ) { Text("Eject Page", maxLines = 1) }
                OutlinedButton(
                    onClick = onResetJobState,
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f)
                ) { Text("Reset Job", maxLines = 1) }
            }
        }

        // 5. Waste Ink Pad Counters
        SectionCard(title = "Waste Ink Pad Resets") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onResetWaste,
                    enabled = !state.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = StatusRed),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Reset Waste…", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onTempReset,
                    enabled = !state.busy,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Temp Reset…", maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun ErrorsAndStatsTab(
    state: DoctorUiState,
    catalogResults: List<FatalCatalogEntry>,
    onSearchQueryChange: (String) -> Unit,
    onKindFilterChange: (String?) -> Unit
) {
    val report = state.report
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SectionCard(title = "Printer Fatal Error Log (#1 = Most Recent)") {
            when {
                report == null -> Text(
                    "Read the printer to inspect its EEPROM fatal error log.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                !report.fatalSupported -> Text(
                    "Fatal error log registers are not defined for ${report.model}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                report.fatalEntries.isEmpty() -> Text(
                    "Could not read fatal error log from EEPROM. Try connecting via USB OTG.",
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusOrange
                )
                else -> {
                    for (entry in report.fatalEntries) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${entry.slotName} [${entry.kind.uppercase()}]",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = if (!entry.isEmpty) FontWeight.SemiBold else FontWeight.Normal,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = entry.hexCode,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = if (!entry.isEmpty) StatusRed else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = entry.meaning,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (!entry.isEmpty) StatusRed else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                    }
                }
            }
        }

        SectionCard(title = "Epson Error Code Lookup (Offline — ${catalogResults.size} matches)") {
            OutlinedTextField(
                value = state.errorSearchQuery,
                onValueChange = onSearchQueryChange,
                placeholder = { Text("Search hex (0x01, 0x0A3C, 0xF1) or keyword (CR PID, jam, Wi-Fi)…") },
                singleLine = true,
                keyboardOptions = TechnicalInputOptions,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf<Pair<String?, String>>(
                    null to "All",
                    "PRINTER" to "Printer",
                    "SCANNER" to "Scanner",
                    "GENERAL" to "General",
                    "BATTERY" to "Battery"
                ).forEach { (kind, label) ->
                    FilterChip(
                        selected = state.errorKindFilter == kind,
                        onClick = { onKindFilterChange(kind) },
                        label = { Text(label) }
                    )
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val shown = catalogResults.take(50)
                if (shown.isEmpty()) {
                    Text(
                        "No matching Epson error codes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    for (item in shown) {
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = item.code,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = item.kind,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = item.description,
                                style = MaterialTheme.typography.bodySmall,
                                fontSize = 11.sp
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.surface)
                    }
                    if (catalogResults.size > 50) {
                        Text(
                            text = "Showing first 50 of ${catalogResults.size} matches — type a code or keyword to narrow.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        SectionCard(title = "Printer Counters & Stats") {
            val counters = report?.counters
            val paperCounts = report?.status?.paperCounts
            if (counters.isNullOrEmpty() && paperCounts.isNullOrEmpty()) {
                Text(
                    text = if (report == null) "Read the printer to load counters." else "No EEPROM counters available.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                for ((name, value) in counters ?: emptyMap()) {
                    KeyValueRow(name, value)
                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                }
                for ((name, value) in paperCounts ?: emptyMap()) {
                    KeyValueRow("Paper count ($name)", value.toString())
                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun DebugTab(
    state: DoctorUiState,
    onDryRunChange: (Boolean) -> Unit,
    onVerboseTraceChange: (Boolean) -> Unit,
    onPinnedUsbInterfaceChange: (Int?) -> Unit,
    onPrintPrefChange: (PrintTransportPreference) -> Unit,
    onEepromStartChange: (String) -> Unit,
    onEepromEndChange: (String) -> Unit,
    onDumpEeprom: () -> Unit,
    onShareEepromDump: () -> Unit,
    onWriteAddrChange: (String) -> Unit,
    onWriteValChange: (String) -> Unit,
    onRequestWrite: () -> Unit,
    onTestReadKeyHexChange: (String) -> Unit,
    onTestReadKey: () -> Unit,
    onRawCmdChange: (String) -> Unit,
    onRawPayloadChange: (String) -> Unit,
    onSendRaw: () -> Unit,
    onClearLog: () -> Unit,
    onShareLog: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SectionCard(title = "Debug & Transport Options") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Dry-run mode", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(
                        "Simulate writes, cleaning, and resets without touching printer",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = state.dryRun, onCheckedChange = onDryRunChange)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Verbose D4 / SNMP / LPR trace", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(
                        "Log raw USB D4 handshakes, SNMP packets, and print jobs",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = state.verboseTrace, onCheckedChange = onVerboseTraceChange)
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
            Text(
                text = "USB Interface Override (D4 troubleshooting)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf<Int?>(null, 0, 1, 2, 3).forEach { iface ->
                    FilterChip(
                        selected = state.pinnedUsbInterface == iface,
                        onClick = { onPinnedUsbInterfaceChange(iface) },
                        label = { Text(if (iface == null) "Auto" else "#$iface") }
                    )
                }
            }
            Text(
                text = "Wi-Fi Print Stream Protocol (Cleaning / Nozzle Check)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    PrintTransportPreference.AUTO to "Auto (LPR→9100)",
                    PrintTransportPreference.LPR_515 to "LPR:515",
                    PrintTransportPreference.RAW_9100 to "RAW:9100"
                ).forEach { (pref, lbl) ->
                    FilterChip(
                        selected = state.printTransportPref == pref,
                        onClick = { onPrintPrefChange(pref) },
                        label = { Text(lbl, fontSize = 12.sp) }
                    )
                }
            }
        }

        SectionCard(
            title = "EEPROM Hex Inspector",
            trailing = {
                if (state.eepromDump.isNotEmpty()) {
                    IconButton(onClick = onShareEepromDump) {
                        Icon(Icons.Default.Share, contentDescription = "Share EEPROM backup", modifier = Modifier.size(18.dp))
                    }
                }
            }
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = state.eepromStartHex,
                    onValueChange = onEepromStartChange,
                    label = { Text("Start") },
                    singleLine = true,
                    keyboardOptions = TechnicalInputOptions,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = state.eepromEndHex,
                    onValueChange = onEepromEndChange,
                    label = { Text("End") },
                    singleLine = true,
                    keyboardOptions = TechnicalInputOptions,
                    modifier = Modifier.weight(1f)
                )
                Button(onClick = onDumpEeprom, enabled = !state.busy) {
                    Text("Read")
                }
            }
            if (state.eepromDump.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .horizontalScroll(rememberScrollState())
                        .padding(8.dp)
                ) {
                    for (row in state.eepromDump) {
                        val hexPart = row.values.joinToString(" ") { v ->
                            v?.let { "%02X".format(it) } ?: "--"
                        }
                        val asciiPart = row.values.joinToString("") { v ->
                            if (v != null && v in 32..126) v.toChar().toString() else "."
                        }
                        Text(
                            text = "%04X: %-23s | %s".format(row.startAddr, hexPart, asciiPart),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    }
                }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = state.eepromWriteAddrHex,
                    onValueChange = onWriteAddrChange,
                    label = { Text("Write Addr") },
                    singleLine = true,
                    keyboardOptions = TechnicalInputOptions,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = state.eepromWriteValHex,
                    onValueChange = onWriteValChange,
                    label = { Text("Byte Val") },
                    singleLine = true,
                    keyboardOptions = TechnicalInputOptions,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = onRequestWrite,
                    enabled = !state.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = StatusOrange)
                ) {
                    Text("Write")
                }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = state.testReadKeyHex,
                    onValueChange = onTestReadKeyHexChange,
                    label = { Text("Test Read Key (2 hex bytes)") },
                    singleLine = true,
                    keyboardOptions = TechnicalInputOptions,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = onTestReadKey, enabled = !state.busy) {
                    Text("Test Key")
                }
            }
        }

        SectionCard(title = "Raw EPSON-CTRL Command") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("st" to "01", "vi" to "00", "di" to "01", "ia" to "00", "ot" to "01 01").forEach { (cmd, pl) ->
                    FilterChip(
                        selected = state.rawCmdName == cmd && state.rawCmdPayloadHex == pl,
                        onClick = {
                            onRawCmdChange(cmd)
                            onRawPayloadChange(pl)
                        },
                        label = { Text(cmd) }
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = state.rawCmdName,
                    onValueChange = onRawCmdChange,
                    label = { Text("Cmd") },
                    singleLine = true,
                    keyboardOptions = TechnicalInputOptions,
                    modifier = Modifier.width(80.dp)
                )
                OutlinedTextField(
                    value = state.rawCmdPayloadHex,
                    onValueChange = onRawPayloadChange,
                    label = { Text("Payload hex") },
                    singleLine = true,
                    keyboardOptions = TechnicalInputOptions,
                    modifier = Modifier.weight(1f)
                )
                Button(onClick = onSendRaw, enabled = !state.busy) {
                    Icon(Icons.Default.PlayArrow, contentDescription = "Send")
                }
            }
            state.rawCmdOutput?.let { out ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Reply HEX:",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = out.responseHex,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp
                    )
                    if (out.responseAscii.isNotBlank()) {
                        Text(
                            text = "ASCII:",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = out.responseAscii,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        SectionCard(
            title = "Activity & Protocol Log",
            trailing = {
                Row {
                    IconButton(onClick = onShareLog, enabled = state.activityLog.isNotEmpty()) {
                        Icon(Icons.Default.Share, contentDescription = "Share log", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onClearLog, enabled = state.activityLog.isNotEmpty()) {
                        Icon(Icons.Default.Delete, contentDescription = "Clear log", modifier = Modifier.size(18.dp))
                    }
                }
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 280.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp)
            ) {
                if (state.activityLog.isEmpty()) {
                    Text(
                        "No log entries.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    for (line in state.activityLog) {
                        Text(
                            text = line,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                trailing?.invoke()
            }
            content()
        }
    }
}

@Composable
private fun KeyValueRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
    bold: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.42f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = valueColor,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.weight(0.58f)
        )
    }
}

@Composable
private fun LevelBarRow(
    label: String,
    percent: Double,
    barColor: Color,
    note: String
) {
    val fraction = (percent / 100.0).coerceIn(0.0, 1.0).toFloat()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            Text(
                text = "%.1f%%%s".format(percent, if (note.isNotEmpty()) "  $note" else ""),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (note.isNotEmpty()) FontWeight.Bold else FontWeight.Normal,
                color = if (note.isNotEmpty()) barColor else MaterialTheme.colorScheme.onSurface
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(barColor)
            )
        }
    }
}

@Composable
private fun ModelPickerDialog(
    allModels: List<PrinterModelConfig>,
    selectedModel: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(query, allModels) {
        val q = query.trim().uppercase()
        if (q.isEmpty()) allModels
        else allModels.filter { m ->
            m.name.uppercase().contains(q) ||
                m.aliases.any { it.uppercase().contains(q) } ||
                (m.aliasOf?.uppercase()?.contains(q) == true)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Select Epson Model (${allModels.size})") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search e.g. L3250, L3110, XP-205…") },
                    singleLine = true,
                    keyboardOptions = TechnicalInputOptions,
                    modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(modifier = Modifier.height(320.dp)) {
                    items(filtered, key = { it.name }) { cfg ->
                        val isSelected = cfg.name == selectedModel
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(
                                    if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                    else Color.Transparent
                                )
                                .clickable { onSelect(cfg.name) }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = cfg.name,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                )
                                val subtitle = when {
                                    cfg.aliasOf != null -> "Alias of ${cfg.aliasOf}"
                                    cfg.aliases.isNotEmpty() -> "Also: ${cfg.aliases.joinToString(", ")}"
                                    else -> null
                                }
                                if (subtitle != null) {
                                    Text(
                                        text = subtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (cfg.cleanings.isNotEmpty()) {
                                Text(
                                    text = "${cfg.cleanings.size} cln",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

private fun inkColorFor(name: String): Color = when (name.lowercase()) {
    "black", "matte black", "photo black" -> Color(0xFF444444)
    "cyan", "light cyan" -> EpsonCyan
    "magenta", "light magenta" -> EpsonMagenta
    "yellow", "dark yellow" -> EpsonYellow
    "orange" -> StatusOrange
    "red" -> StatusRed
    "blue" -> EpsonBlue
    "green" -> StatusGreen
    else -> EpsonBlue
}
