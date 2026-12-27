"""Shared printer access for epson-debug (CLI) and the desktop GUI.

make_printer() builds an EpsonPrinter (Wi-Fi/SNMP) or its USB variant with the
extra L-series models loaded; read_errors() and read_report() collect what the
tools display; maintenance and EEPROM debug helpers provide full parity with
the Android port.
"""

from __future__ import annotations

import os
import pickle
import re
from pathlib import Path
from typing import Any, Optional

import printer_maintenance as pm

HERE = Path(__file__).resolve().parent
PICKLE = HERE / "data" / "extra_models.pickle"
FATAL_CODES = HERE / "data" / "fatal_codes.json"


def extra_conf():
    with PICKLE.open("rb") as f:
        return pickle.load(f)


def make_printer(model, ip=None, usb=False, timeout=None, retries=None, interface=None):
    import macos_usb_fix  # noqa: F401  (D4 over libusb on macOS)
    import epson_print_conf as epc
    cls = epc.EpsonPrinter
    if usb:
        from epson_usb_bridge import usb_printer
        cls = usb_printer(epc.EpsonPrinter)
    kw = dict(conf_dict=extra_conf(), model=model)
    if usb and os.environ.get("EPSON_DOCTOR_MOCK"):
        kw["backend"] = "mock"  # testing without a printer
    if usb and interface is not None:
        kw["interface"] = interface
    if not usb:
        kw.update(hostname=ip, timeout=timeout, retries=retries)
    return cls(**kw)


class open_printer:
    """`with open_printer(model, ip, usb) as p:` - always releases USB afterwards.

    A USB printer left open keeps the device claimed and its D4 session
    half-open, which makes the next connection fail until the printer is
    power-cycled.
    """

    def __init__(self, *args, **kwargs):
        self.p = make_printer(*args, **kwargs)

    def __enter__(self):
        return self.p

    def __exit__(self, *exc):
        close = getattr(self.p, "close", None)
        if close:
            try:
                close()
            except Exception:
                pass


def fatal_code_meanings():
    return pm.user_fatal_overrides()


def _safe(fn, *a, **kw):
    try:
        return fn(*a, **kw)
    except Exception as e:  # keep going so one failed read doesn't hide the rest
        return e


def read_power_off_timer(p) -> Optional[str]:
    oid = p.epctrl_snmp_oid("ot", b"\x01\x01")
    _, reply = p.fetch_oid_values(oid, label="power_off_timer")[0]
    if not reply:
        return None
    text = reply.decode("latin-1", "replace") if isinstance(reply, (bytes, bytearray)) else str(reply)
    m = re.search(r"ot:01([0-9A-Fa-f]{2,4});", text)
    if not m:
        return None
    try:
        mins = int.from_bytes(bytes.fromhex(m.group(1)), byteorder="little")
        return "Disabled (0 min)" if mins == 0 else f"{mins} minutes"
    except Exception:
        return None


def read_errors(p):
    """Current error state + last fatal error log.

    Returns dict with keys: status, ready, error, warnings, ink_level, serial,
    paper_jam, tray_open, temperature, maintenance_boxes, paper_counts,
    fatal (list of (kind, slot_name, hex_code, meaning)), fatal_supported (bool),
    problems (list of str).
    """
    out: dict[str, Any] = {"problems": []}
    st = _safe(p.get_printer_status)
    if isinstance(st, dict):
        status = st.get("status")
        out["status"] = status[1] if isinstance(status, tuple) else status
        out["ready"] = st.get("ready")
        out["error"] = st.get("errcode")
        out["warnings"] = st.get("warning_code") or []
        out["ink_level"] = st.get("ink_level") or []
        out["serial"] = st.get("serial_number_info") or st.get("serial")
        out["paper_jam"] = st.get("paper_jam") if isinstance(st.get("paper_jam"), str) else None
        out["tray_open"] = st.get("tray_open") if isinstance(st.get("tray_open"), str) else None
        out["temperature"] = st.get("temperature") if isinstance(st.get("temperature"), str) else None
        boxes = [st[k] for k in sorted(st) if k.startswith("maintenance_box_") and isinstance(st[k], str)]
        out["maintenance_boxes"] = boxes
        paper_counts = {}
        for k, label in (
            ("paper_count_normal", "Normal"),
            ("paper_count_page", "Page"),
            ("paper_count_color", "Color"),
            ("paper_count_monochrome", "Monochrome"),
            ("paper_count_blank", "Blank"),
        ):
            if isinstance(st.get(k), int):
                paper_counts[label] = st[k]
        out["paper_counts"] = paper_counts
    else:
        out["problems"].append(f"Could not read printer status: {st or 'no answer'}")

    parm = p.parm or {}
    model = getattr(p, "model", None)
    log = parm.get("fatal_log")
    flat_fatals = parm.get("last_printer_fatal_errors")
    out["fatal_supported"] = bool(log or flat_fatals)
    out["fatal"] = []  # list of (kind, slot name, hex code, meaning)

    if log:
        failed = False
        for g in log:
            raw = _safe(p.read_eeprom_many, g["registers"], g["name"])
            if not isinstance(raw, list) or None in raw:
                failed = True
                break
            value = 0
            for b in raw:  # registers are listed most significant byte first
                value = (value << 8) + int(b, 16)
            width = 2 * len(g["registers"])
            code = "0x%0*X" % (width, value)
            empty = value == 0 or value == (1 << (8 * len(g["registers"]))) - 1
            meaning = (
                "no error recorded"
                if empty
                else (pm.lookup_fatal_meaning(model, g["kind"], code) or "see service manual")
            )
            out["fatal"].append((g["kind"], g["name"], code, meaning))
        if failed:
            out["fatal"] = []
            out["problems"].append(
                "Could not read the fatal error log from EEPROM"
                " (no answer, or the firmware blocks EEPROM reads over Wi-Fi; try USB)."
            )
    elif flat_fatals:
        regs = list(flat_fatals)
        raw = _safe(p.read_eeprom_many, regs, "last_printer_fatal_errors")
        if isinstance(raw, list) and None not in raw:
            for idx, (reg, hx) in enumerate(zip(regs, raw), start=1):
                val = int(hx, 16)
                code = f"0x{val:02X}"
                empty = val in (0x00, 0xFF)
                meaning = (
                    "no error recorded"
                    if empty
                    else (pm.lookup_fatal_meaning(model, "printer", code) or "see service manual")
                )
                out["fatal"].append(("printer", f"Fatal register #{idx} (0x{reg:04X})", code, meaning))
        else:
            out["problems"].append(
                "Could not read the fatal error log from EEPROM (try USB)."
            )
    return out


