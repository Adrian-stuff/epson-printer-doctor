# Epson Printer Doctor

A native **macOS/desktop** and **Android** tool for diagnosing, maintaining, and debugging
Epson EcoTank and L-series printers. It reads live status, current errors, decoded fatal
error logs, ink levels, waste ink pad levels, printhead ID, and counters; runs multi-level
head cleaning, power cleaning, ink flush/initial charge, and nozzle/color test patterns;
provides an offline 458-code Epson error lookup and EEPROM hex debugger; and can reset
waste ink counters. Works over **Wi-Fi** or **USB** (including **Android USB OTG**, no root
required), with no Windows or Wine needed.

Built on [epson_print_conf](https://github.com/Ircama/epson_print_conf) with EEPROM,
cleaning, ink-charge, and fatal error tables for **294 model entries** (100 primary models +
regional aliases) from [ez-reset](https://github.com/CiRIP/ez-reset)'s device list, including:

L1110 · L1210 · L1250 · L3110 · L3150 · L3160 · L3210 · L3250 · L3251 · L3260 ·
L4150 · L4160 · L5190 · L5290 · L6170 · L6190 … (`./epson-debug models` lists them all)

## Install (macOS / desktop)

Needs macOS 11+ and Python 3.9+ ([python.org](https://www.python.org/downloads/macos/)
installer, which includes Tk).

```bash
git clone https://github.com/Adrian-stuff/epson-printer-doctor.git
cd epson-printer-doctor
./setup.sh
brew install libusb   # only needed for USB connections
```

## The desktop app

Double-click **Epson Printer Doctor.app** (keep it inside the repo folder). Click
**Detect**, then **Read Printer**.

- **Status, errors & Live 3s Monitor**: live status, current error & warnings, firmware,
  serial number, printhead ID, power-off timer, cartridges, ink & waste pad bars (orange
  at 85%, red when full), plus a **Dry run** mode toggle
- **Image & print test (Quality + Borderless)**:
  - Print built-in diagnostic charts (**CMYK Gradients & Swatches**, **Borderless & Margin
    Calibration Frame**, **Banding & Alignment Grid**) or any custom photo/image
  - 4 ESC/P-2 quality levels: **Draft** (`360×120`), **Normal** (`360×180`), **High**
    (`360×360`), and **Best Photo** (`720×360` with VSD variable droplets)
  - **Borderless printing** (`US 00 02` + `FP 0xFFB0` + negative/bleed `ESC ( c` / `ESC ( S`)
    with selectable overspray expansion (**Min 1.5 mm**, **Standard 3.0 mm**, **Max 5.0 mm**)
    and image scaling (**Fit**, **Fill / Crop**, **Stretch**)
  - Paper sizes (`A4`, `Letter`, `4×6 Photo`, `5×7 Photo`, `A5`, `Legal`), media types
    (`Plain`, `Matte`, `Glossy`), print direction (`Auto`, `Bi-di`, `Uni-di`), **Monochrome**
    mode, **Quiet / Silent** mode, and optional `.prn` ESC/P-2 stream export
- **Cleaning & tests**:
  - Model-specific service cleaning levels (**Gentle**, **Normal**, **Medium**, **Strong** / **BLK**, **YMC**, **ALL**)
  - Universal ESC/P-2 **Head Cleaning** (All / Black / Color) and **Power Cleaning** (All / Black / Color)
  - **Ink Flush / Initial Ink Charge** (with safety confirmation)
  - **Nozzle Check** (standard & alt), **CMYK Color & Droplet Test Pattern**, **Eject Page**, **Reset Job**
- **Fatal error log & offline Error Lookup**: automatically decodes fatal codes using
  per-model Epson service tables (458+ Printer, Scanner, General, and Battery codes) plus
  an offline search tab
- **Counters & info**: EEPROM counters, paper counts, IEEE 1284 Device ID, and Wi-Fi SNMP MIB info
- **Debug & log**: USB interface override, Wi-Fi print protocol selector (`auto` / `lpr` / `raw9100`),
  EEPROM hex range dump & backup export, verified single-byte EEPROM write, 2-byte read-key
  tester, raw EPSON-CTRL command runner (`st`, `vi`, `di`, `ia`, `ot`), and activity log
- **Reset Waste Counters…**, **Temporary Reset…**, **Save Report…**, and **Advanced Tool**

## Command line

```bash
./epson-debug find                         # look for printers on USB and the network
./epson-debug models L32                   # list supported models
./epson-debug status                       # full read-only report (auto-detects the printer)
./epson-debug errors                       # current error + decoded fatal error log
./epson-debug lookup "CR PID"              # offline search across 458+ Epson fatal error codes
./epson-debug waste                        # waste ink pad levels
./epson-debug clean --list                 # list exact cleaning levels for your model
./epson-debug clean gentle|normal|medium|strong|all|black|color
./epson-debug power-clean all|black|color  # heavy power cleaning (asks for YES first)
./epson-debug ink-flush                    # initial ink charge / deep ink flush (asks for YES)
./epson-debug nozzle-check [--alt]         # print nozzle check pattern (Wi-Fi or USB)
./epson-debug color-test                   # print CMYK color & droplet test pattern
./epson-debug print-test borderless --quality high --paper 4x6 --media glossy --borderless
./epson-debug print-image photo.jpg --quality best --paper a4 --borderless --bleed standard
./epson-debug eject                        # feed / eject current page
./epson-debug reset-waste                  # reset waste counters (asks for YES first)
./epson-debug temp-reset                   # Epson's temporary reset, for locked firmware
./epson-debug eeprom-dump 0x0000 0x003F    # hex dump an EEPROM address range
./epson-debug eeprom-write 0x0030 0x00     # verified single-byte EEPROM write (asks for YES)
./epson-debug test-key 4A 36               # test a 2-byte read key against EEPROM 0x0000
./epson-debug ctrl st 01                   # send raw EPSON-CTRL command (st, vi, di, ia, ot)
./epson-debug gui                          # the desktop app window
./epson-debug advanced                     # full upstream epson_print_conf window
./epson-debug raw ARGS...                  # any epson_print_conf.py option
```

Options: `-m MODEL`, `-a IP_ADDRESS`, `--usb`, `--interface N`, `--print-proto auto|lpr|raw`, `-d` (debug), `--dry-run`.

## Android port

A native Android (Kotlin + Jetpack Compose) port lives in [`android/`](android/README.md) with
full feature parity so you can diagnose, clean, flush, and debug Epson printers directly from
an Android phone or tablet over **USB OTG** (IEEE 1284.4 / D4, no root required) or **Wi-Fi**
(SNMP v1 + Wi-Fi Direct socket binding + mDNS/subnet discovery + LPR/RAW printing).

```bash
# Regenerate shared desktop + Android model, cleaning, and fatal error tables
python3 export_android_data.py

# Run Android unit tests and build the debug APK
cd android && ./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

See [android/README.md](android/README.md) for full USB OTG and Wi-Fi usage notes.

## Error codes

- **Current error** is read live and decoded: paper jam, cover open, ink out, waste ink
  pad overflow (counter overflow), and so on.
- **Fatal error log**: the printer stores its last 5 printer, scanner and general fatal
  error codes in EEPROM (#1 is the most recent). Both desktop and Android decode these
  automatically from `data/fatal_codes_db.json` (458+ codes extracted from `data/devices.xml`),
  and you can add custom overrides in `data/fatal_codes.json` keyed as `"0x0002": "..."`.

## USB troubleshooting

- **Quit Epson Printer Utility, EPSON Scan and Epson ScanSmart** before using USB on macOS.
  They hold the printer's USB connection, and the tool warns you if one is running.
- Plug the printer straight into the Mac (or via a USB-B to USB-C / OTG cable on Android)
  if a hub keeps dropping it.
- If a USB read fails with "did not answer D4" after a crash or an interrupted read, turn
  the printer off and on to reset its D4 session.
- On macOS, libusb returns zero-length packets instead of waiting for data, which made
  every D4 handshake look like "no answer". `macos_usb_fix.py` patches this, and every
  entry point applies it automatically.

## Notes and warnings

- Newer firmware (for example the L3250 and some L3260 releases) blocks EEPROM access
  over Wi-Fi. Use a USB cable (or USB OTG on Android), **ESC/P-2 Head/Power Cleaning**,
  or **Temporary Reset**.
- **Only reset waste counters after replacing the waste ink pad or fitting an external
  waste tank.** Otherwise ink can overflow inside the printer.
- Writing the EEPROM is at your own risk. Every write is read back to verify it.
- To regenerate model definitions and shared desktop/Android JSON tables after updating
  `data/devices.xml`, run `.venv/bin/python build_models.py` and `python3 export_android_data.py`.

## License

AGPL-3.0. Bundled upstream files are EUPL-1.2 (see [NOTICE.md](NOTICE.md)). This
project is not affiliated with Epson.
