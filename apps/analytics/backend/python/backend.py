#!/usr/bin/env python3
"""Mode B Python 3 stdlib visualization worker speaking protocol "cloview-bridge/1".

Requires zero external pip packages: renders crisp 2x PNG charts + exact logical-pixel
coordmaps using a fast pure-Python bytearray rasterizer + built-in 5x7 ASCII bitmap font
+ zlib/struct PNG encoder, and emits 100% offline self-contained interactive HTML/SVG/JS
widgets wired to window.cloview.
"""

import html
import json
import math
import os
from pathlib import Path
import re
import struct
import sys
import tempfile
import time
import zlib

PROTOCOL = "cloview-bridge/1"
VERSION = "0.1.0"
PLOTS = ["cohort_bars", "trend_fit"]
WIDGETS = ["cohort_interactive"]

OUT_DIR = Path(os.environ.get("CLOVIEW_PY_OUT") or os.path.join(tempfile.gettempdir(), "cloview-analytics-py"))
OUT_DIR.mkdir(parents=True, exist_ok=True)

COUNTER = 0
RECENT_FILES = {}


def sanitize_stem(tag, fallback):
    raw = str(tag or fallback)
    raw = re.sub(r"-[0-9]+$", "", raw)
    return re.sub(r"[^A-Za-z0-9_-]", "_", raw)


def forget_old_files(stem, path_str):
    files = RECENT_FILES.get(stem, []) + [path_str]
    if len(files) > 2:
        for old in files[:-2]:
            try:
                os.remove(old)
            except OSError:
                pass
        files = files[-2:]
    RECENT_FILES[stem] = files


def parse_hex(hex_str, default=(15, 108, 189)):
    s = str(hex_str or "").strip().lstrip("#")
    if len(s) == 3:
        s = "".join(ch * 2 for ch in s)
    if len(s) != 6:
        return default
    try:
        return (int(s[0:2], 16), int(s[2:4], 16), int(s[4:6], 16))
    except ValueError:
        return default


def blend_rgb(bg, fg, alpha):
    inv = 1.0 - alpha
    return (
        int(bg[0] * inv + fg[0] * alpha + 0.5),
        int(bg[1] * inv + fg[1] * alpha + 0.5),
        int(bg[2] * inv + fg[2] * alpha + 0.5),
    )


def _opt_str(options, key, fallback):
    v = (options or {}).get(key)
    if isinstance(v, str) and v.strip():
        return v.strip()
    return fallback


def theme_tokens(options):
    dark = str((options or {}).get("theme", "light")) == "dark"
    accent_hex = _opt_str(options, "accent", "#479EF5" if dark else "#0F6CBD")
    fit_hex = _opt_str(options, "fit_colour", "#F5B747" if dark else "#D97706")
    bg_hex = _opt_str(options, "bg", "#161B22" if dark else "#FFFFFF")
    fg_hex = _opt_str(options, "fg", "#E6EDF3" if dark else "#1F2328")
    muted_hex = _opt_str(options, "muted", "#8B949E" if dark else "#57606A")
    grid_hex = _opt_str(options, "grid", "#30363D" if dark else "#EAEEF2")
    border_hex = _opt_str(options, "border", "#484F58" if dark else "#D0D7DE")
    axis_hex = border_hex if dark else "#AFB8C1"
    bg = parse_hex(bg_hex)
    accent = parse_hex(accent_hex)
    return {
        "dark": dark,
        "bg_hex": bg_hex,
        "fg_hex": fg_hex,
        "muted_hex": muted_hex,
        "grid_hex": grid_hex,
        "border_hex": border_hex,
        "accent_hex": accent_hex,
        "fit_hex": fit_hex,
        "bg": bg,
        "fg": parse_hex(fg_hex),
        "muted": parse_hex(muted_hex),
        "grid": parse_hex(grid_hex),
        "axis": parse_hex(axis_hex),
        "accent": accent,
        "accent_soft": blend_rgb(bg, accent, 0.42),
        "fit": parse_hex(fit_hex),
    }


# ---------------------------------------------------------------------------
# Compact 5x7 ASCII bitmap font (32..126) for crisp zero-dependency labels

