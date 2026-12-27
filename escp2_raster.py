"""Epson ESC/P-2 raster image encoder & diagnostic test-chart generator.

Desktop Python companion to Android's `Escp2RasterEncoder.kt` and `TestChartGenerator.kt`,
maintaining exact protocol and feature parity:

  - 4 quality presets: Draft (360x120), Normal (360x180), High (360x360), Best Photo (720x360)
  - Borderless printing (`US 00 02`, `FP 0xFFB0`, bleed expansion `min`/`standard`/`max`,
    negative `ESC ( c` top margin & expanded `ESC ( S` paper size)
  - Paper sizes: A4, Letter, 4x6 Photo, 5x7 Photo, A5, Legal (`MI` + `ESC ( C`/`ESC ( S`)
  - Media types: Plain, Matte, Glossy (`MI`)
  - Print direction (`ESC U`: Auto, Bi-di, Uni-di), Monochrome (`ESC ( K`), Quiet mode (`US 05`)
  - Image scaling: Fit, Fill/Crop, Stretch (with non-square printer DPI compensation)
  - 3 built-in diagnostic charts: CMYK Gradients, Borderless Bleed Frame, Banding & Alignment
  - Custom image loading via Pillow (PNG/JPEG/WebP/TIFF/GIF) with pure-Python BMP/PPM fallback
  - GCR/UCR CMYK separation, 4-level (2-bit VSD) dithering, and Epson PackBits RLE (`ESC i`)
"""
from __future__ import annotations

import datetime
import math
import struct
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import printer_maintenance as pm

BASE_UNIT = 1440
RASTER_BASE = 14400
BAND_HEIGHT = 48

CH_BLACK = 0x00
CH_MAGENTA = 0x01
CH_CYAN = 0x02
CH_YELLOW = 0x04

# Quality presets matching Escp2RasterEncoder.kt
QUALITIES: Dict[str, dict] = {
    "draft": {
        "label": "Draft (360x120)",
        "h_dpi": 360,
        "v_dpi": 120,
        "method_id": 0x11,   # fast_eco
        "dot_size_id": 0x10, # economy
        "economy_fast": True,
    },
    "normal": {
        "label": "Normal (360x180)",
        "h_dpi": 360,
        "v_dpi": 180,
        "method_id": 0x21,   # normal
        "dot_size_id": 0x11, # VSD1
        "economy_fast": False,
    },
    "high": {
        "label": "High (360x360)",
        "h_dpi": 360,
        "v_dpi": 360,
        "method_id": 0x12,   # fine
        "dot_size_id": 0x12, # VSD2
        "economy_fast": False,
    },
    "best": {
        "label": "Best Photo (720x360)",
        "h_dpi": 720,
        "v_dpi": 360,
        "method_id": 0x13,   # super fine
        "dot_size_id": 0x13, # VSD3
        "economy_fast": False,
    },
}

PAPER_SIZES: Dict[str, dict] = {
    "a4":     {"label": "A4 (210x297 mm)",      "w_mm": 210.0, "h_mm": 297.0, "mi_code": 0},
    "letter": {"label": "Letter (8.5x11 in)",   "w_mm": 215.9, "h_mm": 279.4, "mi_code": 1},
    "4x6":    {"label": "4x6 Photo (102x152 mm)", "w_mm": 101.6, "h_mm": 152.4, "mi_code": 10},
    "5x7":    {"label": "5x7 Photo (127x178 mm)", "w_mm": 127.0, "h_mm": 177.8, "mi_code": 11},
    "a5":     {"label": "A5 (148x210 mm)",      "w_mm": 148.0, "h_mm": 210.0, "mi_code": 3},
    "legal":  {"label": "Legal (8.5x14 in)",    "w_mm": 215.9, "h_mm": 355.6, "mi_code": 2},
}

MEDIA_TYPES: Dict[str, dict] = {
    "plain":  {"label": "Plain Paper",    "mi_code": 0x00},
    "matte":  {"label": "Matte / Inkjet", "mi_code": 0x01},
    "glossy": {"label": "Glossy Photo",   "mi_code": 0x02},
}

DIRECTIONS: Dict[str, dict] = {
    "auto":  {"label": "Auto",                   "esc_u": 0x02},
    "bidi":  {"label": "Bi-directional (Fast)",  "esc_u": 0x00},
    "unidi": {"label": "Uni-directional (Sharp)", "esc_u": 0x01},
}

BLEED_EXPANSIONS: Dict[str, dict] = {
    "min":      {"label": "Min (1.5 mm)",      "bleed_mm": 1.5},
    "standard": {"label": "Standard (3.0 mm)", "bleed_mm": 3.0},
    "max":      {"label": "Max (5.0 mm)",      "bleed_mm": 5.0},
}

SCALE_MODES = ("fit", "fill", "stretch")

TEST_CHARTS: Dict[str, str] = {
    "cmyk":       "CMYK Gradients & Swatches",
    "borderless": "Borderless & Margin Frame",
    "banding":    "Banding & Alignment Grid",
}


