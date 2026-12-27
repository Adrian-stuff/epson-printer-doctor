"""epson-debug: desktop/macOS front end for epson_print_conf with extra L-series models.

Adds the models from extra_models.py (L1110, L1210, L3110, L3210, L3250,
L3251, L3260, L5290 and the rest of the L-series) to the upstream library,
auto-detects the printer on Wi-Fi or USB, and wraps diagnostics & maintenance:

    epson-debug find                         look for printers (network + USB)
    epson-debug models [FILTER]              list supported models
    epson-debug status   [opts]              full read-only report (ink, waste, counters, serial)
    epson-debug errors   [opts]              current error/warnings + decoded fatal error log
    epson-debug lookup   QUERY [--kind K]    offline search across 458+ Epson fatal error codes
    epson-debug waste    [opts]              waste ink pad levels only
    epson-debug clean    [LEVEL] [opts]      head cleaning (gentle|normal|medium|strong|all|black|color|--list)
    epson-debug power-clean [GROUP] [opts]   power cleaning (all|black|color; asks YES first)
    epson-debug ink-flush [opts]             initial ink charge / deep ink flush (asks YES first)
    epson-debug nozzle-check [--alt] [opts]  print nozzle check pattern (Wi-Fi or USB)
    epson-debug color-test [opts]            print CMYK color & VSD droplet test pattern
    epson-debug print-test [CHART] [p-opts]  print diagnostic chart (cmyk|borderless|banding)
    epson-debug print-image PATH [p-opts]    print custom image with quality/borderless options
    epson-debug eject    [opts]              feed / eject current sheet
    epson-debug reset-waste [opts]           reset waste ink counters (asks YES first, writes EEPROM)
    epson-debug temp-reset  [opts]           temporary waste reset (no EEPROM key needed)
    epson-debug eeprom-dump START END [opts] hex dump EEPROM range (e.g. 0x0000 0x003F)
    epson-debug eeprom-write ADDR VAL [opts] verified single-byte EEPROM write (asks YES first)
    epson-debug test-key R1 R2 [opts]        test 2-byte hex read key against EEPROM 0x0000
    epson-debug ctrl     CMD [HEX...] [opts] send raw 2-char EPSON-CTRL command (st, vi, di, ia, ot)
    epson-debug gui                          open Epson Printer Doctor (full desktop app)
    epson-debug advanced                     open the full upstream epson_print_conf window
    epson-debug raw ARGS...                  pass ARGS straight to epson_print_conf.py

opts: -m MODEL  -a IP_ADDRESS  --usb  --interface N  --print-proto auto|lpr|raw  -d (debug)  --dry-run
Without -m / -a / --usb the printer is detected automatically.
"""
import os
import pickle
import re
import subprocess
import sys
from pathlib import Path

import printer_maintenance as pm

HERE = Path(__file__).resolve().parent
PY = sys.executable
PICKLE = HERE / "data" / "extra_models.pickle"


def build_pickle():
    """Write the extra models that upstream lacks to a pickle for -P."""
    from epson_print_conf import EpsonPrinter
    from extra_models import EXTRA_PRINTER_CONFIG

    builtin = EpsonPrinter().PRINTER_CONFIG
    known = set(builtin)
    for conf in builtin.values():
        known.update(conf.get("alias", []))
    extra = {}
    for name, conf in EXTRA_PRINTER_CONFIG.items():
        if name in known:
            # upstream's own definition wins; only add the fatal error log
            # addresses when upstream doesn't define them
            if name in builtin:
                add = {k: conf[k] for k in ("last_printer_fatal_errors", "fatal_log")
                       if conf.get(k) and not builtin[name].get(k)}
                if add:
                    extra[name] = add
            continue
        conf = dict(conf)
        if "alias" in conf:
            conf["alias"] = [a for a in conf["alias"] if a not in known]
            if not conf["alias"]:
                del conf["alias"]
        extra[name] = conf
    PICKLE.parent.mkdir(exist_ok=True)
    with PICKLE.open("wb") as f:
        pickle.dump(extra, f)


