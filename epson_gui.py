"""Epson Printer Doctor: desktop/macOS GUI with full Android v1.2.0 feature parity.

Detect the printer, read live status/errors/ink/waste/counters/hardware IDs,
print multi-quality & borderless diagnostic charts or custom images, run
multi-level head cleaning, power cleaning, ink flush/charge, nozzle & color
test patterns, search all 458 Epson fatal error codes offline, inspect/backup
EEPROM, and send raw EPSON-CTRL commands.
"""
import datetime
import queue
import subprocess
import sys
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, ttk

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import epson_mac  # noqa: E402  (detection helpers, model list)
import escp2_raster as er  # noqa: E402
import printer_core  # noqa: E402
import printer_maintenance as pm  # noqa: E402

INK_COLOURS = {"Black": "#555555", "Cyan": "#00A9E0", "Magenta": "#D6248A",
               "Yellow": "#F5C400"}
WASTE_NAMES = {"main_waste": "Main pad", "borderless_waste": "Borderless pad",
               "third_waste": "Third pad", "first_waste": "First pad",
               "second_waste": "Second pad"}


class Bar(tk.Canvas):
    """A labelled horizontal level bar (ttk progress bars can't be coloured on macOS)."""

    def __init__(self, master, label, colour="#4a90d9", width=220):
        super().__init__(master, width=width + 200, height=22,
                         highlightthickness=0)
        self.label, self.colour, self.w = label, colour, width
        self._fg = "#222222"
        try:
            self.configure(bg="systemWindowBackgroundColor")
            self._fg = "systemTextColor"
        except tk.TclError:
            pass

    def set(self, pct, colour=None, note=""):
        self.delete("all")
        self.create_text(0, 11, text=self.label, anchor="w", font=("Helvetica", 11),
                         fill=self._fg)
        x0 = 105
        self.create_rectangle(x0, 4, x0 + self.w, 18, outline="#999", fill="#eee")
        if pct is not None:
            fill = max(0.0, min(100.0, float(pct)))
            self.create_rectangle(x0, 4, x0 + self.w * fill / 100, 18, width=0,
                                  fill=colour or self.colour)
            txt = f"{pct:.1f}%" + (f"  {note}" if note else "")
        else:
            txt = "n/a"
        self.create_text(x0 + self.w + 8, 11, text=txt, anchor="w",
                         font=("Helvetica", 11), fill=self._fg)


