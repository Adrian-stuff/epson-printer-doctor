# Epson Printer Doctor — Android Port

Native Kotlin + Jetpack Compose Android port of **Epson Printer Doctor** for diagnosing and debugging Epson EcoTank and L-series printers directly from an Android phone or tablet over **USB OTG** or **Wi-Fi** — no root, Windows, or PC required.

## Capabilities

- **USB OTG (IEEE 1284.4 / D4 + EPSON-CTRL)**
  - Uses Android's standard `UsbManager` host API (no root required).
  - Automatically matches Seiko Epson Corp. devices (`VID 0x04B8`) when plugged in via a USB-C/Micro-USB OTG cable or adapter.
  - Walks candidate USB interfaces (vendor-specific `0xFF` first, then printer class `0x07`) and negotiates D4 revision (`0x20` / `0x10`) with zero-length-packet (ZLP) resilience.
- **Wi-Fi / LAN (SNMP v1 + Discovery)**
  - Zero-dependency UDP SNMP v1 client (`community = public`, port 161) carrying EPSON-CTRL frames.
  - Auto-discovery via Android NSD (mDNS/Bonjour) + parallel `/24` subnet scan (ports `9100`, `515`, `631`) with SNMP model identification.
- **Full Model Database**
  - Bundles all **294 model entries** (100 primary models + regional aliases, including L1110, L1210, L3110, L3150, L3210, L3250, L3251, L3260, L4150, L5190, L5290, ET-series, XP-series) generated directly from `epson_print_conf.py`, `extra_models.py`, and `data/fatal_codes.json`.
- **Diagnostics, Maintenance & Debugging UI**
  - **Status**: Live 3s status monitor toggle, live printer status, current error & warnings, firmware version, serial number, printhead ID, power-off timer, cartridges, paper jam / tray / maintenance box details, CMYK ink bars, waste ink pad bars (orange ≥85%, red ≥100%), Device Identity & Wi-Fi SNMP MIB info, and Share/Export Report.
  - **Print (Image & Borderless Test)**: Live page preview, built-in diagnostic charts (**CMYK Gradients**, **Borderless Calibration Frame**, **Banding & Alignment Grid**) or **Pick Photo / Image** from the phone, 4 quality levels (**Draft** `360×120` → **Best Photo** `720×360` VSD), **Borderless** printing (`US 00 02` + `FP 0xFFB0` + bleed expansion `1.5/3.0/5.0 mm`), image scaling (`Fit`/`Fill`/`Stretch`), 6 paper sizes (`A4`, `Letter`, `4×6`, `5×7`, `A5`, `Legal`), media types (`Plain`/`Matte`/`Glossy`), print direction (`Auto`/`Bi-di`/`Uni-di`), Monochrome mode, and Quiet mode.
  - **Clean**:
    - Per-model service-mode cleaning levels (**Gentle**, **Normal**, **Medium**, **Strong** / **BLK**, **YMC**, **ALL**) for 289 models
    - Universal ESC/P-2 **Head Cleaning** (All / Black / Color) & **Power Cleaning** (All / Black / Color) over USB OTG or Wi-Fi (LPR:515 → RAW:9100)
    - **Ink Flush / Initial Ink Charge** (with safety confirmation)
    - **Nozzle Check** (standard & alt), **CMYK Color & Droplet Test Pattern**, **Eject Page**, **Reset Job**, plus **Reset Waste Counters…** & **Temp Reset…**
  - **Errors**: EEPROM fatal error log (#1 most recent → oldest, automatically decoded via 16 per-model Epson service tables), offline **458-code Epson Error Code Lookup** (Printer / Scanner / General / Battery), and printer counters.
  - **Debug**: Dry-run mode, verbose D4/SNMP/LPR trace, USB interface override (`Auto/#0–#3`), Wi-Fi print protocol override (`Auto`/`LPR:515`/`RAW:9100`), raw EEPROM hex dump + backup export + verified single-byte write, 2-byte read-key tester, raw EPSON-CTRL command sender (`st`, `vi`, `di`, `ia`, `ot`), and shareable activity log.

## Build & Install

Requires Android SDK (API 35) and JDK 17+.

```bash
# 1. (Optional) Re-export model definitions if extra_models.py or data/fatal_codes.json changed
cd ..
python3 export_android_data.py

# 2. Run unit tests and build the debug APK
cd android
./gradlew testDebugUnitTest assembleDebug
```

The debug APK is written to:
```
android/app/build/outputs/apk/debug/app-debug.apk
```

### Install on an Android device via ADB

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

Or copy `app-debug.apk` to your phone and install it directly.

## USB OTG Troubleshooting

- Connect the printer using a **USB-B to USB-C** cable or a **USB OTG adapter** plugged into the phone/tablet.
- Make sure **OTG connection** is enabled in Android settings (some Oppo/Realme/OnePlus/Vivo phones auto-disable OTG after 10 minutes of inactivity).
- Approve the Android USB permission prompt when tapping **Detect** or plugging in the cable.
- If a USB read fails with a D4 handshake error after an interrupted session, power-cycle the printer to reset its D4 state.
- On newer firmware (e.g., L3250 / some L3260 releases) that blocks EEPROM access over Wi-Fi, connect over **USB OTG** or use **Temp Reset**.
