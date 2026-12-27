"""Epson maintenance commands, ESC/P-2 print-stream sender, and fatal error database.

Provides exact feature parity with the Android port:
  - Per-model head cleaning levels (Gentle / Normal / Medium / Strong / BLK / YMC / ALL)
    and Initial Ink Charge / Ink Flush commands from `data/maintenance_ops.json`
  - Service-mode cleaning (`||` opcode `0x84 0x7B 0x42`) over USB D4 or Wi-Fi SNMP
    with automatic ESC/P-2 `ESC |` print-stream fallback
  - Universal ESC/P-2 Remote Mode head cleaning (`CH`) and power cleaning (`group | 0x10`)
  - Nozzle check (`NC` standard & alt), CMYK color & droplet test pattern, page eject,
    and printer job-state reset over both Wi-Fi (LPR:515 -> RAW:9100) and USB
  - Model-aware fatal error code lookup (16 profiles, 289 models) and offline
    458-code search catalog from `data/fatal_codes_db.json` + `data/fatal_codes.json`
"""

from __future__ import annotations

import datetime
import json
import re
import socket
import struct
from pathlib import Path
from typing import Any, Optional

HERE = Path(__file__).resolve().parent
DATA_DIR = HERE / "data"
FATAL_CODES_USER = DATA_DIR / "fatal_codes.json"
FATAL_CODES_DB = DATA_DIR / "fatal_codes_db.json"
MAINTENANCE_OPS_DB = DATA_DIR / "maintenance_ops.json"

EPSON_VID = 0x04B8

# ESC/P-2 byte constants (matching epson_escp2 & Android Escp2Commands.kt)
INITIALIZE_PRINTER = b"\x1b@"
FF = b"\x0c"
EXIT_PACKET_MODE = b"\x00\x00\x00\x1b\x01@EJL 1284.4\n@EJL     \n"
EXIT_REMOTE_MODE = b"\x1b\x00\x00\x00"


def remote_cmd(cmd: str, args: bytes = b"") -> bytes:
    if len(cmd) != 2:
        raise ValueError(f"ESC/P-2 remote command must be 2 ASCII chars, got {cmd!r}")
    return cmd.encode("ascii") + struct.pack("<H", len(args)) + args


REMOTE_MODE = b"\x1b" + remote_cmd("(R", b"\x00REMOTE1")
ENTER_REMOTE_MODE = INITIALIZE_PRINTER + INITIALIZE_PRINTER + REMOTE_MODE
JOB_END = remote_cmd("JE", b"\x00")
LOAD_DEFAULTS = remote_cmd("LD", b"")


def opcode_triplet(letter: int) -> bytes:
    return bytes([
        letter & 0xFF,
        ~letter & 0xFF,
        ((letter >> 1) & 0x7F) | ((letter << 7) & 0x80),
    ])


def service_clean_payload(read_key: list[int] | tuple[int, int], data: bytes) -> bytes:
    """`<r1> <r2> 84 7B 42 <data...>` (matches devices.xml dd4_command_clean_basic)."""
    if len(read_key) < 2:
        raise ValueError("read_key must have 2 bytes")
    if not data:
        raise ValueError("service cleaning data must not be empty")
    return bytes([read_key[0] & 0xFF, read_key[1] & 0xFF]) + opcode_triplet(0x84) + bytes(data)


def set_timer(now: Optional[datetime.datetime] = None) -> bytes:
    now = now or datetime.datetime.now()
    payload = (
        b"\x00"
        + now.year.to_bytes(2, "big")
        + bytes([now.month, now.day, now.hour, now.minute, now.second])
    )
    return remote_cmd("TI", payload)