def ensure_pickle():
    srcs = [HERE / "extra_models.py", Path(__file__).resolve()]
    if not PICKLE.exists() or any(PICKLE.stat().st_mtime < s.stat().st_mtime
                                  for s in srcs):
        build_pickle()


def all_models():
    from epson_print_conf import EpsonPrinter
    with PICKLE.open("rb") as f:
        p = EpsonPrinter(conf_dict=pickle.load(f))
    names = {}
    for name, conf in p.PRINTER_CONFIG.items():
        names[name] = conf.get("alias", [])
    return names


def canonical_model(raw):
    """Map a reported name like 'EPSON L3150 Series' to a supported model."""
    if not raw:
        return None
    models = all_models()
    lookup = {}
    for name, aliases in models.items():
        lookup[name.upper()] = name
        for a in aliases:
            lookup[a.upper()] = a
    for token in re.findall(r"[A-Z]{1,3}-?\d{3,5}[A-Z]?", raw.upper()):
        if token in lookup:
            return lookup[token]
    return None


# ---------------------------------------------------------------- detection

EPSON_VID = 0x04B8


def usb_epson_devices():
    """Product names of Epson USB devices, e.g. ['L3210 Series'].

    Uses ioreg (present on every macOS; system_profiler's SPUSBDataType
    returns nothing on recent versions), falling back to libusb.
    """
    found = []
    try:
        out = subprocess.run(["ioreg", "-p", "IOUSB", "-l", "-w0"],
                             capture_output=True, text=True, timeout=15).stdout
        for node in re.split(r"\+-o ", out):
            vid = re.search(r'"idVendor" = (\d+)', node)
            if vid and int(vid.group(1)) == EPSON_VID:
                name = re.search(r'"USB Product Name" = "([^"]*)"', node)
                found.append(name.group(1) if name else "EPSON device")
    except (OSError, subprocess.SubprocessError):
        pass
    if not found:
        try:
            import usb.core
            for d in usb.core.find(find_all=True, idVendor=EPSON_VID) or []:
                try:
                    found.append(d.product or "EPSON device")
                except Exception:
                    found.append("EPSON device")
        except Exception:
            pass
    return found


USB_BLOCKERS = ("Epson Printer Utility", "EPSON Scan", "Epson ScanSmart")


def usb_blockers():
    """Names of running Epson apps that hold the printer's USB interface."""
    try:
        out = subprocess.run(["ps", "-axo", "comm"], capture_output=True,
                             text=True, timeout=5).stdout
    except (OSError, subprocess.SubprocessError):
        return []
    return sorted({b for b in USB_BLOCKERS for line in out.splitlines()
                   if b.lower() in line.lower()})


USB_BLOCKER_HINT = ("{} is running and holds the printer's USB connection; "
                    "quit it, or USB reads will fail.")


def usb_model():
    """Supported model name of the first Epson printer on USB, if any."""
    for name in usb_epson_devices():
        m = canonical_model(name)
        if m:
            return m
    return None


def cups_printers():
    """(name, uri) for every Epson queue CUPS knows about."""
    try:
        out = subprocess.run(["lpstat", "-v"], capture_output=True, text=True).stdout
    except OSError:
        return []
    res = []
    for line in out.splitlines():
        m = re.match(r"device for (\S+): (\S+)", line)
        if m and "EPSON" in (m.group(1) + m.group(2)).upper():
            res.append((m.group(1), m.group(2)))
    return res


def resolve_bonjour(uri):
    """dnssd://EPSON%20L3150%20Series._pdl-datastream._tcp.local./ -> IP."""
    from urllib.parse import unquote
    m = re.match(r"dnssd://([^/]+?)\._", uri)
    if not m:
        return None
    host = unquote(m.group(1)).replace(" ", "-") + ".local"
    try:
        import socket
        return socket.gethostbyname(host)
    except OSError:
        return None