@dataclass
class PrintJobSettings:
    quality: str = "normal"
    paper: str = "a4"
    media: str = "plain"
    borderless: bool = False
    bleed: str = "standard"
    monochrome: bool = False
    direction: str = "auto"
    quiet: bool = False
    scale: str = "fit"
    margin_mm: float = 6.0

    def validate(self) -> None:
        if self.quality not in QUALITIES:
            raise ValueError(f"Unknown quality '{self.quality}'. Choose: {', '.join(QUALITIES)}")
        if self.paper not in PAPER_SIZES:
            raise ValueError(f"Unknown paper '{self.paper}'. Choose: {', '.join(PAPER_SIZES)}")
        if self.media not in MEDIA_TYPES:
            raise ValueError(f"Unknown media '{self.media}'. Choose: {', '.join(MEDIA_TYPES)}")
        if self.bleed not in BLEED_EXPANSIONS:
            raise ValueError(f"Unknown bleed '{self.bleed}'. Choose: {', '.join(BLEED_EXPANSIONS)}")
        if self.direction not in DIRECTIONS:
            raise ValueError(f"Unknown direction '{self.direction}'. Choose: {', '.join(DIRECTIONS)}")
        if self.scale not in SCALE_MODES:
            raise ValueError(f"Unknown scale '{self.scale}'. Choose: {', '.join(SCALE_MODES)}")


class RgbImage:
    """Packed 24-bit RGB image (`width * height * 3` bytes, row-major)."""

    def __init__(self, width: int, height: int, rgb: bytearray):
        if width <= 0 or height <= 0:
            raise ValueError("Image dimensions must be positive")
        if len(rgb) != width * height * 3:
            raise ValueError(f"RGB buffer size mismatch: got {len(rgb)}, expected {width * height * 3}")
        self.width = width
        self.height = height
        self.rgb = rgb