def clean_nozzles_bytes(
    group_index: int = 0,
    power_clean: bool = False,
    now: Optional[datetime.datetime] = None,
) -> bytes:
    """Standard ESC/P-2 Remote Mode Head Cleaning (`CH`) & Power Cleaning (`group | 0x10`).

    group_index: 0 = All nozzles, 1 = Black, 2 = Color (C/M/Y), 3..5 = extended groups.
    """
    if not 0 <= group_index <= 5:
        raise ValueError(f"group_index must be 0..5, got {group_index}")
    group_byte = (group_index | 0x10) if power_clean else group_index
    return b"".join([
        EXIT_PACKET_MODE,
        ENTER_REMOTE_MODE,
        set_timer(now),
        remote_cmd("CH", bytes([0x00, group_byte])),
        EXIT_REMOTE_MODE,
        ENTER_REMOTE_MODE,
        JOB_END,
        EXIT_REMOTE_MODE,
    ])


def service_cleaning_stream(read_key: list[int] | tuple[int, int], data: bytes) -> bytes:
    """ESC/P-2 `ESC |` print-stream wrapper for service-mode cleaning / ink charge."""
    payload = service_clean_payload(read_key, data)
    return (
        EXIT_PACKET_MODE
        + INITIALIZE_PRINTER
        + b"\x1b\x7c\x00"
        + struct.pack("<H", len(payload))
        + payload
    )


def nozzle_check_bytes(alt: bool = False) -> bytes:
    """Built-in Nozzle Check pattern (`NC`: 00 00 standard, 00 10 alternate)."""
    nc = remote_cmd("NC", b"\x00\x10" if alt else b"\x00\x00")
    return EXIT_PACKET_MODE + ENTER_REMOTE_MODE + nc + EXIT_REMOTE_MODE + JOB_END


def form_feed_bytes() -> bytes:
    """Eject / feed current page."""
    return EXIT_PACKET_MODE + INITIALIZE_PRINTER + b"\r" + FF


def reset_job_state_bytes() -> bytes:
    """Reset printer job state / load defaults."""
    return (
        EXIT_PACKET_MODE
        + INITIALIZE_PRINTER
        + REMOTE_MODE
        + LOAD_DEFAULTS
        + JOB_END
        + EXIT_REMOTE_MODE
    )


def color_test_pattern_bytes() -> bytes:
    """One-page CMYK color + VSD droplet test pattern (matches epson_escp2 & Android)."""
    tri_black = bytes.fromhex("1b6900010250008000")
    tri_magenta = bytes.fromhex("1b6901010250002a00")
    tri_yellow = bytes.fromhex("1b6904010250002a00")
    tri_cyan = bytes.fromhex("1b6902010250002a00")
    set_h = bytes.fromhex("1b28240400")
    set_v = bytes.fromhex("1b28760400")
    use_mono = bytes.fromhex("1b284b02000001")
    use_color = bytes.fromhex("1b284b02000000")

    pat_large = bytes.fromhex("d9ff")
    pat_med = bytes.fromhex("d9aa")
    pat_small = bytes.fromhex("d955")
    pat_none = bytes.fromhex("d900d900")

    pat_large_alt = pat_large + pat_none + pat_large
    pat_med_alt = pat_med + pat_none + pat_med
    pat_small_alt = pat_small + pat_none + pat_small

    segments = [
        (EXIT_REMOTE_MODE + b"\r\n\r\nEconomy\r\n", 0x10, pat_large_alt, pat_large),
        (INITIALIZE_PRINTER + b"\r\n\n\n\nVSD1 - Medium - Normal\r\n", 0x11, pat_med_alt, pat_med),
        (INITIALIZE_PRINTER + b"\r\n\n\n\nVSD2 - Medium - Fine\r\n", 0x12, pat_med_alt, pat_med),
        (INITIALIZE_PRINTER + b"\r\n\n\n\nVSD3 - Large - Super Fine\r\n", 0x13, pat_large_alt, pat_large),
        (INITIALIZE_PRINTER + b"\r\n\n\n\nVSD3 - Small - Super Fine\r\n", 0x13, pat_small_alt, pat_small),
    ]

    out = bytearray()
    out += EXIT_PACKET_MODE + INITIALIZE_PRINTER + REMOTE_MODE + remote_cmd("NC", b"\x00\x00")
    for label, vsd_byte, alt_pat, solid_pat in segments:
        out += label
        out += bytes.fromhex(
            "1b2847010001"
            "1b28550500010101a005"
            "1b28430400c6410000"
            "1b28630800ffffffffc6410000"
            "1b28530800822e0000c6410000"
            "1b2844040068010301"
        )
        out += bytes([0x1B, 0x28, 0x65, 0x02, 0x00, 0x00, vsd_byte])
        out += bytes.fromhex("1b5502") + use_mono + set_v + bytes.fromhex("00010000")

        out += set_h + bytes.fromhex("00010000") + tri_black + (alt_pat * 64)
        out += use_color + set_h + bytes.fromhex("80060000") + tri_magenta + (alt_pat * 21)
        out += set_h + bytes.fromhex("80060000") + tri_yellow + (alt_pat * 21)
        out += set_h + bytes.fromhex("80060000") + tri_cyan + (alt_pat * 21)

        out += use_mono + set_h + bytes.fromhex("000c0000") + tri_black + (solid_pat * 256)
        out += use_color + set_h + bytes.fromhex("80110000") + tri_magenta + (solid_pat * 84)
        out += set_h + bytes.fromhex("80110000") + tri_yellow + (solid_pat * 84)
        out += set_h + bytes.fromhex("80110000") + tri_cyan + (solid_pat * 84)
        out += set_v + bytes.fromhex("00030000")

    out += INITIALIZE_PRINTER + b"\r\n\n\nEpson Printer Doctor - Color Test Pattern\r\n"
    out += INITIALIZE_PRINTER + b"\r" + FF
    out += INITIALIZE_PRINTER + REMOTE_MODE + LOAD_DEFAULTS + EXIT_REMOTE_MODE
    out += INITIALIZE_PRINTER + REMOTE_MODE + LOAD_DEFAULTS + JOB_END + EXIT_REMOTE_MODE
    return bytes(out)