def snmp_name(ip):
    from find_printers import PrinterScanner
    try:
        return PrinterScanner().get_printer_name(ip)
    except Exception:
        return None


def scan_network():
    from find_printers import PrinterScanner
    print("Scanning the local network for printers (SNMP)...", flush=True)
    return PrinterScanner().get_all_printers()


def autodetect(model, ip, usb):
    """Fill in whatever of model / ip / usb the user didn't give."""
    if not ip and not usb:
        devs = usb_epson_devices()
        if devs:
            usb = True
            print(f"Using the Epson printer connected by USB ({devs[0]}).")
        else:
            for name, uri in cups_printers():
                cand = None
                if uri.startswith("dnssd://"):
                    cand = resolve_bonjour(uri)
                else:
                    m = re.match(r"\w+://([\d.]+)", uri)
                    cand = m.group(1) if m else None
                if cand and snmp_name(cand):
                    ip = cand
                    model = model or canonical_model(name.replace("_", " "))
                    print(f"Using {name} at {ip} (from macOS printer list).")
                    break
            if not ip:
                found = scan_network()
                epsons = [p for p in found if "EPSON" in (p.get("name") or "").upper()]
                if epsons:
                    ip = epsons[0]["ip"]
                    model = model or canonical_model(epsons[0]["name"])
                    print(f"Found {epsons[0]['name']} at {ip}.")
    if usb and not model:
        model = usb_model()
    if usb:
        for b in usb_blockers():
            print("Warning: " + USB_BLOCKER_HINT.format(b))
    if ip and not model:
        model = canonical_model(snmp_name(ip) or "")
    if not ip and not usb:
        sys.exit("No Epson printer found. Turn it on, connect it by USB or Wi-Fi,"
                 " or pass -a IP_ADDRESS / --usb.")
    if not model:
        sys.exit("Could not tell the printer model. Pass it with -m, e.g. -m L3210"
                 " (see: epson-debug models).")
    return model, ip, usb


# ---------------------------------------------------------------- commands

def upstream(args):
    cmd = [PY, str(HERE / "run_upstream.py"), "epson_print_conf.py", "-P", str(PICKLE)] + args
    return subprocess.call(cmd, cwd=HERE)


def parse_opts(argv):
    model = ip = None
    usb = False
    interface = None
    print_proto = "auto"
    rest = []
    it = iter(argv)
    for a in it:
        if a in ("-m", "--model"):
            model = next(it, None)
        elif a in ("-a", "--address"):
            ip = next(it, None)
        elif a == "--usb":
            usb = True
        elif a == "--interface":
            val = next(it, None)
            interface = int(val) if val is not None else None
        elif a == "--print-proto":
            print_proto = next(it, "auto")
        else:
            rest.append(a)
    if model:
        model = canonical_model(model) or model.upper()
    return model, ip, usb, interface, print_proto, rest


def target_args(model, ip, usb, interface=None):
    args = ["-m", model]
    args += ["--usb"] if usb else ["-a", ip]
    if usb and interface is not None:
        args += ["--interface", str(interface)]
    return args


def confirm(prompt):
    try:
        return input(prompt + " Type YES to continue: ").strip() == "YES"
    except EOFError:
        return False


def _group_index_from_name(name: str):
    return {"all": 0, "black": 1, "k": 1, "color": 2, "cmy": 2}.get(name.lower())