def read_report(p):
    """Everything the GUI shows: errors + waste levels + hardware IDs + counters."""
    rep = read_errors(p)
    w = _safe(p.get_waste_ink_levels)
    rep["waste"] = w if isinstance(w, dict) else None
    if not isinstance(w, dict):
        rep["problems"].append("Could not read waste ink counters from EEPROM.")
    fw = _safe(p.get_firmware_version)
    rep["firmware"] = fw if isinstance(fw, str) else None
    if not rep.get("serial"):
        sn = _safe(p.get_serial_number)
        rep["serial"] = sn if isinstance(sn, str) else None
    hid = _safe(p.get_printer_head_id)
    rep["head_id"] = hid if isinstance(hid, str) else None
    pot = _safe(read_power_off_timer, p)
    rep["power_off_timer"] = pot if isinstance(pot, str) else None
    carts = _safe(p.get_cartridges)
    rep["cartridges"] = carts if isinstance(carts, list) else []
    dev_id = _safe(p.get_device_identification)
    rep["device_id"] = (
        {k: ", ".join(v) if isinstance(v, list) else str(v) for k, v in dev_id.items()}
        if isinstance(dev_id, dict)
        else {}
    )
    snmp_info = {}
    if getattr(p, "hostname", None):
        for mib_key in ("Model", "Epson Printer Name", "MAC Address", "UpTime", "Total printed pages"):
            res = _safe(p.get_snmp_info, mib_key)
            if isinstance(res, dict) and mib_key in res:
                snmp_info[mib_key] = str(res[mib_key])
    else:
        mac = _safe(p.get_wifi_mac_address)
        if isinstance(mac, str) and mac:
            snmp_info["Wi-Fi MAC (EEPROM)"] = mac
    rep["snmp_info"] = snmp_info
    c = _safe(p.get_stats)
    rep["counters"] = c if isinstance(c, dict) else {}
    return rep


def run_service_cleaning(p, op_name: str, data: bytes, dry_run: bool = False) -> tuple[bool, str]:
    """Send Epson service-mode cleaning / ink charge (`||` 0x84 0x7B 0x42 <data>) via EPSON-CTRL."""
    rk = (p.parm or {}).get("read_key")
    if not rk or len(rk) < 2:
        return False, f"Model {getattr(p, 'model', '?')} has no read_key defined."
    payload = pm.service_clean_payload(rk, data)
    oid = p.epctrl_snmp_oid("||", payload)
    if dry_run:
        return True, f"Dry run: would send service command '{op_name}' ({payload.hex(' ').upper()})."
    _, reply = p.fetch_oid_values(oid, label=f"service_clean:{op_name}")[0]
    text = reply.decode("latin-1", "replace") if isinstance(reply, (bytes, bytearray)) else str(reply or "")
    if ":OK;" in text:
        return True, f"{op_name} accepted by printer ({text.strip()})."
    if ":NA;" in text:
        return False, f"{op_name} refused by printer ({text.strip()})."
    if reply:
        return True, f"{op_name} sent (reply: {text.strip()})."
    return False, f"No reply to service command '{op_name}'."