def compute_target_size(settings: PrintJobSettings) -> Tuple[int, int]:
    """Return `(width_px, height_px)` at the target print DPI (width aligned to 4 px)."""
    settings.validate()
    q = QUALITIES[settings.quality]
    p = PAPER_SIZES[settings.paper]
    bleed_mm = BLEED_EXPANSIONS[settings.bleed]["bleed_mm"]
    if settings.borderless:
        w_mm = p["w_mm"] + bleed_mm * 2.0
        h_mm = p["h_mm"] + bleed_mm * 2.0
    else:
        w_mm = max(20.0, p["w_mm"] - settings.margin_mm * 2.0)
        h_mm = max(20.0, p["h_mm"] - settings.margin_mm * 2.0)
    w_px = max(8, ((round((w_mm / 25.4) * q["h_dpi"]) + 3) // 4) * 4)
    h_px = max(8, round((h_mm / 25.4) * q["v_dpi"]))
    return w_px, h_px


# ----------------------------------------------------------------- Image Loading

def load_image_file(path: str | Path) -> RgbImage:
    """Load an image file into an `RgbImage` (Pillow for PNG/JPEG/WebP, pure stdlib for BMP/PPM)."""
    p = Path(path)
    if not p.is_file():
        raise FileNotFoundError(f"Image file not found: {p}")

    try:
        from PIL import Image, ImageOps
        with Image.open(p) as im:
            im = ImageOps.exif_transpose(im)
            if im.mode in ("RGBA", "LA") or (im.mode == "P" and "transparency" in im.info):
                rgba = im.convert("RGBA")
                bg = Image.new("RGB", rgba.size, (255, 255, 255))
                bg.paste(rgba, mask=rgba.split()[3])
                im = bg
            else:
                im = im.convert("RGB")
            return RgbImage(im.width, im.height, bytearray(im.tobytes()))
    except ImportError:
        pass

    raw = p.read_bytes()
    # Fallback 1: Binary PPM (P6)
    if raw[:2] == b"P6":
        idx = 2
        tokens: List[bytes] = []
        while len(tokens) < 3 and idx < len(raw):
            while idx < len(raw) and raw[idx] in b" \t\r\n":
                idx += 1
            if idx < len(raw) and raw[idx] == ord("#"):
                while idx < len(raw) and raw[idx] != ord("\n"):
                    idx += 1
                continue
            start = idx
            while idx < len(raw) and raw[idx] not in b" \t\r\n":
                idx += 1
            if idx > start:
                tokens.append(raw[start:idx])
        if len(tokens) == 3:
            w, h, maxv = int(tokens[0]), int(tokens[1]), int(tokens[2])
            if maxv == 255:
                idx += 1  # single whitespace separator
                body = raw[idx : idx + w * h * 3]
                if len(body) == w * h * 3:
                    return RgbImage(w, h, bytearray(body))

    # Fallback 2: Uncompressed 24-bit BMP
    if raw[:2] == b"BM" and len(raw) >= 54:
        pixel_off = struct.unpack_from("<I", raw, 10)[0]
        w, h_signed = struct.unpack_from("<ii", raw, 18)
        bpp, comp = struct.unpack_from("<HI", raw, 28)
        if bpp == 24 and comp == 0 and w > 0 and h_signed != 0:
            h = abs(h_signed)
            top_down = h_signed < 0
            row_stride = ((w * 3) + 3) & ~3
            out = bytearray(w * h * 3)
            for y in range(h):
                src_y = y if top_down else (h - 1 - y)
                src_off = pixel_off + src_y * row_stride
                dst_off = y * w * 3
                row = raw[src_off : src_off + w * 3]
                out[dst_off : dst_off + w * 3 : 3] = row[2::3]
                out[dst_off + 1 : dst_off + w * 3 : 3] = row[1::3]
                out[dst_off + 2 : dst_off + w * 3 : 3] = row[0::3]
            return RgbImage(w, h, out)

    raise RuntimeError(
        f"Pillow is required to load '{p.name}'. Install it with `pip install Pillow` "
        "(or run `./setup.sh`), or use a built-in test chart (`cmyk`, `borderless`, `banding`)."
    )


# ----------------------------------------------------------------- Test Charts

def _fill_rect(buf: bytearray, w: int, h: int, x0: int, y0: int, rw: int, rh: int, rgb: Tuple[int, int, int]) -> None:
    x_start = max(0, x0)
    y_start = max(0, y0)
    x_end = min(w, x0 + rw)
    y_end = min(h, y0 + rh)
    if x_end <= x_start or y_end <= y_start:
        return
    span = bytes(rgb) * (x_end - x_start)
    row_bytes = w * 3
    sx = x_start * 3
    ex = x_end * 3
    for y in range(y_start, y_end):
        off = y * row_bytes
        buf[off + sx : off + ex] = span


def _draw_rect_outline(
    buf: bytearray, w: int, h: int, x0: int, y0: int, rw: int, rh: int, thickness: int, rgb: Tuple[int, int, int]
) -> None:
    _fill_rect(buf, w, h, x0, y0, rw, thickness, rgb)
    _fill_rect(buf, w, h, x0, y0 + rh - thickness, rw, thickness, rgb)
    _fill_rect(buf, w, h, x0, y0, thickness, rh, rgb)
    _fill_rect(buf, w, h, x0 + rw - thickness, y0, thickness, rh, rgb)


def generate_test_chart(kind: str, width: int, height: int) -> RgbImage:
    """Generate a high-precision diagnostic chart (`cmyk`, `borderless`, or `banding`)."""
    k = kind.lower()
    if k == "cmyk":
        return _gen_cmyk_gradient(width, height)
    if k == "borderless":
        return _gen_borderless_frame(width, height)
    if k == "banding":
        return _gen_banding_alignment(width, height)
    raise ValueError(f"Unknown test chart '{kind}'. Choose: {', '.join(TEST_CHARTS)}")


def _gen_cmyk_gradient(width: int, height: int) -> RgbImage:
    buf = bytearray(b"\xff" * (width * height * 3))
    pad_x = max(4, round(width * 0.04))
    pad_y = max(4, round(height * 0.03))
    inner_w = max(8, width - pad_x * 2)
    inner_h = max(8, height - pad_y * 2)

    _draw_rect_outline(buf, width, height, pad_x // 2, pad_y // 2, width - pad_x, height - pad_y, 2, (34, 34, 34))

    ramps = [
        (0, 255, 255),   # Cyan
        (255, 0, 255),   # Magenta
        (255, 255, 0),   # Yellow
        (0, 0, 0),       # Black
        (255, 0, 0),     # Red
        (0, 180, 0),     # Green
        (0, 0, 255),     # Blue
        (30, 30, 30),    # Neutral Gray
    ]
    ramp_sec_h = round(inner_h * 0.62)
    row_pitch = max(4, ramp_sec_h // len(ramps))
    bar_h = max(4, round(row_pitch * 0.72))
    row_bytes = width * 3
    denom = max(1, inner_w - 1)

    for idx, (tr, tg, tb) in enumerate(ramps):
        # Build one horizontal gradient row once, then copy across bar_h rows
        row_strip = bytearray(inner_w * 3)
        for i in range(inner_w):
            t = i / denom
            inv = 1.0 - t
            row_strip[i * 3] = int(255.0 * inv + tr * t + 0.5)
            row_strip[i * 3 + 1] = int(255.0 * inv + tg * t + 0.5)
            row_strip[i * 3 + 2] = int(255.0 * inv + tb * t + 0.5)
        y0 = pad_y + idx * row_pitch
        sx = pad_x * 3
        ex = (pad_x + inner_w) * 3
        for y in range(y0, min(height, y0 + bar_h)):
            off = y * row_bytes
            buf[off + sx : off + ex] = row_strip

    # 10-step grayscale wedge
    wedge_y = pad_y + ramp_sec_h + round(inner_h * 0.03)
    wedge_h = max(8, round(inner_h * 0.12))
    steps = 10
    step_w = max(2, inner_w // steps)
    for s in range(steps):
        lum = max(0, min(255, round(255.0 * (1.0 - s / (steps - 1)))))
        _fill_rect(buf, width, height, pad_x + s * step_w, wedge_y, step_w - 2, wedge_h, (lum, lum, lum))
        _draw_rect_outline(buf, width, height, pad_x + s * step_w, wedge_y, step_w - 2, wedge_h, 1, (68, 68, 68))

    # Bottom micro-line resolution blocks
    res_y = wedge_y + wedge_h + round(inner_h * 0.04)
    res_h = max(8, pad_y + inner_h - res_y)
    block_w = max(8, inner_w // 4)
    pitches = (2, 4, 6, 8)
    colors = ((0, 0, 0), (0, 169, 224), (214, 36, 138), (230, 184, 0))
    for b_idx in range(4):
        bx = pad_x + b_idx * block_w
        bw = max(2, block_w - 4)
        p = pitches[b_idx]
        col = colors[b_idx]
        top_h = res_h // 2
        # Top half: vertical lines
        v_row = bytearray(b"\xff" * (bw * 3))
        for x in range(bw):
            if (x % p) < (p // 2):
                v_row[x * 3 : x * 3 + 3] = bytes(col)
        for y in range(res_y, min(height, res_y + top_h)):
            off = y * row_bytes + bx * 3
            buf[off : off + bw * 3] = v_row
        # Bottom half: horizontal lines
        h_on = bytes(col) * bw
        for y in range(res_y + top_h, min(height, res_y + res_h)):
            if ((y - res_y) % p) < (p // 2):
                off = y * row_bytes + bx * 3
                buf[off : off + bw * 3] = h_on

    return RgbImage(width, height, buf)


def _gen_borderless_frame(width: int, height: int) -> RgbImage:
    buf = bytearray(b"\xff" * (width * height * 3))
    edge = max(6, round(min(width, height) * 0.035))

    # Full-bleed 4-color edge strips right to pixel 0 / width-1
    _fill_rect(buf, width, height, 0, 0, width, edge, (0, 169, 224))               # Top Cyan
    _fill_rect(buf, width, height, 0, height - edge, width, edge, (214, 36, 138)) # Bottom Magenta
    _fill_rect(buf, width, height, 0, edge, edge, height - edge * 2, (245, 196, 0))  # Left Yellow
    _fill_rect(buf, width, height, width - edge, edge, edge, height - edge * 2, (17, 17, 17))  # Right Black

    # Inset frames showing bleed crop zones
    for inset, col in (
        (round(edge * 1.6), (34, 34, 34)),
        (round(edge * 2.8), (119, 119, 119)),
        (round(edge * 4.2), (170, 170, 170)),
    ):
        if width > inset * 2 + 8 and height > inset * 2 + 8:
            _draw_rect_outline(buf, width, height, inset, inset, width - inset * 2, height - inset * 2, 2, col)

    # Edge rulers
    tick_step_x = max(12, width // 20)
    tick_step_y = max(12, height // 24)
    for i, x in enumerate(range(edge * 2, width - edge * 2, tick_step_x)):
        tl = edge * 2 if (i % 2 == 0) else edge
        _fill_rect(buf, width, height, x, edge, 2, tl, (0, 0, 0))
        _fill_rect(buf, width, height, x, height - edge - tl, 2, tl, (0, 0, 0))
    for i, y in enumerate(range(edge * 2, height - edge * 2, tick_step_y)):
        tl = edge * 2 if (i % 2 == 0) else edge
        _fill_rect(buf, width, height, edge, y, tl, 2, (0, 0, 0))
        _fill_rect(buf, width, height, width - edge - tl, y, tl, 2, (0, 0, 0))

    # Center crosshairs & concentric bullseye
    cx, cy = width // 2, height // 2
    max_r = max(12, round(min(width, height) * 0.24))
    _fill_rect(buf, width, height, cx - max_r - edge, cy - 1, (max_r + edge) * 2, 2, (0, 0, 0))
    _fill_rect(buf, width, height, cx - 1, cy - max_r - edge, 2, (max_r + edge) * 2, (0, 0, 0))

    ring_colors = ((0, 0, 0), (0, 169, 224), (214, 36, 138), (230, 184, 0))
    ring_radii = [round(max_r * f) for f in (1.0, 0.72, 0.48, 0.24)]
    row_bytes = width * 3
    for y in range(max(0, cy - max_r - 2), min(height, cy + max_r + 3)):
        dy = y - cy
        dy2 = dy * dy
        off = y * row_bytes
        for x in range(max(0, cx - max_r - 2), min(width, cx + max_r + 3)):
            dist = math.sqrt((x - cx) * (x - cx) + dy2)
            for idx, r in enumerate(ring_radii):
                if abs(dist - r) <= 1.5:
                    buf[off + x * 3 : off + x * 3 + 3] = bytes(ring_colors[idx])
                    break

    # Corner CMYK swatches
    sw = max(8, edge * 2)
    off_sw = edge * 2
    _fill_rect(buf, width, height, off_sw, off_sw, sw, sw, (0, 169, 224))
    _fill_rect(buf, width, height, width - off_sw - sw, off_sw, sw, sw, (214, 36, 138))
    _fill_rect(buf, width, height, off_sw, height - off_sw - sw, sw, sw, (245, 196, 0))
    _fill_rect(buf, width, height, width - off_sw - sw, height - off_sw - sw, sw, sw, (0, 0, 0))

    return RgbImage(width, height, buf)


def _gen_banding_alignment(width: int, height: int) -> RgbImage:
    buf = bytearray(b"\xff" * (width * height * 3))
    pad_x = max(4, round(width * 0.04))
    pad_y = max(4, round(height * 0.03))
    inner_w = max(8, width - pad_x * 2)
    inner_h = max(8, height - pad_y * 2)

    # Top half: solid CMYK + mid-gray banding bars
    band_colors = (
        (0, 169, 224),
        (214, 36, 138),
        (245, 196, 0),
        (34, 34, 34),
        (128, 128, 128),
        (76, 155, 232),
    )
    top_h = round(inner_h * 0.50)
    pitch = max(6, top_h // len(band_colors))
    bar_h = max(4, round(pitch * 0.78))
    for idx, col in enumerate(band_colors):
        _fill_rect(buf, width, height, pad_x, pad_y + idx * pitch, inner_w, bar_h, col)

    # Middle: bi-directional vernier alignment bars
    align_y = pad_y + top_h + round(inner_h * 0.03)
    align_h = max(12, round(inner_h * 0.22))
    cols = 11
    col_w = max(6, inner_w // cols)
    half_h = align_h // 2
    for c in range(cols):
        cx = pad_x + c * col_w + col_w // 2
        shift = c - cols // 2
        _fill_rect(buf, width, height, cx - 1, align_y, 2, half_h - 2, (0, 0, 0))
        _fill_rect(buf, width, height, cx - 1 + shift, align_y + half_h + 2, 2, half_h - 2, (0, 0, 0))
        if shift == 0:
            _draw_rect_outline(buf, width, height, pad_x + c * col_w + 2, align_y - 2, col_w - 4, align_h + 4, 1, (0, 169, 224))

    # Bottom: crisp registration checkerboard
    grid_y = align_y + align_h + round(inner_h * 0.04)
    grid_h = max(8, pad_y + inner_h - grid_y)
    cell = max(6, min(inner_w, grid_h) // 8)
    for y in range(0, grid_h, cell):
        for x in range(0, inner_w, cell):
            if ((x // cell) + (y // cell)) % 2 == 0:
                _fill_rect(
                    buf, width, height,
                    pad_x + x, grid_y + y,
                    min(cell, inner_w - x), min(cell, grid_h - y),
                    (20, 20, 20),
                )
    _draw_rect_outline(buf, width, height, pad_x, grid_y, inner_w, grid_h, 2, (0, 0, 0))
    return RgbImage(width, height, buf)


# ----------------------------------------------------------------- Resampling

def resample_to_canvas(
    source: RgbImage,
    target_w: int,
    target_h: int,
    h_dpi: int,
    v_dpi: int,
    scale_mode: str,
) -> RgbImage:
    """Scale/crop `source` into a white canvas of `(target_w, target_h)` accounting for DPI aspect."""
    canvas_w_in = target_w / h_dpi
    canvas_h_in = target_h / v_dpi
    src_aspect = source.width / source.height
    canvas_aspect = canvas_w_in / canvas_h_in

    crop_x = 0.0
    crop_y = 0.0
    crop_w = float(source.width)
    crop_h = float(source.height)

    if scale_mode == "stretch":
        dst_w, dst_h = target_w, target_h
    elif scale_mode == "fit":
        if src_aspect >= canvas_aspect:
            dst_w = target_w
            dst_h = max(1, min(target_h, round((canvas_w_in / src_aspect) * v_dpi)))
        else:
            dst_h = target_h
            dst_w = max(1, min(target_w, round((canvas_h_in * src_aspect) * h_dpi)))
    else:  # fill
        dst_w, dst_h = target_w, target_h
        if src_aspect > canvas_aspect:
            crop_w = source.height * canvas_aspect
            crop_x = (source.width - crop_w) / 2.0
        else:
            crop_h = source.width / canvas_aspect
            crop_y = (source.height - crop_h) / 2.0

    off_x = (target_w - dst_w) // 2
    off_y = (target_h - dst_h) // 2

    # Fast C-accelerated path when Pillow is installed
    try:
        from PIL import Image
        im = Image.frombytes("RGB", (source.width, source.height), bytes(source.rgb))
        if scale_mode == "fill":
            box = (
                max(0, int(round(crop_x))),
                max(0, int(round(crop_y))),
                min(source.width, int(round(crop_x + crop_w))),
                min(source.height, int(round(crop_y + crop_h))),
            )
            im = im.crop(box)
        im = im.resize((dst_w, dst_h), Image.Resampling.BILINEAR)
        canvas = Image.new("RGB", (target_w, target_h), (255, 255, 255))
        canvas.paste(im, (off_x, off_y))
        return RgbImage(target_w, target_h, bytearray(canvas.tobytes()))
    except ImportError:
        pass

    # Pure-Python nearest-neighbor fallback
    out = bytearray(b"\xff" * (target_w * target_h * 3))
    src = source.rgb
    src_row_bytes = source.width * 3
    dst_row_bytes = target_w * 3
    x_map = [
        max(0, min(source.width - 1, int(crop_x + (x + 0.5) * crop_w / dst_w))) * 3
        for x in range(dst_w)
    ]
    for y in range(dst_h):
        sy = max(0, min(source.height - 1, int(crop_y + (y + 0.5) * crop_h / dst_h)))
        s_row = sy * src_row_bytes
        d_base = (off_y + y) * dst_row_bytes + off_x * 3
        for i, sx3 in enumerate(x_map):
            di = d_base + i * 3
            si = s_row + sx3
            out[di] = src[si]
            out[di + 1] = src[si + 1]
            out[di + 2] = src[si + 2]
    return RgbImage(target_w, target_h, out)


# ----------------------------------------------------------------- 2-bit Dithering & PackBits RLE

# Normalized 4x4 Bayer matrix thresholds in [0..15] -> scaled to 0..84 for 4-level (0, 85, 170, 255) droplets
_BAYER_4X4 = (
    (0, 8, 2, 10),
    (12, 4, 14, 6),
    (3, 11, 1, 9),
    (15, 7, 13, 5),
)
# Precompute 2-bit level table: _LEVEL_LUT[row_mod4][col_mod4][val_0_255] -> 0..3
_LEVEL_LUT: List[List[bytes]] = []
for _r in range(4):
    _row_luts = []
    for _c in range(4):
        _bias = (_BAYER_4X4[_r][_c] + 0.5) / 16.0  # in (0, 1)
        _tbl = bytearray(256)
        for _v in range(256):
            if _v == 0:
                _tbl[_v] = 0
            elif _v == 255:
                _tbl[_v] = 3
            else:
                _scaled = (_v * 3.0) / 255.0
                _lvl = int(_scaled + _bias)
                _tbl[_v] = 3 if _lvl > 3 else _lvl
        _row_luts.append(bytes(_tbl))
    _LEVEL_LUT.append(_row_luts)


def _dither_planes_2bit(canvas: RgbImage, monochrome: bool) -> List[Tuple[int, bytearray]]:
    """Separate RGB into CMYK (with GCR) or Mono K and pack 4 pixels/byte (2-bit VSD)."""
    w, h = canvas.width, canvas.height
    bpr = (w + 3) // 4
    rgb = canvas.rgb

    if monochrome:
        k_plane = bytearray(bpr * h)
        for y in range(h):
            luts = _LEVEL_LUT[y & 3]
            l0, l1, l2, l3 = luts[0], luts[1], luts[2], luts[3]
            row_in = y * w * 3
            row_out = y * bpr
            # Process 4 pixels per byte cleanly
            full_groups = w // 4
            for g in range(full_groups):
                p = row_in + g * 12
                k0 = 255 - ((77 * rgb[p] + 150 * rgb[p + 1] + 29 * rgb[p + 2]) >> 8)
                k1 = 255 - ((77 * rgb[p + 3] + 150 * rgb[p + 4] + 29 * rgb[p + 5]) >> 8)
                k2 = 255 - ((77 * rgb[p + 6] + 150 * rgb[p + 7] + 29 * rgb[p + 8]) >> 8)
                k3 = 255 - ((77 * rgb[p + 9] + 150 * rgb[p + 10] + 29 * rgb[p + 11]) >> 8)
                k_plane[row_out + g] = (l0[k0] << 6) | (l1[k1] << 4) | (l2[k2] << 2) | l3[k3]
            rem = w & 3
            if rem:
                acc = 0
                base_x = full_groups * 4
                for j in range(rem):
                    p = row_in + (base_x + j) * 3
                    kv = 255 - ((77 * rgb[p] + 150 * rgb[p + 1] + 29 * rgb[p + 2]) >> 8)
                    acc |= luts[j][kv] << (6 - j * 2)
                k_plane[row_out + full_groups] = acc
        return [(CH_BLACK, k_plane)]

    c_plane = bytearray(bpr * h)
    m_plane = bytearray(bpr * h)
    y_plane = bytearray(bpr * h)
    k_plane = bytearray(bpr * h)

    for y in range(h):
        luts = _LEVEL_LUT[y & 3]
        l0, l1, l2, l3 = luts[0], luts[1], luts[2], luts[3]
        row_in = y * w * 3
        row_out = y * bpr
        full_groups = w // 4
        for g in range(full_groups):
            p = row_in + g * 12
            # Pixel 0
            c0 = 255 - rgb[p]; m0 = 255 - rgb[p + 1]; y0 = 255 - rgb[p + 2]
            mn0 = c0 if c0 < m0 else m0
            if y0 < mn0: mn0 = y0
            k0 = (mn0 * 85) // 100
            c0 -= k0; m0 -= k0; y0 -= k0
            # Pixel 1
            c1 = 255 - rgb[p + 3]; m1 = 255 - rgb[p + 4]; y1 = 255 - rgb[p + 5]
            mn1 = c1 if c1 < m1 else m1
            if y1 < mn1: mn1 = y1
            k1 = (mn1 * 85) // 100
            c1 -= k1; m1 -= k1; y1 -= k1
            # Pixel 2
            c2 = 255 - rgb[p + 6]; m2 = 255 - rgb[p + 7]; y2 = 255 - rgb[p + 8]
            mn2 = c2 if c2 < m2 else m2
            if y2 < mn2: mn2 = y2
            k2 = (mn2 * 85) // 100
            c2 -= k2; m2 -= k2; y2 -= k2
            # Pixel 3
            c3 = 255 - rgb[p + 9]; m3 = 255 - rgb[p + 10]; y3 = 255 - rgb[p + 11]
            mn3 = c3 if c3 < m3 else m3
            if y3 < mn3: mn3 = y3
            k3 = (mn3 * 85) // 100
            c3 -= k3; m3 -= k3; y3 -= k3

            idx = row_out + g
            c_plane[idx] = (l0[c0] << 6) | (l1[c1] << 4) | (l2[c2] << 2) | l3[c3]
            m_plane[idx] = (l0[m0] << 6) | (l1[m1] << 4) | (l2[m2] << 2) | l3[m3]
            y_plane[idx] = (l0[y0] << 6) | (l1[y1] << 4) | (l2[y2] << 2) | l3[y3]
            k_plane[idx] = (l0[k0] << 6) | (l1[k1] << 4) | (l2[k2] << 2) | l3[k3]

        rem = w & 3
        if rem:
            ac = am = ay = ak = 0
            base_x = full_groups * 4
            for j in range(rem):
                p = row_in + (base_x + j) * 3
                cv = 255 - rgb[p]; mv = 255 - rgb[p + 1]; yv = 255 - rgb[p + 2]
                kv = (min(cv, mv, yv) * 85) // 100
                shift = 6 - j * 2
                lj = luts[j]
                ac |= lj[cv - kv] << shift
                am |= lj[mv - kv] << shift
                ay |= lj[yv - kv] << shift
                ak |= lj[kv] << shift
            idx = row_out + full_groups
            c_plane[idx] = ac
            m_plane[idx] = am
            y_plane[idx] = ay
            k_plane[idx] = ak

    return [
        (CH_BLACK, k_plane),
        (CH_CYAN, c_plane),
        (CH_MAGENTA, m_plane),
        (CH_YELLOW, y_plane),
    ]


def rle_encode(data: bytes | bytearray | memoryview) -> bytes:
    """Epson PackBits RLE compression used by `ESC i` with `c=0x01`."""
    n = len(data)
    out = bytearray()
    i = 0
    while i < n:
        val = data[i]
        run = 1
        while i + run < n and run < 128 and data[i + run] == val:
            run += 1
        if run >= 3:
            out.append((257 - run) & 0xFF)
            out.append(val)
            i += run
        else:
            lit_start = i
            lit_len = 0
            while i < n and lit_len < 128:
                if i + 2 < n and data[i] == data[i + 1] == data[i + 2]:
                    break
                i += 1
                lit_len += 1
            out.append(lit_len - 1)
            out.extend(data[lit_start : lit_start + lit_len])
    return bytes(out)


def rle_decode(data: bytes) -> bytes:
    """Decode Epson PackBits RLE (used by unit tests for round-trip verification)."""
    out = bytearray()
    i = 0
    n = len(data)
    while i < n:
        ctrl = data[i]
        i += 1
        if ctrl <= 127:
            cnt = ctrl + 1
            out.extend(data[i : i + cnt])
            i += cnt
        else:
            cnt = 257 - ctrl
            out.extend(bytes((data[i],)) * cnt)
            i += 1
    return bytes(out)


# ----------------------------------------------------------------- ESC/P-2 Encoder

def encode_image(
    source: RgbImage,
    settings: PrintJobSettings,
    now: Optional[datetime.datetime] = None,
    already_resampled: bool = False,
) -> bytes:
    """Encode `source` into a complete, ready-to-print Epson ESC/P-2 raster byte stream."""
    settings.validate()
    q = QUALITIES[settings.quality]
    p = PAPER_SIZES[settings.paper]
    m = MEDIA_TYPES[settings.media]
    d = DIRECTIONS[settings.direction]
    bleed_mm = BLEED_EXPANSIONS[settings.bleed]["bleed_mm"]

    h_dpi = q["h_dpi"]
    v_dpi = q["v_dpi"]
    p_unit = BASE_UNIT // v_dpi
    v_unit = BASE_UNIT // v_dpi
    h_unit = BASE_UNIT // h_dpi

    target_w, target_h = compute_target_size(settings)
    if already_resampled and source.width == target_w and source.height == target_h:
        canvas = source
    else:
        canvas = resample_to_canvas(source, target_w, target_h, h_dpi, v_dpi, settings.scale)

    out = bytearray()

    # 1. Remote Mode Job Setup
    out.extend(pm.EXIT_PACKET_MODE)
    out.extend(pm.ENTER_REMOTE_MODE)
    out.extend(pm.set_timer(now))
    out.extend(pm.remote_cmd("JS", b"\x00\x00\x00\x00"))
    out.extend(pm.remote_cmd("PM", b"\x00\x00"))
    out.extend(pm.remote_cmd("DP", b"\x00\x00"))
    out.extend(pm.remote_cmd("SN", b"\x00"))
    out.extend(pm.remote_cmd("MI", bytes((0x00, 0x01, m["mi_code"], p["mi_code"]))))
    # US 00: Standard (00) vs Borderless (02)
    out.extend(pm.remote_cmd("US", bytes((0x00, 0x00, 0x02 if settings.borderless else 0x00))))
    # US 04: Economy (00=Fast, 01=Normal)
    out.extend(pm.remote_cmd("US", bytes((0x00, 0x04, 0x00 if q["economy_fast"] else 0x01))))
    # US 05: Quiet / Silent mode (00=Fast, 01=Quiet)
    out.extend(pm.remote_cmd("US", bytes((0x00, 0x05, 0x01 if settings.quiet else 0x00))))
    # FP: Horizontal print position (0x0000 Standard vs 0xFFB0 Borderless overspray)
    out.extend(pm.remote_cmd("FP", b"\x00\xb0\xff" if settings.borderless else b"\x00\x00\x00"))
    # PP: Paper path auto select
    out.extend(pm.remote_cmd("PP", b"\x00\x01\xfe"))
    out.extend(pm.EXIT_REMOTE_MODE)

    # 2. ESC/P-2 Graphics Setup
    out.extend(b"\x1b(G\x01\x00\x01")
    out.extend(b"\x1b(U\x05\x00" + struct.pack("<BBBH", p_unit, v_unit, h_unit, BASE_UNIT))
    out.extend(bytes((0x1B, ord("U"), d["esc_u"])))
    out.extend(b"\x1b(i\x01\x00\x00")  # MicroWeave off (printer internal weave)

    page_w_p = round((p["w_mm"] / 25.4) * v_dpi)
    page_h_p = round((p["h_mm"] / 25.4) * v_dpi)
    bleed_p = round((bleed_mm / 25.4) * v_dpi) if settings.borderless else 0
    margin_p = 0 if settings.borderless else round((settings.margin_mm / 25.4) * v_dpi)
    margin_h = 0 if settings.borderless else round((settings.margin_mm / 25.4) * h_dpi)

    # ESC ( C: Page length
    out.extend(b"\x1b(C\x04\x00" + struct.pack("<i", page_h_p))
    # ESC ( c: Page format (top, bottom) — negative top margin for borderless bleed
    top_p = -bleed_p if settings.borderless else margin_p
    bot_p = (page_h_p + bleed_p) if settings.borderless else (page_h_p - margin_p)
    out.extend(b"\x1b(c\x08\x00" + struct.pack("<ii", top_p, bot_p))
    # ESC ( S: Paper size (width, height)
    eff_w_p = (page_w_p + bleed_p * 2) if settings.borderless else page_w_p
    eff_h_p = (page_h_p + bleed_p * 2) if settings.borderless else page_h_p
    out.extend(b"\x1b(S\x08\x00" + struct.pack("<ii", eff_w_p, eff_h_p))
    # ESC ( K: Monochrome (01) vs Color (02)
    out.extend(b"\x1b(K\x02\x00\x00" + (b"\x01" if settings.monochrome else b"\x02"))
    # ESC ( D: Raster resolution (r=14400, v=14400/vDpi, h=14400/hDpi)
    out.extend(b"\x1b(D\x04\x00" + struct.pack("<HBB", RASTER_BASE, RASTER_BASE // v_dpi, RASTER_BASE // h_dpi))
    # ESC ( m: Print method ID
    out.extend(bytes((0x1B, ord("("), ord("m"), 0x01, 0x00, q["method_id"])))
    # ESC ( e: Dot size (VSD)
    out.extend(bytes((0x1B, ord("("), ord("e"), 0x02, 0x00, 0x00, q["dot_size_id"])))

    # 3. Separate & 2-bit dither planes
    channels = _dither_planes_2bit(canvas, monochrome=settings.monochrome)
    bpr = (canvas.width + 3) // 4
    pending_y = margin_p
    h_pos_cmd = b"\x1b($\x04\x00" + struct.pack("<i", margin_h)

    # 4. Emit RLE raster bands
    for y in range(0, canvas.height, BAND_HEIGHT):
        band_h = min(BAND_HEIGHT, canvas.height - y)
        s_off = y * bpr
        e_off = (y + band_h) * bpr
        active = []
        for ch_code, plane in channels:
            chunk = memoryview(plane)[s_off:e_off]
            if any(chunk):
                active.append((ch_code, chunk))
        if active:
            if pending_y > 0:
                out.extend(b"\x1b(v\x04\x00" + struct.pack("<i", pending_y))
                pending_y = 0
            for ch_code, chunk in active:
                out.extend(h_pos_cmd)
                out.extend(b"\x1bi" + struct.pack("<BBBHH", ch_code, 0x01, 0x02, bpr, band_h))
                out.extend(rle_encode(chunk))
        pending_y += band_h

    # 5. Eject page & clean job termination
    out.extend(b"\r\x0c")
    out.extend(pm.INITIALIZE_PRINTER)
    out.extend(pm.REMOTE_MODE)
    out.extend(pm.LOAD_DEFAULTS)
    out.extend(pm.EXIT_REMOTE_MODE)
    out.extend(pm.INITIALIZE_PRINTER)
    out.extend(pm.REMOTE_MODE)
    out.extend(pm.LOAD_DEFAULTS)
    out.extend(pm.JOB_END)
    out.extend(pm.EXIT_REMOTE_MODE)
    return bytes(out)


def describe_settings(settings: PrintJobSettings, byte_len: int) -> str:
    w_px, h_px = compute_target_size(settings)
    q = QUALITIES[settings.quality]
    p = PAPER_SIZES[settings.paper]
    m = MEDIA_TYPES[settings.media]
    parts = [q["label"], p["label"], m["label"]]
    if settings.borderless:
        parts.append(f"Borderless ({BLEED_EXPANSIONS[settings.bleed]['label']})")
    else:
        parts.append(f"Margin {int(round(settings.margin_mm))}mm")
    if settings.monochrome:
        parts.append("Monochrome")
    if settings.quiet:
        parts.append("Quiet")
    return f"{', '.join(parts)} | {w_px}x{h_px}px | {byte_len // 1024} KB ESC/P-2"