def _parse_print_job_args(argv):
    """Parse print-test / print-image flags and transport options."""
    import escp2_raster as er

    settings = er.PrintJobSettings()
    ip = None
    usb = False
    print_proto = "auto"
    dry_run = False
    out_file = None
    pos = []
    it = iter(argv)
    for a in it:
        if a in ("-m", "--model"):
            next(it, None)  # accepted for CLI consistency
        elif a in ("-a", "--address"):
            ip = next(it, None)
        elif a == "--usb":
            usb = True
        elif a == "--interface":
            next(it, None)
        elif a == "--print-proto":
            print_proto = next(it, "auto")
        elif a == "--dry-run":
            dry_run = True
        elif a in ("-q", "--quality"):
            settings.quality = (next(it, "normal") or "normal").lower()
        elif a in ("-p", "--paper"):
            settings.paper = (next(it, "a4") or "a4").lower()
        elif a == "--media":
            settings.media = (next(it, "plain") or "plain").lower()
        elif a == "--borderless":
            settings.borderless = True
        elif a == "--bleed":
            settings.bleed = (next(it, "standard") or "standard").lower()
        elif a in ("--mono", "--monochrome"):
            settings.monochrome = True
        elif a == "--direction":
            settings.direction = (next(it, "auto") or "auto").lower()
        elif a == "--quiet":
            settings.quiet = True
        elif a == "--scale":
            settings.scale = (next(it, "fit") or "fit").lower()
        elif a == "--margin":
            settings.margin_mm = float(next(it, "6.0"))
        elif a in ("-o", "--output"):
            out_file = next(it, None)
        else:
            pos.append(a)
    if settings.borderless and "--scale" not in argv:
        settings.scale = "fill"
    settings.validate()
    return settings, ip, usb, print_proto, dry_run, out_file, pos