def run_model_maintenance_op(
    model: str,
    ip: Optional[str],
    usb: bool,
    op: dict[str, Any],
    dry_run: bool = False,
    print_pref: str = "auto",
    interface: Optional[int] = None,
) -> tuple[bool, str]:
    """Run a per-model cleaning level or Initial Ink Charge / Ink Flush."""
    op_name = op.get("name") or "Maintenance"
    op_type = (op.get("type") or "service").lower()
    data = bytes(op.get("data") or [])

    if op_type == "service" and data:
        read_key = None
        msg = f"Service command '{op_name}' failed."
        try:
            with open_printer(model, ip, usb, interface=interface) as p:
                read_key = (p.parm or {}).get("read_key")
                ok, msg = run_service_cleaning(p, op_name, data, dry_run=dry_run)
                if ok:
                    return True, msg
        except Exception as exc:
            msg = str(exc)
            try:
                read_key = (make_printer(model, ip=None, usb=False).parm or {}).get("read_key")
            except Exception:
                read_key = None

        if dry_run:
            return True, f"Dry run: would send '{op_name}' via ESC/P-2 print stream."
        if read_key:
            stream = pm.service_cleaning_stream(read_key, data)
            sent = pm.send_print_bytes(stream, ip=ip, usb=usb, job_name=op_name, preference=print_pref)
            return True, f"{op_name} sent via print stream ({sent})."
        return False, msg

    is_charge = "charg" in op_name.lower() or "flush" in op_name.lower()
    return run_escp2_cleaning(
        ip=ip,
        usb=usb,
        group_index=0,
        power_clean=is_charge,
        label=op_name,
        dry_run=dry_run,
        print_pref=print_pref,
    )


def run_escp2_cleaning(
    ip: Optional[str],
    usb: bool,
    group_index: int = 0,
    power_clean: bool = False,
    label: str = "Head Cleaning",
    dry_run: bool = False,
    print_pref: str = "auto",
) -> tuple[bool, str]:
    stream = pm.clean_nozzles_bytes(group_index=group_index, power_clean=power_clean)
    if dry_run:
        grp = (group_index | 0x10) if power_clean else group_index
        return True, f"Dry run: {label} would send {len(stream)} bytes (group=0x{grp:02X})."
    sent = pm.send_print_bytes(stream, ip=ip, usb=usb, job_name=label, preference=print_pref)
    return True, f"{label} started ({sent})."


def run_print_job(
    ip: Optional[str],
    usb: bool,
    data: bytes,
    label: str,
    dry_run: bool = False,
    print_pref: str = "auto",
) -> tuple[bool, str]:
    if dry_run:
        return True, f"Dry run: {label} would send {len(data)} bytes."
    sent = pm.send_print_bytes(data, ip=ip, usb=usb, job_name=label, preference=print_pref)
    return True, f"{label} sent ({sent})."


def dump_eeprom_range(p, start: int, end: int) -> dict[int, Optional[int]]:
    addrs = list(range(start, end + 1))
    raw = p.read_eeprom(addrs, label="dump_eeprom")
    if not isinstance(raw, list):
        raw = [raw]
    out: dict[int, Optional[int]] = {}
    for addr, hx in zip(addrs, raw):
        out[addr] = int(hx, 16) if isinstance(hx, str) else None
    return out


def test_read_key(p, r1: int, r2: int, addr: int = 0x0000) -> Optional[int]:
    orig = (p.parm or {}).get("read_key")
    try:
        p.parm["read_key"] = [r1 & 0xFF, r2 & 0xFF]
        hx = p.read_eeprom(addr, label="test_read_key")
        return int(hx, 16) if isinstance(hx, str) else None
    finally:
        if orig is not None:
            p.parm["read_key"] = orig


def send_raw_epson_ctrl(p, cmd: str, payload: bytes) -> Optional[bytes]:
    oid = p.epctrl_snmp_oid(cmd, payload)
    _, reply = p.fetch_oid_values(oid, label=f"raw:{cmd}")[0]
    if isinstance(reply, (bytes, bytearray)):
        return bytes(reply)
    if isinstance(reply, str):
        return reply.encode("latin-1", "replace")
    return None


def format_errors(rep):
    lines = []
    if rep.get("status") is not None:
        lines.append(f"Status:   {rep['status']}")
    lines.append(f"Error:    {rep.get('error') or 'none'}")
    if rep.get("warnings"):
        lines.append("Warnings: " + "; ".join(rep["warnings"]))
    if rep.get("paper_jam"):
        lines.append(f"Paper jam: {rep['paper_jam']}")
    if rep.get("tray_open"):
        lines.append(f"Tray:      {rep['tray_open']}")
    if rep.get("temperature"):
        lines.append(f"Temp:      {rep['temperature']}")
    if rep["fatal_supported"]:
        if rep["fatal"]:
            lines.append("Fatal error log (#1 = most recent):")
            for kind, name, code, meaning in rep["fatal"]:
                lines.append(f"  {name:<36} [{kind.upper():<7}] {code:<8} {meaning}")
    else:
        lines.append("Fatal error log: not defined for this model")
    for pr in rep["problems"]:
        lines.append(f"! {pr}")
    return "\n".join(lines)