FONT_5X7 = {
    " ": (0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
    "!": (0x04, 0x04, 0x04, 0x04, 0x04, 0x00, 0x04),
    "%": (0x19, 0x19, 0x02, 0x04, 0x08, 0x13, 0x13),
    "(": (0x02, 0x04, 0x08, 0x08, 0x08, 0x04, 0x02),
    ")": (0x08, 0x04, 0x02, 0x02, 0x02, 0x04, 0x08),
    "+": (0x00, 0x04, 0x04, 0x1F, 0x04, 0x04, 0x00),
    ",": (0x00, 0x00, 0x00, 0x00, 0x06, 0x04, 0x08),
    "-": (0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00),
    ".": (0x00, 0x00, 0x00, 0x00, 0x00, 0x06, 0x06),
    "/": (0x01, 0x02, 0x02, 0x04, 0x08, 0x08, 0x10),
    "0": (0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E),
    "1": (0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E),
    "2": (0x0E, 0x11, 0x01, 0x06, 0x08, 0x10, 0x1F),
    "3": (0x1F, 0x02, 0x04, 0x06, 0x01, 0x11, 0x0E),
    "4": (0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02),
    "5": (0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E),
    "6": (0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E),
    "7": (0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08),
    "8": (0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E),
    "9": (0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C),
    ":": (0x00, 0x06, 0x06, 0x00, 0x06, 0x06, 0x00),
    "A": (0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11),
    "B": (0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E),
    "C": (0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E),
    "D": (0x1C, 0x12, 0x11, 0x11, 0x11, 0x12, 0x1C),
    "E": (0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F),
    "F": (0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10),
    "G": (0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F),
    "H": (0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11),
    "I": (0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E),
    "J": (0x07, 0x02, 0x02, 0x02, 0x02, 0x12, 0x0C),
    "K": (0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11),
    "L": (0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F),
    "M": (0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11),
    "N": (0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11),
    "O": (0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E),
    "P": (0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10),
    "Q": (0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D),
    "R": (0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11),
    "S": (0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E),
    "T": (0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04),
    "U": (0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E),
    "V": (0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04),
    "W": (0x11, 0x11, 0x11, 0x15, 0x15, 0x15, 0x0A),
    "X": (0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11),
    "Y": (0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04),
    "Z": (0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F),
    "_": (0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1F),
    "a": (0x00, 0x00, 0x0E, 0x01, 0x0F, 0x11, 0x0F),
    "b": (0x10, 0x10, 0x1E, 0x11, 0x11, 0x11, 0x1E),
    "c": (0x00, 0x00, 0x0E, 0x11, 0x10, 0x11, 0x0E),
    "d": (0x01, 0x01, 0x0F, 0x11, 0x11, 0x11, 0x0F),
    "e": (0x00, 0x00, 0x0E, 0x11, 0x1F, 0x10, 0x0E),
    "f": (0x06, 0x08, 0x08, 0x1C, 0x08, 0x08, 0x08),
    "g": (0x00, 0x00, 0x0F, 0x11, 0x0F, 0x01, 0x0E),
    "h": (0x10, 0x10, 0x1E, 0x11, 0x11, 0x11, 0x11),
    "i": (0x04, 0x00, 0x0C, 0x04, 0x04, 0x04, 0x0E),
    "j": (0x02, 0x00, 0x06, 0x02, 0x02, 0x12, 0x0C),
    "k": (0x10, 0x10, 0x12, 0x14, 0x18, 0x14, 0x12),
    "l": (0x0C, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E),
    "m": (0x00, 0x00, 0x1A, 0x15, 0x15, 0x15, 0x15),
    "n": (0x00, 0x00, 0x1E, 0x11, 0x11, 0x11, 0x11),
    "o": (0x00, 0x00, 0x0E, 0x11, 0x11, 0x11, 0x0E),
    "p": (0x00, 0x00, 0x1E, 0x11, 0x1E, 0x10, 0x10),
    "q": (0x00, 0x00, 0x0F, 0x11, 0x0F, 0x01, 0x01),
    "r": (0x00, 0x00, 0x16, 0x19, 0x10, 0x10, 0x10),
    "s": (0x00, 0x00, 0x0F, 0x10, 0x0E, 0x01, 0x1E),
    "t": (0x08, 0x08, 0x1C, 0x08, 0x08, 0x09, 0x06),
    "u": (0x00, 0x00, 0x11, 0x11, 0x11, 0x13, 0x0D),
    "v": (0x00, 0x00, 0x11, 0x11, 0x11, 0x0A, 0x04),
    "w": (0x00, 0x00, 0x11, 0x11, 0x15, 0x15, 0x0A),
    "x": (0x00, 0x00, 0x11, 0x0A, 0x04, 0x0A, 0x11),
    "y": (0x00, 0x00, 0x11, 0x11, 0x0F, 0x01, 0x0E),
    "z": (0x00, 0x00, 0x1F, 0x02, 0x04, 0x08, 0x1F),
}


class PixelCanvas:
    """Fast pure-Python RGB canvas with bytearray row-slice fills and PNG writer."""

    def __init__(self, width_px, height_px, bg=(255, 255, 255)):
        self.w = int(width_px)
        self.h = int(height_px)
        self.stride = 1 + self.w * 3
        row = bytearray(self.stride)
        row[0] = 0  # PNG filter byte None
        row[1:] = bytes(bg) * self.w
        self.buf = bytearray(row) * self.h

    def fill_rect(self, x0, y0, x1, y1, rgb):
        ix0 = max(0, min(self.w, int(round(min(x0, x1)))))
        ix1 = max(0, min(self.w, int(round(max(x0, x1)))))
        iy0 = max(0, min(self.h, int(round(min(y0, y1)))))
        iy1 = max(0, min(self.h, int(round(max(y0, y1)))))
        span = ix1 - ix0
        if span <= 0 or iy1 <= iy0:
            return
        pat = bytes(rgb) * span
        s = self.stride
        off0 = 1 + ix0 * 3
        off1 = off0 + span * 3
        buf = self.buf
        for y in range(iy0, iy1):
            base = y * s
            buf[base + off0 : base + off1] = pat

    def draw_line(self, x0, y0, x1, y1, rgb, thickness=2, dashed=False):
        dx = float(x1) - float(x0)
        dy = float(y1) - float(y0)
        dist = math.hypot(dx, dy)
        steps = max(1, int(math.ceil(dist * 1.5)))
        half = max(0.5, float(thickness) * 0.5)
        for i in range(steps + 1):
            if dashed and ((i // 8) % 2 == 1):
                continue
            t = i / steps
            px = float(x0) + dx * t
            py = float(y0) + dy * t
            self.fill_rect(px - half, py - half, px + half, py + half, rgb)

    def fill_circle(self, cx, cy, radius, rgb):
        r = float(radius)
        iy0 = max(0, int(math.floor(cy - r)))
        iy1 = min(self.h - 1, int(math.ceil(cy + r)))
        r2 = r * r
        for y in range(iy0, iy1 + 1):
            dy = (y + 0.5) - cy
            rem = r2 - dy * dy
            if rem >= 0.0:
                dx = math.sqrt(rem)
                self.fill_rect(cx - dx, y, cx + dx, y + 1, rgb)

    def text_width(self, text, px_scale=2):
        s = str(text or "")
        return max(0, len(s) * 6 * px_scale - px_scale)

    def draw_text(self, text, x, y, rgb, px_scale=2, align="left"):
        s = str(text or "")
        if not s:
            return
        tw = self.text_width(s, px_scale)
        if align == "center":
            cx = int(round(x - tw * 0.5))
        elif align == "right":
            cx = int(round(x - tw))
        else:
            cx = int(round(x))
        cy = int(round(y))
        for ch in s:
            glyph = FONT_5X7.get(ch) or FONT_5X7.get(ch.upper()) or FONT_5X7[" "]
            for row_idx, mask in enumerate(glyph):
                if mask:
                    for col_idx in range(5):
                        if mask & (1 << (4 - col_idx)):
                            px0 = cx + col_idx * px_scale
                            py0 = cy + row_idx * px_scale
                            self.fill_rect(px0, py0, px0 + px_scale, py0 + px_scale, rgb)
            cx += 6 * px_scale

    def write_png(self, path):
        def chunk(tag, payload):
            crc = zlib.crc32(tag + payload) & 0xFFFFFFFF
            return struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", crc)

        ihdr = struct.pack(">IIBBBBB", self.w, self.h, 8, 2, 0, 0, 0)
        idat = zlib.compress(bytes(self.buf), level=1)
        png_bytes = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", idat) + chunk(b"IEND", b"")
        with open(path, "wb") as f:
            f.write(png_bytes)


# ---------------------------------------------------------------------------
# Axis & regression helpers

def fmt_num(v):
    d = float(v)
    ad = abs(d)
    if ad >= 100.0:
        r = round(d)
    elif ad >= 10.0:
        r = round(d, 1)
    else:
        r = round(d, 2)
    if float(r).is_integer():
        return str(int(round(r)))
    return str(r)


def nice_step(span, target_ticks=5):
    s = span if span > 0.0 else 1.0
    raw = s / max(2, target_ticks)
    mag = 10.0 ** math.floor(math.log10(raw))
    norm = raw / mag
    if norm <= 1.5:
        mult = 1.0
    elif norm <= 3.0:
        mult = 2.0
    elif norm <= 7.0:
        mult = 5.0
    else:
        mult = 10.0
    return mult * mag


def continuous_axis(raw_min, raw_max, zero_floor=False):
    lo0 = min(0.0, raw_min) if zero_floor else raw_min
    hi0 = lo0 + 10.0 if lo0 == raw_max else raw_max
    span = hi0 - lo0
    step = nice_step(span, 5)
    if zero_floor and lo0 >= 0.0:
        d0 = 0.0
    else:
        d0 = step * math.floor((lo0 - 0.04 * span) / step)
    d1 = step * math.ceil((hi0 + 0.06 * span) / step)
    if d1 <= d0:
        d1 = d0 + step
    ticks = []
    v = d0
    while v <= d1 + 1e-9 * step:
        clean = 0.0 if abs(v) < 1e-9 * step else v
        ticks.append({"pos": int(clean) if float(clean).is_integer() else round(clean, 4), "label": fmt_num(clean)})
        v += step
    return (d0, d1), ticks


def ols_fit(xs, ys):
    n = min(len(xs), len(ys))
    if n < 2:
        return None
    mx = sum(xs[:n]) / n
    my = sum(ys[:n]) / n
    sxx = sum((x - mx) ** 2 for x in xs[:n])
    if sxx <= 1e-12:
        return None
    sxy = sum((xs[i] - mx) * (ys[i] - my) for i in range(n))
    slope = sxy / sxx
    intercept = my - slope * mx
    return intercept, slope


def extract_col(data, key, fallback_idx):
    if not isinstance(data, dict):
        return []
    if key in data:
        return data[key]
    ks = list(data.keys())
    if fallback_idx < len(ks):
        return data[ks[fallback_idx]]
    return []


# ---------------------------------------------------------------------------
# Plot & Widget renderers

def draw_frame(canvas, tok, width, height, scale, bbox, y_ticks, map_y, options):
    left, right, top, bottom = bbox["left"], bbox["right"], bbox["top"], bbox["bottom"]
    s = float(scale)
    font_sm = max(1, int(round(1.6 * s)))
    font_title = max(2, int(round(2.1 * s)))

    title = (options or {}).get("title")
    subtitle = (options or {}).get("subtitle")
    x_label = (options or {}).get("x_label")
    y_label = (options or {}).get("y_label")

    if title:
        canvas.draw_text(str(title), left * s, 8 * s, tok["fg"], px_scale=font_title, align="left")
    if subtitle:
        canvas.draw_text(str(subtitle), left * s, 24 * s, tok["muted"], px_scale=font_sm, align="left")

    for tk in y_ticks:
        py = map_y(float(tk["pos"]))
        if top - 0.5 <= py <= bottom + 0.5:
            canvas.fill_rect(left * s, py * s, right * s, py * s + max(1, int(round(s))), tok["grid"])
            canvas.draw_text(tk["label"], (left - 7) * s, (py - 4) * s, tok["muted"], px_scale=font_sm, align="right")

    canvas.fill_rect(left * s, bottom * s, right * s, bottom * s + max(1, int(round(1.2 * s))), tok["axis"])

    if x_label:
        canvas.draw_text(
            str(x_label),
            0.5 * (left + right) * s,
            (height - 13) * s,
            tok["muted"],
            px_scale=font_sm,
            align="center",
        )
    if y_label:
        canvas.draw_text(str(y_label), 8 * s, max(4, top - 12) * s, tok["muted"], px_scale=font_sm, align="left")


def render_cohort_bars(path, data, options, width, height, scale):
    cats = [str(c) for c in (extract_col(data, "category", 0) or [])]
    vals = [float(v) for v in (extract_col(data, "value", 1) or [])]
    n = min(len(cats), len(vals))
    if n == 0:
        raise ValueError("cohort_bars requires non-empty category and value columns")
    cats = cats[:n]
    vals = vals[:n]

    tok = theme_tokens(options)
    has_sub = bool((options or {}).get("subtitle"))
    has_xlab = bool((options or {}).get("x_label"))
    left, right = 58.0, float(width) - 18.0
    top = 40.0 if has_sub else 28.0
    bottom = float(height) - (42.0 if has_xlab else 32.0)
    bbox = {"left": left, "right": right, "top": top, "bottom": bottom}

    x0, x1 = 0.4, float(n) + 0.6
    (y0, y1), y_ticks = continuous_axis(min(0.0, min(vals)), max(1.0, max(vals)), zero_floor=True)

    def map_x(xv):
        return left + ((xv - x0) / (x1 - x0)) * (right - left)

    def map_y(yv):
        return bottom - ((yv - y0) / (y1 - y0)) * (bottom - top)

    px_w = int(round(width * scale))
    px_h = int(round(height * scale))
    s = float(scale)
    font_sm = max(1, int(round(1.6 * s)))
    canvas = PixelCanvas(px_w, px_h, bg=tok["bg"])
    draw_frame(canvas, tok, width, height, scale, bbox, y_ticks, map_y, options)

    x_ticks = []
    items = []
    for idx in range(n):
        cx = float(idx + 1)
        cat = cats[idx]
        val = vals[idx]
        xmin, xmax = cx - 0.33, cx + 0.33
        ymin, ymax = 0.0, val
        bl, br = min(map_x(xmin), map_x(xmax)), max(map_x(xmin), map_x(xmax))
        bt, bb = min(map_y(ymin), map_y(ymax)), max(map_y(ymin), map_y(ymax))
        canvas.fill_rect(bl * s, bt * s, br * s, bb * s, tok["accent"])
        canvas.draw_text(cat, map_x(cx) * s, (bottom + 7) * s, tok["fg"], px_scale=font_sm, align="center")
        x_ticks.append({"pos": idx + 1, "label": cat})
        items.append(
            {
                "index": idx + 1,
                "kind": "bar",
                "x": idx + 1,
                "y": int(round(val)) if float(val).is_integer() else val,
                "xmin": xmin,
                "xmax": xmax,
                "ymin": ymin,
                "ymax": ymax,
                "bbox": {"left": bl, "right": br, "top": bt, "bottom": bb},
                "label": cat,
            }
        )

    canvas.write_png(path)
    coordmap = {
        "width": int(round(width)),
        "height": int(round(height)),
        "panels": [
            {
                "panel": 1,
                "bbox": bbox,
                "domain": {"x": [x0, x1], "y": [y0, y1]},
                "axes": {
                    "x": {"kind": "discrete", "ticks": x_ticks},
                    "y": {"kind": "continuous", "ticks": y_ticks},
                },
                "items": items,
            }
        ],
    }
    return px_w, px_h, coordmap


def render_trend_fit(path, data, options, width, height, scale):
    steps = [float(v) for v in (extract_col(data, "step", 0) or [])]
    metrics = [float(v) for v in (extract_col(data, "metric", 1) or [])]
    n = min(len(steps), len(metrics))
    if n == 0:
        raise ValueError("trend_fit requires non-empty step and metric columns")
    steps = steps[:n]
    metrics = metrics[:n]
    raw_cohorts = data.get("cohort") if isinstance(data, dict) else None
    if isinstance(raw_cohorts, list) and len(raw_cohorts) >= n:
        cohorts = [str(c) for c in raw_cohorts[:n]]
    else:
        cohorts = ["All"] * n

    tok = theme_tokens(options)
    opts = dict(options or {})
    opts.setdefault("x_label", "Step")
    opts.setdefault("y_label", "Metric")
    has_sub = bool(opts.get("subtitle"))
    left, right = 58.0, float(width) - 18.0
    top = 40.0 if has_sub else 28.0
    bottom = float(height) - 42.0
    bbox = {"left": left, "right": right, "top": top, "bottom": bottom}

    min_x, max_x = min(steps), max(steps)
    x_pad = max(0.35, 0.04 * max(1.0, max_x - min_x))
    x0, x1 = min_x - x_pad, max_x + x_pad
    _, raw_xticks = continuous_axis(min_x, max_x, zero_floor=False)
    x_ticks = [tk for tk in raw_xticks if x0 <= float(tk["pos"]) <= x1]
    (y0, y1), y_ticks = continuous_axis(min(metrics), max(metrics), zero_floor=False)

    def map_x(xv):
        return left + ((xv - x0) / (x1 - x0)) * (right - left)

    def map_y(yv):
        return bottom - ((yv - y0) / (y1 - y0)) * (bottom - top)

    px_w = int(round(width * scale))
    px_h = int(round(height * scale))
    s = float(scale)
    font_sm = max(1, int(round(1.6 * s)))
    canvas = PixelCanvas(px_w, px_h, bg=tok["bg"])
    draw_frame(canvas, tok, width, height, scale, bbox, y_ticks, map_y, opts)

    for tk in x_ticks:
        px = map_x(float(tk["pos"]))
        canvas.fill_rect(px * s, top * s, px * s + max(1, int(round(s))), bottom * s, tok["grid"])
        canvas.draw_text(tk["label"], px * s, (bottom + 7) * s, tok["fg"], px_scale=font_sm, align="center")

    groups = {}
    for c, xv, yv in zip(cohorts, steps, metrics):
        groups.setdefault(c, []).append((xv, yv))
    multi = len(groups) > 1
    line_col = tok["accent_soft"] if multi else tok["accent"]
    line_th = max(2, int(round((1.4 if multi else 2.0) * s)))
    for pts in groups.values():
        pts_sorted = sorted(pts, key=lambda p: p[0])
        for i in range(len(pts_sorted) - 1):
            ax, ay = pts_sorted[i]
            bx, by = pts_sorted[i + 1]
            canvas.draw_line(map_x(ax) * s, map_y(ay) * s, map_x(bx) * s, map_y(by) * s, line_col, thickness=line_th)

    fit = ols_fit(steps, metrics)
    if fit is not None:
        intercept, slope = fit
        fy0 = intercept + slope * min_x
        fy1 = intercept + slope * max_x
        canvas.draw_line(
            map_x(min_x) * s,
            map_y(fy0) * s,
            map_x(max_x) * s,
            map_y(fy1) * s,
            tok["fit"],
            thickness=max(2, int(round(2.2 * s))),
            dashed=True,
        )

    seen = set()
    items = []
    pt_r = 3.2 * s
    for xv, yv in zip(steps, metrics):
        key = (fmt_num(xv), fmt_num(yv))
        if key in seen:
            continue
        seen.add(key)
        px, py = map_x(xv), map_y(yv)
        canvas.fill_circle(px * s, py * s, pt_r, tok["accent"])
        items.append(
            {
                "index": len(items) + 1,
                "kind": "point",
                "x": int(round(xv)) if float(xv).is_integer() else xv,
                "y": yv,
                "px": px,
                "py": py,
                "label": fmt_num(xv),
            }
        )

    canvas.write_png(path)
    coordmap = {
        "width": int(round(width)),
        "height": int(round(height)),
        "panels": [
            {
                "panel": 1,
                "bbox": bbox,
                "domain": {"x": [x0, x1], "y": [y0, y1]},
                "axes": {
                    "x": {"kind": "continuous", "ticks": x_ticks},
                    "y": {"kind": "continuous", "ticks": y_ticks},
                },
                "items": items,
            }
        ],
    }
    return px_w, px_h, coordmap


def render_cohort_widget_html(data, options, width, height):
    cats = [str(c) for c in (extract_col(data, "category", 0) or [])]
    vals = [float(v) for v in (extract_col(data, "value", 1) or [])]
    n = min(len(cats), len(vals))
    if n == 0:
        raise ValueError("cohort_interactive requires non-empty category and value columns")
    cats = cats[:n]
    vals = vals[:n]
    tok = theme_tokens(options)
    title = str((options or {}).get("title") or "Cohort Interactive Explorer")
    cfg_json = json.dumps(
        {
            "categories": cats,
            "values": vals,
            "title": title,
            "bg": tok["bg_hex"],
            "fg": tok["fg_hex"],
            "muted": tok["muted_hex"],
            "grid": tok["grid_hex"],
            "border": tok["border_hex"],
            "accent": tok["accent_hex"],
            "dark": tok["dark"],
        }
    )
    pill_bg = "#21262D" if tok["dark"] else "#F6F8FA"
    btn_bg = "#21262D" if tok["dark"] else "#FFFFFF"
    tip_bg = "#E6EDF3" if tok["dark"] else "#1F2328"
    tip_fg = "#0D1117" if tok["dark"] else "#FFFFFF"
    return f"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>{html.escape(title)}</title>
<style>
html, body {{
  margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden;
  font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
  background: {tok["bg_hex"]}; color: {tok["fg_hex"]}; user-select: none;
}}
#wrap {{ display: flex; flex-direction: column; width: 100%; height: 100%; box-sizing: border-box; padding: 8px 12px; }}
#toolbar {{ display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 4px; font-size: 12px; }}
.title {{ font-weight: 600; font-size: 13px; }}
.badges {{ display: flex; align-items: center; gap: 6px; }}
.pill {{
  padding: 2px 8px; border-radius: 999px; font-size: 11px; font-weight: 600;
  border: 1px solid {tok["border_hex"]}; background: {pill_bg}; color: {tok["muted_hex"]};
}}
button.act {{
  cursor: pointer; padding: 2px 9px; border-radius: 6px; font-size: 11px; font-weight: 600;
  border: 1px solid {tok["border_hex"]}; background: {btn_bg}; color: {tok["fg_hex"]};
}}
#stage {{ position: relative; flex: 1; min-height: 180px; }}
svg {{ width: 100%; height: 100%; display: block; cursor: crosshair; }}
#tip {{
  position: absolute; pointer-events: none; display: none; padding: 5px 9px; border-radius: 6px;
  font-size: 11px; font-weight: 600; background: {tip_bg}; color: {tip_fg};
  box-shadow: 0 2px 8px rgba(0,0,0,0.22);
}}
</style>
<script id="cloview-widget-bridge">
(function(){{
  var w=window,q=w.__cloviewQueue=w.__cloviewQueue||[],c=w.cloview=w.cloview||{{}};
  c._listeners=Array.isArray(c._listeners)?c._listeners:[];
  if(typeof c.postMessage!=='function'){{
    c.postMessage=function(p){{
      var j=JSON.stringify(p===undefined?null:p);
      if(w.__cloviewHost&&typeof w.__cloviewHost.postMessage==='function'){{w.__cloviewHost.postMessage(j);}}
      else if(w.chrome&&w.chrome.webview&&typeof w.chrome.webview.postMessage==='function'){{w.chrome.webview.postMessage(j);}}
      else{{q.push(j);}}
    }};
  }}
  if(typeof c.onHostData!=='function'){{
    c.onHostData=function(fn){{
      if(typeof fn==='function'){{c._listeners.push(fn);if(c.hostData!==undefined){{try{{fn(c.hostData);}}catch(e){{}}}}}}
    }};
  }}
  if(typeof c._deliverHostData!=='function'){{
    c._deliverHostData=function(d){{
      c.hostData=d;var ls=c._listeners?c._listeners.slice():[];
      for(var i=0;i<ls.length;i++){{try{{ls[i](d);}}catch(e){{}}}}
    }};
  }}
}})();
</script>
</head>
<body>
<div id="wrap">
  <div id="toolbar">
    <span class="title" id="chart-title"></span>
    <div class="badges">
      <span class="pill" id="sel-pill">All cohorts</span>
      <span class="pill">Python 3 Stdlib SVG</span>
      <button class="act" id="clear-btn" type="button">Reset</button>
    </div>
  </div>
  <div id="stage">
    <svg id="chart" xmlns="http://www.w3.org/2000/svg"></svg>
    <div id="tip"></div>
  </div>
</div>
<script>
(function() {{
  var CFG = {cfg_json};
  var cats = CFG.categories || [], vals = CFG.values || [];
  var selected = {{}}, dragStart = null, dragCur = null, barRects = [];
  var svg = document.getElementById('chart');
  var tip = document.getElementById('tip');
  var selPill = document.getElementById('sel-pill');
  document.getElementById('chart-title').textContent = CFG.title;
  function selectedKeys() {{
    var out = [];
    for (var i = 0; i < cats.length; i++) if (selected[cats[i]]) out.push(cats[i]);
    return out;
  }}
  function emit(kind) {{
    var keys = selectedKeys();
    selPill.textContent = keys.length ? (keys.length + ' / ' + cats.length + ' selected') : 'All cohorts';
    if (window.cloview && typeof window.cloview.postMessage === 'function') {{
      window.cloview.postMessage({{source: 'python', kind: keys.length ? kind : 'clear', keys: keys}});
    }}
  }}
  function mk(tag, attrs) {{
    var el = document.createElementNS('http://www.w3.org/2000/svg', tag);
    for (var k in attrs) el.setAttribute(k, String(attrs[k]));
    return el;
  }}
  function draw() {{
    var r = svg.getBoundingClientRect();
    var W = Math.max(320, r.width || {int(width)});
    var H = Math.max(180, r.height || {max(180, int(height) - 42)});
    while (svg.firstChild) svg.removeChild(svg.firstChild);
    var left = 52, right = W - 16, top = 14, bottom = H - 30;
    var maxV = 1;
    for (var i = 0; i < vals.length; i++) if (vals[i] > maxV) maxV = vals[i];
    maxV = maxV * 1.08;
    for (var t = 0; t <= 4; t++) {{
      var v = (maxV * t) / 4;
      var py = bottom - (t / 4) * (bottom - top);
      svg.appendChild(mk('line', {{x1: left, y1: py, x2: right, y2: py, stroke: CFG.grid, 'stroke-width': 1}}));
      var lbl = mk('text', {{x: left - 7, y: py + 4, 'text-anchor': 'end', fill: CFG.muted, 'font-size': 10}});
      lbl.textContent = String(Math.round(v));
      svg.appendChild(lbl);
    }}
    var anySel = selectedKeys().length > 0;
    var slotW = (right - left) / Math.max(1, cats.length);
    barRects = [];
    for (var j = 0; j < cats.length; j++) {{
      var bw = Math.max(10, slotW * 0.64);
      var bx = left + j * slotW + (slotW - bw) * 0.5;
      var bh = Math.max(2, (vals[j] / maxV) * (bottom - top));
      var by = bottom - bh;
      var isSel = !!selected[cats[j]];
      svg.appendChild(mk('rect', {{
        x: bx, y: by, width: bw, height: bh, rx: 3,
        fill: CFG.accent, 'fill-opacity': (!anySel || isSel) ? '0.94' : '0.28',
        stroke: isSel ? CFG.fg : 'none', 'stroke-width': isSel ? 1.6 : 0
      }}));
      barRects.push({{key: cats[j], val: vals[j], left: bx, right: bx + bw, top: by, bottom: bottom}});
      var xl = mk('text', {{x: bx + bw * 0.5, y: bottom + 15, 'text-anchor': 'middle', fill: CFG.fg, 'font-size': 10.5}});
      xl.textContent = cats[j];
      svg.appendChild(xl);
    }}
    if (dragStart !== null && dragCur !== null && Math.abs(dragCur - dragStart) >= 4) {{
      var rx = Math.max(left, Math.min(dragStart, dragCur));
      var rw = Math.min(right, Math.max(dragStart, dragCur)) - rx;
      svg.appendChild(mk('rect', {{x: rx, y: top, width: rw, height: bottom - top, fill: CFG.accent, 'fill-opacity': 0.14, stroke: CFG.accent, 'stroke-width': 1.2}}));
    }}
  }}
  function localPos(ev) {{ var r = svg.getBoundingClientRect(); return {{x: ev.clientX - r.left, y: ev.clientY - r.top}}; }}
  function hitBar(px, py) {{
    for (var i = 0; i < barRects.length; i++) {{
      var b = barRects[i];
      if (px >= b.left && px <= b.right && py >= b.top && py <= b.bottom) return b;
    }}
    return null;
  }}
  svg.addEventListener('mousedown', function(ev) {{ if (ev.button === 0) {{ var p = localPos(ev); dragStart = p.x; dragCur = p.x; }} }});
  window.addEventListener('mousemove', function(ev) {{
    var p = localPos(ev);
    if (dragStart !== null) {{ dragCur = p.x; draw(); return; }}
    var h = hitBar(p.x, p.y);
    if (h) {{
      tip.style.display = 'block';
      tip.textContent = h.key + ': ' + Math.round(h.val * 10) / 10;
      tip.style.left = Math.min(svg.clientWidth - 110, Math.max(4, p.x + 10)) + 'px';
      tip.style.top = Math.max(4, p.y - 28) + 'px';
    }} else {{ tip.style.display = 'none'; }}
  }});
  window.addEventListener('mouseup', function(ev) {{
    if (dragStart === null) return;
    var p = localPos(ev);
    var x0 = Math.min(dragStart, p.x), x1 = Math.max(dragStart, p.x);
    var dragged = (x1 - x0) >= 6;
    dragStart = null; dragCur = null;
    if (dragged) {{
      selected = {{}};
      for (var i = 0; i < barRects.length; i++) {{
        var b = barRects[i];
        if (b.right >= x0 && b.left <= x1) selected[b.key] = true;
      }}
      draw(); emit('brush');
    }} else {{
      var h = hitBar(p.x, p.y);
      if (h) {{
        if (selected[h.key]) delete selected[h.key]; else selected[h.key] = true;
        draw(); emit('select');
      }} else if (selectedKeys().length > 0) {{
        selected = {{}}; draw(); emit('clear');
      }}
    }}
  }});
  document.getElementById('clear-btn').addEventListener('click', function() {{ selected = {{}}; draw(); emit('clear'); }});
  window.addEventListener('resize', draw);
  window.cloview.onHostData(function(d) {{
    if (d && d.clear_selection) {{ selected = {{}}; selPill.textContent = 'All cohorts'; draw(); }}
  }});
  window.__pythonSelectKeys = function(keys, kind) {{
    selected = {{}};
    for (var i = 0; i < (keys || []).length; i++) selected[keys[i]] = true;
    draw(); emit(kind || 'select');
  }};
  draw();
}})();
</script>
</body>
</html>
"""


# ---------------------------------------------------------------------------
# JSON-RPC 2.0 stdio loop

def result_msg(req_id, res):
    return {"jsonrpc": "2.0", "id": req_id, "result": res}


def error_msg(req_id, code, message, data=None):
    err = {"code": code, "message": str(message)}
    if data is not None:
        err["data"] = data
    return {"jsonrpc": "2.0", "id": req_id, "error": err}


def is_pos_num(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v) and v > 0


def handle_plot_render(req_id, params):
    global COUNTER
    if not isinstance(params, dict):
        return error_msg(req_id, -32602, "params must be an object")
    plot_name = params.get("plot")
    if not isinstance(plot_name, str) or not plot_name:
        return error_msg(req_id, -32602, "params.plot must be the name of a plot (a string)")
    if plot_name not in PLOTS:
        return error_msg(req_id, -32602, f"unknown plot '{plot_name}'", {"plots": PLOTS})
    for k in ("width", "height", "scale"):
        if params.get(k) is not None and not is_pos_num(params[k]):
            return error_msg(req_id, -32602, f"params.{k} must be a positive number")
    fmt = params.get("format", "png")
    if fmt != "png":
        return error_msg(req_id, -32602, "Python backend supports format \"png\"")

    width = float(params.get("width") or 640)
    height = float(params.get("height") or 360)
    scale = float(params.get("scale") or 2)
    stem = sanitize_stem(params.get("tag"), plot_name)
    COUNTER += 1
    out_file = OUT_DIR / f"{stem}-{os.getpid()}-{COUNTER}.png"
    started = time.perf_counter()
    try:
        if plot_name == "cohort_bars":
            px_w, px_h, coordmap = render_cohort_bars(
                out_file, params.get("data") or {}, params.get("options") or {}, width, height, scale
            )
        else:
            px_w, px_h, coordmap = render_trend_fit(
                out_file, params.get("data") or {}, params.get("options") or {}, width, height, scale
            )
    except Exception as exc:
        try:
            out_file.unlink()
        except OSError:
            pass
        return error_msg(req_id, -32050, str(exc), {"plot": plot_name})

    path_str = out_file.resolve().as_posix()
    forget_old_files(stem, path_str)
    ms = int(round((time.perf_counter() - started) * 1000.0))
    return result_msg(
        req_id,
        {
            "path": path_str,
            "width_px": px_w,
            "height_px": px_h,
            "format": "png",
            "ms": ms,
            "coordmap": coordmap,
        },
    )


def handle_widget_render(req_id, params):
    global COUNTER
    if not isinstance(params, dict):
        return error_msg(req_id, -32602, "params must be an object")
    wname = params.get("widget")
    if not isinstance(wname, str) or not wname:
        return error_msg(req_id, -32602, "params.widget must be the name of a widget (a string)")
    if wname not in WIDGETS:
        return error_msg(req_id, -32602, f"unknown widget '{wname}'", {"widgets": WIDGETS})
    for k in ("width", "height"):
        if params.get(k) is not None and not is_pos_num(params[k]):
            return error_msg(req_id, -32602, f"params.{k} must be a positive number")

    width = int(round(float(params.get("width") or 640)))
    height = int(round(float(params.get("height") or 360)))
    stem = "widget-" + sanitize_stem(params.get("tag"), wname)
    COUNTER += 1
    out_file = OUT_DIR / f"{stem}-{os.getpid()}-{COUNTER}.html"
    started = time.perf_counter()
    try:
        html_doc = render_cohort_widget_html(
            params.get("data") or {}, params.get("options") or {}, width, height
        )
        out_file.write_text(html_doc, encoding="utf-8")
    except Exception as exc:
        try:
            out_file.unlink()
        except OSError:
            pass
        return error_msg(req_id, -32050, str(exc), {"widget": wname})

    path_str = out_file.resolve().as_posix()
    forget_old_files(stem, path_str)
    ms = int(round((time.perf_counter() - started) * 1000.0))
    return result_msg(
        req_id,
        {
            "path": path_str,
            "widget": wname,
            "format": "html",
            "width": width,
            "height": height,
            "ms": ms,
        },
    )


def main():
    out_buf = sys.stdout.buffer

    def send(obj):
        payload = (json.dumps(obj, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
        out_buf.write(payload)
        out_buf.flush()

    for raw_bytes in sys.stdin.buffer:
        line = raw_bytes.decode("utf-8", errors="replace").strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except Exception:
            send(error_msg(None, -32700, "parse error"))
            continue
        if not isinstance(msg, dict):
            send(error_msg(None, -32700, "parse error"))
            continue
        method = msg.get("method")
        if method is None:
            continue
        if "id" not in msg or msg["id"] is None:
            continue
        req_id = msg["id"]
        params = msg.get("params") if "params" in msg and msg["params"] is not None else {}

        if method == "$/initialize":
            send(
                result_msg(
                    req_id,
                    {
                        "protocol": PROTOCOL,
                        "name": "analytics-python",
                        "version": VERSION,
                        "methods": ["plot/render", "plot/list", "widget/render", "widget/list"],
                        "python": sys.version.split()[0],
                    },
                )
            )
        elif method == "$/ping":
            send(result_msg(req_id, "pong"))
        elif method == "$/shutdown":
            send(result_msg(req_id, None))
            break
        elif method == "plot/list":
            send(result_msg(req_id, PLOTS))
        elif method == "widget/list":
            send(result_msg(req_id, WIDGETS))
        elif method == "plot/render":
            send(handle_plot_render(req_id, params))
        elif method == "widget/render":
            send(handle_widget_render(req_id, params))
        else:
            send(error_msg(req_id, -32601, f"unknown method {method}"))


if __name__ == "__main__":
    main()