# ------------------------------------------------------------------ Print transports (Wi-Fi LPR/RAW & USB)

def send_via_lpr(host: str, data: bytes, job_name: str = "EpsonDoctor", timeout: float = 10.0) -> None:
    """Minimal RFC 1179 LPR client (queue 'lp', TCP port 515)."""
    io_timeout = max(timeout, 60.0) if len(data) > 65536 else timeout
    with socket.create_connection((host, 515), timeout=min(io_timeout, 15.0)) as sock:
        sock.settimeout(io_timeout)

        def expect_ack(step: str) -> None:
            ack = sock.recv(1)
            if ack != b"\x00":
                raise OSError(f"LPR {step} rejected (ack={ack!r})")

        sock.sendall(b"\x02lp\n")
        expect_ack("queue")

        safe_job = re.sub(r"[^A-Za-z0-9_-]", "_", job_name)[:24] or "doc"
        cf = (
            f"Hdesktop\nPdoctor\nJ{safe_job}\n"
            f"ldfA001desktop\nUdfA001desktop\nN{safe_job}\n"
        ).encode("ascii")
        sock.sendall(f"\x02{len(cf)} cfA001desktop\n".encode("ascii"))
        expect_ack("control-header")
        sock.sendall(cf + b"\x00")
        expect_ack("control-body")

        sock.sendall(f"\x03{len(data)} dfA001desktop\n".encode("ascii"))
        expect_ack("data-header")
        sock.sendall(data + b"\x00")
        expect_ack("data-body")


def send_via_raw9100(host: str, data: bytes, timeout: float = 10.0) -> None:
    """Send raw ESC/P-2 bytes to TCP port 9100 (AppSocket/JetDirect)."""
    io_timeout = max(timeout, 60.0) if len(data) > 65536 else timeout
    with socket.create_connection((host, 9100), timeout=min(io_timeout, 15.0)) as sock:
        sock.settimeout(io_timeout)
        sock.sendall(data)