class App(tk.Tk):
    def __init__(self):
        super().__init__()
        self.title("Epson Printer Doctor")
        self.minsize(860, 740)
        self.q = queue.Queue()
        self.busy = False
        self.report = None
        self.last_eeprom_dump = None
        self.live_after_id = None

        epson_mac.ensure_pickle()
        self.models = sorted(epson_mac.all_models())

        self._build()
        self.after(100, self._poll)
        self.log("Ready. Click Detect, or pick a model and connection, then Read Printer.")

    # ------------------------------------------------------------- layout
    def _build(self):
        pad = dict(padx=10, pady=4)
        top = ttk.LabelFrame(self, text="Printer")
        top.pack(fill="x", **pad)

        ttk.Label(top, text="Model").grid(row=0, column=0, sticky="w", padx=6)
        self.model = ttk.Combobox(top, values=self.models, width=12)
        self.model.grid(row=0, column=1, sticky="w")
        self.model.bind("<<ComboboxSelected>>", lambda _e: self._refresh_model_cleaning_buttons())
        self.model.bind("<FocusOut>", lambda _e: self._refresh_model_cleaning_buttons())

        ttk.Label(top, text="Connection").grid(row=0, column=2, padx=(12, 4))
        self.conn = tk.StringVar(value="wifi")
        ttk.Radiobutton(top, text="Wi-Fi", variable=self.conn, value="wifi").grid(row=0, column=3)
        ttk.Radiobutton(top, text="USB", variable=self.conn, value="usb").grid(row=0, column=4)

        ttk.Label(top, text="IP address").grid(row=0, column=5, padx=(12, 4))
        self.ip = ttk.Entry(top, width=15)
        self.ip.grid(row=0, column=6)

        self.dry_run = tk.BooleanVar(value=False)
        ttk.Checkbutton(top, text="Dry run", variable=self.dry_run).grid(row=0, column=7, padx=(10, 4))

        self.live_monitor = tk.BooleanVar(value=False)
        ttk.Checkbutton(
            top, text="Live 3s", variable=self.live_monitor, command=self._toggle_live_monitor
        ).grid(row=0, column=8, padx=(4, 6))

        btns = ttk.Frame(top)
        btns.grid(row=1, column=0, columnspan=9, sticky="w", pady=(6, 4), padx=4)
        self.b_detect = ttk.Button(btns, text="Detect", command=self.detect)
        self.b_read = ttk.Button(btns, text="Read Printer", command=self.read)
        self.b_detect.pack(side="left")
        self.b_read.pack(side="left", padx=6)
        self.headline = ttk.Label(btns, text="", font=("Helvetica", 12, "bold"))
        self.headline.pack(side="left", padx=12)

        # status + error
        st = ttk.LabelFrame(self, text="Status and errors")
        st.pack(fill="x", **pad)
        self.v_status = tk.StringVar(value="–")
        self.v_error = tk.StringVar(value="–")
        self.v_warn = tk.StringVar(value="–")
        self.v_info = tk.StringVar(value="–")
        self.v_extra = tk.StringVar(value="–")
        for r, (lbl, var) in enumerate([
            ("Status", self.v_status),
            ("Current error", self.v_error),
            ("Warnings", self.v_warn),
            ("Firmware / serial", self.v_info),
            ("Head ID / details", self.v_extra),
        ]):
            ttk.Label(st, text=lbl).grid(row=r, column=0, sticky="w", padx=6)
            w = ttk.Label(st, textvariable=var, wraplength=660)
            w.grid(row=r, column=1, sticky="w")
            if lbl == "Current error":
                self.err_label = w

        levels = ttk.Frame(self)
        levels.pack(fill="x", **pad)
        inkf = ttk.LabelFrame(levels, text="Ink")
        inkf.pack(side="left", fill="both", expand=True, padx=(0, 5))
        self.ink_bars = {}
        for name, colour in INK_COLOURS.items():
            b = Bar(inkf, name, colour, width=140)
            b.pack(anchor="w", padx=6)
            b.set(None)
            self.ink_bars[name] = b
        wf = ttk.LabelFrame(levels, text="Waste ink pads")
        wf.pack(side="left", fill="both", expand=True, padx=(5, 0))
        self.waste_frame = wf

        # Tabs
        tabs = ttk.Notebook(self)
        tabs.pack(fill="both", expand=True, **pad)
        self.tabs = tabs

        self._build_print_test_tab(tabs)
        self._build_cleaning_tab(tabs)
        self.fatal = self._table(
            tabs, ("slot", "kind", "code", "meaning"),
            ("Log slot", "Type", "Code", "Meaning"), (220, 75, 80, 410)
        )
        tabs.add(self.fatal.master, text="Fatal error log")
        self._build_lookup_tab(tabs)
        self.counters = self._table(tabs, ("name", "value"), ("Counter / Info", "Value"), (430, 320))
        tabs.add(self.counters.master, text="Counters & info")
        self._build_debug_tab(tabs)

        act = ttk.Frame(self)
        act.pack(fill="x", padx=10, pady=(0, 10))
        self.b_reset = ttk.Button(act, text="Reset Waste Counters…", command=self.reset_waste)
        self.b_temp = ttk.Button(act, text="Temporary Reset…", command=self.temp_reset)
        self.b_save = ttk.Button(act, text="Save Report…", command=self.save_report)
        self.b_adv = ttk.Button(act, text="Advanced Tool", command=self.advanced)
        for b in (self.b_reset, self.b_temp, self.b_save):
            b.pack(side="left", padx=(0, 6))
        self.b_adv.pack(side="right")

        self._refresh_model_cleaning_buttons()
        self._update_lookup_table()

    def _build_print_test_tab(self, tabs):
        f = ttk.Frame(tabs, padding=8)
        tabs.add(f, text="Image & print test")

        # Row 1: Source chart or custom image file
        src_box = ttk.LabelFrame(f, text="Test Image / Diagnostic Chart")
        src_box.pack(fill="x", pady=(0, 6))
        r1 = ttk.Frame(src_box)
        r1.pack(fill="x", padx=6, pady=4)
        self.pt_source = tk.StringVar(value="cmyk")
        for key, lbl in (
            ("cmyk", "CMYK Gradients"),
            ("borderless", "Borderless Frame"),
            ("banding", "Banding & Align"),
            ("custom", "Custom Image"),
        ):
            ttk.Radiobutton(
                r1, text=lbl, variable=self.pt_source, value=key,
                command=self._update_print_test_summary,
            ).pack(side="left", padx=(0, 10))
        ttk.Button(r1, text="Choose Image…", command=self._pick_print_image).pack(side="left", padx=(6, 6))
        self.pt_image_path = tk.StringVar(value="")
        self.pt_image_lbl = ttk.Label(r1, text="(no file chosen)")
        self.pt_image_lbl.pack(side="left")

        # Row 2: Quality, Paper, Media, Direction
        opt_box = ttk.LabelFrame(f, text="Quality, Paper, Borderless & Printhead Options")
        opt_box.pack(fill="x", pady=(0, 6))
        g = ttk.Frame(opt_box)
        g.pack(fill="x", padx=6, pady=4)

        ttk.Label(g, text="Quality:").grid(row=0, column=0, sticky="w", padx=(0, 4), pady=2)
        self.pt_quality = tk.StringVar(value="normal")
        cb_q = ttk.Combobox(g, textvariable=self.pt_quality, state="readonly", width=10,
                            values=tuple(er.QUALITIES.keys()))
        cb_q.grid(row=0, column=1, sticky="w", padx=(0, 12))
        cb_q.bind("<<ComboboxSelected>>", lambda _e: self._update_print_test_summary())

        ttk.Label(g, text="Paper:").grid(row=0, column=2, sticky="w", padx=(0, 4))
        self.pt_paper = tk.StringVar(value="a4")
        cb_p = ttk.Combobox(g, textvariable=self.pt_paper, state="readonly", width=8,
                            values=tuple(er.PAPER_SIZES.keys()))
        cb_p.grid(row=0, column=3, sticky="w", padx=(0, 12))
        cb_p.bind("<<ComboboxSelected>>", lambda _e: self._update_print_test_summary())

        ttk.Label(g, text="Media:").grid(row=0, column=4, sticky="w", padx=(0, 4))
        self.pt_media = tk.StringVar(value="plain")
        cb_m = ttk.Combobox(g, textvariable=self.pt_media, state="readonly", width=8,
                            values=tuple(er.MEDIA_TYPES.keys()))
        cb_m.grid(row=0, column=5, sticky="w", padx=(0, 12))
        cb_m.bind("<<ComboboxSelected>>", lambda _e: self._update_print_test_summary())

        ttk.Label(g, text="Direction:").grid(row=0, column=6, sticky="w", padx=(0, 4))
        self.pt_dir = tk.StringVar(value="auto")
        cb_d = ttk.Combobox(g, textvariable=self.pt_dir, state="readonly", width=8,
                            values=tuple(er.DIRECTIONS.keys()))
        cb_d.grid(row=0, column=7, sticky="w")

        # Row 2b: Borderless, Bleed, Scale, Monochrome, Quiet
        self.pt_borderless = tk.BooleanVar(value=False)
        ttk.Checkbutton(
            g, text="Borderless (Full Bleed)", variable=self.pt_borderless,
            command=self._on_borderless_toggled,
        ).grid(row=1, column=0, columnspan=2, sticky="w", pady=(6, 2))

        ttk.Label(g, text="Bleed:").grid(row=1, column=2, sticky="w", padx=(0, 4), pady=(6, 2))
        self.pt_bleed = tk.StringVar(value="standard")
        cb_b = ttk.Combobox(g, textvariable=self.pt_bleed, state="readonly", width=10,
                            values=tuple(er.BLEED_EXPANSIONS.keys()))
        cb_b.grid(row=1, column=3, sticky="w", padx=(0, 12), pady=(6, 2))
        cb_b.bind("<<ComboboxSelected>>", lambda _e: self._update_print_test_summary())

        ttk.Label(g, text="Scale:").grid(row=1, column=4, sticky="w", padx=(0, 4), pady=(6, 2))
        self.pt_scale = tk.StringVar(value="fit")
        cb_s = ttk.Combobox(g, textvariable=self.pt_scale, state="readonly", width=8,
                            values=er.SCALE_MODES)
        cb_s.grid(row=1, column=5, sticky="w", padx=(0, 12), pady=(6, 2))

        self.pt_mono = tk.BooleanVar(value=False)
        ttk.Checkbutton(
            g, text="Monochrome", variable=self.pt_mono, command=self._update_print_test_summary
        ).grid(row=1, column=6, sticky="w", pady=(6, 2))

        self.pt_quiet = tk.BooleanVar(value=False)
        ttk.Checkbutton(
            g, text="Quiet mode", variable=self.pt_quiet, command=self._update_print_test_summary
        ).grid(row=1, column=7, sticky="w", pady=(6, 2))

        # Summary + Action buttons
        self.pt_summary = tk.StringVar(value="")
        ttk.Label(f, textvariable=self.pt_summary).pack(anchor="w", pady=(2, 6))

        act_row = ttk.Frame(f)
        act_row.pack(fill="x")
        ttk.Button(
            act_row, text="Print Image Test", command=lambda: self.run_image_print_test(save_only=False)
        ).pack(side="left", padx=(0, 8))
        ttk.Button(
            act_row, text="Save ESC/P-2 (.prn)…", command=lambda: self.run_image_print_test(save_only=True)
        ).pack(side="left")

        self._update_print_test_summary()

    def _on_borderless_toggled(self):
        if self.pt_borderless.get() and self.pt_scale.get() == "fit":
            self.pt_scale.set("fill")
        self._update_print_test_summary()

    def _pick_print_image(self):
        path = filedialog.askopenfilename(
            title="Select Image to Print",
            filetypes=[
                ("Images", "*.png *.jpg *.jpeg *.webp *.bmp *.ppm *.tif *.tiff *.gif"),
                ("All files", "*.*"),
            ],
        )
        if path:
            self.pt_image_path.set(path)
            self.pt_image_lbl.configure(text=Path(path).name)
            self.pt_source.set("custom")
            self._update_print_test_summary()

    def _collect_print_settings(self) -> er.PrintJobSettings:
        return er.PrintJobSettings(
            quality=self.pt_quality.get(),
            paper=self.pt_paper.get(),
            media=self.pt_media.get(),
            borderless=self.pt_borderless.get(),
            bleed=self.pt_bleed.get(),
            monochrome=self.pt_mono.get(),
            direction=self.pt_dir.get(),
            quiet=self.pt_quiet.get(),
            scale=self.pt_scale.get(),
        )

    def _update_print_test_summary(self):
        s = self._collect_print_settings()
        w_px, h_px = er.compute_target_size(s)
        q = er.QUALITIES[s.quality]
        p = er.PAPER_SIZES[s.paper]
        mode_str = f"Borderless ({er.BLEED_EXPANSIONS[s.bleed]['label']})" if s.borderless else f"Margin {int(s.margin_mm)}mm"
        color_str = "Mono (K)" if s.monochrome else "CMYK 2-bit VSD"
        self.pt_summary.set(
            f"Output: {w_px}x{h_px} px @ {q['h_dpi']}x{q['v_dpi']} DPI | {p['label']} | {mode_str} | {color_str}"
        )

    def run_image_print_test(self, save_only: bool = False):
        src_kind = self.pt_source.get()
        img_path = self.pt_image_path.get().strip()
        if src_kind == "custom" and not img_path:
            messagebox.showinfo("No Image Selected", "Click 'Choose Image…' first, or select a built-in test chart.")
            return

        out_path = None
        if save_only:
            out_path = filedialog.asksaveasfilename(
                defaultextension=".prn",
                initialfile=f"epson-{src_kind}-{self.pt_quality.get()}.prn",
            )
            if not out_path:
                return
            ip, usb = None, False
        else:
            try:
                _model, ip, usb = self.target()
            except ValueError as e:
                messagebox.showinfo("Epson Printer Doctor", str(e))
                return

        settings = self._collect_print_settings()
        dry = self.dry_run.get()
        pref = self.print_proto.get()
        job_label = f"Image Test ({Path(img_path).name})" if src_kind == "custom" else er.TEST_CHARTS[src_kind]

        def work():
            w_px, h_px = er.compute_target_size(settings)
            if src_kind == "custom":
                img = er.load_image_file(img_path)
                escp2 = er.encode_image(img, settings, already_resampled=False)
            else:
                img = er.generate_test_chart(src_kind, w_px, h_px)
                escp2 = er.encode_image(img, settings, already_resampled=True)
            summary = er.describe_settings(settings, len(escp2))
            if save_only and out_path:
                Path(out_path).write_bytes(escp2)
                msg = f"Saved {job_label} ESC/P-2 stream to {out_path} ({summary})."
                self.ui(self.log, msg)
                self.ui(messagebox.showinfo, "Saved ESC/P-2 Stream", msg)
                return
            if dry:
                msg = f"Dry run: {job_label} encoded cleanly ({summary})."
                self.ui(self.log, msg)
                self.ui(messagebox.showinfo, job_label, msg)
                return
            sent = pm.send_print_bytes(escp2, ip=ip, usb=usb, job_name=job_label, preference=pref)
            msg = f"{job_label} sent ({sent}).\n\nSettings: {summary}"
            self.ui(self.log, msg.replace("\n\n", " — "))
            self.ui(messagebox.showinfo, job_label, msg)

        self.run_bg(f"Rasterizing {job_label}", work)

    def _build_cleaning_tab(self, tabs):
        f = ttk.Frame(tabs, padding=8)
        tabs.add(f, text="Cleaning & tests")

        self.model_clean_frame = ttk.LabelFrame(f, text="Head Cleaning — Model Levels (Service Mode)")
        self.model_clean_frame.pack(fill="x", pady=(0, 6))

        uni = ttk.LabelFrame(f, text="Universal Head Cleaning & Power Cleaning (ESC/P-2)")
        uni.pack(fill="x", pady=(0, 6))
        row1 = ttk.Frame(uni)
        row1.pack(fill="x", padx=6, pady=4)
        ttk.Label(row1, text="Standard:").pack(side="left", padx=(0, 8))
        ttk.Button(row1, text="Clean All", command=lambda: self.escp2_clean(0, False, "Clean All")).pack(side="left", padx=3)
        ttk.Button(row1, text="Clean Black", command=lambda: self.escp2_clean(1, False, "Clean Black")).pack(side="left", padx=3)
        ttk.Button(row1, text="Clean Color", command=lambda: self.escp2_clean(2, False, "Clean Color")).pack(side="left", padx=3)

        row2 = ttk.Frame(uni)
        row2.pack(fill="x", padx=6, pady=(0, 4))
        ttk.Label(row2, text="Power Clean:").pack(side="left", padx=(0, 8))
        ttk.Button(row2, text="Power Clean All…", command=lambda: self.escp2_clean(0, True, "Power Clean All")).pack(side="left", padx=3)
        ttk.Button(row2, text="Power Clean Black…", command=lambda: self.escp2_clean(1, True, "Power Clean Black")).pack(side="left", padx=3)
        ttk.Button(row2, text="Power Clean Color…", command=lambda: self.escp2_clean(2, True, "Power Clean Color")).pack(side="left", padx=3)

        self.model_charge_frame = ttk.LabelFrame(f, text="Ink Flush / Initial Ink Charge")
        self.model_charge_frame.pack(fill="x", pady=(0, 6))

        tp = ttk.LabelFrame(f, text="Test Patterns & Paper Control")
        tp.pack(fill="x")
        trow = ttk.Frame(tp)
        trow.pack(fill="x", padx=6, pady=4)
        ttk.Button(trow, text="Nozzle Check", command=lambda: self.print_pattern("Nozzle Check", pm.nozzle_check_bytes(False))).pack(side="left", padx=3)
        ttk.Button(trow, text="Nozzle Check (Alt)", command=lambda: self.print_pattern("Nozzle Check (Alt)", pm.nozzle_check_bytes(True))).pack(side="left", padx=3)
        ttk.Button(trow, text="CMYK Color Test", command=lambda: self.print_pattern("CMYK Color Test", pm.color_test_pattern_bytes())).pack(side="left", padx=3)
        ttk.Button(trow, text="Eject Page", command=lambda: self.print_pattern("Paper Feed / Eject", pm.form_feed_bytes())).pack(side="left", padx=3)
        ttk.Button(trow, text="Reset Job", command=lambda: self.print_pattern("Reset Job State", pm.reset_job_state_bytes())).pack(side="left", padx=3)

    def _build_lookup_tab(self, tabs):
        f = ttk.Frame(tabs, padding=6)
        tabs.add(f, text="Error lookup")
        bar = ttk.Frame(f)
        bar.pack(fill="x", pady=(0, 6))
        ttk.Label(bar, text="Search code / keyword:").pack(side="left")
        self.lookup_q = tk.StringVar()
        ent = ttk.Entry(bar, textvariable=self.lookup_q, width=28)
        ent.pack(side="left", padx=6)
        ent.bind("<KeyRelease>", lambda _e: self._update_lookup_table())
        ttk.Label(bar, text="Category:").pack(side="left", padx=(8, 4))
        self.lookup_kind = tk.StringVar(value="All")
        cb = ttk.Combobox(
            bar, textvariable=self.lookup_kind, state="readonly", width=10,
            values=("All", "PRINTER", "SCANNER", "GENERAL", "BATTERY"),
        )
        cb.pack(side="left")
        cb.bind("<<ComboboxSelected>>", lambda _e: self._update_lookup_table())
        self.lookup_count = ttk.Label(bar, text="")
        self.lookup_count.pack(side="right")

        self.lookup_tree = self._table(
            f, ("kind", "code", "desc"),
            ("Category", "Code", "Description / Root Causes"), (90, 90, 600)
        )
        self.lookup_tree.master.pack(fill="both", expand=True)

    def _build_debug_tab(self, tabs):
        f = ttk.Frame(tabs, padding=6)
        tabs.add(f, text="Debug & log")

        opts = ttk.Frame(f)
        opts.pack(fill="x", pady=(0, 4))
        ttk.Label(opts, text="USB iface:").pack(side="left")
        self.usb_iface = tk.StringVar(value="auto")
        ttk.Combobox(opts, textvariable=self.usb_iface, state="readonly", width=6,
                     values=("auto", "0", "1", "2", "3")).pack(side="left", padx=(4, 12))
        ttk.Label(opts, text="Wi-Fi print proto:").pack(side="left")
        self.print_proto = tk.StringVar(value="auto")
        ttk.Combobox(opts, textvariable=self.print_proto, state="readonly", width=8,
                     values=("auto", "lpr", "raw9100")).pack(side="left", padx=(4, 12))

        # EEPROM row
        ee = ttk.Frame(f)
        ee.pack(fill="x", pady=2)
        ttk.Label(ee, text="EEPROM dump:").pack(side="left")
        self.ee_start = ttk.Entry(ee, width=8)
        self.ee_start.insert(0, "0x0000")
        self.ee_start.pack(side="left", padx=3)
        ttk.Label(ee, text="to").pack(side="left")
        self.ee_end = ttk.Entry(ee, width=8)
        self.ee_end.insert(0, "0x003F")
        self.ee_end.pack(side="left", padx=3)
        ttk.Button(ee, text="Read", command=self.dump_eeprom).pack(side="left", padx=3)
        ttk.Button(ee, text="Save Backup…", command=self.save_eeprom_backup).pack(side="left", padx=3)

        ttk.Label(ee, text="  Write addr:").pack(side="left")
        self.ee_waddr = ttk.Entry(ee, width=8)
        self.ee_waddr.insert(0, "0x0030")
        self.ee_waddr.pack(side="left", padx=2)
        ttk.Label(ee, text="val:").pack(side="left")
        self.ee_wval = ttk.Entry(ee, width=6)
        self.ee_wval.insert(0, "0x00")
        self.ee_wval.pack(side="left", padx=2)
        ttk.Button(ee, text="Write…", command=self.write_eeprom_byte).pack(side="left", padx=3)

        # Raw EPSON-CTRL + Test Key row
        rawr = ttk.Frame(f)
        rawr.pack(fill="x", pady=2)
        ttk.Label(rawr, text="Raw EPSON-CTRL:").pack(side="left")
        self.raw_cmd = ttk.Entry(rawr, width=4)
        self.raw_cmd.insert(0, "st")
        self.raw_cmd.pack(side="left", padx=3)
        self.raw_payload = ttk.Entry(rawr, width=14)
        self.raw_payload.insert(0, "01")
        self.raw_payload.pack(side="left", padx=3)
        ttk.Button(rawr, text="Send", command=self.send_raw_ctrl).pack(side="left", padx=3)

        ttk.Label(rawr, text="  Test read key:").pack(side="left")
        self.test_key_ent = ttk.Entry(rawr, width=8)
        self.test_key_ent.insert(0, "4A 36")
        self.test_key_ent.pack(side="left", padx=3)
        ttk.Button(rawr, text="Test Key", command=self.test_read_key).pack(side="left", padx=3)

        self.logbox = tk.Text(f, height=11, font=("Menlo", 11), state="disabled")
        self.logbox.pack(fill="both", expand=True, pady=(4, 0))

    def _refresh_model_cleaning_buttons(self):
        model = self.model.get().strip()
        canon = epson_mac.canonical_model(model) or model
        for frame in (self.model_clean_frame, self.model_charge_frame):
            for w in frame.winfo_children():
                w.destroy()

        cleanings = pm.model_cleanings(canon)
        row = ttk.Frame(self.model_clean_frame)
        row.pack(fill="x", padx=6, pady=4)
        if cleanings:
            for op in cleanings:
                ttk.Button(
                    row, text=op["name"],
                    command=lambda o=op: self.run_service_op(o, confirm_heavy=False),
                ).pack(side="left", padx=3)
        else:
            ttk.Label(row, text="Pick a model to show its service-mode cleaning levels, or use Universal ESC/P-2 below.").pack(side="left")

        chargings = pm.model_chargings(canon)
        crow = ttk.Frame(self.model_charge_frame)
        crow.pack(fill="x", padx=6, pady=4)
        if chargings:
            for op in chargings:
                ttk.Button(
                    crow, text=f"{op['name']} / Ink Flush…",
                    command=lambda o=op: self.run_service_op(o, confirm_heavy=True),
                ).pack(side="left", padx=3)
        else:
            ttk.Button(
                crow, text="Heavy Ink Flush (ESC/P-2 Power Clean)…",
                command=lambda: self.escp2_clean(0, True, "Heavy Ink Flush"),
            ).pack(side="left", padx=3)

    def _update_lookup_table(self):
        q = self.lookup_q.get()
        k = self.lookup_kind.get()
        hits = pm.search_fatal_catalog(q, kind_filter=None if k == "All" else k)
        self.lookup_tree.delete(*self.lookup_tree.get_children())
        for kind, code, desc in hits[:200]:
            self.lookup_tree.insert("", "end", values=(kind, code, desc))
        self.lookup_count.configure(text=f"{len(hits)} match(es)")

    def _table(self, master, cols, heads, widths):
        f = ttk.Frame(master)
        t = ttk.Treeview(f, columns=cols, show="headings", height=8)
        for c, h, w in zip(cols, heads, widths):
            t.heading(c, text=h)
            t.column(c, width=w, anchor="w")
        sb = ttk.Scrollbar(f, orient="vertical", command=t.yview)
        t.configure(yscrollcommand=sb.set)
        t.pack(side="left", fill="both", expand=True)
        sb.pack(side="right", fill="y")
        t.tag_configure("bad", foreground="#c0392b")
        return t

    # ------------------------------------------------------------- helpers
    def log(self, msg):
        self.logbox.configure(state="normal")
        self.logbox.insert("end", datetime.datetime.now().strftime("%H:%M:%S  ") + msg + "\n")
        self.logbox.see("end")
        self.logbox.configure(state="disabled")

    def _poll(self):
        try:
            while True:
                fn, args = self.q.get_nowait()
                fn(*args)
        except queue.Empty:
            pass
        self.after(100, self._poll)

    def ui(self, fn, *args):
        """Run fn on the Tk thread."""
        self.q.put((fn, args))

    def _usb_iface_arg(self):
        v = self.usb_iface.get()
        return None if v == "auto" else int(v)

    def run_bg(self, title, work):
        if self.busy:
            return
        self.busy = True
        self.headline.configure(text=title + "…")
        for b in (self.b_detect, self.b_read, self.b_reset, self.b_temp):
            b.state(["disabled"])
        try:
            self.configure(cursor="watch")
        except tk.TclError:
            pass

        def wrapper():
            try:
                work()
            except Exception as e:
                self.ui(self.log, f"Error: {e}")
                self.ui(messagebox.showerror, "Epson Printer Doctor", str(e))
            finally:
                self.ui(self._done)
        threading.Thread(target=wrapper, daemon=True).start()

    def _done(self):
        self.busy = False
        self.configure(cursor="")
        for b in (self.b_detect, self.b_read, self.b_reset, self.b_temp):
            b.state(["!disabled"])
        if self.headline.cget("text").endswith("…"):
            self.headline.configure(text="")

    def target(self, require_model=True):
        model = epson_mac.canonical_model(self.model.get().strip()) or self.model.get().strip().upper()
        usb = self.conn.get() == "usb"
        ip = self.ip.get().strip()
        if require_model:
            if not model:
                raise ValueError("Pick the printer model first (or click Detect).")
            if model not in self.models:
                raise ValueError(f"Model {model} is not in the supported list.")
        if not usb and not ip:
            raise ValueError("Enter the printer's IP address, choose USB, or click Detect.")
        return model, ip, usb

    # ------------------------------------------------------------- live 3s monitor
    def _toggle_live_monitor(self):
        if self.live_monitor.get():
            self.log("Live 3s status monitor started.")
            self._schedule_live_poll()
        else:
            if self.live_after_id:
                self.after_cancel(self.live_after_id)
                self.live_after_id = None
            self.log("Live status monitor stopped.")

    def _schedule_live_poll(self):
        if not self.live_monitor.get():
            return
        if not self.busy:
            try:
                model, ip, usb = self.target()
                iface = self._usb_iface_arg()

                def poll_once():
                    try:
                        with printer_core.open_printer(model, ip, usb, interface=iface) as p:
                            st = printer_core.read_errors(p)
                        self.ui(self._apply_live_status, st)
                    except Exception as exc:
                        self.ui(self.log, f"Live poll error: {exc}")
                threading.Thread(target=poll_once, daemon=True).start()
            except ValueError:
                pass
        self.live_after_id = self.after(3000, self._schedule_live_poll)

    def _apply_live_status(self, st):
        if st.get("status"):
            self.v_status.set(st["status"])
            self.headline.configure(text=f"Live: {st['status']}" + (f" — {st['error']}" if st.get("error") else ""))
        err = st.get("error")
        self.v_error.set(err or "none")
        self.err_label.configure(foreground="#c0392b" if err else "#1e8449")
        self.v_warn.set("; ".join(st.get("warnings") or []) or "none")
        inks = {i[3] if i[3] in INK_COLOURS else i[2]: i[4] for i in st.get("ink_level") or []}
        for name, bar in self.ink_bars.items():
            if name in inks:
                v = inks[name]
                bar.set(v, colour=None, note="LOW" if v < 15 else "")

    # ------------------------------------------------------------- actions
    def detect(self):
        def work():
            self.ui(self.log, "Looking for Epson printers on USB…")
            devs = epson_mac.usb_epson_devices()
            if devs:
                self.ui(self.conn.set, "usb")
                model = epson_mac.usb_model()
                self.ui(self.log, f"Found EPSON {devs[0]} on USB" +
                        (f" → model {model}" if model else " (pick the model by hand)"))
                if model:
                    self.ui(self.model.set, model)
                    self.ui(self._refresh_model_cleaning_buttons)
                self.ui(self.headline.configure,
                        {"text": f"Found {model or devs[0]} on USB"})
                return
            self.ui(self.log, "Checking printers known to macOS…")
            for name, uri in epson_mac.cups_printers():
                cand = epson_mac.resolve_bonjour(uri) if uri.startswith("dnssd://") else None
                if not cand:
                    import re
                    m = re.match(r"\w+://([\d.]+)", uri)
                    cand = m.group(1) if m else None
                if cand and epson_mac.snmp_name(cand):
                    self._found(cand, epson_mac.canonical_model(name.replace("_", " ")), name)
                    return
            self.ui(self.log, "Scanning the local network (takes a few seconds)…")
            for p in epson_mac.scan_network():
                if "EPSON" in (p.get("name") or "").upper():
                    self._found(p["ip"], epson_mac.canonical_model(p["name"]), p["name"])
                    return
            self.ui(self.log, "No Epson printer found. Is it on, and on the same Wi-Fi or plugged in by USB?")
            self.ui(self.headline.configure, {"text": "No printer found"})
        self.run_bg("Detecting", work)

    def _found(self, ip, model, name):
        self.ui(self.conn.set, "wifi")
        self.ui(self.ip.delete, 0, "end")
        self.ui(self.ip.insert, 0, ip)
        if model:
            self.ui(self.model.set, model)
            self.ui(self._refresh_model_cleaning_buttons)
        self.ui(self.log, f"Found {name} at {ip}" + (f" → model {model}" if model else
                                                      " (pick the model by hand)"))
        self.ui(self.headline.configure, {"text": f"Found at {ip}"})

    def read(self):
        try:
            model, ip, usb = self.target()
        except ValueError as e:
            messagebox.showinfo("Epson Printer Doctor", str(e))
            return
        iface = self._usb_iface_arg()

        def work():
            if usb:
                for b in epson_mac.usb_blockers():
                    self.ui(self.log, "⚠ " + epson_mac.USB_BLOCKER_HINT.format(b))
            self.ui(self.log, f"Reading {model} via {'USB' if usb else ip}…")
            with printer_core.open_printer(model, ip, usb, interface=iface) as p:
                rep = printer_core.read_report(p)
            rep["model"], rep["via"] = model, ("USB" if usb else ip)
            rep["time"] = datetime.datetime.now().strftime("%Y-%m-%d %H:%M")
            self.ui(self.show, rep)
        self.run_bg("Reading", work)

    def show(self, rep):
        self.report = rep
        self.v_status.set(rep.get("status") or "no answer")
        err = rep.get("error")
        self.v_error.set(err or "none")
        self.err_label.configure(foreground="#c0392b" if err else "#1e8449")
        self.v_warn.set("; ".join(rep.get("warnings") or []) or "none")
        self.v_info.set(f"{rep.get('firmware') or '?'}   /   {rep.get('serial') or '?'}")

        extras = []
        if rep.get("head_id"):
            extras.append(f"Head ID: {rep['head_id']}")
        if rep.get("power_off_timer"):
            extras.append(f"Off timer: {rep['power_off_timer']}")
        if rep.get("paper_jam"):
            extras.append(f"Paper: {rep['paper_jam']}")
        if rep.get("temperature"):
            extras.append(f"Temp: {rep['temperature']}")
        if rep.get("cartridges"):
            extras.append("Cartridges: " + ", ".join(rep["cartridges"]))
        self.v_extra.set("  |  ".join(extras) if extras else "–")

        inks = {i[3] if i[3] in INK_COLOURS else i[2]: i[4] for i in rep.get("ink_level") or []}
        for name, bar in self.ink_bars.items():
            v = inks.get(name)
            bar.set(v, colour=None, note="LOW" if v is not None and v < 15 else "")

        for w in self.waste_frame.winfo_children():
            w.destroy()
        waste = rep.get("waste")
        if waste:
            for k, v in waste.items():
                b = Bar(self.waste_frame, WASTE_NAMES.get(k, k), width=140)
                b.pack(anchor="w", padx=6)
                colour = "#c0392b" if v >= 100 else "#e67e22" if v >= 85 else "#27ae60"
                b.set(v, colour, "FULL" if v >= 100 else "")
        else:
            ttk.Label(self.waste_frame, text="Not readable (try USB)").pack(anchor="w", padx=6)

        self.fatal.delete(*self.fatal.get_children())
        if not rep.get("fatal_supported"):
            self.fatal.insert("", "end", values=("Not defined for this model", "", "", ""))
        for kind, name, code, meaning in rep.get("fatal") or []:
            tag = () if meaning == "no error recorded" else ("bad",)
            self.fatal.insert("", "end", values=(name, kind.upper(), code, meaning), tags=tag)

        self.counters.delete(*self.counters.get_children())
        for k, v in (rep.get("counters") or {}).items():
            self.counters.insert("", "end", values=(k, v))
        for k, v in (rep.get("paper_counts") or {}).items():
            self.counters.insert("", "end", values=(f"Paper count ({k})", v))
        for k, v in (rep.get("device_id") or {}).items():
            self.counters.insert("", "end", values=(f"Device ID: {k}", v))
        for k, v in (rep.get("snmp_info") or {}).items():
            self.counters.insert("", "end", values=(f"Network: {k}", v))

        for pr in rep.get("problems") or []:
            self.log("⚠ " + pr)
        bad = [f for f in rep.get("fatal") or [] if f[3] != "no error recorded"]
        summary = "Error: " + err if err else (f"{len(bad)} fatal code(s) logged" if bad else "No errors")
        self.headline.configure(text=summary)
        self.log(f"Read complete: {summary}.")

    # ------------------------------------------------------------- maintenance actions
    def run_service_op(self, op, confirm_heavy=False):
        try:
            model, ip, usb = self.target()
        except ValueError as e:
            messagebox.showinfo("Epson Printer Doctor", str(e))
            return
        dry = self.dry_run.get()
        if confirm_heavy and not dry:
            if not messagebox.askyesno(
                f"Start {op['name']}?",
                f"{op['name']} / Ink Flush performs a heavy purge through the ink lines and printhead.\n\n"
                "It consumes significant ink and increases the waste ink pad counter.\n"
                "Make sure all ink tanks are well-filled before continuing.",
                icon="warning",
            ):
                return
        proto = self.print_proto.get()
        iface = self._usb_iface_arg()

        def work():
            ok, msg = printer_core.run_model_maintenance_op(
                model, ip, usb, op, dry_run=dry, print_pref=proto, interface=iface,
            )
            self.ui(self.log, msg)
            self.ui(messagebox.showinfo if ok else messagebox.showwarning, op["name"], msg)
        self.run_bg(op["name"], work)

    def escp2_clean(self, group, power_clean, label):
        try:
            _model, ip, usb = self.target(require_model=False)
        except ValueError as e:
            messagebox.showinfo("Epson Printer Doctor", str(e))
            return
        dry = self.dry_run.get()
        if power_clean and not dry:
            if not messagebox.askyesno(
                f"Start {label}?",
                f"{label} uses significantly more ink than standard head cleaning and fills the "
                "waste ink pad faster.\n\nEnsure ink tanks are at least 1/3 full. Continue?",
                icon="warning",
            ):
                return
        proto = self.print_proto.get()

        def work():
            ok, msg = printer_core.run_escp2_cleaning(
                ip=ip, usb=usb, group_index=group, power_clean=power_clean,
                label=label, dry_run=dry, print_pref=proto,
            )
            self.ui(self.log, msg)
            self.ui(messagebox.showinfo if ok else messagebox.showwarning, label, msg)
        self.run_bg(label, work)

    def print_pattern(self, label, data):
        try:
            _model, ip, usb = self.target(require_model=False)
        except ValueError as e:
            messagebox.showinfo("Epson Printer Doctor", str(e))
            return
        dry = self.dry_run.get()
        proto = self.print_proto.get()

        def work():
            ok, msg = printer_core.run_print_job(
                ip=ip, usb=usb, data=data, label=label, dry_run=dry, print_pref=proto,
            )
            self.ui(self.log, msg)
            self.ui(messagebox.showinfo if ok else messagebox.showwarning, label, msg)
        self.run_bg(label, work)

    # ------------------------------------------------------------- debug actions
    def dump_eeprom(self):
        try:
            model, ip, usb = self.target()
        except ValueError as e:
            messagebox.showinfo("Epson Printer Doctor", str(e))
            return
        start = pm.parse_hex_or_dec(self.ee_start.get())
        end = pm.parse_hex_or_dec(self.ee_end.get())
        if start is None or end is None or not (0 <= start <= end <= 0xFFFF):
            messagebox.showinfo("Invalid range", "Enter valid EEPROM addresses between 0x0000 and 0xFFFF.")
            return
        if end - start > 511:
            messagebox.showinfo("Range too large", "Limit each dump to 512 bytes (e.g. 0x0000 to 0x01FF).")
            return
        iface = self._usb_iface_arg()

        def work():
            with printer_core.open_printer(model, ip, usb, interface=iface) as p:
                dump = printer_core.dump_eeprom_range(p, start, end)
            lines = [f"EEPROM {model} 0x{start:04X}..0x{end:04X}:"]
            for addr in range(start, end + 1, 8):
                row = [dump.get(a) for a in range(addr, min(addr + 8, end + 1))]
                hx = " ".join(f"{v:02X}" if v is not None else "--" for v in row)
                asc = "".join(chr(v) if v is not None and 32 <= v <= 126 else "." for v in row)
                lines.append(f"  {addr:04X}: {hx:<23} | {asc}")
            text = "\n".join(lines)
            self.last_eeprom_dump = (model, start, end, text)
            self.ui(self.log, text)
        self.run_bg("Dumping EEPROM", work)

    def save_eeprom_backup(self):
        if not self.last_eeprom_dump:
            messagebox.showinfo("EEPROM Backup", "Run an EEPROM Read first.")
            return
        model, start, end, text = self.last_eeprom_dump
        path = filedialog.asksaveasfilename(
            defaultextension=".txt",
            initialfile=f"{model}-eeprom-{start:04X}_{end:04X}.txt",
        )
        if path:
            Path(path).write_text(text + "\n", encoding="utf-8")
            self.log(f"EEPROM backup saved to {path}")

    def write_eeprom_byte(self):
        try:
            model, ip, usb = self.target()
        except ValueError as e:
            messagebox.showinfo("Epson Printer Doctor", str(e))
            return
        addr = pm.parse_hex_or_dec(self.ee_waddr.get())
        val = pm.parse_hex_or_dec(self.ee_wval.get())
        if addr is None or val is None or not (0 <= addr <= 0xFFFF and 0 <= val <= 0xFF):
            messagebox.showinfo("Invalid input", "Address must be 0x0000..0xFFFF and value 0x00..0xFF.")
            return
        dry = self.dry_run.get()
        if not dry and not messagebox.askyesno(
            "Write Raw EEPROM Byte?",
            f"Write 0x{val:02X} to EEPROM address 0x{addr:04X} on {model}?\n\n"
            "Writing the wrong address can break calibration. Every write is read back to verify.",
            icon="warning",
        ):
            return
        iface = self._usb_iface_arg()

        def work():
            with printer_core.open_printer(model, ip, usb, interface=iface) as p:
                if dry:
                    p.dry_run = True
                ok = p.write_eeprom(addr, val, label="gui_eeprom_write")
            msg = (
                f"{'Dry-run verified' if dry else 'Wrote and verified'} 0x{val:02X} at 0x{addr:04X}."
                if ok else f"EEPROM write at 0x{addr:04X} failed or did not commit."
            )
            self.ui(self.log, msg)
            self.ui(messagebox.showinfo if ok else messagebox.showwarning, "EEPROM Write", msg)
        self.run_bg("Writing EEPROM", work)

    def test_read_key(self):
        try:
            model, ip, usb = self.target()
        except ValueError as e:
            messagebox.showinfo("Epson Printer Doctor", str(e))
            return
        kb = pm.parse_hex_bytes(self.test_key_ent.get())
        if kb is None or len(kb) != 2:
            messagebox.showinfo("Invalid Read Key", "Enter 2 hex bytes separated by space (e.g. 4A 36).")
            return
        iface = self._usb_iface_arg()

        def work():
            with printer_core.open_printer(model, ip, usb, interface=iface) as p:
                v = printer_core.test_read_key(p, kb[0], kb[1], 0x0000)
            msg = (
                f"Read key [{kb[0]:02X} {kb[1]:02X}] VALID! EEPROM[0x0000] = 0x{v:02X}."
                if v is not None else f"Read key [{kb[0]:02X} {kb[1]:02X}] rejected or EEPROM locked."
            )
            self.ui(self.log, msg)
            self.ui(messagebox.showinfo, "Read Key Test", msg)
        self.run_bg("Testing read key", work)

    def send_raw_ctrl(self):
        try:
            model, ip, usb = self.target()
        except ValueError as e:
            messagebox.showinfo("Epson Printer Doctor", str(e))
            return
        cmd = self.raw_cmd.get().strip()
        if len(cmd) != 2:
            messagebox.showinfo("Invalid command", "Command must be 2 ASCII characters (e.g. st, vi, di, ia, ot).")
            return
        payload = pm.parse_hex_bytes(self.raw_payload.get())
        if payload is None:
            messagebox.showinfo("Invalid payload", "Enter space-separated hex bytes (e.g. 01 or 01 01).")
            return
        iface = self._usb_iface_arg()

        def work():
            with printer_core.open_printer(model, ip, usb, interface=iface) as p:
                reply = printer_core.send_raw_epson_ctrl(p, cmd, payload)
            if reply is None:
                self.ui(self.log, f"Raw '{cmd}' -> (no reply)")
            else:
                asc = "".join(chr(x) if 32 <= x <= 126 else "." for x in reply)
                self.ui(self.log, f"Raw '{cmd}' ({len(reply)}B):\n  HEX:   {reply.hex(' ').upper()}\n  ASCII: {asc}")
        self.run_bg(f"Sending '{cmd}'", work)

    # ------------------------------------------------------------- waste resets & report
    def _confirm_reset(self, what):
        return messagebox.askyesno(
            "Reset waste ink counters?",
            f"{what}\n\nOnly do this after replacing the waste ink pad or fitting an "
            "external waste ink tank. Otherwise ink can overflow inside the printer.\n\nContinue?",
            icon="warning",
        )

    def reset_waste(self):
        try:
            model, ip, usb = self.target()
        except ValueError as e:
            messagebox.showinfo("Epson Printer Doctor", str(e))
            return
        dry = self.dry_run.get()
        if not dry and not self._confirm_reset(
            f"This writes the waste ink counters in the {model}'s EEPROM back to 0%."
        ):
            return
        iface = self._usb_iface_arg()

        def work():
            with printer_core.open_printer(model, ip, usb, interface=iface) as p:
                ok = p.reset_waste_ink_levels(dry_run=dry)
            msg = (
                ("Dry-run waste reset OK." if dry else "Waste counters reset. Turn the printer off and on again.")
                if ok else "The printer did not accept the reset. On newer firmware use USB, or try Temporary Reset."
            )
            self.ui(self.log, msg)
            self.ui(messagebox.showinfo if ok else messagebox.showwarning, "Reset waste counters", msg)
        self.run_bg("Resetting", work)

    def temp_reset(self):
        try:
            model, ip, usb = self.target()
        except ValueError as e:
            messagebox.showinfo("Epson Printer Doctor", str(e))
            return
        dry = self.dry_run.get()
        if not dry and not self._confirm_reset(
            "This sends Epson's temporary waste reset command. It lets the printer work again "
            "for a limited time without changing the EEPROM."
        ):
            return
        iface = self._usb_iface_arg()

        def work():
            with printer_core.open_printer(model, ip, usb, interface=iface) as p:
                ok = p.temporary_reset_waste(dry_run=dry)
            msg = (
                ("Dry-run temporary reset OK." if dry else "Temporary reset accepted. Turn the printer off and on again.")
                if ok else "The printer did not confirm the temporary reset."
            )
            self.ui(self.log, msg)
            self.ui(messagebox.showinfo if ok else messagebox.showwarning, "Temporary reset", msg)
        self.run_bg("Resetting", work)

    def save_report(self):
        rep = self.report
        if not rep:
            messagebox.showinfo("Epson Printer Doctor", "Read the printer first.")
            return
        path = filedialog.asksaveasfilename(
            defaultextension=".txt",
            initialfile=f"{rep['model']}-report-{rep['time'].replace(':', '').replace(' ', '_')}.txt",
        )
        if not path:
            return
        lines = [
            f"Epson Printer Doctor report — {rep['model']} via {rep['via']} — {rep['time']}",
            f"Firmware: {rep.get('firmware')}   Serial: {rep.get('serial')}",
        ]
        if rep.get("head_id"):
            lines.append(f"Printhead ID: {rep['head_id']}")
        if rep.get("power_off_timer"):
            lines.append(f"Power-off timer: {rep['power_off_timer']}")
        if rep.get("cartridges"):
            lines.append("Cartridges: " + ", ".join(rep["cartridges"]))
        lines += ["", printer_core.format_errors(rep), "", "Ink:"]
        for i in rep.get("ink_level") or []:
            lines.append(f"  {i[3]}: {i[4]}%")
        lines.append("Waste ink pads:")
        for k, v in (rep.get("waste") or {}).items():
            lines.append(f"  {WASTE_NAMES.get(k, k)}: {v}%")
        lines.append("Counters:")
        for k, v in (rep.get("counters") or {}).items():
            lines.append(f"  {k}: {v}")
        if rep.get("device_id"):
            lines.append("Device ID:")
            for k, v in rep["device_id"].items():
                lines.append(f"  {k}: {v}")
        if rep.get("snmp_info"):
            lines.append("Network / SNMP Info:")
            for k, v in rep["snmp_info"].items():
                lines.append(f"  {k}: {v}")
        Path(path).write_text("\n".join(lines) + "\n", encoding="utf-8")
        self.log(f"Report saved to {path}")

    def advanced(self):
        subprocess.Popen([sys.executable, str(HERE / "run_upstream.py"), "ui.py", "-P",
                          str(epson_mac.PICKLE)], cwd=HERE)


if __name__ == "__main__":
    App().mainloop()