def main():
    os.chdir(HERE)
    sys.path.insert(0, str(HERE))
    argv = sys.argv[1:]
    if not argv or argv[0] in ("-h", "--help", "help"):
        print(__doc__)
        return 0
    cmd, argv = argv[0], argv[1:]

    # Offline command: works without pysnmp/pickle or a connected printer
    if cmd == "lookup":
        kind = None
        terms = []
        it = iter(argv)
        for a in it:
            if a in ("-k", "--kind"):
                kind = next(it, None)
            else:
                terms.append(a)
        query = " ".join(terms)
        hits = pm.search_fatal_catalog(query, kind_filter=kind)
        if not hits:
            print("No matching Epson fatal error codes.")
            return 1
        for k, code, desc in hits[:100]:
            print(f"[{k:<7}] {code:<8} {desc}")
        if len(hits) > 100:
            print(f"... ({len(hits) - 100} more; narrow your search query)")
        return 0

    if cmd in ("print-test", "print-image"):
        import escp2_raster as er
        try:
            settings, ip, usb, print_proto, dry_run, out_file, pos = _parse_print_job_args(argv)
        except ValueError as exc:
            print(f"Error: {exc}")
            return 2

        w_px, h_px = er.compute_target_size(settings)
        if cmd == "print-test":
            chart = pos[0].lower() if pos else "cmyk"
            if chart not in er.TEST_CHARTS:
                print(f"Unknown test chart '{chart}'. Choose: {', '.join(er.TEST_CHARTS)}")
                return 2
            job_label = er.TEST_CHARTS[chart]
            print(f"Generating '{chart}' chart ({w_px}x{h_px} px)...", flush=True)
            img = er.generate_test_chart(chart, w_px, h_px)
            escp2 = er.encode_image(img, settings, already_resampled=True)
        else:
            if not pos:
                print("Usage: epson-debug print-image IMAGE_PATH [--quality draft|normal|high|best] "
                      "[--paper a4|letter|4x6|5x7|a5|legal] [--media plain|matte|glossy] "
                      "[--borderless] [--bleed min|standard|max] [--mono] [--direction auto|bidi|unidi] "
                      "[--quiet] [--scale fit|fill|stretch] [-o dump.prn] [--dry-run]")
                return 2
            img_path = Path(pos[0])
            job_label = f"Image Test ({img_path.name})"
            try:
                img = er.load_image_file(img_path)
            except Exception as exc:
                print(f"Error loading image: {exc}")
                return 1
            print(f"Rasterizing {img_path.name} ({img.width}x{img.height} -> {w_px}x{h_px} px)...", flush=True)
            escp2 = er.encode_image(img, settings, already_resampled=False)

        summary = er.describe_settings(settings, len(escp2))
        if out_file:
            Path(out_file).write_bytes(escp2)
            print(f"Saved ESC/P-2 stream to {out_file} ({summary}).")
        if dry_run:
            print(f"Dry run: {job_label} encoded cleanly ({summary}).")
            return 0
        if not ip and not usb:
            ensure_pickle()
            _, ip, usb = autodetect(None, ip, usb)
        try:
            sent = pm.send_print_bytes(
                escp2, ip=ip, usb=usb, job_name=job_label, preference=print_proto
            )
            print(f"{job_label} sent ({sent}).\nSettings: {summary}")
            return 0
        except Exception as exc:
            print(f"{job_label} failed: {exc}")
            return 1

    ensure_pickle()

    if cmd == "find":
        usb = usb_epson_devices()
        print("USB:", ", ".join(usb) if usb else "no Epson printer on USB")
        for name, uri in cups_printers():
            print(f"macOS queue: {name}  {uri}")
        for p in scan_network():
            m = canonical_model(p.get("name") or "")
            tag = f"supported as {m}" if m else "model not in list"
            print(f"Network: {p['ip']}  {p.get('name')}  ({tag})")
        return 0

    if cmd == "models":
        flt = argv[0].upper() if argv else ""
        for name, aliases in sorted(all_models().items()):
            line = name + (f"  (also {', '.join(aliases)})" if aliases else "")
            if flt in line.upper():
                print(line)
        return 0

    if cmd == "gui":
        return subprocess.call([PY, str(HERE / "epson_gui.py")] + argv, cwd=HERE)
    if cmd == "advanced":
        return subprocess.call([PY, str(HERE / "run_upstream.py"), "ui.py", "-P", str(PICKLE)] + argv,
                               cwd=HERE)

    if cmd == "raw":
        return upstream(argv)

    model, ip, usb, interface, print_proto, rest = parse_opts(argv)
    dry_run = "--dry-run" in rest
    pos = [a for a in rest if not a.startswith("-")]

    if cmd == "clean" and "--list" in rest:
        if not model:
            model, ip, usb = autodetect(model, ip, usb)
        ops = pm.model_cleanings(model)
        print(f"Cleaning levels for {model}:")
        for op in ops:
            hx = " ".join(f"0x{b:02X}" for b in op.get("data", []))
            print(f"  - {op['name']} ({op['type']}, {hx})")
        print("Universal ESC/P-2 options: all, black, color")
        return 0

    model, ip, usb = autodetect(model, ip, usb)
    tgt = target_args(model, ip, usb, interface)
    where = "USB" if usb else ip
    print(f"Printer: {model} via {where}\n", flush=True)

    if cmd == "status":
        return upstream(tgt + ["-i"] + rest)

    if cmd == "errors":
        from printer_core import open_printer, read_errors, format_errors
        with open_printer(model, ip, usb, interface=interface) as p:
            print(format_errors(read_errors(p)))
        return 0

    if cmd == "waste":
        return upstream(tgt + ["-q", "waste_ink_levels"] + rest)

    if cmd == "clean":
        from printer_core import run_escp2_cleaning, run_model_maintenance_op
        level = pos[0].lower() if pos else "normal"
        grp = _group_index_from_name(level)
        if grp is not None:
            ok, msg = run_escp2_cleaning(
                ip=ip, usb=usb, group_index=grp, power_clean=False,
                label=f"Head Cleaning ({level})", dry_run=dry_run, print_pref=print_proto,
            )
            print(msg)
            return 0 if ok else 1
        ops = pm.model_cleanings(model)
        matched = next((op for op in ops if level in op["name"].lower()), None)
        if matched is None:
            if ops and level == "normal":
                matched = ops[0]
            else:
                ok, msg = run_escp2_cleaning(
                    ip=ip, usb=usb, group_index=0, power_clean=False,
                    label=f"Head Cleaning ({level})", dry_run=dry_run, print_pref=print_proto,
                )
                print(msg)
                return 0 if ok else 1
        ok, msg = run_model_maintenance_op(
            model, ip, usb, matched, dry_run=dry_run, print_pref=print_proto, interface=interface,
        )
        print(msg)
        return 0 if ok else 1

    if cmd == "power-clean":
        from printer_core import run_escp2_cleaning
        grp_name = pos[0].lower() if pos else "all"
        grp = _group_index_from_name(grp_name)
        if grp is None:
            print(f"Unknown power-clean group '{grp_name}'. Use: all, black, color.")
            return 2
        if not dry_run and not confirm(
            f"Power Cleaning ({grp_name}) consumes heavy ink and fills the waste pad faster."
        ):
            print("Cancelled.")
            return 1
        ok, msg = run_escp2_cleaning(
            ip=ip, usb=usb, group_index=grp, power_clean=True,
            label=f"Power Cleaning ({grp_name})", dry_run=dry_run, print_pref=print_proto,
        )
        print(msg)
        return 0 if ok else 1

    if cmd == "ink-flush":
        from printer_core import run_escp2_cleaning, run_model_maintenance_op
        charges = pm.model_chargings(model)
        if not dry_run and not confirm(
            f"Ink Flush / Initial Ink Charge on {model} performs a heavy ink purge and "
            "significantly increases the waste ink counter."
        ):
            print("Cancelled.")
            return 1
        if charges:
            ok, msg = run_model_maintenance_op(
                model, ip, usb, charges[0], dry_run=dry_run, print_pref=print_proto, interface=interface,
            )
        else:
            ok, msg = run_escp2_cleaning(
                ip=ip, usb=usb, group_index=0, power_clean=True,
                label="Heavy Ink Flush", dry_run=dry_run, print_pref=print_proto,
            )
        print(msg)
        return 0 if ok else 1

    if cmd == "nozzle-check":
        from printer_core import run_print_job
        alt = "--alt" in rest
        ok, msg = run_print_job(
            ip=ip, usb=usb, data=pm.nozzle_check_bytes(alt=alt),
            label="Nozzle Check (Alt)" if alt else "Nozzle Check",
            dry_run=dry_run, print_pref=print_proto,
        )
        print(msg)
        return 0 if ok else 1

    if cmd == "color-test":
        from printer_core import run_print_job
        ok, msg = run_print_job(
            ip=ip, usb=usb, data=pm.color_test_pattern_bytes(),
            label="CMYK Color Test Pattern", dry_run=dry_run, print_pref=print_proto,
        )
        print(msg)
        return 0 if ok else 1

    if cmd == "eject":
        from printer_core import run_print_job
        ok, msg = run_print_job(
            ip=ip, usb=usb, data=pm.form_feed_bytes(),
            label="Paper Feed / Eject", dry_run=dry_run, print_pref=print_proto,
        )
        print(msg)
        return 0 if ok else 1

    if cmd == "eeprom-dump":
        from printer_core import open_printer, dump_eeprom_range
        if len(pos) < 2:
            print("Usage: epson-debug eeprom-dump START END [opts]  (e.g. 0x0000 0x003F)")
            return 2
        start = pm.parse_hex_or_dec(pos[0])
        end = pm.parse_hex_or_dec(pos[1])
        if start is None or end is None or not (0 <= start <= end <= 0xFFFF):
            print("Invalid EEPROM range (must be 0x0000..0xFFFF with START <= END).")
            return 2
        with open_printer(model, ip, usb, interface=interface) as p:
            dump = dump_eeprom_range(p, start, end)
        for addr in range(start, end + 1, 8):
            row = [dump.get(a) for a in range(addr, min(addr + 8, end + 1))]
            hx = " ".join(f"{v:02X}" if v is not None else "--" for v in row)
            asc = "".join(chr(v) if v is not None and 32 <= v <= 126 else "." for v in row)
            print(f"{addr:04X}: {hx:<23} | {asc}")
        return 0

    if cmd == "eeprom-write":
        from printer_core import open_printer
        if len(pos) < 2:
            print("Usage: epson-debug eeprom-write ADDR VAL [opts]  (e.g. 0x0030 0x00)")
            return 2
        addr = pm.parse_hex_or_dec(pos[0])
        val = pm.parse_hex_or_dec(pos[1])
        if addr is None or val is None or not (0 <= addr <= 0xFFFF and 0 <= val <= 0xFF):
            print("Address must be 0x0000..0xFFFF and value must be 0x00..0xFF.")
            return 2
        if not dry_run and not confirm(
            f"Write EEPROM byte 0x{val:02X} to address 0x{addr:04X} on {model}?"
        ):
            print("Cancelled.")
            return 1
        with open_printer(model, ip, usb, interface=interface) as p:
            if dry_run:
                p.dry_run = True
            ok = p.write_eeprom(addr, val, label="cli_eeprom_write")
        print("Write OK (verified)." if ok else "Write failed or did not commit.")
        return 0 if ok else 1

    if cmd == "test-key":
        from printer_core import open_printer, test_read_key
        if len(pos) < 2:
            print("Usage: epson-debug test-key R1 R2 [opts]  (e.g. 4A 36)")
            return 2
        b = pm.parse_hex_bytes(" ".join(pos[:2]))
        if b is None or len(b) != 2:
            print("Provide 2 hex bytes, e.g. 4A 36.")
            return 2
        with open_printer(model, ip, usb, interface=interface) as p:
            v = test_read_key(p, b[0], b[1], 0x0000)
        if v is not None:
            print(f"Read key [{b[0]:02X} {b[1]:02X}] VALID! EEPROM[0x0000] = 0x{v:02X}")
            return 0
        print(f"Read key [{b[0]:02X} {b[1]:02X}] rejected or EEPROM locked.")
        return 1

    if cmd == "ctrl":
        from printer_core import open_printer, send_raw_epson_ctrl
        if not pos or len(pos[0]) != 2:
            print("Usage: epson-debug ctrl CMD [HEX_PAYLOAD...] [opts]  (e.g. st 01, vi 00, di 01, ot 01 01)")
            return 2
        c2 = pos[0]
        payload = pm.parse_hex_bytes(" ".join(pos[1:])) if len(pos) > 1 else b""
        if payload is None:
            print("Invalid hex payload.")
            return 2
        with open_printer(model, ip, usb, interface=interface) as p:
            reply = send_raw_epson_ctrl(p, c2, payload)
        if reply is None:
            print("(no reply)")
            return 1
        print("HEX:  ", reply.hex(" ").upper())
        asc = "".join(chr(x) if 32 <= x <= 126 or x in (10, 13) else "." for x in reply)
        print("ASCII:", asc)
        return 0

    if cmd == "reset-waste":
        if not dry_run and not confirm(
                f"This writes the waste ink counters in the {model}'s EEPROM to 0."
                " Only do this if the waste pad has been replaced or an external"
                " waste tank is fitted, or ink can overflow."):
            print("Cancelled.")
            return 1
        return upstream(tgt + ["--reset_waste_ink"] + rest)

    if cmd == "temp-reset":
        if not dry_run and not confirm(
                "This sends Epson's temporary waste-reset command (rw)."):
            print("Cancelled.")
            return 1
        return upstream(tgt + ["--temp_reset_waste_ink"] + rest)

    print(f"Unknown command: {cmd}\n")
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main())