def send_over_usb_printer(data: bytes, timeout_ms: int = 10000) -> str:
    """Send raw ESC/P-2 bytes to an Epson USB printer via pyusb Bulk OUT (prefers class 0x07)."""
    try:
        import usb.core
        import usb.util
    except ImportError as exc:
        raise RuntimeError(
            "pyusb is required to send ESC/P-2 print streams over USB (run ./setup.sh)."
        ) from exc

    dev = usb.core.find(idVendor=EPSON_VID)
    if dev is None:
        raise RuntimeError("No Epson USB printer found (VID 0x04B8).")

    cfg = dev.get_active_configuration()
    candidates = []
    for intf in cfg:
        ep_out = usb.util.find_descriptor(
            intf,
            custom_match=lambda e: (
                usb.util.endpoint_direction(e.bEndpointAddress) == usb.util.ENDPOINT_OUT
                and usb.util.endpoint_type(e.bmAttributes) == usb.util.ENDPOINT_TYPE_BULK
            ),
        )
        if ep_out is not None:
            candidates.append((intf.bInterfaceClass != 0x07, intf.bInterfaceNumber, intf, ep_out))

    if not candidates:
        raise RuntimeError("No USB Bulk OUT endpoint found on the Epson printer.")
    candidates.sort(key=lambda item: (item[0], item[1]))

    _, iface_num, intf, ep_out = candidates[0]
    effective_timeout = max(timeout_ms, 30000) if len(data) > 65536 else timeout_ms
    detached = False
    try:
        try:
            if dev.is_kernel_driver_active(iface_num):
                dev.detach_kernel_driver(iface_num)
                detached = True
        except (NotImplementedError, Exception):
            pass
        usb.util.claim_interface(dev, iface_num)
        try:
            chunk_size = 4096
            for offset in range(0, len(data), chunk_size):
                ep_out.write(data[offset : offset + chunk_size], timeout=effective_timeout)
        finally:
            usb.util.release_interface(dev, iface_num)
    finally:
        if detached:
            try:
                dev.attach_kernel_driver(iface_num)
            except Exception:
                pass
        usb.util.dispose_resources(dev)
    return f"Sent {len(data)} bytes over USB iface=#{iface_num}"


def send_print_bytes(
    data: bytes,
    ip: Optional[str] = None,
    usb: bool = False,
    job_name: str = "EpsonDoctor",
    preference: str = "auto",
) -> str:
    """Send raw ESC/P-2 maintenance/test-pattern bytes over USB or Wi-Fi."""
    if usb:
        return send_over_usb_printer(data)
    if not ip:
        raise ValueError("Printer IP address is required for Wi-Fi print commands.")

    pref = (preference or "auto").lower()
    if pref == "lpr":
        send_via_lpr(ip, data, job_name=job_name)
        return f"Sent {len(data)} bytes via LPR ({ip}:515)"
    if pref in ("raw", "raw9100", "9100"):
        send_via_raw9100(ip, data)
        return f"Sent {len(data)} bytes via RAW ({ip}:9100)"
    try:
        send_via_lpr(ip, data, job_name=job_name)
        return f"Sent {len(data)} bytes via LPR ({ip}:515)"
    except Exception:
        send_via_raw9100(ip, data)
        return f"Sent {len(data)} bytes via RAW ({ip}:9100)"


# ------------------------------------------------------------------ Fatal code & maintenance DB

_CACHE: dict[str, Any] = {}


def _load_json(path: Path) -> dict[str, Any]:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def _fatal_db() -> dict[str, Any]:
    if "fatal_db" not in _CACHE:
        _CACHE["fatal_db"] = _load_json(FATAL_CODES_DB)
    return _CACHE["fatal_db"]


def _maintenance_db() -> dict[str, Any]:
    if "maint_db" not in _CACHE:
        _CACHE["maint_db"] = _load_json(MAINTENANCE_OPS_DB).get("models", {})
    return _CACHE["maint_db"]


def user_fatal_overrides() -> dict[str, str]:
    raw = _load_json(FATAL_CODES_USER)
    return {
        normalize_hex_code(k): v
        for k, v in raw.items()
        if not k.startswith("_") and isinstance(v, str)
    }


