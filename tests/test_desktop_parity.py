"""Unit tests verifying desktop maintenance, fatal code decoding, LPR, and Android parity."""

import json
import py_compile
import socket
import subprocess
import sys
import threading
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

import printer_maintenance as pm  # noqa: E402


class DesktopParityTests(unittest.TestCase):
    def test_python_sources_compile_cleanly(self):
        for fname in (
            "printer_maintenance.py",
            "printer_core.py",
            "epson_mac.py",
            "epson_gui.py",
            "export_android_data.py",
        ):
            py_compile.compile(str(ROOT / fname), doraise=True)

    def test_service_cleaning_and_escp2_bytes_match_android(self):
        self.assertEqual(pm.opcode_triplet(0x84).hex(" ").upper(), "84 7B 42")

        # XP-205 service stream parity with epson_escp2 & Android Escp2Commands.kt
        xp205 = pm.service_cleaning_stream([0x19, 0x07], b"\x02")
        self.assertTrue(xp205.hex(" ").upper().endswith("1B 40 1B 7C 00 06 00 19 07 84 7B 42 02"))

        # L3250 Ink Flush payload parity
        l3250_flush = pm.service_clean_payload([0x4A, 0x36], b"\xff")
        self.assertEqual(l3250_flush.hex(" ").upper(), "4A 36 84 7B 42 FF")

        # ESC/P-2 CH normal & power cleaning (0x10 bit set)
        normal = pm.clean_nozzles_bytes(group_index=0, power_clean=False)
        self.assertIn("43 48 02 00 00 00", normal.hex(" ").upper())
        power_color = pm.clean_nozzles_bytes(group_index=2, power_clean=True)
        self.assertIn("43 48 02 00 00 12", power_color.hex(" ").upper())

        # Nozzle check standard & alt
        self.assertIn("4E 43 02 00 00 00", pm.nozzle_check_bytes(alt=False).hex(" ").upper())
        self.assertIn("4E 43 02 00 00 10", pm.nozzle_check_bytes(alt=True).hex(" ").upper())

        # Color test pattern
        color_pat = pm.color_test_pattern_bytes()
        self.assertGreater(len(color_pat), 2000)
        self.assertIn("1B 69 00 01 02", color_pat.hex(" ").upper())

    def test_model_cleanings_chargings_and_fatal_error_lookup(self):
        l3250_clean = pm.model_cleanings("L3250")
        self.assertEqual(len(l3250_clean), 4)
        self.assertEqual(
            [c["name"] for c in l3250_clean],
            ["Gentle Cleaning", "Normal Cleaning", "Medium Cleaning", "Strong Cleaning"],
        )
        l3250_charge = pm.model_chargings("L3250")
        self.assertEqual(len(l3250_charge), 1)
        self.assertEqual(l3250_charge[0]["data"], [0xFF])

        # Model-specific fatal error decoding
        desc_01 = pm.lookup_fatal_meaning("L3250", "printer", "0x0001")
        self.assertIsNotNone(desc_01)
        self.assertIn("CR", desc_01)

        desc_wifi = pm.lookup_fatal_meaning("L3250", "general", "0x0A3C")
        self.assertIsNotNone(desc_wifi)
        self.assertIn("Wi-Fi", desc_wifi)

        # Offline search catalog
        all_codes = pm.search_fatal_catalog("")
        self.assertGreaterEqual(len(all_codes), 400)
        wifi_hits = pm.search_fatal_catalog("Wi-Fi")
        self.assertTrue(any(code == "0x0A3C" for _, code, _ in wifi_hits))

    def test_desktop_and_android_fatal_db_are_identical(self):
        desktop_db = json.loads((ROOT / "data" / "fatal_codes_db.json").read_text())
        android_db = json.loads((ROOT / "android" / "app" / "src" / "main" / "assets" / "fatal_codes_db.json").read_text())
        self.assertEqual(desktop_db, android_db)

    def test_cli_offline_lookup_command(self):
        proc = subprocess.run(
            [sys.executable, str(ROOT / "epson_mac.py"), "lookup", "Wi-Fi"],
            capture_output=True, text=True, cwd=ROOT, timeout=10,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("0x0A3C", proc.stdout)

    def test_raw9100_loopback_send(self):
        received = bytearray()
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", 0))
        port = srv.getsockname()[1]
        srv.listen(1)

        def accept_one():
            conn, _ = srv.accept()
            with conn:
                while True:
                    chunk = conn.recv(4096)
                    if not chunk:
                        break
                    received.extend(chunk)
            srv.close()

        t = threading.Thread(target=accept_one, daemon=True)
        t.start()
        payload = pm.nozzle_check_bytes()
        with socket.create_connection(("127.0.0.1", port), timeout=3) as s:
            s.sendall(payload)
        t.join(timeout=3)
        self.assertEqual(bytes(received), payload)


if __name__ == "__main__":
    unittest.main()
