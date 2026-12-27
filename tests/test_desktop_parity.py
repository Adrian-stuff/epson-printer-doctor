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
            "escp2_raster.py",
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

    def test_escp2_raster_rle_borderless_quality_and_charts(self):
        import tempfile
        import escp2_raster as er

        # 1. RLE round-trip
        sample = bytes([0x00] * 50 + [(i * 17) & 0xFF for i in range(40)] + [0xAA] * 170 + list(range(140)))
        enc = er.rle_encode(sample)
        self.assertLess(len(enc), len(sample))
        self.assertEqual(er.rle_decode(enc), sample)

        # 2. Borderless 4x6 Glossy Best Photo matches Android protocol bytes
        s_borderless = er.PrintJobSettings(
            quality="best", paper="4x6", media="glossy",
            borderless=True, bleed="standard", monochrome=False,
            direction="unidi", quiet=True, scale="fill",
        )
        chart = er.generate_test_chart("borderless", 96, 128)
        b_bytes = er.encode_image(chart, s_borderless)
        b_hex = b_bytes.hex(" ").upper()
        self.assertIn("4D 49 04 00 00 01 02 0A", b_hex)  # MI Glossy 4x6
        self.assertIn("55 53 03 00 00 00 02", b_hex)     # US 00 02 Borderless
        self.assertIn("55 53 03 00 00 05 01", b_hex)     # US 05 01 Quiet
        self.assertIn("46 50 03 00 00 B0 FF", b_hex)     # FP 0xFFB0 Borderless
        self.assertIn("1B 55 01", b_hex)                 # ESC U 01 Uni-di
        self.assertIn("1B 28 4B 02 00 00 02", b_hex)     # ESC ( K Color
        self.assertIn("1B 28 44 04 00 40 38 28 14", b_hex)  # 720x360
        self.assertIn("1B 28 6D 01 00 13", b_hex)        # super fine
        self.assertIn("1B 28 65 02 00 00 13", b_hex)     # VSD3
        for ch in ("00", "01", "02", "04"):
            self.assertIn(f"1B 69 {ch} 01 02", b_hex)

        # 3. Standard Draft Monochrome A4
        s_mono = er.PrintJobSettings(
            quality="draft", paper="a4", media="plain",
            borderless=False, monochrome=True, direction="bidi", quiet=False,
        )
        cmyk = er.generate_test_chart("cmyk", 80, 100)
        m_hex = er.encode_image(cmyk, s_mono).hex(" ").upper()
        self.assertIn("55 53 03 00 00 00 00", m_hex)     # US 00 00 Standard margin
        self.assertIn("55 53 03 00 00 04 00", m_hex)     # US 04 00 Economy fast
        self.assertIn("46 50 03 00 00 00 00", m_hex)     # FP 0x0000 Standard
        self.assertIn("1B 28 4B 02 00 00 01", m_hex)     # ESC ( K Mono
        self.assertIn("1B 28 44 04 00 40 38 78 28", m_hex)  # 360x120
        self.assertIn("1B 69 00 01 02", m_hex)           # Black only
        self.assertNotIn("1B 69 02 01 02", m_hex)

        # 4. Banding chart + CLI dry-run + custom PPM image loading
        banding = er.generate_test_chart("banding", 120, 160)
        self.assertEqual(len(banding.rgb), 120 * 160 * 3)

        proc = subprocess.run(
            [
                sys.executable, str(ROOT / "epson_mac.py"),
                "print-test", "borderless",
                "--quality", "draft", "--paper", "4x6", "--media", "glossy",
                "--borderless", "--bleed", "max", "--quiet", "--dry-run",
            ],
            capture_output=True, text=True, cwd=ROOT, timeout=20,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr + proc.stdout)
        self.assertIn("Borderless (Max (5.0 mm))", proc.stdout)
        self.assertIn("ESC/P-2", proc.stdout)

        with tempfile.TemporaryDirectory() as td:
            ppm = Path(td) / "sample.ppm"
            ppm.write_bytes(b"P6\n4 4\n255\n" + bytes([255, 0, 0, 0, 255, 0, 0, 0, 255, 0, 0, 0] * 4))
            proc2 = subprocess.run(
                [
                    sys.executable, str(ROOT / "epson_mac.py"),
                    "print-image", str(ppm),
                    "--quality", "draft", "--paper", "4x6", "--borderless", "--dry-run",
                ],
                capture_output=True, text=True, cwd=ROOT, timeout=20,
            )
            self.assertEqual(proc2.returncode, 0, proc2.stderr + proc2.stdout)
            self.assertIn("sample.ppm", proc2.stdout)


if __name__ == "__main__":
    unittest.main()