def normalize_hex_code(raw: str) -> str:
    s = raw.strip().upper()
    return ("0x" + s[2:]) if s.startswith("0X") else ("0x" + s)


def _code_variants(hex_code: str) -> list[str]:
    norm = normalize_hex_code(hex_code)
    try:
        num = int(norm[2:], 16)
    except ValueError:
        return [norm]
    seen: list[str] = []
    for cand in (norm, f"0x{num:02X}", f"0x{num:04X}", f"0x{num:06X}", f"0x{num:X}"):
        if cand not in seen:
            seen.append(cand)
    return seen


def _find_model_entry(model: Optional[str]) -> dict[str, Any]:
    if not model:
        return {}
    db = _maintenance_db()
    if model in db:
        return db[model]
    upper = model.strip().upper()
    for k, v in db.items():
        if k.upper() == upper:
            return v
    return {}


def model_cleanings(model: Optional[str]) -> list[dict[str, Any]]:
    """Per-model cleaning levels from devices.xml (Gentle / Normal / Medium / Strong / etc.)."""
    return list(_find_model_entry(model).get("cleanings", []))


def model_chargings(model: Optional[str]) -> list[dict[str, Any]]:
    """Per-model Initial Ink Charge / Ink Flush commands from devices.xml."""
    return list(_find_model_entry(model).get("chargings", []))


def lookup_fatal_meaning(
    model: Optional[str],
    kind: str,
    hex_code: str,
) -> Optional[str]:
    """Resolve a fatal error code using user overrides -> model profile -> global Epson catalog."""
    variants = _code_variants(hex_code)
    kind_key = (kind or "printer").lower()

    overrides = user_fatal_overrides()
    for c in variants:
        if c in overrides:
            return overrides[c]

    db = _fatal_db()
    pid = _find_model_entry(model).get("fatal_profile")
    if pid:
        profile = db.get("profiles", {}).get(pid, {})
        kind_map = profile.get(kind_key, {})
        for c in variants:
            if c in kind_map:
                return kind_map[c]
        for other_map in profile.values():
            for c in variants:
                if c in other_map:
                    return other_map[c]

    catalog = db.get("catalog", {})
    cat_kind = catalog.get(kind_key, {})
    for c in variants:
        if c in cat_kind:
            return cat_kind[c]
    for other_map in catalog.values():
        for c in variants:
            if c in other_map:
                return other_map[c]
    return None


def search_fatal_catalog(
    query: str = "",
    kind_filter: Optional[str] = None,
) -> list[tuple[str, str, str]]:
    """Offline search across all 458+ Epson fatal error codes.

    Returns sorted list of `(KIND, hex_code, description)`.
    """
    q = (query or "").strip().lower()
    q_no_prefix = q[2:] if q.startswith("0x") else q
    catalog = _fatal_db().get("catalog", {})
    results: list[tuple[str, str, str]] = []
    for kind, codes in catalog.items():
        if kind_filter and kind.lower() != kind_filter.lower():
            continue
        for code, desc in codes.items():
            if not q or (
                q in code.lower()
                or q_no_prefix in code.lower().removeprefix("0x")
                or q in desc.lower()
                or q in kind.lower()
            ):
                results.append((kind.upper(), code, desc))
    results.sort(key=lambda item: (item[0], item[1]))
    return results


def parse_hex_or_dec(text: str) -> Optional[int]:
    s = (text or "").strip()
    if not s:
        return None
    try:
        return int(s[2:], 16) if s.lower().startswith("0x") else int(s, 10)
    except ValueError:
        return None


def parse_hex_bytes(text: str) -> Optional[bytes]:
    s = (text or "").strip()
    if not s:
        return b""
    tokens = [t for t in re.split(r"[\s,]+", s) if t]
    out = bytearray()
    try:
        for tok in tokens:
            cleaned = tok[2:] if tok.lower().startswith("0x") else tok
            val = int(cleaned, 16)
            if not 0 <= val <= 0xFF:
                return None
            out.append(val)
    except ValueError:
        return None
    return bytes(out)
